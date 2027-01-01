package ai.okou.android.auth

import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceEntryPolicyTest {
    private val member = WorkspaceMembership("org-a", "A", "org:member")
    private val created = WorkspaceMembership("org-b", "B", "org:admin")
    private val invitation = WorkspaceInvitation("invite", "org-c", "C", "org:member")
    private val empty = EntryWorkspaces(emptyList(), emptyList(), canCreateWorkspace = true)
    private val single = empty.copy(memberships = listOf(member))
    private val multiple = empty.copy(memberships = listOf(member, created))

    private fun initial(
        entry: EntryWorkspaces,
        automaticEntryAllowed: Boolean = true,
        signingOut: Boolean = false,
        signOutFailed: Boolean = false,
        pending: WorkspaceMembership? = null,
    ) =
        WorkspaceEntryPolicy.initial(
            entry,
            automaticEntryAllowed,
            signingOut,
            signOutFailed,
            pending,
        )

    @Test
    fun invitationsAndSessionGatesBlockBothSelectionAndCreation() {
        for (entry in listOf(empty, single)) {
            val picker = WorkspaceEntryPolicy.ShowPicker
            assertEquals(picker, initial(entry.copy(invitations = listOf(invitation))))
            assertEquals(picker, initial(entry, automaticEntryAllowed = false))
            assertEquals(picker, initial(entry, signingOut = true))
            assertEquals(picker, initial(entry, signOutFailed = true))
        }
    }

    @Test
    fun onlyAnEligibleEmptyEntryCanCreateOrResumeSetup() {
        assertEquals(WorkspaceEntryPolicy.Create, initial(empty))
        assertEquals(
            WorkspaceEntryPolicy.ResumeCreation(created),
            initial(empty, pending = created),
        )
        val denied = empty.copy(canCreateWorkspace = false)
        assertEquals(WorkspaceEntryPolicy.ShowPicker, initial(denied))
        assertEquals(WorkspaceEntryPolicy.ShowPicker, initial(denied, pending = created))
        assertEquals(
            WorkspaceEntryPolicy.ShowPicker,
            initial(empty.copy(invitations = listOf(invitation)), pending = created),
        )
    }

    @Test
    fun confirmedMembershipsTakePrecedenceOverPendingCreation() {
        val select = WorkspaceEntryPolicy.Select(member)
        assertEquals(select, initial(single.copy(canCreateWorkspace = false)))
        assertEquals(select, initial(single, pending = created))
        assertEquals(WorkspaceEntryPolicy.ShowPicker, initial(multiple))
        assertEquals(WorkspaceEntryPolicy.ShowPicker, initial(multiple, pending = created))
    }

    @Test
    fun slugConflictUsesOnlyTheRereadMemberships() {
        assertEquals(
            WorkspaceEntryPolicy.CreateWithRandomSlug,
            WorkspaceEntryPolicy.afterSlugConflict(emptyList()),
        )
        assertEquals(
            WorkspaceEntryPolicy.Select(member),
            WorkspaceEntryPolicy.afterSlugConflict(single.memberships),
        )
        assertEquals(
            WorkspaceEntryPolicy.ShowPicker,
            WorkspaceEntryPolicy.afterSlugConflict(multiple.memberships),
        )
    }
}
