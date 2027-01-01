package ai.okou.android.auth

const val CREATE_WORKSPACE_TARGET = "workspace-action:create"

fun invitationTargetKey(invitationId: String): String = "workspace-action:invite:$invitationId"

enum class SessionEntryFailure {
    Check,
    Selection,
    Join,
    Create,
    SignOut,
}

enum class WorkspaceSwitchKind {
    Switch,
    Join,
    Create,
}

data class WorkspaceSwitch(
    val target: String,
    val failed: Boolean = false,
    val kind: WorkspaceSwitchKind = WorkspaceSwitchKind.Switch,
    val workspaceId: String? = null,
) {
    val selectingWorkspaceId: String?
        get() =
            when {
                failed -> null
                kind == WorkspaceSwitchKind.Switch -> target
                else -> workspaceId
            }
}

sealed class WorkspaceAction(
    private val pending: WorkspaceSwitch,
    val entryFailure: SessionEntryFailure,
) {
    class Select internal constructor(val id: String) :
        WorkspaceAction(WorkspaceSwitch(id), SessionEntryFailure.Selection)

    class Join internal constructor(internal val invitation: WorkspaceInvitation) :
        WorkspaceAction(
            WorkspaceSwitch(
                invitationTargetKey(invitation.id),
                kind = WorkspaceSwitchKind.Join,
                workspaceId = invitation.workspaceId,
            ),
            SessionEntryFailure.Join,
        )

    class Create internal constructor(internal val name: String) :
        WorkspaceAction(
            WorkspaceSwitch(CREATE_WORKSPACE_TARGET, kind = WorkspaceSwitchKind.Create),
            SessionEntryFailure.Create,
        )

    val initialWorkspaceId: String?
        get() = pending.selectingWorkspaceId

    fun startSwitch(current: WorkspaceSwitch?): WorkspaceSwitch? = pending.takeUnless {
        current?.failed == false
    }

    fun failedSwitch(result: WorkspaceActionResult?): WorkspaceSwitch =
        pending.copy(
            failed = true,
            workspaceId =
                if (this is Join && result != null) result.workspaceId else pending.workspaceId,
        )
}

/** A write can be confirmed even when the subsequent activation fails. */
class WorkspaceActionResult
internal constructor(
    val workspaceId: String,
    private val addedMembership: WorkspaceMembership? = null,
    private val acceptedInvitationId: String? = null,
) {
    fun applyTo(choices: EntryWorkspaces): EntryWorkspaces {
        val added = addedMembership ?: return choices
        return choices.copy(
            memberships =
                if (choices.memberships.any { it.id == added.id }) choices.memberships
                else choices.memberships + added,
            invitations =
                if (acceptedInvitationId == null) choices.invitations
                else choices.invitations.filterNot { it.id == acceptedInvitationId },
        )
    }
}
