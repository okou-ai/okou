package ai.okou.android

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
                ContentEmpty(
                    R.string.chat_empty_unread,
                    viewportHeight = height.value,
                    modifier =
                        Modifier.width(300.dp).height(height.value).testTag("empty_viewport"),
                    horizontalInset = 16.dp,
                )
            }
        }
        val viewport = compose.onNodeWithTag("empty_viewport")
        val image = compose.onNodeWithTag("content-empty-illustration")
        val label = compose.onNodeWithText("No unread chats")

        val frame = viewport.getUnclippedBoundsInRoot()
        val art = image.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(130f, (art.bottom - art.top).value, 1f)
        assertTrue(art.right - art.left <= 160.dp)
        val text = label.getUnclippedBoundsInRoot()
        assertEquals(16.dp, text.top - art.bottom)
        val illustratedLayouts = mutableListOf<TextLayoutResult>()
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(illustratedLayouts))
        }
        val illustratedStyle = illustratedLayouts.single().layoutInput.style
        assertEquals(OkouTypography.titleMedium.fontSize, illustratedStyle.fontSize)
        assertEquals(OkouTypography.titleMedium.lineHeight, illustratedStyle.lineHeight)
        assertEquals(OkouTypography.titleMedium.letterSpacing, illustratedStyle.letterSpacing)
        assertEquals(FontWeight.Medium, illustratedStyle.fontWeight)
        val spareTop = art.top - frame.top - 16.dp
        val spareBottom = frame.bottom - text.bottom - 16.dp
        assertEquals((spareTop * 1.5f).value, spareBottom.value, 1.dp.value)

        compose.runOnIdle { height.value = 178.dp }
        val compactArt = image.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(91f, (compactArt.bottom - compactArt.top).value, 1f)
        assertTrue(compactArt.right - compactArt.left <= 112.dp)
        assertEquals(
            12.dp,
            label.getUnclippedBoundsInRoot().top - compactArt.bottom,
        )

        compose.runOnIdle { height.value = 122.dp }
        image.assertDoesNotExist()
        val fallback = label.assertIsDisplayed().getUnclippedBoundsInRoot()
        val shortFrame = viewport.getUnclippedBoundsInRoot()
        assertEquals(16.dp, fallback.left - shortFrame.left)
        assertEquals(24.dp, fallback.top - shortFrame.top)
        val fallbackLayouts = mutableListOf<TextLayoutResult>()
        label.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(fallbackLayouts))
        }
        assertEquals(
            illustratedStyle.copy(textAlign = TextAlign.Start),
            fallbackLayouts.single().layoutInput.style,
        )
    }
}
