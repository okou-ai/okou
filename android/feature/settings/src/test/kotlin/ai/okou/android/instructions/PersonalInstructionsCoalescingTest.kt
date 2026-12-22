@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PersonalInstructionsCoalescingTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun initialReadStartUsesInjectedStoreClockAndCancelledScopeRetiresConnection() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val service = Service()
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        val scopeA = CoroutineScope(SupervisorJob() + dispatcher)
        val scopeB = CoroutineScope(SupervisorJob() + dispatcher)
        try {
            val connA = PersonalInstructionsOwner.Connection(service, scopeA, { true }, {})
            val connB = PersonalInstructionsOwner.Connection(service, scopeB, { true }, {})
            val owner = store.attach(identity, connA)
            store.attach(identity, connB)

            val held = service.holdRead()
            owner.open(connA, restoring = false)
            val startedAt = checkNotNull(owner.uiState.value.initialReadStartedAt)
            assertEquals(0.milliseconds, startedAt.elapsedNow())
            testScheduler.advanceTimeBy(250)
            assertEquals(250.milliseconds, startedAt.elapsedNow())

            runCurrent()
            owner.refresh(connB)
            scopeB.cancel()
            assertFalse(connB.current())

            scopeA.cancel()
            runCurrent()
            assertFalse(connA.current())
            assertEquals(1, service.reads)
            assertEquals(InstructionsRead.Failed, owner.uiState.value.read)
            assertEquals(InstructionsRequest.None, owner.uiState.value.request)

            owner.refresh(connB)
            runCurrent()
            assertEquals(1, service.reads)
            val _ = held.complete(service.saved)
            connA.retire()
            store.detach(identity, connA, owner)
            connB.retire()
            store.detach(identity, connB, owner)
        } finally {
            scopeA.cancel()
            scopeB.cancel()
            withContext(NonCancellable) { store.close() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun overlappingRefreshesCoalesceAndSuppressNonTerminalFailureUntilTrailingSettles() = check {
        val firstCold = CompletableDeferred<PersonalInstructions>()
        val secondCold = CompletableDeferred<PersonalInstructions>()
        service.read = { if (service.reads == 1) firstCold.await() else secondCold.await() }

        val model = create()
        val observed = mutableListOf<PersonalInstructionsState>()
        val collector =
            CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()).also { scope ->
                scope.launch { model.uiState.collect { observed += it } }
            }
        try {
            model.open()
            runCurrent()
            val startedAt = checkNotNull(model.state.initialReadStartedAt)
            model.refresh()
            val _ = firstCold.completeExceptionally(httpError(400))
            runCurrent()

            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Reading, model.state.request)
            assertSame(startedAt, model.state.initialReadStartedAt)
            assertTrue(observed.none { it.read == InstructionsRead.Failed })

            secondCold.completeNow(service.saved)
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertNull(model.state.initialReadStartedAt)

            observed.clear()
            val firstWarm = CompletableDeferred<PersonalInstructions>()
            val secondWarm = CompletableDeferred<PersonalInstructions>()
            service.reads = 0
            service.read = { if (service.reads == 1) firstWarm.await() else secondWarm.await() }
            model.refreshNow()
            model.refresh()
            val _ = firstWarm.completeExceptionally(httpError(400))
            runCurrent()

            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Refreshing, model.state.request)
            assertNull(model.state.refreshFailure)
            assertTrue(observed.none { it.read == InstructionsRead.RefreshFailed })

            secondWarm.completeNow(service.saved.copy(content = "Coalesced", version = "v2"))
            assertEquals("Coalesced", model.state.content)
            assertNull(model.state.refreshFailure)

            service.read = { throw httpError(400) }
            model.refreshNow()
            assertEquals(InstructionsRead.RefreshFailed, model.state.read)
            assertNotNull(model.state.refreshFailure)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun coldReadHandoffPreservesInitialStartMarkAndSwitchesToRefreshingAfterSuccess() {
        runTest {
            val dispatcher = UnconfinedTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val service = Service()
            val store =
                PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                    nowMillis = { testScheduler.currentTime },
                )
            val storeA = ViewModelStore()
            val storeB = ViewModelStore()
            val observed = mutableListOf<PersonalInstructionsState>()
            val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            try {
                fun createIn(owner: ViewModelStore) =
                    ViewModelProvider(
                        owner,
                        viewModelFactory {
                            initializer {
                                PersonalInstructionsModel(service, store, identity, { true }, {})
                            }
                        },
                    )[PersonalInstructionsModel::class.java]

                val windowA = createIn(storeA)
                val windowB = createIn(storeB)
                collector.launch { windowB.uiState.collect { observed += it } }

                // Cold read interrupted on windowA hands off to windowB keeping
                // initialReadStartedAt.
                val coldA = CompletableDeferred<PersonalInstructions>()
                val coldB = CompletableDeferred<PersonalInstructions>()
                service.read = { if (service.reads == 1) coldA.await() else coldB.await() }
                windowA.open()
                val startedAt = checkNotNull(windowA.state.initialReadStartedAt)
                windowB.open()
                windowB.refresh()
                observed.clear()

                storeA.clear()
                assertEquals(2, service.reads)
                assertEquals(InstructionsRequest.Reading, windowB.state.request)
                assertSame(startedAt, windowB.state.initialReadStartedAt)
                assertTrue(
                    "Unexpected Failed flash during cold handoff: $observed",
                    observed.none {
                        it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
                    },
                )

                // Queueing another refresh during coldB hands off synchronously to Refreshing after
                // coldB succeeds.
                val trailingValue = service.saved.copy(content = "Trailing v2", version = "v2")
                service.read = { trailingValue }
                windowB.refresh()
                observed.clear()
                val _ = coldB.complete(service.saved.copy(content = "Initial v1", version = "v1"))

                assertEquals(3, service.reads)
                assertEquals("Trailing v2", windowB.state.content)
                assertEquals(InstructionsPhase.Ready, windowB.state.phase)
                assertEquals(InstructionsRequest.None, windowB.state.request)
                assertNull(windowB.state.initialReadStartedAt)
                assertTrue(observed.any { it.request == InstructionsRequest.Refreshing })
                assertTrue(observed.none { it.read == InstructionsRead.Failed })
                val _ = coldA.complete(service.saved)
            } finally {
                collector.cancel()
                try {
                    storeA.clear()
                    storeB.clear()
                } finally {
                    withContext(NonCancellable) { store.close() }
                    Dispatchers.resetMain()
                }
            }
        }
    }

    @Test
    fun interruptedReadHandsOffWithoutFlashingFailedOnQueuedAndImmediateDispatchers() {
        for (immediate in listOf(false, true)) {
            runTest {
                val dispatcher =
                    if (immediate) UnconfinedTestDispatcher(testScheduler)
                    else StandardTestDispatcher(testScheduler)
                Dispatchers.setMain(dispatcher)
                val service = Service()
                val store =
                    PersonalInstructionsDraftStore(
                        ApplicationProvider.getApplicationContext(),
                        temporary.newFolder(),
                        dispatcher,
                        nowMillis = { testScheduler.currentTime },
                    )
                val storeA = ViewModelStore()
                val storeB = ViewModelStore()
                val observed = mutableListOf<PersonalInstructionsState>()
                val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
                try {
                    fun createIn(owner: ViewModelStore) =
                        ViewModelProvider(
                            owner,
                            viewModelFactory {
                                initializer {
                                    PersonalInstructionsModel(
                                        service,
                                        store,
                                        identity,
                                        { true },
                                        {},
                                    )
                                }
                            },
                        )[PersonalInstructionsModel::class.java]

                    val windowA = createIn(storeA)
                    val windowB = createIn(storeB)
                    windowA.open()
                    windowB.open()
                    if (!immediate) runCurrent()

                    collector.launch { windowB.uiState.collect { observed += it } }

                    // 1) Detaching windowA hands off to windowB (returning synchronously under
                    // immediate).
                    val heldFirst = CompletableDeferred<PersonalInstructions>()
                    val handoffValue = service.saved.copy(content = "Handed off", version = "v2")
                    service.reads = 0
                    service.read = {
                        if (service.reads == 1) heldFirst.await() else handoffValue
                    }
                    windowA.refresh()
                    if (!immediate) runCurrent()
                    windowB.refresh()
                    observed.clear()

                    storeA.clear()
                    if (!immediate) runCurrent()

                    assertEquals("Handed off", windowB.state.content)
                    assertEquals(InstructionsPhase.Ready, windowB.state.phase)
                    assertEquals(InstructionsRequest.None, windowB.state.request)
                    assertTrue(
                        "Unexpected Failed flash (immediate=$immediate): $observed",
                        observed.none {
                            it.read == InstructionsRead.Failed ||
                                it.phase == InstructionsPhase.Failed
                        },
                    )
                    val _ = heldFirst.complete(service.saved)

                    // 2) Direct scope cancellation on conn1 hands off to conn2 inside catch/finish.
                    val scope1 = CoroutineScope(SupervisorJob() + dispatcher)
                    val scope2 = CoroutineScope(SupervisorJob() + dispatcher)
                    try {
                        val conn1 =
                            PersonalInstructionsOwner.Connection(service, scope1, { true }, {})
                        val conn2 =
                            PersonalInstructionsOwner.Connection(service, scope2, { true }, {})
                        val owner = store.attach(identity, conn1)
                        store.attach(identity, conn2)
                        val held1 = CompletableDeferred<PersonalInstructions>()
                        val held2 = CompletableDeferred<PersonalInstructions>()
                        service.reads = 0
                        service.read = { if (service.reads == 1) held1.await() else held2.await() }
                        owner.refresh(conn1)
                        if (!immediate) runCurrent()
                        owner.refresh(conn2)
                        observed.clear()

                        scope1.cancel()
                        if (!immediate) runCurrent()

                        assertEquals(2, service.reads)
                        assertEquals(InstructionsRequest.Refreshing, owner.uiState.value.request)
                        assertTrue(
                            "Unexpected Failed flash on scope cancel (immediate=$immediate): $observed",
                            observed.none {
                                it.read == InstructionsRead.Failed ||
                                    it.request == InstructionsRequest.None
                            },
                        )
                        val _ =
                            held2.complete(
                                service.saved.copy(content = "Recovered", version = "v3"),
                            )
                        if (!immediate) runCurrent()
                        assertEquals("Recovered", owner.uiState.value.content)
                        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
                        val _ = held1.complete(service.saved)
                        conn1.retire()
                        store.detach(identity, conn1, owner)
                        conn2.retire()
                        store.detach(identity, conn2, owner)
                    } finally {
                        scope1.cancel()
                        scope2.cancel()
                    }
                } finally {
                    collector.cancel()
                    try {
                        storeA.clear()
                        storeB.clear()
                        if (!immediate) runCurrent()
                    } finally {
                        withContext(NonCancellable) { store.close() }
                        Dispatchers.resetMain()
                    }
                }
            }
        }
    }

    @Test
    fun closePanelEvictionAndSaveClearQueuedRefresh() = check {
        val windowA = openModel()
        val windowB = create()
        windowB.open()
        runCurrent()

        // closePanel on the queued window clears pendingRefresh without disturbing another window.
        val first = service.holdRead()
        service.reads = 0
        windowA.refreshNow()
        windowB.refresh()
        windowB.closePanel()
        first.completeNow(service.saved.copy(version = "v2"))
        assertEquals(1, service.reads)

        // Closing windowA does not wipe windowB's queued refresh.
        windowB.open()
        runCurrent()
        val second = CompletableDeferred<PersonalInstructions>()
        service.reads = 0
        service.read = {
            if (service.reads == 1) second.await() else service.saved.copy(version = "v3")
        }
        windowA.refreshNow()
        windowB.refresh()
        windowA.closePanel()
        second.completeNow(service.saved.copy(version = "v2"))
        assertEquals(2, service.reads)
        assertEquals("v3", windowB.state.saved?.version)

        // evictConfirmed clears pendingRefresh and does not trigger a handoff.
        val third = service.holdRead()
        service.reads = 0
        windowB.refreshNow()
        windowB.refresh()
        store.forgetConfirmed(identity)
        runCurrent()
        assertEquals(1, service.reads)
        assertNull(windowB.state.saved)
        assertFalse(windowB.state.busy)
        val _ = third.complete(service.saved)

        // save() clears pendingRefresh so finishing save does not start a stale queued refresh.
        service.read = { service.saved }
        windowB.refreshNow()
        val fourth = service.holdRead()
        service.reads = 0
        windowB.refreshNow()
        windowB.refresh()
        windowB.edit("Edited during refresh")
        windowB.saveNow()
        assertEquals(1, service.reads)
        assertEquals("Edited during refresh", windowB.state.content)
        assertEquals(InstructionsPhase.Ready, windowB.state.phase)
        val _ = fourth.complete(service.saved)
    }

    @Test
    fun terminalAuthAndUnavailableErrorsClearQueuedRefresh() = check {
        val model = openModel()
        val terminalErrors =
            listOf(
                httpError(401),
                ApiFailure.Unauthenticated(),
                httpError(403),
                httpError(404),
                ApiFailure.UpdateRequired(RequiredUpdate("2.0.0")),
            )
        var expectedSessionFailures = 0
        for (error in terminalErrors) {
            service.read = { service.saved }
            model.refreshNow()
            val held = service.holdRead()
            service.reads = 0
            model.refreshNow()
            model.refresh()
            val _ = held.completeExceptionally(error)
            runCurrent()

            assertEquals("Expected no trailing refresh for $error", 1, service.reads)
            assertFalse(model.state.busy)
            if (
                error is ApiFailure.Unauthenticated ||
                    error is ApiFailure.UpdateRequired ||
                    (error as? ApiFailure.Http)?.status == 401
            ) {
                expectedSessionFailures++
            }
            assertEquals(expectedSessionFailures, failures.size)
        }
    }

    @Test
    fun handoffDuringUnrestoredLoadWithFreshStoreCacheStaysInLoadingWithoutReadyFlash() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val service = Service()
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        val storeSeed = ViewModelStore()
        val storeA = ViewModelStore()
        val storeB = ViewModelStore()
        val observed = mutableListOf<PersonalInstructionsState>()
        val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        try {
            fun createIn(owner: ViewModelStore) =
                ViewModelProvider(
                    owner,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(service, store, identity, { true }, {})
                        }
                    },
                )[PersonalInstructionsModel::class.java]

            // Populate store's 10-minute confirmed cache, then detach so the next attach starts
            // unrestored.
            val seed = createIn(storeSeed)
            seed.open()
            runCurrent()
            assertEquals(service.saved, store.freshConfirmed(identity))
            storeSeed.clear()
            runCurrent()

            val windowA = createIn(storeA)
            val windowB = createIn(storeB)
            collector.launch { windowB.uiState.collect { observed += it } }

            // Start windowA.open() (unrestored, suspended before store.load() finishes), queue
            // windowB,
            // then retire windowA before store.load() runs.
            val heldRead = service.holdRead()
            windowA.open()
            val startedAt = checkNotNull(windowA.state.initialReadStartedAt)
            windowB.open()
            windowB.refresh()
            observed.clear()

            storeA.clear()
            assertEquals(InstructionsRequest.Reading, windowB.state.request)
            assertEquals(InstructionsPhase.Loading, windowB.state.phase)
            assertSame(startedAt, windowB.state.initialReadStartedAt)
            assertTrue(
                "Unexpected Ready or Failed flash before store.load(): $observed",
                observed.none {
                    it.phase == InstructionsPhase.Ready || it.phase == InstructionsPhase.Failed
                },
            )

            runCurrent()
            assertEquals(InstructionsRequest.Refreshing, windowB.state.request)
            assertEquals(service.saved, windowB.state.saved)
            val _ = heldRead.complete(service.saved.copy(content = "Fresh v2", version = "v2"))
            runCurrent()
            assertEquals("Fresh v2", windowB.state.content)
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
        } finally {
            collector.cancel()
            try {
                storeSeed.clear()
                storeA.clear()
                storeB.clear()
                runCurrent()
            } finally {
                withContext(NonCancellable) { store.close() }
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun siblingRefreshDuringRetryBackoffKeepsThreeAttemptBudgetAndStillHandsOffOnInterrupt() =
        runTest {
            val dispatcher = StandardTestDispatcher(testScheduler)
            Dispatchers.setMain(dispatcher)
            val service = Service()
            val store =
                PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                    nowMillis = { testScheduler.currentTime },
                )
            val storeA = ViewModelStore()
            val storeB = ViewModelStore()
            val storeC = ViewModelStore()
            val observed = mutableListOf<PersonalInstructionsState>()
            val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
            try {
                fun createIn(owner: ViewModelStore) =
                    ViewModelProvider(
                        owner,
                        viewModelFactory {
                            initializer {
                                PersonalInstructionsModel(service, store, identity, { true }, {})
                            }
                        },
                    )[PersonalInstructionsModel::class.java]

                val windowA = createIn(storeA)
                val windowB = createIn(storeB)
                windowA.open()
                windowB.open()
                runCurrent()

                // 1) Sibling refresh during retry backoff keeps bounded retry capped at 3 attempts.
                service.reads = 0
                service.read = { throw httpError(503) }
                windowA.refresh()
                runCurrent()
                assertEquals(1, service.reads)
                testScheduler.advanceTimeBy(1_000)
                runCurrent()
                windowB.refresh()
                testScheduler.advanceTimeBy(5_000)
                runCurrent()
                assertEquals(3, service.reads)
                assertEquals(InstructionsRead.RefreshFailed, windowB.state.read)
                assertNotNull(windowB.state.refreshFailure)

                // 2) Sibling refresh during retry backoff avoids duplicate read when attempt 2
                // succeeds.
                service.reads = 0
                service.read = {
                    if (service.reads == 1) throw httpError(503)
                    else service.saved.copy(content = "Attempt 2 fresh", version = "v2")
                }
                windowA.refresh()
                runCurrent()
                assertEquals(1, service.reads)
                testScheduler.advanceTimeBy(1_000)
                runCurrent()
                windowB.refresh()
                testScheduler.advanceTimeBy(2_000)
                runCurrent()
                assertEquals(2, service.reads)
                assertEquals("Attempt 2 fresh", windowB.state.content)
                assertEquals(InstructionsRequest.None, windowB.state.request)

                // 3) Sibling refresh absorbed into attempt 2 still hands off cleanly if windowA
                // detaches mid-attempt 2.
                val windowC = createIn(storeC)
                windowC.open()
                runCurrent()
                collector.launch { windowC.uiState.collect { observed += it } }
                val heldAttempt2 = CompletableDeferred<PersonalInstructions>()
                val heldHandoff = CompletableDeferred<PersonalInstructions>()
                service.reads = 0
                service.read = {
                    when (service.reads) {
                        1 -> throw httpError(503)
                        2 -> heldAttempt2.await()
                        else -> heldHandoff.await()
                    }
                }
                windowA.refresh()
                runCurrent()
                assertEquals(1, service.reads)
                testScheduler.advanceTimeBy(1_000)
                runCurrent()
                windowC.refresh()
                testScheduler.advanceTimeBy(2_000)
                runCurrent()
                assertEquals(2, service.reads)

                observed.clear()
                storeA.clear()
                runCurrent()
                assertEquals(3, service.reads)
                assertEquals(InstructionsRequest.Refreshing, windowC.state.request)
                assertTrue(
                    "Unexpected Failed flash on absorbed handoff: $observed",
                    observed.none {
                        it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
                    },
                )
                val _ =
                    heldHandoff.complete(
                        service.saved.copy(content = "Handed off v3", version = "v3"),
                    )
                runCurrent()
                assertEquals("Handed off v3", windowC.state.content)
                assertEquals(InstructionsPhase.Ready, windowC.state.phase)
                val _ = heldAttempt2.complete(service.saved)
            } finally {
                collector.cancel()
                try {
                    storeA.clear()
                    storeB.clear()
                    storeC.clear()
                    runCurrent()
                } finally {
                    withContext(NonCancellable) { store.close() }
                    Dispatchers.resetMain()
                }
            }
        }

    @Test
    fun multiWindowPendingRefreshAndHandoffSurviveActiveWindowOverwriteAndScopeCancel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val service = Service()
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        val storeA = ViewModelStore()
        val storeB = ViewModelStore()
        val observed = mutableListOf<PersonalInstructionsState>()
        val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        try {
            fun createIn(owner: ViewModelStore) =
                ViewModelProvider(
                    owner,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(service, store, identity, { true }, {})
                        }
                    },
                )[PersonalInstructionsModel::class.java]

            val windowA = createIn(storeA)
            val windowB = createIn(storeB)
            windowA.open()
            windowB.open()
            runCurrent()
            collector.launch { windowB.uiState.collect { observed += it } }

            // 1) Window B queues refresh, then active Window A also calls refresh and detaches;
            // Window B must still receive handoff without flashing Failed.
            val heldFirst = CompletableDeferred<PersonalInstructions>()
            val heldHandoff = CompletableDeferred<PersonalInstructions>()
            service.reads = 0
            service.read = { if (service.reads == 1) heldFirst.await() else heldHandoff.await() }
            windowA.refresh()
            runCurrent()
            windowB.refresh()
            windowA.refresh()
            observed.clear()

            storeA.clear()
            runCurrent()
            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Refreshing, windowB.state.request)
            assertTrue(
                "Unexpected Failed flash after active-window overwrite + detach: $observed",
                observed.none {
                    it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
                },
            )
            val _ =
                heldHandoff.complete(service.saved.copy(content = "Window B v2", version = "v2"))
            runCurrent()
            assertEquals("Window B v2", windowB.state.content)
            val _ = heldFirst.complete(service.saved)

            // 2) Window B absorbed into handoffs on attempt 2; active Window A queues
            // pendingRefresh,
            // then scopeA cancels directly (connA.current() == false) -> must fall back to Window
            // B.
            val scope1 = CoroutineScope(SupervisorJob() + dispatcher)
            val scope2 = CoroutineScope(SupervisorJob() + dispatcher)
            val conn1 = PersonalInstructionsOwner.Connection(service, scope1, { true }, {})
            val conn2 = PersonalInstructionsOwner.Connection(service, scope2, { true }, {})
            val owner = store.attach(identity, conn1)
            store.attach(identity, conn2)
            try {
                val heldAttempt2 = CompletableDeferred<PersonalInstructions>()
                val heldFallback = CompletableDeferred<PersonalInstructions>()
                service.reads = 0
                service.read = {
                    when (service.reads) {
                        1 -> throw httpError(503)
                        2 -> heldAttempt2.await()
                        else -> heldFallback.await()
                    }
                }
                owner.refresh(conn1)
                runCurrent()
                testScheduler.advanceTimeBy(1_000)
                runCurrent()
                owner.refresh(conn2)
                testScheduler.advanceTimeBy(2_000)
                runCurrent()
                assertEquals(2, service.reads)

                owner.refresh(conn1)
                observed.clear()
                scope1.cancel()
                runCurrent()

                assertEquals(3, service.reads)
                assertEquals(InstructionsRequest.Refreshing, owner.uiState.value.request)
                assertTrue(
                    "Unexpected Failed flash when cancelled pendingRefresh shadowed live handoff: $observed",
                    observed.none {
                        it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
                    },
                )
                val _ =
                    heldFallback.complete(
                        service.saved.copy(content = "Fallback handoff v3", version = "v3"),
                    )
                runCurrent()
                assertEquals("Fallback handoff v3", owner.uiState.value.content)
                assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
                val _ = heldAttempt2.complete(service.saved)
            } finally {
                conn1.retire()
                store.detach(identity, conn1, owner)
                conn2.retire()
                store.detach(identity, conn2, owner)
                scope1.cancel()
                scope2.cancel()
            }
        } finally {
            collector.cancel()
            try {
                storeA.clear()
                storeB.clear()
                runCurrent()
            } finally {
                withContext(NonCancellable) { store.close() }
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun joiningOpenHandsOffWithoutExtraRefreshAndSuppressedFailurePreservesHandoffs() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val service = Service()
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        val storeA = ViewModelStore()
        val storeB = ViewModelStore()
        val observed = mutableListOf<PersonalInstructionsState>()
        val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        try {
            fun createIn(owner: ViewModelStore) =
                ViewModelProvider(
                    owner,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(service, store, identity, { true }, {})
                        }
                    },
                )[PersonalInstructionsModel::class.java]

            // 1) Window B joins via open() only (and restoring = true) during an active read:
            // normal completion issues zero duplicate reads; detaching Window A hands off
            // without Failed.
            val windowA = createIn(storeA)
            val windowB = createIn(storeB)
            collector.launch { windowB.uiState.collect { observed += it } }
            val normalRead = service.holdRead()
            service.reads = 0
            windowA.open()
            runCurrent()
            windowB.open()
            windowB.open(restoring = true)
            val _ = normalRead.complete(service.saved)
            runCurrent()
            assertEquals(1, service.reads)
            assertEquals(InstructionsRequest.None, windowB.state.request)
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)

            windowA.closePanel()
            windowB.closePanel()
            testScheduler.advanceTimeBy(600_000)
            val coldA = CompletableDeferred<PersonalInstructions>()
            val coldB = CompletableDeferred<PersonalInstructions>()
            service.reads = 0
            service.read = { if (service.reads == 1) coldA.await() else coldB.await() }
            windowA.open()
            runCurrent()
            val startedAt = checkNotNull(windowA.state.initialReadStartedAt)
            windowB.open()
            observed.clear()

            storeA.clear()
            runCurrent()
            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Reading, windowB.state.request)
            assertSame(startedAt, windowB.state.initialReadStartedAt)
            assertTrue(
                "Unexpected Failed flash when joining open() took over: $observed",
                observed.none {
                    it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
                },
            )
            val _ = coldB.complete(service.saved)
            runCurrent()
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
            val _ = coldA.complete(service.saved)

            // 2) Suppressed non-terminal failure in failRead preserves live handoffs into the
            // trailing read.
            val storeA2 = ViewModelStore()
            try {
                val windowA2 = createIn(storeA2)
                windowA2.open()
                runCurrent()
                val heldAttempt2 = CompletableDeferred<PersonalInstructions>()
                val heldTrailing = CompletableDeferred<PersonalInstructions>()
                val heldTakeover = CompletableDeferred<PersonalInstructions>()
                service.reads = 0
                service.read = {
                    when (service.reads) {
                        1 -> throw httpError(503)
                        2 -> heldAttempt2.await()
                        3 -> heldTrailing.await()
                        else -> heldTakeover.await()
                    }
                }
                windowA2.refresh()
                runCurrent()
                testScheduler.advanceTimeBy(1_000)
                runCurrent()
                windowB.refresh()
                testScheduler.advanceTimeBy(2_000)
                runCurrent()
                assertEquals(2, service.reads)

                // Queue trailing refresh on windowA2, fail attempt 2 with 400 (suppressed), then
                // detach windowA2.
                windowA2.refresh()
                observed.clear()
                val _ = heldAttempt2.completeExceptionally(httpError(400))
                runCurrent()
                assertEquals(3, service.reads)
                assertEquals(InstructionsRequest.Refreshing, windowB.state.request)

                storeA2.clear()
                runCurrent()
                assertEquals(4, service.reads)
                assertEquals(InstructionsRequest.Refreshing, windowB.state.request)
                assertTrue(
                    "Unexpected Failed flash after suppressed failure + detach: $observed",
                    observed.none {
                        it.read == InstructionsRead.Failed ||
                            it.read == InstructionsRead.RefreshFailed ||
                            it.request == InstructionsRequest.None
                    },
                )
                val _ =
                    heldTakeover.complete(
                        service.saved.copy(content = "Preserved handoff v2", version = "v2"),
                    )
                runCurrent()
                assertEquals("Preserved handoff v2", windowB.state.content)
                assertEquals(InstructionsPhase.Ready, windowB.state.phase)
                val _ = heldTrailing.complete(service.saved)
            } finally {
                storeA2.clear()
            }
        } finally {
            collector.cancel()
            try {
                storeA.clear()
                storeB.clear()
                runCurrent()
            } finally {
                withContext(NonCancellable) { store.close() }
                Dispatchers.resetMain()
            }
        }
    }

    @Test
    fun cancelledNonCancellationFailuresStillRunInterruptedHandoffAndSaveRecovery() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(mainDispatcher)
        val dir = temporary.newFolder()
        val service = Service()

        // Seed a corrupt draft document so connA's store.load() throws on manualIo.
        val seedStore =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                dir,
                UnconfinedTestDispatcher(testScheduler),
                nowMillis = { testScheduler.currentTime },
            )
        seedStore
            .persist(identity, InstructionsDraft("seed", service.saved, attempted = true))
            .await()
        withContext(NonCancellable) { seedStore.close() }
        val draftFile = dir.listFiles()!!.single()
        draftFile.writeText("{corrupt")

        val pendingIo = ArrayDeque<Runnable>()
        val manualIo =
            object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    pendingIo += block
                }
            }
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                dir,
                manualIo,
                nowMillis = { testScheduler.currentTime },
            )
        val scopeA = CoroutineScope(SupervisorJob() + mainDispatcher)
        val scopeB = CoroutineScope(SupervisorJob() + mainDispatcher)
        val scopeS = CoroutineScope(SupervisorJob() + mainDispatcher)
        val connA = PersonalInstructionsOwner.Connection(service, scopeA, { true }, {})
        val connB = PersonalInstructionsOwner.Connection(service, scopeB, { true }, {})
        val connS = PersonalInstructionsOwner.Connection(service, scopeS, { true }, {})
        val owner = store.attach(identity, connA)
        store.attach(identity, connB)
        store.attach(identity, connS)
        val observed = mutableListOf<PersonalInstructionsState>()
        val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        val heldWrite = CompletableDeferred<PersonalInstructions>()
        try {
            collector.launch { owner.uiState.collect { observed += it } }

            // 1) store.load() throws on manualIo while scopeA cancels before Main resumes;
            // finally must pass interrupted = true so joining connB takes over without Idle/Failed.
            owner.open(connA, restoring = false)
            owner.open(connB, restoring = false)
            runCurrent()
            assertEquals(1, pendingIo.size)
            observed.clear()

            pendingIo.removeFirst().run()
            assertTrue(draftFile.delete())
            scopeA.cancel()
            runCurrent()

            assertEquals(InstructionsRequest.Reading, owner.uiState.value.request)
            assertEquals(1, pendingIo.size)
            assertTrue(
                "Unexpected Failed/Idle flash on cancelled store.load failure: $observed",
                observed.none {
                    it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
                },
            )
            while (pendingIo.isNotEmpty()) pendingIo.removeFirst().run()
            runCurrent()
            assertEquals(1, service.reads)
            assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)

            // 2) save() in Sending throws ApiFailure after scopeS cancels; finally must pass
            // interrupted = true so saveRejected and refreshBeforeSave are set for surviving connB.
            owner.edit(connS, "Edited before cancel")
            service.write = { _, _ -> withContext(NonCancellable) { heldWrite.await() } }
            owner.save(connS)
            while (pendingIo.isNotEmpty()) pendingIo.removeFirst().run()
            runCurrent()
            assertEquals(InstructionsRequest.Sending, owner.uiState.value.request)

            scopeS.cancel()
            val _ = heldWrite.completeExceptionally(ApiFailure.IncompatibleResponse())
            runCurrent()
            assertEquals(InstructionsRequest.None, owner.uiState.value.request)
            assertTrue(owner.uiState.value.saveRejected)

            service.updateSaved("Changed on server", "v2")
            service.write = { content, version ->
                assertEquals("v2", version)
                service.updateSaved(content = content, version = "v3")
            }
            owner.save(connB)
            runCurrent()
            while (pendingIo.isNotEmpty()) pendingIo.removeFirst().run()
            runCurrent()
            assertEquals(2, service.reads)
            assertEquals("Edited before cancel" to "v2", service.writes.last())
            assertTrue(owner.uiState.value.saveConfirmed)
            assertEquals("v3", owner.uiState.value.saved?.version)
        } finally {
            collector.cancel()
            heldWrite.cancel()
            connA.retire()
            store.detach(identity, connA, owner)
            connB.retire()
            store.detach(identity, connB, owner)
            connS.retire()
            store.detach(identity, connS, owner)
            scopeA.cancel()
            scopeB.cancel()
            scopeS.cancel()
            while (pendingIo.isNotEmpty()) pendingIo.removeFirst().run()
            withContext(NonCancellable) { store.close() }
            Dispatchers.resetMain()
        }
    }
}
