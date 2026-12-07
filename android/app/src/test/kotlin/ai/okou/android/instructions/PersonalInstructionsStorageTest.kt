package ai.okou.android.instructions

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.PersonalInstructions
import ai.okou.android.auth.WorkspaceIdentity
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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
@Config(sdk = [35], application = TestOkouApplication::class)
class PersonalInstructionsStorageTest {
    @get:Rule val temporary = TemporaryFolder()
    private val identity = WorkspaceIdentity("https://api.example/", "user-a", "session-a", "org-a")
    private val base =
        PersonalInstructions("org-a", "user-a", "Saved", "2026-11-14T00:00:00Z", "v1")

    @Test
    fun supersededPreparationIsNotADurableReceiptForTheAttempt() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
            )
        try {
            val attempt =
                store.persist(identity, InstructionsDraft("Attempt", base, attempted = true))
            val newer = store.persist(identity, InstructionsDraft("Newer draft", base))
            assertEquals(InstructionsCommit.Superseded, attempt.await())
            assertEquals(InstructionsCommit.Committed, newer.await())
            val restored = store.load(identity)
            assertEquals("Newer draft", restored.draft?.content)
            assertFalse(checkNotNull(restored.draft).attempted)
            assertTrue(restored.durable)
        } finally {
            store.close()
        }
    }

    @Test
    fun latestScopedIntentReopensWithoutBundleOrSqliteRowLimits() = runTest {
        val directory = temporary.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        var store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                directory,
                dispatcher,
            )
        val large = "指令👋".repeat(350_000)
        val other = identity.copy(workspaceId = "org-b")
        try {
            repeat(30) { store.persist(identity, InstructionsDraft("edit-$it", base)) }
            store.persist(identity, null)
            store.persist(identity, InstructionsDraft(large, base, attempted = true)).await()
            store
                .persist(other, InstructionsDraft("Other workspace", base.copy(orgId = "org-b")))
                .await()
            store.close()
            store =
                PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    directory,
                    dispatcher,
                )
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
        } finally {
            store.close()
        }
    }

    @Test
    fun unreadableDocumentDoesNotBecomeAnEmptyOverwrite() = runTest {
        val directory = temporary.newFolder()
        val dispatcher = StandardTestDispatcher(testScheduler)
        var store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                directory,
                dispatcher,
            )
        try {
            store.persist(identity, InstructionsDraft("Only copy", base)).await()
            store.close()
            val document = directory.listFiles()!!.single()
            document.writeText("interrupted-or-corrupt-document")
            store =
                PersonalInstructionsDraftStore(
                    ApplicationProvider.getApplicationContext(),
                    directory,
                    dispatcher,
                )
            var failure: Exception? = null
            try {
                store.load(identity)
            } catch (error: Exception) {
                failure = error
            }
            assertNotNull(failure)
            assertEquals("interrupted-or-corrupt-document", document.readText())
        } finally {
            store.close()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun unauthorizedReadAndWriteEvictConfirmedMemorySnapshotBeforeRetiringSession() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        var readBehavior: suspend () -> PersonalInstructions = { base }
        var writeBehavior: suspend (String, String) -> PersonalInstructions = { _, _ -> base }
        val service =
            object : PersonalInstructionsService {
                override suspend fun personalInstructions() = readBehavior()

                override suspend fun updatePersonalInstructions(
                    content: String,
                    ifVersion: String,
                ) = writeBehavior(content, ifVersion)
            }
        var active = true
        val owners = ViewModelStore()
        fun createModel(key: String, modelIdentity: WorkspaceIdentity = identity) =
            ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        PersonalInstructionsModel(service, store, modelIdentity, { active }) {
                            active = false
                            owners.clear()
                        }
                    }
                },
            )[key, PersonalInstructionsModel::class.java]
        val secondaryStore = ViewModelStore()
        try {
            val first = createModel("first")
            val secondary =
                ViewModelProvider(
                    secondaryStore,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(service, store, identity, { true }, {})
                        }
                    },
                )["secondary", PersonalInstructionsModel::class.java]
            first.open()
            secondary.open()
            runCurrent()
            assertEquals(base, store.freshConfirmed(identity))
            assertEquals(base, secondary.uiState.value.saved)
            assertNull(store.freshConfirmed(identity.copy(sessionId = "other-session")))

            // 401 on read evicts the cached snapshot and shared owner state even when onFailure
            // synchronously retires the active controller while a sibling window stays attached.
            readBehavior = { throw ApiFailure.Http(401, null, null, null) }
            first.refresh()
            runCurrent()
            assertFalse(active)
            assertNull(store.freshConfirmed(identity))
            assertNull(secondary.uiState.value.saved)
            assertNull(secondary.uiState.value.refreshFailure)
            assertEquals(InstructionsPhase.Failed, secondary.uiState.value.phase)

            // Re-attaching with a new sessionId while a sibling controller kept the shared owner
            // alive records confirmed snapshots under the active controller's identity.
            active = true
            readBehavior = { base }
            val reauthenticatedIdentity = identity.copy(sessionId = "session-b")
            val second = createModel("second", reauthenticatedIdentity)
            secondaryStore.clear()
            second.open()
            runCurrent()
            assertEquals(base, store.freshConfirmed(reauthenticatedIdentity))
            assertNull(store.freshConfirmed(identity))

            // Unauthenticated on save evicts the cached snapshot and clears the durable attempted
            // journal before session retirement.
            writeBehavior = { _, _ -> throw ApiFailure.Unauthenticated() }
            second.edit("Updated instructions")
            second.save()
            runCurrent()
            assertFalse(active)
            assertNull(store.freshConfirmed(reauthenticatedIdentity))
            assertNull(store.load(reauthenticatedIdentity).draft)

            // When a kept draft survives 401 on a shared owner and a subsequent read fails
            // transiently, the open draft editor stays editable using the draft's base without
            // dropping edits or collapsing when matching the unconfirmed base text.
            active = true
            readBehavior = { base }
            val third = createModel("third", reauthenticatedIdentity)
            val keptWindow =
                ViewModelProvider(
                    secondaryStore,
                    viewModelFactory {
                        initializer {
                            PersonalInstructionsModel(
                                service,
                                store,
                                reauthenticatedIdentity,
                                { true },
                                {},
                            )
                        }
                    },
                )["kept", PersonalInstructionsModel::class.java]
            third.open()
            keptWindow.open()
            runCurrent()
            keptWindow.edit("Updated instructions")
            readBehavior = { throw ApiFailure.Http(401, null, null, null) }
            third.refresh()
            runCurrent()
            assertNull(keptWindow.uiState.value.saved)
            assertEquals("Updated instructions", keptWindow.uiState.value.draft?.content)

            readBehavior = { throw ApiFailure.Http(503, null, null, 0) }
            keptWindow.refresh()
            runCurrent()
            // Advance past the 2 bounded retry delays (3s + 3s) if retryAfterSeconds = 0.
            assertNull(keptWindow.uiState.value.saved)
            assertEquals("Updated instructions", keptWindow.uiState.value.draft?.content)
            assertTrue(keptWindow.uiState.value.canEdit)
            keptWindow.edit("Saved")
            assertEquals("Saved", keptWindow.uiState.value.draft?.content)
            keptWindow.edit("Edited while offline")
            assertEquals("Edited while offline", keptWindow.uiState.value.draft?.content)
            keptWindow.discardEdits(keptWindow.uiState.value.draftRevision)

            // Attaching a controller with a new authorizationScope cancels an older scope's
            // in-flight read so its late response cannot repopulate the shared owner.
            val staleRead = CompletableDeferred<PersonalInstructions>()
            readBehavior = { staleRead.await() }
            keptWindow.refresh()
            runCurrent()
            assertEquals(InstructionsRequest.Reading, keptWindow.uiState.value.request)
            val rescopedIdentity = reauthenticatedIdentity.copy(authorizationScope = "scope-b")
            active = true
            readBehavior = { base.copy(content = "Rescoped instructions", version = "v3") }
            val rescoped = createModel("rescoped", rescopedIdentity)
            staleRead.complete(base.copy(content = "Stale scope instructions", version = "v2"))
            runCurrent()
            assertNull(store.freshConfirmed(reauthenticatedIdentity))
            assertNull(rescoped.uiState.value.saved)
            rescoped.open()
            runCurrent()
            assertEquals("Rescoped instructions", rescoped.uiState.value.saved?.content)
            assertEquals("Rescoped instructions", store.freshConfirmed(rescopedIdentity)?.content)
            assertNull(keptWindow.uiState.value.saved)
            readBehavior = { base }
            keptWindow.refresh()
            runCurrent()
            assertNull(store.freshConfirmed(reauthenticatedIdentity))
            assertEquals("Rescoped instructions", rescoped.uiState.value.saved?.content)

            // A slower window may process the old sign-in or membership loss after recovery.
            store.forgetSession(identity.apiOrigin, identity.userId, identity.sessionId)
            store.forgetConfirmed(reauthenticatedIdentity)
            assertEquals("Rescoped instructions", rescoped.uiState.value.saved?.content)
            assertEquals("Rescoped instructions", store.freshConfirmed(rescopedIdentity)?.content)
        } finally {
            secondaryStore.clear()
            owners.clear()
            runCurrent()
            store.close()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun rescopingAndExpiredReopenWithADraftDoNotLeakUnavailableOrStaleBase() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val store =
            PersonalInstructionsDraftStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                dispatcher,
                nowMillis = { testScheduler.currentTime },
            )
        var readBehavior: suspend () -> PersonalInstructions = { base }
        var writeBehavior: suspend (String, String) -> PersonalInstructions = { _, _ -> base }
        val service =
            object : PersonalInstructionsService {
                override suspend fun personalInstructions() = readBehavior()

                override suspend fun updatePersonalInstructions(
                    content: String,
                    ifVersion: String,
                ) = writeBehavior(content, ifVersion)
            }
        val firstStore = ViewModelStore()
        val secondStore = ViewModelStore()
        fun modelIn(owner: ViewModelStore, key: String, scope: WorkspaceIdentity) =
            ViewModelProvider(
                owner,
                viewModelFactory {
                    initializer {
                        PersonalInstructionsModel(service, store, scope, { true }, {})
                    }
                },
            )[key, PersonalInstructionsModel::class.java]
        try {
            // An open window evicted when a new authorizationScope attaches settles to Failed
            // rather than remaining stuck in Idle, and the replacement scope does not inherit
            // a 403 Unavailable verdict from the retired scope.
            val openWindow = modelIn(firstStore, "open", identity.copy(authorizationScope = "s1"))
            openWindow.open()
            runCurrent()
            assertEquals(InstructionsPhase.Ready, openWindow.uiState.value.phase)

            val grantedScope = identity.copy(authorizationScope = "s2")
            val granted = modelIn(secondStore, "granted", grantedScope)
            assertEquals(InstructionsPhase.Failed, openWindow.uiState.value.phase)
            assertEquals(InstructionsPhase.Idle, granted.uiState.value.phase)

            granted.open()
            runCurrent()
            granted.edit("Draft survives 403 and rescope")
            writeBehavior = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            granted.save()
            runCurrent()
            assertEquals(InstructionsPhase.Unavailable, granted.uiState.value.phase)

            val recoveredScope = identity.copy(authorizationScope = "s3")
            val recovered = modelIn(firstStore, "recovered", recoveredScope)
            assertEquals(InstructionsPhase.Idle, recovered.uiState.value.phase)
            assertEquals("Draft survives 403 and rescope", recovered.uiState.value.draft?.content)

            // Offline reopen in the new scope settles to Failed (keeping the draft editable)
            // instead of inheriting the previous scope's Unavailable verdict.
            readBehavior = { throw ApiFailure.Http(503, null, null, 0) }
            recovered.open()
            runCurrent()
            assertEquals(InstructionsPhase.Failed, recovered.uiState.value.phase)
            assertTrue(recovered.uiState.value.canEdit)
            assertFalse(recovered.uiState.value.canSave)

            // Once confirmed, closing for 10 minutes with an unsaved draft still expires the
            // 10-minute confirmation so Save waits for re-confirmation on reopen.
            readBehavior = { base }
            recovered.refresh()
            runCurrent()
            assertTrue(recovered.uiState.value.canSave)
            recovered.closePanel()
            testScheduler.advanceTimeBy(600_000)

            val heldReopen = CompletableDeferred<PersonalInstructions>()
            readBehavior = { heldReopen.await() }
            recovered.open()
            runCurrent()
            assertNull(recovered.uiState.value.saved)
            assertFalse(recovered.uiState.value.canSave)
            assertEquals("Draft survives 403 and rescope", recovered.uiState.value.draft?.content)

            heldReopen.complete(base.copy(version = "v2"))
            runCurrent()
            assertEquals("v2", recovered.uiState.value.saved?.version)
            assertTrue(recovered.uiState.value.canSave)
        } finally {
            firstStore.clear()
            secondStore.clear()
            runCurrent()
            store.close()
            Dispatchers.resetMain()
        }
    }
}
