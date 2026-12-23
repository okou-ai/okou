package ai.okou.android.settings

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.GraphicsMode

internal class CreditUsageTabsTest : SettingsLayoutFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun adminKeysSwitchUsageAndLosingAccessReturnsToMyRange() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val direction = mutableStateOf(LayoutDirection.Ltr)
            val admin = mutableStateOf(true)
            val selected = mutableStateOf(CreditUsageTab.Mine)
            compose.setScaledContent(widthDp = 320, fontScale = 2f) {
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
        text(label, useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        assertFalse(label, layouts.single().hasVisualOverflow)
    }
}
