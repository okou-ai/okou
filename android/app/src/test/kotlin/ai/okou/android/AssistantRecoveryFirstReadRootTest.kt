package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.UserModelCatalog
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import kotlinx.coroutines.CompletableDeferred
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class AssistantRecoveryFirstReadApplication : ChatListApplication() {
    val models = CompletableDeferred<UserModelCatalog>()

    override fun onCreate() {
        super.onCreate()
        recoveryService =
            object : AssistantRecoveryService by TestAssistantRecoveryService() {
                override suspend fun userModels() = models.await()
            }
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(RecoveryApiFixture.input(), RecoveryApiFixture.failure("execution_timeout")),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w320dp-h800dp",
    application = AssistantRecoveryFirstReadApplication::class,
)
internal class AssistantRecoveryFirstReadRootTest : ChatListRootTestFixture() {
    @Test
    fun recoveryDetailsUseDelayedAccessibleFeedbackWithMotionDisabled() {
        val app = compose.activity.application as AssistantRecoveryFirstReadApplication
        app.responseGate.countDown()
        awaitListAndNames()
        val recovery = compose.runOnIdle {
            animationScale.floatValue = 0f
            val workspace =
                checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
            // Let the app load history before measuring the card's presentation.
            val chat = workspace.chats.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            workspace.chats.history.open(chat)
            workspace.recovery
        }
        val skeleton = compose.onNodeWithTag("assistant_recovery_skeleton")
        val loadingLabel = "Loading recovery options…"
        val action = hasText("Continue") and hasClickAction()
        try {
            compose.waitUntil("Recovery details are pending", 10_000) {
                compose.runOnIdle { recovery.uiState.value.phase == ChatReadPhase.Loading }
            }
            compose.mainClock.autoAdvance = false
            compose.onNodeWithText("Personal chat").performClick()
            compose.waitUntil(10_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithText("Time limit reached").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(208)
            compose.onNodeWithText(loadingLabel).assertDoesNotExist()
            skeleton.assertDoesNotExist()
            compose.onNode(action).assertDoesNotExist()

            compose.mainClock.advanceTimeBy(80)
            skeleton.assertContentDescriptionEquals(loadingLabel).assertIsDisplayed()
            compose.onNodeWithText(loadingLabel).assertDoesNotExist()
        } finally {
            app.models.complete(
                UserModelCatalog(DefaultModelPreference(null, null, emptyMap()), emptyList()),
            )
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntilExactlyOneExists(action, 10_000)
        compose.onNode(action).assertIsDisplayed()
        skeleton.assertDoesNotExist()
    }
}
