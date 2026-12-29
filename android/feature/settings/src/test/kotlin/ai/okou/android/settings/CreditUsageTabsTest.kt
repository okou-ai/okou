package ai.okou.android.settings

import ai.okou.android.OkouTheme
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.*
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal class CreditUsageTabsTest : SettingsLayoutFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 2f)
    fun adminKeysSwitchUsageAndLosingAccessReturnsToMyRange() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val direction = mutableStateOf(LayoutDirection.Ltr)
            val admin = mutableStateOf(true)
            val selected = mutableStateOf(CreditUsageTab.Mine)
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                        CreditUsageContent(
                            workspaceName = "Acme",
                            state = CreditUsageState(selectedTab = selected.value),
                            showTeamTab = admin.value,
                            orgMembers = emptyList(),
                            onSelectTab = { selected.value = it },
                            onSelectRange = {},
                            onOpenChat = {},
                        )
                    }
                }
            }
            val mine = text("My usage")
            val team = text("Team usage")
            for (layout in LayoutDirection.entries) {
                compose.runOnIdle { direction.value = layout }
                mine.performSemanticsAction(SemanticsActions.RequestFocus)
                mine.assertIsFocused().performKeyInput { pressKey(Key.DirectionLeft) }
                assertSelectedTabVisible("Team usage")
                mine.assertIsNotSelected()
                text("Billing period").assertIsSelected()
                team.performKeyInput { pressKey(Key.DirectionRight) }
                assertSelectedTabVisible("My usage")
                mine.performKeyInput { pressKey(Key.MoveEnd) }
                team.assertIsSelected().assertIsFocused()
                team.performKeyInput { pressKey(Key.MoveHome) }
                mine.assertIsSelected().assertIsFocused()
            }
            team.performClick().assertIsSelected()
            compose.runOnIdle { admin.value = false }
            mine.assertDoesNotExist()
            team.assertDoesNotExist()
            text("Today").assertIsSelected()
            text("Billing period").assertIsNotSelected()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    private fun assertSelectedTabVisible(label: String) {
        val tab = text(label).assertIsSelected().assertIsFocused().assertIsDisplayed()
        assertEquals(tab.getUnclippedBoundsInRoot().width, tab.getBoundsInRoot().width)
        val layouts = mutableListOf<TextLayoutResult>()
        val textNode = text(label, useUnmergedTree = true)
        textNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        val visible = textNode.fetchSemanticsNode().boundsInRoot
        assertEquals("$label width was clipped", layout.size.width.toFloat(), visible.width, 1f)
        assertEquals("$label height was clipped", layout.size.height.toFloat(), visible.height, 1f)
        assertFalse("$label overflowed vertically", layout.didOverflowHeight)
        // Semantics can center a short label in a wider paragraph. Check the glyph span.
        for (line in 0 until layout.lineCount) {
            assertFalse("$label was ellipsized", layout.isLineEllipsized(line))
            val width = layout.getLineRight(line) - layout.getLineLeft(line)
            assertTrue("$label needs $width px in $visible", width <= visible.width + 1f)
        }
    }
}
