@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.instructions

import ai.okou.android.api.*
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import androidx.test.core.app.ApplicationProvider
import java.io.File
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
