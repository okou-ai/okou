package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.isFreshMemorySnapshot
import ai.okou.android.markContentReadStart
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
    private var readJob: Job? = null
    private var writeJob: Job? = null
    private var refreshAfterWrite = false
    private var revision = 0L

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
        if (active) refresh() else cancelOrdinaryRead()
    }

    fun hide() {
        visible = false
        cancelOrdinaryRead()
    }

    private fun cancelOrdinaryRead() {
        revision++
        readJob?.cancel()
        readJob = null
        refreshAfterWrite = false
        mutable.update { it.copy(catalog = it.catalog.copy(refreshing = false)) }
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        revision++
        readJob?.cancel()
        writeJob?.cancel()
        readJob = null
        writeJob = null
        refreshAfterWrite = false
        confirmedAt = null
        mutable.value = FeatureSwitchState()
    }

    private fun refresh() {
        if (!authorized() || !visible || !foreground || readJob?.isActive == true) return
        if (writeJob?.isActive == true) {
            refreshAfterWrite = true
            return
        }
        val token = ++revision
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val current = state.value.catalog
                mutable.update {
                    it.copy(
                        catalog =
                            current.copy(
                                unavailable = false,
                                refreshFailure = null,
                                refreshing =
                                    current.value != null && !confirmedAt.isFreshMemorySnapshot(),
                                initialReadStartedAt =
                                    if (current.value == null) markContentReadStart(clock)
                                    else null,
                            ),
                    )
                }
                try {
                    val catalog =
                        readWithBoundedRetry({
                            authorized() && revision == token && visible && foreground
                        }) {
                            service.labFeatureSwitches()
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || revision != token) return@launch
                    confirmedAt = clock.markNow()
                    mutable.value = FeatureSwitchState(SettingsRead(catalog))
                    onEffective(catalog.items.associate { it.key to it.enabled })
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || revision != token) return@launch
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) confirmedAt = null
                    mutable.update {
                        val retained = it.catalog.value.takeUnless { denied }
                        it.copy(
                            catalog =
                                it.catalog.copy(
                                    value = retained,
                                    unavailable = true,
                                    refreshing = false,
                                ),
                        )
                    }
                    if (state.value.catalog.value != null)
                        notice(SettingsNotice.FeatureSwitchRefreshFailed)
                } finally {
                    if (readJob === currentCoroutineContext()[Job]) readJob = null
                }
            }
        readJob = job
        job.start()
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
        revision++
        readJob?.cancel()
        readJob = null
        mutable.update {
            it.copy(
                pending = change,
                catalog = it.catalog.copy(refreshing = false, unavailable = false),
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
                            catalog =
                                if (denied) {
                                    it.catalog.copy(
                                        value = null,
                                        unavailable = true,
                                        refreshing = false,
                                        initialReadStartedAt = null,
                                    )
                                } else it.catalog,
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
