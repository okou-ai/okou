package ai.okou.android.auth

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.retryContinuousForegroundRead
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.preferences.MemberPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow

/** A completed refresh can explicitly remove the selected membership. */
internal class VerifiedWorkspaceAccess(
    val membership: MembershipAccess?,
    val cached: PreparedWorkspace? = null,
)

internal class WorkspaceMetadata(val organization: Organization, val preferences: MemberPreferences)

/** Finite reads for one session snapshot. The session owns the jobs and publishes their results. */
internal class WorkspacePreparation(
    private val authentication: Authentication,
    private val snapshot: AuthenticationState,
    private val foreground: StateFlow<Boolean>,
    private val current: () -> Boolean,
    private val onFailure: (Exception, Boolean) -> Boolean,
    private val retryStartup: Boolean = true,
) {
    private val session = checkNotNull(snapshot.session)

    private fun MembershipAccess.hasPermissionsFor(identity: WorkspaceIdentity?) =
        workspaceId == identity?.workspaceId && permissions != null

    suspend fun verifyAccess(
        identity: WorkspaceIdentity?,
        checking: OpeningWorkspace.CheckingAccess?,
        verified: VerifiedWorkspaceAccess?,
        local: WorkspaceCachePreparation,
        showCached:
            (
                WorkspaceIdentity,
                String,
                ChatComposerModel,
                CompletableDeferred<Unit>,
            ) -> PreparedWorkspace,
        onChanged: (WorkspaceIdentity, VerifiedWorkspaceAccess) -> Unit,
        onUnavailable: (Exception) -> Unit = {},
    ): VerifiedWorkspaceAccess? {
        ensureCurrent()
        if (checking != null) local.restorePreferences(checking.identity)
        if (verified != null) return verified

        val known = snapshot.membershipAccess?.firstOrNull { it.hasPermissionsFor(identity) }
        if (identity == null || known == null) return readStartup { refresh() }
        val scoped = identity.withAccess(known.role, known)
        local.prepareList(scoped)
        val draft = checking?.draftComposer ?: return readStartup { refresh() }

        val gateParent = SupervisorJob(currentCoroutineContext()[Job])
        val gate = CompletableDeferred<Unit>(gateParent)
        try {
            val prepared = showCached(scoped, known.role, draft, gate)
            val refreshed = read { refresh() }
            if (refreshed == null) {
                if (current()) {
                    val unavailable = IllegalStateException("Workspace startup unavailable")
                    gate.completeExceptionally(unavailable)
                    onUnavailable(unavailable)
                }
                return null
            }
            if (refreshed.membership != known) {
                onChanged(scoped, refreshed)
                return null
            }
            gate.complete(Unit)
            return VerifiedWorkspaceAccess(known, prepared)
        } finally {
            if (!gate.isCompleted) gate.cancel()
            gateParent.complete()
        }
    }

    private suspend fun refresh(): VerifiedWorkspaceAccess {
        val membership = authentication.refresh(session)
        ensureCurrent()
        return VerifiedWorkspaceAccess(membership)
    }

    suspend fun memberships(
        refreshed: MembershipAccess?,
        identity: WorkspaceIdentity?,
        launchMemberships: List<WorkspaceMembership>?,
        cachedMembership: WorkspaceMembership?,
    ): Selection? {
        val fastAccess = refreshed?.takeIf { it.hasPermissionsFor(identity) }
        val memberships =
            when {
                launchMemberships != null -> launchMemberships.withSelectedRole(refreshed)
                fastAccess != null -> listOfNotNull(cachedMembership)
                else -> readStartup { authentication.memberships(session) } ?: return null
            }
        ensureCurrent()
        val role =
            fastAccess?.role ?: memberships.firstOrNull { it.id == identity?.workspaceId }?.role
        return Selection(memberships, role, fastAccess != null)
    }

    suspend fun organization(owner: WorkspaceSession): Organization? = readStartup {
        val resolved = owner.organization()
        ensureCurrent()
        resolved
    }

    internal class Selection(
        val memberships: List<WorkspaceMembership>,
        val role: String?,
        val hasPermissions: Boolean,
    )

    // A launch list predates activation. Refresh may confirm a new role without permissions.
    private fun List<WorkspaceMembership>.withSelectedRole(
        access: MembershipAccess?,
    ): List<WorkspaceMembership> {
        if (access == null) return this
        val index = indexOfFirst { it.id == access.workspaceId && it.role != access.role }
        if (index < 0) return this
        return toMutableList().also { it[index] = it[index].copy(role = access.role) }
    }

    suspend fun metadata(
        owner: WorkspaceSession,
        organization: Organization?,
        onOrganization: (Organization) -> Unit,
    ): WorkspaceMetadata? {
        var confirmed = organization
        return read {
            val resolved =
                confirmed
                    ?: owner.organization().also {
                        ensureCurrent()
                        confirmed = it
                        onOrganization(it)
                    }
            val preferences = owner.memberPreferences.preferences()
            ensureCurrent()
            WorkspaceMetadata(resolved, preferences)
        }
    }

    private suspend fun <T : Any> readStartup(block: suspend () -> T): T? {
        if (!retryStartup) return block()
        return retryContinuousForegroundRead(
            canRead = current,
            foreground = foreground,
            clock = MemorySnapshotClock,
            onFailure = { error, retryable ->
                if (!retryable) throw error
                onFailure(error, true)
            },
            read = block,
        )
    }

    private suspend fun <T : Any> read(block: suspend () -> T): T? =
        retryContinuousForegroundRead(
            canRead = current,
            foreground = foreground,
            clock = MemorySnapshotClock,
            onFailure = onFailure,
            read = block,
        )

    suspend fun ensureCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Workspace owner retired")
    }
}
