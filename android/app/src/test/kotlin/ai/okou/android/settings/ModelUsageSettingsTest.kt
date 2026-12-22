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
class ModelUsageSettingsTest {
    private fun withRelease(block: suspend TestScope.(CompletableDeferred<Unit>) -> Unit) =
        runTest {
            val release = CompletableDeferred<Unit>()
            try {
                block(release)
            } finally {
                release.complete(Unit)
            }
        }

    private suspend fun TestScope.withModelUsage(
        isAuthorized: () -> Boolean = { true },
        onSessionFailure: (Exception) -> Unit = { throw it },
        onSwitchDisabled: () -> Unit = {},
        intercept:
            (suspend (
                ModelUsageRange,
                String,
                suspend () -> ModelUsageSnapshot,
            ) -> ModelUsageSnapshot)? =
            null,
        block: suspend (SettingsApiFixture, ModelUsageSettings, TestTimeSource) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            val clock = TestTimeSource()
            val service =
                if (intercept == null) api.service
                else
                    object : WorkspaceSession by api.service {
                        override suspend fun subscriptionTokenUsage(
                            range: ModelUsageRange,
                            timezone: String,
                        ): ModelUsageSnapshot =
                            intercept(range, timezone) {
                                api.service.subscriptionTokenUsage(range, timezone)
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
    }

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
    fun freshReentryIsSilentAndExpiredReentryDiffersFromForegroundRefresh() =
        withRelease { release ->
            val enteredThirdRead = CompletableDeferred<Unit>()
            var reads = 0
            withModelUsage(
                onSessionFailure = {},
                intercept = { _, _, proceed ->
                    if (++reads == 3) {
                        enteredThirdRead.complete(Unit)
                        release.await()
                    }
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
                model.show("Asia/Shanghai")
                runCurrent()
                assertNotNull(model.state.value.data.value)
                assertFalse(model.state.value.data.refreshing)
                model.state.first { it.data.unavailable }
                assertNotNull(model.state.value.data.refreshFailure)

                clock += 11.minutes
                model.setForeground(false)
                assertNull(model.state.value.data.refreshFailure)
                assertEquals(loaded.data.value, model.state.value.data.value)

                model.setForeground(true)
                enteredThirdRead.await()
                assertTrue(model.state.value.data.refreshing)
                assertNotNull(model.state.value.data.value)
                release.complete(Unit)
                model.state.first { it.data.unavailable && !it.data.refreshing }
                assertNotNull(model.state.value.data.value)

                model.hide()
                model.show("Asia/Shanghai")
                assertNull(model.state.value.data.value)
                model.state.first { it.data.initialFailure }
                model.hide()
            }
        }

    @Test
    fun rangeSwitchCancelsStaleInFlightReadAndUsesCachedSnapshot() = withRelease { releaseToday ->
        val enteredToday = CompletableDeferred<Unit>()
        withModelUsage(
            intercept = { range, _, proceed ->
                if (range == ModelUsageRange.Today) {
                    enteredToday.complete(Unit)
                    releaseToday.await()
                }
                proceed()
            },
        ) { fixture, model, _ ->
            model.show("America/Los_Angeles")
            enteredToday.await()

            model.selectRange(ModelUsageRange.Last7Days)
            val sevenDay = model.state.first { it.data.value != null }
            assertEquals(ModelUsageRange.Last7Days, sevenDay.selectedRange)
            assertEquals("Dec 11", sevenDay.data.value!!.buckets.first().label)

            releaseToday.complete(Unit)
            runCurrent()
            assertEquals(ModelUsageRange.Last7Days, model.state.value.selectedRange)
            assertEquals("Dec 11", model.state.value.data.value!!.buckets.first().label)
            assertEquals(
                listOf("7d" to "America/Los_Angeles"),
                fixture.modelUsageReads.toList(),
            )
        }
    }

    @Test
    fun timezoneChangeRequestsUpdatedTimezoneWithoutReusingOldTimezoneCache() = runTest {
        withModelUsage { fixture, model, _ ->
            model.show("Asia/Shanghai")
            val shanghai = model.state.first { it.data.value?.timezone == "Asia/Shanghai" }
            assertEquals("Asia/Shanghai", shanghai.timezone)

            model.setTimezone("America/New_York")
            val ny = model.state.first { it.data.value?.timezone == "America/New_York" }
            assertEquals("America/New_York", ny.timezone)
            assertEquals(
                listOf("today" to "Asia/Shanghai", "today" to "America/New_York"),
                fixture.modelUsageReads.toList(),
            )
        }
    }

    @Test
    fun switchDisabledBeforeHideDiscardsLateSuccessAndReopensUncached() = withRelease { release ->
        val refreshReady = CompletableDeferred<Unit>()
        var reads = 0
        withModelUsage(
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
            release.complete(Unit)
            runCurrent()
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
    fun http404ClearsCacheAndNotifiesSwitchDisabled() = runTest {
        var disabledCount = 0
        withModelUsage(onSwitchDisabled = { disabledCount++ }) { fixture, model, _ ->
            model.show("UTC")
            model.state.first { it.data.value != null }

            fixture.modelUsageStatus = 404
            model.selectRange(ModelUsageRange.Yesterday)
            model.state.first { disabledCount == 1 }
            assertEquals(1, disabledCount)
            assertNull(model.state.value.data.value)
            assertEquals(ModelUsageRange.Today, model.state.value.selectedRange)
        }
    }

    @Test
    fun initialFailureIsUnavailableWhileCachedRefreshFailureRetainsSnapshotAndDismisses() =
        runTest {
            withModelUsage(onSessionFailure = {}) { fixture, model, _ ->
                fixture.modelUsageStatus = 400
                model.show("UTC")
                val failed = model.state.first { it.data.initialFailure }
                assertNull(failed.data.value)
                assertNull(failed.data.refreshFailure)

                fixture.modelUsageStatus = 200
                model.hide()
                model.show("UTC")
                model.state.first { it.data.value != null }

                fixture.modelUsageStatus = 400
                model.setForeground(false)
                model.setForeground(true)
                val cachedFailure = model.state.first { it.data.refreshFailure != null }
                assertNotNull(cachedFailure.data.value)
                val receipt = checkNotNull(cachedFailure.data.refreshFailure)
                model.dismissRefreshFailure(receipt)
                assertNull(model.state.value.data.refreshFailure)
                assertNotNull(model.state.value.data.value)
            }
        }

    @Test
    fun leaveSettingsResetsSelectedRangeWhilePreservingFreshCache() = runTest {
        withModelUsage { _, model, _ ->
            model.show("Asia/Tokyo")
            model.state.first { it.data.value != null }
            model.selectRange(ModelUsageRange.Last7Days)
            model.state.first {
                it.selectedRange == ModelUsageRange.Last7Days && it.data.value != null
            }

            model.leaveSettings()
            assertEquals(ModelUsageRange.Today, model.state.value.selectedRange)
            assertNull(model.state.value.data.value)

            model.show("Asia/Tokyo", foreground = false)
            assertEquals(ModelUsageRange.Today, model.state.value.selectedRange)
            assertNotNull(model.state.value.data.value)
        }
    }

    @Test
    fun retiredOwnerCannotPublishLateUsageAndSessionFailureClearsSnapshots() =
        withRelease { release ->
            var authorized = true
            val entered = CompletableDeferred<Unit>()
            withModelUsage(
                isAuthorized = { authorized },
                onSessionFailure = {},
                intercept = { _, _, proceed ->
                    val response = proceed()
                    entered.complete(Unit)
                    release.await()
                    response
                },
            ) { _, model, _ ->
                model.show("UTC")
                entered.await()
                authorized = false
                model.synchronizeAfterSessionFailure()
                release.complete(Unit)
                runCurrent()
                assertNull(model.state.value.data.value)
            }
        }

    @Test
    fun http403EvictsAllCachedRangeSnapshotsWithoutRefreshFailure() = runTest {
        withModelUsage(onSessionFailure = {}) { fixture, model, _ ->
            model.show("UTC")
            model.state.first { it.data.value != null }
            model.selectRange(ModelUsageRange.Last7Days)
            model.state.first {
                it.selectedRange == ModelUsageRange.Last7Days && it.data.value != null
            }

            fixture.modelUsageStatus = 403
            model.setForeground(false)
            model.setForeground(true)
            val denied = model.state.first { it.data.unavailable && !it.data.refreshing }
            assertEquals(ModelUsageRange.Last7Days, denied.selectedRange)
            assertNull(denied.data.value)
            assertTrue(denied.data.initialFailure)
            assertNull(denied.data.refreshFailure)

            fixture.modelUsageStatus = 400
            model.selectRange(ModelUsageRange.Today)
            assertNull(model.state.value.data.value)
            val todayFailed = model.state.first { it.data.unavailable && !it.data.refreshing }
            assertNull(todayFailed.data.value)
            assertTrue(todayFailed.data.initialFailure)
            assertNull(todayFailed.data.refreshFailure)
        }
    }

    @Test
    fun pausingMyUsageClearsRefreshFailureAndKeepsRows() = runTest {
        withCreditUsage(onSessionFailure = {}) { fixture, model, _ ->
            model.show("UTC", isAdmin = false)
            val loaded = model.state.first { it.myData.value != null }
            fixture.creditUsageRecordStatus = 400
            model.refreshIfVisible()
            model.state.first { it.myData.refreshFailure != null }

            model.setForeground(false)
            assertNull(model.state.value.myData.refreshFailure)
            assertEquals(loaded.myData.value, model.state.value.myData.value)
        }
    }

    @Test
    fun pausingTeamUsageClearsRefreshFailureAndKeepsMembers() = runTest {
        withCreditUsage(onSessionFailure = {}) { fixture, model, _ ->
            model.show("UTC", isAdmin = true)
            model.state.first { it.myData.value != null }
            model.selectTab(CreditUsageTab.Team)
            val loaded = model.state.first { it.teamData.value != null }
            fixture.creditUsageMembersStatus = 400
            model.refreshIfVisible()
            model.state.first { it.teamData.refreshFailure != null }

            model.setForeground(false)
            assertNull(model.state.value.teamData.refreshFailure)
            assertEquals(loaded.teamData.value, model.state.value.teamData.value)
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
            assertEquals(
                listOf("t1", "t2", null, "t3"),
                page2.myData.value!!.rows.map { it.threadId },
            )
            assertFalse(page2.myData.value!!.hasMore)
            assertFalse(page2.loadMoreFailed)

            // Verify passive tail failure when page 2 fails on a fresh range.
            fixture.creditUsageRecordResponse = { _, _, page, _ ->
                if (page == 1) creditPage(row1, page = 1, totalCredits = 20)
                else error("unreachable")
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
    fun rangeChangeDiscardsInFlightLoadMoreResult() = withRelease { releasePage2 ->
        val page2Started = CompletableDeferred<Unit>()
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
                creditPage(creditRow("$range-$page", "Row $range $page"), page = page)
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
            assertEquals(listOf("yesterday-1"), switched.myData.value!!.rows.map { it.threadId })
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
                    creditPage(creditRow("t-$page", "Row $page"), page = page)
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
    fun mySyncPendingTracksSilentCachedRefreshUntilLoadMoreCanProceed() =
        withRelease { releaseSecondRead ->
            val secondReadStarted = CompletableDeferred<Unit>()
            var page1Calls = 0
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
                    creditPage(creditRow("t-$page", "Row $page"), page = page)
                }
                model.show(timezone = "UTC", isAdmin = true)
                model.state.first { it.myData.value?.rows?.size == 1 && !it.mySyncPending }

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
                creditPage(creditRow("t-$page", "Row $page"), page = page)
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
