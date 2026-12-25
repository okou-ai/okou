package ai.okou.android.settings

import ai.okou.android.api.httpError
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

private fun pageOf(
    period: ModelUsagePeriod?,
    ids: List<String>,
    page: Int,
    pageSize: Int,
    creditsPerRow: Double = 1.0,
    idPrefix: String = "",
    timestamp: String = period?.start ?: "2026-12-24T10:00:00Z",
): CreditUsageRecordPage {
    val rows =
        ids.drop((page - 1) * pageSize).take(pageSize).map { id ->
            CreditUsageRecordRow(
                threadId = idPrefix + id,
                title = "Thread $id",
                credits = creditsPerRow,
                tokens = 10.0,
                breakdown = emptyList(),
                lastActivityAt = timestamp,
            )
        }
    return CreditUsageRecordPage(
        period = period,
        rows = rows,
        totalCredits = ids.size * creditsPerRow,
        pagination = CreditUsagePagination(page, pageSize, ids.size),
    )
}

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
        val result =
            pageOf(
                null,
                threads.map { it.toString() },
                page,
                pageSize,
                idPrefix = "thread-",
                timestamp = "2026-12-13T10:00:00Z",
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

    private fun TestScope.showUsage(source: UsageRecords): CreditUsageSettings {
        val model = source.reader(backgroundScope)
        model.show("UTC", isAdmin = false)
        runCurrent()
        return model
    }

    private fun TestScope.loadNextPage(model: CreditUsageSettings) {
        model.loadMore()
        runCurrent()
    }

    private fun TestScope.refreshUsage(model: CreditUsageSettings) {
        model.refreshIfVisible()
        runCurrent()
    }

    private fun TestScope.loadThreePages(): CreditUsageSettings {
        val model = showUsage(records)
        repeat(2) {
            loadNextPage(model)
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

        refreshUsage(model)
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
        refreshUsage(model)
        assertTrue(records.requests.isEmpty())
        resume(model)
        assertEquals(listOf(1, 2, 3), records.requests)
        assertEquals(updated, model.state.value.myData.value)
    }

    @Test
    fun failedSecondPagePreservesTheRangeAndCacheUntilAShorterRefreshCompletes() = runTest {
        val model = loadThreePages()
        val confirmed = model.state.value.myData.value
        records.threads = (0..24).toList()
        records.beforeResponse = { if (it == 2) throw httpError(503, retryAfter = 0) }
        refreshUsage(model)
        assertEquals(listOf(1, 2, 1, 2, 1, 2), records.requests)
        assertEquals(confirmed, model.state.value.myData.value)
        assertNotNull(model.state.value.activeRefreshFailure)

        model.leaveSettings()
        model.show("UTC", isAdmin = false, foreground = false)
        assertEquals(confirmed, model.state.value.myData.value)
        records.beforeResponse = {}
        records.requests.clear()
        resume(model)
        loadNextPage(model)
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
            refreshUsage(model)
            assertEquals(listOf(1, 2), records.requests)
            choose(model, ModelUsageRange.Yesterday)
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
            refreshUsage(model)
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
        refreshUsage(model)
        assertEquals(listOf(1, 2), records.requests)
        assertTrue(model.state.value.myData.initialFailure)
        assertNull(model.state.value.activeRefreshFailure)
        model.hide()
        model.show("UTC", isAdmin = false, foreground = false)
        assertNull(model.state.value.myData.value)
    }

    private fun UsageRecords.serve(
        period: ModelUsagePeriod?,
        ids: List<String>,
        creditsPerRow: Double = 1.0,
    ) {
        respond = { _, _, page, size -> pageOf(period, ids, page, size, creditsPerRow) }
    }

    // The first refresh page still belongs to the previous period.
    private fun expireOnSecondPage(next: ModelUsagePeriod?) {
        val previous = checkNotNull(records.respond)
        records.respond = { range, zone, page, size ->
            if (page == 2) {
                records.serve(next, emptyList())
                pageOf(next, emptyList(), page, size)
            } else previous(range, zone, page, size)
        }
    }

    private fun TestScope.resume(model: CreditUsageSettings) {
        model.setForeground(true)
        runCurrent()
    }

    private fun TestScope.choose(model: CreditUsageSettings, range: ModelUsageRange) {
        model.selectRange(range)
        runCurrent()
    }

    private fun assertRollover(
        model: CreditUsageSettings,
        period: ModelUsagePeriod?,
        firstPage: List<String>,
        credits: Double,
        total: Int,
    ) {
        val recovered = model.state.value.myData.value!!
        assertEquals(period, recovered.period)
        assertEquals(firstPage, recovered.rows.map { it.threadId })
        assertEquals(credits, recovered.totalCredits, 0.0)
        assertEquals(1, recovered.pagination.page)
        assertEquals(total, recovered.pagination.total)
        assertEquals(total > firstPage.size, recovered.hasMore)
        assertEquals(recovered, restoreCachedMyPage(model))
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
        sameDayRecords.serve(dec24Early, dec24Ids)
        val control = showUsage(sameDayRecords)
        sameDayRecords.serve(dec24Later, dec24Ids)
        loadNextPage(control)

        assertEquals(listOf(1, 2), sameDayRecords.requests)
        val controlPage = control.state.value.myData.value!!
        assertEquals(dec24Later, controlPage.period)
        assertEquals(dec24Ids, controlPage.rows.map { it.threadId })
        assertEquals(21.0, controlPage.totalCredits, 0.0)
        assertEquals(21, controlPage.pagination.total)
        assertFalse(controlPage.hasMore)

        records.serve(dec24Early, dec24Ids)
        val model = showUsage(records)
        assertEquals(listOf(1), records.requests)
        records.requests.clear()
        records.serve(dec25Empty, emptyList())
        loadNextPage(model)

        assertEquals(listOf(2, 1), records.requests)
        assertRollover(model, dec25Empty, emptyList(), credits = 0.0, total = 0)
    }

    @Test
    fun todayAppendAcrossMidnightRecoversFromPopulatedNewDayAndContinuesPaging() = runTest {
        val dec24Ids = (1..25).map { "dec24-$it" }
        val dec25Ids = (1..25).map { "dec25-$it" }
        val dec24 = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:58.000Z")
        val dec25First = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:02.000Z")
        val dec25Second = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:05.000Z")

        records.serve(dec24, dec24Ids)
        val model = showUsage(records)
        assertEquals(listOf(1), records.requests)
        records.requests.clear()

        records.serve(dec25First, dec25Ids, 2.0)
        loadNextPage(model)

        assertEquals(listOf(2, 1), records.requests)
        assertRollover(model, dec25First, dec25Ids.take(20), credits = 50.0, total = 25)

        records.requests.clear()
        resume(model)
        assertEquals(listOf(1), records.requests)
        records.requests.clear()

        records.serve(dec25Second, dec25Ids, 2.0)
        loadNextPage(model)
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

        fun refresh(
            firstNewCall: Int,
            newIds: List<String>,
            credits: Double,
            expected: List<Int>,
        ): CreditUsageSettings {
            val fixture = UsageRecords()
            var call = 0
            fixture.respond = { _, _, page, pageSize ->
                if (++call < firstNewCall) pageOf(dec24, dec24Ids, page, pageSize)
                else pageOf(dec25, newIds, page, pageSize, creditsPerRow = credits)
            }
            val model = showUsage(fixture)
            loadNextPage(model)
            assertEquals(listOf(1, 2), fixture.requests)
            fixture.requests.clear()
            refreshUsage(model)
            assertEquals(expected, fixture.requests)
            return model
        }

        // The day changes while page two is loading.
        val empty = refresh(4, emptyList(), 1.0, listOf(1, 2, 1))
        assertRollover(empty, dec25, emptyList(), credits = 0.0, total = 0)
        val populated = refresh(4, dec25Ids, 2.0, listOf(1, 2, 1))
        assertRollover(populated, dec25, dec25Ids.take(20), credits = 90.0, total = 45)

        // The first refresh page already belongs to the new day.
        val early = refresh(3, dec25Ids, 2.0, listOf(1))
        assertRollover(early, dec25, dec25Ids.take(20), credits = 90.0, total = 45)
    }

    @Test
    fun yesterdayAppendAndMultiPageRefreshRecoverAcrossMidnightRollover() = runTest {
        val dec23Ids = (1..45).map { "dec23-$it" }
        val dec24Ids = (1..45).map { "dec24-$it" }
        val dec23Period = ModelUsagePeriod("2026-12-23T00:00:00.000Z", "2026-12-24T00:00:00.000Z")
        val dec24Period = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-25T00:00:00.000Z")
        val dec25Period = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-26T00:00:00.000Z")

        records.serve(dec23Period, dec23Ids)
        val model = showUsage(records)
        choose(model, ModelUsageRange.Yesterday)
        records.requests.clear()

        loadNextPage(model)
        assertEquals(listOf(2), records.requests)
        assertEquals(dec23Ids.take(40), model.state.value.myData.value!!.rows.map { it.threadId })
        records.requests.clear()

        records.serve(dec24Period, dec24Ids, 2.0)
        loadNextPage(model)

        assertEquals(listOf(3, 1), records.requests)
        assertRollover(model, dec24Period, dec24Ids.take(20), credits = 90.0, total = 45)

        resume(model)
        loadNextPage(model)
        records.requests.clear()

        expireOnSecondPage(dec25Period)
        refreshUsage(model)

        assertEquals(listOf(1, 2, 1), records.requests)
        assertRollover(model, dec25Period, emptyList(), credits = 0.0, total = 0)
    }

    @Test
    fun billingPeriodRenewalAndAbsenceRecoverWithoutRetainingOldRowsOrStalePeriod() = runTest {
        val novIds = (1..45).map { "nov-$it" }
        val decIds = (1..45).map { "dec-$it" }
        val janIds = (1..25).map { "jan-$it" }
        val nov = ModelUsagePeriod("2026-11-01T00:00:00.000Z", "2026-12-01T00:00:00.000Z")
        val dec = ModelUsagePeriod("2026-12-01T00:00:00.000Z", "2027-01-01T00:00:00.000Z")
        val jan = ModelUsagePeriod("2027-01-01T00:00:00.000Z", "2027-02-01T00:00:00.000Z")

        records.serve(nov, novIds)
        val model = showUsage(records)
        choose(model, ModelUsageRange.BillingPeriod)
        records.requests.clear()

        // Append across billing period renewal.
        records.serve(dec, decIds, 2.0)
        loadNextPage(model)

        assertEquals(listOf(2, 1), records.requests)
        assertRollover(model, dec, decIds.take(20), credits = 90.0, total = 45)

        // Multi-page refresh across billing period disappearance (period = null).
        resume(model)
        loadNextPage(model)
        assertEquals(40, model.state.value.myData.value!!.rows.size)
        records.requests.clear()

        expireOnSecondPage(null)
        refreshUsage(model)

        assertEquals(listOf(1, 2, 1), records.requests)
        assertRollover(model, null, emptyList(), credits = 0.0, total = 0)

        // Append directly across billing period disappearance (period = null).
        records.serve(jan, janIds, 3.0)
        resume(model)
        assertEquals(jan, model.state.value.myData.value!!.period)
        records.requests.clear()

        records.serve(null, emptyList())
        loadNextPage(model)

        assertEquals(listOf(2, 1), records.requests)
        assertRollover(model, null, emptyList(), credits = 0.0, total = 0)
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
            val model = showUsage(fixture)
            choose(model, range)
            fixture.requests.clear()

            loadNextPage(model)

            assertEquals(listOf(2), fixture.requests)
            val paged = model.state.value.myData.value!!
            assertEquals(periods.last(), paged.period)
            assertEquals(ids.take(40), paged.rows.map { it.threadId })
            assertEquals(45.0, paged.totalCredits, 0.0)
            assertEquals(2, paged.pagination.page)
            assertTrue(paged.hasMore)

            fixture.requests.clear()
            ids = (0..45).map { "roll-$it" }
            refreshUsage(model)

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

        fun recover(
            next: List<String>,
            expected: List<Int>,
            failure: () -> Exception,
        ): Pair<CreditUsageSettings, CreditUsageRecordPage> {
            val fixture = UsageRecords()
            fixture.serve(dec24, dec24Ids)
            val model = showUsage(fixture)
            val confirmed = model.state.value.myData.value!!
            fixture.requests.clear()
            fixture.respond = { _, _, page, size ->
                if (page == 1) throw failure()
                pageOf(dec25, next, page, size)
            }
            loadNextPage(model)
            assertEquals(expected, fixture.requests)
            return model to confirmed
        }
        val (failed, savedPage) =
            recover(emptyList(), listOf(2, 1, 2, 1, 2, 1)) { httpError(503, retryAfter = 0) }
        assertEquals(savedPage, failed.state.value.myData.value)
        assertTrue(failed.state.value.loadMoreFailed)
        assertEquals(savedPage, restoreCachedMyPage(failed))
        val (denied, _) = recover(dec25Ids, listOf(2, 1)) { httpError(403) }
        assertNull(denied.state.value.myData.value)
        assertTrue(denied.state.value.myData.initialFailure)
        assertNull(restoreCachedMyPage(denied))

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
            val model = showUsage(fixture)
            val confirmedToday = model.state.value.myData.value!!
            fixture.requestedQueries.clear()

            rolledOver = true
            try {
                loadNextPage(model)
                assertEquals(listOf(ModelUsageRange.Today to 2), fixture.requestedQueries)
                choose(model, ModelUsageRange.Yesterday)
            } finally {
                release.complete(Unit)
            }
            runCurrent()

            val expected = listOf(ModelUsageRange.Today to 2, ModelUsageRange.Yesterday to 1)
            assertEquals(expected, fixture.requestedQueries)
            assertEquals(yesterdayIds, model.state.value.myData.value!!.rows.map { it.threadId })
            model.setForeground(false)
            model.selectRange(ModelUsageRange.Today)
            assertEquals(confirmedToday, model.state.value.myData.value)
        }
    }
}
