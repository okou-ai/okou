package ai.okou.android.settings

import ai.okou.android.api.httpError
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class SettingsReadRetryTest {
    @Test
    fun modelUsageKeepsItsRetryBudget() = runTest {
        val service = RateLimitedReads(testScheduler)
        val model = showModels(service)
        checkUsageRetries(service, model::setForeground, model::refreshIfVisible) {
            model.state.value.data
        }
    }

    @Test
    fun personalUsageKeepsItsRetryBudget() = runTest {
        val service = RateLimitedReads(testScheduler)
        val model = showCredits(service, CreditUsageTab.Mine)
        checkUsageRetries(service, model::setForeground, model::refreshIfVisible) {
            model.state.value.myData
        }
        assertFalse(model.state.value.mySyncPending)
    }

    @Test
    fun teamUsageKeepsItsRetryBudget() = runTest {
        val service = RateLimitedReads(testScheduler)
        val model = showCredits(service, CreditUsageTab.Team)
        checkUsageRetries(service, model::setForeground, model::refreshIfVisible) {
            model.state.value.teamData
        }
        assertEquals(CreditUsageTab.Team, model.state.value.selectedTab)
    }

    @Test
    fun losingAdminAccessWhilePausedDropsTheTeamRetryAndItsResults() = runTest {
        val confirmed = TeamUsageSnapshot(null, emptyList())
        val mine = UsageRecords()
        val teamReads = mutableListOf<Long>()
        val service =
            object : CreditUsageService by mine {
                override suspend fun usageMembers(
                    range: ModelUsageRange,
                    timezone: String,
                ): TeamUsageSnapshot {
                    teamReads += currentTime
                    if (teamReads.size == 1) return confirmed
                    throw httpError(429, retryAfter = 9)
                }
            }
        val model = showCredits(service, CreditUsageTab.Team)
        runCurrent()
        model.refreshIfVisible()
        advanceTimeBy(1_000)
        model.setForeground(false)
        advanceTimeBy(10_000)
        assertEquals(confirmed, model.state.value.teamData.value)

        model.setAdmin(false)
        assertEquals(CreditUsageTab.Mine, model.state.value.selectedTab)
        assertNull(model.state.value.teamData.value)
        runCurrent()
        assertTrue(mine.requests.isEmpty())
        model.setForeground(true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 0L), teamReads)
        assertEquals(listOf(1), mine.requests)
        assertNotNull(model.state.value.myData.value)
        assertNull(model.state.value.teamData.value)
    }

    @Test
    fun leavingPausedUsagePagesRetiresTheirWaitsBeforeReentry() = runTest {
        val models = RateLimitedReads(testScheduler)
        val mine = RateLimitedReads(testScheduler)
        val modelUsage = showModels(models)
        val credits = showCredits(mine, CreditUsageTab.Mine)
        advanceTimeBy(1_000)
        modelUsage.setForeground(false)
        credits.setForeground(false)
        modelUsage.hide()
        credits.hide()
        advanceTimeBy(1_000)
        modelUsage.show("UTC")
        credits.show("UTC", isAdmin = true)
        runCurrent()
        assertEquals(listOf(0L, 2_000L), models.times)
        assertEquals(listOf(0L, 2_000L), mine.times)
        modelUsage.hide()
        credits.hide()
    }

    @Test
    fun switchCatalogKeepsItsRetryBudget() = runTest {
        val service = RateLimitedReads(testScheduler)
        val model = showSwitches(service)
        checkRetries(service, model::setForeground, model::refresh) { model.state.value.catalog }
    }

    @Test
    fun leavingAPausedPageRetiresTheWaitBeforeReentry() = runTest {
        val service = RateLimitedReads(testScheduler)
        val model = showSwitches(service)
        advanceTimeBy(1_000)
        model.setForeground(false)
        model.hide()
        advanceTimeBy(1_000)
        model.show()
        runCurrent()
        assertEquals(listOf(0L, 2_000L), service.times)
        model.hide()
    }

    @Test
    fun onlyARealResyncQueuesACatalogReadAfterARejectedWrite() = runTest {
        for (resync in listOf(false, true)) {
            val start = currentTime
            val service = RateLimitedReads(testScheduler)
            val confirmed = LabFeatureSwitchCatalog(emptyList())
            service.catalog = confirmed
            val notices = mutableListOf<SettingsNotice>()
            val model = showSwitches(service, notices::add)
            runCurrent()

            service.catalog = null
            model.refresh()
            advanceTimeBy(1_000)
            model.setForeground(false)
            advanceTimeBy(1_000)
            model.setForeground(true)
            if (resync) model.refresh()
            model.resetAll()
            runCurrent()

            assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)
            assertEquals(confirmed, model.state.value.catalog.value)
            assertEquals(listOf(start), service.times)
            model.resetAll()
            runCurrent()
            assertEquals(List(2) { SettingsNotice.FeatureSwitchSaveFailed }, notices)
            service.releaseLast.complete(Unit)
            advanceUntilIdle()
            val expected = if (resync) listOf(0L, 9_000L, 18_000L) else listOf(0L)
            assertEquals(expected, service.times.map { it - start })
            model.hide()
        }
    }

    @Test
    fun aRejectedToggleCannotDiscardTheRefreshFromACompletedReset() = runTest {
        val item = LabFeatureSwitch("feature", true, "", "", FeatureSwitchRolloutStage.INTERNAL)
        val confirmed = LabFeatureSwitchCatalog(listOf(item))
        val reads = RateLimitedReads(testScheduler).apply { catalog = confirmed }
        val service = resetService(reads::labFeatureSwitches)
        val notices = mutableListOf<SettingsNotice>()
        val clock = TestTimeSource()
        val model = showSwitches(service, notices::add, clock)
        runCurrent()
        clock += 11.minutes
        reads.catalog = null
        model.refresh()
        advanceTimeBy(1_000)
        assertTrue(model.state.value.catalog.refreshing)
        model.resetAll()
        model.setForeground(false)
        runCurrent()

        model.setForeground(true)
        assertTrue(model.state.value.catalog.refreshing)
        model.toggle("feature", false)
        advanceTimeBy(8_000)
        assertEquals(listOf(SettingsNotice.FeatureSwitchSaveFailed), notices)
        assertEquals(confirmed, model.state.value.catalog.value)
        assertTrue(model.state.value.catalog.refreshing)
        runCurrent()

        // The first post-reset GET was also rate limited. The defaults are still outstanding.
        val defaults = LabFeatureSwitchCatalog(listOf(item.copy(enabled = false)))
        reads.catalog = defaults
        model.toggle("feature", false)
        advanceTimeBy(9_000)
        assertEquals(listOf(0L, 9_000L), reads.times)
        assertEquals(List(2) { SettingsNotice.FeatureSwitchSaveFailed }, notices)
        assertEquals(confirmed, model.state.value.catalog.value)
        assertTrue(model.state.value.catalog.refreshing)
        runCurrent()
        assertEquals(defaults, model.state.value.catalog.value)
        assertFalse(model.state.value.catalog.refreshing)
        model.hide()
    }

    @Test
    fun aRejectedToggleReplacesAnInterruptedResetReadOnlyUntilItSettles() = runTest {
        val item = LabFeatureSwitch("feature", true, "", "", FeatureSwitchRolloutStage.INTERNAL)
        val defaults = LabFeatureSwitchCatalog(listOf(item.copy(enabled = false)))
        var reads = 0
        val service = resetService {
            when (++reads) {
                1 -> LabFeatureSwitchCatalog(listOf(item))
                2 -> awaitCancellation()
                else -> defaults
            }
        }
        val notices = mutableListOf<SettingsNotice>()
        val model = showSwitches(service, notices::add)
        runCurrent()
        model.resetAll()
        runCurrent()
        assertEquals(2, reads)
        model.toggle("feature", false)
        runCurrent()
        assertEquals(defaults, model.state.value.catalog.value)

        model.toggle("feature", true)
        advanceUntilIdle()
        assertEquals(List(2) { SettingsNotice.FeatureSwitchSaveFailed }, notices)
        assertEquals(3, reads)
        model.hide()
    }

    private fun resetService(read: suspend () -> LabFeatureSwitchCatalog) =
        object : FeatureSwitchService {
            override suspend fun labFeatureSwitches() = read()

            override suspend fun resetFeatureSwitches() = Unit

            override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                throw httpError(400)
        }

    private fun TestScope.checkUsageRetries(
        service: RateLimitedReads,
        setForeground: (Boolean) -> Unit,
        refresh: () -> Unit,
        state: () -> SettingsRead<*>,
    ) {
        checkRetries(service, setForeground, refresh, state)

        fun checkOverdue(pauseAt: Long, expected: List<Long>) {
            val start = currentTime
            val offset = service.times.size
            refresh()
            advanceTimeBy(pauseAt)
            setForeground(false)
            val beforePause = service.times.size
            advanceTimeBy(10_000)
            assertEquals(beforePause, service.times.size)
            setForeground(true)
            advanceUntilIdle()
            assertEquals(expected, service.times.drop(offset).map { it - start })
            assertTrue(state().initialFailure)
        }

        checkOverdue(1_000, listOf(0L, 11_000L, 20_000L))
        checkOverdue(10_000, listOf(0L, 9_000L, 20_000L))
    }

    private fun TestScope.checkRetries(
        service: RateLimitedReads,
        setForeground: (Boolean) -> Unit,
        refresh: () -> Unit,
        state: () -> SettingsRead<*>,
    ) {
        runCurrent()
        advanceTimeBy(1_000)
        setForeground(false)
        advanceTimeBy(1_000)
        setForeground(true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), service.times)
        assertFalse(state().unavailable)

        refresh()
        service.releaseLast.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), service.times)
        assertTrue(state().initialFailure)
    }

    @Test
    fun changingTimezoneReplacesEveryUsageWaitImmediately() = runTest {
        val models = RateLimitedReads(testScheduler)
        val mine = RateLimitedReads(testScheduler)
        val team = RateLimitedReads(testScheduler)
        val modelUsage = showModels(models)
        val personalUsage = showCredits(mine, CreditUsageTab.Mine)
        val teamUsage = showCredits(team, CreditUsageTab.Team)
        advanceTimeBy(2_000)
        modelUsage.setTimezone("Asia/Shanghai")
        personalUsage.setTimezone("Asia/Shanghai")
        teamUsage.setTimezone("Asia/Shanghai")
        runCurrent()
        modelUsage.hide()
        personalUsage.hide()
        teamUsage.hide()
        advanceUntilIdle()
        for (service in listOf(models, mine, team)) {
            assertEquals(listOf(0L, 2_000L), service.times)
            assertEquals(listOf("UTC", "Asia/Shanghai"), service.timezones)
        }
    }

    private fun TestScope.showModels(service: RateLimitedReads) =
        ModelUsageSettings(this, service, { true }, { throw it }, {}, TestTimeSource()).apply {
            show("UTC")
        }

    private fun TestScope.showCredits(service: CreditUsageService, tab: CreditUsageTab) =
        CreditUsageSettings(this, service, { true }, { throw it }, {}, TestTimeSource()).apply {
            show("UTC", isAdmin = true, foreground = false)
            selectTab(tab)
            setForeground(true)
        }

    private fun TestScope.showSwitches(
        service: FeatureSwitchService,
        notice: (SettingsNotice) -> Unit = { error("Unexpected notice $it") },
        clock: TestTimeSource = TestTimeSource(),
    ) =
        FeatureSwitchSettings(
                scope = this,
                service = service,
                authorized = { true },
                onSessionFailure = {},
                notice = notice,
                onEffective = {},
                clock = clock,
            )
            .apply { show() }

    private class RateLimitedReads(private val scheduler: TestCoroutineScheduler) :
        ModelUsageService, CreditUsageService, FeatureSwitchService {
        val times = mutableListOf<Long>()
        val timezones = mutableListOf<String>()
        val releaseLast = CompletableDeferred<Unit>()
        var catalog: LabFeatureSwitchCatalog? = null

        private suspend fun limited(timezone: String? = null): Nothing {
            times += scheduler.currentTime
            if (timezone != null) timezones += timezone
            if (times.size == 3) releaseLast.await()
            throw httpError(429, retryAfter = 9)
        }

        override suspend fun subscriptionTokenUsage(range: ModelUsageRange, timezone: String) =
            limited(timezone)

        override suspend fun usageRecord(
            range: ModelUsageRange,
            timezone: String,
            page: Int,
            pageSize: Int,
        ) = limited(timezone)

        override suspend fun usageMembers(range: ModelUsageRange, timezone: String) =
            limited(timezone)

        override suspend fun labFeatureSwitches() = catalog ?: limited()

        override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
            error("Unexpected toggle")

        override suspend fun resetFeatureSwitches() = throw httpError(400)
    }
}
