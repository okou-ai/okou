package ai.okou.android.settings

import ai.okou.android.api.httpError
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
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

internal class UsageRecords : CreditUsageService {
    var threads = (1..65).toList()
    val requests = mutableListOf<Int>()
    var beforeResponse: suspend (Int) -> Unit = {}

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
}
