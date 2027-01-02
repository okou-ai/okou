package ai.okou.android.settings

import ai.okou.android.ContentReadFreshnessMillis
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.state.SettingsDestination
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(ExperimentalCoroutinesApi::class)
internal class DefaultModelReadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val times = mutableListOf<Long>()
    private var authorized = true

    private fun catalog(id: String) =
        UserModelCatalog(DefaultModelPreference(id, null, emptyMap()), emptyList())

    private suspend fun TestScope.open(
        page: SettingsDestination? = SettingsDestination.Overview,
        save: suspend () -> DefaultModelPreference = { error("Unexpected save") },
        read: suspend (Int) -> UserModelCatalog = { throw httpError(429, retryAfter = 9) },
    ): DefaultModelSettings {
        val service =
            object : DefaultModelService {
                override suspend fun userModels(): UserModelCatalog {
                    times += currentTime
                    return read(times.size)
                }

                override suspend fun updateDefaultModelPreference(
                    onAttemptFailed: () -> Unit,
                    prepare: () -> DefaultModelPreferenceUpdate?,
                ): DefaultModelPreference {
                    checkNotNull(prepare())
                    return save()
                }
            }
        val model =
            DefaultModelSettings(
                backgroundScope,
                service,
                WorkspaceIdentity("https://example.test/", "user", "session", "workspace"),
                temporary.modelStore(backgroundScope),
                { authorized },
                { currentTime },
                testScheduler.timeSource,
                onFailure = { if (it !is ApiFailure) throw it },
            )
        model.state.first { it.record != null }
        model.showSettings(page)
        runStep { model.foreground(true) }
        return model
    }

    private fun checkDeadline(intervene: TestScope.(DefaultModelSettings) -> Unit) = runTest {
        val model = open()
        intervene(model)
        advanceAndRun(30_000)
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(model.state.value.catalogUnavailable)
        assertNull(model.state.value.catalogReadStartedAt)
    }

    @Test fun uninterruptedReadHonorsRetryAfter() = checkDeadline {}

    @Test
    fun pauseDuringFirstWaitKeepsBothDeadlines() = checkDeadline { model ->
        advanceTimeBy(1_000)
        model.foreground(false)
        advanceTimeBy(1_000)
        model.foreground(true)
    }

    @Test
    fun pauseDuringSecondWaitLeavesOnlyOneAttempt() = checkDeadline { model ->
        advanceTimeBy(10_000)
        model.foreground(false)
        advanceTimeBy(1_000)
        model.foreground(true)
    }

    @Test
    fun nextAttemptCoversAnAccountReceipt() = checkDeadline { model ->
        advanceTimeBy(1_000)
        model.accountsChanged()
    }

    @Test
    fun resyncDuringBackoffDoesNotAddAnAttempt() = checkDeadline { model ->
        advanceTimeBy(1_000)
        model.invalidateRealtime(preferenceChanged = true)
    }

    @Test
    fun overdueAttemptWaitsForForeground() = runTest {
        val model = open()
        advanceTimeBy(1_000)
        model.foreground(false)
        advanceTimeBy(10_000)
        assertEquals(listOf(0L), times)
        model.foreground(true)
        advanceAndRun(30_000)
        assertEquals(listOf(0L, 11_000L, 20_000L), times)
    }

    @Test
    fun noticesDuringFinalFailureSettleOnceAndLaterDemandCanRecover() = runTest {
        val last = CompletableDeferred<Unit>()
        val model = open { attempt ->
            if (attempt == 3) last.await()
            if (attempt <= 3) throw httpError(429, retryAfter = 9)
            catalog("recovered")
        }
        advanceAndRun(18_000)
        repeat(3) { model.invalidateRealtime(preferenceChanged = true) }
        runStep { last.complete(Unit) }
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
        assertTrue(model.state.value.catalogUnavailable)
        assertNull(model.state.value.catalogReadStartedAt)
        advanceTimeBy(1_000)
        runStep { model.invalidatePreference() }
        assertEquals(listOf(0L, 9_000L, 18_000L, 19_000L), times)
        assertEquals("recovered", model.state.value.selectedModel)
    }

    @Test
    fun staleThirdSuccessIsHiddenUntilOneTrailingReadCompletes() = runTest {
        val last = CompletableDeferred<Unit>()
        val fresh = CompletableDeferred<UserModelCatalog>()
        val model = open { attempt ->
            when (attempt) {
                1,
                2 -> throw httpError(429, retryAfter = 9)
                3 -> {
                    last.await()
                    catalog("stale")
                }
                else -> fresh.await()
            }
        }
        advanceAndRun(18_000)
        repeat(3) { model.invalidatePreference() }
        runStep { last.complete(Unit) }
        assertNull(model.state.value.selectedModel)
        runStep { fresh.complete(catalog("fresh")) }
        assertEquals("fresh", model.state.value.selectedModel)
        assertEquals(listOf(0L, 9_000L, 18_000L, 18_000L), times)
    }

    @Test
    fun accountReceiptRetiresAnOlderResponse() = runTest {
        val old = CompletableDeferred<UserModelCatalog>()
        val model = open { attempt ->
            if (attempt == 1) withContext(NonCancellable) { old.await() } else catalog("fresh")
        }
        try {
            advanceTimeBy(1_000)
            runStep { model.accountsChanged() }
            assertEquals("fresh", model.state.value.selectedModel)
        } finally {
            old.complete(catalog("stale"))
        }
        runCurrent()
        assertEquals("fresh", model.state.value.selectedModel)
        assertEquals(listOf(0L, 1_000L), times)
    }

    @Test
    fun losingAccessRetiresAHeldRetry() = runTest {
        val model = open()
        model.foreground(false)
        authorized = false
        model.synchronizeAfterSessionFailure()
        model.foreground(true)
        advanceAndRun(30_000)
        assertEquals(listOf(0L), times)
        assertNull(model.state.value.catalogReadStartedAt)
    }

    @Test
    fun lostAuthorizationAtReadCompletionAlsoRetiresThePendingSave() = runTest {
        val response = CompletableDeferred<UserModelCatalog>()
        val model =
            open(save = { awaitCancellation() }) { attempt ->
                if (attempt == 1) catalog("confirmed") else response.await()
            }
        model.select(null)
        runStep { model.invalidatePreference() }
        assertNotNull(model.state.value.pending)
        authorized = false
        runStep { response.complete(catalog("late")) }
        assertNull(model.state.value.pending)
        assertEquals("confirmed", model.state.value.selectedModel)
    }

    @Test
    fun leavingThePageWhilePausedRetiresItsDeadline() = runTest {
        val model = open()
        advanceTimeBy(1_000)
        model.foreground(false)
        model.showSettings(SettingsDestination.CreditBalance)
        advanceTimeBy(1_000)
        model.foreground(true)
        model.showSettings(SettingsDestination.Overview)
        advanceAndRun(20_000)
        assertEquals(listOf(0L, 2_000L, 11_000L, 20_000L), times)
    }

    @Test
    fun hiddenAccountReadDefersPreferenceNoticesUntilReentry() = runTest {
        val response = CompletableDeferred<UserModelCatalog>()
        val model = open { attempt ->
            when (attempt) {
                1 -> catalog("confirmed")
                2 -> response.await()
                else -> catalog("fresh")
            }
        }
        model.showSettings(SettingsDestination.ModelAccounts)
        runStep { model.accountsChanged() }
        model.invalidatePreference()
        runStep { response.completeExceptionally(ApiFailure.IncompatibleResponse()) }
        assertEquals("confirmed", model.state.value.selectedModel)
        assertEquals(2, times.size)
        runStep { model.showSettings(SettingsDestination.Overview) }
        assertEquals(3, times.size)
        assertEquals("fresh", model.state.value.selectedModel)
    }

    @Test
    fun deniedRefreshEvictsWarmDataAndDropsQueuedNotices() = runTest {
        val response = CompletableDeferred<Unit>()
        val model = open { attempt ->
            if (attempt == 1) return@open catalog("confirmed")
            response.await()
            throw httpError(403)
        }
        assertEquals("confirmed", model.state.value.selectedModel)
        runStep { model.invalidatePreference() }
        model.invalidateRealtime()
        runStep { response.complete(Unit) }
        assertEquals(2, times.size)
        assertTrue(model.state.value.catalogUnavailable)
        assertNull(model.state.value.record)
        assertNull(model.state.value.options)
        assertNull(model.state.value.settingsCatalogRefreshFailure)
    }

    @Test
    fun failedWarmRefreshKeepsTheSelectionAndOnlyReportsOnOverview() = runTest {
        val model = open { attempt ->
            if (attempt == 1) catalog("confirmed") else throw httpError(429, retryAfter = 9)
        }
        model.invalidatePreference()
        advanceAndRun(9_000)
        assertNull(model.state.value.settingsCatalogRefreshFailure)
        advanceAndRun(9_000)
        assertEquals("confirmed", model.state.value.selectedModel)
        assertNotNull(model.state.value.settingsCatalogRefreshFailure)
        model.showSettings(SettingsDestination.Instructions)
        assertNull(model.state.value.settingsCatalogRefreshFailure)
    }

    @Test
    fun periodicDispatchCoversNoticesReceivedWhileWaitingForSave() = runTest {
        val saved = CompletableDeferred<DefaultModelPreference>()
        val model =
            open(save = { saved.await() }) { attempt ->
                catalog(if (attempt == 1) "confirmed" else "auto")
            }
        model.select(null)
        model.showSettings(null)
        advanceAndRun(ContentReadFreshnessMillis)
        model.invalidateRealtime()
        runCurrent()
        assertEquals(listOf(0L), times)
        runStep { saved.complete(catalog("auto").preference) }
        assertEquals(listOf(0L, ContentReadFreshnessMillis), times)
        assertEquals("auto", model.state.value.selectedModel)
    }

    @Test
    fun pageTakingOverScheduledRetryKeepsDeadlineAndRestartsTimerAfterSuccess() = runTest {
        val model =
            open(page = null) { attempt ->
                if (attempt == 1) throw httpError(429, retryAfter = 9)
                catalog("model-$attempt")
            }
        advanceTimeBy(1_000)
        model.showComposerOptions(true)
        advanceAndRun(8_000)
        assertEquals(listOf(0L, 9_000L), times)
        assertEquals("model-2", model.state.value.selectedModel)
        model.showComposerOptions(false)
        advanceAndRun(ContentReadFreshnessMillis)
        assertEquals(listOf(0L, 9_000L, 9_000L + ContentReadFreshnessMillis), times)
        assertEquals("model-3", model.state.value.selectedModel)
    }
}
