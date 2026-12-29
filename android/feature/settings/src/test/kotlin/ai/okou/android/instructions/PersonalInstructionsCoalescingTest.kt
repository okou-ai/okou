@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.instructions

import ai.okou.android.api.*
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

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

        inline fun runStep(action: () -> Unit) {
            action()
            runCurrent()
        }

        fun runCurrent() = testScope.runCurrent()

        fun settle() {
            if (!immediate) testScope.runCurrent()
        }

        fun advanceTimeBy(ms: Long) = testScope.testScheduler.advanceTimeBy(ms)

        fun advance(ms: Long) {
            advanceTimeBy(ms)
            runCurrent()
        }

        fun deferred(): CompletableDeferred<PersonalInstructions> =
            CompletableDeferred<PersonalInstructions>().also { deferreds += it }

        fun holdRead(): CompletableDeferred<PersonalInstructions> =
            service.holdRead().also { deferreds += it }

        fun CompletableDeferred<PersonalInstructions>.completeNow(
            value: PersonalInstructions = service.saved,
        ) {
            val _ = complete(value)
            settle()
        }

        fun CompletableDeferred<PersonalInstructions>.completeVersion(
            content: String,
            version: String,
        ) = completeNow(service.saved.copy(content = content, version = version))

        fun CompletableDeferred<PersonalInstructions>.failNow(error: Throwable) {
            val _ = completeExceptionally(error)
            settle()
        }

        fun window(
            foreground: () -> Boolean = { true },
        ): Pair<ViewModelStore, PersonalInstructionsModel> {
            val owner = ViewModelStore().also { viewModelStores += it }
            val model =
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
                                foreground = foreground,
                            )
                        }
                    },
                )[PersonalInstructionsModel::class.java]
            return owner to model
        }

        fun openWindow(): Pair<ViewModelStore, PersonalInstructionsModel> =
            window().also { (_, model) ->
                model.open()
                settle()
            }

        fun PersonalInstructionsModel.refreshNow() {
            refresh()
            settle()
        }

        fun queueReads(vararg reads: suspend () -> PersonalInstructions) {
            service.reads = 0
            service.read = { reads[(service.reads - 1).coerceAtMost(reads.lastIndex)]() }
        }

        fun stageRetryBackoffAttempt2(startRefresh: () -> Unit, joinRefresh: () -> Unit) {
            runStep { startRefresh() }
            assertEquals(1, service.reads)
            advance(1_000)
            joinRefresh()
            advance(2_000)
            assertEquals(2, service.reads)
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
        ) = assertTrue("Unexpected flash ($label): $observed", observed.none(forbidden))

        fun tearDown() {
            collector.cancel()
            deferreds.forEach {
                val _ = it.complete(service.saved)
            }
            for ((_, connection, owner) in connections) {
                connection.retire()
                store.detach(identity, connection, owner)
            }
            for ((scope, _, _) in connections) scope.cancel()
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
    ): Unit =
        withDraftStore(storeDispatcher, dir, beforeClose) { store ->
            val harness = CoalescingHarness(this, mainDispatcher, immediate, service, store)
            try {
                harness.block()
            } finally {
                harness.tearDown()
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

        runStep { scopeA.cancel() }
        assertFalse(connA.current())
        assertEquals(1, service.reads)
        assertEquals(InstructionsRead.Failed, owner.uiState.value.read)
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)

        runStep { owner.refresh(connB) }
        assertEquals(1, service.reads)
    }

    @Test
    fun overlappingRefreshesCoalesceAndSuppressNonTerminalFailureUntilTrailingSettles() =
        withHarness {
            val firstCold = deferred()
            val secondCold = deferred()
            queueReads({ firstCold.await() }, { secondCold.await() })

            val (_, model) = window()
            observe(model.uiState)
            runStep { model.open() }
            val startedAt = checkNotNull(model.state.initialReadStartedAt)
            model.refresh()
            firstCold.failNow(httpError(400))

            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Reading, model.state.request)
            assertSame(startedAt, model.state.initialReadStartedAt)
            assertTrue(observed.none { it.read == InstructionsRead.Failed })

            // Queueing another refresh during secondCold hands off to Refreshing after it succeeds.
            val trailingCold = service.saved.copy(content = "Trailing v1", version = "v1-trailing")
            service.read = { trailingCold }
            model.refresh()
            observed.clear()
            secondCold.completeNow()
            assertEquals(3, service.reads)
            assertEquals("Trailing v1", model.state.content)
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertEquals(InstructionsRequest.None, model.state.request)
            assertNull(model.state.initialReadStartedAt)
            assertTrue(observed.any { it.request == InstructionsRequest.Refreshing })
            assertTrue(observed.none { it.read == InstructionsRead.Failed })

            observed.clear()
            val firstWarm = deferred()
            val secondWarm = deferred()
            queueReads({ firstWarm.await() }, { secondWarm.await() })
            model.refreshNow()
            model.refresh()
            firstWarm.failNow(httpError(400))

            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Refreshing, model.state.request)
            assertNull(model.state.refreshFailure)
            assertTrue(observed.none { it.read == InstructionsRead.RefreshFailed })

            secondWarm.completeVersion("Coalesced", "v2")
            assertEquals("Coalesced", model.state.content)
            assertNull(model.state.refreshFailure)

            service.read = { throw httpError(400) }
            model.refreshNow()
            assertEquals(InstructionsRead.RefreshFailed, model.state.read)
            assertNotNull(model.state.refreshFailure)
        }

    @Test
    fun interruptedReadHandsOffWithoutFlashingFailedOnQueuedAndImmediateDispatchers() {
        for (immediate in listOf(false, true)) {
            withHarness(immediate = immediate) {
                val (storeA, windowA) = openWindow()
                val (_, windowB) = openWindow()
                observe(windowB.uiState)

                // 1) Detaching windowA hands off to windowB (returning synchronously under
                // immediate).
                val heldFirst = deferred()
                val handoffValue = service.saved.copy(content = "Handed off", version = "v2")
                queueReads({ heldFirst.await() }, { handoffValue })
                windowA.refreshNow()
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
                queueReads({ held1.await() }, { held2.await() })
                owner.refresh(conn1)
                settle()
                owner.refresh(conn2)
                observed.clear()

                scope1.cancel()
                settle()

                assertEquals(2, service.reads)
                assertEquals(InstructionsRequest.Refreshing, owner.uiState.value.request)
                assertNoFlash("scope cancel immediate=$immediate")
                held2.completeVersion("Recovered", "v3")
                assertEquals("Recovered", owner.uiState.value.content)
                assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
            }
        }
    }

    @Test
    fun closePanelEvictionAndSaveClearQueuedRefresh() = check {
        val windowA = openModel()
        val windowB = create()
        windowB.openNow()

        // closePanel on the queued window clears pendingRefresh without disturbing another window.
        val first = service.holdRead()
        service.reads = 0
        windowA.refreshNow()
        windowB.refresh()
        windowB.closePanel()
        first.completeNow(service.saved.copy(version = "v2"))
        assertEquals(1, service.reads)

        // Closing windowA does not wipe windowB's queued refresh.
        windowB.openNow()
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
    fun noticesDuringSaveWaitForTheReceiptThenReadOnceForTheOpenPanel() = withHarness {
        val (_, connection, owner) = connect()
        runStep { owner.open(connection, restoring = false) }
        val receipt = deferred()
        service.write = { _, _ -> receipt.await() }
        owner.edit(connection, "Mine")
        runStep { owner.save(connection) }
        assertEquals(InstructionsRequest.Sending, owner.uiState.value.request)
        repeat(3) { owner.refreshFromForeground(connection) }
        runCurrent()
        assertEquals(1, service.reads)
        assertEquals("Mine", owner.uiState.value.content)

        val saved = service.updateSaved("Mine", "v2")
        service.updateSaved("Later edit", "v3")
        receipt.completeNow(saved)
        assertEquals(2, service.reads)
        assertEquals("Later edit", owner.uiState.value.content)
        assertTrue(owner.uiState.value.saveConfirmed)
        assertEquals(listOf("Mine" to "v1"), service.writes)
    }

    @Test
    fun saveInterruptingANoticeReadStillFetchesTheConflictingVersion() = withHarness {
        val (_, model) = openWindow()
        model.edit("My edit")
        val held = deferred()
        service.updateSaved("Changed on Web", "v2")
        queueReads({ held.await() }, { service.saved })
        runStep { model.refreshFromForeground() }
        assertEquals(1, service.reads)

        runStep { model.save() }
        val state = model.uiState.value
        assertTrue(state.saveRejected)
        assertEquals("My edit", state.content)
        assertEquals("v2", state.saved?.version)
        assertEquals(2, service.reads)
        assertEquals(listOf("My edit" to "v1"), service.writes)
        assertTrue(model.discardEdits(state.draftRevision))
        assertEquals("Changed on Web", model.uiState.value.content)
    }

    @Test
    fun retiringTheWriterKeepsTheNoticeQueuedByAnotherWindow() = withHarness {
        val (_, observer) = openWindow()
        val (window, writer) = openWindow()
        val receipt = deferred()
        service.write = { _, _ -> receipt.await() }
        writer.edit("My edit")
        runStep { writer.save() }
        assertEquals(InstructionsRequest.Sending, writer.uiState.value.request)
        service.updateSaved("Changed on Web", "v2")
        runStep { observer.refreshFromForeground() }
        assertEquals(2, service.reads)

        runStep { window.clear() }
        val state = observer.uiState.value
        assertEquals(3, service.reads)
        assertEquals("v2", state.saved?.version)
        assertEquals("My edit", state.content)
        assertTrue(state.saveRejected)
        assertEquals(listOf("My edit" to "v1"), service.writes)
    }

    @Test
    fun postSaveReadMovesOnlyToAForegroundWindowWhenItsReaderRetires() {
        for (backgrounded in listOf(false, true)) withHarness {
            val (writerWindow, writer) = openWindow()
            var visible = true
            val (_, observer) = window { visible }
            runStep { observer.open() }
            val receipt = deferred()
            val held = deferred()
            service.write = { _, _ -> receipt.await() }
            writer.edit("My edit")
            runStep { writer.save() }
            writer.refreshFromForeground()
            observer.refreshFromForeground()
            queueReads({ held.await() }, { service.saved })
            val saved = service.updateSaved("My edit", "v2")
            service.updateSaved("Later edit", "v3")
            receipt.completeNow(saved)
            assertEquals(1, service.reads)
            assertEquals("My edit", observer.uiState.value.content)

            visible = !backgrounded
            runStep { writerWindow.clear() }
            if (backgrounded) {
                assertEquals(1, service.reads)
                visible = true
                runStep { observer.refreshFromForeground() }
            }
            assertEquals(2, service.reads)
            assertEquals("Later edit", observer.uiState.value.content)
            assertEquals(listOf("My edit" to "v1"), service.writes)
        }
    }

    @Test
    fun resumingDuringAConflictingSaveKeepsTheDraftAndRefreshesItsBaseline() = withHarness {
        val (_, model) = openWindow()
        val receipt = deferred()
        service.write = { _, _ -> receipt.await() }
        model.edit("Keep my draft")
        runStep { model.save() }
        service.updateSaved("Changed on Web", "v2")
        model.refreshFromForeground()
        receipt.failNow(httpError(409))

        val state = model.uiState.value
        assertEquals("Keep my draft", state.content)
        assertTrue(state.saveRejected)
        assertEquals("v2", state.saved?.version)
        assertTrue(model.discardEdits(state.draftRevision))
        assertEquals("Changed on Web", model.uiState.value.content)
        assertEquals(listOf("Keep my draft" to "v1"), service.writes)
    }

    @Test
    fun aClosedPanelOrAccessDenialDropsTheNoticeReceivedDuringSave() = withHarness {
        val (_, connection, owner) = connect()
        runStep { owner.open(connection, restoring = false) }
        val receipt = deferred()
        service.write = { _, _ -> receipt.await() }
        owner.edit(connection, "First")
        runStep { owner.save(connection) }
        owner.refreshFromForeground(connection)
        owner.closePanel(connection)
        receipt.completeNow(service.updateSaved("First", "v2"))
        assertEquals(1, service.reads)
        assertEquals("First", owner.uiState.value.saved?.content)

        runStep { owner.open(connection, restoring = false) }
        val denied = deferred()
        service.write = { _, _ -> denied.await() }
        owner.edit(connection, "Second")
        runStep { owner.save(connection) }
        owner.refreshFromForeground(connection)
        denied.failNow(httpError(403))
        assertEquals(2, service.reads)
        assertEquals(InstructionsRead.Unavailable, owner.uiState.value.read)
        assertNull(owner.uiState.value.saved)
        assertEquals("Second", owner.uiState.value.draft?.content)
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
            )
                expectedSessionFailures++
            assertEquals(expectedSessionFailures, failures.size)
        }
    }

    @Test
    fun handoffDuringUnrestoredLoadWithFreshStoreCacheStaysInLoadingWithoutReadyFlash() =
        withHarness {
            // Populate store's 10-minute confirmed cache, then detach so the next attach starts
            // unrestored.
            val (storeSeed, _) = openWindow()
            assertEquals(service.saved, store.freshConfirmed(identity))
            runStep { storeSeed.clear() }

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
            heldRead.completeVersion("Fresh v2", "v2")
            assertEquals("Fresh v2", windowB.state.content)
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
        }

    @Test
    fun siblingRefreshDuringRetryBackoffKeepsThreeAttemptBudgetAndStillHandsOffOnInterrupt() =
        withHarness {
            val (storeA, windowA) = openWindow()
            val (_, windowB) = openWindow()

            // 1) Sibling refresh during retry backoff keeps bounded retry capped at 3.
            queueReads({ throw httpError(503) })
            windowA.refreshNow()
            assertEquals(1, service.reads)
            advance(1_000)
            windowB.refresh()
            advance(5_000)
            assertEquals(3, service.reads)
            assertEquals(InstructionsRead.RefreshFailed, windowB.state.read)
            assertNotNull(windowB.state.refreshFailure)

            // 2) Sibling refresh during retry backoff avoids duplicate read on attempt 2.
            queueReads(
                { throw httpError(503) },
                { service.saved.copy(content = "Attempt 2 fresh", version = "v2") },
            )
            stageRetryBackoffAttempt2(windowA::refresh, windowB::refresh)
            assertEquals("Attempt 2 fresh", windowB.state.content)
            assertEquals(InstructionsRequest.None, windowB.state.request)

            // 3) Sibling refresh absorbed into attempt 2 still hands off cleanly if windowA
            // detaches mid-attempt 2.
            val (_, windowC) = openWindow()
            observe(windowC.uiState)
            val heldAttempt2 = deferred()
            val heldHandoff = deferred()
            queueReads({ throw httpError(503) }, { heldAttempt2.await() }, { heldHandoff.await() })
            stageRetryBackoffAttempt2(windowA::refresh, windowC::refresh)

            observed.clear()
            runStep { storeA.clear() }
            assertEquals(3, service.reads)
            assertEquals(InstructionsRequest.Refreshing, windowC.state.request)
            assertNoFlash("absorbed handoff")
            heldHandoff.completeVersion("Handed off v3", "v3")
            assertEquals("Handed off v3", windowC.state.content)
            assertEquals(InstructionsPhase.Ready, windowC.state.phase)
        }

    @Test
    fun multiWindowPendingRefreshAndHandoffSurviveActiveWindowOverwriteAndScopeCancel() =
        withHarness {
            val (storeA, windowA) = openWindow()
            val (_, windowB) = openWindow()
            observe(windowB.uiState)

            // 1) Window B queues refresh, then active Window A also calls refresh and detaches;
            // Window B must still receive handoff without flashing Failed.
            val heldFirst = deferred()
            val heldHandoff = deferred()
            queueReads({ heldFirst.await() }, { heldHandoff.await() })
            windowA.refreshNow()
            windowB.refresh()
            windowA.refresh()
            observed.clear()

            runStep { storeA.clear() }
            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Refreshing, windowB.state.request)
            assertNoFlash("active-window overwrite + detach")
            heldHandoff.completeVersion("Window B v2", "v2")
            assertEquals("Window B v2", windowB.state.content)
            val _ = heldFirst.complete(service.saved)

            // 2) Window B absorbed into handoffs on attempt 2; active Window A queues
            // pendingRefresh, then scopeA cancels directly -> must fall back to Window B.
            val (scope1, conn1, owner) = connect()
            val (_, conn2, _) = connect()
            val heldAttempt2 = deferred()
            val heldFallback = deferred()
            queueReads({ throw httpError(503) }, { heldAttempt2.await() }, { heldFallback.await() })
            stageRetryBackoffAttempt2({ owner.refresh(conn1) }, { owner.refresh(conn2) })

            owner.refresh(conn1)
            observed.clear()
            runStep { scope1.cancel() }

            assertEquals(3, service.reads)
            assertEquals(InstructionsRequest.Refreshing, owner.uiState.value.request)
            assertNoFlash("cancelled pendingRefresh shadowed live handoff")
            heldFallback.completeVersion("Fallback handoff v3", "v3")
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
            runStep { windowA.open() }
            windowB.open()
            windowB.open(restoring = true)
            normalRead.completeNow()
            assertEquals(1, service.reads)
            assertEquals(InstructionsRequest.None, windowB.state.request)
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)

            windowA.closePanel()
            windowB.closePanel()
            advanceTimeBy(600_000)
            val coldA = deferred()
            val coldB = deferred()
            queueReads({ coldA.await() }, { coldB.await() })
            runStep { windowA.open() }
            val startedAt = checkNotNull(windowA.state.initialReadStartedAt)
            windowB.open()
            observed.clear()

            runStep { storeA.clear() }
            assertEquals(2, service.reads)
            assertEquals(InstructionsRequest.Reading, windowB.state.request)
            assertSame(startedAt, windowB.state.initialReadStartedAt)
            assertNoFlash("joining open() takeover")
            coldB.completeNow()
            assertEquals(InstructionsPhase.Ready, windowB.state.phase)
            val _ = coldA.complete(service.saved)

            // 2) Suppressed non-terminal failure in failRead preserves live handoffs into the
            // trailing read.
            val (storeA2, windowA2) = openWindow()
            val heldAttempt2 = deferred()
            val heldTrailing = deferred()
            val heldTakeover = deferred()
            queueReads(
                { throw httpError(503) },
                { heldAttempt2.await() },
                { heldTrailing.await() },
                { heldTakeover.await() },
            )
            stageRetryBackoffAttempt2(windowA2::refresh, windowB::refresh)

            windowA2.refresh()
            observed.clear()
            heldAttempt2.failNow(httpError(400))
            assertEquals(3, service.reads)
            assertEquals(InstructionsRequest.Refreshing, windowB.state.request)

            runStep { storeA2.clear() }
            assertEquals(4, service.reads)
            assertEquals(InstructionsRequest.Refreshing, windowB.state.request)
            assertNoFlash("suppressed failure + detach") {
                it.read == InstructionsRead.Failed ||
                    it.read == InstructionsRead.RefreshFailed ||
                    it.request == InstructionsRequest.None
            }
            heldTakeover.completeVersion("Preserved handoff v2", "v2")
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
                runStep { owner.open(connB, restoring = false) }
                assertEquals(1, pendingIo.size)
                observed.clear()

                pendingIo.removeFirst().run()
                assertTrue(draftFile.delete())
                runStep { scopeA.cancel() }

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
                heldWrite.failNow(ApiFailure.IncompatibleResponse())
                assertEquals(InstructionsRequest.None, owner.uiState.value.request)
                assertTrue(owner.uiState.value.saveRejected)

                service.updateSaved("Changed on server", "v2")
                service.write = { content, version ->
                    assertEquals("v2", version)
                    service.updateSaved(content = content, version = "v3")
                }
                runStep { owner.save(connB) }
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
        val (_, connB, owner) = connect()
        var authorizedS = true
        val (_, connS, _) = connect { authorizedS }
        observe(owner.uiState)

        // 1-2) authorized() flips false on active connection before retryable (503) or
        // non-retryable (400) failure -> finally must hand off to joining connB without flashing.
        val cases = listOf(503 to "retryable deauth handoff", 400 to "non-retryable deauth handoff")
        for ((index, case) in cases.withIndex()) {
            val (status, label) = case
            if (index > 0) {
                owner.closePanel(connB)
                advanceTimeBy(600_000)
            }
            var authorizedA = true
            val (_, connA, _) = connect { authorizedA }
            val held = deferred()
            queueReads({ held.await() }, { service.saved })
            owner.open(connA, restoring = false)
            runStep { owner.open(connB, restoring = false) }
            observed.clear()

            authorizedA = false
            held.failNow(httpError(status))
            assertEquals(2, service.reads)
            assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
            assertNoFlash(label) {
                it.read == InstructionsRead.Failed || it.phase == InstructionsPhase.Idle
            }
        }

        // 3) authorized() flips false on connS during Sending write failure -> rejectSave returns
        // early, finally must mark saveRejected + refreshBeforeSave.
        val heldWrite = deferred()
        owner.edit(connS, "Edited before deauth")
        service.write = { _, _ -> heldWrite.await() }
        runStep { owner.save(connS) }
        assertEquals(InstructionsRequest.Sending, owner.uiState.value.request)

        authorizedS = false
        heldWrite.failNow(networkError("response lost"))
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)
        assertTrue(owner.uiState.value.saveRejected)

        service.updateSaved("Updated on server", "v2")
        service.reads = 0
        service.read = { service.saved }
        service.write = { content, version ->
            assertEquals("v2", version)
            service.updateSaved(content = content, version = "v3")
        }
        runStep { owner.save(connB) }
        assertEquals(1, service.reads)
        assertEquals("Edited before deauth" to "v2", service.writes.last())
        assertTrue(owner.uiState.value.saveConfirmed)
        assertEquals("v3", owner.uiState.value.saved?.version)
    }

    @Test
    fun trailingRefreshInterruptHandsBackToOriginatingOpenWindowOnlyIfStillOpen() = withHarness {
        val (_, windowA) = openWindow()
        val (storeB, windowB) = openWindow()
        observe(windowA.uiState)

        // 1) Window A starts refresh, Window B queues trailing refresh, Window A's read succeeds ->
        // trailing opB starts on Window B with Window A in handoffs; detaching Window B hands back
        // to still-open Window A without Failed flash.
        val heldA = deferred()
        val heldB = deferred()
        val heldHandback = deferred()
        queueReads({ heldA.await() }, { heldB.await() }, { heldHandback.await() })
        windowA.refreshNow()
        windowB.refresh()
        observed.clear()

        heldA.completeVersion("First v2", "v2")
        assertEquals(2, service.reads)
        assertEquals(InstructionsRequest.Refreshing, windowA.state.request)

        runStep { storeB.clear() }
        assertEquals(3, service.reads)
        assertEquals(InstructionsRequest.Refreshing, windowA.state.request)
        assertNoFlash("handing back to Window A")
        heldHandback.completeVersion("Handback v3", "v3")
        assertEquals("Handback v3", windowA.state.content)
        assertEquals(InstructionsPhase.Ready, windowA.state.phase)
        val _ = heldB.complete(service.saved)

        // 2) If Window A closed its panel before its read switched to Window C's trailing refresh,
        // detaching Window C must NOT hand back to closed Window A.
        val (storeC, windowC) = openWindow()
        val heldA2 = deferred()
        val heldC = deferred()
        queueReads({ heldA2.await() }, { heldC.await() })
        windowA.refreshNow()
        windowC.refresh()
        windowA.closePanel()
        heldA2.completeNow()
        assertEquals(2, service.reads)

        runStep { storeC.clear() }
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

        runStep { scopeA.cancel() }
        assertEquals(1, service.reads)
        assertEquals(InstructionsRequest.Reading, owner.uiState.value.request)
        assertSame(startedAt, owner.uiState.value.initialReadStartedAt)
        assertNoFlash("pre-execution open cancel")

        heldHandoff.completeNow()
        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
        assertEquals(service.saved.content, owner.uiState.value.content)
        assertNoFlash("settling pre-execution handoff") { it.read == InstructionsRead.Failed }
        service.read = { service.saved }

        // 2) Pre-execution scopeC.cancel() before runCurrent() unfreezes queued save in Preparing,
        // restores the pre-save draft, and lets connB save cleanly.
        runStep { owner.open(connC, restoring = false) }
        owner.edit(connC, "Queued edit before cancel")
        val expectedDraft = checkNotNull(owner.uiState.value.draft)
        assertFalse(expectedDraft.attempted)
        owner.save(connC)
        assertEquals(InstructionsRequest.Preparing, owner.uiState.value.request)

        runStep { scopeC.cancel() }
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)
        assertEquals(expectedDraft, owner.uiState.value.draft)
        assertEquals(InstructionsPersistence.Durable, owner.uiState.value.persistence)
        assertTrue(service.writes.isEmpty())

        runStep { owner.save(connB) }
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

        runStep { scopeD.cancel() }
        assertEquals(InstructionsRequest.None, owner.uiState.value.request)
        assertEquals(InstructionsRead.Failed, owner.uiState.value.read)
        assertNull(owner.uiState.value.initialReadStartedAt)

        runStep { owner.open(connB, restoring = false) }
        assertEquals(InstructionsPhase.Ready, owner.uiState.value.phase)
    }
}

