package ai.okou.android.state

import ai.okou.android.OkouTheme
import ai.okou.android.chat.insertConversationFollowup
import android.app.Application
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = Application::class)
class JournalEditorInputTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val original = "Keep this draft"
    private var journal by mutableStateOf(original)

    @Test
    fun aPendingComposingRegionDoesNotReplaceTheInsertedSuggestion() {
        pendingImeUpdate { it.setComposingRegion(10, 15) }
    }

    @Test
    fun aPendingSelectionDoesNotReplaceTheInsertedSuggestion() {
        pendingImeUpdate { it.setSelection(10, 15) }
    }

    @Test
    fun nativeEditsAndDeletionBeforeACompositionRemainObservable() {
        val editor = JournalEditor(TextFieldState(original))
        editor.recordCommittedText(original)
        editor.state.edit { append("a") }
        assertEquals(original + "a", editor.text)
        editor.recordCommittedText(editor.text)
        editor.state.edit { replace(original.length, length, "") }
        assertEquals(original, editor.text)
        editor.recordCommittedText(editor.text)
        editor.select(TextRange(10, 15))
        editor.adoptExternal(original, TextRange(original.length))
        assertEquals(original, editor.text)
        assertEquals(TextRange(10, 15), editor.selection)
    }

    private fun pendingImeUpdate(update: (InputConnection) -> Boolean) {
        val expected = "$original\nReview the release."
        var connection: InputConnection? = null
        val ime = PlatformTextInputInterceptor { request, _ ->
            connection = request.createInputConnection(EditorInfo())
            try {
                awaitCancellation()
            } finally {
                connection = null
            }
        }
        compose.setContent {
            val editor = rememberJournalEditor(journal, "thread")
            LaunchedEffect(editor.state) {
                snapshotFlow { editor.text }
                    .collect { current ->
                        if (current != journal) {
                            editor.recordCommittedText(current)
                            journal = current
                        }
                    }
            }
            OkouTheme(false) {
                InterceptPlatformTextInput(ime) {
                    Column {
                        BasicTextField(
                            state = editor.state,
                            modifier = Modifier.testTag("draft"),
                        )
                        Button(
                            onClick = {
                                val inserted =
                                    insertConversationFollowup(
                                        editor.text,
                                        "Review the release.",
                                    )
                                editor.replace(inserted.text, inserted.selection)
                                journal = inserted.text
                            },
                        ) {
                            Text("Use suggestion")
                        }
                    }
                }
            }
        }
        val draft = compose.onNodeWithTag("draft")
        draft.performClick()
        draft.assertTextEquals(original).assertIsFocused()
        val insert =
            checkNotNull(
                compose
                    .onNodeWithText("Use suggestion")
                    .fetchSemanticsNode()
                    .config[SemanticsActions.OnClick]
                    .action,
            )
        compose.runOnIdle {
            val input = checkNotNull(connection)
            assertTrue(input.beginBatchEdit())
            try {
                assertTrue(update(input))
                assertTrue(insert())
            } finally {
                input.endBatchEdit()
            }
        }
        draft.assertTextEquals(expected).assertIsFocused()
        compose.runOnIdle { assertEquals(expected, journal) }
    }
}
