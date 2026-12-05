package ai.okou.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(application = ForYouRootApplication::class, sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ForYouFeedbackRootTest : ForYouRootFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun theLastFeedbackReasonCanBeSubmittedAgainWhileTheErrorIsVisible() =
        resubmitLastFeedbackReason(keepCancelFixed = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h340dp")
    fun reasonsAndFailureCanScrollWithCancelPinnedAtLargeTextSize() = withLargeText {
        resubmitLastFeedbackReason(keepCancelFixed = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w600dp-h210dp")
    fun aVeryShortFeedbackPanelCanScrollToFailureAndCancelAtLargeTextSize() = withLargeText {
        resubmitLastFeedbackReason(keepCancelFixed = false)
    }

    private fun withLargeText(check: () -> Unit) {
        val fontScale = RuntimeEnvironment.getFontScale()
        try {
            RuntimeEnvironment.setFontScale(2f)
            compose.activityRule.scenario.recreate()
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            check()
        } finally {
            RuntimeEnvironment.setFontScale(fontScale)
        }
    }

    private fun resubmitLastFeedbackReason(keepCancelFixed: Boolean) {
        val fixture = feed
        fixture.failFeedback = true
        openFeed()
        compose.onNodeWithText(label(R.string.for_you_feedback)).performScrollTo().performClick()
        val reason = compose.onNodeWithText(label(R.string.for_you_feedback_dismiss))
        val cancel = compose.onNodeWithText(label(R.string.settings_cancel))
        reason.performScrollTo().assertIsDisplayed()
        val cancelBounds =
            if (keepCancelFixed) cancel.assertIsDisplayed().getUnclippedBoundsInRoot() else null
        reason.performTouchInput { click() }

        val failure = compose.onNodeWithText(label(R.string.for_you_action_failed))
        compose.waitUntil(10_000) { failure.fetchSemanticsNodeOrNull() != null }
        assertEquals(1, fixture.feedback.size)
        val retry = compose.onNodeWithText(label(R.string.retry))
        for (node in listOf(failure, retry)) {
            if (!node.isDisplayed()) node.performScrollTo()
            node.assertIsDisplayed()
        }
        if (cancelBounds == null) cancel.performScrollTo().assertIsDisplayed()

        fixture.failFeedback = false
        reason.performScrollTo().assertIsDisplayed()
        if (cancelBounds != null)
            assertEquals(cancelBounds, cancel.assertIsDisplayed().getUnclippedBoundsInRoot())
        reason.performTouchInput { click() }
        awaitText(NEXT_SUGGESTION_TITLE)
        assertEquals(2, fixture.feedback.size)
        assertEquals(fixture.feedback[0], fixture.feedback[1])
    }
}
