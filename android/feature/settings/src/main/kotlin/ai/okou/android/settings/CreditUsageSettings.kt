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
    private val scope: CoroutineScope,
    private val service: CreditUsageService,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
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
    private var myReadJob: Job? = null
    private var myPendingRefresh = false
    private var loadMoreJob: Job? = null
    private var teamReadJob: Job? = null
    private var teamPendingRefresh = false
    private var myRevision = 0L
    private var teamRevision = 0L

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
        cancelTeamRead()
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
            cancelReads()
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
            current.copy(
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
        val current = mutable.value
        if (current.selectedTab == tab) return
        cancelReads()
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
                    current.copy(
                        myRange = range,
                        myData = hydratedMyData(range, current.timezone),
                        loadingMore = false,
                        loadMoreFailed = false,
                    )
            }
            CreditUsageTab.Team -> {
                if (current.teamRange == range) return
                cancelTeamRead()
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
        if (!authorized() || !visible || !foreground) return
        val current = mutable.value
        if (
            current.selectedTab != CreditUsageTab.Mine ||
                current.loadingMore ||
                current.loadMoreFailed ||
                myReadJob?.isActive == true ||
                loadMoreJob?.isActive == true
        ) {
            return
        }
        val currentPage = current.myData.value ?: return
        val timezone = current.timezone ?: return
        if (!currentPage.hasMore) return
        val query = CreditUsageQuery(current.myRange, timezone)
        val nextPage = currentPage.pagination.page + 1
        val token = myRevision
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                mutable.update { it.copy(loadingMore = true, loadMoreFailed = false) }
                try {
                    val next =
                        readWithBoundedRetry({
                            authorized() &&
                                myRevision == token &&
                                visible &&
                                foreground &&
                                mutable.value.selectedTab == CreditUsageTab.Mine
                        }) {
                            service.usageRecord(
                                range = query.range,
                                timezone = query.timezone,
                                page = nextPage,
                                pageSize = pageSize,
                            )
                        }
                    currentCoroutineContext().ensureActive()
                    if (
                        !authorized() ||
                            myRevision != token ||
                            mutable.value.selectedTab != CreditUsageTab.Mine
                    ) {
                        return@launch
                    }
                    val latest = mutable.value.myData.value ?: return@launch
                    var hasThreadlessRow = latest.rows.any { it.threadId == null }
                    val seenThreadIds = latest.rows.mapNotNullTo(HashSet()) { it.threadId }
                    val appended =
                        next.rows.filter { row ->
                            val id = row.threadId
                            if (id == null) {
                                if (hasThreadlessRow) false
                                else {
                                    hasThreadlessRow = true
                                    true
                                }
                            } else {
                                seenThreadIds.add(id)
                            }
                        }
                    val mergedRows = latest.rows + appended
                    val hasMore =
                        next.rows.isNotEmpty() &&
                            mergedRows.size < next.pagination.total &&
                            next.pagination.hasMore
                    val merged =
                        CreditUsageRecordPage(
                            period = next.period ?: latest.period,
                            rows = mergedRows,
                            totalCredits = next.totalCredits,
                            pagination = next.pagination,
                            hasMore = hasMore,
                        )
                    mySnapshots.put(query, merged)
                    mutable.update {
                        it.copy(
                            myData = SettingsRead(merged),
                            loadingMore = false,
                            loadMoreFailed = false,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || myRevision != token) return@launch
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    if (error.isAccessDeniedFailure()) {
                        myPendingRefresh = false
                        mySnapshots.clear()
                        mutable.update {
                            it.copy(
                                myData = SettingsRead(value = null, unavailable = true),
                                loadingMore = false,
                                loadMoreFailed = false,
                            )
                        }
                        return@launch
                    }
                    mutable.update { it.copy(loadingMore = false, loadMoreFailed = true) }
                } finally {
                    if (loadMoreJob === currentCoroutineContext()[Job]) {
                        loadMoreJob = null
                        mutable.update {
                            if (it.loadingMore) it.copy(loadingMore = false) else it
                        }
                    }
                }
            }
        loadMoreJob = job
        job.start()
    }

    fun hide() {
        visible = false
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
        if (!authorized() || !visible || !foreground) return
        val current = mutable.value
        val tz = current.timezone ?: return
        when (current.selectedTab) {
            CreditUsageTab.Mine -> {
                if (myReadJob?.isActive == true) {
                    myPendingRefresh = true
                    return
                }
                refreshMyUsage(CreditUsageQuery(current.myRange, tz))
            }
            CreditUsageTab.Team -> {
                if (!isAdmin) return
                if (teamReadJob?.isActive == true) {
                    teamPendingRefresh = true
                    return
                }
                refreshTeamUsage(CreditUsageQuery(current.teamRange, tz))
            }
        }
    }

    fun synchronizeAfterSessionFailure() {
        if (!authorized()) clearUsage()
    }

    fun clearUsage() {
        visible = false
        isAdmin = false
        myPendingRefresh = false
        teamPendingRefresh = false
        myRevision++
        teamRevision++
        myReadJob?.cancel()
        myReadJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        teamReadJob?.cancel()
        teamReadJob = null
        mySnapshots.clear()
        teamSnapshots.clear()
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

    private fun <T> SettingsRead<T>.startingMemoryRead(freshOnStart: Boolean): SettingsRead<T> =
        copy(
            unavailable = false,
            refreshFailure = null,
            refreshing = value != null && !freshOnStart,
            initialReadStartedAt = if (value == null) markContentReadStart(clock) else null,
        )

    private fun cancelReads() {
        cancelMyRead()
        cancelTeamRead()
    }

    private fun cancelMyRead() {
        myPendingRefresh = false
        myRevision++
        myReadJob?.cancel()
        myReadJob = null
        loadMoreJob?.cancel()
        loadMoreJob = null
        mutable.update {
            it.copy(
                myData = it.myData.withoutActiveRead(),
                mySyncPending = false,
                loadingMore = false,
            )
        }
    }

    private fun cancelTeamRead() {
        teamPendingRefresh = false
        teamRevision++
        teamReadJob?.cancel()
        teamReadJob = null
        mutable.update { it.copy(teamData = it.teamData.withoutActiveRead()) }
    }

    private fun refreshActive() {
        val current = mutable.value
        val tz = current.timezone ?: return
        when (current.selectedTab) {
            CreditUsageTab.Mine -> refreshMyUsage(CreditUsageQuery(current.myRange, tz))
            CreditUsageTab.Team -> {
                if (isAdmin) refreshTeamUsage(CreditUsageQuery(current.teamRange, tz))
            }
        }
    }

    private fun refreshMyUsage(query: CreditUsageQuery) {
        if (!authorized() || !visible || !foreground || myReadJob?.isActive == true) return
        myPendingRefresh = false
        loadMoreJob?.cancel()
        loadMoreJob = null
        val token = ++myRevision
        val freshOnStart = mySnapshots.getFresh(query) != null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                mutable.update {
                    it.copy(
                        myData = it.myData.startingMemoryRead(freshOnStart),
                        mySyncPending = true,
                        loadingMore = false,
                        loadMoreFailed = false,
                    )
                }
                try {
                    val result =
                        readWithBoundedRetry({
                            authorized() &&
                                myRevision == token &&
                                visible &&
                                foreground &&
                                mutable.value.selectedTab == CreditUsageTab.Mine
                        }) {
                            service.usageRecord(
                                range = query.range,
                                timezone = query.timezone,
                                page = 1,
                                pageSize = pageSize,
                            )
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || myRevision != token) return@launch
                    mySnapshots.put(query, result)
                    mutable.update {
                        it.copy(
                            myData = SettingsRead(result),
                            mySyncPending = false,
                            loadingMore = false,
                            loadMoreFailed = false,
                        )
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || myRevision != token) return@launch
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) {
                        myPendingRefresh = false
                        mySnapshots.clear()
                    }
                    mutable.update { state ->
                        val cached = state.myData.value.takeUnless { denied }
                        state.copy(
                            myData =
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
                    if (myReadJob === currentCoroutineContext()[Job]) {
                        myReadJob = null
                        mutable.update {
                            val myData = it.myData.withoutActiveRead()
                            if (it.mySyncPending || myData != it.myData) {
                                it.copy(myData = myData, mySyncPending = false)
                            } else it
                        }
                        val rerun =
                            currentCoroutineContext().isActive &&
                                myPendingRefresh &&
                                authorized() &&
                                visible &&
                                foreground &&
                                mutable.value.selectedTab == CreditUsageTab.Mine
                        myPendingRefresh = false
                        if (rerun) {
                            val latest = mutable.value
                            latest.timezone?.let { tz ->
                                refreshMyUsage(CreditUsageQuery(latest.myRange, tz))
                            }
                        }
                    }
                }
            }
        myReadJob = job
        job.start()
    }

    private fun refreshTeamUsage(query: CreditUsageQuery) {
        if (!authorized() || !visible || !foreground || !isAdmin || teamReadJob?.isActive == true) {
            return
        }
        teamPendingRefresh = false
        val token = ++teamRevision
        val freshOnStart = teamSnapshots.getFresh(query) != null
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                mutable.update { it.copy(teamData = it.teamData.startingMemoryRead(freshOnStart)) }
                try {
                    val result =
                        readWithBoundedRetry({
                            authorized() &&
                                teamRevision == token &&
                                visible &&
                                foreground &&
                                isAdmin &&
                                mutable.value.selectedTab == CreditUsageTab.Team
                        }) {
                            service.usageMembers(
                                range = query.range,
                                timezone = query.timezone,
                            )
                        }
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || teamRevision != token || !isAdmin) return@launch
                    teamSnapshots.put(query, result)
                    mutable.update { it.copy(teamData = SettingsRead(result)) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized() || teamRevision != token) return@launch
                    if (error is ApiFailure.Http && error.status == 403) {
                        isAdmin = false
                        teamPendingRefresh = false
                        teamSnapshots.clear()
                        mutable.update(::revertTeamTabToMine)
                        onAdminAccessRevoked()
                        if (visible && foreground) refreshActive()
                        return@launch
                    }
                    onSessionFailure(error)
                    if (!authorized()) return@launch
                    val denied = error.isAccessDeniedFailure()
                    if (denied) {
                        teamPendingRefresh = false
                        teamSnapshots.clear()
                    }
                    mutable.update { state ->
                        val cached = state.teamData.value.takeUnless { denied }
                        state.copy(
                            teamData =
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
                    if (teamReadJob === currentCoroutineContext()[Job]) {
                        teamReadJob = null
                        mutable.update {
                            val teamData = it.teamData.withoutActiveRead()
                            if (teamData != it.teamData) it.copy(teamData = teamData) else it
                        }
                        val rerun =
                            currentCoroutineContext().isActive &&
                                teamPendingRefresh &&
                                authorized() &&
                                visible &&
                                foreground &&
                                isAdmin &&
                                mutable.value.selectedTab == CreditUsageTab.Team
                        teamPendingRefresh = false
                        if (rerun) {
                            val latest = mutable.value
                            latest.timezone?.let { tz ->
                                refreshTeamUsage(CreditUsageQuery(latest.teamRange, tz))
                            }
                        }
                    }
                }
            }
        teamReadJob = job
        job.start()
    }

    companion object {
        private const val SNAPSHOT_CAPACITY = 10
        const val DEFAULT_PAGE_SIZE = 20
    }
}
