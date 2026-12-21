@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import ai.okou.android.auth.WorkspaceIdentity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal abstract class PersonalInstructionsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")

    protected val PersonalInstructionsModel.state
        get() = uiState.value

    protected fun httpError(code: Int, errorCode: String? = null, message: String? = null) =
        ApiFailure.Http(code, errorCode, message, null)

    protected fun networkError(message: String) = ApiFailure.Network(IOException(message))

    protected fun assertDurableAttempt(
        draft: InstructionsDraft?,
        content: String,
        version: String,
    ) {
        val durable = checkNotNull(draft)
        assertTrue(durable.attempted)
        assertEquals(content, durable.content)
        assertEquals(version, durable.base.version)
    }

    protected class Service : PersonalInstructionsService {
        var saved =
            PersonalInstructions("org-a", "user-a", "Original", "2026-11-14T00:00:00Z", "v1")
        var reads = 0
        val writes = mutableListOf<Pair<String, String>>()
        var read: suspend () -> PersonalInstructions = { saved }
        var write: suspend (String, String) -> PersonalInstructions = { content, version ->
            if (version != saved.version) throw ApiFailure.Http(409, null, null, null)
            updateSaved(content = content, version = saved.version + "-next")
        }

        fun updateSaved(content: String, version: String): PersonalInstructions =
            saved.copy(content = content, version = version).also {
                saved = it
            }

        fun holdRead() =
            CompletableDeferred<PersonalInstructions>().also { deferred ->
                read = { deferred.await() }
            }

        override suspend fun personalInstructions(): PersonalInstructions {
            reads++
            return read()
        }

        override suspend fun updatePersonalInstructions(
            content: String,
            ifVersion: String,
        ): PersonalInstructions {
            writes += content to ifVersion
            return write(content, ifVersion)
        }
    }

    protected inner class InstructionsEnv(
        private val scope: TestScope,
        val service: Service,
        val store: PersonalInstructionsDraftStore,
        val failures: MutableList<Exception>,
        private val creator: (Boolean) -> PersonalInstructionsModel,
    ) {
        fun create(clearPrevious: Boolean = false) = creator(clearPrevious)

        fun openModel(clearPrevious: Boolean = false) =
            create(clearPrevious).also {
                it.open()
                runCurrent()
            }

        fun advanceTimeBy(ms: Long) = scope.advanceTimeBy(ms)

        fun runCurrent() = scope.runCurrent()

        fun advance(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }

        fun PersonalInstructionsModel.refreshNow() {
            refresh()
            runCurrent()
        }

        fun PersonalInstructionsModel.saveNow() {
            save()
            runCurrent()
        }

        fun PersonalInstructionsModel.editNow(content: String) {
            edit(content)
            runCurrent()
        }

        fun PersonalInstructionsModel.reopen() {
            closePanel()
            open()
            runCurrent()
        }

        fun <T> CompletableDeferred<T>.completeNow(value: T) {
            complete(value)
            runCurrent()
        }

        suspend fun savedDraft() = store.load(identity).draft

        suspend fun assertNoDraft() = assertNull(savedDraft())

        fun assertNoWrites() = assertTrue(service.writes.isEmpty())

        fun PersonalInstructionsModel.assertPhase(expected: InstructionsPhase) =
            assertEquals(expected, state.phase)

        fun recordStates(model: PersonalInstructionsModel): List<PersonalInstructionsState> {
            val states = mutableListOf<PersonalInstructionsState>()
            scope.backgroundScope.launch(UnconfinedTestDispatcher(scope.testScheduler)) {
                model.uiState.collect { states += it }
            }
            return states
        }
    }

    protected fun check(
        directory: () -> File = { temporary.newFolder() },
        immediateMain: Boolean = false,
        action: suspend InstructionsEnv.() -> Unit,
    ) = runTest {
        val dispatcher =
            if (immediateMain) UnconfinedTestDispatcher(testScheduler)
            else StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val service = Service()
            val store =
                PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    directory(),
                    dispatcher,
                    nowMillis = { testScheduler.currentTime },
                )
            val viewModels = mutableListOf<ViewModelStore>()
            val failures = mutableListOf<Exception>()
            fun model(clearPrevious: Boolean): PersonalInstructionsModel {
                if (clearPrevious) viewModels.lastOrNull()?.clear()
                val owner = ViewModelStore().also { viewModels += it }
                return ViewModelProvider(
                    owner,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(
                                service,
                                store,
                                identity,
                                { true },
                                failures::add,
                            )
                        }
                    },
                )[PersonalInstructionsModel::class.java]
            }
            try {
                InstructionsEnv(this, service, store, failures, ::model).action()
            } finally {
                try {
                    viewModels.forEach(ViewModelStore::clear)
                    runCurrent()
                } finally {
                    withContext(NonCancellable) { store.close() }
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}

private inline fun <T> withDeferred(
    fallback: T,
    onFinally: () -> Unit = {},
    block: (CompletableDeferred<T>) -> Unit,
) {
    val deferred = CompletableDeferred<T>()
    try {
        block(deferred)
    } finally {
        deferred.complete(fallback)
        onFinally()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PersonalInstructionsModelTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun workspaceEvictionRetiresAnAttachedWindowsReadBeforeRecovery() = check {
        val window = openModel()
        window.edit("Unsaved edit")
        withDeferred(service.saved) { oldResponse ->
            service.read = { withContext(NonCancellable) { oldResponse.await() } }
            window.refreshNow()
            assertEquals(InstructionsRequest.Refreshing, window.state.request)
            store.forgetConfirmed(identity)
            assertNull(window.state.saved)
            assertEquals("Unsaved edit", window.state.content)
            assertFalse(window.state.busy)

            service.read = { service.saved.copy(version = "recovered") }
            window.refreshNow()
            assertEquals("recovered", window.state.saved?.version)
            oldResponse.completeNow(service.saved)
            assertEquals("recovered", store.freshConfirmed(identity)?.version)
            assertEquals("recovered", window.state.saved?.version)
            assertEquals("Unsaved edit", window.state.content)
        }
    }

    @Test
    fun freshReopenAndJoiningAnOpenPanelKeepContentButExpiredReopenLoads() = check {
        val model = create()
        model.assertPhase(InstructionsPhase.Idle)
        assertNull(model.state.initialReadStartedAt)
        model.open()
        model.assertPhase(InstructionsPhase.Loading)
        assertNotNull(model.state.initialReadStartedAt)
        runCurrent()
        assertNull(model.state.initialReadStartedAt)
        advanceTimeBy(599_999)
        val response = service.holdRead()
        model.reopen()
        assertEquals("Original", model.state.content)
        assertTrue(model.state.canEdit)
        advanceTimeBy(1)
        val other = create()
        other.open()
        assertEquals("Original", model.state.content)
        model.edit("Edit while refreshing")
        assertTrue(model.state.canSave)
        assertEquals("Edit while refreshing", other.state.content)
        assertNoDraft()
        response.completeNow(service.saved.copy(content = "Updated elsewhere", version = "v2"))
        model.assertPhase(InstructionsPhase.Ready)
        assertEquals("Edit while refreshing", model.state.content)
        assertEquals("v2", model.state.saved?.version)
        assertTrue(model.state.canSave)
        assertTrue(model.discardEdits(model.state.draftRevision))
        assertEquals("Updated elsewhere", model.state.content)

        other.closePanel()
        advanceTimeBy(600_000)
        val next = service.holdRead()
        other.open()
        runCurrent()
        assertEquals(InstructionsRequest.Refreshing, model.state.request)
        assertEquals("Updated elsewhere", model.state.content)
        assertEquals("Updated elsewhere", other.state.content)
        assertTrue(model.state.canEdit)
        next.completeNow(service.saved.copy(content = "Latest", version = "v3"))
        assertEquals("Latest", model.state.content)

        model.closePanel()
        other.closePanel()
        advanceTimeBy(600_000)
        val reopened = service.holdRead()
        model.open()
        runCurrent()
        model.assertPhase(InstructionsPhase.Loading)
        assertNull(model.state.saved)
        assertFalse(model.state.canEdit)
        reopened.completeNow(service.saved.copy(content = "Reopened", version = "v4"))
        assertEquals("Reopened", model.state.content)
    }

    @Test
    fun backgroundRetriesKeepOpenContentButAccessLossEvictsIt() = check {
        val model = openModel()
        service.reads = 0
        service.read = { throw networkError("refresh unavailable") }
        advanceTimeBy(599_999)
        model.open()
        runCurrent()
        assertEquals(1, service.reads)
        assertEquals(InstructionsRequest.Refreshing, model.state.request)
        assertEquals("Original", model.state.content)
        assertTrue(model.state.canEdit)
        advance(6_000)
        assertEquals(3, service.reads)
        model.assertPhase(InstructionsPhase.Ready)
        assertEquals(InstructionsRead.RefreshFailed, model.state.read)
        assertEquals("Original", model.state.content)
        model.edit("Edit from the confirmed value")
        assertTrue(model.state.canSave)
        assertTrue(model.discardEdits(model.state.draftRevision))

        service.read = { throw httpError(403) }
        model.refreshNow()
        model.assertPhase(InstructionsPhase.Unavailable)
        assertFalse(model.state.canEdit)

        val response = service.holdRead()
        model.open()
        runCurrent()
        model.assertPhase(InstructionsPhase.Loading)
        assertNull(model.state.saved)
        response.completeExceptionally(networkError("cold read unavailable"))
        runCurrent()
        model.assertPhase(InstructionsPhase.Loading)
        advance(6_000)
        model.assertPhase(InstructionsPhase.Failed)
    }

    @Test
    fun editsSurviveRefreshAndConditionalClearUsesTheLatestVersion() = check {
        val model = openModel()
        model.edit("本地 **draft** 👋\nsecond line")
        assertEquals("本地 **draft** 👋\nsecond line", model.state.content)
        service.updateSaved("Changed on Web", "external")
        model.refreshNow()
        model.assertPhase(InstructionsPhase.Ready)
        assertEquals("本地 **draft** 👋\nsecond line", model.state.content)
        assertEquals("external", model.state.saved?.version)
        assertTrue(model.state.canSave)
        advanceTimeBy(599_999)
        model.edit("")
        service.write = { content, version ->
            assertDurableAttempt(savedDraft(), content, version)
            service.updateSaved(content = content, version = "cleared")
        }
        model.save()
        model.saveNow()
        assertEquals(listOf("" to "external"), service.writes)
        assertEquals("", service.saved.content)
        assertNull(model.state.draft)
        assertNoDraft()

        advanceTimeBy(1)
        assertNull(store.freshConfirmed(identity.copy(workspaceId = "org-b")))
        assertNull(store.freshConfirmed(identity.copy(userId = "user-b")))
        val response = service.holdRead()
        model.reopen()
        assertEquals(InstructionsRequest.Refreshing, model.state.request)
        assertEquals("", model.state.saved?.content)
        assertTrue(model.state.canEdit)
        response.completeNow(service.saved)
    }

    @Test
    fun refreshClearsAnEditThatExactlyMatchesTheNewServerValue() = check {
        val model = openModel()
        model.edit("Same new text")
        service.updateSaved("Same new text", "v2")
        model.refreshNow()
        assertEquals("Same new text", model.state.content)
        assertEquals("v2", model.state.saved?.version)
        assertNull(model.state.draft)
        assertNoDraft()
        assertFalse(model.state.canSave)
        model.saveNow()
        assertNoWrites()
    }

    @Test
    fun staleSaveRequiresAnotherExplicitSaveAgainstTheLatestVersion() = check {
        val model = openModel()
        val old = service.saved
        service.updateSaved("Changed on Web", "v2")
        service.reads = 0
        val defaultWrite = service.write
        service.write = { content, version ->
            assertDurableAttempt(savedDraft(), content, version)
            defaultWrite(content, version)
        }
        withDeferred(old) { heldRefresh ->
            service.read = { if (service.reads == 1) heldRefresh.await() else service.saved }
            model.refreshNow()
            model.edit("My local edit")
            assertTrue(model.state.canSave)
            model.saveNow()
            heldRefresh.completeNow(old)
        }
        assertEquals(1, service.reads)
        assertEquals(listOf("My local edit" to "v1"), service.writes)
        assertEquals("My local edit", model.state.content)
        assertTrue(model.state.saveRejected)
        assertTrue(model.state.canSave)
        model.saveNow()
        assertEquals(2, service.reads)
        assertEquals(listOf("My local edit" to "v1", "My local edit" to "v2"), service.writes)
        assertEquals("My local edit", model.state.content)
        assertEquals("My local edit", service.saved.content)
        assertNoDraft()

        model.edit("New edit")
        service.write = { _, _ -> throw httpError(409) }
        model.saveNow()
        assertEquals(3, service.writes.size)
        assertEquals(2, service.reads)
        assertTrue(model.state.saveRejected)
        assertEquals("New edit", model.state.content)
        assertTrue(model.state.canSave)
        assertNoDraft()
    }

    @Test
    fun anAcceptedButDisconnectedSaveStaysEditableUntilANormalRead() = check {
        val model = openModel()
        service.reads = 0
        model.edit("New Instructions")
        service.write = { content, _ ->
            service.updateSaved(content = content, version = "committed")
            throw networkError("response lost")
        }
        model.saveNow()
        model.assertPhase(InstructionsPhase.Ready)
        assertEquals("New Instructions", model.state.content)
        assertEquals("Original", model.state.saved?.content)
        assertTrue(model.state.canSave)
        assertTrue(model.state.saveRejected)
        assertFalse(model.state.saveConfirmed)
        assertEquals(0, service.reads)
        assertEquals(1, service.writes.size)
        model.refreshNow()
        assertEquals(1, service.reads)
        assertNull(model.state.draft)
        assertFalse(model.state.saveConfirmed)
        assertNoDraft()
        assertEquals(1, service.writes.size)
    }

    @Test
    fun failedSaveRestoresEditingAndNextTapRefreshesTheBase() = check {
        val model = openModel()
        model.edit("Frozen intent")
        service.write = { _, _ -> throw networkError("unknown outcome") }
        service.reads = 0
        model.saveNow()
        assertEquals(0, service.reads)
        model.assertPhase(InstructionsPhase.Ready)
        assertEquals(InstructionsRead.Ready, model.state.read)
        assertTrue(model.state.saveRejected)
        assertTrue(model.state.canEdit)
        assertTrue(model.state.canSave)
        assertEquals("Frozen intent", model.state.content)
        assertEquals(1, service.writes.size)
        assertNoDraft()
        model.edit("Edited after failure")
        assertFalse(model.state.saveRejected)
        assertEquals(InstructionsRead.Ready, model.state.read)
        service.updateSaved("Changed on Web", "v2")
        service.write = { content, version ->
            assertEquals("v2", version)
            service.updateSaved(content = content, version = "confirmed")
        }
        model.save()
        model.saveNow()
        assertEquals(2, service.writes.size)
        assertEquals(1, service.reads)
        assertNull(model.state.draft)
        assertEquals("Edited after failure", service.saved.content)
    }

    @Test
    fun aRetryWithAnUnavailableBaseRetainsTheEditWithoutSubmitting() = check {
        val model = openModel()
        model.edit("My edit")
        service.write = { _, _ -> throw networkError("response lost") }
        model.saveNow()
        service.reads = 0
        service.read = { throw networkError("offline") }
        model.saveNow()
        assertEquals(1, service.reads)
        model.assertPhase(InstructionsPhase.Ready)
        assertEquals("My edit", model.state.content)
        assertEquals("Original", model.state.saved?.content)
        assertTrue(model.state.saveRejected)
        assertTrue(model.state.canSave)
        assertNoDraft()
        assertEquals(listOf("My edit" to "v1"), service.writes)
    }

    @Test
    fun featureLocal403DoesNotRetireWorkspaceAndNulNeverBecomesASave() = check {
        service.read = { throw httpError(403, "FORBIDDEN", "Unavailable") }
        val model = openModel()
        model.assertPhase(InstructionsPhase.Unavailable)
        assertTrue(failures.isEmpty())
        service.read = { service.saved }
        model.refreshNow()
        model.edit("bad\u0000text")
        model.saveNow()
        assertFalse(model.state.canSave)
        assertNoWrites()
        model.edit("Write denied")
        service.write = { _, _ -> throw httpError(403, "FORBIDDEN", "Unavailable") }
        model.saveNow()
        model.assertPhase(InstructionsPhase.Unavailable)
        assertNull(store.freshConfirmed(identity))
        assertTrue(failures.isEmpty())
        service.read = { throw httpError(401) }
        model.refreshNow()
        assertEquals(1, failures.size)
    }

    @Test
    fun localIntentRestoresWhenTheInstructionsReadFails() = check {
        openModel()
        store.persist(identity, InstructionsDraft("Keep my offline draft 👋", service.saved))
        runCurrent()
        advanceTimeBy(600_000)
        service.read = { throw networkError("offline") }
        val model = openModel(clearPrevious = true)
        advance(6_000)
        model.assertPhase(InstructionsPhase.Failed)
        assertEquals("Keep my offline draft 👋", model.state.content)
        assertEquals("v1", model.state.draft?.base?.version)
        model.editNow(service.saved.content)
        assertEquals(service.saved.content, model.state.content)
        assertTrue(model.state.canEdit)
        assertNotNull(model.state.draft)
        service.read = { service.saved }
        model.refreshNow()
        model.assertPhase(InstructionsPhase.Ready)
        assertNull(model.state.draft)
        assertNoDraft()
        service.read = { throw networkError("offline again") }
        model.refreshNow()
        advance(6_000)
        model.editNow("Continue editing offline")
        assertNoDraft()
        assertNoWrites()
        assertTrue(failures.isEmpty())
        service.read = { service.saved }
        model.refreshNow()
        model.saveNow()
        assertEquals(listOf("Continue editing offline" to "v1"), service.writes)
        assertNoDraft()
    }

    @Test
    fun aFailedAtomicCommitCannotAuthorizeARemoteSave() = check {
        val model = openModel()
        model.editNow("Must be durable before save")
        assertEquals(InstructionsCommit.Committed, store.persist(identity, null).await())
        val directory = temporary.root.listFiles()!!.single()
        val document = directory.listFiles()!!.single()
        val retained = temporary.root.resolve("retained-instructions.json")
        assertTrue(document.renameTo(retained))
        assertTrue(document.mkdir())
        val obstruction = document.resolve("blocked")
        obstruction.writeText("The atomic destination cannot be replaced")

        model.saveNow()
        assertNoWrites()
        assertEquals("Original", service.saved.content)
        assertTrue(model.state.localFailure)
        assertEquals("Must be durable before save", model.state.content)
        assertNoDraft()
        assertFalse(store.load(identity).durable)

        assertTrue(obstruction.delete())
        assertTrue(document.delete())
        assertTrue(retained.renameTo(document))
        assertTrue(model.state.canSave)
        model.saveNow()
        assertFalse(model.state.localFailure)
        assertEquals(listOf("Must be durable before save" to "v1"), service.writes)
        assertEquals("Must be durable before save", service.saved.content)
        assertNoDraft()
    }

    @Test
    fun aFailedJournalWriteStillRejectsSaveWhenCleanupSucceeds() =
        check({
            object : File(temporary.root, "drafts") {
                private var canCreate = false

                override fun mkdirs(): Boolean {
                    if (canCreate) return super.mkdirs()
                    canCreate = true
                    return false
                }
            }
        }) {
            val model = openModel()
            model.edit("Keep this edit")
            model.saveNow()
            val failed = model.state
            assertTrue(store.load(identity).durable)
            assertFalse(failed.localFailure)
            assertTrue(failed.saveRejected)
            assertEquals("Keep this edit", failed.content)
            assertTrue(failed.canSave)
            assertNoWrites()

            model.saveNow()
            assertEquals(listOf("Keep this edit" to "v1"), service.writes)
            assertTrue(model.state.saveConfirmed)
        }

    @Test
    fun persistenceFailurePreventsRemoteSaveAndDoesNotRestoreAfterOwnerReplacement() =
        check({ temporary.newFile() }) {
            var model = openModel()
            model.editNow("Never dispatched")
            model.saveNow()
            assertNoWrites()
            assertEquals("Never dispatched", model.state.content)
            assertTrue(model.state.canEdit)
            assertNoDraft()
            assertFalse(store.load(identity).durable)

            model = openModel(clearPrevious = true)
            assertEquals("Original", model.state.content)
            assertTrue(model.state.canEdit)
            assertTrue(model.state.localFailure)
            model.editNow("Continue editing")
            assertNoDraft()
            assertNoWrites()

            model.editNow(service.saved.content)
            assertTrue(model.state.localFailure)
            assertTrue(temporary.root.listFiles()!!.single().delete())
            model.reopen()
            assertFalse(model.state.localFailure)
            assertEquals(RestoredInstructionsDraft(null, true), store.load(identity))
            assertNoWrites()
        }

    @Test
    fun currentControllersShareTheFrozenSaveAndRetainTheNextAcceptedDraft() = check {
        val first = create()
        val second = create()
        first.open()
        second.open()
        runCurrent()
        first.edit("First draft")
        second.edit("Latest accepted draft")
        assertEquals("Latest accepted draft", first.state.content)

        withDeferred(Unit) { held ->
            service.write = { content, version ->
                assertDurableAttempt(savedDraft(), content, version)
                held.await()
                service.updateSaved(content = content, version = "v2")
            }
            first.save()
            second.edit("Not accepted while saving")
            second.save()
            assertFalse(second.state.canEdit)
            runCurrent()
            assertEquals(listOf("Latest accepted draft" to "v1"), service.writes)
            val live = openModel(clearPrevious = true)
            live.assertPhase(InstructionsPhase.Saving)
            held.completeNow(Unit)
            assertEquals("Latest accepted draft", live.state.content)
            live.editNow("Next accepted draft")
            assertEquals("Next accepted draft", first.state.content)
            assertNoDraft()
            val replacement = openModel(clearPrevious = true)
            assertEquals("Next accepted draft", replacement.state.content)
        }
    }

    @Test
    fun retiringTheSendingControllerKeepsSharedRecoveryAndFencesItsLateResponse() = check {
        val observer = openModel()
        val sender = create()
        sender.edit("Committed before cancellation")
        withDeferred(Unit) { response ->
            service.write = { content, _ ->
                val committed = service.updateSaved(content = content, version = "v2")
                withContext(NonCancellable) {
                    response.await()
                    committed
                }
            }
            sender.saveNow()
            val replacement = create(clearPrevious = true)
            observer.assertPhase(InstructionsPhase.Ready)
            assertTrue(observer.state.canEdit)
            assertTrue(observer.state.saveRejected)
            assertTrue(checkNotNull(savedDraft()).attempted)
            replacement.refreshNow()
            assertEquals("Committed before cancellation", observer.state.content)
            assertTrue(observer.state.canEdit)
            observer.editNow("Newer unsaved input")
            response.completeNow(Unit)
            assertEquals("Newer unsaved input", replacement.state.content)
            assertNoDraft()
            assertEquals(1, service.writes.size)
        }
    }

    @Test
    fun retirementBeforeDispatchUnfreezesTheSharedIntentWithoutLosingNewInput() = check {
        val first = openModel()
        first.edit("Save cancelled in preparation")
        first.save()
        // Retire before the IO dispatcher can acknowledge preparation or start HTTP.
        val replacement = openModel(clearPrevious = true)
        assertTrue(replacement.state.canEdit)
        assertNoDraft()
        replacement.editNow("Replacement input")
        assertNoDraft()
        assertNoWrites()
    }

    @Test
    fun retiringARefreshKeepsAnOfflineUndoProvisionalForTheRemainingController() = check {
        val observer = openModel()
        val reader = create()
        observer.edit("Local draft")
        withDeferred(service.saved) { response ->
            service.read = { response.await() }
            reader.refreshNow()
            val _ = create(clearPrevious = true)
            observer.assertPhase(InstructionsPhase.Failed)
            observer.editNow("Original")
            assertNotNull(observer.state.draft)
            assertNoDraft()
            assertFalse(observer.state.canSave)
            service.updateSaved("Changed on Web", "v2")
            service.read = { service.saved }
            observer.refreshNow()
            observer.assertPhase(InstructionsPhase.Ready)
            assertEquals("Original", observer.state.content)
            assertTrue(observer.state.canSave)
            assertNoWrites()
        }
    }

    @Test
    fun retiredSaveCannotClearAReplacementEditorsRecoveryDocument() = check {
        val old = openModel()
        old.edit("Accepted later")
        withDeferred(Unit, onFinally = { runCurrent() }) { held ->
            service.write = { content, _ ->
                withContext(NonCancellable) {
                    held.await()
                    service.updateSaved(content = content, version = "late-server")
                }
            }
            old.saveNow()
            service.read = { throw networkError("read unavailable") }
            val fresh = openModel(clearPrevious = true)
            advance(6_000)
            fresh.assertPhase(InstructionsPhase.Ready)
            assertTrue(fresh.state.saveRejected)
            held.completeNow(Unit)
            assertTrue(checkNotNull(savedDraft()).attempted)
            service.read = { service.saved }
            fresh.refreshNow()
            assertEquals("Accepted later", fresh.state.content)
            assertNull(fresh.state.draft)
            assertNoDraft()
            assertEquals(1, service.writes.size)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PersonalInstructionsDiscardTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun discardConfirmationSurvivesARefreshButCannotClearNewInputInAnotherWindow() = check {
        val first = openModel()
        val second = create()
        first.edit("Original draft")
        val originalRevision = first.state.draftRevision
        second.edit("New draft")
        assertFalse(first.discardEdits(originalRevision))
        assertEquals("New draft", first.state.content)
        second.edit("Original draft")
        assertFalse(first.discardEdits(originalRevision))
        second.edit("New draft")
        val confirmedRevision = second.state.draftRevision
        service.updateSaved("Changed on Web", "v2")
        second.refreshNow()
        assertEquals("New draft", first.state.content)
        assertTrue(second.state.canSave)
        assertTrue(first.discardEdits(confirmedRevision))
        assertEquals("Changed on Web", second.state.content)
        assertNoDraft()
    }

    @Test
    fun discardConfirmationSurvivesResolvingAnInterruptedSave() = check {
        openModel()
        store
            .persist(
                identity,
                InstructionsDraft("Interrupted draft", service.saved, attempted = true),
            )
            .await()

        val read = service.holdRead()
        val model = openModel(clearPrevious = true)
        assertTrue(model.state.canEdit)
        val confirmedRevision = model.state.draftRevision

        service.updateSaved("Changed on Web", "v2")
        read.completeNow(service.saved)
        assertEquals("Interrupted draft", model.state.content)
        assertTrue(model.discardEdits(confirmedRevision))
        assertEquals("Changed on Web", model.state.content)
        assertNoDraft()
    }

    @Test
    fun unconfirmedSaveCanBeDiscardedImmediately() = check {
        val model = openModel()
        model.edit("Frozen intent")
        service.write = { _, _ -> throw networkError("response lost") }
        model.saveNow()
        model.assertPhase(InstructionsPhase.Ready)
        assertTrue(model.state.canSave)
        assertTrue(model.discardEdits(model.state.draftRevision))
        runCurrent()
        assertEquals("Original", model.state.content)
        assertNoDraft()
        assertEquals(1, service.writes.size)
    }

    private val base =
        PersonalInstructions("org-a", "user-a", "Saved", "2026-11-14T00:00:00Z", "v1")

    @Test
    fun supersededPreparationIsNotADurableReceiptForTheAttempt() = withStore { open, _ ->
        val store = open()
        val attempt = store.persist(identity, InstructionsDraft("Attempt", base, attempted = true))
        val newer = store.persist(identity, InstructionsDraft("Newer draft", base))
        assertEquals(InstructionsCommit.Superseded, attempt.await())
        assertEquals(InstructionsCommit.Committed, newer.await())
        val restored = store.load(identity)
        assertEquals("Newer draft", restored.draft?.content)
        assertFalse(checkNotNull(restored.draft).attempted)
        assertTrue(restored.durable)
    }

    @Test
    fun latestScopedIntentReopensWithoutBundleOrSqliteRowLimits() = withStore { open, _ ->
        var store = open()
        val large = "指令👋".repeat(350_000)
        val other = identity.copy(workspaceId = "org-b")
        repeat(30) { store.persist(identity, InstructionsDraft("edit-$it", base)) }
        store.persist(identity, null)
        store.persist(identity, InstructionsDraft(large, base, attempted = true)).await()
        store
            .persist(other, InstructionsDraft("Other workspace", base.copy(orgId = "org-b")))
            .await()
        store = open()
        val restored = store.load(identity.copy(sessionId = "new-session"))
        assertTrue(restored.durable)
        assertEquals(large, restored.draft?.content)
        assertTrue(checkNotNull(restored.draft).attempted)
        assertEquals("v1", restored.draft.base.version)
        assertEquals("Other workspace", store.load(other).draft?.content)
        assertNull(store.load(identity.copy(userId = "someone-else")).draft)
        assertNull(store.load(identity.copy(apiOrigin = "https://other.example/")).draft)
        store.persist(identity, null).await()
        assertNull(store.load(identity).draft)
        assertEquals("Other workspace", store.load(other).draft?.content)
    }

    @Test
    fun unreadableDocumentDoesNotBecomeAnEmptyOverwrite() = withStore { open, directory ->
        var store = open()
        store.persist(identity, InstructionsDraft("Only copy", base)).await()
        store.close()
        val document = directory.listFiles()!!.single()
        document.writeText("interrupted-or-corrupt-document")
        store = open()
        var failure: Exception? = null
        try {
            store.load(identity)
        } catch (error: Exception) {
            failure = error
        }
        assertNotNull(failure)
        assertEquals("interrupted-or-corrupt-document", document.readText())
    }

    @Test
    fun unauthorizedReadAndWriteEvictConfirmedMemorySnapshotBeforeRetiringSession() =
        withSession { env ->
            var active = true
            fun createModel(key: String, modelIdentity: WorkspaceIdentity = identity) =
                env.model(env.owners, key, modelIdentity, { active }) {
                    active = false
                    env.owners.clear()
                }
            val first = createModel("first")
            val secondary = env.model(env.secondary, "secondary", identity)
            first.open()
            secondary.open()
            runCurrent()
            assertEquals(base, env.store.freshConfirmed(identity))
            assertEquals(base, secondary.state.saved)
            assertNull(env.store.freshConfirmed(identity.copy(sessionId = "other-session")))

            // 401 on read evicts the cached snapshot and shared owner state even when onFailure
            // synchronously retires the active controller while a sibling window stays attached.
            env.read = { throw ApiFailure.Http(401, null, null, null) }
            first.refresh()
            runCurrent()
            assertFalse(active)
            assertNull(env.store.freshConfirmed(identity))
            assertNull(secondary.state.saved)
            assertNull(secondary.state.refreshFailure)
            assertEquals(InstructionsPhase.Failed, secondary.state.phase)

            // Re-attaching with a new sessionId while a sibling controller kept the shared owner
            // alive records confirmed snapshots under the active controller's identity.
            active = true
            env.read = { base }
            val reauthenticatedIdentity = identity.copy(sessionId = "session-b")
            val second = createModel("second", reauthenticatedIdentity)
            env.secondary.clear()
            second.open()
            runCurrent()
            assertEquals(base, env.store.freshConfirmed(reauthenticatedIdentity))
            assertNull(env.store.freshConfirmed(identity))

            // Unauthenticated on save evicts the cached snapshot and clears the durable attempted
            // journal before session retirement.
            env.write = { _, _ -> throw ApiFailure.Unauthenticated() }
            second.edit("Updated instructions")
            second.save()
            runCurrent()
            assertFalse(active)
            assertNull(env.store.freshConfirmed(reauthenticatedIdentity))
            assertNull(env.store.load(reauthenticatedIdentity).draft)

            // When a kept draft survives 401 on a shared owner and a subsequent read fails
            // transiently, the open draft editor stays editable using the draft's base without
            // dropping edits or collapsing when matching the unconfirmed base text.
            active = true
            env.read = { base }
            val third = createModel("third", reauthenticatedIdentity)
            val keptWindow = env.model(env.secondary, "kept", reauthenticatedIdentity)
            third.open()
            keptWindow.open()
            runCurrent()
            keptWindow.edit("Updated instructions")
            env.read = { throw ApiFailure.Http(401, null, null, null) }
            third.refresh()
            runCurrent()
            assertNull(keptWindow.state.saved)
            assertEquals("Updated instructions", keptWindow.state.draft?.content)

            env.read = { throw ApiFailure.Http(503, null, null, 0) }
            keptWindow.refresh()
            runCurrent()
            // Advance past the 2 bounded retry delays (3s + 3s) if retryAfterSeconds = 0.
            assertNull(keptWindow.state.saved)
            assertEquals("Updated instructions", keptWindow.state.draft?.content)
            assertTrue(keptWindow.state.canEdit)
            keptWindow.edit("Saved")
            assertEquals("Saved", keptWindow.state.draft?.content)
            keptWindow.edit("Edited while offline")
            assertEquals("Edited while offline", keptWindow.state.draft?.content)
            keptWindow.discardEdits(keptWindow.state.draftRevision)

            // Attaching a controller with a new authorizationScope cancels an older scope's
            // in-flight read so its late response cannot repopulate the shared owner.
            val staleRead = CompletableDeferred<PersonalInstructions>()
            env.read = { staleRead.await() }
            keptWindow.refresh()
            runCurrent()
            assertEquals(InstructionsRequest.Reading, keptWindow.state.request)
            val rescopedIdentity = reauthenticatedIdentity.copy(authorizationScope = "scope-b")
            active = true
            env.read = { base.copy(content = "Rescoped instructions", version = "v3") }
            val rescoped = createModel("rescoped", rescopedIdentity)
            staleRead.complete(base.copy(content = "Stale scope instructions", version = "v2"))
            runCurrent()
            assertNull(env.store.freshConfirmed(reauthenticatedIdentity))
            assertNull(rescoped.state.saved)
            rescoped.open()
            runCurrent()
            assertEquals("Rescoped instructions", rescoped.state.saved?.content)
            assertEquals(
                "Rescoped instructions",
                env.store.freshConfirmed(rescopedIdentity)?.content,
            )
            assertNull(keptWindow.state.saved)
            env.read = { base }
            keptWindow.refresh()
            runCurrent()
            assertNull(env.store.freshConfirmed(reauthenticatedIdentity))
            assertEquals("Rescoped instructions", rescoped.state.saved?.content)

            // A slower window may process the old sign-in or membership loss after recovery.
            env.store.forgetSession(identity.apiOrigin, identity.userId, identity.sessionId)
            env.store.forgetConfirmed(reauthenticatedIdentity)
            assertEquals("Rescoped instructions", rescoped.state.saved?.content)
            assertEquals(
                "Rescoped instructions",
                env.store.freshConfirmed(rescopedIdentity)?.content,
            )
        }

    @Test
    fun rescopingAndExpiredReopenWithADraftDoNotLeakUnavailableOrStaleBase() = withSession { env ->
        // An open window evicted when a new authorizationScope attaches settles to Failed
        // rather than remaining stuck in Idle, and the replacement scope does not inherit
        // a 403 Unavailable verdict from the retired scope.
        val openWindow = env.model(env.owners, "open", identity.copy(authorizationScope = "s1"))
        openWindow.open()
        runCurrent()
        assertEquals(InstructionsPhase.Ready, openWindow.state.phase)

        val grantedScope = identity.copy(authorizationScope = "s2")
        val granted = env.model(env.secondary, "granted", grantedScope)
        assertEquals(InstructionsPhase.Failed, openWindow.state.phase)
        assertEquals(InstructionsPhase.Idle, granted.state.phase)

        granted.open()
        runCurrent()
        granted.edit("Draft survives 403 and rescope")
        env.write = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
        granted.save()
        runCurrent()
        assertEquals(InstructionsPhase.Unavailable, granted.state.phase)

        val recoveredScope = identity.copy(authorizationScope = "s3")
        val recovered = env.model(env.owners, "recovered", recoveredScope)
        assertEquals(InstructionsPhase.Idle, recovered.state.phase)
        assertEquals("Draft survives 403 and rescope", recovered.state.draft?.content)

        // Offline reopen in the new scope settles to Failed (keeping the draft editable)
        // instead of inheriting the previous scope's Unavailable verdict.
        env.read = { throw ApiFailure.Http(503, null, null, 0) }
        recovered.open()
        runCurrent()
        assertEquals(InstructionsPhase.Failed, recovered.state.phase)
        assertTrue(recovered.state.canEdit)
        assertFalse(recovered.state.canSave)

        // Once confirmed, closing for 10 minutes with an unsaved draft still expires the
        // 10-minute confirmation so Save waits for re-confirmation on reopen.
        env.read = { base }
        recovered.refresh()
        runCurrent()
        assertTrue(recovered.state.canSave)
        recovered.closePanel()
        testScheduler.advanceTimeBy(600_000)

        val heldReopen = CompletableDeferred<PersonalInstructions>()
        env.read = { heldReopen.await() }
        recovered.open()
        runCurrent()
        assertNull(recovered.state.saved)
        assertFalse(recovered.state.canSave)
        assertEquals("Draft survives 403 and rescope", recovered.state.draft?.content)

        heldReopen.complete(base.copy(version = "v2"))
        runCurrent()
        assertEquals("v2", recovered.state.saved?.version)
        assertTrue(recovered.state.canSave)
    }

    private fun withStore(
        block:
            suspend TestScope.(
                open: suspend () -> PersonalInstructionsDraftStore,
                dir: File,
            ) -> Unit,
    ) = runTest {
        val dir = temporary.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        var current: PersonalInstructionsDraftStore? = null
        suspend fun open(): PersonalInstructionsDraftStore {
            current?.close()
            return PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    dir,
                    dispatcher,
                    nowMillis = { testScheduler.currentTime },
                )
                .also { current = it }
        }
        try {
            block(::open, dir)
        } finally {
            current?.close()
        }
    }

    private fun withSession(block: suspend TestScope.(SessionEnv) -> Unit) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val store =
                PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    temporary.newFolder(),
                    dispatcher,
                    nowMillis = { testScheduler.currentTime },
                )
            val owners = ViewModelStore()
            val secondary = ViewModelStore()
            try {
                block(SessionEnv(store, owners, secondary, base))
            } finally {
                try {
                    secondary.clear()
                    owners.clear()
                    runCurrent()
                } finally {
                    store.close()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private class SessionEnv(
        val store: PersonalInstructionsDraftStore,
        val owners: ViewModelStore,
        val secondary: ViewModelStore,
        base: PersonalInstructions,
    ) {
        var read: suspend () -> PersonalInstructions = { base }
        var write: suspend (String, String) -> PersonalInstructions = { _, _ -> base }
        val service =
            object : PersonalInstructionsService {
                override suspend fun personalInstructions() = read()

                override suspend fun updatePersonalInstructions(
                    content: String,
                    ifVersion: String,
                ) = write(content, ifVersion)
            }

        fun model(
            owner: ViewModelStore,
            key: String,
            scope: WorkspaceIdentity,
            authorized: () -> Boolean = { true },
            onSessionFailure: (Exception) -> Unit = {},
        ) =
            ViewModelProvider(
                owner,
                viewModelFactory {
                    initializer {
                        PersonalInstructionsModel(
                            service,
                            store,
                            scope,
                            authorized,
                            onSessionFailure,
                        )
                    }
                },
            )[key, PersonalInstructionsModel::class.java]
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PersonalInstructionsCoalescingTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun overlappingRefreshCoalescesAnd403OrUpdateRequiredStopsRerun() = check {
        val model = openModel()
        assertEquals(1, service.reads)

        val firstRefresh = CompletableDeferred<PersonalInstructions>()
        var attempts = 0
        service.read = {
            if (++attempts == 1) firstRefresh.await()
            else service.saved.copy(content = "Trailing refresh", version = "v3")
        }
        model.refreshNow()
        assertEquals(2, service.reads)

        // Multiple overlapping refreshes coalesce into one trailing read.
        model.refresh()
        model.refreshFromForeground()
        runCurrent()
        assertEquals(2, service.reads)

        firstRefresh.completeNow(service.saved.copy(content = "First refresh", version = "v2"))
        assertEquals(3, service.reads)
        assertEquals("Trailing refresh", model.state.saved?.content)

        // 403 stops queued trailing refresh.
        val forbiddenRefresh = CompletableDeferred<PersonalInstructions>()
        service.read = { forbiddenRefresh.await() }
        model.refreshNow()
        assertEquals(4, service.reads)
        model.refresh()
        runCurrent()
        forbiddenRefresh.completeExceptionally(httpError(403))
        runCurrent()
        assertEquals(4, service.reads)
        model.assertPhase(InstructionsPhase.Unavailable)

        // UpdateRequired stops queued trailing refresh and reports session failure.
        service.read = { service.saved }
        model.refreshNow()
        assertEquals(5, service.reads)
        val updateRefresh = CompletableDeferred<PersonalInstructions>()
        service.read = { updateRefresh.await() }
        model.refreshNow()
        assertEquals(6, service.reads)
        model.refresh()
        runCurrent()
        updateRefresh.completeExceptionally(ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")))
        runCurrent()
        assertEquals(6, service.reads)
        assertEquals(1, failures.size)
        assertTrue(failures.single() is ApiFailure.UpdateRequired)
    }

    @Test
    fun closePanelClearsQueuedRefreshAndDetachHandsOffWithoutFailedFlash() = check {
        val first = openModel()
        val second = create()
        second.open()
        runCurrent()
        assertEquals(2, service.reads)

        // Closing the panel clears a queued refresh requested by that same controller.
        val heldForClose = CompletableDeferred<PersonalInstructions>()
        service.read = { heldForClose.await() }
        first.refreshNow()
        assertEquals(3, service.reads)
        second.refresh()
        second.closePanel()
        runCurrent()
        heldForClose.completeNow(service.saved.copy(version = "v2"))
        assertEquals(3, service.reads)

        // Detaching the active reader hands off a queued refresh to the surviving window without
        // flashing InstructionsPhase.Failed.
        val heldForDetach = CompletableDeferred<PersonalInstructions>()
        val handoffRead = CompletableDeferred<PersonalInstructions>()
        var detachAttempts = 0
        service.read = {
            if (++detachAttempts == 1) heldForDetach.await() else handoffRead.await()
        }
        second.open()
        runCurrent()
        first.refresh()
        runCurrent()
        assertEquals(4, service.reads)

        // Clear the second (most recently created) ViewModelStore to detach the active reader.
        val _ = create(clearPrevious = true)
        runCurrent()
        assertEquals(InstructionsRequest.Refreshing, first.state.request)
        assertEquals(InstructionsPhase.Ready, first.state.phase)
        assertEquals(5, service.reads)

        handoffRead.completeNow(service.saved.copy(content = "Handed off", version = "v3"))
        assertEquals("Handed off", first.state.saved?.content)
        assertEquals(InstructionsPhase.Ready, first.state.phase)
    }

    @Test
    fun initialReadStartUsesInjectedStoreClock() = check {
        val held = service.holdRead()
        val model = create()
        model.open()
        val startedAt = checkNotNull(model.state.initialReadStartedAt)
        advanceTimeBy(250)
        assertEquals(250L, startedAt.elapsedNow().inWholeMilliseconds)
        held.completeNow(service.saved)
        assertNull(model.state.initialReadStartedAt)
    }

    @Test
    fun immediateDispatcherDetachHandsOffQueuedRefreshWithoutFailedFlash() =
        check(immediateMain = true) {
            val first = openModel()
            val second = create()
            val heldForDetach = CompletableDeferred<PersonalInstructions>()
            val handoffRead = CompletableDeferred<PersonalInstructions>()
            var detachAttempts = 0
            service.read = {
                if (++detachAttempts == 1) heldForDetach.await() else handoffRead.await()
            }
            second.open()
            first.refresh()
            assertEquals(2, service.reads)

            val observedStates = recordStates(first)
            // Under Dispatchers.Main.immediate, ViewModelStore.clear() cancels viewModelScope
            // synchronously before onCleared() calls detach(); the queued refresh must still
            // hand off to the surviving window without flashing InstructionsPhase.Failed.
            val _ = create(clearPrevious = true)
            assertTrue(observedStates.none { it.phase == InstructionsPhase.Failed })
            assertEquals(InstructionsRequest.Refreshing, first.state.request)
            assertEquals(InstructionsPhase.Ready, first.state.phase)
            assertEquals(3, service.reads)

            handoffRead.completeNow(
                service.saved.copy(content = "Immediate handoff", version = "v2"),
            )
            assertEquals("Immediate handoff", first.state.saved?.content)
            assertEquals(InstructionsPhase.Ready, first.state.phase)
        }

    @Test
    fun transientFailureWithQueuedRefreshSuppressesIntermediateFailedFrame() =
        check(immediateMain = true) {
            val model = openModel()
            val firstGate = CompletableDeferred<PersonalInstructions>()
            val secondGate = CompletableDeferred<PersonalInstructions>()
            var attempts = 0
            service.read = {
                if (++attempts == 1) firstGate.await() else secondGate.await()
            }
            model.refresh()
            model.refresh()
            assertEquals(2, service.reads)

            val observedStates = recordStates(model)
            firstGate.completeExceptionally(httpError(400, "BAD_REQUEST", "Transient"))
            assertTrue(
                observedStates.none {
                    it.phase == InstructionsPhase.Failed || it.refreshFailure != null
                },
            )
            assertEquals(InstructionsRequest.Refreshing, model.state.request)
            assertEquals(3, service.reads)

            secondGate.completeNow(service.saved.copy(content = "Recovered", version = "v2"))
            assertEquals("Recovered", model.state.saved?.content)
            assertNull(model.state.refreshFailure)
            assertEquals(InstructionsPhase.Ready, model.state.phase)
        }
}
