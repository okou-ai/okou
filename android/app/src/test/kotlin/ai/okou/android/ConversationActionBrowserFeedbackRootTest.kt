package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.unit.height
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ChatListDraftApplication::class,
)
internal class ConversationActionBrowserFeedbackRootTest : ChatListRootTestFixture() {
    @Test
    fun missingEmailAppShowsFeedbackInTheOriginatingConversation() {
        val app = compose.activity.application as ChatListApplication
        app.fixture.historyReply = "Contact [Email support](mailto:support@example.org)."
        app.responseGate.countDown()
        awaitListAndNames()
        compose.onNodeWithText("Personal chat").performClick()
        val reply = "Contact Email support."
        compose.waitUntilExactlyOneExists(hasText(reply), 10_000)

        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            compose.onNodeWithText(reply).performFirstLinkClick()
            val feedback =
                hasText(app.getString(UiR.string.mail_app_unavailable)) and
                    hasAnyAncestor(hasTestTag("conversation_feedback"))
            compose.waitUntilExactlyOneExists(feedback, 10_000)
            compose.onNode(feedback).assertIsDisplayed()
        } finally {
            android.checkActivities(false)
        }
    }

    @Test
    fun missingBrowserLeavesTheWalletCardInPlaceAndShowsConversationFeedback() {
        val app = compose.activity.application as ChatListApplication
        app.fixture.historyReply =
            "https://hooks.stripe.com/3d_secure_2/hosted/example?signature=a_"
        app.responseGate.countDown()
        awaitListAndNames()
        compose.onNodeWithText("Personal chat").performClick()
        val label = app.getString(R.string.handoff_wallet_open_link)
        compose.waitUntilExactlyOneExists(hasText(label), 10_000)
        val button = compose.onNodeWithText(label).assertIsDisplayed()
        val card = compose.onNodeWithTag("conversation_handoff")
        val cardHeight = card.getUnclippedBoundsInRoot().height
        val feedback =
            hasText(app.getString(UiR.string.browser_unavailable)) and
                hasAnyAncestor(hasTestTag("conversation_feedback"))

        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            button.performClick()
            compose.waitUntilExactlyOneExists(feedback, 10_000)
            compose.onNode(feedback).assertIsDisplayed()
            assertEquals(cardHeight, card.getUnclippedBoundsInRoot().height)
        } finally {
            android.checkActivities(false)
        }
    }
}
