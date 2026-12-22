package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal data class CreditUsageQuery(val range: ModelUsageRange, val timezone: String)

data class CreditUsageState(
    val selectedTab: CreditUsageTab = CreditUsageTab.Mine,
    val myRange: ModelUsageRange = ModelUsageRange.Today,
    val teamRange: ModelUsageRange = ModelUsageRange.BillingPeriod,
    val timezone: String? = null,
    val myData: SettingsRead<CreditUsageRecordPage> = SettingsRead(),
    val teamData: SettingsRead<TeamUsageSnapshot> = SettingsRead(),
    val mySyncPending: Boolean = false,
    val loadingMore: Boolean = false,
    val loadMoreFailed: Boolean = false,
) {
    val selectedRange: ModelUsageRange
        get() =
            when (selectedTab) {
                CreditUsageTab.Mine -> myRange
                CreditUsageTab.Team -> teamRange
            }

    val activeRefreshing: Boolean
        get() =
            when (selectedTab) {
                CreditUsageTab.Mine -> myData.refreshing
                CreditUsageTab.Team -> teamData.refreshing
            }

    val activeRefreshFailure: SettingsRefreshFailure?
        get() =
            when (selectedTab) {
                CreditUsageTab.Mine -> myData.refreshFailure
                CreditUsageTab.Team -> teamData.refreshFailure
            }
}

/**
 * Credit usage reader scoped to one authorized workspace session. Uses bounded 10-minute monotonic
 * LRU caches keyed by (tab, range, timezone), never persists usage to disk, and supports
 * generation-fenced automatic scroll-tail paging on the personal tab.
 */
