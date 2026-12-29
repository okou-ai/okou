@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.instructions

import ai.okou.android.api.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.instructions.PersonalInstructionsDraftStore as DraftStore
import androidx.lifecycle.*
import androidx.lifecycle.viewmodel.*
import androidx.test.core.app.ApplicationProvider
import java.io.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
internal abstract class PersonalInstructionsModelTestFixture {
    @get:Rule val temporary = TemporaryFolder()
    protected val identity =
        WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")

    protected val PersonalInstructionsModel.state
        get() = uiState.value

    protected fun networkError(message: String) = ApiFailure.Network(IOException(message))

    protected class Service : PersonalInstructionsService {
        var saved =
            PersonalInstructions("org-a", "user-a", "Original", "2026-11-14T00:00:00Z", "v1")
        var reads = 0
        val writes = mutableListOf<Pair<String, String>>()
        var read: suspend () -> PersonalInstructions = { saved }
        var write: suspend (String, String) -> PersonalInstructions = { content, version ->
            if (version != saved.version) throw httpError(409)
            updateSaved(content = content, version = saved.version + "-next")
        }

        fun updateSaved(content: String, version: String): PersonalInstructions =
            saved.copy(content = content, version = version).also { saved = it }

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
        val store: DraftStore,
        val failures: MutableList<Exception>,
        private val viewModels: MutableList<ViewModelStore>,
    ) {
        fun viewModelStore(): ViewModelStore = ViewModelStore().also { viewModels += it }

        fun model(
            owner: ViewModelStore,
            key: String,
            modelIdentity: WorkspaceIdentity = identity,
            authorized: () -> Boolean = { true },
            onSessionFailure: (Exception) -> Unit = {},
        ): PersonalInstructionsModel =
            ViewModelProvider(
                owner,
                viewModelFactory {
                    initializer {
                        PersonalInstructionsModel(
                            service,
                            store,
                            modelIdentity,
                            authorized,
                            onSessionFailure,
                        )
                    }
                },
            )[key, PersonalInstructionsModel::class.java]

        fun create(clearPrevious: Boolean = false): PersonalInstructionsModel {
            if (clearPrevious) viewModels.lastOrNull()?.clear()
            return ViewModelProvider(
                viewModelStore(),
                viewModelFactory {
                    initializer {
                        PersonalInstructionsModel(service, store, identity, { true }, failures::add)
                    }
                },
            )[PersonalInstructionsModel::class.java]
        }

        fun openModel(clearPrevious: Boolean = false) = create(clearPrevious).also { it.openNow() }

        fun advanceTimeBy(ms: Long) = scope.advanceTimeBy(ms)

        fun runCurrent() = scope.runCurrent()

        fun advance(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }

        fun PersonalInstructionsModel.openNow() {
            open()
            runCurrent()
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
            openNow()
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
    }

    protected fun check(
        directory: () -> File = { temporary.newFolder() },
        action: suspend InstructionsEnv.() -> Unit,
    ) = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        try {
            val service = Service()
            val store =
                DraftStore(
                    ApplicationProvider.getApplicationContext(),
                    directory(),
                    dispatcher,
                    nowMillis = { testScheduler.currentTime },
                )
            val viewModels = mutableListOf<ViewModelStore>()
            val failures = mutableListOf<Exception>()
            try {
                InstructionsEnv(this, service, store, failures, viewModels).action()
            } finally {
                try {
                    viewModels.asReversed().forEach(ViewModelStore::clear)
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

internal class PersonalInstructionsModelTest : PersonalInstructionsModelTestFixture() {
    @Test
    fun backgroundRetriesKeepOpenContentButAccessLossEvictsIt() = check {
        val model = openModel()
        service.reads = 0
        service.read = { throw networkError("refresh unavailable") }
        advanceTimeBy(599_999)
        model.openNow()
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
        model.openNow()
        model.assertPhase(InstructionsPhase.Loading)
        assertNull(model.state.saved)
        response.completeExceptionally(networkError("cold read unavailable"))
        runCurrent()
        model.assertPhase(InstructionsPhase.Loading)
        advance(6_000)
        model.assertPhase(InstructionsPhase.Failed)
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
        service.read = { throw httpError(403, "FORBIDDEN", message = "Unavailable") }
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
        service.write = { _, _ -> throw httpError(403, "FORBIDDEN", message = "Unavailable") }
        model.saveNow()
        model.assertPhase(InstructionsPhase.Unavailable)
        assertNull(store.freshConfirmed(identity))
        assertTrue(failures.isEmpty())
        service.read = { throw httpError(401) }
        model.refreshNow()
        assertEquals(1, failures.size)
    }

    @Test
    fun aFailedAtomicCommitCannotAuthorizeARemoteSave() = check {
        val model = openModel()
        model.editNow("Must be durable before save")
        assertEquals(InstructionsCommit.Committed, store.persist(identity, null).await())
        val document = temporary.root.listFiles()!!.single().listFiles()!!.single()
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
}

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

    private val base =
        PersonalInstructions("org-a", "user-a", "Saved", "2026-11-14T00:00:00Z", "v1")

    @Test
    fun unauthorizedReadAndWriteEvictConfirmedMemorySnapshotBeforeRetiringSession() = check {
        service.saved = base
        val owners = viewModelStore()
        val secondary = viewModelStore()
        var active = true
        fun createModel(key: String, modelIdentity: WorkspaceIdentity = identity) =
            model(owners, key, modelIdentity, { active }) {
                active = false
                owners.clear()
            }
        val first = createModel("first")
        val sibling = model(secondary, "secondary", identity)
        first.open()
        sibling.openNow()
        assertEquals(base, store.freshConfirmed(identity))
        assertEquals(base, sibling.state.saved)
        assertNull(store.freshConfirmed(identity.copy(sessionId = "other-session")))

        // 401 on read evicts the cached snapshot and shared owner state even when onFailure
        // synchronously retires the active controller while a sibling window stays attached.
        service.read = { throw httpError(401) }
        first.refreshNow()
        assertFalse(active)
        assertNull(store.freshConfirmed(identity))
        assertNull(sibling.state.saved)
        assertNull(sibling.state.refreshFailure)
        assertEquals(InstructionsPhase.Failed, sibling.state.phase)

        // Re-attaching with a new sessionId while a sibling controller kept the shared owner
        // alive records confirmed snapshots under the active controller's identity.
        active = true
        service.read = { base }
        val reauthenticatedIdentity = identity.copy(sessionId = "session-b")
        val second = createModel("second", reauthenticatedIdentity)
        secondary.clear()
        second.openNow()
        assertEquals(base, store.freshConfirmed(reauthenticatedIdentity))
        assertNull(store.freshConfirmed(identity))

        // Unauthenticated on save evicts the cached snapshot and clears the durable attempted
        // journal before session retirement.
        service.write = { _, _ -> throw ApiFailure.Unauthenticated() }
        second.edit("Updated instructions")
        second.saveNow()
        assertFalse(active)
        assertNull(store.freshConfirmed(reauthenticatedIdentity))
        assertNull(store.load(reauthenticatedIdentity).draft)

        // When a kept draft survives 401 on a shared owner and a subsequent read fails
        // transiently, the open draft editor stays editable using the draft's base without
        // dropping edits or collapsing when matching the unconfirmed base text.
        active = true
        service.read = { base }
        val third = createModel("third", reauthenticatedIdentity)
        val keptWindow = model(secondary, "kept", reauthenticatedIdentity)
        third.open()
        keptWindow.openNow()
        keptWindow.edit("Updated instructions")
        service.read = { throw httpError(401) }
        third.refreshNow()
        assertNull(keptWindow.state.saved)
        assertEquals("Updated instructions", keptWindow.state.draft?.content)

        service.read = { throw httpError(503, retryAfter = 0) }
        keptWindow.refreshNow()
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
        service.read = { staleRead.await() }
        keptWindow.refreshNow()
        assertEquals(InstructionsRequest.Reading, keptWindow.state.request)
        val rescopedIdentity = reauthenticatedIdentity.copy(authorizationScope = "scope-b")
        active = true
        service.read = { base.copy(content = "Rescoped instructions", version = "v3") }
        val rescoped = createModel("rescoped", rescopedIdentity)
        staleRead.complete(base.copy(content = "Stale scope instructions", version = "v2"))
        runCurrent()
        assertNull(store.freshConfirmed(reauthenticatedIdentity))
        assertNull(rescoped.state.saved)
        rescoped.openNow()
        assertEquals("Rescoped instructions", rescoped.state.saved?.content)
        assertEquals("Rescoped instructions", store.freshConfirmed(rescopedIdentity)?.content)
        assertNull(keptWindow.state.saved)
        service.read = { base }
        keptWindow.refreshNow()
        assertNull(store.freshConfirmed(reauthenticatedIdentity))
        assertEquals("Rescoped instructions", rescoped.state.saved?.content)

        // A slower window may process the old sign-in or membership loss after recovery.
        store.forgetSession(identity.apiOrigin, identity.userId, identity.sessionId)
        store.forgetConfirmed(reauthenticatedIdentity)
        assertEquals("Rescoped instructions", rescoped.state.saved?.content)
        assertEquals("Rescoped instructions", store.freshConfirmed(rescopedIdentity)?.content)
    }

    @Test
    fun rescopingAndExpiredReopenWithADraftDoNotLeakUnavailableOrStaleBase() = check {
        service.saved = base
        val owners = viewModelStore()
        val secondary = viewModelStore()
        // An open window evicted when a new authorizationScope attaches settles to Failed
        // rather than remaining stuck in Idle, and the replacement scope does not inherit
        // a 403 Unavailable verdict from the retired scope.
        val openWindow = model(owners, "open", identity.copy(authorizationScope = "s1"))
        openWindow.openNow()
        assertEquals(InstructionsPhase.Ready, openWindow.state.phase)

        val granted = model(secondary, "granted", identity.copy(authorizationScope = "s2"))
        assertEquals(InstructionsPhase.Failed, openWindow.state.phase)
        assertEquals(InstructionsPhase.Idle, granted.state.phase)

        granted.openNow()
        granted.edit("Draft survives 403 and rescope")
        service.write = { _, _ -> throw httpError(403) }
        granted.saveNow()
        assertEquals(InstructionsPhase.Unavailable, granted.state.phase)

        val recovered = model(owners, "recovered", identity.copy(authorizationScope = "s3"))
        assertEquals(InstructionsPhase.Idle, recovered.state.phase)
        assertEquals("Draft survives 403 and rescope", recovered.state.draft?.content)

        // Offline reopen in the new scope settles to Failed (keeping the draft editable)
        // instead of inheriting the previous scope's Unavailable verdict.
        service.read = { throw httpError(503, retryAfter = 0) }
        recovered.openNow()
        assertEquals(InstructionsPhase.Failed, recovered.state.phase)
        assertTrue(recovered.state.canEdit)
        assertFalse(recovered.state.canSave)

        // Once confirmed, closing for 10 minutes with an unsaved draft still expires the
        // 10-minute confirmation so Save waits for re-confirmation on reopen.
        service.read = { base }
        recovered.refreshNow()
        assertTrue(recovered.state.canSave)
        recovered.closePanel()
        advanceTimeBy(600_000)

        val heldReopen = CompletableDeferred<PersonalInstructions>()
        service.read = { heldReopen.await() }
        recovered.openNow()
        assertNull(recovered.state.saved)
        assertFalse(recovered.state.canSave)
        assertEquals("Draft survives 403 and rescope", recovered.state.draft?.content)

        heldReopen.completeNow(base.copy(version = "v2"))
        assertEquals("v2", recovered.state.saved?.version)
        assertTrue(recovered.state.canSave)
    }
}