internal class PersonalInstructionsRetryCoalescingTest : PersonalInstructionsModelTestFixture() {
    private fun InstructionsEnv.queueRefreshDuringFinalAttempt(
        model: PersonalInstructionsModel,
        start: PersonalInstructionsModel.() -> Unit,
    ): CompletableDeferred<PersonalInstructions> {
        service.reads = 0
        service.read = { throw httpError(429, retryAfter = 9) }
        model.start()
        runCurrent()
        advanceTimeBy(9_000)
        assertEquals(1, service.reads)
        runCurrent()
        assertEquals(2, service.reads)

        val last = service.holdRead()
        advanceTimeBy(9_000)
        assertEquals(2, service.reads)
        runCurrent()
        assertEquals(3, service.reads)
        model.refreshFromForeground()
        service.read = { service.saved }
        return last
    }

    private fun InstructionsEnv.failFinalAttempt(last: CompletableDeferred<PersonalInstructions>) {
        val _ = last.completeExceptionally(httpError(429, retryAfter = 9))
        runCurrent()
        assertEquals(3, service.reads)
    }

    @Test
    fun exhaustedColdReadSettlesDespiteQueuedRefreshAndAllowsALaterEvent() = check {
        val model = create()
        val last = queueRefreshDuringFinalAttempt(model) { open() }
        failFinalAttempt(last)
        assertEquals(InstructionsRequest.None, model.state.request)
        assertEquals(InstructionsRead.Failed, model.state.read)
        assertNull(model.state.initialReadStartedAt)

        advance(1_000)
        model.refreshFromForeground()
        runCurrent()
        assertEquals(4, service.reads)
        assertEquals(InstructionsRead.Ready, model.state.read)
        assertEquals(service.saved, model.state.saved)
    }

    @Test
    fun exhaustedWarmReadKeepsContentAndReportsFailureDespiteQueuedRefresh() = check {
        val model = openModel()
        val last = queueRefreshDuringFinalAttempt(model) { refreshFromForeground() }
        failFinalAttempt(last)
        assertEquals(InstructionsRequest.None, model.state.request)
        assertEquals(InstructionsRead.RefreshFailed, model.state.read)
        assertEquals(service.saved, model.state.saved)
        assertNotNull(model.state.refreshFailure)
    }

    @Test
    fun successfulFinalAttemptStillRunsTheQueuedRefresh() = check {
        val model = create()
        val last = queueRefreshDuringFinalAttempt(model) { open() }
        service.updateSaved("Latest", "v3")
        last.completeNow(service.saved.copy(content = "Before the notice", version = "v2"))

        assertEquals(4, service.reads)
        assertEquals(InstructionsRequest.None, model.state.request)
        assertEquals(InstructionsRead.Ready, model.state.read)
        assertEquals("Latest", model.state.content)
    }
}
