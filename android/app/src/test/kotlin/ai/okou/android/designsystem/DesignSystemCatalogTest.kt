package ai.okou.android.designsystem

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.catalog.CatalogPage
import ai.okou.android.designsystem.catalog.CatalogPageContent
import ai.okou.android.designsystem.catalog.OkouDesignSystemCatalog
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DesignSystemCatalogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun everyPageStartsOnOneMarginAndLeavesItsTitleToTheBar() {
        var page by mutableStateOf(CatalogPage.entries.first())
        compose.setContent {
            OkouTheme(dark = false) { Box { key(page) { CatalogPageContent(page) } } }
        }
        for (next in CatalogPage.entries) {
            compose.runOnIdle { page = next }
            val summary = compose.onNodeWithText(next.summary).getUnclippedBoundsInRoot()
            assertEquals(next.name, 24f, summary.left.value, 0.5f)
            val summaryTop = with(compose.density) { summary.top.toPx() }
            for (node in compose.onAllNodesWithText(next.title).fetchSemanticsNodes()) {
                assertTrue("${next.name} repeats its title", node.positionInRoot.y > summaryTop)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w852dp-h883dp")
    fun aWideWindowCentersTheIndexAtTheReadableWidth() {
        compose.setContent { OkouDesignSystemCatalog(initialDark = false) }
        val row = compose.onNodeWithText("Color").getUnclippedBoundsInRoot()
        val root = compose.onRoot().getUnclippedBoundsInRoot()
        val margin = (root.width - 440.dp) / 2
        assertTrue("row starts at ${row.left}", row.left >= margin)
        assertTrue("row ends at ${row.right}", row.right <= root.width - margin)
    }

    @Test
    fun theCodeSampleHasTheCopyButtonAMessageHas() {
        compose.setContent { OkouDesignSystemCatalog(initialDark = false) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Content"))
        compose.onNodeWithText("Content").performClick()
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(UiR.string.conversation_code_copy),
            )
            .assertExists()
    }

    @Test
    fun textReadsInTheDarkOnTheIndexAndOnAPage() {
        compose.setContent { OkouDesignSystemCatalog(initialDark = true) }
        assertReadsInTheDark("Mobile Design System")
        compose.onNodeWithText("Selection & input").performScrollTo().performClick()
        // Plain text that takes the page's content color, on the page as the shell draws it.
        assertReadsInTheDark("Example preference")
    }

    private fun assertReadsInTheDark(text: String) {
        val pixels = compose.onNodeWithText(text).captureToImage().toPixelMap()
        val brightest =
            (0 until pixels.width).maxOf { x ->
                (0 until pixels.height).maxOf { y -> pixels[x, y].luminance() }
            }
        assertTrue("$text: brightest pixel $brightest", brightest > 0.7f)
    }

    @Test
    fun goingBackReturnsToTheSamePlaceInTheIndex() {
        compose.setContent { OkouDesignSystemCatalog(initialDark = false) }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Connectors"))
        compose.onNodeWithText("Connectors").performClick()
        compose.onNodeWithText(CatalogPage.Connectors.summary).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Connectors").assertIsDisplayed()
    }

    @Test
    fun aLinkedPageGoesBackToThePageThatOpenedIt() {
        compose.setContent { OkouDesignSystemCatalog(initialDark = false) }
        compose.onNodeWithText("Color").performClick()
        compose.onNodeWithText("Color tokens").performScrollTo().performClick()
        compose.onNodeWithText(CatalogPage.ColorTokens.summary).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Color tokens").assertIsDisplayed()
    }
}
