package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.markContentReadStart
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

internal class ConnectorPermissionsController(
    private val service: ConnectorService,
    private val scope: CoroutineScope,
    private val mutableState: MutableStateFlow<ConnectorUiState>,
    private val snapshotClock: TimeSource,
    private val wallClock: Clock,
    private val authorized: () -> Boolean,
    private val canLoad: () -> Boolean,
    private val onPermissionsSaved: () -> Unit,
    private val reportSessionFailure: (Exception, Job?) -> Unit,
    private val updateRecentService:
        (ConnectorTarget, (ServiceReadSnapshot) -> ServiceReadSnapshot) -> Unit,
    private val clearRecentPermissions: () -> Unit,
    private val onMissingPermissionAccounts: (ConnectorTarget) -> Unit,
) {
    private val permissionWriteJobs = mutableMapOf<String, Job>()
    private var permissionGrantsInvalidated = false
    private var permissionsRequested = false

    private val catalogRead: CoalescedRead<ConnectorPermissionCatalog> =
        CoalescedRead(
            scope = scope,
            canRead = { canReadCatalog(mutableState.value) },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { current ->
                    current.copy(
                        permissions =
                            current.permissions.starting(
                                current.permissions.startedAt ?: startedAt,
                            ),
                    )
                }
            },
            read = {
                val slug = mutableState.value.slug ?: return@CoalescedRead null
                service.firewall.catalog(slug)
            },
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            onSuccess = { catalog ->
                if (catalogRead.pending) return@CoalescedRead
                val confirmedAt = snapshotClock.markNow()
                val read = ConnectorRead(catalog, confirmedAt = confirmedAt)
                val wasUnavailable =
                    mutableState.value.permissions.failure == ConnectorReadFailure.Unavailable
                mutableState.update { current ->
                    current.copy(
                        permissions = read,
                        permissionDraft =
                            current.permissionDraft.prune(
                                catalog,
                                current.confirmedPermissionGrants,
                                wallClock.now(),
                            ),
                    )
                }
                // The previous denial blocked the grants read when this refresh started.
                if (wasUnavailable) grantsRead.join()
            },
            onFailure = { error, denied ->
                val slug = mutableState.value.slug ?: return@CoalescedRead
                val read = error.toConnectorRead<ConnectorPermissionCatalog>(snapshotClock)
                if (denied) {
                    forgetGrants(slug)
                    updateRecentService(ConnectorTarget.Builtin(slug)) { cached ->
                        cached.copy(permissions = read)
                    }
                }
                mutableState.update { current ->
                    current.copy(permissions = read.retaining(current.permissions))
                }
            },
            onFinish = {
                mutableState.update { current ->
                    if (current.permissions.startedAt == null) current
                    else current.copy(permissions = current.permissions.copy(startedAt = null))
                }
            },
            onSessionFailure = { error -> reportSessionFailure(error, null) },
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    private val grantsRead: CoalescedRead<Map<String, ConnectorPermissionGrant>> =
        CoalescedRead(
            scope = scope,
            canRead = ::canReadGrants,
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { current ->
                    current.copy(
                        permissionGrants =
                            current.permissionGrants.starting(
                                current.permissionGrants.startedAt ?: startedAt,
                            ),
                    )
                }
            },
            read = {
                val slug = mutableState.value.slug ?: return@CoalescedRead null
                permissionGrantsInvalidated = false
                service.firewall.grants(slug)
            },
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            onSuccess = { grants ->
                if (grantsRead.pending) return@CoalescedRead
                val confirmedAt = snapshotClock.markNow()
                val read = ConnectorRead(grants, confirmedAt = confirmedAt)
                mutableState.update { current ->
                    val latest = current.copy(permissionGrants = read)
                    val catalog = latest.permissions.data
                    if (catalog != null) {
                        latest.copy(
                            permissionDraft =
                                latest.permissionDraft.prune(catalog, grants, wallClock.now()),
                        )
                    } else latest
                }
            },
            onFailure = { error, denied ->
                val slug = mutableState.value.slug ?: return@CoalescedRead
                // A terminal failure also settles changes queued during the last attempt.
                permissionGrantsInvalidated = false
                if (error is ApiFailure.Http && error.status == 404) {
                    onMissingPermissionAccounts(ConnectorTarget.Builtin(slug))
                    return@CoalescedRead
                }
                val read =
                    error.toConnectorRead<Map<String, ConnectorPermissionGrant>>(snapshotClock)
                if (denied) {
                    forgetGrants(slug)
                }
                mutableState.update { current ->
                    current.copy(permissionGrants = read.retaining(current.permissionGrants))
                }
            },
            onFinish = {
                mutableState.update { current ->
                    if (current.permissionGrants.startedAt == null) current
                    else
                        current.copy(
                            permissionGrants = current.permissionGrants.copy(startedAt = null),
                        )
                }
            },
            onSessionFailure = { error -> reportSessionFailure(error, null) },
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    val requested: Boolean
        get() = permissionsRequested

    fun isWriting(target: ConnectorTarget): Boolean =
        (target as? ConnectorTarget.Builtin)?.slug?.let { permissionWriteJobs[it]?.isActive } ==
            true

    fun show() {
        if (mutableState.value.slug == null) return
        if (!permissionsRequested) {
            mutableState.update {
                it.copy(
                    permissions = it.permissions.forEntry(),
                    permissionGrants = it.permissionGrants.forEntry(),
                    permissionsOpen = true,
                )
            }
        }
        permissionsRequested = true
        refresh()
    }

    fun hide(target: ConnectorTarget?, discardDraft: Boolean) {
        if (mutableState.value.target != target) return
        permissionsRequested = false
        cancelReads()
        if (!discardDraft) {
            mutableState.update { if (it.permissionsOpen) it.copy(permissionsOpen = false) else it }
            return
        }
        permissionGrantsInvalidated = false
        mutableState.update {
            it.copy(
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave = ConnectorPermissionSave.Idle,
                permissionsOpen = false,
            )
        }
    }

    fun refresh() {
        // Keep the request if the account list has not loaded yet.
        if (mutableState.value.selectedAccountContent.isNullOrEmpty()) {
            permissionGrantsInvalidated = true
        }
        // Check the prior denial before a catalog read can complete and resume grants.
        grantsRead.join()
        catalogRead.join()
    }

    private fun canReadCatalog(state: ConnectorUiState): Boolean =
        permissionsRequested && canLoad() && state.canReadPermissionCatalog

    private fun canReadGrants(): Boolean {
        val state = mutableState.value
        val slug = state.slug ?: return false
        return canReadCatalog(state) &&
            !state.selectedAccountContent.isNullOrEmpty() &&
            state.permissions.failure != ConnectorReadFailure.Unavailable &&
            permissionWriteJobs[slug]?.isActive != true
    }

    private fun CoalescedRead<*>.replaceAfterWrite() {
        // While paused, replace() would cancel the wait that resume() can still join.
        if (canLoad()) replace(keepScheduledRetry = true)
    }

    fun invalidate(confirmedWrite: Boolean) {
        // A member's grants can add personal tools to the catalog or remove them on reset.
        clearRecentPermissions()
        mutableState.update {
            it.copy(
                permissions = it.permissions.copy(confirmedAt = null),
                permissionGrants = it.permissionGrants.copy(confirmedAt = null),
            )
        }
        permissionGrantsInvalidated = true
        if (confirmedWrite) {
            grantsRead.replaceAfterWrite()
            catalogRead.replaceAfterWrite()
        } else {
            grantsRead.refresh()
            catalogRead.refresh()
        }
    }

    fun forgetGrants(target: ConnectorTarget) {
        val slug = (target as? ConnectorTarget.Builtin)?.slug ?: return
        forgetGrants(slug)
    }

    fun forgetGrants(slug: String) {
        updateRecentService(ConnectorTarget.Builtin(slug)) {
            it.copy(permissionGrants = ConnectorRead())
        }
        if (mutableState.value.slug != slug) return
        grantsRead.cancel()
        permissionGrantsInvalidated = false
        mutableState.update {
            it.copy(
                permissionGrants = ConnectorRead(),
                permissionDraft = ConnectorFirewallDraft(),
                permissionSave =
                    it.permissionSave.takeIf { save -> save == ConnectorPermissionSave.Saving }
                        ?: ConnectorPermissionSave.Idle,
            )
        }
    }

    fun onAccountChanged(target: ConnectorTarget) {
        val state = mutableState.value
        if (state.target != target) return
        // Retire any pre-change response. Either account read can unblock the new request.
        grantsRead.cancel(keepScheduledRetry = true)
        permissionGrantsInvalidated = true
        if (catalogRead.running || state.permissions.failure != null) {
            catalogRead.replaceAfterWrite()
        }
    }

    fun syncDetailAccess(previous: ConnectorUiState) {
        // A detail denial blocked the catalog when the refresh started.
        if (!previous.canReadPermissionCatalog) catalogRead.join()
    }

    fun syncAccountAccess() {
        val state = mutableState.value
        val slug = state.slug ?: return
        if (state.selectedAccountContent.isNullOrEmpty()) {
            forgetGrants(slug)
            return
        }
        val grants = state.permissionGrants
        if (permissionGrantsInvalidated || (grants.data == null && grants.failure == null)) {
            grantsRead.join()
        }
    }

    fun edit(permissions: List<String>, choice: ConnectorFirewallChoice) = updateDraft {
        it.stage(permissions, choice)
    }

    fun reset() = updateDraft { ConnectorFirewallDraft(resetPending = true) }

    private fun updateDraft(update: (ConnectorFirewallDraft) -> ConnectorFirewallDraft) {
        if (!permissionsRequested || !canLoad()) return
        val state = mutableState.value
        val catalog = state.permissions.data
        if (
            !state.canEditPermissions ||
                catalog == null ||
                state.permissionGrants.data == null ||
                state.permissionSave == ConnectorPermissionSave.Saving
        )
            return
        val draft =
            update(state.permissionDraft)
                .prune(catalog, state.confirmedPermissionGrants, wallClock.now())
        mutableState.value =
            state.copy(permissionDraft = draft, permissionSave = ConnectorPermissionSave.Idle)
    }

    fun save() {
        val state = mutableState.value
        val slug = state.slug ?: return
        if (!permissionsRequested || !canLoad() || permissionWriteJobs[slug]?.isActive == true)
            return
        val plan = state.permissionSavePlan(wallClock.now()) ?: return
        permissionGrantsInvalidated = grantsRead.takePending()
        grantsRead.cancel()
        mutableState.value = state.copy(permissionSave = ConnectorPermissionSave.Saving)
        val writeJob =
            scope.launch(start = CoroutineStart.LAZY) {
                var refreshCatalog = false
                try {
                    val grants =
                        retryUnexecutedWrite(
                            canWrite = {
                                authorized() &&
                                    mutableState.value.let {
                                        it.slug == slug &&
                                            it.canEditPermissions &&
                                            it.permissionSave == ConnectorPermissionSave.Saving
                                    }
                            },
                            awaitRetired = {
                                mutableState.first {
                                    !authorized() ||
                                        it.slug != slug ||
                                        !it.canEditPermissions ||
                                        it.permissionSave != ConnectorPermissionSave.Saving
                                }
                            },
                        ) {
                            service.firewall.save(slug, plan)
                        }
                    coroutineContext.ensureActive()
                    if (!authorized()) return@launch
                    mutableState.update { current ->
                        if (current.slug != slug) current
                        else {
                            val confirmed =
                                if (current.canEditPermissions)
                                    ConnectorRead(
                                        grants,
                                        confirmedAt =
                                            snapshotClock.markNow().takeUnless {
                                                permissionGrantsInvalidated
                                            },
                                    )
                                else current.permissionGrants
                            if (current.permissionSave == ConnectorPermissionSave.Saving) {
                                current.copy(
                                    permissionGrants = confirmed,
                                    permissionDraft = ConnectorFirewallDraft(),
                                    permissionSave = ConnectorPermissionSave.Idle,
                                )
                            } else {
                                val catalog = current.permissions.data
                                val draft =
                                    if (current.canEditPermissions && catalog != null) {
                                        current.permissionDraft.prune(
                                            catalog,
                                            grants,
                                            wallClock.now(),
                                        )
                                    } else current.permissionDraft
                                current.copy(permissionGrants = confirmed, permissionDraft = draft)
                            }
                        }
                    }
                    if (mutableState.value.slug != slug) {
                        updateRecentService(ConnectorTarget.Builtin(slug)) {
                            it.copy(permissionGrants = ConnectorRead())
                        }
                    }
                    refreshCatalog = plan.replace
                    onPermissionsSaved()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: ApiFailure) {
                    reportSessionFailure(error, coroutineContext.job)
                    if (!authorized()) return@launch
                    val status = (error as? ApiFailure.Http)?.status
                    when (status) {
                        400 -> {
                            updateRecentService(ConnectorTarget.Builtin(slug)) {
                                it.copy(permissions = it.permissions.copy(confirmedAt = null))
                            }
                            refreshCatalog = true
                        }
                        404 -> onMissingPermissionAccounts(ConnectorTarget.Builtin(slug))
                        403 -> forgetGrants(slug)
                        else ->
                            if (error.hasUncertainResponse()) {
                                updateRecentService(ConnectorTarget.Builtin(slug)) {
                                    it.copy(permissionGrants = ConnectorRead())
                                }
                            }
                    }
                    if (mutableState.value.slug != slug) return@launch
                    val confirmedAt = if (status == 403) snapshotClock.markNow() else null
                    mutableState.update { current ->
                        when {
                            status == 403 ->
                                current.copy(
                                    permissionGrants =
                                        ConnectorRead(
                                            failure = ConnectorReadFailure.Unavailable,
                                            confirmedAt = confirmedAt,
                                        ),
                                    permissionSave = ConnectorPermissionSave.Idle,
                                )
                            current.permissionSave != ConnectorPermissionSave.Saving -> current
                            else ->
                                current.copy(
                                    permissions =
                                        if (status == 400)
                                            current.permissions.copy(confirmedAt = null)
                                        else current.permissions,
                                    permissionGrants =
                                        if (error.hasUncertainResponse())
                                            current.permissionGrants.copy(confirmedAt = null)
                                        else current.permissionGrants,
                                    permissionSave =
                                        when (status) {
                                            400 -> ConnectorPermissionSave.CatalogChanged
                                            404 -> ConnectorPermissionSave.Idle
                                            else -> ConnectorPermissionSave.Failed
                                        },
                                )
                        }
                    }
                } finally {
                    if (permissionWriteJobs[slug] === coroutineContext.job) {
                        permissionWriteJobs.remove(slug)
                    }
                    mutableState.update { current ->
                        if (
                            current.slug != slug ||
                                current.permissionSave != ConnectorPermissionSave.Saving
                        )
                            current
                        else current.copy(permissionSave = ConnectorPermissionSave.Idle)
                    }
                    if (refreshCatalog && mutableState.value.slug == slug) {
                        catalogRead.replaceAfterWrite()
                    }
                    val current = mutableState.value
                    val needsInitialGrants =
                        current.slug == slug &&
                            permissionsRequested &&
                            current.permissionGrants.data == null &&
                            current.permissionGrants.failure == null &&
                            current.permissionSave == ConnectorPermissionSave.Idle
                    if (permissionGrantsInvalidated || needsInitialGrants) {
                        grantsRead.join()
                    }
                }
            }
        permissionWriteJobs[slug] = writeJob
        writeJob.start()
    }

    fun cancelCatalog() {
        catalogRead.cancel()
    }

    fun cancelReads(keepScheduledRetry: Boolean = false) {
        catalogRead.cancel(keepScheduledRetry)
        grantsRead.cancel(keepScheduledRetry)
    }

    fun cancelWritesExcept(callerJob: Job?) {
        val writeIterator = permissionWriteJobs.values.iterator()
        while (writeIterator.hasNext()) {
            val job = writeIterator.next()
            if (job !== callerJob) {
                job.cancel()
                writeIterator.remove()
            }
        }
    }

    fun resetOnEviction() {
        permissionsRequested = false
        permissionGrantsInvalidated = false
    }
}
