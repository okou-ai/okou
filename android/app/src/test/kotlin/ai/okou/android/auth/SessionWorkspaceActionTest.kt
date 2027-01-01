@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.runStep
import ai.okou.android.testAuthenticationState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Test

class SessionWorkspaceActionTest : SessionModelTestFixture() {
    private val invite = WorkspaceInvitation("inv-1", "org-hint", "Team", "org:member")

    private fun pickerAuth() =
        noWorkspaceAuth().apply {
            available = emptyList()
            pendingInvitationsList = listOf(invite)
            canCreateWorkspaceValue = true
        }

    private fun TestAuthentication.failFirstActivation(): List<String> {
        val targets = mutableListOf<String>()
        val select = selectAction
        selectAction = { session, id ->
            targets += id
            if (targets.size == 1) error("Activation failed")
            select(session, id)
        }
        return targets
    }

    @Test
    fun failedActivationRestoresTheJoinedWorkspaceAndRetriesWithoutAcceptingAgain() {
        val auth = pickerAuth()
        val joined = WorkspaceMembership("org-confirmed", invite.workspaceName, invite.role)
        val accepted = mutableListOf<String>()
        auth.acceptInvitationAction = { _, id ->
            accepted += id
            auth.pendingInvitationsList = emptyList()
            auth.available = listOf(joined)
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess(joined.id, joined.role, null)),
                )
            joined.id
        }
        val targets = auth.failFirstActivation()
        check(auth) { model, _ ->
            runCurrent()
            runStep { model.acceptInvitation(invite.id, model.uiState.value.generation) }
            val picker = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)
            assertEquals(SessionEntryFailure.Join, picker.entryFailure)
            assertEquals(listOf(joined), picker.memberships)
            assertTrue(picker.invitations.isEmpty())

            runStep { model.acceptInvitation(invite.id, picker.generation) }
            runStep { model.chooseWorkspace(joined.id, picker.generation) }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(joined.id, model.readyWorkspace().identity.workspaceId)
            assertEquals(listOf(invite.id), accepted)
            assertEquals(listOf(joined.id, joined.id), targets)
        }
    }

    @Test
    fun failedManualCreationActivationRestoresThePickerWithTheNewMembership() {
        val auth = pickerAuth()
        val attempts = mutableListOf<Boolean>()
        val create = auth.createWorkspaceAction
        auth.createWorkspaceAction = { session, name, deterministic ->
            attempts += deterministic
            create(session, name, deterministic).also {
                auth.state.value =
                    auth.state.value.copy(
                        membershipAccess = listOf(MembershipAccess(it.id, it.role, emptyList())),
                    )
            }
        }
        val targets = auth.failFirstActivation()
        check(auth) { model, _ ->
            runCurrent()
            runStep { model.createWorkspace(model.uiState.value.generation) }
            val picker = model.uiState.value
            assertEquals(SessionStage.ChooseWorkspace, picker.stage)
            assertEquals(SessionEntryFailure.Create, picker.entryFailure)
            assertEquals(listOf(invite), picker.invitations)
            assertEquals(auth.available, picker.memberships)
            val created = picker.memberships.single()
            runStep { model.chooseWorkspace(created.id, picker.generation) }
            assertEquals(SessionStage.Ready, model.uiState.value.stage)
            assertEquals(created.id, model.readyWorkspace().identity.workspaceId)
            assertEquals(listOf(false), attempts)
            assertEquals(listOf(created.id, created.id), targets)
        }
    }

    @Test
    fun lateManualCreationCannotActivateOrPublishInAReplacementAccount() {
        val auth = memberAuth().apply { canCreateWorkspaceValue = true }
        val creation = CompletableDeferred<WorkspaceMembership>()
        auth.createWorkspaceAction = { _, _, _ -> withContext(NonCancellable) { creation.await() } }
        val selections = mutableListOf<String>()
        auth.selectAction = { _, id -> selections += id }
        check(auth) { model, _ ->
            runCurrent()
            val replacement =
                try {
                    runStep { model.createWorkspace(model.uiState.value.generation) }
                    assertEquals(
                        WorkspaceSwitchKind.Create,
                        model.uiState.value.workspaceSwitch?.kind,
                    )
                    runStep {
                        auth.state.value = testAuthenticationState("user-b", "session-b", "org-b")
                    }
                    assertEquals(SessionStage.Ready, model.uiState.value.stage)
                    assertEquals("user-b", model.readyWorkspace().identity.userId)
                    assertEquals("org-b", model.readyWorkspace().identity.workspaceId)
                    model.uiState.value
                } finally {
                    runStep {
                        creation.complete(WorkspaceMembership("org-late", "Late", "org:admin"))
                    }
                }
            assertTrue(selections.isEmpty())
            assertSame(replacement.ready, model.uiState.value.ready)
            assertEquals(replacement.memberships, model.uiState.value.memberships)
            assertNull(model.uiState.value.workspaceSwitch)
        }
    }
}
