package ai.okou.android

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
class ContentEmptyStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun illustratedGroupFitsTheResultViewportOrFallsBackToText() {
        val height = mutableStateOf(360.dp)
        compose.setContent {
            OkouTheme(dark = false) {
                ContentEmptyState(
                    R.string.chat_empty_unread,
                    Modifier.width(300.dp).height(height.value).testTag("empty_viewport"),
                )
            }
        }
        val viewport = compose.onNodeWithTag("empty_viewport")
        val image = compose.onNodeWithTag("content-empty-illustration")
        val label = compose.onNodeWithText("No unread chats")

        image.assertWidthIsEqualTo(160.dp).assertHeightIsEqualTo(130.dp)
        val frame = viewport.getUnclippedBoundsInRoot()
        val art = image.getUnclippedBoundsInRoot()
        val text = label.getUnclippedBoundsInRoot()
        assertEquals(16.dp, text.top - art.bottom)
        val spareTop = art.top - frame.top - 16.dp
        val spareBottom = frame.bottom - text.bottom - 16.dp
        assertEquals((spareTop * 1.5f).value, spareBottom.value, 1.dp.value)

        compose.runOnIdle { height.value = 178.dp }
        image.assertWidthIsEqualTo(112.dp).assertHeightIsEqualTo(91.dp)
        assertEquals(
            12.dp,
            label.getUnclippedBoundsInRoot().top - image.getUnclippedBoundsInRoot().bottom,
        )

        compose.runOnIdle { height.value = 122.dp }
        image.assertDoesNotExist()
        val fallback = label.assertIsDisplayed().getUnclippedBoundsInRoot()
        val shortFrame = viewport.getUnclippedBoundsInRoot()
        assertEquals(16.dp, fallback.left - shortFrame.left)
        assertEquals(24.dp, fallback.top - shortFrame.top)
    }
}
