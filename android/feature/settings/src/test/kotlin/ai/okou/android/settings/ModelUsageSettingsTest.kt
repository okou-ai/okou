package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.settings.ModelUsageRange as Range
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ModelUsageSettingsTest {
    private fun runUsageTest(
        releases: Array<out CompletableDeferred<Unit>>,
        block: suspend TestScope.(SettingsApiFixture, CanonicalWorkspaceSettingsService) -> Unit,
    ) {
        val fixture = SettingsApiFixture()
        runSettingsApiTest({ fixture.commands.commandResponse(it) }) { api ->
            try {
                block(fixture, api.service)
            } finally {
                releases.forEach { it.complete(Unit) }
                cancelAndJoinFixtureJobs(listOf(backgroundScope.coroutineContext.job))
            }
        }
    }

    private fun withModelUsage(
        vararg releases: CompletableDeferred<Unit>,
        isAuthorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        onSwitchDisabled: () -> Unit = {},
        intercept:
            (suspend (Range, String, suspend () -> ModelUsageSnapshot) -> ModelUsageSnapshot)? =
            null,
        block: suspend TestScope.(SettingsApiFixture, ModelUsageSettings, TestTimeSource) -> Unit,
    ) =
        runUsageTest(releases) { fixture, canonical ->
            val clock = TestTimeSource()
            val service =
                if (intercept == null) canonical
                else
                    object : ModelUsageService {
                        override suspend fun subscriptionTokenUsage(
                            range: Range,
                            timezone: String,
                        ): ModelUsageSnapshot =
                            intercept(range, timezone) {
                                canonical.subscriptionTokenUsage(range, timezone)
                            }
                    }
            val model =
                ModelUsageSettings(
                    backgroundScope,
                    service,
                    isAuthorized,
                    onSessionFailure,
                    onSwitchDisabled,
                    clock = clock,
                )
            block(fixture, model, clock)
        }

    private fun withCreditUsage(
        vararg releases: CompletableDeferred<Unit>,
        isAuthorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        onAdminRevoked: () -> Unit = {},
        pageSize: Int = 2,
        interceptRecord:
            (suspend (
                Range,
                String,
                Int,
                suspend () -> CreditUsageRecordPage,
            ) -> CreditUsageRecordPage)? =
            null,
        block: suspend TestScope.(SettingsApiFixture, CreditUsageSettings, TestTimeSource) -> Unit,
    ) =
        runUsageTest(releases) { fixture, canonical ->
            val clock = TestTimeSource()
            val service =
                if (interceptRecord == null) canonical
                else
                    object : CreditUsageService by canonical {
                        override suspend fun usageRecord(
                            range: Range,
                            timezone: String,
                            page: Int,
                            pageSize: Int,
                        ): CreditUsageRecordPage =
                            interceptRecord(range, timezone, page) {
                                canonical.usageRecord(range, timezone, page, pageSize)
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

    private fun creditRow(
        threadId: String?,
        title: String,
        credits: Int = 5,
        tokens: Int = 50,
        at: String = "2026-12-13T10:00:00Z",
    ): String =
        """{"threadId":${threadId?.let { "\"$it\"" } ?: "null"},"title":"$title","credits":$credits,"tokens":$tokens,"breakdown":[],"member":null,"lastActivityAt":"$at"}"""

    private fun creditPage(
        vararg rows: String,
        page: Int,
        pageSize: Int = 1,
        total: Int = 2,
        totalCredits: Int = 10,
    ): String =
        """{"period":null,"rows":[${rows.joinToString(",")}],"totalCredits":$totalCredits,"pagination":{"page":$page,"pageSize":$pageSize,"total":$total}}"""

    @Test
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() {
        val thirdReadGate = SuspendGate()
        var reads = 0
        withModelUsage(
            thirdReadGate.release,
            onSessionFailure = {},
            intercept = { _, _, proceed ->
                if (++reads == 3) thirdReadGate.hold()
                proceed()
            },
        ) { fixture, model, clock ->
            runCurrent()
            assertEquals(0, fixture.modelUsageReads.size)

            model.show("Asia/Shanghai")
            val loaded = model.state.first { it.data.value != null }
            assertEquals(listOf("today" to "Asia/Shanghai"), fixture.modelUsageReads.toList())

            model.hide()
            fixture.modelUsageStatus = 400
            runStep { model.show("Asia/Shanghai") }
            assertNotNull(model.state.value.data.value)
            assertFalse(model.state.value.data.refreshing)
            model.state.first { it.data.unavailable }
            assertNotNull(model.state.value.data.refreshFailure)

            clock += 11.minutes
            model.setForeground(false)
            assertNull(model.state.value.data.refreshFailure)
            assertEquals(loaded.data.value, model.state.value.data.value)

            model.setForeground(true)
            thirdReadGate.started.await()
            assertTrue(model.state.value.data.refreshing)
            assertNotNull(model.state.value.data.value)
            thirdReadGate.release.complete(Unit)
            model.state.first { it.data.unavailable && !it.data.refreshing }
            assertNotNull(model.state.value.data.value)
            model.dismissRefreshFailure(checkNotNull(model.state.value.data.refreshFailure))
            assertNull(model.state.value.data.refreshFailure)
            assertNotNull(model.state.value.data.value)

            model.hide()
            model.show("Asia/Shanghai")
            assertNull(model.state.value.data.value)
            assertNull(model.state.first { it.data.initialFailure }.data.refreshFailure)
            model.hide()
        }
    }

    @Test
    fun rangeSwitchCancelsStaleInFlightReadAndUsesCachedSnapshot() {
        val todayGate = SuspendGate()
        withModelUsage(
            todayGate.release,
            intercept = { range, _, proceed ->
                if (range == Range.Today) todayGate.hold()
                proceed()
            },
        ) { fixture, model, _ ->
            model.show("America/Los_Angeles")
            todayGate.started.await()

            model.selectRange(Range.Last7Days)
            val sevenDay = model.state.first { it.data.value != null }
            assertEquals(Range.Last7Days, sevenDay.selectedRange)
            assertEquals("Dec 11", sevenDay.data.value!!.buckets.first().label)

            runStep { todayGate.release.complete(Unit) }
            assertEquals(Range.Last7Days, model.state.value.selectedRange)
            assertEquals("Dec 11", model.state.value.data.value!!.buckets.first().label)

            model.setForeground(false)
            model.selectRange(Range.Today)
            assertNull(model.state.value.data.value)
            model.selectRange(Range.Last7Days)
            assertEquals(sevenDay.data.value, model.state.value.data.value)
            assertEquals(listOf("7d" to "America/Los_Angeles"), fixture.modelUsageReads.toList())
        }
    }

    @Test
    fun timezoneChangeRequestsUpdatedTimezoneWithoutReusingOldTimezoneCache() {
        withModelUsage { fixture, model, _ ->
            model.show("Asia/Shanghai")
            val shanghai = model.state.first { it.data.value?.timezone == "Asia/Shanghai" }
            assertEquals("Asia/Shanghai", shanghai.timezone)

            model.setTimezone("America/New_York")
            assertNull(model.state.value.data.value)
            val ny = model.state.first { it.data.value?.timezone == "America/New_York" }
            assertEquals("America/New_York", ny.timezone)
            val expected = listOf("today" to "Asia/Shanghai", "today" to "America/New_York")
            assertEquals(expected, fixture.modelUsageReads.toList())
        }
    }

    @Test
    fun switchDisabledBeforeHideDiscardsLateSuccessAndReopensUncached() {
        val release = CompletableDeferred<Unit>()
        val refreshReady = CompletableDeferred<Unit>()
        var reads = 0
        withModelUsage(
            release,
            onSessionFailure = {},
            intercept = { _, _, proceed ->
                val response = proceed()
                if (++reads == 2) {
                    refreshReady.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                }
                response
            },
        ) { fixture, model, _ ->
            model.show("UTC")
            val cached = model.state.first { it.data.value != null }.data.value
            model.hide()
            model.show("UTC")
            assertEquals(cached, model.state.value.data.value)
            refreshReady.await()

            model.clearUsage()
            assertNull(model.state.value.data.value)
            runStep { release.complete(Unit) }
            assertNull(model.state.value.data.value)
            model.hide()

            fixture.modelUsageStatus = 400
            model.show("UTC")
            assertNull(model.state.value.data.value)
            val failed = model.state.first { it.data.unavailable }
            assertTrue(failed.data.initialFailure)
            assertNull(failed.data.refreshFailure)
        }
    }

    @Test
    fun http404ClearsCacheAndNotifiesSwitchDisabled() {
        var disabledCount = 0
        withModelUsage(onSwitchDisabled = { disabledCount++ }) { fixture, model, _ ->
            model.show("UTC")
            model.state.first { it.data.value != null }

            fixture.modelUsageStatus = 404
            model.selectRange(Range.Yesterday)
            model.state.first { disabledCount == 1 }
            assertEquals(1, disabledCount)
            assertNull(model.state.value.data.value)
            assertEquals(Range.Today, model.state.value.selectedRange)

            model.hide()
            model.show("UTC", foreground = false)
            assertNull(model.state.value.data.value)
        }
    }

    @Test
    fun leaveSettingsResetsSelectedRangeWhilePreservingFreshCache() {
        withModelUsage { _, model, _ ->
            model.show("Asia/Tokyo")
            model.state.first { it.data.value != null }
            model.selectRange(Range.Last7Days)
            model.state.first { it.selectedRange == Range.Last7Days && it.data.value != null }

            model.leaveSettings()
            assertEquals(Range.Today, model.state.value.selectedRange)
            assertNull(model.state.value.data.value)

            model.show("Asia/Tokyo", foreground = false)
            assertEquals(Range.Today, model.state.value.selectedRange)
            assertNotNull(model.state.value.data.value)
        }
    }

    @Test
    fun retiredOwnerCannotPublishLateUsageAndSessionFailureClearsSnapshots() {
        val readGate = SuspendGate()
        var authorized = true
        var reads = 0
        withModelUsage(
            readGate.release,
            isAuthorized = { authorized },
            onSessionFailure = {},
            intercept = { _, _, proceed ->
                val response = proceed()
                if (++reads == 2) withContext(NonCancellable) { readGate.hold() }
                response
            },
        ) { _, model, _ ->
            model.show("UTC")
            model.state.first { it.data.value != null }
            model.refreshIfVisible()
            readGate.started.await()
            authorized = false
            model.synchronizeAfterSessionFailure()
            runStep { readGate.release.complete(Unit) }
            assertNull(model.state.value.data.value)

            authorized = true
            model.show("UTC", foreground = false)
            assertNull(model.state.value.data.value)
        }
    }

    @Test
    fun http403EvictsAllCachedRangeSnapshotsWithoutRefreshFailure() {
        withModelUsage(onSessionFailure = {}) { fixture, model, _ ->
            model.show("UTC")
            model.state.first { it.data.value != null }
            model.selectRange(Range.Last7Days)
            model.state.first { it.selectedRange == Range.Last7Days && it.data.value != null }

            fixture.modelUsageStatus = 403
            model.setForeground(false)
            model.setForeground(true)
            val denied = model.state.first { it.data.unavailable && !it.data.refreshing }
            assertEquals(Range.Last7Days, denied.selectedRange)
            assertNull(denied.data.value)
            assertTrue(denied.data.initialFailure)
            assertNull(denied.data.refreshFailure)

            fixture.modelUsageStatus = 400
            model.selectRange(Range.Today)
            assertNull(model.state.value.data.value)
            val todayFailed = model.state.first { it.data.unavailable && !it.data.refreshing }
            assertNull(todayFailed.data.value)
            assertTrue(todayFailed.data.initialFailure)
            assertNull(todayFailed.data.refreshFailure)
        }
    }

    @Test
    fun pausingCreditUsageClearsRefreshFailureAndKeepsCachedTabs() {
        withCreditUsage(onSessionFailure = {}) { fixture, model, _ ->
            model.show("UTC", isAdmin = true)
            val mine = model.state.first { it.myData.value != null }
            fixture.creditUsageRecordStatus = 400
            model.refreshIfVisible()
            model.state.first { it.myData.refreshFailure != null }
            model.setForeground(false)
            assertNull(model.state.value.myData.refreshFailure)
            assertEquals(mine.myData.value, model.state.value.myData.value)

            fixture.creditUsageRecordStatus = 200
            model.setForeground(true)
            model.selectTab(CreditUsageTab.Team)
            val team = model.state.first { it.teamData.value != null }
            fixture.creditUsageMembersStatus = 400
            model.refreshIfVisible()
            model.state.first { it.teamData.refreshFailure != null }
            model.setForeground(false)
            assertNull(model.state.value.teamData.refreshFailure)
            assertEquals(team.teamData.value, model.state.value.teamData.value)
        }
    }

    @Test
    fun independentRangesAndTenMinuteCachePerTabAndTimezone() {
        withCreditUsage(onSessionFailure = {}) { fixture, model, clock ->
            model.show(timezone = "Asia/Shanghai", isAdmin = true)
            val mine = model.state.first { it.myData.value != null }
            assertEquals(CreditUsageTab.Mine, mine.selectedTab)
            assertEquals(Range.Today, mine.myRange)
            assertEquals(Range.BillingPeriod, mine.teamRange)
            val expected = listOf(Triple("today", "Asia/Shanghai", 1))
            assertEquals(expected, fixture.creditUsageRecordReads)

            // Switch to Team tab: defaults to BillingPeriod without changing My usage range.
            model.selectTab(CreditUsageTab.Team)
            val team = model.state.first { it.teamData.value != null }
            assertEquals(CreditUsageTab.Team, team.selectedTab)
            assertEquals(Range.BillingPeriod, team.selectedRange)
            val expectedList = listOf("billingPeriod" to "Asia/Shanghai")
            assertEquals(expectedList, fixture.creditUsageMembersReads)

            // Switching back within 10 minutes keeps cached My usage silently while refreshing.
            model.selectTab(CreditUsageTab.Mine)
            assertNotNull(model.state.value.myData.value)
            assertFalse(model.state.value.myData.refreshing)

            // Pause reads so only cached snapshots can repopulate either tab.
            model.setForeground(false)
            model.selectRange(Range.Last7Days)
            assertNull(model.state.value.myData.value)
            assertEquals(Range.BillingPeriod, model.state.value.teamRange)
            model.selectTab(CreditUsageTab.Team)
            model.selectRange(Range.Yesterday)
            val selected = model.state.value
            assertEquals(CreditUsageTab.Team, selected.selectedTab)
            assertEquals(Range.Last7Days, selected.myRange)
            assertEquals(Range.Yesterday, selected.teamRange)
            assertNull(selected.teamData.value)

            // Leaving Settings resets both choices, but preserves fresh snapshots.
            model.leaveSettings()
            model.show("Asia/Shanghai", isAdmin = true, foreground = false)
            assertEquals(CreditUsageTab.Mine, model.state.value.selectedTab)
            assertEquals(Range.Today, model.state.value.myRange)
            assertEquals(Range.BillingPeriod, model.state.value.teamRange)
            model.setTimezone("UTC")
            assertAllNull(model.state.value.myData.value, model.state.value.teamData.value)
            clock += 9.minutes
            model.setTimezone("Asia/Shanghai")
            assertEquals(mine.myData.value, model.state.value.myData.value)
            assertEquals(team.teamData.value, model.state.value.teamData.value)

            // Reopening at the ten-minute boundary requires a fresh read.
            clock += 1.minutes
            fixture.creditUsageRecordStatus = 500
            model.hide()
            model.show(timezone = "Asia/Shanghai", isAdmin = true)
            val expired = model.state.first { it.myData.unavailable }
            assertTrue(expired.myData.initialFailure)
            assertNull(expired.teamData.value)
        }
    }

    @Test
    fun loadMoreAppendsDeduplicatedRowsAndFailsPassivelyOnError() {
        withCreditUsage(onSessionFailure = {}, pageSize = 3) { fixture, model, _ ->
            val row1 = creditRow("t1", "One", 10, 100)
            val row2 = creditRow("t2", "Two", 8, 80, "2026-12-13T09:00:00Z")
            val unavailable = creditRow(null, "Unavailable thread", at = "2026-12-13T08:30:00Z")
            val row3 = creditRow("t3", "Three", 7, 70, "2026-12-13T08:00:00Z")
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                if (page == 1)
                    creditPage(
                        row1,
                        row2,
                        unavailable,
                        page = 1,
                        pageSize = 3,
                        total = 4,
                        totalCredits = 30,
                    )
                else
                    creditPage(
                        row2,
                        unavailable,
                        row3,
                        page = 2,
                        pageSize = 3,
                        total = 4,
                        totalCredits = 30,
                    )
            }
            model.show(timezone = "UTC", isAdmin = false)
            val page1 = model.state.first { it.myData.value?.rows?.size == 3 }
            assertTrue(page1.myData.value!!.hasMore)

            model.loadMore()
            val page2 = model.state.first { it.myData.value?.rows?.size == 4 }
            val appended = checkNotNull(page2.myData.value)
            val expected = listOf("t1", "t2", null, "t3")
            assertEquals(expected, appended.rows.map { it.threadId })
            assertFalse(appended.hasMore)
            assertFalse(page2.loadMoreFailed)

            // Verify passive tail failure when page 2 fails on a fresh range.
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                if (page == 1) creditPage(row1, page = 1, totalCredits = 20)
                else error("unreachable")
            }
            model.selectRange(Range.Last7Days)
            model.state.first { it.myData.value?.rows?.size == 1 && it.myRange == Range.Last7Days }
            fixture.creditUsageRecordStatus = 400
            model.loadMore()
            val tailFailed = model.state.first { it.loadMoreFailed }
            assertFalse(tailFailed.loadingMore)
            assertEquals(1, tailFailed.myData.value?.rows?.size)
        }
    }

    @Test
    fun rangeChangeDiscardsInFlightLoadMoreResult() {
        val page2Gate = SuspendGate()
        withCreditUsage(
            page2Gate.release,
            pageSize = 1,
            interceptRecord = { _, _, page, proceed ->
                val result = proceed()
                if (page == 2) withContext(NonCancellable) { page2Gate.hold() }
                result
            },
        ) { fixture, model, _ ->
            fixture.creditUsageRecordResponse = { range, _, page, _ ->
                creditPage(creditRow("$range-$page", "Row $range $page"), page = page)
            }
            model.show(timezone = "UTC", isAdmin = false)
            model.state.first { it.myData.value?.rows?.singleOrNull()?.threadId == "today-1" }

            model.loadMore()
            page2Gate.started.await()
            model.selectRange(Range.Yesterday)
            model.state.first {
                it.myRange == Range.Yesterday &&
                    it.myData.value?.rows?.singleOrNull()?.threadId == "yesterday-1"
            }
            runStep { page2Gate.release.complete(Unit) }
            val current = checkNotNull(model.state.value.myData.value)
            assertEquals(listOf("yesterday-1"), current.rows.map { it.threadId })
        }
    }

    @Test
    fun aBillingRefreshSupersedesPagingAndCoalescesFurtherInvalidations() {
        val pageHeld = CompletableDeferred<Unit>()
        val refreshGate = SuspendGate()
        val releasePage = CompletableDeferred<Unit>()
        var firstPageReads = 0
        withCreditUsage(
            releasePage,
            refreshGate.release,
            pageSize = 1,
            interceptRecord = { _, _, page, proceed ->
                val result = proceed()
                if (page == 3) {
                    pageHeld.complete(Unit)
                    withContext(NonCancellable) { releasePage.await() }
                } else if (page == 1 && ++firstPageReads == 2) {
                    refreshGate.hold()
                }
                result.copy(totalCredits = firstPageReads.toDouble())
            },
        ) { fixture, model, _ ->
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                creditPage(creditRow("t-$page", "Row $page"), page = page, total = 3)
            }
            model.show("UTC", isAdmin = false)
            model.state.first { it.myData.value != null && !it.mySyncPending }
            model.loadMore()
            model.state.first { it.myData.value?.pagination?.page == 2 && !it.loadingMore }
            model.loadMore()
            pageHeld.await()
            model.refreshIfVisible()
            refreshGate.started.await()
            repeat(3) { model.refreshIfVisible() }
            runStep { releasePage.complete(Unit) }
            assertTrue(model.state.value.mySyncPending)
            assertFalse(model.state.value.loadingMore)
            assertEquals(2, model.state.value.myData.value?.rows?.size)
            refreshGate.release.complete(Unit)
            val latest =
                model.state.first { it.myData.value?.totalCredits == 3.0 && !it.mySyncPending }
            assertEquals(listOf("t-1", "t-2"), latest.myData.value!!.rows.map { it.threadId })
            val expected = listOf(1, 2, 3, 1, 2, 1, 2)
            assertEquals(expected, fixture.creditUsageRecordReads.map { it.third })
        }
    }

    @Test
    fun teamUsage403RevertsToMyUsageClearsSnapshotsAndNotifiesRevocation() {
        var revokedCalls = 0
        withCreditUsage(onAdminRevoked = { revokedCalls++ }) { fixture, model, _ ->
            model.show(timezone = "UTC", isAdmin = true)
            model.state.first { it.myData.value != null }
            model.selectTab(CreditUsageTab.Team)
            model.state.first { it.teamData.value != null }
            model.selectTab(CreditUsageTab.Mine)

            fixture.creditUsageMembersStatus = 403
            model.selectTab(CreditUsageTab.Team)
            val reverted =
                model.state.first { revokedCalls == 1 && it.selectedTab == CreditUsageTab.Mine }
            assertNull(reverted.teamData.value)
            assertEquals(1, revokedCalls)
            assertNotNull(reverted.myData.value)

            model.setForeground(false)
            model.setAdmin(true)
            model.selectTab(CreditUsageTab.Team)
            assertEquals(CreditUsageTab.Team, model.state.value.selectedTab)
            assertNull(model.state.value.teamData.value)
        }
    }

    @Test
    fun mySyncPendingTracksSilentCachedRefreshUntilLoadMoreCanProceed() {
        val secondReadGate = SuspendGate()
        var page1Calls = 0
        withCreditUsage(
            secondReadGate.release,
            pageSize = 1,
            interceptRecord = { _, _, page, proceed ->
                if (page == 1 && ++page1Calls == 2) secondReadGate.hold()
                proceed()
            },
        ) { fixture, model, _ ->
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                creditPage(creditRow("t-$page", "Row $page"), page = page)
            }
            model.show(timezone = "UTC", isAdmin = true)
            model.state.first { it.myData.value?.rows?.size == 1 && !it.mySyncPending }

            // Switch away and back within the 10-minute cache window so cached data displays
            // immediately while a silent background refresh runs.
            model.selectTab(CreditUsageTab.Team)
            model.selectTab(CreditUsageTab.Mine)
            secondReadGate.started.await()
            assertTrue(model.state.value.mySyncPending)
            assertFalse(model.state.value.myData.refreshing)

            // A scroll-tail loadMore call during refresh is deferred; once mySyncPending clears
            // the next loadMore appends page 2 cleanly.
            model.loadMore()
            assertFalse(model.state.value.loadingMore)
            secondReadGate.release.complete(Unit)
            model.state.first { !it.mySyncPending }
            model.loadMore()
            val loaded = model.state.first { it.myData.value?.rows?.size == 2 }
            assertEquals(listOf("t-1", "t-2"), loaded.myData.value!!.rows.map { it.threadId })
        }
    }

    @Test
    fun teamUsage401ReportsSessionFailureWithoutRevokingAdminOrRefreshingMine() {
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
            model.selectTab(CreditUsageTab.Team)
            model.state.first { it.teamData.value != null }

            fixture.creditUsageMembersStatus = 401
            model.refreshIfVisible()
            sessionFailed.await()
            runStep { model.synchronizeAfterSessionFailure() }

            assertEquals(1, sessionFailures)
            assertEquals(0, revokedCalls)
            assertEquals(mineReadsBefore, fixture.creditUsageRecordReads.size)
            assertAllNull(model.state.value.myData.value, model.state.value.teamData.value)

            authorized = true
            model.show("UTC", isAdmin = true, foreground = false)
            assertAllNull(model.state.value.myData.value, model.state.value.teamData.value)
        }
    }

    @Test
    fun loadMore403ClearsLoadedRowsAndSnapshots() {
        withCreditUsage(onSessionFailure = {}, pageSize = 1) { fixture, model, _ ->
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                creditPage(creditRow("t-$page", "Row $page"), page = page)
            }
            model.show(timezone = "UTC", isAdmin = false)
            model.state.first { it.myData.value?.rows?.size == 1 && !it.mySyncPending }

            fixture.creditUsageRecordStatus = 403
            model.loadMore()
            val denied = model.state.first { it.myData.initialFailure }
            assertNull(denied.myData.value)
            assertAllFalse(denied.loadingMore, denied.loadMoreFailed)

            // Reopening within 10 minutes must not restore evicted rows from the memory cache.
            model.hide()
            model.show(timezone = "UTC", isAdmin = false, foreground = false)
            assertNull(model.state.value.myData.value)
        }
    }
}
