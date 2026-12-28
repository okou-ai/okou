package ai.okou.android

import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextRange
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35])
class RenameDraftTest : CoreUiContentFixture() {
    @Test
    fun activeCompositionBlocksAdoptionUntilCommittedAndMatched() {
        val draft = RenameDraft("Original")
        var retainedSelection = draft.input.selection
        val connection = AtomicReference<InputConnection?>(null)
        val interceptor = PlatformTextInputInterceptor { request, _ ->
            connection.set(request.createInputConnection(EditorInfo()))
            try {
                awaitCancellation()
            } finally {
                connection.set(null)
            }
        }
        compose.setOkouContent {
            InterceptPlatformTextInput(interceptor) {
                RenameTextField(
                    input = draft.input,
                    label = "Name",
                    retainedSelection = { retainedSelection },
                    retainSelection = { retainedSelection = it },
                    readOnly = false,
                    message = null,
                    hasError = false,
                    supportReferences = emptyList(),
                    modifier = Modifier.testTag("rename_draft_input"),
                )
            }
        }
        compose.onNodeWithTag("rename_draft_input").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { connection.get() != null }

        compose.runOnIdle { assertTrue(checkNotNull(connection.get()).setComposingRegion(0, 8)) }
        compose.runOnIdle {
            assertNotNull(draft.input.composition)
            assertFalse(draft.canAdopt())
            assertFalse(draft.receive("Remote"))
            assertEquals("Original", draft.input.text.toString())
            assertNotNull(draft.input.composition)
            assertTrue(draft.form("Remote", enabled = true, maxLength = null).canSave)
        }

        // Committing the old text still leaves a local edit relative to "Remote".
        compose.runOnIdle { assertTrue(checkNotNull(connection.get()).finishComposingText()) }
        compose.runOnIdle {
            assertNull(draft.input.composition)
            assertFalse(draft.canAdopt())
            assertFalse(draft.receive("Latest"))
            assertEquals("Original", draft.input.text.toString())
        }

        // Returning to the latest confirmed name while composing still blocks adoption.
        val rendered = compose.runOnIdle { draft.form("Latest", true, null) }
        compose.runOnIdle {
            val active = checkNotNull(connection.get())
            assertTrue(active.setSelection(0, draft.input.text.length))
            assertTrue(active.setComposingText("Latest", 1))
        }
        compose.runOnIdle {
            assertEquals("Latest", draft.input.text.toString())
            assertNotNull(draft.input.composition)
            assertTrue(rendered.canSave)
            val composition = draft.input.composition
            val selection = draft.input.selection
            assertNull(draft.nameToSave(rendered))
            assertEquals(composition, draft.input.composition)
            assertEquals(selection, draft.input.selection)
            assertFalse(draft.canAdopt())
            assertFalse(draft.form("Latest", enabled = true, maxLength = null).canSave)
            assertFalse(draft.receive("Server"))
            assertEquals("Latest", draft.input.text.toString())
        }

        // Returning to the confirmed name without active composition restores adoption.
        compose.runOnIdle {
            val active = checkNotNull(connection.get())
            assertTrue(active.setComposingText("Server", 1))
            assertTrue(active.finishComposingText())
        }
        compose.runOnIdle {
            assertNull(draft.input.composition)
            draft.input.edit { selection = TextRange(1, 4) }
            assertTrue(draft.canAdopt())
            assertFalse(draft.canAdopt(readOnly = true))
            assertTrue(draft.receive("Adopted"))
            assertEquals("Adopted", draft.input.text.toString())
            assertEquals(TextRange(1, 4), draft.input.selection)
        }
    }
}
