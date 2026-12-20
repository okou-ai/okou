package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.markContentReadStart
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class ModelUsageRange {
    Today,
    Yesterday,
    Last24Hours,
    Last7Days,
    BillingPeriod,
}

internal data class ModelUsageQuery(val range: ModelUsageRange, val timezone: String)

data class ModelUsageState(
    val selectedRange: ModelUsageRange = ModelUsageRange.Today,
    val timezone: String? = null,
    val data: SettingsRead<ModelUsageSnapshot> = SettingsRead(),
)

/**
 * Subscription token usage reader scoped to one authorized workspace session. Uses a bounded
 * 10-minute monotonic LRU cache keyed by (range, timezone) and never persists usage to disk.
 */
class ModelUsageSettings(
    private val scope: CoroutineScope,
    private val service: ModelUsageService,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val onSwitchDisabled: () -> Unit,
    private val clock: TimeSource = MemorySnapshotClock,
) {
    private val snapshots =
        TimedLruSnapshots<ModelUsageQuery, ModelUsageSnapshot>(
            capacity = SNAPSHOT_CAPACITY,
            clock = clock,
        )
    private val mutable = MutableStateFlow(ModelUsageState())
    val state = mutable.asStateFlow()

    private var visible = false
    private var foreground = true
    private var readJob: Job? = null
    private var pendingRefresh = false
    private var revision = 0L

    fun show(timezone: String, foreground: Boolean = true) {
        if (visible) {
            setTimezone(timezone)
            setForeground(foreground)
            return
        }
        this.foreground = foreground
        visible = true
        val range = mutable.value.selectedRange
        val query = ModelUsageQuery(range, timezone)
        val fresh = snapshots.getFresh(query)
        mutable.value =
            ModelUsageState(
                selectedRange = range,
                timezone = timezone,
                data = if (fresh != null) SettingsRead(fresh) else SettingsRead(),
            )
        if (foreground) refresh(query)
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!visible) return
        if (active) {
            val current = mutable.value
            val tz = current.timezone ?: return
            refresh(ModelUsageQuery(current.selectedRange, tz))
        } else {
            cancelRead()
        }
    }

    fun setTimezone(timezone: String) {
        val current = mutable.value
        if (current.timezone == timezone) return
        if (!visible) {
            mutable.update { it.copy(timezone = timezone) }
            return
        }
        cancelRead()
        val query = ModelUsageQuery(current.selectedRange, timezone)
        val fresh = snapshots.getFresh(query)
        mutable.value =
            ModelUsageState(
                selectedRange = current.selectedRange,
                timezone = timezone,
                data = if (fresh != null) SettingsRead(fresh) else SettingsRead(),
            )
        if (foreground) refresh(query)
    }

    fun selectRange(range: ModelUsageRange) {
        val current = mutable.value
        if (current.selectedRange == range) return
        cancelRead()
        val tz = current.timezone
        val query = tz?.let { ModelUsageQuery(range, it) }
        val fresh = query?.let { snapshots.getFresh(it) }
        mutable.value =
            ModelUsageState(
                selectedRange = range,
                timezone = tz,
                data = if (fresh != null) SettingsRead(fresh) else SettingsRead(),
            )
        if (visible && foreground && query != null) refresh(query)
    }

    fun hide() {
        visible = false
        cancelRead()
        mutable.update { it.copy(data = it.data.copy(refreshFailure = null)) }
    }

    fun leaveSettings() {
        visible = false
        cancelRead()
        mutable.value = ModelUsageState()
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        mutable.update {
            if (it.data.refreshFailure === failure) {
                it.copy(data = it.data.copy(refreshFailure = null))
            } else it
        }
    }

    fun evictSnapshots() {
        snapshots.clear()
    }

    fun refreshIfVisible() {
        if (!authorized() || !visible || !foreground) return
        val current = mutable.value
        val tz = current.timezone ?: return
        if (readJob?.isActive == true) {
            pendingRefresh = true
            return
        }
        refresh(ModelUsageQuery(current.selectedRange, tz))
    }

    fun synchronizeAfterSessionFailure() {
        if (!authorized()) clearUsage()
    }

    fun clearUsage() {
        visible = false
        pendingRefresh = false
        revision++
        readJob?.cancel()
        readJob = null
        snapshots.clear()
        mutable.value = ModelUsageState()
    }

    private fun cancelRead() {
        pendingRefresh = false
        revision++
        readJob?.cancel()
        readJob = null
        mutable.update {
            it.copy(data = it.data.copy(refreshing = false, initialReadStartedAt = null))
        }
    }

    private fun refresh(query: ModelUsageQuery) {
        if (!authorized() || !visible || !foreground || readJob?.isActive == true) return
        val token = ++revision
        val freshOnStart = snapshots.getFresh(query) != null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val current = mutable.value.data
                mutable.update {
                    it.copy(
                        data =
                            current.copy(
                                unavailable = false,
                                refreshFailure = null,
                                refreshing = current.value != null && !freshOnStart,
                                initialReadStartedAt =
                                    if (current.value == null) markContentReadStart(clock)
                                    else null,
                            ),
                    )
                }
                try {
                    val result =
                        readWithBoundedRetry({
                            authorized() && revision == token && visible && foreground
                        }) {
                            service.subscriptionTokenUsage(
                                range = query.range,
                                timezone = query.timezone,
                            )
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || revision != token) return@launch
                    snapshots.put(query, result)
                    mutable.update { it.copy(data = SettingsRead(result)) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || revision != token) return@launch
                    if (error is ApiFailure.Http && error.status == 404) {
                        pendingRefresh = false
                        snapshots.clear()
                        mutable.value = ModelUsageState()
                        onSwitchDisabled()
                        return@launch
                    }
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) {
                        pendingRefresh = false
                        snapshots.clear()
                    }
                    mutable.update { state ->
                        val cached = state.data.value.takeUnless { denied }
                        state.copy(
                            data =
                                SettingsRead(
                                    value = cached,
                                    unavailable = true,
                                    refreshing = false,
                                    refreshFailure =
                                        if (cached != null) SettingsRefreshFailure() else null,
                                ),
                        )
                    }
                } finally {
                    if (readJob === currentCoroutineContext()[Job]) {
                        readJob = null
                        val rerun =
                            currentCoroutineContext().isActive &&
                                pendingRefresh &&
                                authorized() &&
                                visible &&
                                foreground
                        pendingRefresh = false
                        if (rerun) {
                            val latest = mutable.value
                            latest.timezone?.let { tz ->
                                refresh(ModelUsageQuery(latest.selectedRange, tz))
                            }
                        }
                    }
                }
            }
        readJob = job
        job.start()
    }

    companion object {
        private const val SNAPSHOT_CAPACITY = 10
    }
}
