package ai.okou.android

import ai.okou.android.core.ui.R as UiR
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35], qualifiers = "en-rUS-w920dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouCreditExpiryRootTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val application
        get() = RuntimeEnvironment.getApplication() as ForYouRootApplication

    @After fun close() = application.close(compose)

    @Test
    fun anUnconfirmedWeeklyReminderCanBeAcknowledgedAgainInPlace() {
        val feed = application.feed
        feed.empty = true
        feed.creditReminderDays = 7
        feed.failDismiss = true
        val dismissStarted = CountDownLatch(1)
        val releaseDismiss = CountDownLatch(1)
        feed.beforeDismiss = {
            dismissStarted.countDown()
            releaseDismiss.await()
        }
        application.releaseSummary.countDown()

        val inbox = hasTestTag("for_you_entry")
        val unread = SemanticsProperties.StateDescription
        await(inbox and SemanticsMatcher.expectValue(unread, "1 unread card"))
        val entry = compose.onNodeWithTag("for_you_entry")
        entry.performClick()
        val title = label(R.string.for_you_credit_expiry_week)
        await(hasText(title))
        await(inbox and SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS), feed.reads)

        val acknowledge = compose.onNodeWithText(label(R.string.for_you_credit_expiry_acknowledge))
        val bounds = acknowledge.getUnclippedBoundsInRoot()
        val hit = acknowledge.fetchSemanticsNode().touchBoundsInRoot
        assertTrue(
            with(compose.density) { hit.width.toDp() >= 48.dp && hit.height.toDp() >= 48.dp },
        )
        try {
            acknowledge.performClick()
            compose.waitUntil(10_000) { dismissStarted.count == 0L }
            acknowledge.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(bounds, acknowledge.getUnclippedBoundsInRoot())
            compose.onNodeWithText(title).assertIsDisplayed()
            acknowledge.performTouchInput { click() }
            assertEquals(listOf(EXPIRING_CREDITS), feed.dismissals)
        } finally {
            releaseDismiss.countDown()
        }

        val snackbar =
            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)
        compose.waitUntil(10_000) {
            compose.onAllNodes(snackbar, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose
            .onNodeWithText(label(R.string.for_you_credit_expiry_acknowledge_failed))
            .assertIsDisplayed()
        compose.onNodeWithText(label(UiR.string.okou_retry)).assertDoesNotExist()
        compose.onNodeWithText(title).assertIsDisplayed()
        acknowledge.assertIsDisplayed().assertIsEnabled()
        assertEquals(bounds, acknowledge.getUnclippedBoundsInRoot())
        entry.assert(SemanticsMatcher.keyNotDefined(unread))

        feed.failDismiss = false
        acknowledge.performTouchInput { click() }
        await(hasText(label(R.string.for_you_empty)))
        acknowledge.assertDoesNotExist()
        compose.onNode(snackbar, useUnmergedTree = true).assertDoesNotExist()
        entry.assert(SemanticsMatcher.keyNotDefined(unread))
        assertEquals(listOf(EXPIRING_CREDITS, EXPIRING_CREDITS), feed.dismissals)
    }

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(10_000) { compose.onAllNodes(matcher).fetchSemanticsNodes().size == 1 }
        compose.onNode(matcher).assertIsDisplayed()
    }

    private fun label(id: Int) = compose.activity.getString(id)
}
