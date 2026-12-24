package ai.okou.android.workflows

import ai.okou.android.OkouTheme
import ai.okou.android.state.WorkflowTab
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class WorkflowTabsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun keysMoveFocusAndSelectionInBothDirections() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            val direction = mutableStateOf(LayoutDirection.Ltr)
            val selected = mutableStateOf(WorkflowTab.Instructions)
            compose.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                    OkouTheme { WorkflowTabs(selected.value, pick = { selected.value = it }) }
                }
            }
            val instructions = compose.onNodeWithTag("workflow_tab_instructions")
            val automations = compose.onNodeWithTag("workflow_tab_automations")
            for (layout in LayoutDirection.entries) {
                compose.runOnIdle { direction.value = layout }
                instructions.performSemanticsAction(SemanticsActions.RequestFocus)
                instructions.assertIsFocused().performKeyInput { pressKey(Key.DirectionRight) }
                automations.assertIsSelected().assertIsFocused()
                instructions.assertIsNotSelected()
                automations.performKeyInput { pressKey(Key.DirectionLeft) }
                instructions.assertIsSelected().assertIsFocused()
                instructions.performKeyInput { pressKey(Key.MoveEnd) }
                automations.assertIsSelected().assertIsFocused()
                automations.performKeyInput { pressKey(Key.MoveHome) }
                instructions.assertIsSelected().assertIsFocused()
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "de-w840dp-h800dp-mdpi")
    fun largeLabelsWrapAndKeepTheSelectedTabVisibleThroughResize() {
        val width = mutableStateOf(840.dp)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme {
                    Box {
                        WorkflowTabs(
                            WorkflowTab.Automations,
                            pick = {},
                            modifier = Modifier.width(width.value),
                        )
                    }
                }
            }
        }
        val first = compose.onNodeWithTag("workflow_tab_instructions")
        val selected = compose.onNodeWithTag("workflow_tab_automations")
        val axis = SemanticsProperties.HorizontalScrollAxisRange
        fun offset() =
            compose
                .onNode(SemanticsMatcher.keyIsDefined(axis))
                .fetchSemanticsNode()
                .config[axis]
                .value()
        fun checkSelection() {
            selected.assertIsSelected().assertIsDisplayed()
            val tabWidth = selected.getUnclippedBoundsInRoot().width
            assertEquals(tabWidth, first.getUnclippedBoundsInRoot().width)
            assertEquals(tabWidth, selected.getBoundsInRoot().width)
        }
        checkSelection()
        assertEquals(0f, offset(), 0f)
        compose.runOnIdle { width.value = 200.dp }
        checkSelection()
        assertTrue(offset() > 0f)
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Automatisierungen", useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        assertTrue(layouts.single().lineCount > 1)
        assertFalse(layouts.single().hasVisualOverflow)

        compose.runOnIdle { width.value = 840.dp }
        checkSelection()
        first.assertIsDisplayed()
        assertEquals(0f, offset(), 0f)
    }
}
