package ai.okou.android.instructions

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PersonalInstructionsStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val identity = WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")
    private val base =
        PersonalInstructions("org-a", "user-a", "Saved", "2026-11-14T00:00:00Z", "v1")

    private val PersonalInstructionsModel.state
        get() = uiState.value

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

    @OptIn(ExperimentalCoroutinesApi::class)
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

    @OptIn(ExperimentalCoroutinesApi::class)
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

    @OptIn(ExperimentalCoroutinesApi::class)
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

    @OptIn(ExperimentalCoroutinesApi::class)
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
