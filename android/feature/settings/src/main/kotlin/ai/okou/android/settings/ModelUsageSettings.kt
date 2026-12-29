package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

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
    scope: CoroutineScope,
    private val service: ModelUsageService,
    private val authorized: () -> Boolean,
    onSessionFailure: (Exception) -> Unit,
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
    private val reader =
        CoalescedRead(
            scope = scope,
            canRead = { authorized() && visible && foreground && mutable.value.timezone != null },
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            onStart = {
                val current = mutable.value
                val timezone = current.timezone
                if (timezone != null) {
                    val stale =
                        snapshots.getFresh(ModelUsageQuery(current.selectedRange, timezone)) == null
                    mutable.update { it.copy(data = it.data.startingRead(clock, stale)) }
                }
            },
            read = {
                val current = mutable.value
                val timezone = current.timezone
                if (timezone == null) {
                    null
                } else {
                    val query = ModelUsageQuery(current.selectedRange, timezone)
                    query to service.subscriptionTokenUsage(query.range, query.timezone)
                }
            },
            onSuccess = { (query, result) ->
                snapshots.put(query, result)
                mutable.update { it.copy(data = SettingsRead(result)) }
            },
            onFailure = { error, denied ->
                if ((error as? ApiFailure.Http)?.status == 404) {
                    snapshots.clear()
                    mutable.value = ModelUsageState()
                    onSwitchDisabled()
                } else {
                    if (denied) snapshots.clear()
                    val failed = mutable.value.data.failedRead(denied)
                    mutable.update { it.copy(data = failed) }
                }
            },
            onFinish = { mutable.update { it.copy(data = it.data.withoutActiveRead()) } },
            onSessionFailure = onSessionFailure,
            isAccessDenied = {
                it.isAccessDeniedFailure() || it is ApiFailure.Http && it.status == 404
            },
        )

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
        if (foreground) reader.join()
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!visible) return
        if (active) {
            reader.join()
        } else {
            stopForegroundReads()
        }
    }

    fun setTimezone(timezone: String) {
        val current = mutable.value
        if (current.timezone == timezone) return
        if (!visible) {
            mutable.update { it.copy(timezone = timezone) }
            return
        }
        reader.cancel()
        val query = ModelUsageQuery(current.selectedRange, timezone)
        val fresh = snapshots.getFresh(query)
        mutable.value =
            ModelUsageState(
                selectedRange = current.selectedRange,
                timezone = timezone,
                data = if (fresh != null) SettingsRead(fresh) else SettingsRead(),
            )
        if (foreground) reader.join()
    }

    fun selectRange(range: ModelUsageRange) {
        val current = mutable.value
        if (current.selectedRange == range) return
        reader.cancel()
        val tz = current.timezone
        val query = tz?.let { ModelUsageQuery(range, it) }
        val fresh = query?.let { snapshots.getFresh(it) }
        mutable.value =
            ModelUsageState(
                selectedRange = range,
                timezone = tz,
                data = if (fresh != null) SettingsRead(fresh) else SettingsRead(),
            )
        if (visible && foreground && query != null) reader.join()
    }

    fun hide() {
        visible = false
        stopForegroundReads()
    }

    private fun stopForegroundReads() {
        reader.cancel(keepScheduledRetry = visible)
        mutable.update { it.copy(data = it.data.copy(refreshFailure = null)) }
    }

    fun leaveSettings() {
        visible = false
        reader.cancel()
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
        reader.refresh()
    }

    fun synchronizeAfterSessionFailure() {
        if (!authorized()) clearUsage()
    }

    fun clearUsage() {
        visible = false
        reader.cancel()
        snapshots.clear()
        mutable.value = ModelUsageState()
    }

    companion object {
        private const val SNAPSHOT_CAPACITY = 10
    }
}
