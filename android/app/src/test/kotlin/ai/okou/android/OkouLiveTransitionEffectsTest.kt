package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.test.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf

internal class OkouLiveTransitionEffectsTest : OkouLiveTransitionFixture() {
    @Test
    fun customLocalLifecycleOwnerOverridesOuterScopedEntryLifecycleState() {
        val startedOverride = lifecycleOwner(Lifecycle.State.STARTED)
        val resumedOverride = lifecycleOwner(Lifecycle.State.RESUMED)
        var insideResumedOuter = true
        var insideStartedOuter = false
        compose.setContent {
            ScopedEntryLifecycleOwner(Lifecycle.State.RESUMED) {
                CompositionLocalProvider(LocalLifecycleOwner provides startedOverride) {
                    insideResumedOuter = rememberDestinationResumed()
                }
            }
            ScopedEntryLifecycleOwner(Lifecycle.State.STARTED) {
                CompositionLocalProvider(LocalLifecycleOwner provides resumedOverride) {
                    insideStartedOuter = rememberDestinationResumed()
                }
            }
        }

        updateAndSettle {
            assertFalse(insideResumedOuter)
            assertTrue(insideStartedOuter)
            startedOverride.lifecycle.currentState = Lifecycle.State.RESUMED
            resumedOverride.lifecycle.currentState = Lifecycle.State.STARTED
        }
        compose.runOnIdle {
            assertTrue(insideResumedOuter)
            assertFalse(insideStartedOuter)
        }
    }

    @Test
    fun bankingActionCardDoesNotConsumeConnectLaunchWhileInactiveAndConsumesOnCommit(): Unit =
        BankingApiFixture().use { api ->
            api.status = bankingStatusFixture(connected = false)
            withViewModels { store ->
                val cards = compose.runOnUiThread {
                    ConversationActionCards.forTesting { scope ->
                            val apkFinancialCards =
                                ApkFinancialCards(bankingActions = api.actionModel(scope))
                            ConversationActionCardStores(financialCards = apkFinancialCards)
                        }
                        .also { store.put("cards", it) }
                }
                val model = checkNotNull(cards.apkFinancialCards?.bankingActions)
                val cardKey =
                    BankingCardKey.forCard(bankingRequest, "message", bankingBlock.originalUrl)
                var interactive by mutableStateOf(false)
                compose.runOnUiThread { model.activate(cardKey) }
                waitMainIdle(5_000) { model.state.value.status != null }
                compose.runOnUiThread { model.startConnect(cardKey) }
                waitMainIdle(5_000) { model.state.value.connectLaunch != null }
                compose.setOkouContent {
                    CompositionLocalProvider(
                        LocalDestinationInteractive provides interactive,
                        *conversationActionCardLocals(cards),
                    ) {
                        BankingConversationCard(bankingBlock, "message")
                    }
                }
                compose.waitForIdle()
                compose.runOnIdle {
                    assertNotNull(model.state.value.connectLaunch)
                    assertNull(shadowOf(compose.activity).nextStartedActivity)
                }
                updateAndSettle { interactive = true }
                compose.runOnIdle {
                    assertNull(model.state.value.connectLaunch)
                    val actual = shadowOf(compose.activity).nextStartedActivity?.dataString
                    assertEquals("https://connect.finicity.com/fixture", actual)
                }
            }
        }

    private fun lifecycleOwner(state: Lifecycle.State) =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = state }
        }
}
