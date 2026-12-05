package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.foryou.ForYouAction
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.ViewModelProvider
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouComposerWorkflowRootTest : ForYouRootFixture() {
    @Test
    fun composerTouchesKeepSuggestionsAndCardTouchesDismissWithoutChangingTheDraft() {
        ComposerWorkflowApiFixture(feed.composer)
        openDirection()
        val input = compose.onNodeWithTag("message_input")
        input.performTextInput("/rel")
        awaitText("/release-check")
        compose.onNodeWithTag("chat_input_card").performTouchInput { click(Offset(centerX, 2f)) }
        compose.onNodeWithTag("composer-workflow-popup").assertIsDisplayed()

        compose.onNodeWithText(FIRST_SUGGESTION_TITLE).performTouchInput { click() }
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        input.assertTextContains("/rel").performTextReplacement("/release-c")
        awaitText("/release-check")
        compose.onNodeWithText("/release-check").performClick()
        input.assertTextContains("/release-check ")
        compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
        assertTrue(feed.composer.inputs.isEmpty())
    }

    @Test
    fun lockingTheDirectionClosesOptionsAndRejectionRestoresEditingWithoutReopeningThem() {
        ComposerWorkflowApiFixture(feed.composer)
        val submitted = CountDownLatch(1)
        val release = CountDownLatch(1)
        feed.composer.rejectSend = true
        feed.composer.beforeSendReturn = {
            submitted.countDown()
            release.await()
        }
        try {
            openDirection()
            compose.onNodeWithTag("message_input").performTextInput("/rel")
            awaitText("/release-check")
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.onNodeWithTag("chat-options-workflows").assertIsDisplayed()
            compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
            compose.runOnIdle {
                val session = ViewModelProvider(compose.activity)[SessionModel::class.java]
                val model = checkNotNull(session.uiState.value.ready?.forYou)
                model.act(FIRST_SUGGESTION, ForYouAction.SendDirection(null))
                assertTrue(model.state.value.busy)
            }
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                submitted.count == 0L
            }
            compose.onNodeWithTag("chat-options-workflows").assertDoesNotExist()
            compose.onNodeWithTag("chat-options-button").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithTag("composer-workflow-popup").assertDoesNotExist()
            compose.onNodeWithTag("message_input").assertIsNotEnabled().assertTextContains("/rel")
        } finally {
            release.countDown()
        }
        awaitText(label(R.string.composer_first_send_rejected))
        compose.onNodeWithTag("message_input").assertIsEnabled().assertTextContains("/rel")
        compose.onNodeWithTag("chat-options-button").assertIsEnabled()
        compose.onNodeWithTag("chat-options-workflows").assertDoesNotExist()
        compose.onNodeWithTag("chat-options-button").performClick()
        compose.onNodeWithTag("chat-options-files").assertIsDisplayed()
        compose.onNodeWithTag("chat-options-workflows").assertIsDisplayed()
    }

    private fun openDirection() {
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_write)).performScrollTo().performClick()
        awaitDestination("Personal chat")
    }
}
