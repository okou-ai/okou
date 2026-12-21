package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.markContentReadStart
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job

internal class ConnectorPermissionsController(
    private val service: ConnectorService,
    private val reads: ConnectorReadRunner,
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
    private val onMissingPermissionAccounts: (ConnectorTarget, Job?) -> Unit,
) {
    private var permissionGrantJob: Job? = null
    private val permissionWriteJobs = mutableMapOf<String, Job>()
    private var permissionGrantsInvalidated = false
    private var permissionsRequested = false

    private val catalogRead =
        CoalescedRead(
            scope = reads.scope,
            canRead = {
                permissionsRequested &&
                    canLoad() &&
                    mutableState.value.let { state ->
                        state.slug != null &&
                            state.detail.failure != ConnectorReadFailure.Unavailable &&
                            state.detail.data?.hasPermissions != false
                    }
            },
            onStart = {
                val startedAt = markContentReadStart(snapshotClock)
                mutableState.update { it.copy(permissions = it.permissions.starting(startedAt)) }
            },
            read = {
                val slug = mutableState.value.slug ?: return@CoalescedRead null
                slug to service.firewall.catalog(slug)
            },
            onSuccess = { (slug, data) ->
                if (mutableState.value.slug == slug) {
                    applyCatalogRead(slug, confirmedConnectorRead(data, snapshotClock))
                }
            },
            onFailure = { error, _ ->
                val slug = mutableState.value.slug ?: return@CoalescedRead
                applyCatalogRead(slug, failedConnectorRead(error, snapshotClock))
            },
            onSessionFailure = { error -> reportSessionFailure(error, null) },
            onFinish = {
                mutableState.update { it.copy(permissions = it.permissions.withoutStartedAt()) }
            },
            isAccessDenied = Exception::isConnectorUnavailable,
        )

    val requested: Boolean
        get() = permissionsRequested

    fun isWriting(target: ConnectorTarget): Boolean =
        (target as? ConnectorTarget.Builtin)?.slug?.let { permissionWriteJobs[it]?.isActive } ==
            true

    fun isCallerGrantJob(callerJob: Job?): Boolean =
        callerJob != null && permissionGrantJob === callerJob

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
        catalogRead.cancel()
        permissionGrantJob?.cancel()
        permissionGrantJob = null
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

    fun refresh(forceCatalog: Boolean = false) {
        if (!permissionsRequested || !canLoad()) return
        val slug = mutableState.value.slug ?: return
        refreshCatalog(slug, force = forceCatalog)
        refreshGrants(slug)
    }

    private fun refreshCatalog(slug: String, force: Boolean = false) {
        if (mutableState.value.slug != slug) return
        if (force) catalogRead.replace() else catalogRead.join()
    }

    private fun applyCatalogRead(slug: String, read: ConnectorRead<ConnectorPermissionCatalog>) {
        if (read.failure == ConnectorReadFailure.Unavailable) {
            forgetGrants(slug)
            updateRecentService(ConnectorTarget.Builtin(slug)) { cached ->
                cached.copy(permissions = read)
            }
        }
        mutableState.update { current ->
            val catalog = read.data
            current.copy(
                permissions = read.retaining(current.permissions),
                permissionDraft =
                    if (catalog == null) current.permissionDraft
                    else
                        current.permissionDraft.prune(
                            catalog,
                            current.confirmedPermissionGrants,
                            wallClock.now(),
                        ),
            )
        }
    }

    private fun refreshGrants(slug: String, onlyWhenStale: Boolean = false) {
        val state = mutableState.value
        if (
            !permissionsRequested ||
                !canLoad() ||
                state.slug != slug ||
                state.selectedAccountContent.isNullOrEmpty() ||
                state.detail.data?.hasPermissions == false ||
                state.detail.failure == ConnectorReadFailure.Unavailable ||
                state.permissions.failure == ConnectorReadFailure.Unavailable ||
                permissionGrantJob?.isActive == true ||
                permissionWriteJobs[slug]?.isActive == true ||
                (onlyWhenStale && state.permissionGrants.confirmedAt.isFreshMemorySnapshot())
        )
            return
        reads.clearColdReadFailure(state.permissionGrants) {
            it.copy(permissionGrants = it.permissionGrants.confirmed())
        }
        reads.launchTimedRead(
            { permissionGrantJob = it },
            { it.permissionGrants },
            { current, read -> current.copy(permissionGrants = read) },
        ) {
            do {
                permissionGrantsInvalidated = false
                var missingAccount = false
                val callerJob = currentCoroutineContext().job
                reads.load({
                    try {
                        service.firewall.grants(slug)
                    } catch (failure: ApiFailure.Http) {
                        missingAccount = failure.status == 404
                        throw failure
                    }
                }) { read ->
                    if (missingAccount) {
                        onMissingPermissionAccounts(ConnectorTarget.Builtin(slug), callerJob)
                        return@load
                    } else if (read.failure == ConnectorReadFailure.Unavailable) {
                        forgetGrants(slug, callerJob)
                    }
                    if (!permissionGrantsInvalidated) {
                        mutableState.update { current ->
                            val latest =
                                current.copy(
                                    permissionGrants = read.retaining(current.permissionGrants),
                                )
                            val catalog = latest.permissions.data
                            val confirmed = read.data
                            if (confirmed != null && catalog != null) {
                                latest.copy(
                                    permissionDraft =
                                        latest.permissionDraft.prune(
                                            catalog,
                                            confirmed,
                                            wallClock.now(),
                                        ),
                                )
                            } else latest
                        }
                    }
                }
            } while (permissionGrantsInvalidated && canLoad())
        }
    }

    fun invalidate() {
        // A member's grants can add personal tools to the catalog or remove them on reset.
        clearRecentPermissions()
        mutableState.update {
            it.copy(
                permissions = it.permissions.copy(confirmedAt = null),
                permissionGrants = it.permissionGrants.copy(confirmedAt = null),
            )
        }
        permissionGrantsInvalidated = true
        refresh(forceCatalog = true)
    }

    fun forgetGrants(target: ConnectorTarget, callerJob: Job? = null) {
        val slug = (target as? ConnectorTarget.Builtin)?.slug ?: return
        forgetGrants(slug, callerJob)
    }

    fun forgetGrants(slug: String, callerJob: Job? = null) {
        updateRecentService(ConnectorTarget.Builtin(slug)) {
            it.copy(permissionGrants = ConnectorRead())
        }
        if (mutableState.value.slug != slug) return
        if (permissionGrantJob !== callerJob) {
            permissionGrantJob?.cancel()
            permissionGrantJob = null
        }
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

    fun syncAccountAccess(callerJob: Job? = null) {
        val state = mutableState.value
        val slug = state.slug ?: return
        when (state.permissionAccess) {
            ConnectorPermissionAccess.Editable -> refreshGrants(slug, onlyWhenStale = true)
            ConnectorPermissionAccess.Unconnected,
            ConnectorPermissionAccess.Pending -> forgetGrants(slug, callerJob)
            ConnectorPermissionAccess.Denied ->
                if (state.selectedAccountContent.isNullOrEmpty()) {
                    forgetGrants(slug, callerJob)
                }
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
        permissionGrantJob?.cancel()
        permissionGrantJob = null
        permissionGrantsInvalidated = false
        mutableState.value = state.copy(permissionSave = ConnectorPermissionSave.Saving)
        reads.launchTracked({ permissionWriteJobs[slug] = it }) {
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
                if (!authorized()) return@launchTracked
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
                if (!authorized()) return@launchTracked
                val status = (error as? ApiFailure.Http)?.status
                when (status) {
                    400 -> {
                        updateRecentService(ConnectorTarget.Builtin(slug)) {
                            it.copy(permissions = it.permissions.copy(confirmedAt = null))
                        }
                        refreshCatalog = true
                    }
                    404 -> onMissingPermissionAccounts(ConnectorTarget.Builtin(slug), null)
                    403 -> forgetGrants(slug)
                    else ->
                        if (error.hasUncertainResponse()) {
                            updateRecentService(ConnectorTarget.Builtin(slug)) {
                                it.copy(permissionGrants = ConnectorRead())
                            }
                        }
                }
                if (mutableState.value.slug != slug) return@launchTracked
                mutableState.update { current ->
                    when {
                        status == 403 ->
                            current.copy(
                                permissionGrants =
                                    ConnectorRead(
                                        failure = ConnectorReadFailure.Unavailable,
                                        confirmedAt = snapshotClock.markNow(),
                                    ),
                                permissionSave = ConnectorPermissionSave.Idle,
                            )
                        current.permissionSave != ConnectorPermissionSave.Saving -> current
                        else ->
                            current.copy(
                                permissions =
                                    if (status == 400) current.permissions.copy(confirmedAt = null)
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
                if (refreshCatalog) refreshCatalog(slug, force = true)
                val current = mutableState.value
                val needsInitialGrants =
                    current.slug == slug &&
                        permissionsRequested &&
                        current.permissionGrants.data == null &&
                        current.permissionGrants.failure == null &&
                        current.permissionSave == ConnectorPermissionSave.Idle
                if (permissionGrantsInvalidated || needsInitialGrants) {
                    current.slug?.let(::refreshGrants)
                }
            }
        }
    }

    fun cancelCatalog() {
        catalogRead.cancel()
    }

    fun cancelReads() {
        catalogRead.cancel()
        permissionGrantJob?.cancel()
    }

    fun cancelJobsExcept(callerJob: Job?) {
        catalogRead.cancel()
        permissionGrantJob = cancelOtherJob(permissionGrantJob, callerJob)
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
