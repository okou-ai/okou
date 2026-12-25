package ai.okou.android.settings

import ai.okou.android.api.httpError
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class UsageRecords : CreditUsageService {
    var threads = (1..65).toList()
    val requests = mutableListOf<Int>()
    val requestedQueries = mutableListOf<Pair<ModelUsageRange, Int>>()
    var beforeResponse: suspend (Int) -> Unit = {}
    var respond: (suspend (ModelUsageRange, String, Int, Int) -> CreditUsageRecordPage)? = null

    fun reader(scope: CoroutineScope) =
        CreditUsageSettings(
            scope = scope,
            service = this,
            authorized = { true },
            onSessionFailure = { throw it },
            onAdminAccessRevoked = { error("Unexpected admin change") },
            clock = TestTimeSource(),
        )

    override suspend fun usageRecord(
        range: ModelUsageRange,
        timezone: String,
        page: Int,
        pageSize: Int,
    ): CreditUsageRecordPage {
        requests += page
        requestedQueries += range to page
        val custom = respond
        if (custom != null) return custom(range, timezone, page, pageSize)
        val rows =
            threads.drop((page - 1) * pageSize).take(pageSize).map {
                CreditUsageRecordRow(
                    threadId = "thread-$it",
                    title = "Thread $it",
                    credits = 1.0,
                    tokens = 10.0,
                    breakdown = emptyList(),
                    lastActivityAt = "2026-12-13T10:00:00Z",
                )
            }
        val result =
            CreditUsageRecordPage(
                period = null,
                rows = rows,
                totalCredits = threads.size.toDouble(),
                pagination = CreditUsagePagination(page, pageSize, threads.size),
            )
        beforeResponse(page)
        return result
    }

    override suspend fun usageMembers(range: ModelUsageRange, timezone: String): TeamUsageSnapshot =
        error("Unexpected team request")
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class CreditUsageRefreshTest {
    private val records = UsageRecords()

    private fun TestScope.loadThreePages(): CreditUsageSettings {
        val model = records.reader(backgroundScope)
        model.show("UTC", isAdmin = false)
        runCurrent()
        repeat(2) {
            model.loadMore()
            runCurrent()
        }
        assertEquals(listOf(1, 2, 3), records.requests)
        assertEquals(60, model.state.value.myData.value!!.rows.size)
        records.requests.clear()
        return model
    }

    @Test
    fun invalidationsDuringRefreshQueueOneMorePassOverTheCommittedRange() = runTest {
        val model = loadThreePages()
        val confirmed = model.state.value.myData.value
        val release = CompletableDeferred<Unit>()
        records.threads = (0..65).toList()
        records.beforeResponse = { if (it == 2) release.await() }

        model.refreshIfVisible()
        runCurrent()
        repeat(3) { model.refreshIfVisible() }
        model.loadMore()
        assertEquals(listOf(1, 2), records.requests)
        assertEquals(confirmed, model.state.value.myData.value)
        assertTrue(model.state.value.mySyncPending)

        release.complete(Unit)
        runCurrent()
        assertEquals(listOf(1, 2, 3, 1, 2, 3), records.requests)
        val updated = model.state.value.myData.value!!
        assertEquals((0..59).map { "thread-$it" }, updated.rows.map { it.threadId })
        assertFalse(model.state.value.mySyncPending)

        records.requests.clear()
        model.setForeground(false)
        model.refreshIfVisible()
        runCurrent()
        assertTrue(records.requests.isEmpty())
        model.setForeground(true)
        runCurrent()
        assertEquals(listOf(1, 2, 3), records.requests)
        assertEquals(updated, model.state.value.myData.value)
    }

    @Test
    fun failedSecondPagePreservesTheRangeAndCacheUntilAShorterRefreshCompletes() = runTest {
        val model = loadThreePages()
        val confirmed = model.state.value.myData.value
        records.threads = (0..24).toList()
        records.beforeResponse = { if (it == 2) throw httpError(503, retryAfter = 0) }
        model.refreshIfVisible()
        runCurrent()
        assertEquals(listOf(1, 2, 1, 2, 1, 2), records.requests)
        assertEquals(confirmed, model.state.value.myData.value)
        assertNotNull(model.state.value.activeRefreshFailure)

        model.leaveSettings()
        model.show("UTC", isAdmin = false, foreground = false)
        assertEquals(confirmed, model.state.value.myData.value)
        records.beforeResponse = {}
        records.requests.clear()
        model.setForeground(true)
        runCurrent()
        model.loadMore()
        runCurrent()
        assertEquals(listOf(1, 2), records.requests)
        val shorter = model.state.value.myData.value!!
        assertEquals((0..24).map { "thread-$it" }, shorter.rows.map { it.threadId })
        assertEquals(25, shorter.pagination.total)
        assertFalse(shorter.hasMore)
        assertNull(model.state.value.activeRefreshFailure)
    }

    @Test
    fun retiredRefreshCannotContinueOrOverwriteAnotherQuery() = runTest {
        val model = loadThreePages()
        val confirmed = model.state.value.myData.value
        val release = CompletableDeferred<Unit>()
        records.threads = (0..65).toList()
        records.beforeResponse = { if (it == 2) withContext(NonCancellable) { release.await() } }
        try {
            model.refreshIfVisible()
            runCurrent()
            assertEquals(listOf(1, 2), records.requests)
            model.selectRange(ModelUsageRange.Yesterday)
            runCurrent()
        } finally {
            release.complete(Unit)
        }
        runCurrent()
        assertEquals(listOf(1, 2, 1), records.requests)
        assertEquals(20, model.state.value.myData.value!!.rows.size)
        model.setForeground(false)
        model.selectRange(ModelUsageRange.Today)
        assertEquals(confirmed, model.state.value.myData.value)
    }

    @Test
    fun leavingDuringRefreshDiscardsLatePagesAndQueuedInvalidations() = runTest {
        val model = loadThreePages()
        val release = CompletableDeferred<Unit>()
        records.threads = (0..65).toList()
        records.beforeResponse = { if (it == 2) withContext(NonCancellable) { release.await() } }
        try {
            model.refreshIfVisible()
            runCurrent()
            model.refreshIfVisible()
            model.leaveSettings()
        } finally {
            release.complete(Unit)
        }
        runCurrent()
        assertNull(model.state.value.myData.value)
        assertEquals(listOf(1, 2), records.requests)
        model.show("UTC", isAdmin = false, foreground = false)
        assertEquals("thread-1", model.state.value.myData.value!!.rows.first().threadId)
    }

    @Test
    fun denialOnTheSecondPageClearsTheWholeRangeAndItsCache() = runTest {
        val model = loadThreePages()
        records.beforeResponse = { if (it == 2) throw httpError(403) }
        model.refreshIfVisible()
        runCurrent()
        assertEquals(listOf(1, 2), records.requests)
        assertTrue(model.state.value.myData.initialFailure)
        assertNull(model.state.value.activeRefreshFailure)
        model.hide()
        model.show("UTC", isAdmin = false, foreground = false)
        assertNull(model.state.value.myData.value)
    }

    private fun pageOf(
        period: ModelUsagePeriod?,
        ids: List<String>,
        page: Int,
        pageSize: Int = CreditUsageSettings.DEFAULT_PAGE_SIZE,
        creditsPerRow: Double = 1.0,
    ): CreditUsageRecordPage {
        val rows =
            ids.drop((page - 1) * pageSize).take(pageSize).map { id ->
                CreditUsageRecordRow(
                    threadId = id,
                    title = "Thread $id",
                    credits = creditsPerRow,
                    tokens = 10.0,
                    breakdown = emptyList(),
                    lastActivityAt = period?.start ?: "2026-12-24T10:00:00Z",
                )
            }
        return CreditUsageRecordPage(
            period = period,
            rows = rows,
            totalCredits = ids.size * creditsPerRow,
            pagination = CreditUsagePagination(page, pageSize, ids.size),
        )
    }

    private fun restoreCachedMyPage(model: CreditUsageSettings): CreditUsageRecordPage? {
        model.hide()
        model.show("UTC", isAdmin = false, foreground = false)
        return model.state.value.myData.value
    }

    @Test
    fun todayAppendAllowsSameDayEndAdvanceAndRecoversToEmptyNewDayAcrossMidnight() = runTest {
        val dec24Ids = (1..21).map { "dec24-$it" }
        val dec24Early = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:57.000Z")
        val dec24Later = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:59.000Z")
        val dec25Empty = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:01.000Z")

        val sameDayRecords = UsageRecords()
        var currentPeriod = dec24Early
        sameDayRecords.respond = { _, _, page, pageSize ->
            pageOf(currentPeriod, dec24Ids, page, pageSize)
        }
        val control = sameDayRecords.reader(backgroundScope)
        control.show("UTC", isAdmin = false)
        runCurrent()
        currentPeriod = dec24Later
        control.loadMore()
        runCurrent()

        assertEquals(listOf(1, 2), sameDayRecords.requests)
        val controlPage = control.state.value.myData.value!!
        assertEquals(dec24Later, controlPage.period)
        assertEquals(dec24Ids, controlPage.rows.map { it.threadId })
        assertEquals(21.0, controlPage.totalCredits, 0.0)
        assertEquals(21, controlPage.pagination.total)
        assertFalse(controlPage.hasMore)

        val rolloverRecords = UsageRecords()
        var rolledOver = false
        rolloverRecords.respond = { _, _, page, pageSize ->
            if (rolledOver) {
                pageOf(dec25Empty, emptyList(), page, pageSize)
            } else {
                pageOf(dec24Early, dec24Ids, page, pageSize)
            }
        }
        val model = rolloverRecords.reader(backgroundScope)
        model.show("UTC", isAdmin = false)
        runCurrent()
        assertEquals(listOf(1), rolloverRecords.requests)
        rolloverRecords.requests.clear()

        rolledOver = true
        model.loadMore()
        runCurrent()

        assertEquals(listOf(2, 1), rolloverRecords.requests)
        val recovered = model.state.value.myData.value!!
        assertEquals(dec25Empty, recovered.period)
        assertTrue(recovered.rows.isEmpty())
        assertEquals(0.0, recovered.totalCredits, 0.0)
        assertEquals(1, recovered.pagination.page)
        assertEquals(0, recovered.pagination.total)
        assertFalse(recovered.hasMore)
        assertEquals(recovered, restoreCachedMyPage(model))
    }

    @Test
    fun todayAppendAcrossMidnightRecoversFromPopulatedNewDayAndContinuesPaging() = runTest {
        val dec24Ids = (1..25).map { "dec24-$it" }
        val dec25Ids = (1..25).map { "dec25-$it" }
        val dec24 = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:58.000Z")
        val dec25First = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:02.000Z")
        val dec25Second = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:05.000Z")

        var period = dec24
        var ids = dec24Ids
        var creditsPerRow = 1.0
        records.respond = { _, _, page, pageSize ->
            pageOf(period, ids, page, pageSize, creditsPerRow)
        }
        val model = records.reader(backgroundScope)
        model.show("UTC", isAdmin = false)
        runCurrent()
        assertEquals(listOf(1), records.requests)
        records.requests.clear()

        period = dec25First
        ids = dec25Ids
        creditsPerRow = 2.0
        model.loadMore()
        runCurrent()

        assertEquals(listOf(2, 1), records.requests)
        val recovered = model.state.value.myData.value!!
        assertEquals(dec25First, recovered.period)
        assertEquals(dec25Ids.take(20), recovered.rows.map { it.threadId })
        assertEquals(50.0, recovered.totalCredits, 0.0)
        assertEquals(1, recovered.pagination.page)
        assertEquals(25, recovered.pagination.total)
        assertTrue(recovered.hasMore)
        assertEquals(recovered, restoreCachedMyPage(model))

        records.requests.clear()
        model.setForeground(true)
        runCurrent()
        assertEquals(listOf(1), records.requests)
        records.requests.clear()

        period = dec25Second
        model.loadMore()
        runCurrent()
        assertEquals(listOf(2), records.requests)
        val secondPage = model.state.value.myData.value!!
        assertEquals(dec25Second, secondPage.period)
        assertEquals(dec25Ids, secondPage.rows.map { it.threadId })
        assertEquals(50.0, secondPage.totalCredits, 0.0)
        assertEquals(2, secondPage.pagination.page)
        assertEquals(25, secondPage.pagination.total)
        assertFalse(secondPage.hasMore)
        assertEquals(secondPage, restoreCachedMyPage(model))
    }

    @Test
    fun todayMultiPageRefreshAcrossMidnightRecoversWithoutMixingRowsOrOverfetching() = runTest {
        val dec24Ids = (1..45).map { "dec24-$it" }
        val dec25Ids = (1..45).map { "dec25-$it" }
        val dec24 = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:58.000Z")
        val dec25 = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:02.000Z")

        // Mid-refresh rollover to an empty new day.
        run {
            val fixture = UsageRecords()
            var call = 0
            fixture.respond = { _, _, page, pageSize ->
                call += 1
                if (call <= 3) {
                    pageOf(dec24, dec24Ids, page, pageSize)
                } else {
                    pageOf(dec25, emptyList(), page, pageSize)
                }
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            model.loadMore()
            runCurrent()
            assertEquals(listOf(1, 2), fixture.requests)
            fixture.requests.clear()

            model.refreshIfVisible()
            runCurrent()

            assertEquals(listOf(1, 2, 1), fixture.requests)
            val recovered = model.state.value.myData.value!!
            assertEquals(dec25, recovered.period)
            assertTrue(recovered.rows.isEmpty())
            assertEquals(0.0, recovered.totalCredits, 0.0)
            assertEquals(1, recovered.pagination.page)
            assertEquals(0, recovered.pagination.total)
            assertFalse(recovered.hasMore)
            assertEquals(recovered, restoreCachedMyPage(model))
        }

        // Mid-refresh rollover to a populated new day.
        run {
            val fixture = UsageRecords()
            var call = 0
            fixture.respond = { _, _, page, pageSize ->
                call += 1
                if (call <= 3) {
                    pageOf(dec24, dec24Ids, page, pageSize)
                } else {
                    pageOf(dec25, dec25Ids, page, pageSize, creditsPerRow = 2.0)
                }
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            model.loadMore()
            runCurrent()
            fixture.requests.clear()

            model.refreshIfVisible()
            runCurrent()

            assertEquals(listOf(1, 2, 1), fixture.requests)
            val recovered = model.state.value.myData.value!!
            assertEquals(dec25, recovered.period)
            assertEquals(dec25Ids.take(20), recovered.rows.map { it.threadId })
            assertEquals(90.0, recovered.totalCredits, 0.0)
            assertEquals(1, recovered.pagination.page)
            assertEquals(45, recovered.pagination.total)
            assertTrue(recovered.hasMore)
            assertEquals(recovered, restoreCachedMyPage(model))
        }

        // Rollover already happened before refresh page 1: stop at page 1 in a single request.
        run {
            val fixture = UsageRecords()
            var rolledOver = false
            fixture.respond = { _, _, page, pageSize ->
                if (rolledOver) {
                    pageOf(dec25, dec25Ids, page, pageSize, creditsPerRow = 2.0)
                } else {
                    pageOf(dec24, dec24Ids, page, pageSize)
                }
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            model.loadMore()
            runCurrent()
            fixture.requests.clear()

            rolledOver = true
            model.refreshIfVisible()
            runCurrent()

            assertEquals(listOf(1), fixture.requests)
            val recovered = model.state.value.myData.value!!
            assertEquals(dec25, recovered.period)
            assertEquals(dec25Ids.take(20), recovered.rows.map { it.threadId })
            assertEquals(90.0, recovered.totalCredits, 0.0)
            assertEquals(1, recovered.pagination.page)
            assertEquals(45, recovered.pagination.total)
            assertTrue(recovered.hasMore)
            assertEquals(recovered, restoreCachedMyPage(model))
        }
    }

    @Test
    fun yesterdayAppendAndMultiPageRefreshRecoverAcrossMidnightRollover() = runTest {
        val dec23Ids = (1..45).map { "dec23-$it" }
        val dec24Ids = (1..45).map { "dec24-$it" }
        val dec23Period = ModelUsagePeriod("2026-12-23T00:00:00.000Z", "2026-12-24T00:00:00.000Z")
        val dec24Period = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-25T00:00:00.000Z")
        val dec25Period = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-26T00:00:00.000Z")

        var period = dec23Period
        var ids = dec23Ids
        var creditsPerRow = 1.0
        var flipRefreshToEmpty = false
        records.respond = { _, _, page, pageSize ->
            if (flipRefreshToEmpty && page == 2) {
                period = dec25Period
                ids = emptyList()
                creditsPerRow = 1.0
            }
            pageOf(period, ids, page, pageSize, creditsPerRow)
        }
        val model = records.reader(backgroundScope)
        model.show("UTC", isAdmin = false)
        runCurrent()
        model.selectRange(ModelUsageRange.Yesterday)
        runCurrent()
        records.requests.clear()

        model.loadMore()
        runCurrent()
        assertEquals(listOf(2), records.requests)
        assertEquals(dec23Ids.take(40), model.state.value.myData.value!!.rows.map { it.threadId })
        records.requests.clear()

        period = dec24Period
        ids = dec24Ids
        creditsPerRow = 2.0
        model.loadMore()
        runCurrent()

        assertEquals(listOf(3, 1), records.requests)
        val afterAppend = model.state.value.myData.value!!
        assertEquals(dec24Period, afterAppend.period)
        assertEquals(dec24Ids.take(20), afterAppend.rows.map { it.threadId })
        assertEquals(90.0, afterAppend.totalCredits, 0.0)
        assertEquals(1, afterAppend.pagination.page)
        assertTrue(afterAppend.hasMore)
        assertEquals(afterAppend, restoreCachedMyPage(model))

        model.setForeground(true)
        runCurrent()
        model.loadMore()
        runCurrent()
        records.requests.clear()

        flipRefreshToEmpty = true
        model.refreshIfVisible()
        runCurrent()

        assertEquals(listOf(1, 2, 1), records.requests)
        val afterRefresh = model.state.value.myData.value!!
        assertEquals(dec25Period, afterRefresh.period)
        assertTrue(afterRefresh.rows.isEmpty())
        assertEquals(0.0, afterRefresh.totalCredits, 0.0)
        assertEquals(1, afterRefresh.pagination.page)
        assertEquals(0, afterRefresh.pagination.total)
        assertFalse(afterRefresh.hasMore)
        assertEquals(afterRefresh, restoreCachedMyPage(model))
    }

    @Test
    fun billingPeriodRenewalAndAbsenceRecoverWithoutRetainingOldRowsOrStalePeriod() = runTest {
        val novIds = (1..45).map { "nov-$it" }
        val decIds = (1..45).map { "dec-$it" }
        val janIds = (1..25).map { "jan-$it" }
        val nov = ModelUsagePeriod("2026-11-01T00:00:00.000Z", "2026-12-01T00:00:00.000Z")
        val dec = ModelUsagePeriod("2026-12-01T00:00:00.000Z", "2027-01-01T00:00:00.000Z")
        val jan = ModelUsagePeriod("2027-01-01T00:00:00.000Z", "2027-02-01T00:00:00.000Z")

        var period: ModelUsagePeriod? = nov
        var ids = novIds
        var creditsPerRow = 1.0
        var dropPeriodOnPage2 = false
        records.respond = { _, _, page, pageSize ->
            if (dropPeriodOnPage2 && page == 2) {
                period = null
                ids = emptyList()
                creditsPerRow = 1.0
            }
            pageOf(period, ids, page, pageSize, creditsPerRow)
        }
        val model = records.reader(backgroundScope)
        model.show("UTC", isAdmin = false)
        runCurrent()
        model.selectRange(ModelUsageRange.BillingPeriod)
        runCurrent()
        records.requests.clear()

        // Append across billing period renewal.
        period = dec
        ids = decIds
        creditsPerRow = 2.0
        model.loadMore()
        runCurrent()

        assertEquals(listOf(2, 1), records.requests)
        val renewed = model.state.value.myData.value!!
        assertEquals(dec, renewed.period)
        assertEquals(decIds.take(20), renewed.rows.map { it.threadId })
        assertEquals(90.0, renewed.totalCredits, 0.0)
        assertEquals(1, renewed.pagination.page)
        assertEquals(45, renewed.pagination.total)
        assertTrue(renewed.hasMore)
        assertEquals(renewed, restoreCachedMyPage(model))

        // Multi-page refresh across billing period disappearance (period = null).
        model.setForeground(true)
        runCurrent()
        model.loadMore()
        runCurrent()
        assertEquals(40, model.state.value.myData.value!!.rows.size)
        records.requests.clear()

        dropPeriodOnPage2 = true
        model.refreshIfVisible()
        runCurrent()

        assertEquals(listOf(1, 2, 1), records.requests)
        val absentAfterRefresh = model.state.value.myData.value!!
        assertNull(absentAfterRefresh.period)
        assertTrue(absentAfterRefresh.rows.isEmpty())
        assertEquals(0.0, absentAfterRefresh.totalCredits, 0.0)
        assertEquals(1, absentAfterRefresh.pagination.page)
        assertEquals(0, absentAfterRefresh.pagination.total)
        assertFalse(absentAfterRefresh.hasMore)
        assertEquals(absentAfterRefresh, restoreCachedMyPage(model))

        // Append directly across billing period disappearance (period = null).
        dropPeriodOnPage2 = false
        period = jan
        ids = janIds
        creditsPerRow = 3.0
        model.setForeground(true)
        runCurrent()
        assertEquals(jan, model.state.value.myData.value!!.period)
        records.requests.clear()

        period = null
        ids = emptyList()
        creditsPerRow = 1.0
        model.loadMore()
        runCurrent()

        assertEquals(listOf(2, 1), records.requests)
        val absentAfterAppend = model.state.value.myData.value!!
        assertNull(absentAfterAppend.period)
        assertTrue(absentAfterAppend.rows.isEmpty())
        assertEquals(0.0, absentAfterAppend.totalCredits, 0.0)
        assertEquals(1, absentAfterAppend.pagination.page)
        assertEquals(0, absentAfterAppend.pagination.total)
        assertFalse(absentAfterAppend.hasMore)
        assertEquals(absentAfterAppend, restoreCachedMyPage(model))
    }

    @Test
    fun rollingRangesContinuePagingAndMultiPageRefreshWhilePeriodWindowAdvances() = runTest {
        for (range in listOf(ModelUsageRange.Last24Hours, ModelUsageRange.Last7Days)) {
            val fixture = UsageRecords()
            var ids = (1..45).map { "roll-$it" }
            var tick = 0
            val periods = mutableListOf<ModelUsagePeriod>()
            fixture.respond = { _, _, page, pageSize ->
                tick += 1
                val p =
                    ModelUsagePeriod(
                        start = "2026-12-24T00:00:${tick.toString().padStart(2, '0')}.000Z",
                        end = "2026-12-25T00:00:${tick.toString().padStart(2, '0')}.000Z",
                    )
                periods += p
                pageOf(p, ids, page, pageSize)
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            model.selectRange(range)
            runCurrent()
            fixture.requests.clear()

            model.loadMore()
            runCurrent()

            assertEquals(listOf(2), fixture.requests)
            val paged = model.state.value.myData.value!!
            assertEquals(periods.last(), paged.period)
            assertEquals(ids.take(40), paged.rows.map { it.threadId })
            assertEquals(45.0, paged.totalCredits, 0.0)
            assertEquals(2, paged.pagination.page)
            assertTrue(paged.hasMore)

            fixture.requests.clear()
            ids = (0..45).map { "roll-$it" }
            model.refreshIfVisible()
            runCurrent()

            assertEquals(listOf(1, 2), fixture.requests)
            val refreshed = model.state.value.myData.value!!
            assertEquals(periods.last(), refreshed.period)
            assertEquals(ids.take(40), refreshed.rows.map { it.threadId })
            assertEquals(46.0, refreshed.totalCredits, 0.0)
            assertEquals(2, refreshed.pagination.page)
            assertTrue(refreshed.hasMore)
            assertEquals(refreshed, restoreCachedMyPage(model))
        }
    }

    @Test
    fun rolloverRecoveryPreservesTransientFailureEvictsOnDenialAndStopsOnRangeChange() = runTest {
        val dec24Ids = (1..25).map { "dec24-$it" }
        val dec25Ids = (1..25).map { "dec25-$it" }
        val dec24 = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:58.000Z")
        val dec25 = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:02.000Z")

        // Transient failure during recovery page 1 keeps prior consistent rows and cache intact.
        run {
            val fixture = UsageRecords()
            var rolledOver = false
            fixture.respond = { _, _, page, pageSize ->
                when {
                    !rolledOver -> pageOf(dec24, dec24Ids, page, pageSize)
                    page == 1 -> throw httpError(503, retryAfter = 0)
                    else -> pageOf(dec25, emptyList(), page, pageSize)
                }
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            val confirmed = model.state.value.myData.value!!
            fixture.requests.clear()

            rolledOver = true
            model.loadMore()
            runCurrent()

            assertEquals(listOf(2, 1, 2, 1, 2, 1), fixture.requests)
            assertEquals(confirmed, model.state.value.myData.value)
            assertTrue(model.state.value.loadMoreFailed)
            assertEquals(confirmed, restoreCachedMyPage(model))
        }

        // 403 during recovery page 1 clears state and cache without retry.
        run {
            val fixture = UsageRecords()
            var rolledOver = false
            fixture.respond = { _, _, page, pageSize ->
                when {
                    !rolledOver -> pageOf(dec24, dec24Ids, page, pageSize)
                    page == 1 -> throw httpError(403)
                    else -> pageOf(dec25, dec25Ids, page, pageSize)
                }
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            fixture.requests.clear()

            rolledOver = true
            model.loadMore()
            runCurrent()

            assertEquals(listOf(2, 1), fixture.requests)
            assertNull(model.state.value.myData.value)
            assertTrue(model.state.value.myData.initialFailure)
            assertNull(restoreCachedMyPage(model))
        }

        // Range change while rollover page 2 is held cancels before recovery page 1.
        run {
            val fixture = UsageRecords()
            val release = CompletableDeferred<Unit>()
            val yesterday = ModelUsagePeriod("2026-12-23T00:00:00.000Z", "2026-12-24T00:00:00.000Z")
            val yesterdayIds = (1..5).map { "yday-$it" }
            var rolledOver = false
            fixture.respond = { range, _, page, pageSize ->
                when {
                    range == ModelUsageRange.Yesterday ->
                        pageOf(yesterday, yesterdayIds, page, pageSize)
                    rolledOver && page == 2 -> {
                        withContext(NonCancellable) { release.await() }
                        pageOf(dec25, dec25Ids, page, pageSize)
                    }
                    else -> pageOf(dec24, dec24Ids, page, pageSize)
                }
            }
            val model = fixture.reader(backgroundScope)
            model.show("UTC", isAdmin = false)
            runCurrent()
            val confirmedToday = model.state.value.myData.value!!
            fixture.requestedQueries.clear()

            rolledOver = true
            try {
                model.loadMore()
                runCurrent()
                assertEquals(listOf(ModelUsageRange.Today to 2), fixture.requestedQueries)
                model.selectRange(ModelUsageRange.Yesterday)
                runCurrent()
            } finally {
                release.complete(Unit)
            }
            runCurrent()

            assertEquals(
                listOf(ModelUsageRange.Today to 2, ModelUsageRange.Yesterday to 1),
                fixture.requestedQueries,
            )
            assertEquals(yesterdayIds, model.state.value.myData.value!!.rows.map { it.threadId })
            model.setForeground(false)
            model.selectRange(ModelUsageRange.Today)
            assertEquals(confirmedToday, model.state.value.myData.value)
        }
    }
}
