package ai.okou.android.designsystem

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.catalog.*
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DesignSystemCatalogTest : ActivityComposeFixture() {

    @Test
    fun everyPageStartsOnOneMarginAndLeavesItsTitleToTheBar() {
        var page by mutableStateOf(CatalogPage.entries.first())
        compose.setOkouContent { Box { key(page) { CatalogPageContent(page) } } }
        for (next in CatalogPage.entries) {
            onIdle { page = next }
            val summary = compose.onNodeWithText(next.summary).bounds()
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
        val row = compose.onNodeWithText("Color").bounds()
        val root = compose.onRoot().bounds()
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
        compose.onNodeWithText("Selection & input").scrollAndClick()
        // Plain text that takes the page's content color, on the page as the shell draws it.
        assertReadsInTheDark("Example preference")
    }

    private fun assertReadsInTheDark(text: String) {
        val pixels = compose.onNodeWithText(text).pixels()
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
        compose.onNodeWithText("Color tokens").scrollAndClick()
        compose.onNodeWithText(CatalogPage.ColorTokens.summary).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Color tokens").assertIsDisplayed()
    }

    @Test
    fun statusAndFeedbackSpecimensPauseBelowStartedAndResume() {
        val maxState = mutableStateOf(Lifecycle.State.RESUMED)
        val scale = mutableFloatStateOf(1f)
        compose.mainClock.autoAdvance = false
        try {
            compose.setOkouContent {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ScopedEntryLifecycleOwner(maxState.value) {
                        CatalogPageContent(CatalogPage.StatusAndFeedback)
                    }
                }
            }
            advanceAndSettle(400)
            val activeBefore = compose.onRoot().captureToImage().asAndroidBitmap()
            advanceAndSettle(400)
            assertFalse(
                "Expected catalog running specimens to animate while RESUMED",
                activeBefore.sameAs(compose.onRoot().captureToImage().asAndroidBitmap()),
            )

            onIdle { maxState.value = Lifecycle.State.CREATED }
            repeat(2) {
                nextFrameAndSettle()
            }
            val paused = compose.onRoot().captureToImage().asAndroidBitmap()
            advanceAndSettle(400)
            assertTrue(
                "Expected catalog running and progress specimens to pause at CREATED",
                paused.sameAs(compose.onRoot().captureToImage().asAndroidBitmap()),
            )

            onIdle { maxState.value = Lifecycle.State.STARTED }
            advanceAndSettle(400)
            val resumedBefore = compose.onRoot().captureToImage().asAndroidBitmap()
            advanceAndSettle(400)
            assertFalse(
                "Expected catalog running specimens to resume animating at STARTED",
                resumedBefore.sameAs(compose.onRoot().captureToImage().asAndroidBitmap()),
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
