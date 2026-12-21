package ai.okou.android.settings

import ai.okou.android.MemoryReadState
import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.retryUnexecutedWrite
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

sealed interface FeatureSwitchChange {
    data class Toggle(val key: String, val enabled: Boolean) : FeatureSwitchChange

    data object ResetAll : FeatureSwitchChange
}

data class FeatureSwitchState(
    val catalog: SettingsRead<LabFeatureSwitchCatalog> = SettingsRead(),
    val pending: FeatureSwitchChange? = null,
)

/** Server-managed configuration belonging to one authorized workspace owner. */
class FeatureSwitchSettings(
    private val scope: CoroutineScope,
    private val service: FeatureSwitchService,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val notice: (SettingsNotice) -> Unit,
    private val onEffective: (Map<String, Boolean>) -> Unit,
    private val clock: TimeSource = MemorySnapshotClock,
) {
    private val mutable = MutableStateFlow(FeatureSwitchState())
    val state = mutable.asStateFlow()
    private var visible = false
    private var foreground = true
    private var catalogState: MemoryReadState<LabFeatureSwitchCatalog> = MemoryReadState()
    private var writeJob: Job? = null
    private var refreshAfterWrite = false

    private val catalogRead =
        CoalescedRead(
            scope = scope,
            canRead = { visible && foreground && authorized() && writeJob?.isActive != true },
            onStart = { publishCatalog(catalogState.starting(clock)) },
            read = service::labFeatureSwitches,
            onSuccess = { catalog ->
                publishCatalog(catalogState.succeeded(catalog, clock))
                onEffective(catalog.items.associate { it.key to it.enabled })
            },
            onFailure = { _, denied -> publishCatalog(catalogState.failed(denied = denied)) },
            onSessionFailure = onSessionFailure,
            onFinish = { publishCatalog(catalogState.finished()) },
        )

    private fun publishCatalog(next: MemoryReadState<LabFeatureSwitchCatalog>) {
        catalogState = next
        mutable.update { current ->
            val projected = next.toSettingsRead(current.catalog.refreshFailure)
            if (current.catalog == projected) current else current.copy(catalog = projected)
        }
    }

    fun show(foreground: Boolean = true) {
        if (visible) {
            setForeground(foreground)
            return
        }
        this.foreground = foreground
        visible = true
        if (state.value.pending == null) {
            publishCatalog(catalogState.forEntry())
        } else {
            publishCatalog(catalogState.clearFeedback())
        }
        if (foreground) refresh()
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!visible) return
        if (active) refresh() else cancelOrdinaryRead()
    }

    fun hide() {
        visible = false
        cancelOrdinaryRead()
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        if (state.value.catalog.refreshFailure === failure) {
            publishCatalog(catalogState.dismissRefreshFailure(failure.order))
        }
    }

    private fun cancelOrdinaryRead() {
        catalogRead.cancel()
        refreshAfterWrite = false
        publishCatalog(catalogState.clearFeedback())
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        catalogRead.cancel()
        writeJob?.cancel()
        writeJob = null
        refreshAfterWrite = false
        catalogState = MemoryReadState()
        mutable.value = FeatureSwitchState()
    }

    private fun refresh() {
        if (!authorized() || !visible || !foreground) return
        if (writeJob?.isActive == true) {
            refreshAfterWrite = true
            return
        }
        catalogRead.join()
    }

    fun toggle(key: String, enabled: Boolean) {
        val item = state.value.catalog.value?.items?.firstOrNull { it.key == key } ?: return
        if (item.enabled == enabled) return
        change(FeatureSwitchChange.Toggle(key, enabled))
    }

    fun resetAll() = change(FeatureSwitchChange.ResetAll)

    private fun change(change: FeatureSwitchChange) {
        if (
            !visible ||
                !foreground ||
                !authorized() ||
                state.value.catalog.value == null ||
                state.value.pending != null ||
                writeJob?.isActive == true
        )
            return
        catalogRead.cancel()
        catalogState =
            catalogState.copy(refreshing = false, unavailable = false, refreshFailureOrder = null)
        mutable.update {
            it.copy(
                pending = change,
                catalog = catalogState.toSettingsRead(it.catalog.refreshFailure),
            )
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                var saved = false
                try {
                    val result =
                        retryUnexecutedWrite(canWrite = authorized) {
                            when (change) {
                                is FeatureSwitchChange.Toggle ->
                                    service.updateFeatureSwitches(
                                        mapOf(change.key to change.enabled),
                                    )
                                FeatureSwitchChange.ResetAll -> {
                                    service.resetFeatureSwitches()
                                    null
                                }
                            }
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    saved = true
                    if (result == null) {
                        mutable.update { it.copy(pending = null) }
                        return@launch
                    }
                    val updated =
                        catalogState.value?.let { catalog ->
                            catalog.copy(
                                items =
                                    catalog.items.map { item ->
                                        result.effectiveSwitches[item.key]?.let {
                                            item.copy(enabled = it)
                                        } ?: item
                                    },
                            )
                        }
                    if (updated != null) {
                        catalogState = catalogState.succeeded(updated, clock)
                    }
                    mutable.update { current ->
                        current.copy(
                            pending = null,
                            catalog = catalogState.toSettingsRead(current.catalog.refreshFailure),
                        )
                    }
                    onEffective(result.effectiveSwitches)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) {
                        catalogState = catalogState.evicted(unavailable = true)
                        refreshAfterWrite = false
                    }
                    mutable.update { current ->
                        current.copy(
                            pending = null,
                            catalog =
                                if (denied) {
                                    catalogState.toSettingsRead(current.catalog.refreshFailure)
                                } else current.catalog,
                        )
                    }
                    notice(SettingsNotice.FeatureSwitchSaveFailed)
                } finally {
                    if (writeJob === currentCoroutineContext()[Job]) {
                        writeJob = null
                        val shouldRefresh = saved || refreshAfterWrite
                        refreshAfterWrite = false
                        if (shouldRefresh) refresh()
                    }
                }
            }
        writeJob = job
        job.start()
    }
}
