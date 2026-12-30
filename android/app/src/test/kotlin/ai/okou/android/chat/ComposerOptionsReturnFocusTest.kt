package ai.okou.android.chat

import ai.okou.android.*
import android.graphics.Insets
import android.view.WindowInsets
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerOptionsReturnFocusTest : ActivityFileFixture() {
    private val target = ComposerTarget()

    @Test
    @KeyboardInput
    fun composerOptionsReturnPreservesEditorFocusSelectionAndImeInBothModes() {
        checkEditorReturn(listOf(InputMode.Touch, InputMode.Keyboard))
    }

    @Test
    fun reopeningBeforeFocusReturnsPreservesSelectionAndRestoresTheImeOnce() {
        checkEditorReturn(listOf(InputMode.Touch)) {
            dispatchActivityIme(visible = false)
            compose.runWithManualClock {
                dismissByDragHandle()
                // Reopen on the first frame without the dialog, before the editor regains focus.
                compose.mainClock.advanceTimeUntil(1_000) { !hasAny(hasTestTag("connector-sheet")) }
                tag("message_input").assertIsNotFocused()
                clickBeforeNextFrame(tag("chat-options-button"))
            }
            waitTag("connector-sheet")
        }
    }

    private fun checkEditorReturn(modes: List<InputMode>, beforeDismiss: () -> Unit = {}) {
        withDraftComposer { model ->
            var mode by mutableStateOf(InputMode.Touch)
            var keyboardShows = 0
            val keyboardController =
                object : SoftwareKeyboardController {
                    override fun show() {
                        keyboardShows++
                    }

                    override fun hide() {}
                }
            val input = testInputModeManager({ mode })
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalSoftwareKeyboardController provides keyboardController,
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(model, target)
                    }
                }
            }

            waitExists(hasTestTag("message_input") and isEnabled())
            val editor = tag("message_input")
            editor.performClick().assertIsFocused().performTextInput("Release checklist")
            editor.performTextInputSelection(TextRange(3, 10))
            dispatchActivityIme(visible = true)

            for (returnMode in modes) {
                val showsBefore = keyboardShows
                tag("chat-options-button").clickAndExpect { waitTag("connector-sheet") }
                compose.runOnIdle { mode = returnMode }
                beforeDismiss()
                assertEquals(showsBefore, keyboardShows)
                dismissByDragHandle()
                waitGone(hasTestTag("connector-sheet"))
                compose.waitForIdle()
                editor.assertTextContains("Release checklist").assertIsFocused()
                assertEquals(TextRange(3, 10), editor.selectionRange())
                assertEquals(showsBefore + 1, keyboardShows)
                tag("chat-options-button").assertIsNotFocused()
            }
        }
    }

    private fun dispatchActivityIme(visible: Boolean) {
        val ime = WindowInsets.Type.ime()
        val height = if (visible) 240 else 0
        compose.runOnIdle {
            val _ =
                compose.activity.window.decorView.dispatchApplyWindowInsets(
                    WindowInsets.Builder()
                        .setInsets(ime, Insets.of(0, 0, 0, height))
                        .setVisible(ime, visible)
                        .build(),
                )
        }
        compose.waitForIdle()
    }
}
