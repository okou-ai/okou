package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.runtime.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w800dp-h640dp")
class ConversationCodeFocusTest {
    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    fun narrowingFullCodeReturnsFromExpandOnlyWhenInteractiveInKeyboardMode() {
        var mode by mutableStateOf(InputMode.Keyboard)
        val input = testInputModeManager({ mode })
        var wide by mutableStateOf(true)
        var interactive by mutableStateOf(true)
        val source = ConversationCodeSource("kotlin", "val x = 1", closed = true)
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalDestinationInteractive provides interactive,
                ) {
                    FullCodePage(source, wide, expanded = false, back = {}, expand = {})
                }
            }
        }

        val expand = compose.onNodeWithContentDescription("Expand code viewer")
        val back = compose.onNodeWithContentDescription("Back")
        for ((replacement, returning) in focusReturnModes) {
            compose.runOnIdle { wide = true }
            expand.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.runOnIdle {
                mode = replacement
                wide = false
                interactive = false
            }
            expand.assertDoesNotExist()
            back.assertIsNotFocused()
            compose.runOnIdle {
                mode = returning
                interactive = true
            }
            if (returning == InputMode.Keyboard) back.assertIsFocused()
            else {
                back.assertIsNotFocused()
                compose.runOnIdle { mode = InputMode.Keyboard }
                back.assertIsNotFocused()
            }
        }

        compose.runOnIdle { wide = true }
        val copy = compose.onNodeWithContentDescription("Copy code")
        copy.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        compose.runOnIdle { wide = false }
        copy.assertIsFocused()
    }
}
