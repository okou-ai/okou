package ai.okou.android

import android.os.Looper
import android.view.WindowManager.LayoutParams
import android.view.inspector.WindowInspector
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h820dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextSelectionDropdownTest : CoreUiActivityFixture() {
    private fun openMenu(target: SemanticsNodeInteraction, action: Int): SemanticsNodeInteraction {
        val label = compose.activity.getString(action)
        val item = hasText(label) and hasAnyAncestor(isPopup())
        target.performMouseInput { click(button = MouseButton.Secondary) }
        compose.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            compose.onAllNodes(item).fetchSemanticsNodes().isNotEmpty()
        }
        return compose.onNode(item).assertIsDisplayed()
    }

    private fun popupLayoutParams() =
        WindowInspector.getGlobalWindowViews()
            .mapNotNull { it.layoutParams as? LayoutParams }
            .single { it.type == LayoutParams.TYPE_APPLICATION_SUB_PANEL }

    @Test
    fun dialogMenuKeepsTheWindowAndSelectionThroughEscapeAndCutsTheSelectedText() =
        compose.withKeyboardInput {
            compose.setContent {
                OkouTheme(dark = true) {
                    OkouConfirmationDialog(
                        title = "Rename",
                        confirm = "Save",
                        onDismiss = {},
                        onConfirm = {},
                        secure = true,
                    ) {
                        OkouOutlinedTextField(rememberTextFieldState(), "Name")
                    }
                }
            }
            val field = compose.onNode(hasSetTextAction())
            field.performTextReplacement("New project")
            val range = TextRange(0, 4)
            field.performTextInputSelection(range)
            val cut = openMenu(field, android.R.string.cut)
            assertTrue(popupLayoutParams().flags and LayoutParams.FLAG_SECURE != 0)
            cut.performKeyInput {
                pressKey(Key.MoveHome)
                pressKey(Key.DirectionDown)
            }
            compose
                .onNodeWithText(compose.activity.getString(android.R.string.copy))
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Escape) }
            field.assertIsFocused()
            assertEquals(
                range,
                field.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
            )

            openMenu(field, android.R.string.cut).performClick()
            field.assertTextContains("project")
            compose.onNodeWithTag("workspace_popup").assertDoesNotExist()
        }
}
