package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ChatListApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ChatListVisualFeedbackRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w440dp-h900dp-440dpi")
    fun theLoadingRowHoldsTheFirstRowsPlaceAtLargeText() =
        withTestFontScale(2f, recreate = { compose.activityRule.scenario.recreate() }) {
            assertEquals(2f, compose.activity.resources.configuration.fontScale, 0f)
            compose.mainClock.advanceTimeBy(320)
            val loading =
                compose
                    .onNodeWithTag("chat_list_loading")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            val forYou = compose.onNodeWithTag("for_you_entry").getUnclippedBoundsInRoot()
            assertEquals(forYou.bottom, loading.top)
            assertTrue(loading.bottom - loading.top >= OkouControl.listRow)
            startList()
            compose.onNodeWithTag("chat_list_loading").assertDoesNotExist()
            val project = text("Research").getUnclippedBoundsInRoot()
            assertEquals(forYou.bottom, project.top)
            // As on iOS, a hairline closes the projects before the chats.
            val divider =
                compose
                    .onNodeWithTag("projects_divider", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            assertEquals(project.bottom, divider.top)
            assertEquals(divider.bottom, chatRow().getUnclippedBoundsInRoot().top)
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp-mdpi")
    fun rowHoverAndKeyboardFocusKeepTheirOwnFeedback() = withKeyboardMode {
        startList()
        val chat = chatRow()
        val project = text("Research")
        // Sidebar rows sit on the sidebar ground; the selected pill is its translucent state fill.
        val tokens = okouColors(dark = false).tokens
        val ground = tokens.sidebar
        val foreground = tokens.sidebarForeground
        val selected = tokens.stateSelected.compositeOver(ground)
        val ordinaryHover = foreground.copy(alpha = .08f).compositeOver(ground)
        val selectedHover = foreground.copy(alpha = .08f).compositeOver(selected)

        fun assertColor(actual: Color, expected: Color) {
            val sameColor =
                abs(expected.red - actual.red) <= 1.01f / 255 &&
                    abs(expected.green - actual.green) <= 1.01f / 255 &&
                    abs(expected.blue - actual.blue) <= 1.01f / 255
            assertTrue("Row pixel expected $expected but was $actual", sameColor)
        }

        fun assertFocusOutline(row: SemanticsNodeInteraction, surface: Color, outline: Color) {
            val pixels = row.captureToImage().toPixelMap()
            val x = pixels.width / 2
            assertColor(pixels[x, 0], surface)
            assertColor(pixels[x, 2], surface)
            assertColor(pixels[x, 3], outline)
            assertColor(pixels[x, 4], outline)
            assertColor(pixels[x, 5], surface)
        }

        project.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertFocusOutline(project, ground, foreground)
        project.performMouseInput { moveTo(center) }
        assertFocusOutline(project, ordinaryHover, foreground)
        chat.performMouseInput { moveTo(center) }
        project.assertIsFocused()
        assertFocusOutline(project, ground, foreground)
        val chatPixels = chat.captureToImage().toPixelMap()
        assertColor(chatPixels[chatPixels.width / 2, 0], ordinaryHover)
        chat.performMouseInput { exit() }
        // Keep the native press ripple out of the hover and focus captures.
        chat
            .performSemanticsAction(SemanticsActions.OnClick)
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        chat.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        assertFocusOutline(chat, selected, foreground)
        chat.performMouseInput { enter(center) }
        assertFocusOutline(chat, selectedHover, foreground)
    }
}
