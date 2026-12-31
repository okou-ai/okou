package ai.okou.android.auth

import ai.okou.android.OkouAppModels
import ai.okou.android.TestAuthentication
import ai.okou.android.chat.isRetired
import ai.okou.android.runStep
import ai.okou.android.testAuthenticationState
import ai.okou.android.testPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SessionWorkspaceModelsTest : SessionModelTestFixture() {
    @Test
    fun checkingAccessOffersOnlyTheStartupDraftAndName() {
        val verification = CompletableDeferred<Unit>()
        val auth = TestAuthentication().apply { refreshAction = { verification.await() } }
        check(auth) { session, _ ->
            runCurrent()
            val state = session.uiState.value
            val checking = state.opening as OpeningWorkspace.CheckingAccess
            val models = checkNotNull(state.workspaceModels())
            assertEquals(checking.identity, models.identity)
            assertSame(checkNotNull(checking.draftComposer), models.composer)
            assertSame(checkNotNull(checking.namePresentation), models.namePresentation)
            assertNull(models.entries)
            assertNull(models.listOwner)
            assertNull(models.cachedStartupChats)
            assertNull(models.chats)
            assertNull(models.history)
            assertNull(models.authorizedHistory)
            assertNull(models.actionCards)
            assertFalse(models.cardModelsPending)
            models.assertWaitingForMetadata()

            runStep { verification.complete(Unit) }
            val ready = session.readyWorkspace()
            assertNotSame(checking.draftComposer, ready.composer)
            assertSame(ready.composer, session.uiState.value.workspaceModels()?.composer)
        }
    }

    @Test
    fun emptyCacheGainsHistoryActionsBeforeReadyControls() {
        val verification = CompletableDeferred<Unit>()
        val preferences = CompletableDeferred<Unit>()
        val auth = memberAuth().apply { refreshAction = { verification.await() } }
        check(
            auth,
            configure = { resource ->
                resource.loadPreferences = {
                    preferences.await()
                    testPreferences()
                }
            },
        ) { session, resources ->
            runCurrent()
            val cached = checkNotNull(session.uiState.value.workspaceModels())
            val list = checkNotNull(cached.cachedStartupChats)
            assertSame(list, cached.listOwner)
            assertTrue(list.uiState.value.threads.isEmpty())
            assertNull(cached.chats)
            assertNotNull(cached.history)
            assertNull(cached.authorizedHistory)
            assertNotNull(cached.composer)
            assertNotNull(cached.entries)
            assertNotNull(cached.projectExpansion)
            assertNull(cached.actionCards)
            assertTrue(cached.cardModelsPending)
            cached.assertWaitingForMetadata()

            runStep { verification.complete(Unit) }
            val opened = session.uiState.value.opening as OpeningWorkspace.Authorized
            val active = checkNotNull(session.uiState.value.workspaceModels())
            assertNull(active.cachedStartupChats)
            assertSame(list, active.listOwner)
            assertSame(list, active.chats)
            assertSame(cached.history, active.history)
            assertSame(active.history, active.authorizedHistory)
            assertSame(cached.entries, active.entries)
            assertSame(cached.projectExpansion, active.projectExpansion)
            assertNotSame(cached.composer, active.composer)
            assertSame(opened.composer, active.composer)
            assertSame(checkNotNull(opened.actionCards), active.actionCards)
            assertFalse(active.cardModelsPending)
            active.assertWaitingForMetadata()

            runStep { preferences.complete(Unit) }
            val ready = session.readyWorkspace()
            val models = checkNotNull(session.uiState.value.workspaceModels())
            assertSame(list, models.listOwner)
            assertSame(list, models.chats)
            assertNull(models.cachedStartupChats)
            assertSame(active.history, models.history)
            assertSame(active.authorizedHistory, models.authorizedHistory)
            assertSame(active.composer, models.composer)
            assertSame(active.actionCards, models.actionCards)
            assertSame(ready.entries, models.entries)
            assertSame(ready.artifacts, models.artifacts)
            assertSame(ready.chatArtifacts, models.chatArtifacts)
            assertSame(ready.search, models.workspaceSearch)
            assertSame(ready.controls, models.controls)
            assertSame(ready.recovery, models.recovery)
            assertSame(ready.sharing, models.sharing)
            assertSame(ready.preferences, models.memberPreferences)
            assertSame(ready.settings.defaultModel, models.defaultModel)
            assertSame(ready.updates, models.updates)
            runStep { ready.updates.foreground(true) }
            assertEquals(1, resources.single().realtime.opened.get())
        }
    }

    @Test
    fun refreshedRoleReplacesCachedModelsEvenInTheSameWorkspace() {
        val verification = CompletableDeferred<Unit>()
        val admin = MembershipAccess("org-a", "org:admin", emptyList())
        val auth =
            TestAuthentication(testAuthenticationState().copy(membershipAccess = listOf(admin)))
        auth.refreshAction = { verification.await() }
        auth.refreshedMembership = { admin.copy(role = "org:member") }
        check(auth) { session, resources ->
            runCurrent()
            val cached = checkNotNull(session.uiState.value.workspaceModels())
            val lease = checkNotNull(session.workspaceCache)
            runStep { verification.complete(Unit) }
            val ready = session.readyWorkspace()
            val replacement = checkNotNull(session.uiState.value.workspaceModels())
            assertTrue(resources.first().closed)
            assertTrue(lease.isRetired)
            assertEquals(cached.identity.workspaceId, replacement.identity.workspaceId)
            assertNotEquals(
                cached.identity.authorizationScope,
                replacement.identity.authorizationScope,
            )
            assertEquals(ready.identity, replacement.identity)
            assertNull(replacement.cachedStartupChats)
            assertSame(ready.chats, replacement.listOwner)
            assertNotSame(cached.cachedStartupChats, replacement.chats)
            assertNotSame(cached.history, replacement.authorizedHistory)
            assertNotSame(cached.entries, replacement.entries)
            assertNotSame(cached.namePresentation, replacement.namePresentation)
        }
    }

    private fun OkouAppModels.assertWaitingForMetadata() {
        assertNull(controls)
        assertNull(recovery)
        assertNull(sharing)
        assertNull(defaultModel)
        assertNull(memberPreferences)
        assertNull(updates)
    }
}
