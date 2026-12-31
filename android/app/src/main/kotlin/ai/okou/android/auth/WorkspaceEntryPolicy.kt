package ai.okou.android.auth

internal data class EntryWorkspaces(
    val memberships: List<WorkspaceMembership>,
    val invitations: List<WorkspaceInvitation>,
    val canCreateWorkspace: Boolean,
)

internal object WorkspaceEntryPolicy {
    sealed interface Initial

    sealed interface AfterSlugConflict

    data object ShowPicker : Initial, AfterSlugConflict

    data class Select(val membership: WorkspaceMembership) : Initial, AfterSlugConflict

    data object Create : Initial

    data class ResumeCreation(val membership: WorkspaceMembership) : Initial

    data object CreateWithRandomSlug : AfterSlugConflict

    fun initial(
        entry: EntryWorkspaces,
        automaticEntryAllowed: Boolean,
        signingOut: Boolean,
        signOutFailed: Boolean,
        pendingCreatedWorkspace: WorkspaceMembership?,
    ): Initial =
        when {
            !automaticEntryAllowed ||
                signingOut ||
                signOutFailed ||
                entry.invitations.isNotEmpty() -> ShowPicker
            entry.memberships.size == 1 -> Select(entry.memberships.single())
            entry.memberships.isNotEmpty() || !entry.canCreateWorkspace -> ShowPicker
            pendingCreatedWorkspace != null -> ResumeCreation(pendingCreatedWorkspace)
            else -> Create
        }

    fun afterSlugConflict(memberships: List<WorkspaceMembership>): AfterSlugConflict =
        when (memberships.size) {
            0 -> CreateWithRandomSlug
            1 -> Select(memberships.single())
            else -> ShowPicker
        }
}
