package ai.okou.android.settings

import ai.okou.android.api.httpError
import ai.okou.android.state.SettingsDestination
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
internal class SettingsReadDeadlineTest(private val change: Change) : SettingsModelTestFixture() {
    enum class Change {
        Activate,
        ResetUsage,
        Subscribe,
        Toggle,
        ResetSwitches,
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun changes() = Change.entries
    }

    private val resync = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
    private val times = mutableListOf<Long>()
    private val releaseWrite = CompletableDeferred<Unit>()
    private var writes = 0

    @Test
    fun foregroundReturnAndResyncKeepTheOriginalWait() = withRetry { model ->
        advanceTimeBy(1_000)
        model.foreground(false)
        advanceTimeBy(1_000)
        model.foreground(true)
        refresh()
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
    }

    @Test
    fun shortWriteDoesNotRestartOrDropTheRead() = withRetry { model ->
        advanceTimeBy(1_000)
        releaseWrite.complete(Unit)
        model.write()
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
    }

    @Test
    fun overdueRefreshesCoalesceAfterTheWriteWithinTheOriginalBudget() = withRetry { model ->
        advanceTimeBy(1_000)
        model.write()
        refresh()
        advanceTimeBy(10_000)
        refresh()
        assertEquals(listOf(0L), times)
        releaseWrite.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, writes)
        assertEquals(listOf(0L, 11_000L, 20_000L), times)
    }

    @Test
    fun leavingWhilePausedRetiresTheWaitBeforeReentry() = withRetry { model ->
        advanceTimeBy(1_000)
        model.foreground(false)
        when (change) {
            Change.Activate,
            Change.ResetUsage -> model.leaveSettings()
            Change.Subscribe -> model.emailSubscription.setPanelOpen(false)
            Change.Toggle,
            Change.ResetSwitches -> model.featureSwitches.hide()
        }
        advanceTimeBy(1_000)
        model.foreground(true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 2_000L, 11_000L, 20_000L), times)
    }

    private fun WorkspaceSettingsModel.foreground(active: Boolean) {
        when (change) {
            Change.Activate,
            Change.ResetUsage -> visible(SettingsDestination.ModelAccounts, foreground = active)
            Change.Subscribe -> {
                if (active) emailSubscription.setPanelOpen(true)
                emailSubscription.visible(active)
            }
            Change.Toggle,
            Change.ResetSwitches -> featureSwitches.show(foreground = active)
        }
    }

    private fun WorkspaceSettingsModel.write() {
        when (change) {
            Change.Activate -> activate("account")
            Change.ResetUsage -> reset(reviewReset("account"))
            Change.Subscribe -> emailSubscription.subscribe(true)
            Change.Toggle -> featureSwitches.toggle("feature", true)
            Change.ResetSwitches -> featureSwitches.resetAll()
        }
    }

    private suspend fun TestScope.refresh() {
        resync.emit(WorkspaceSettingsRealtimeInvalidation(resync = true))
        runCurrent()
    }

    private fun withRetry(block: suspend TestScope.(WorkspaceSettingsModel) -> Unit) =
        withSettingsApi { api, _ ->
            var loaded = false
            fun <T> read(initial: T): T {
                if (!loaded) return initial
                times += currentTime
                throw httpError(429, retryAfter = 9)
            }

            suspend fun <T> write(result: T): T {
                writes++
                releaseWrite.await()
                return result
            }

            val account = resettableCodexSubscription("account")
            val email = EmailSubscription(false, "a@example.test", EmailDeliveryStatus.AVAILABLE)
            val item =
                LabFeatureSwitch("feature", false, "", "", FeatureSwitchRolloutStage.INTERNAL)
            val service =
                object : WorkspaceSettingsService by api.service {
                    override suspend fun recoverySubscriptions() =
                        read(ModelAccountSubscriptions(listOf(account)))

                    override suspend fun activateModelAccount(accountId: String) =
                        write(ModelAccountActivation(accountId, true))

                    override suspend fun resetSubscription(
                        accountId: String,
                        idempotencyKey: String,
                    ) = write(SubscriptionResetResult(SubscriptionResetOutcome.RESET))

                    override suspend fun emailSubscription() = read(email)

                    override suspend fun updateEmailSubscription(subscribed: Boolean) =
                        write(EmailSubscriptionUpdate(subscribed))

                    override suspend fun labFeatureSwitches() =
                        read(LabFeatureSwitchCatalog(listOf(item)))

                    override suspend fun updateFeatureSwitches(switches: Map<String, Boolean>) =
                        write(EffectiveFeatureSwitches(switches))

                    override suspend fun resetFeatureSwitches() = write(Unit)
                }
            val model = settings(api, service = service, realtimeInvalidations = resync)
            runStep { model.foreground(true) }
            loaded = true
            refresh()
            assertEquals(listOf(0L), times)
            block(model)
        }
}
