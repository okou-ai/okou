package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.isFreshMemorySnapshot
import kotlin.time.TimeMark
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
    private var confirmedAt: TimeMark? = null
    private var writeJob: Job? = null
    private var refreshAfterWrite = false

    private val catalogRead =
        CoalescedRead(
            scope = scope,
            canRead = { authorized() && visible && foreground && writeJob?.isActive != true },
            onStart = {
                mutable.update { current ->
                    current.copy(
                        catalog =
                            current.catalog.startingRead(
                                clock = clock,
                                stale = !confirmedAt.isFreshMemorySnapshot(),
                            ),
                    )
                }
            },
            read = {
                // Another write can finish before a resumed retry actually dispatches.
                refreshAfterWrite = false
                service.labFeatureSwitches()
            },
            onSuccess = { catalog ->
                confirmedAt = clock.markNow()
                mutable.value = FeatureSwitchState(SettingsRead(catalog))
                onEffective(catalog.items.associate { it.key to it.enabled })
            },
            onFailure = { _, denied ->
                if (denied) confirmedAt = null
                mutable.update { it.copy(catalog = it.catalog.failedRead(denied)) }
            },
            onFinish = {
                mutable.update { it.copy(catalog = it.catalog.withoutActiveRead()) }
            },
            onSessionFailure = onSessionFailure,
        )

    fun show(foreground: Boolean = true) {
        if (visible) {
            setForeground(foreground)
            return
        }
        this.foreground = foreground
        visible = true
        if (state.value.pending == null && !confirmedAt.isFreshMemorySnapshot()) {
            confirmedAt = null
            mutable.value = FeatureSwitchState()
        }
        if (foreground) refresh()
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!visible) return
        when {
            !active -> cancelOrdinaryRead()
            catalogRead.running -> catalogRead.join()
            else -> refresh()
        }
    }

    fun hide() {
        visible = false
        cancelOrdinaryRead()
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        mutable.update {
            if (it.catalog.refreshFailure === failure) {
                it.copy(catalog = it.catalog.copy(refreshFailure = null))
            } else it
        }
    }

    private fun cancelOrdinaryRead() {
        if (visible) catalogRead.pause()
        else {
            catalogRead.cancel()
            refreshAfterWrite = false
        }
        mutable.update {
            if (it.catalog.refreshFailure != null) {
                it.copy(catalog = it.catalog.copy(refreshFailure = null))
            } else it
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        catalogRead.cancel()
        writeJob?.cancel()
        writeJob = null
        refreshAfterWrite = false
        confirmedAt = null
        mutable.value = FeatureSwitchState()
    }

    internal fun refresh() {
        if (!authorized() || !visible || !foreground) return
        if (writeJob?.isActive == true) {
            refreshAfterWrite = true
            return
        }
        catalogRead.refresh()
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
        if (catalogRead.takePending()) refreshAfterWrite = true
        catalogRead.pause()
        mutable.update {
            it.copy(
                pending = change,
                catalog =
                    it.catalog.copy(
                        refreshing = false,
                        unavailable = false,
                        refreshFailure = null,
                    ),
            )
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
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
                    refreshAfterWrite = visible
                    if (result == null) {
                        mutable.update { it.copy(pending = null) }
                        return@launch
                    }
                    confirmedAt = clock.markNow()
                    mutable.update { current ->
                        current.copy(
                            pending = null,
                            catalog =
                                current.catalog.copy(
                                    value =
                                        current.catalog.value?.let { catalog ->
                                            catalog.copy(
                                                items =
                                                    catalog.items.map { item ->
                                                        result.effectiveSwitches[item.key]?.let {
                                                            item.copy(enabled = it)
                                                        } ?: item
                                                    },
                                            )
                                        },
                                ),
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
                        confirmedAt = null
                        refreshAfterWrite = false
                    }
                    mutable.update {
                        it.copy(
                            pending = null,
                            catalog = if (denied) SettingsRead(unavailable = true) else it.catalog,
                        )
                    }
                    notice(SettingsNotice.FeatureSwitchSaveFailed)
                } finally {
                    if (writeJob === currentCoroutineContext()[Job]) {
                        writeJob = null
                        if (refreshAfterWrite) catalogRead.join() else catalogRead.cancel()
                    }
                }
            }
        writeJob = job
        job.start()
    }
}
