package ai.okou.android.auth

import ai.okou.android.api.InterruptibleRetryWait
import ai.okou.android.api.retryContinuousForegroundRead
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/** One opening can deliver memberships to an external launch before automatic entry is safe. */
class InitialWorkspaceRead(
    private val authentication: Authentication,
    private val selection: WorkspaceSelection,
) {
    private val retryWait = InterruptibleRetryWait()

    fun retry() {
        retryWait.advance()
    }

    suspend fun read(
        session: NativeSession,
        isCurrent: () -> Boolean,
        foreground: Flow<Boolean>,
        clock: TimeSource,
        onUnavailable: () -> Unit,
        onMemberships: (List<WorkspaceMembership>) -> Unit,
    ): EntryWorkspaces {
        var failures = 0
        return retryContinuousForegroundRead(
            canRead = isCurrent,
            foreground = foreground,
            clock = clock,
            onFailure = { error, retryable ->
                if (!retryable) throw error
                if (failures < 3 && ++failures == 3) onUnavailable()
                true
            },
            retryWait = retryWait,
            read = {
                authentication.refresh(session)
                ensureCurrent(isCurrent)
                coroutineScope {
                    val memberships = async { authentication.memberships(session) }
                    val invitations = async { authentication.pendingInvitations(session) }
                    val confirmed = memberships.await()
                    ensureCurrent(isCurrent)
                    onMemberships(confirmed)
                    val pending = invitations.await()
                    ensureCurrent(isCurrent)
                    EntryWorkspaces(confirmed, pending, selection.canCreateWorkspace(session))
                }
            },
        ) ?: throw CancellationException("Workspace entry retired")
    }
}

/** Session-scoped demand for a complete membership list and, when opened, chooser invitations. */
class WorkspaceChooserReads(
    private val authentication: Authentication,
    private val scope: CoroutineScope,
) {
    private class Load(val job: Job, val includesInvitations: Boolean)

    private var membershipsComplete = false
    private var load: Load? = null

    fun workspaceOpened(hasCompleteList: Boolean) {
        membershipsComplete = hasCompleteList
    }

    fun retire() {
        cancel()
        membershipsComplete = false
    }

    fun cancel() {
        load?.job?.cancel()
        load = null
    }

    fun refresh(
        session: NativeSession,
        includeInvitations: Boolean,
        isCurrent: () -> Boolean,
        onMemberships: (List<WorkspaceMembership>, WorkspaceMembership?) -> Unit,
        onInvitations: (List<WorkspaceInvitation>) -> Unit,
        onFailure: (Exception) -> Unit,
    ) {
        if (!includeInvitations && membershipsComplete) return
        val current = load
        if (current != null && current.job.isActive) {
            if (!includeInvitations || current.includesInvitations) return
            current.job.cancel()
        }

        // Register the job before an immediate dispatcher can publish a result or retire it.
        val request =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val memberships =
                        read(isCurrent, onFailure) { authentication.memberships(session) }
                            ?: return@launch
                    membershipsComplete = true
                    val selected = memberships.firstOrNull { it.id == session.workspaceId }
                    onMemberships(memberships, selected)
                    if (selected != null && includeInvitations) {
                        refreshInvitations(session, isCurrent, onFailure)?.let(onInvitations)
                    }
                } finally {
                    if (load?.job == currentCoroutineContext()[Job]) load = null
                }
            }
        load = Load(request, includeInvitations)
        request.start()
    }

    /** A failed refresh leaves existing invitations intact. An empty response clears them. */
    suspend fun refreshInvitations(
        session: NativeSession,
        isCurrent: () -> Boolean,
        onFailure: (Exception) -> Unit,
    ): List<WorkspaceInvitation>? =
        read(isCurrent, onFailure) { authentication.pendingInvitations(session) }

    private suspend fun <T : Any> read(
        isCurrent: () -> Boolean,
        onFailure: (Exception) -> Unit,
        request: suspend () -> T,
    ): T? {
        ensureCurrent(isCurrent)
        val value =
            try {
                request()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                ensureCurrent(isCurrent)
                onFailure(error)
                return null
            }
        ensureCurrent(isCurrent)
        return value
    }
}

private suspend fun ensureCurrent(isCurrent: () -> Boolean) {
    currentCoroutineContext().ensureActive()
    if (!isCurrent()) throw CancellationException("Workspace owner retired")
}
