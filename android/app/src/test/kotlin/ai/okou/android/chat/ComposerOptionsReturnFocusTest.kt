package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.BuiltinTemplates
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
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.annotation.Config

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal class ComposerOptionsReturnFocusTest : ActivityFileFixture() {
    private val target = ComposerTarget()
    private val modeCombinations =
        listOf(
            InputMode.Keyboard to InputMode.Keyboard,
            InputMode.Keyboard to InputMode.Touch,
            InputMode.Touch to InputMode.Keyboard,
            InputMode.Touch to InputMode.Touch,
        )

    private class FakeChromeProfiles : ComposerChromeProfiles {
        override val enabled: Flow<Boolean> = MutableStateFlow(true)

        override fun isEnabledNow(): Boolean = true

        override suspend fun ensureEnabled() {}

        override fun observeProfiles(
            deviceId: String,
            isRequestCurrent: () -> Boolean,
        ): Flow<ComposerChromeProfileRead> =
            MutableStateFlow<ComposerChromeProfileRead>(ComposerChromeProfileRead.Loading)
    }

    private fun emptyBuiltinTemplates() =
        BuiltinTemplates(
            presentations = emptyList(),
            documents = emptyList(),
            illustrations = emptyList(),
            posters = emptyList(),
            technicalImages = emptyList(),
            productMaterialImages = emptyList(),
            websites = emptyList(),
            workflows = emptyList(),
        )

    private fun computerMentions(): ComposerMentions =
        ComposerMentions(
            directory = emptyComposerMentionDirectory(),
            loadComputers = null,
            loadArtifacts = null,
            invalidations = emptyFlow(),
            authorized = { true },
            sessionFailure = { throw it },
            chromeProfiles = FakeChromeProfiles(),
        )

    private fun computerDraft(): EditableComposerDraft {
        val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Mac")
        return EditableComposerDraft(
            text = "@Mac",
            dirty = true,
            mentions = listOf(ComposerInlineMention(0, 4, computer)),
        )
    }

    private fun verifyOptionRowFourModes(
        rowMatcher: SemanticsMatcher,
        draft: EditableComposerDraft = EditableComposerDraft(),
        mentionSource: ComposerMentions? = null,
    ) = compose.withKeyboardInput {
        withDraftComposer(
            compose.activity,
            temporary.root,
            draft = draft,
            wrapService = { service ->
                object : ChatComposerService by service {
                    override val templateService =
                        ComposerTemplateService(
                            builtins = { emptyBuiltinTemplates() },
                            workspace = { emptyList() },
                        )
                }
            },
            mentionSource = mentionSource,
        ) { model ->
            var mode by mutableStateOf(InputMode.Keyboard)
            val input = testInputModeManager({ mode })
            val modelControls = FakeComposerModelControls()
            compose.runOnUiThread { model.open(target) }
            compose.setOkouContent {
                CompositionLocalProvider(LocalInputModeManager provides input) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        ChatComposerField(
                            model,
                            target,
                            modelControls = modelControls,
                            compactForIme = true,
                        )
                    }
                }
            }
            if (mentionSource != null) {
                waitMainIdle { model.uiState.value.mentions(target).size == 1 }
            }
            waitExists(hasTestTag("chat-options-button") and isEnabled())

            val sheetBack = hasContentDescription("Back") and hasAnyAncestor(isDialog())
            for ((openMode, returnMode) in modeCombinations) {
                compose.runOnIdle { mode = openMode }
                tag("chat-options-button").performClick()
                waitExists(rowMatcher and isEnabled())
                val row = node(rowMatcher)
                if (openMode == InputMode.Keyboard) {
                    row.performScrollTo().focus(assertSuccess = false).assertIsFocused()
                    row.press(Key.Enter)
                } else {
                    row.performScrollTo().assertIsNotFocused().performClick()
                }
                waitExists(sheetBack)
                compose.runOnIdle { mode = returnMode }
                node(sheetBack).performClick()
                waitGone(sheetBack)
                waitExists(rowMatcher)
                compose.waitForIdle()
                if (returnMode == InputMode.Keyboard) {
                    row.assertIsFocused()
                } else {
                    row.assertIsNotFocused()
                    compose.runOnIdle { mode = InputMode.Keyboard }
                    row.assertIsNotFocused()
                }
                dismissByDragHandle()
                waitGone(hasTestTag("connector-sheet"))
            }
        }
    }

    @Test
    fun modelRowReturnUsesCurrentInputMode() =
        verifyOptionRowFourModes(hasTestTag("chat-options-model"))

    @Test
    fun templatesRowReturnUsesCurrentInputMode() =
        verifyOptionRowFourModes(hasText("Templates") and hasClickAction())

    @Test
    fun visualizationRowReturnUsesCurrentInputMode() =
        verifyOptionRowFourModes(hasText("Visualization") and hasClickAction())

    @Test
    fun chromeProfilesRowReturnUsesCurrentInputMode() =
        verifyOptionRowFourModes(
            hasText("Chrome profiles") and hasClickAction(),
            draft = computerDraft(),
            mentionSource = computerMentions(),
        )

    @Test
    fun composerOptionsTriggerUsesCurrentInputModeWhenEditorWasUnfocused() =
        withTouchMode(true) {
            // Keep platform touch mode on so clearing focus does not auto-focus message_input
            // while LocalInputModeManager exercises all four open/return mode combinations.
            compose.activityRule.scenario.recreate()
            withDraftComposer(compose.activity, temporary.root) { model ->
                var mode by mutableStateOf(InputMode.Keyboard)
                lateinit var focus: FocusManager
                val input = testInputModeManager({ mode })
                compose.runOnUiThread { model.open(target) }
                compose.setOkouContent {
                    focus = LocalFocusManager.current
                    CompositionLocalProvider(LocalInputModeManager provides input) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                            ChatComposerField(model, target)
                        }
                    }
                }

                val trigger = tag("chat-options-button")
                val editor = tag("message_input")
                waitExists(hasTestTag("chat-options-button") and isEnabled())
                for ((openMode, returnMode) in modeCombinations) {
                    compose.runOnIdle {
                        mode = openMode
                        focus.clearFocus(force = true)
                    }
                    editor.assertIsNotFocused()
                    if (openMode == InputMode.Keyboard) {
                        trigger.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                    } else {
                        trigger.assertIsNotFocused().performClick()
                    }
                    waitTag("connector-sheet")
                    compose.runOnIdle { mode = returnMode }
                    dismissByDragHandle()
                    waitGone(hasTestTag("connector-sheet"))
                    compose.waitForIdle()
                    editor.assertIsNotFocused()
                    if (returnMode == InputMode.Keyboard) {
                        trigger.assertIsFocused()
                    } else {
                        trigger.assertIsNotFocused()
                        compose.runOnIdle { mode = InputMode.Keyboard }
                        trigger.assertIsNotFocused()
                    }
                }
            }
        }

    @Test
    fun composerOptionsReturnPreservesEditorFocusSelectionAndImeInBothModes() =
        compose.withKeyboardInput {
            withDraftComposer(compose.activity, temporary.root) { model ->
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

                for (returnMode in listOf(InputMode.Touch, InputMode.Keyboard)) {
                    val showsBefore = keyboardShows
                    tag("chat-options-button").performClick()
                    waitTag("connector-sheet")
                    compose.runOnIdle { mode = returnMode }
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
