package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.PersonalInstructions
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
internal abstract class PersonalInstructionsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")

    protected val PersonalInstructionsModel.state
        get() = uiState.value

    protected fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    protected fun TestScope.openModel(
        create: (Boolean) -> PersonalInstructionsModel,
        clearPrevious: Boolean = false,
    ) =
        create(clearPrevious).apply {
            open()
            runCurrent()
        }

    protected suspend fun PersonalInstructionsDraftStore.savedDraft() = load(identity).draft

    protected fun httpError(code: Int, errorCode: String? = null, message: String? = null) =
        ApiFailure.Http(code, errorCode, message, null)

    protected fun networkError(message: String) = ApiFailure.Network(IOException(message))

    protected class Service : PersonalInstructionsService {
        var saved =
            PersonalInstructions("org-a", "user-a", "Original", "2026-11-14T00:00:00Z", "v1")
        val writes = mutableListOf<Pair<String, String>>()
        var read: suspend () -> PersonalInstructions = { saved }
        var write: suspend (String, String) -> PersonalInstructions = { content, version ->
            if (version != saved.version) throw ApiFailure.Http(409, null, null, null)
            saved.copy(content = content, version = saved.version + "-next").also { saved = it }
        }

        override suspend fun personalInstructions() = read()

        override suspend fun updatePersonalInstructions(
            content: String,
            ifVersion: String,
        ): PersonalInstructions {
            writes += content to ifVersion
            return write(content, ifVersion)
        }
    }

    protected fun check(
        directory: () -> File = { temporary.newFolder() },
        action:
            suspend TestScope.(
                Service,
                PersonalInstructionsDraftStore,
                (Boolean) -> PersonalInstructionsModel,
                MutableList<Exception>,
            ) -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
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
                        PersonalInstructionsModel(service, store, identity, { true }, failures::add)
                    }
                },
            )[PersonalInstructionsModel::class.java]
        }
        try {
            action(service, store, ::model, failures)
        } finally {
            viewModels.forEach { it.clear() }
            runCurrent()
            store.close()
            Dispatchers.resetMain()
        }
    }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PersonalInstructionsModelTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun workspaceEvictionRetiresAnAttachedWindowsReadBeforeRecovery() =
        check { service, store, create, _ ->
            val window = openModel(create)
            window.edit("Unsaved edit")

            val oldResponse = CompletableDeferred<PersonalInstructions>()
            service.read = { withContext(NonCancellable) { oldResponse.await() } }
            try {
                window.refresh()
                runCurrent()
                assertEquals(InstructionsRequest.Refreshing, window.state.request)
                store.forgetConfirmed(identity)
                assertNull(window.state.saved)
                assertEquals("Unsaved edit", window.state.content)
                assertFalse(window.state.busy)

                service.read = { service.saved.copy(version = "recovered") }
                window.refresh()
                runCurrent()
                assertEquals("recovered", window.state.saved?.version)
                oldResponse.complete(service.saved)
                runCurrent()
                assertEquals("recovered", store.freshConfirmed(identity)?.version)
                assertEquals("recovered", window.state.saved?.version)
                assertEquals("Unsaved edit", window.state.content)
            } finally {
                oldResponse.complete(service.saved)
            }
        }

    @Test
    fun freshReopenAndJoiningAnOpenPanelKeepContentButExpiredReopenLoads() =
        check { service, store, create, _ ->
            val model = create(false)
            assertEquals(InstructionsPhase.Idle, model.state.phase)
            assertNull(model.state.initialReadStartedAt)
            model.open()
            assertEquals(InstructionsPhase.Loading, model.state.phase)
            assertNotNull(model.state.initialReadStartedAt)
            runCurrent()
            assertNull(model.state.initialReadStartedAt)
            advanceTimeBy(599_999)
            val response = CompletableDeferred<PersonalInstructions>()
            service.read = { response.await() }
            model.closePanel()
            model.open()
            runCurrent()
            assertEquals("Original", model.state.content)
            assertTrue(model.state.canEdit)
            advanceTimeBy(1)
            val other = create(false)
            other.open()
            assertEquals("Original", model.state.content)
            model.edit("Edit while refreshing")
            assertTrue(model.state.canSave)
            assertEquals("Edit while refreshing", other.state.content)
            assertNull(store.savedDraft())
            response.complete(service.saved.copy(content = "Updated elsewhere", version = "v2"))
            runCurrent()
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertEquals("Edit while refreshing", model.state.content)
            assertEquals("v2", model.state.saved?.version)
            assertTrue(model.state.canSave)
            assertTrue(model.discardEdits(model.state.draftRevision))
            assertEquals("Updated elsewhere", model.state.content)

            other.closePanel()
            advanceTimeBy(600_000)
            val next = CompletableDeferred<PersonalInstructions>()
            service.read = { next.await() }
            other.open()
            runCurrent()
            assertEquals(InstructionsRequest.Refreshing, model.state.request)
            assertEquals("Updated elsewhere", model.state.content)
            assertEquals("Updated elsewhere", other.state.content)
            assertTrue(model.state.canEdit)
            next.complete(service.saved.copy(content = "Latest", version = "v3"))
            runCurrent()
            assertEquals("Latest", model.state.content)

            model.closePanel()
            other.closePanel()
            advanceTimeBy(600_000)
            val reopened = CompletableDeferred<PersonalInstructions>()
            service.read = { reopened.await() }
            model.open()
            runCurrent()
            assertEquals(InstructionsPhase.Loading, model.state.phase)
            assertNull(model.state.saved)
            assertFalse(model.state.canEdit)
            reopened.complete(service.saved.copy(content = "Reopened", version = "v4"))
            runCurrent()
            assertEquals("Reopened", model.state.content)
        }

    @Test
    fun backgroundRetriesKeepOpenContentButAccessLossEvictsIt() = check { service, _, create, _ ->
        val model = openModel(create)
        var refreshAttempts = 0
        service.read = {
            refreshAttempts++
            throw networkError("refresh unavailable")
        }
        advanceTimeBy(599_999)
        model.open()
        runCurrent()
        assertEquals(1, refreshAttempts)
        assertEquals(InstructionsRequest.Refreshing, model.state.request)
        assertEquals("Original", model.state.content)
        assertTrue(model.state.canEdit)
        advance(6_000)
        assertEquals(3, refreshAttempts)
        assertEquals(InstructionsPhase.Ready, model.state.phase)
        assertEquals(InstructionsRead.RefreshFailed, model.state.read)
        assertEquals("Original", model.state.content)
        model.edit("Edit from the confirmed value")
        assertTrue(model.state.canSave)
        assertTrue(model.discardEdits(model.state.draftRevision))

        service.read = { throw httpError(403) }
        model.refresh()
        runCurrent()
        assertEquals(InstructionsPhase.Unavailable, model.state.phase)
        assertFalse(model.state.canEdit)

        val response = CompletableDeferred<PersonalInstructions>()
        service.read = { response.await() }
        model.open()
        runCurrent()
        assertEquals(InstructionsPhase.Loading, model.state.phase)
        assertNull(model.state.saved)
        response.completeExceptionally(networkError("cold read unavailable"))
        runCurrent()
        assertEquals(InstructionsPhase.Loading, model.state.phase)
        advance(6_000)
        assertEquals(InstructionsPhase.Failed, model.state.phase)
    }

    @Test
    fun editsSurviveRefreshAndConditionalClearUsesTheLatestVersion() =
        check { service, store, create, _ ->
            val model = openModel(create)
            model.edit("本地 **draft** 👋\nsecond line")
            assertEquals("本地 **draft** 👋\nsecond line", model.state.content)
            service.saved = service.saved.copy(content = "Changed on Web", version = "external")
            model.refresh()
            runCurrent()
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertEquals("本地 **draft** 👋\nsecond line", model.state.content)
            assertEquals("external", model.state.saved?.version)
            assertTrue(model.state.canSave)
            advanceTimeBy(599_999)
            model.edit("")
            service.write = { content, version ->
                val durable = checkNotNull(store.savedDraft())
                assertTrue(durable.attempted)
                assertEquals(content, durable.content)
                assertEquals(version, durable.base.version)
                service.saved.copy(content = content, version = "cleared").also {
                    service.saved = it
                }
            }
            model.save()
            model.save()
            runCurrent()
            assertEquals(listOf("" to "external"), service.writes)
            assertEquals("", service.saved.content)
            assertNull(model.state.draft)
            assertNull(store.savedDraft())

            advanceTimeBy(1)
            assertNull(store.freshConfirmed(identity.copy(workspaceId = "org-b")))
            assertNull(store.freshConfirmed(identity.copy(userId = "user-b")))
            val response = CompletableDeferred<PersonalInstructions>()
            service.read = { response.await() }
            model.closePanel()
            model.open()
            runCurrent()
            assertEquals(InstructionsRequest.Refreshing, model.state.request)
            assertEquals("", model.state.saved?.content)
            assertTrue(model.state.canEdit)
            response.complete(service.saved)
            runCurrent()
        }

    @Test
    fun refreshClearsAnEditThatExactlyMatchesTheNewServerValue() =
        check { service, store, create, _ ->
            val model = openModel(create)
            model.edit("Same new text")
            service.saved = service.saved.copy(content = "Same new text", version = "v2")
            model.refresh()
            runCurrent()
            assertEquals("Same new text", model.state.content)
            assertEquals("v2", model.state.saved?.version)
            assertNull(model.state.draft)
            assertNull(store.savedDraft())
            assertFalse(model.state.canSave)
            model.save()
            runCurrent()
            assertTrue(service.writes.isEmpty())
        }

    @Test
    fun staleSaveRequiresAnotherExplicitSaveAgainstTheLatestVersion() =
        check { service, store, create, _ ->
            val model = openModel(create)
            val old = service.saved
            service.saved = service.saved.copy(content = "Changed on Web", version = "v2")
            val heldRefresh = CompletableDeferred<PersonalInstructions>()
            var reads = 0
            service.read = { if (reads++ == 0) heldRefresh.await() else service.saved }
            val write = service.write
            service.write = { content, version ->
                val journal = checkNotNull(store.savedDraft())
                assertTrue(journal.attempted)
                assertEquals(version, journal.base.version)
                write(content, version)
            }
            model.refresh()
            runCurrent()
            model.edit("My local edit")
            assertTrue(model.state.canSave)
            model.save()
            runCurrent()
            heldRefresh.complete(old)
            runCurrent()
            assertEquals(1, reads)
            assertEquals(listOf("My local edit" to "v1"), service.writes)
            assertEquals("My local edit", model.state.content)
            assertTrue(model.state.saveRejected)
            assertTrue(model.state.canSave)
            model.save()
            runCurrent()
            assertEquals(2, reads)
            assertEquals(listOf("My local edit" to "v1", "My local edit" to "v2"), service.writes)
            assertEquals("My local edit", model.state.content)
            assertEquals("My local edit", service.saved.content)
            assertNull(store.savedDraft())

            model.edit("New edit")
            service.write = { _, _ -> throw httpError(409) }
            model.save()
            runCurrent()
            assertEquals(3, service.writes.size)
            assertEquals(2, reads)
            assertTrue(model.state.saveRejected)
            assertEquals("New edit", model.state.content)
            assertTrue(model.state.canSave)
            assertNull(store.savedDraft())
        }

    @Test
    fun anAcceptedButDisconnectedSaveStaysEditableUntilANormalRead() =
        check { service, store, create, _ ->
            val model = openModel(create)
            var reads = 0
            service.read = { service.saved.also { reads++ } }
            model.edit("New Instructions")
            service.write = { content, _ ->
                service.saved = service.saved.copy(content = content, version = "committed")
                throw networkError("response lost")
            }
            model.save()
            runCurrent()
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertEquals("New Instructions", model.state.content)
            assertEquals("Original", model.state.saved?.content)
            assertTrue(model.state.canSave)
            assertTrue(model.state.saveRejected)
            assertFalse(model.state.saveConfirmed)
            assertEquals(0, reads)
            assertEquals(1, service.writes.size)
            model.refresh()
            runCurrent()
            assertEquals(1, reads)
            assertNull(model.state.draft)
            assertFalse(model.state.saveConfirmed)
            assertNull(store.savedDraft())
            assertEquals(1, service.writes.size)
        }

    @Test
    fun failedSaveRestoresEditingAndNextTapRefreshesTheBase() = check { service, store, create, _ ->
        val model = openModel(create)
        model.edit("Frozen intent")
        service.write = { _, _ -> throw networkError("unknown outcome") }
        var reads = 0
        service.read = { service.saved.also { reads++ } }
        model.save()
        runCurrent()
        assertEquals(0, reads)
        assertEquals(InstructionsPhase.Ready, model.state.phase)
        assertEquals(InstructionsRead.Ready, model.state.read)
        assertTrue(model.state.saveRejected)
        assertTrue(model.state.canEdit)
        assertTrue(model.state.canSave)
        assertEquals("Frozen intent", model.state.content)
        assertEquals(1, service.writes.size)
        assertNull(store.savedDraft())
        model.edit("Edited after failure")
        assertFalse(model.state.saveRejected)
        assertEquals(InstructionsRead.Ready, model.state.read)
        service.saved = service.saved.copy(content = "Changed on Web", version = "v2")
        service.write = { content, version ->
            assertEquals("v2", version)
            service.saved.copy(content = content, version = "confirmed").also { service.saved = it }
        }
        model.save()
        model.save()
        runCurrent()
        assertEquals(2, service.writes.size)
        assertEquals(1, reads)
        assertNull(model.state.draft)
        assertEquals("Edited after failure", service.saved.content)
    }

    @Test
    fun aRetryWithAnUnavailableBaseRetainsTheEditWithoutSubmitting() =
        check { service, store, create, _ ->
            val model = openModel(create)
            model.edit("My edit")
            service.write = { _, _ -> throw networkError("response lost") }
            model.save()
            runCurrent()
            var reads = 0
            service.read = {
                reads++
                throw networkError("offline")
            }
            model.save()
            runCurrent()
            assertEquals(1, reads)
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertEquals("My edit", model.state.content)
            assertEquals("Original", model.state.saved?.content)
            assertTrue(model.state.saveRejected)
            assertTrue(model.state.canSave)
            assertNull(store.savedDraft())
            assertEquals(listOf("My edit" to "v1"), service.writes)
        }

    @Test
    fun featureLocal403DoesNotRetireWorkspaceAndNulNeverBecomesASave() =
        check { service, store, create, failures ->
            service.read = { throw httpError(403, "FORBIDDEN", "Unavailable") }
            val model = openModel(create)
            assertEquals(InstructionsPhase.Unavailable, model.state.phase)
            assertTrue(failures.isEmpty())
            service.read = { service.saved }
            model.refresh()
            runCurrent()
            model.edit("bad\u0000text")
            model.save()
            runCurrent()
            assertFalse(model.state.canSave)
            assertTrue(service.writes.isEmpty())
            model.edit("Write denied")
            service.write = { _, _ -> throw httpError(403, "FORBIDDEN", "Unavailable") }
            model.save()
            runCurrent()
            assertEquals(InstructionsPhase.Unavailable, model.state.phase)
            assertNull(store.freshConfirmed(identity))
            assertTrue(failures.isEmpty())
            service.read = { throw httpError(401) }
            model.refresh()
            runCurrent()
            assertEquals(1, failures.size)
        }

    @Test
    fun localIntentRestoresWhenTheInstructionsReadFails() =
        check { service, store, create, failures ->
            openModel(create)
            store.persist(identity, InstructionsDraft("Keep my offline draft 👋", service.saved))
            runCurrent()
            advanceTimeBy(600_000)
            service.read = { throw networkError("offline") }
            val model = openModel(create, clearPrevious = true)
            advance(6_000)
            assertEquals(InstructionsPhase.Failed, model.state.phase)
            assertEquals("Keep my offline draft 👋", model.state.content)
            assertEquals("v1", model.state.draft?.base?.version)
            model.edit(service.saved.content)
            runCurrent()
            assertEquals(service.saved.content, model.state.content)
            assertTrue(model.state.canEdit)
            assertNotNull(model.state.draft)
            service.read = { service.saved }
            model.refresh()
            runCurrent()
            assertEquals(InstructionsPhase.Ready, model.state.phase)
            assertNull(model.state.draft)
            assertNull(store.savedDraft())
            service.read = { throw networkError("offline again") }
            model.refresh()
            runCurrent()
            advance(6_000)
            model.edit("Continue editing offline")
            runCurrent()
            assertNull(store.savedDraft())
            assertTrue(service.writes.isEmpty())
            assertTrue(failures.isEmpty())
            service.read = { service.saved }
            model.refresh()
            runCurrent()
            model.save()
            runCurrent()
            assertEquals(listOf("Continue editing offline" to "v1"), service.writes)
            assertNull(store.savedDraft())
        }

    @Test
    fun aFailedAtomicCommitCannotAuthorizeARemoteSave() = check { service, store, create, _ ->
        val model = openModel(create)
        model.edit("Must be durable before save")
        runCurrent()
        assertEquals(InstructionsCommit.Committed, store.persist(identity, null).await())
        val directory = temporary.root.listFiles()!!.single()
        val document = directory.listFiles()!!.single()
        val retained = temporary.root.resolve("retained-instructions.json")
        assertTrue(document.renameTo(retained))
        assertTrue(document.mkdir())
        val obstruction = document.resolve("blocked")
        obstruction.writeText("The atomic destination cannot be replaced")

        model.save()
        runCurrent()
        assertTrue(service.writes.isEmpty())
        assertEquals("Original", service.saved.content)
        assertTrue(model.state.localFailure)
        assertEquals("Must be durable before save", model.state.content)
        assertNull(store.savedDraft())
        assertFalse(store.load(identity).durable)

        assertTrue(obstruction.delete())
        assertTrue(document.delete())
        assertTrue(retained.renameTo(document))
        assertTrue(model.state.canSave)
        model.save()
        runCurrent()
        assertFalse(model.state.localFailure)
        assertEquals(listOf("Must be durable before save" to "v1"), service.writes)
        assertEquals("Must be durable before save", service.saved.content)
        assertNull(store.savedDraft())
    }

    @Test
    fun persistenceFailureKeepsTheOnlyIntentAndPreventsRemoteMutation() =
        check({ temporary.newFile() }) { service, store, create, _ ->
            val model = openModel(create)
            model.edit("Never lose this")
            runCurrent()
            model.save()
            runCurrent()
            assertTrue(service.writes.isEmpty())
            assertEquals("Never lose this", model.state.content)
            assertNull(store.savedDraft())
            assertFalse(store.load(identity).durable)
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
        }) { service, store, create, _ ->
            val model = openModel(create)
            model.edit("Keep this edit")
            model.save()
            runCurrent()

            val failed = model.state
            assertTrue(store.load(identity).durable)
            assertFalse(failed.localFailure)
            assertTrue(failed.saveRejected)
            assertEquals("Keep this edit", failed.content)
            assertTrue(failed.canSave)
            assertTrue(service.writes.isEmpty())

            model.save()
            runCurrent()
            assertEquals(listOf("Keep this edit" to "v1"), service.writes)
            assertTrue(model.state.saveConfirmed)
        }

    @Test
    fun neverDispatchedSaveDoesNotRestoreAnUnsubmittedDraftAfterOwnerReplacement() =
        check({ temporary.newFile() }) { service, store, create, _ ->
            var model = openModel(create)
            model.edit("Never dispatched")
            model.save()
            runCurrent()
            assertTrue(service.writes.isEmpty())
            assertTrue(model.state.canEdit)
            assertNull(store.savedDraft())

            model = openModel(create, clearPrevious = true)
            assertEquals("Original", model.state.content)
            assertTrue(model.state.canEdit)
            assertTrue(model.state.localFailure)
            model.edit("Continue editing")
            runCurrent()
            assertNull(store.savedDraft())
            assertTrue(service.writes.isEmpty())

            model.edit(service.saved.content)
            runCurrent()
            assertTrue(model.state.localFailure)
            assertTrue(temporary.root.listFiles()!!.single().delete())
            model.closePanel()
            model.open()
            runCurrent()
            assertFalse(model.state.localFailure)
            assertEquals(RestoredInstructionsDraft(null, true), store.load(identity))
            assertTrue(service.writes.isEmpty())
        }

    @Test
    fun currentControllersShareTheFrozenSaveAndRetainTheNextAcceptedDraft() =
        check { service, store, create, _ ->
            val first = create(false)
            val second = create(false)
            first.open()
            second.open()
            runCurrent()
            first.edit("First draft")
            second.edit("Latest accepted draft")
            assertEquals("Latest accepted draft", first.state.content)

            val held = CompletableDeferred<Unit>()
            service.write = { content, version ->
                val durable = checkNotNull(store.savedDraft())
                assertTrue(durable.attempted)
                assertEquals(content, durable.content)
                assertEquals(version, durable.base.version)
                held.await()
                service.saved.copy(content = content, version = "v2").also { service.saved = it }
            }
            try {
                first.save()
                second.edit("Not accepted while saving")
                second.save()
                assertFalse(second.state.canEdit)
                runCurrent()
                assertEquals(listOf("Latest accepted draft" to "v1"), service.writes)
                val live = openModel(create, clearPrevious = true)
                assertEquals(InstructionsPhase.Saving, live.state.phase)
                held.complete(Unit)
                runCurrent()
                assertEquals("Latest accepted draft", live.state.content)
                live.edit("Next accepted draft")
                runCurrent()
                assertEquals("Next accepted draft", first.state.content)
                assertNull(store.savedDraft())
                val replacement = openModel(create, clearPrevious = true)
                assertEquals("Next accepted draft", replacement.state.content)
            } finally {
                held.complete(Unit)
            }
        }

    @Test
    fun retiringTheSendingControllerKeepsSharedRecoveryAndFencesItsLateResponse() =
        check { service, store, create, _ ->
            val observer = openModel(create)
            val sender = create(false)
            sender.edit("Committed before cancellation")
            val response = CompletableDeferred<Unit>()
            service.write = { content, _ ->
                val committed = service.saved.copy(content = content, version = "v2")
                service.saved = committed
                withContext(NonCancellable) {
                    response.await()
                    committed
                }
            }
            try {
                sender.save()
                runCurrent()
                val replacement = create(true)
                assertEquals(InstructionsPhase.Ready, observer.state.phase)
                assertTrue(observer.state.canEdit)
                assertTrue(observer.state.saveRejected)
                assertTrue(checkNotNull(store.savedDraft()).attempted)
                replacement.refresh()
                runCurrent()
                assertEquals("Committed before cancellation", observer.state.content)
                assertTrue(observer.state.canEdit)
                observer.edit("Newer unsaved input")
                runCurrent()
                response.complete(Unit)
                runCurrent()
                assertEquals("Newer unsaved input", replacement.state.content)
                assertNull(store.savedDraft())
                assertEquals(1, service.writes.size)
            } finally {
                response.complete(Unit)
            }
        }

    @Test
    fun retirementBeforeDispatchUnfreezesTheSharedIntentWithoutLosingNewInput() =
        check { service, store, create, _ ->
            val first = openModel(create)
            first.edit("Save cancelled in preparation")
            first.save()
            // Retire before the IO dispatcher can acknowledge preparation or start HTTP.
            val replacement = openModel(create, clearPrevious = true)
            assertTrue(replacement.state.canEdit)
            assertNull(store.savedDraft())
            replacement.edit("Replacement input")
            runCurrent()
            assertNull(store.savedDraft())
            assertTrue(service.writes.isEmpty())
        }

    @Test
    fun retiringARefreshKeepsAnOfflineUndoProvisionalForTheRemainingController() =
        check { service, store, create, _ ->
            val observer = openModel(create)
            val reader = create(false)
            observer.edit("Local draft")
            val response = CompletableDeferred<PersonalInstructions>()
            service.read = { response.await() }
            try {
                reader.refresh()
                runCurrent()
                val _ = create(true)
                assertEquals(InstructionsPhase.Failed, observer.state.phase)
                observer.edit("Original")
                runCurrent()
                assertNotNull(observer.state.draft)
                assertNull(store.savedDraft())
                assertFalse(observer.state.canSave)
                service.saved = service.saved.copy(content = "Changed on Web", version = "v2")
                service.read = { service.saved }
                observer.refresh()
                runCurrent()
                assertEquals(InstructionsPhase.Ready, observer.state.phase)
                assertEquals("Original", observer.state.content)
                assertTrue(observer.state.canSave)
                assertTrue(service.writes.isEmpty())
            } finally {
                response.complete(service.saved)
            }
        }

    @Test
    fun retiredSaveCannotClearAReplacementEditorsRecoveryDocument() =
        check { service, store, create, _ ->
            val old = openModel(create)
            old.edit("Accepted later")
            val held = CompletableDeferred<Unit>()
            service.write = { content, _ ->
                withContext(NonCancellable) {
                    held.await()
                    service.saved.copy(content = content, version = "late-server").also {
                        service.saved = it
                    }
                }
            }
            try {
                old.save()
                runCurrent()
                service.read = { throw networkError("read unavailable") }
                val fresh = openModel(create, clearPrevious = true)
                advance(6_000)
                assertEquals(InstructionsPhase.Ready, fresh.state.phase)
                assertTrue(fresh.state.saveRejected)
                held.complete(Unit)
                runCurrent()
                assertTrue(checkNotNull(store.savedDraft()).attempted)
                service.read = { service.saved }
                fresh.refresh()
                runCurrent()
                assertEquals("Accepted later", fresh.state.content)
                assertNull(fresh.state.draft)
                assertNull(store.savedDraft())
                assertEquals(1, service.writes.size)
            } finally {
                held.complete(Unit)
                runCurrent()
            }
        }
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal class PersonalInstructionsDiscardTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun discardConfirmationSurvivesARefreshButCannotClearNewInputInAnotherWindow() =
        check { service, store, create, _ ->
            val first = openModel(create)
            val second = create(false)
            first.edit("Original draft")
            val originalRevision = first.state.draftRevision
            second.edit("New draft")
            assertFalse(first.discardEdits(originalRevision))
            assertEquals("New draft", first.state.content)
            second.edit("Original draft")
            assertFalse(first.discardEdits(originalRevision))
            second.edit("New draft")
            val confirmedRevision = second.state.draftRevision
            service.saved = service.saved.copy(content = "Changed on Web", version = "v2")
            second.refresh()
            runCurrent()
            assertEquals("New draft", first.state.content)
            assertTrue(second.state.canSave)
            assertTrue(first.discardEdits(confirmedRevision))
            assertEquals("Changed on Web", second.state.content)
            assertNull(store.savedDraft())
        }

    @Test
    fun discardConfirmationSurvivesResolvingAnInterruptedSave() =
        check { service, store, create, _ ->
            openModel(create)
            store
                .persist(
                    identity,
                    InstructionsDraft("Interrupted draft", service.saved, attempted = true),
                )
                .await()

            val read = CompletableDeferred<PersonalInstructions>()
            service.read = { read.await() }
            val model = openModel(create, clearPrevious = true)
            assertTrue(model.state.canEdit)
            val confirmedRevision = model.state.draftRevision

            service.saved = service.saved.copy(content = "Changed on Web", version = "v2")
            read.complete(service.saved)
            runCurrent()
            assertEquals("Interrupted draft", model.state.content)
            assertTrue(model.discardEdits(confirmedRevision))
            assertEquals("Changed on Web", model.state.content)
            assertNull(store.savedDraft())
        }

    @Test
    fun unconfirmedSaveCanBeDiscardedImmediately() = check { service, store, create, _ ->
        val model = openModel(create)
        model.edit("Frozen intent")
        service.write = { _, _ -> throw networkError("response lost") }
        model.save()
        runCurrent()
        assertEquals(InstructionsPhase.Ready, model.state.phase)
        assertTrue(model.state.canSave)
        assertTrue(model.discardEdits(model.state.draftRevision))
        runCurrent()
        assertEquals("Original", model.state.content)
        assertNull(store.savedDraft())
        assertEquals(1, service.writes.size)
    }
}
