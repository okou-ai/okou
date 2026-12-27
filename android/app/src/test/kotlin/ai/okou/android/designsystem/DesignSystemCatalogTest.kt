package ai.okou.android.designsystem

import ai.okou.android.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.catalog.*
import ai.okou.android.designsystem.foundations.OkouDarkColors
import android.util.TypedValue
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-notnight",
    application = TestOkouApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DesignSystemCatalogTest :
    ActivityLaunchFixture<DesignSystemCatalogActivity>({
        createAndroidComposeRule<DesignSystemCatalogActivity>(it)
    }) {

    @Test
    @Config(qualifiers = "en-rUS-w852dp-h883dp")
    fun aWideWindowCentersTheIndexAtTheReadableWidth() {
        val row = compose.onNodeWithText("Color").bounds()
        val root = compose.onRoot().bounds()
        val margin = (root.width - 440.dp) / 2
        assertTrue("row starts at ${row.left}", row.left >= margin)
        assertTrue("row ends at ${row.right}", row.right <= root.width - margin)
    }

    @Test
    fun theCodeSampleHasTheCopyButtonAMessageHas() {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Content"))
        compose.onNodeWithText("Content").performClick()
        compose
            .onNodeWithContentDescription(
                compose.activity.getString(UiR.string.conversation_code_copy),
            )
            .assertExists()
    }

    @Test
    fun darkAppearanceUpdatesNativeSelectionAndTextOnTheIndexAndOnAPage() {
        val activity = compose.activity
        compose.onNodeWithContentDescription("Dark appearance").assertIsOff().clickAndSettle()
        assertSame(activity, compose.activity)
        onIdle {
            val light = TypedValue()
            val theme = activity.window.context.theme
            assertTrue(theme.resolveAttribute(android.R.attr.isLightTheme, light, true))
            assertEquals(0, light.data)
        }
        assertReadsInTheDark("Mobile Design System", OkouDarkColors.groupedBackground)
        compose.onNodeWithText("Selection & input").scrollAndClick()
        assertReadsInTheDark("Example preference", OkouDarkColors.scheme.background)
    }

    private fun assertReadsInTheDark(text: String, background: Color) {
        // Capture the label alone so the adjacent switch cannot supply the bright pixels.
        val pixels = compose.onNodeWithText(text, useUnmergedTree = true).pixels()
        assertTrue(
            "$text needs a dark background",
            pixels.countColor(background) > pixels.width * pixels.height / 2,
        )
        assertTrue(
            "$text needs light text",
            pixels.containsColor(OkouDarkColors.scheme.onSurface, tolerance = 0.05f),
        )
    }

    @Test
    fun goingBackReturnsToTheSamePlaceInTheIndex() {
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Connectors"))
        compose.onNodeWithText("Connectors").performClick()
        compose.onNodeWithText(CatalogPage.Connectors.summary).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").clickAndSettle()
        compose.onNodeWithText("Connectors").assertIsDisplayed()
    }

    @Test
    fun aLinkedPageGoesBackToThePageThatOpenedIt() {
        compose.onNodeWithText("Color").performClick()
        compose.onNodeWithText("Color tokens").scrollAndClick()
        compose.onNodeWithText(CatalogPage.ColorTokens.summary).assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").clickAndSettle()
        compose.onNodeWithText("Color tokens").assertIsDisplayed()
    }
}

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DesignSystemCatalogPageTest : ActivityComposeFixture() {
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
    fun statusAndFeedbackSpecimensPauseBelowStartedAndResume() {
        val maxState = mutableStateOf(Lifecycle.State.RESUMED)
        val scale = mutableFloatStateOf(1f)
        compose.runWithManualClock {
            compose.setOkouContent {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    ScopedEntryLifecycleOwner(maxState.value) {
                        CatalogPageContent(CatalogPage.StatusAndFeedback)
                    }
                }
            }
            fun capture() = compose.onRoot().captureToImage().asAndroidBitmap()

            fun assertMotion(animated: Boolean) {
                val before = capture()
                advanceAndSettle(400)
                assertEquals(
                    "Catalog animation at ${maxState.value}",
                    animated,
                    !before.sameAs(capture()),
                )
            }

            advanceAndSettle(400)
            assertMotion(animated = true)

            onIdle { maxState.value = Lifecycle.State.CREATED }
            repeat(2) { nextFrameAndSettle() }
            assertMotion(animated = false)

            onIdle { maxState.value = Lifecycle.State.STARTED }
            advanceAndSettle(400)
            assertMotion(animated = true)
        }
    }
}
