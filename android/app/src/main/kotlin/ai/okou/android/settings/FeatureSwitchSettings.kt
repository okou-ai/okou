package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.LabFeatureSwitches
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.auth.WorkspaceSession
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

internal sealed interface FeatureSwitchChange {
    data class Toggle(val key: String, val enabled: Boolean) : FeatureSwitchChange

    data object ResetAll : FeatureSwitchChange
}

internal data class FeatureSwitchState(
    val catalog: SettingsRead<LabFeatureSwitches> = SettingsRead(),
    val pending: FeatureSwitchChange? = null,
)

/** Server-managed configuration belonging to one authorized workspace owner. */
internal class FeatureSwitchSettings(
    private val scope: CoroutineScope,
    private val service: WorkspaceSession,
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
        if (state.value.pending == null) {
            revision++
            readJob?.cancel()
            readJob = null
            mutable.update { it.copy(catalog = it.catalog.copy(refreshing = false)) }
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (authorized()) return
        revision++
        readJob?.cancel()
        writeJob?.cancel()
        readJob = null
        writeJob = null
        confirmedAt = null
        mutable.value = FeatureSwitchState()
    }

    fun refresh() {
        if (!authorized() || writeJob?.isActive == true || readJob?.isActive == true) return
        if (!(visible && foreground) && state.value.pending == null) return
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
                            authorized() &&
                                revision == token &&
                                ((visible && foreground) || state.value.pending != null)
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
                    if (error is ApiFailure.Http && error.status == 403) confirmedAt = null
                    mutable.update {
                        val retained =
                            it.catalog.value.takeUnless {
                                error is ApiFailure.Http && error.status == 403
                            }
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
                    if (!authorized() || result == null) return@launch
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
                    val rejected =
                        error.definitivelyRejectedWrite() || error.canRetryUnexecutedWrite()
                    if (rejected) mutable.update { it.copy(pending = null) }
                    notice(
                        if (rejected) SettingsNotice.FeatureSwitchSaveFailed
                        else SettingsNotice.FeatureSwitchUnconfirmed,
                    )
                } finally {
                    if (writeJob === currentCoroutineContext()[Job]) {
                        writeJob = null
                        refresh()
                    }
                }
            }
        writeJob = job
        job.start()
    }
}