class CreditUsageSettings(
    scope: CoroutineScope,
    private val service: CreditUsageService,
    private val authorized: () -> Boolean,
    onSessionFailure: (Exception) -> Unit,
    private val onAdminAccessRevoked: () -> Unit,
    private val clock: TimeSource = MemorySnapshotClock,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) {
    private val mySnapshots =
        TimedLruSnapshots<CreditUsageQuery, CreditUsageRecordPage>(
            capacity = SNAPSHOT_CAPACITY,
            clock = clock,
        )
    private val teamSnapshots =
        TimedLruSnapshots<CreditUsageQuery, TeamUsageSnapshot>(
            capacity = SNAPSHOT_CAPACITY,
            clock = clock,
        )
    private val mutable = MutableStateFlow(CreditUsageState())
    val state = mutable.asStateFlow()

    private var visible = false
    private var foreground = true
    private var isAdmin = false
    private val myRead =
        SettingsReadController(scope, ::canReadMine, onSessionFailure) {
            mutable.update {
                it.copy(myData = it.myData.withoutActiveRead(), mySyncPending = false)
            }
        }
    private val pageRead =
        SettingsReadController(scope, ::canReadMine, onSessionFailure) {
            mutable.update { it.copy(loadingMore = false) }
        }
    private val teamRead =
        SettingsReadController(
            scope,
            { canRead() && isAdmin && mutable.value.selectedTab == CreditUsageTab.Team },
            onSessionFailure,
        ) {
            mutable.update { it.copy(teamData = it.teamData.withoutActiveRead()) }
        }

    private fun canRead() = authorized() && visible && foreground

    private fun canReadMine() = canRead() && mutable.value.selectedTab == CreditUsageTab.Mine

    fun show(timezone: String, isAdmin: Boolean, foreground: Boolean = true) {
        if (visible) {
            setAdmin(isAdmin)
            setTimezone(timezone)
            setForeground(foreground)
            return
        }
        this.isAdmin = isAdmin
        this.foreground = foreground
        visible = true
        val current = mutable.value
        val tab = if (isAdmin) current.selectedTab else CreditUsageTab.Mine
        if (!isAdmin) teamSnapshots.clear()
        mutable.value =
            current.copy(
                selectedTab = tab,
                timezone = timezone,
                myData = hydratedMyData(current.myRange, timezone),
                teamData = hydratedTeamData(current.teamRange, timezone),
                loadingMore = false,
                loadMoreFailed = false,
            )
        if (foreground) refreshActive()
    }

    fun setAdmin(admin: Boolean) {
        if (this.isAdmin == admin) return
        this.isAdmin = admin
        if (admin) return
        teamRead.cancel()
        teamSnapshots.clear()
        val current = mutable.value
        if (current.selectedTab == CreditUsageTab.Team) {
            cancelMyRead()
            mutable.value = revertTeamTabToMine(current)
            if (visible && foreground) refreshActive()
        } else {
            mutable.update { it.copy(teamData = SettingsRead()) }
        }
    }

    fun setForeground(active: Boolean) {
        if (foreground == active) return
        foreground = active
        if (!visible) return
        if (active) {
            refreshActive()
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
        cancelReads()
        mutable.value =
            mutable.value.copy(
                timezone = timezone,
                myData = hydratedMyData(current.myRange, timezone),
                teamData = hydratedTeamData(current.teamRange, timezone),
                loadingMore = false,
                loadMoreFailed = false,
            )
        if (foreground) refreshActive()
    }

    fun selectTab(tab: CreditUsageTab) {
        if (tab == CreditUsageTab.Team && !isAdmin) return
        if (mutable.value.selectedTab == tab) return
        cancelReads()
        val current = mutable.value
        val tz = current.timezone
        mutable.value =
            when (tab) {
                CreditUsageTab.Mine ->
                    current.copy(
                        selectedTab = tab,
                        myData = hydratedMyData(current.myRange, tz),
                        teamData = current.teamData.copy(refreshFailure = null),
                        loadingMore = false,
                        loadMoreFailed = false,
                    )
                CreditUsageTab.Team ->
                    current.copy(
                        selectedTab = tab,
                        myData = current.myData.copy(refreshFailure = null),
                        teamData = hydratedTeamData(current.teamRange, tz),
                        loadingMore = false,
                        loadMoreFailed = false,
                    )
            }
        if (visible && foreground) refreshActive()
    }

    fun selectRange(range: ModelUsageRange) {
        val current = mutable.value
        when (current.selectedTab) {
            CreditUsageTab.Mine -> {
                if (current.myRange == range) return
                cancelMyRead()
                mutable.value =
                    mutable.value.copy(
                        myRange = range,
                        myData = hydratedMyData(range, current.timezone),
                        loadingMore = false,
                        loadMoreFailed = false,
                    )
            }
            CreditUsageTab.Team -> {
                if (current.teamRange == range) return
                teamRead.cancel()
                mutable.value =
                    current.copy(
                        teamRange = range,
                        teamData = hydratedTeamData(range, current.timezone),
                    )
            }
        }
        if (visible && foreground) refreshActive()
    }

    fun loadMore() {
        val current = mutable.value
        if (current.loadMoreFailed || myRead.running || pageRead.running) return
        val page = current.myData.value ?: return
        if (!page.hasMore) return
        val query = CreditUsageQuery(current.myRange, current.timezone ?: return)
        pageRead.start(
            onStart = { mutable.update { it.copy(loadingMore = true) } },
            read = { readPage(query, page.pagination.page + 1) },
            onSuccess = { next ->
                val merged = page.append(next)
                mySnapshots.put(query, merged)
                mutable.update { it.copy(myData = SettingsRead(merged), loadingMore = false) }
            },
            onFailure = { denied ->
                if (denied) {
                    mySnapshots.clear()
                    mutable.update {
                        it.copy(myData = SettingsRead(unavailable = true), loadingMore = false)
                    }
                } else {
                    mutable.update { it.copy(loadingMore = false, loadMoreFailed = true) }
                }
            },
        )
    }

    private suspend fun readPage(query: CreditUsageQuery, page: Int) =
        service.usageRecord(query.range, query.timezone, page, pageSize)

    private fun CreditUsageRecordPage.append(next: CreditUsageRecordPage): CreditUsageRecordPage {
        // All unavailable threads share the same null ID.
        val seen = rows.mapTo(mutableSetOf()) { it.threadId }
        val merged = rows + next.rows.filter { seen.add(it.threadId) }
        return next.copy(
            period = next.period ?: period,
            rows = merged,
            hasMore =
                next.rows.isNotEmpty() &&
                    merged.size < next.pagination.total &&
                    next.pagination.hasMore,
        )
    }

    fun hide() {
        visible = false
        stopForegroundReads()
    }

    private fun stopForegroundReads() {
        cancelReads()
        mutable.update {
            it.copy(
                myData = it.myData.copy(refreshFailure = null),
                teamData = it.teamData.copy(refreshFailure = null),
            )
        }
    }

    fun leaveSettings() {
        visible = false
        cancelReads()
        mutable.value = CreditUsageState()
    }

    fun dismissRefreshFailure(failure: SettingsRefreshFailure) {
        mutable.update { current ->
            when {
                current.myData.refreshFailure === failure ->
                    current.copy(myData = current.myData.copy(refreshFailure = null))
                current.teamData.refreshFailure === failure ->
                    current.copy(teamData = current.teamData.copy(refreshFailure = null))
                else -> current
            }
        }
    }

    fun evictSnapshots() {
        mySnapshots.clear()
        teamSnapshots.clear()
    }

    fun refreshIfVisible() {
        when (mutable.value.selectedTab) {
            CreditUsageTab.Mine -> myRead.invalidate(::refreshActive)
            CreditUsageTab.Team -> teamRead.invalidate(::refreshActive)
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (!authorized()) clearUsage()
    }

    fun clearUsage() {
        visible = false
        isAdmin = false
        cancelReads()
        evictSnapshots()
        mutable.value = CreditUsageState()
    }

    private fun hydratedMyData(
        range: ModelUsageRange,
        timezone: String?,
    ): SettingsRead<CreditUsageRecordPage> =
        timezone?.let { mySnapshots.getFresh(CreditUsageQuery(range, it)) }?.let(::SettingsRead)
            ?: SettingsRead()

    private fun hydratedTeamData(
        range: ModelUsageRange,
        timezone: String?,
    ): SettingsRead<TeamUsageSnapshot> =
        if (isAdmin) {
            timezone
                ?.let { teamSnapshots.getFresh(CreditUsageQuery(range, it)) }
                ?.let(::SettingsRead) ?: SettingsRead()
        } else SettingsRead()

    private fun revertTeamTabToMine(current: CreditUsageState): CreditUsageState =
        current.copy(
            selectedTab = CreditUsageTab.Mine,
            myData = hydratedMyData(current.myRange, current.timezone),
            teamData = SettingsRead(),
            loadingMore = false,
            loadMoreFailed = false,
        )

    private fun cancelReads() {
        cancelMyRead()
        teamRead.cancel()
    }

    private fun cancelMyRead() {
        myRead.cancel()
        pageRead.cancel()
    }

    private fun refreshActive() {
        val current = mutable.value
        val query = CreditUsageQuery(current.selectedRange, current.timezone ?: return)
        when (current.selectedTab) {
            CreditUsageTab.Mine -> refreshMyUsage(query)
            CreditUsageTab.Team -> refreshTeamUsage(query)
        }
    }

    private fun refreshMyUsage(query: CreditUsageQuery) {
        pageRead.cancel()
        myRead.start(
            onStart = {
                val stale = mySnapshots.getFresh(query) == null
                mutable.update {
                    it.copy(
                        myData = it.myData.startingRead(clock, stale),
                        mySyncPending = true,
                        loadMoreFailed = false,
                    )
                }
            },
            read = { readPage(query, 1) },
            onSuccess = { result ->
                mySnapshots.put(query, result)
                mutable.update { it.copy(myData = SettingsRead(result), mySyncPending = false) }
            },
            onFailure = { denied ->
                if (denied) mySnapshots.clear()
                val failed = mutable.value.myData.failedRead(denied)
                mutable.update { it.copy(myData = failed, mySyncPending = false) }
            },
        )
    }

    private fun refreshTeamUsage(query: CreditUsageQuery) {
        teamRead.start(
            onStart = {
                val stale = teamSnapshots.getFresh(query) == null
                mutable.update { it.copy(teamData = it.teamData.startingRead(clock, stale)) }
            },
            read = { service.usageMembers(query.range, query.timezone) },
            onSuccess = { result ->
                teamSnapshots.put(query, result)
                mutable.update { it.copy(teamData = SettingsRead(result)) }
            },
            onFailure = { denied ->
                if (denied) teamSnapshots.clear()
                val failed = mutable.value.teamData.failedRead(denied)
                mutable.update { it.copy(teamData = failed) }
            },
            onForbidden = {
                setAdmin(false)
                onAdminAccessRevoked()
            },
        )
    }

    companion object {
        private const val SNAPSHOT_CAPACITY = 10
        const val DEFAULT_PAGE_SIZE = 20
    }
}
