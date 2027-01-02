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
    private val dec24 = ModelUsagePeriod("2026-12-24T00:00:00.000Z", "2026-12-24T23:59:58.000Z")
    private val dec25 = ModelUsagePeriod("2026-12-25T00:00:00.000Z", "2026-12-25T00:00:02.000Z")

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
    fun changingRangeWhilePausedGivesTheNewQueryItsOwnRetryBudget() = runTest {
        val yesterday = ModelUsageRange.Yesterday
        val queries = mutableListOf<Pair<ModelUsageRange, Long>>()
        records.respond = { range, _, page, size ->
            queries += range to currentTime
            if (queries.size < 4) throw httpError(429, retryAfter = 9)
            pageOf(null, listOf(range.name), page, size)
        }
        val model = showUsage(records)
        advanceTimeBy(1_000)
        model.setForeground(false)
        advanceTimeBy(10_000)
        model.selectRange(yesterday)
        advanceTimeBy(1_000)
        assertEquals(listOf(ModelUsageRange.Today to 0L), queries)

        model.setForeground(true)
        advanceTimeBy(18_000)
        runCurrent()
        assertEquals(
            listOf(
                ModelUsageRange.Today to 0L,
                yesterday to 12_000L,
                yesterday to 21_000L,
                yesterday to 30_000L,
            ),
            queries,
        )
        assertEquals(yesterday.name, model.state.value.myData.value!!.rows.single().threadId)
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

    private fun TestScope.choose(model: CreditUsageSettings, range: ModelUsageRange) {
        model.selectRange(range)
        runCurrent()
    }

    private fun restoreCachedMyPage(model: CreditUsageSettings): CreditUsageRecordPage? {
        model.hide()
        model.show("UTC", isAdmin = false, foreground = false)
        return model.state.value.myData.value
    }

    @Test
    fun rolloverRecoveryPreservesTransientFailureEvictsOnDenialAndStopsOnRangeChange() = runTest {
        val dec24Ids = (1..25).map { "dec24-$it" }
        val dec25Ids = (1..25).map { "dec25-$it" }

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
            val queries = mutableListOf<Pair<ModelUsageRange, Int>>()
            fixture.respond = { range, _, page, pageSize ->
                queries += range to page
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
            queries.clear()

            rolledOver = true
            try {
                loadNextPage(model)
                assertEquals(listOf(ModelUsageRange.Today to 2), queries)
                choose(model, ModelUsageRange.Yesterday)
            } finally {
                release.complete(Unit)
            }
            runCurrent()

            val expected = listOf(ModelUsageRange.Today to 2, ModelUsageRange.Yesterday to 1)
            assertEquals(expected, queries)
            assertEquals(yesterdayIds, model.state.value.myData.value!!.rows.map { it.threadId })
            model.setForeground(false)
            model.selectRange(ModelUsageRange.Today)
            assertEquals(confirmedToday, model.state.value.myData.value)
        }
    }
}
