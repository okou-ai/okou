package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.SettingsApiFixture
import ai.okou.android.auth.WorkspaceSession
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CreditUsageSettingsTest {
    private suspend fun TestScope.withCreditUsage(
        isAuthorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        onAdminRevoked: () -> Unit = {},
        pageSize: Int = 2,
        interceptRecord:
            (suspend (
                ModelUsageRange,
                String,
                Int,
                suspend () -> CreditUsageRecordPage,
            ) -> CreditUsageRecordPage)? =
            null,
        block: suspend (SettingsApiFixture, CreditUsageSettings, TestTimeSource) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val clock = TestTimeSource()
            val service =
                if (interceptRecord == null) api.service
                else
                    object : WorkspaceSession by api.service {
                        override suspend fun usageRecord(
                            range: ModelUsageRange,
                            timezone: String,
                            page: Int,
                            pageSize: Int,
                        ): CreditUsageRecordPage =
                            interceptRecord(range, timezone, page) {
                                api.service.usageRecord(range, timezone, page, pageSize)
                            }
                    }
            val model =
                CreditUsageSettings(
                    scope = backgroundScope,
                    service = service,
                    authorized = isAuthorized,
                    onSessionFailure = onSessionFailure,
                    onAdminAccessRevoked = onAdminRevoked,
                    clock = clock,
                    pageSize = pageSize,
                )
            block(fixture, model, clock)
        }
    }

    @Test
    fun independentRangesAndTenMinuteCachePerTabAndTimezone() = runTest {
        withCreditUsage(onSessionFailure = {}) { fixture, model, clock ->
            model.show(timezone = "Asia/Shanghai", isAdmin = true)
            val mine = model.state.first { it.myData.value != null }
            assertEquals(CreditUsageTab.Mine, mine.selectedTab)
            assertEquals(ModelUsageRange.Today, mine.myRange)
            assertEquals(ModelUsageRange.BillingPeriod, mine.teamRange)
            assertEquals(
                listOf(Triple("today", "Asia/Shanghai", 1)),
                fixture.creditUsageRecordReads,
            )

            // Switch to Team tab: defaults to BillingPeriod without changing My usage range.
            model.selectTab(CreditUsageTab.Team)
            val team = model.state.first { it.teamData.value != null }
            assertEquals(CreditUsageTab.Team, team.selectedTab)
            assertEquals(ModelUsageRange.BillingPeriod, team.selectedRange)
            assertEquals(
                listOf("billingPeriod" to "Asia/Shanghai"),
                fixture.creditUsageMembersReads,
            )

            // Switching back within 10 minutes keeps cached My usage silently while refreshing.
            model.selectTab(CreditUsageTab.Mine)
            assertNotNull(model.state.value.myData.value)
            assertFalse(model.state.value.myData.refreshing)

            // Expire cache past 10 minutes and fail refresh -> keeps last loaded data + Snackbar
            // receipt.
            clock += 11.minutes
            fixture.creditUsageRecordStatus = 500
            model.hide()
            model.show(timezone = "Asia/Shanghai", isAdmin = true)
            val expired = model.state.first { it.myData.initialFailure }
            assertNull(expired.myData.value)

            // Leaving Settings resets tab and ranges back to defaults.
            model.leaveSettings()
            assertEquals(CreditUsageTab.Mine, model.state.value.selectedTab)
            assertEquals(ModelUsageRange.Today, model.state.value.myRange)
            assertEquals(ModelUsageRange.BillingPeriod, model.state.value.teamRange)
        }
    }

    @Test
    fun loadMoreAppendsDeduplicatedRowsAndFailsPassivelyOnError() = runTest {
        withCreditUsage(onSessionFailure = {}, pageSize = 3) { fixture, model, _ ->
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                when (page) {
                    1 ->
                        """{"period":null,"rows":[{"threadId":"t1","title":"One","credits":10,"tokens":100,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"},{"threadId":"t2","title":"Two","credits":8,"tokens":80,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"},{"threadId":null,"title":"Unavailable thread","credits":5,"tokens":50,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T08:30:00Z"}],"totalCredits":30,"pagination":{"page":1,"pageSize":3,"total":4}}"""
                    else ->
                        """{"period":null,"rows":[{"threadId":"t2","title":"Two","credits":8,"tokens":80,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T09:00:00Z"},{"threadId":null,"title":"Unavailable thread","credits":5,"tokens":50,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T08:30:00Z"},{"threadId":"t3","title":"Three","credits":7,"tokens":70,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T08:00:00Z"}],"totalCredits":30,"pagination":{"page":2,"pageSize":3,"total":4}}"""
                }
            }
            model.show(timezone = "UTC", isAdmin = false)
            val page1 = model.state.first { it.myData.value?.rows?.size == 3 }
            assertTrue(page1.myData.value!!.hasMore)

            model.loadMore()
            val page2 = model.state.first { it.myData.value?.rows?.size == 4 }
            assertEquals(
                listOf("t1", "t2", null, "t3"),
                page2.myData.value!!.rows.map { it.threadId },
            )
            assertFalse(page2.myData.value!!.hasMore)
            assertFalse(page2.loadMoreFailed)

            // Verify passive tail failure when page 2 fails on a fresh range.
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                if (page == 1) {
                    """{"period":null,"rows":[{"threadId":"t1","title":"One","credits":10,"tokens":100,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"}],"totalCredits":20,"pagination":{"page":1,"pageSize":1,"total":2}}"""
                } else {
                    error("unreachable")
                }
            }
            model.selectRange(ModelUsageRange.Last7Days)
            model.state.first {
                it.myData.value?.rows?.size == 1 && it.myRange == ModelUsageRange.Last7Days
            }
            fixture.creditUsageRecordStatus = 400
            model.loadMore()
            val tailFailed = model.state.first { it.loadMoreFailed }
            assertFalse(tailFailed.loadingMore)
            assertEquals(1, tailFailed.myData.value?.rows?.size)
        }
    }

    @Test
    fun rangeChangeDiscardsInFlightLoadMoreResult() = runTest {
        val page2Started = CompletableDeferred<Unit>()
        val releasePage2 = CompletableDeferred<Unit>()
        try {
            withCreditUsage(
                pageSize = 1,
                interceptRecord = { _, _, page, proceed ->
                    if (page == 2) {
                        page2Started.complete(Unit)
                        releasePage2.await()
                    }
                    proceed()
                },
            ) { fixture, model, _ ->
                fixture.creditUsageRecordResponse = { range, _, page, _ ->
                    """{"period":null,"rows":[{"threadId":"$range-$page","title":"Row $range $page","credits":5,"tokens":50,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"}],"totalCredits":10,"pagination":{"page":$page,"pageSize":1,"total":2}}"""
                }
                model.show(timezone = "UTC", isAdmin = false)
                model.state.first { it.myData.value?.rows?.singleOrNull()?.threadId == "today-1" }

                model.loadMore()
                page2Started.await()
                model.selectRange(ModelUsageRange.Yesterday)
                val switched =
                    model.state.first {
                        it.myRange == ModelUsageRange.Yesterday &&
                            it.myData.value?.rows?.singleOrNull()?.threadId == "yesterday-1"
                    }
                releasePage2.complete(Unit)
                runCurrent()
                assertEquals(
                    listOf("yesterday-1"),
                    switched.myData.value!!.rows.map { it.threadId },
                )
            }
        } finally {
            releasePage2.complete(Unit)
        }
    }

    @Test
    fun aBillingRefreshSupersedesPagingAndCoalescesFurtherInvalidations() = runTest {
        val pageHeld = CompletableDeferred<Unit>()
        val refreshHeld = CompletableDeferred<Unit>()
        val releasePage = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        var firstPageReads = 0
        try {
            withCreditUsage(
                pageSize = 1,
                interceptRecord = { _, _, page, proceed ->
                    val result = proceed()
                    if (page == 2) {
                        pageHeld.complete(Unit)
                        withContext(NonCancellable) { releasePage.await() }
                    } else if (++firstPageReads == 2) {
                        refreshHeld.complete(Unit)
                        releaseRefresh.await()
                    }
                    result.copy(totalCredits = firstPageReads.toDouble())
                },
            ) { fixture, model, _ ->
                fixture.creditUsageRecordResponse = { _, _, page, _ ->
                    """{"period":null,"rows":[{"threadId":"t-$page","title":"Row $page","credits":5,"tokens":50,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"}],"totalCredits":10,"pagination":{"page":$page,"pageSize":1,"total":2}}"""
                }
                model.show("UTC", isAdmin = false)
                model.state.first { it.myData.value != null && !it.mySyncPending }
                model.loadMore()
                pageHeld.await()
                model.refreshIfVisible()
                refreshHeld.await()
                repeat(3) { model.refreshIfVisible() }
                releasePage.complete(Unit)
                runCurrent()
                assertTrue(model.state.value.mySyncPending)
                assertFalse(model.state.value.loadingMore)
                assertEquals(1, model.state.value.myData.value?.rows?.size)
                releaseRefresh.complete(Unit)
                val latest =
                    model.state.first { it.myData.value?.totalCredits == 3.0 && !it.mySyncPending }
                assertEquals(listOf("t-1"), latest.myData.value!!.rows.map { it.threadId })
                assertEquals(listOf(1, 2, 1, 1), fixture.creditUsageRecordReads.map { it.third })
            }
        } finally {
            releasePage.complete(Unit)
            releaseRefresh.complete(Unit)
        }
    }

    @Test
    fun teamUsage403RevertsToMyUsageClearsSnapshotsAndNotifiesRevocation() = runTest {
        var revokedCalls = 0
        withCreditUsage(onAdminRevoked = { revokedCalls++ }) { fixture, model, _ ->
            model.show(timezone = "UTC", isAdmin = true)
            model.state.first { it.myData.value != null }

            fixture.creditUsageMembersStatus = 403
            model.selectTab(CreditUsageTab.Team)
            val reverted =
                model.state.first { revokedCalls == 1 && it.selectedTab == CreditUsageTab.Mine }
            assertNull(reverted.teamData.value)
            assertEquals(1, revokedCalls)
            assertNotNull(reverted.myData.value)
        }
    }

    @Test
    fun mySyncPendingTracksSilentCachedRefreshUntilLoadMoreCanProceed() = runTest {
        val secondReadStarted = CompletableDeferred<Unit>()
        val releaseSecondRead = CompletableDeferred<Unit>()
        var page1Calls = 0
        try {
            withCreditUsage(
                pageSize = 1,
                interceptRecord = { _, _, page, proceed ->
                    if (page == 1 && ++page1Calls == 2) {
                        secondReadStarted.complete(Unit)
                        releaseSecondRead.await()
                    }
                    proceed()
                },
            ) { fixture, model, _ ->
                fixture.creditUsageRecordResponse = { _, _, page, _ ->
                    """{"period":null,"rows":[{"threadId":"t-$page","title":"Row $page","credits":5,"tokens":50,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"}],"totalCredits":10,"pagination":{"page":$page,"pageSize":1,"total":2}}"""
                }
                model.show(timezone = "UTC", isAdmin = true)
                model.state.first {
                    it.myData.value?.rows?.size == 1 && !it.mySyncPending
                }

                // Switch away and back within the 10-minute cache window so cached data displays
                // immediately while a silent background refresh runs.
                model.selectTab(CreditUsageTab.Team)
                model.selectTab(CreditUsageTab.Mine)
                secondReadStarted.await()
                assertTrue(model.state.value.mySyncPending)
                assertFalse(model.state.value.myData.refreshing)

                // A scroll-tail loadMore call during refresh is deferred; once mySyncPending clears
                // the next loadMore appends page 2 cleanly.
                model.loadMore()
                assertFalse(model.state.value.loadingMore)
                releaseSecondRead.complete(Unit)
                model.state.first { !it.mySyncPending }
                model.loadMore()
                val loaded = model.state.first { it.myData.value?.rows?.size == 2 }
                assertEquals(listOf("t-1", "t-2"), loaded.myData.value!!.rows.map { it.threadId })
            }
        } finally {
            releaseSecondRead.complete(Unit)
        }
    }

    @Test
    fun teamUsage401ReportsSessionFailureWithoutRevokingAdminOrRefreshingMine() = runTest {
        var authorized = true
        var sessionFailures = 0
        var revokedCalls = 0
        val sessionFailed = CompletableDeferred<Unit>()
        withCreditUsage(
            isAuthorized = { authorized },
            onSessionFailure = {
                sessionFailures++
                authorized = false
                sessionFailed.complete(Unit)
            },
            onAdminRevoked = { revokedCalls++ },
        ) { fixture, model, _ ->
            model.show(timezone = "UTC", isAdmin = true)
            model.state.first { it.myData.value != null }
            val mineReadsBefore = fixture.creditUsageRecordReads.size

            fixture.creditUsageMembersStatus = 401
            model.selectTab(CreditUsageTab.Team)
            sessionFailed.await()
            model.synchronizeAfterSessionFailure()
            runCurrent()

            assertEquals(1, sessionFailures)
            assertEquals(0, revokedCalls)
            assertEquals(mineReadsBefore, fixture.creditUsageRecordReads.size)
            assertNull(model.state.value.teamData.value)
        }
    }

    @Test
    fun loadMore403ClearsLoadedRowsAndSnapshots() = runTest {
        withCreditUsage(onSessionFailure = {}, pageSize = 1) { fixture, model, _ ->
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                """{"period":null,"rows":[{"threadId":"t-$page","title":"Row $page","credits":5,"tokens":50,"breakdown":[],"member":null,"lastActivityAt":"2026-12-13T10:00:00Z"}],"totalCredits":10,"pagination":{"page":$page,"pageSize":1,"total":2}}"""
            }
            model.show(timezone = "UTC", isAdmin = false)
            model.state.first { it.myData.value?.rows?.size == 1 && !it.mySyncPending }

            fixture.creditUsageRecordStatus = 403
            model.loadMore()
            val denied = model.state.first { it.myData.initialFailure }
            assertNull(denied.myData.value)
            assertFalse(denied.loadingMore)
            assertFalse(denied.loadMoreFailed)

            // Reopening within 10 minutes must not restore evicted rows from the memory cache.
            model.hide()
            model.show(timezone = "UTC", isAdmin = false, foreground = false)
            assertNull(model.state.value.myData.value)
        }
    }
}
