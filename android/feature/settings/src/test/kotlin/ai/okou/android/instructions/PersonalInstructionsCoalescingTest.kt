@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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
    private fun runIsolatedMainTest(
        immediate: Boolean = false,
        block: suspend TestScope.(CoroutineDispatcher) -> Unit,
    ) = runTest {
        val dispatcher =
            if (immediate) UnconfinedTestDispatcher(testScheduler)
            else StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            block(dispatcher)
        } finally {
            Dispatchers.resetMain()
        }
    }

    private suspend fun TestScope.withDraftStore(
        dispatcher: CoroutineDispatcher,
        dir: File = temporary.newFolder(),
        beforeClose: () -> Unit = {},
        block: suspend (PersonalInstructionsDraftStore) -> Unit,
    ) {
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                dir,
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        try {
            block(store)
        } finally {
            try {
                beforeClose()
            } finally {
                withContext(NonCancellable) { store.close() }
            }
        }
    }

    private data class BoundConnection(
        val scope: CoroutineScope,
        val connection: PersonalInstructionsOwner.Connection,
        val owner: PersonalInstructionsOwner,
    )

    private inner class CoalescingHarness(
        private val testScope: TestScope,
        private val mainDispatcher: CoroutineDispatcher,
        private val immediate: Boolean,
        val service: Service,
        val store: PersonalInstructionsDraftStore,
    ) {
        val observed = mutableListOf<PersonalInstructionsState>()
        private val collector = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        private val viewModelStores = mutableListOf<ViewModelStore>()
        private val connections = mutableListOf<BoundConnection>()
        private val deferreds = mutableListOf<CompletableDeferred<PersonalInstructions>>()

        fun runCurrent() {
            testScope.runCurrent()
        }

        fun settle() {
            if (!immediate) testScope.runCurrent()
        }

        fun advanceTimeBy(ms: Long) {
            testScope.testScheduler.advanceTimeBy(ms)
        }

        fun advance(ms: Long) {
            advanceTimeBy(ms)
            runCurrent()
        }

        fun deferred(): CompletableDeferred<PersonalInstructions> =
            CompletableDeferred<PersonalInstructions>().also { deferreds += it }

        fun holdRead(): CompletableDeferred<PersonalInstructions> =
            service.holdRead().also { deferreds += it }

        fun window(): Pair<ViewModelStore, PersonalInstructionsModel> {
            val owner = ViewModelStore().also { viewModelStores += it }
            val model =
                ViewModelProvider(
                    owner,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(service, store, identity, { true }, {})
                        }
                    },
                )[PersonalInstructionsModel::class.java]
            return owner to model
        }

        fun connect(authorized: () -> Boolean = { true }): BoundConnection {
            val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
            val connection = PersonalInstructionsOwner.Connection(service, scope, authorized, {})
            val owner = store.attach(identity, connection)
            return BoundConnection(scope, connection, owner).also { connections += it }
        }

        fun observe(state: StateFlow<PersonalInstructionsState>) {
            collector.launch { state.collect { observed += it } }
        }

        fun assertNoFlash(
            label: String,
            forbidden: (PersonalInstructionsState) -> Boolean = {
                it.read == InstructionsRead.Failed || it.request == InstructionsRequest.None
            },
        ) {
            assertTrue("Unexpected flash ($label): $observed", observed.none(forbidden))
        }

        fun tearDown() {
            collector.cancel()
            deferreds.forEach {
                val _ = it.complete(service.saved)
            }
            for ((_, connection, owner) in connections) {
                connection.retire()
                store.detach(identity, connection, owner)
            }
            for ((scope, _, _) in connections) {
                scope.cancel()
            }
            viewModelStores.forEach(ViewModelStore::clear)
            settle()
        }
    }

    private suspend fun TestScope.withStoreHarness(
        mainDispatcher: CoroutineDispatcher,
        immediate: Boolean = false,
        service: Service = Service(),
        storeDispatcher: CoroutineDispatcher = mainDispatcher,
        dir: File = temporary.newFolder(),
        beforeClose: () -> Unit = {},
        block: suspend CoalescingHarness.() -> Unit,
    ) {
        withDraftStore(storeDispatcher, dir, beforeClose) { store ->
            val harness = CoalescingHarness(this, mainDispatcher, immediate, service, store)
            try {
                harness.block()
            } finally {
                harness.tearDown()
            }
        }
    }

    private fun withHarness(
        immediate: Boolean = false,
        block: suspend CoalescingHarness.() -> Unit,
    ) =
        runIsolatedMainTest(immediate = immediate) { dispatcher ->
            withStoreHarness(dispatcher, immediate = immediate, block = block)
        }

    @Test
    fun initialReadStartUsesInjectedStoreClockAndCancelledScopeRetiresConnection() = withHarness {
        val (scopeA, connA, owner) = connect()
        val (scopeB, connB, _) = connect()
        val _ = holdRead()
        owner.open(connA, restoring = false)
        val startedAt = checkNotNull(owner.uiState.value.initialReadStartedAt)
        assertEquals(0.milliseconds, startedAt.elapsedNow())
        advanceTimeBy(250)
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

            // Queueing another refresh during secondCold hands off to Refreshing after it succeeds.
            val trailingCold = service.saved.copy(content = "Trailing v1", version = "v1-trailing")
            service.read = { trailingCold }
            model.refresh()
            observed.clear()
            secondCold.completeNow(service.saved)
            assertEquals(3, service.reads)
            assertEquals("Trailing v1", model.state.content)
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertEquals(InstructionsRequest.None, model.state.request)
            assertNull(model.state.initialReadStartedAt)
            assertTrue(observed.any { it.request == InstructionsRequest.Refreshing })
            assertTrue(observed.none { it.read == InstructionsRead.Failed })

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
    fun interruptedReadHandsOffWithoutFlashingFailedOnQueuedAndImmediateDispatchers() {
        for (immediate in listOf(false, true)) {
            withHarness(immediate = immediate) {
                val (storeA, windowA) = window()
                val (_, windowB) = window()
                windowA.open()
                windowB.open()
                settle()
                observe(windowB.uiState)

                // 1) Detaching windowA hands off to windowB (returning synchronously under
                // immediate).
                val heldFirst = deferred()
                val handoffValue = service.saved.copy(content = "Handed off", version = "v2")
                service.reads = 0
                service.read = { if (service.reads == 1) heldFirst.await() else handoffValue }
                windowA.refresh()
                settle()
                windowB.refresh()
                observed.clear()

                storeA.clear()
                settle()

                assertEquals("Handed off", windowB.state.content)
                assertEquals(InstructionsPhase.Ready, windowB.state.phase)
                assertEquals(InstructionsRequest.None, windowB.state.request)
                assertNoFlash("immediate=$immediate") {
                    it.read == InstructionsRead.Failed || it.phase == InstructionsPhase.Failed
                }
                val _ = heldFirst.complete(service.saved)

                // 2) Direct scope cancellation on conn1 hands off to conn2 inside catch/finish.
                val (scope1, conn1, owner) = connect()
                val (_, conn2, _) = connect()
                val held1 = deferred()
                val held2 = deferred()
                service.reads = 0
                service.read = { if (service.reads == 1) held1.await() else held2.await() }
                owner.refresh(conn1)
                settle()
                owner.refresh(conn2)
                observed.clear()

                scope1.cancel()
                settle()

                assertEquals(2, service.reads)
                assertEquals(InstructionsRequest.Refreshing, owner.uiState.value.request)
                assertNoFlash("scope cancel immediate=$immediate")
                val _ = held2.complete(service.saved.copy(content = "Recovered", version = "v3"))
                settle()
                assertEquals("Recovered", owner.uiState.value.content)
                assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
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
    fun handoffDuringUnrestoredLoadWithFreshStoreCacheStaysInLoadingWithoutReadyFlash() =
        withHarness {
            // Populate store's 10-minute confirmed cache, then detach so the next attach starts
            // unrestored.
            val (storeSeed, seed) = window()
            seed.open()
            runCurrent()
            assertEquals(service.saved, store.freshConfirmed(identity))
            storeSeed.clear()
            runCurrent()

            val (storeA, windowA) = window()
            val (_, windowB) = window()
            observe(windowB.uiState)

            val heldRead = holdRead()
            windowA.open()
            val startedAt = checkNotNull(windowA.state.initialReadStartedAt)
            windowB.open()
            windowB.refresh()
            observed.clear()

            storeA.clear()
            assertEquals(InstructionsRequest.Reading, windowB.state.request)
            assertEquals(InstructionsPhase.Loading, windowB.state.phase)
            assertSame(startedAt, windowB.state.initialReadStartedAt)
            assertNoFlash("before store.load()") {
                it.phase == InstructionsPhase.Ready || it.phase == InstructionsPhase.Failed
            }

            runCurrent()
            assertEquals(InstructionsRequest.Refreshing, windowB.state.request)
            assertEquals(service.saved, windowB.state.saved)
            val _ = heldRead.complete(service.saved.copy(content = "Fresh v2", version = "v2"))
            runCurrent()
            assertEquals("Fresh v2", windowB.state.content)
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
        }

    @Test
    fun siblingRefreshDuringRetryBackoffKeepsThreeAttemptBudgetAndStillHandsOffOnInterrupt() =
        withHarness {
            val (storeA, windowA) = window()
            val (_, windowB) = window()
            windowA.open()
            windowB.open()
            runCurrent()

            // 1) Sibling refresh during retry backoff keeps bounded retry capped at 3.
            service.reads = 0
            service.read = { throw httpError(503) }
            windowA.refresh()
            runCurrent()
            assertEquals(1, service.reads)
            advance(1_000)
            windowB.refresh()
            advance(5_000)
            assertEquals(3, service.reads)
            assertEquals(InstructionsRead.RefreshFailed, windowB.state.read)
            assertNotNull(windowB.state.refreshFailure)

            // 2) Sibling refresh during retry backoff avoids duplicate read on attempt 2.
            service.reads = 0
            service.read = {
                if (service.reads == 1) throw httpError(503)
                else service.saved.copy(content = "Attempt 2 fresh", version = "v2")
            }
            windowA.refresh()
            runCurrent()
            assertEquals(1, service.reads)
            advance(1_000)
            windowB.refresh()
            advance(2_000)
            assertEquals(2, service.reads)
            assertEquals("Attempt 2 fresh", windowB.state.content)
            assertEquals(InstructionsRequest.None, windowB.state.request)

            // 3) Sibling refresh absorbed into attempt 2 still hands off cleanly if windowA
            // detaches mid-attempt 2.
            val (_, windowC) = window()
            windowC.open()
            runCurrent()
            observe(windowC.uiState)
            val heldAttempt2 = deferred()
            val heldHandoff = deferred()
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
            advance(1_000)
            windowC.refresh()
            advance(2_000)
            assertEquals(2, service.reads)

            observed.clear()
            storeA.clear()
            runCurrent()
            assertEquals(3, service.reads)
            assertEquals(InstructionsRequest.Refreshing, windowC.state.request)
            assertNoFlash("absorbed handoff")
            val _ =
                heldHandoff.complete(service.saved.copy(content = "Handed off v3", version = "v3"))
            runCurrent()
            assertEquals("Handed off v3", windowC.state.content)
            assertEquals(InstructionsPhase.Ready, windowC.state.phase)
        }

    @Test
    fun multiWindowPendingRefreshAndHandoffSurviveActiveWindowOverwriteAndScopeCancel() =
        withHarness {
            val (storeA, windowA) = window()
            val (_, windowB) = window()
            windowA.open()
            windowB.open()
            runCurrent()
            observe(windowB.uiState)

            // 1) Window B queues refresh, then active Window A also calls refresh and detaches;
            // Window B must still receive handoff without flashing Failed.
            val heldFirst = deferred()
            val heldHandoff = deferred()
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
            assertNoFlash("active-window overwrite + detach")
            val _ =
                heldHandoff.complete(service.saved.copy(content = "Window B v2", version = "v2"))
            runCurrent()
            assertEquals("Window B v2", windowB.state.content)
            val _ = heldFirst.complete(service.saved)

            // 2) Window B absorbed into handoffs on attempt 2; active Window A queues
            // pendingRefresh, then scopeA cancels directly -> must fall back to Window B.
            val (scope1, conn1, owner) = connect()
            val (_, conn2, _) = connect()
            val heldAttempt2 = deferred()
            val heldFallback = deferred()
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
            advance(1_000)
            owner.refresh(conn2)
            advance(2_000)
            assertEquals(2, service.reads)

            owner.refresh(conn1)
            observed.clear()
            scope1.cancel()
            runCurrent()

            assertEquals(3, service.reads)
            assertEquals(InstructionsRequest.Refreshing, owner.uiState.value.request)
            assertNoFlash("cancelled pendingRefresh shadowed live handoff")
            val _ =
                heldFallback.complete(
                    service.saved.copy(content = "Fallback handoff v3", version = "v3"),
                )
            runCurrent()
            assertEquals("Fallback handoff v3", owner.uiState.value.content)
            assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
        }

    @Test
    fun joiningOpenHandsOffWithoutExtraRefreshAndSuppressedFailurePreservesHandoffs() =
        withHarness {
            // 1) Window B joins via open() only (and restoring = true) during an active read:
            // normal completion issues zero duplicate reads; detaching Window A hands off without
            // Failed.
            val (storeA, windowA) = window()
            val (_, windowB) = window()
            observe(windowB.uiState)
            val normalRead = holdRead()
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
            advanceTimeBy(600_000)
            val coldA = deferred()
            val coldB = deferred()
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
            assertNoFlash("joining open() takeover")
            val _ = coldB.complete(service.saved)
            runCurrent()
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
            val _ = coldA.complete(service.saved)

            // 2) Suppressed non-terminal failure in failRead preserves live handoffs into the
            // trailing read.
            val (storeA2, windowA2) = window()
            windowA2.open()
            runCurrent()
            val heldAttempt2 = deferred()
            val heldTrailing = deferred()
            val heldTakeover = deferred()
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
            advance(1_000)
            windowB.refresh()
            advance(2_000)
            assertEquals(2, service.reads)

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
            assertNoFlash("suppressed failure + detach") {
                it.read == InstructionsRead.Failed ||
                    it.read == InstructionsRead.RefreshFailed ||
                    it.request == InstructionsRequest.None
            }
            val _ =
                heldTakeover.complete(
                    service.saved.copy(content = "Preserved handoff v2", version = "v2"),
                )
            runCurrent()
            assertEquals("Preserved handoff v2", windowB.state.content)
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
        }

    @Test
    fun cancelledNonCancellationFailuresStillRunInterruptedHandoffAndSaveRecovery() =
        runIsolatedMainTest { mainDispatcher ->
            val dir = temporary.newFolder()
            val service = Service()

            // Seed a corrupt draft document so connA's store.load() throws on manualIo.
            withDraftStore(UnconfinedTestDispatcher(testScheduler), dir) { seedStore ->
                seedStore
                    .persist(identity, InstructionsDraft("seed", service.saved, attempted = true))
                    .await()
            }
            val draftFile = dir.listFiles()!!.single()
            draftFile.writeText("{corrupt")

            val pendingIo = ArrayDeque<Runnable>()
            val manualIo =
                object : CoroutineDispatcher() {
                    override fun dispatch(context: CoroutineContext, block: Runnable) {
                        pendingIo += block
                    }
                }
            withStoreHarness(
                mainDispatcher,
                service = service,
                storeDispatcher = manualIo,
                dir = dir,
                beforeClose = {
                    while (pendingIo.isNotEmpty()) pendingIo.removeFirst().run()
                },
            ) {
                val (scopeA, connA, owner) = connect()
                val (_, connB, _) = connect()
                val (scopeS, connS, _) = connect()
                observe(owner.uiState)
                val heldWrite = deferred()

                // 1) store.load() throws on manualIo while scopeA cancels before Main resumes;
                // finally must pass interrupted = true so joining connB takes over cleanly.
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
                assertNoFlash("cancelled store.load failure")
                while (pendingIo.isNotEmpty()) pendingIo.removeFirst().run()
                runCurrent()
                assertEquals(1, service.reads)
                assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)

                // 2) save() in Sending throws ApiFailure after scopeS cancels; finally must pass
                // interrupted = true so saveRejected and refreshBeforeSave are set.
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
            }
        }

    @Test
    fun deauthorizedActiveConnectionHandsOffReadAndPreservesSendingSaveRecovery() = withHarness {
        var authorizedA = true
        var authorizedS = true
        val (_, connA, owner) = connect { authorizedA }
        val (_, connB, _) = connect()
        val (_, connS, _) = connect { authorizedS }
        observe(owner.uiState)
        val heldRetryable = deferred()
        val heldNonRetryable = deferred()
        val heldWrite = deferred()

        // 1) authorized() flips false on connA (scope still active) before retryable 503 fails ->
        // retryBoundedRead returns null, finally must hand off to connB.
        service.read = { if (service.reads == 1) heldRetryable.await() else service.saved }
        owner.open(connA, restoring = false)
        owner.open(connB, restoring = false)
        runCurrent()
        observed.clear()

        authorizedA = false
        val _ = heldRetryable.completeExceptionally(httpError(503))
        runCurrent()
        assertEquals(2, service.reads)
        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
        assertNoFlash("retryable deauth handoff") {
            it.read == InstructionsRead.Failed || it.phase == InstructionsPhase.Idle
        }

        // 2) authorized() flips false on connA2 before non-retryable 400 fails -> failRead returns
        // early, finally must hand off to joining connB.
        var authorizedA2 = true
        val (_, connA2, _) = connect { authorizedA2 }
        owner.closePanel(connB)
        advanceTimeBy(600_000)
        service.reads = 0
        service.read = { if (service.reads == 1) heldNonRetryable.await() else service.saved }
        owner.open(connA2, restoring = false)
        owner.open(connB, restoring = false)
        runCurrent()
        observed.clear()

        authorizedA2 = false
        val _ = heldNonRetryable.completeExceptionally(httpError(400))
        runCurrent()
        assertEquals(2, service.reads)
        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
        assertNoFlash("non-retryable deauth handoff") {
            it.read == InstructionsRead.Failed || it.phase == InstructionsPhase.Idle
        }

        // 3) authorized() flips false on connS during Sending write failure -> rejectSave returns
        // early, finally must mark saveRejected + refreshBeforeSave.
        owner.edit(connS, "Edited before deauth")
        service.write = { _, _ -> heldWrite.await() }
        owner.save(connS)
        runCurrent()
        assertEquals(InstructionsRequest.Sending, owner.uiState.value.request)

        authorizedS = false
        val _ = heldWrite.completeExceptionally(networkError("response lost"))
        runCurrent()
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)
        assertTrue(owner.uiState.value.saveRejected)

        service.updateSaved("Updated on server", "v2")
        service.reads = 0
        service.read = { service.saved }
        service.write = { content, version ->
            assertEquals("v2", version)
            service.updateSaved(content = content, version = "v3")
        }
        owner.save(connB)
        runCurrent()
        assertEquals(1, service.reads)
        assertEquals("Edited before deauth" to "v2", service.writes.last())
        assertTrue(owner.uiState.value.saveConfirmed)
        assertEquals("v3", owner.uiState.value.saved?.version)
    }

    @Test
    fun trailingRefreshInterruptHandsBackToOriginatingOpenWindowOnlyIfStillOpen() = withHarness {
        val (_, windowA) = window()
        val (storeB, windowB) = window()
        windowA.open()
        windowB.open()
        runCurrent()
        observe(windowA.uiState)

        // 1) Window A starts refresh, Window B queues trailing refresh, Window A's read succeeds ->
        // trailing opB starts on Window B with Window A in handoffs; detaching Window B hands back
        // to still-open Window A without Failed flash.
        val heldA = deferred()
        val heldB = deferred()
        val heldHandback = deferred()
        service.reads = 0
        service.read = {
            when (service.reads) {
                1 -> heldA.await()
                2 -> heldB.await()
                else -> heldHandback.await()
            }
        }
        windowA.refresh()
        runCurrent()
        windowB.refresh()
        observed.clear()

        val _ = heldA.complete(service.saved.copy(content = "First v2", version = "v2"))
        runCurrent()
        assertEquals(2, service.reads)
        assertEquals(InstructionsRequest.Refreshing, windowA.state.request)

        storeB.clear()
        runCurrent()
        assertEquals(3, service.reads)
        assertEquals(InstructionsRequest.Refreshing, windowA.state.request)
        assertNoFlash("handing back to Window A")
        val _ = heldHandback.complete(service.saved.copy(content = "Handback v3", version = "v3"))
        runCurrent()
        assertEquals("Handback v3", windowA.state.content)
        assertEquals(InstructionsPhase.Ready, windowA.state.phase)
        val _ = heldB.complete(service.saved)

        // 2) If Window A closed its panel before its read switched to Window C's trailing refresh,
        // detaching Window C must NOT hand back to closed Window A.
        val (storeC, windowC) = window()
        windowC.open()
        runCurrent()
        val heldA2 = deferred()
        val heldC = deferred()
        service.reads = 0
        service.read = { if (service.reads == 1) heldA2.await() else heldC.await() }
        windowA.refresh()
        runCurrent()
        windowC.refresh()
        windowA.closePanel()
        val _ = heldA2.complete(service.saved)
        runCurrent()
        assertEquals(2, service.reads)

        storeC.clear()
        runCurrent()
        assertEquals(2, service.reads)
        assertEquals(InstructionsRead.Failed, windowA.state.read)
        assertEquals(InstructionsRequest.None, windowA.state.request)
    }

    @Test
    fun preExecutionScopeCancelHandsOffQueuedOpenAndUnfreezesQueuedSave() = withHarness {
        val (scopeA, connA, owner) = connect()
        val (_, connB, _) = connect()
        val (scopeC, connC, _) = connect()
        val (scopeD, connD, _) = connect()
        observe(owner.uiState)

        // 1) Pre-execution scopeA.cancel() before runCurrent() hands off queued open to joining
        // connB without flashing Failed or deadlocking.
        val heldHandoff = holdRead()
        owner.open(connA, restoring = false)
        val startedAt = checkNotNull(owner.uiState.value.initialReadStartedAt)
        owner.open(connB, restoring = false)
        observed.clear()

        scopeA.cancel()
        runCurrent()
        assertEquals(1, service.reads)
        assertEquals(InstructionsRequest.Reading, owner.uiState.value.request)
        assertSame(startedAt, owner.uiState.value.initialReadStartedAt)
        assertNoFlash("pre-execution open cancel")

        val _ = heldHandoff.complete(service.saved)
        runCurrent()
        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
        assertEquals(service.saved.content, owner.uiState.value.content)
        assertNoFlash("settling pre-execution handoff") { it.read == InstructionsRead.Failed }
        service.read = { service.saved }

        // 2) Pre-execution scopeC.cancel() before runCurrent() unfreezes queued save in Preparing,
        // restores the pre-save draft, and lets connB save cleanly.
        owner.open(connC, restoring = false)
        runCurrent()
        owner.edit(connC, "Queued edit before cancel")
        val expectedDraft = checkNotNull(owner.uiState.value.draft)
        assertFalse(expectedDraft.attempted)
        owner.save(connC)
        assertEquals(InstructionsRequest.Preparing, owner.uiState.value.request)

        scopeC.cancel()
        runCurrent()
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)
        assertEquals(expectedDraft, owner.uiState.value.draft)
        assertEquals(InstructionsPersistence.Durable, owner.uiState.value.persistence)
        assertTrue(service.writes.isEmpty())

        owner.save(connB)
        runCurrent()
        assertEquals(1, service.writes.size)
        assertTrue(owner.uiState.value.saveConfirmed)
        assertEquals("Queued edit before cancel", owner.uiState.value.content)

        // 3) Solo pre-execution scopeD.cancel() with no joining window resets to Failed/None so a
        // later open can recover cleanly.
        owner.closePanel(connB, clearFeedback = true)
        owner.closePanel(connC, clearFeedback = true)
        advanceTimeBy(600_000)
        owner.open(connD, restoring = false)
        assertEquals(InstructionsRequest.Reading, owner.uiState.value.request)

        scopeD.cancel()
        runCurrent()
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)
        assertEquals(InstructionsRead.Failed, owner.uiState.value.read)
        assertNull(owner.uiState.value.initialReadStartedAt)

        owner.open(connB, restoring = false)
        runCurrent()
        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
    }
}
