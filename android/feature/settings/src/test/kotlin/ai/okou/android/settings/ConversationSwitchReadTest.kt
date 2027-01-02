package ai.okou.android.settings

import ai.okou.android.api.httpError
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.state.SettingsDestination
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(Parameterized::class)
internal class ConversationSwitchReadTest(private val visit: Visit) : SettingsModelTestFixture() {
    enum class Visit(val destination: SettingsDestination?, val chat: Boolean) {
        Chat(null, true),
        Subscriptions(SettingsDestination.ModelAccounts, false),
        Both(SettingsDestination.ModelAccounts, true),
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun visits() = Visit.entries
    }

    private val times = mutableListOf<Long>()
    private var authorized = true

    private fun WorkspaceSettingsModel.observe(foreground: Boolean) {
        visible(visit.destination, foreground, conversationVisible = visit.chat)
    }

    @Test
    fun shortPauseKeepsFirstDeadline() = withRetry { model ->
        advanceTimeBy(1_000)
        model.observe(false)
        advanceTimeBy(1_000)
        model.observe(true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
    }

    @Test
    fun pauseAfterSecondRequestLeavesOnlyOneAttempt() = withRetry { model ->
        advanceTimeBy(10_000)
        model.observe(false)
        advanceTimeBy(1_000)
        model.observe(true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
    }

    @Test
    fun overdueResyncWaitsForForegroundAndKeepsConfirmedValues() =
        withRetry(warm = true) { model ->
            val confirmed = ConversationSwitches(debug = true, grokSubscription = true)
            advanceTimeBy(1_000)
            model.observe(false)
            advanceTimeBy(10_000)
            assertEquals(listOf(0L), times)
            assertEquals(confirmed, model.conversationSwitches.value)
            model.observe(true)
            advanceUntilIdle()
            assertEquals(listOf(0L, 11_000L, 20_000L), times)
            assertEquals(confirmed, model.conversationSwitches.value)
            assertTrue(model.uiState.value.conversationOptions.unavailable)
        }

    @Test
    fun pausedHandoffToTheOtherObserverKeepsTheDeadline() = withRetry { model ->
        advanceTimeBy(1_000)
        model.observe(false)
        val next = if (visit == Visit.Chat) Visit.Subscriptions else Visit.Chat
        model.visible(next.destination, foreground = false, conversationVisible = next.chat)
        advanceTimeBy(1_000)
        model.visible(next.destination, conversationVisible = next.chat)
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 18_000L), times)
    }

    @Test
    fun lastExitWhilePausedLetsTheNextVisitStartImmediately() = withRetry { model ->
        advanceTimeBy(1_000)
        model.observe(false)
        model.visible(SettingsDestination.Account, foreground = false)
        advanceTimeBy(1_000)
        model.observe(true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 2_000L, 11_000L, 20_000L), times)
    }

    @Test
    fun authorizationLossRetiresThePausedRead() = withRetry { model ->
        advanceTimeBy(1_000)
        model.observe(false)
        authorized = false
        model.observe(true)
        advanceUntilIdle()
        assertEquals(listOf(0L), times)
        assertNull(model.uiState.value.conversationOptions.initialReadStartedAt)
    }

    private fun withRetry(
        warm: Boolean = false,
        block: suspend TestScope.(WorkspaceSettingsModel) -> Unit,
    ) = withSettingsApi { api, _ ->
        val resync = MutableSharedFlow<WorkspaceSettingsRealtimeInvalidation>()
        var seed = warm
        val switches =
            WorkspaceFeatureSwitches(
                readEnabled = {
                    if (seed) setOf("_debug", "_grokSubscription")
                    else {
                        times += currentTime
                        throw httpError(429, retryAfter = 9)
                    }
                },
                authorized = { authorized },
            )
        val store = newStore()
        store.put("switches", switches)
        val service =
            object : WorkspaceSettingsService by api.service {
                override suspend fun recoverySubscriptions() =
                    ModelAccountSubscriptions(emptyList())
            }
        val model =
            settings(
                api,
                service = service,
                store = store,
                authorized = { authorized },
                workspaceFeatureSwitches = switches,
                realtimeInvalidations = resync,
            )
        runStep { model.observe(true) }
        if (warm) {
            seed = false
            runStep { resync.emit(WorkspaceSettingsRealtimeInvalidation(resync = true)) }
        }
        assertEquals(listOf(0L), times)
        block(model)
    }
}
