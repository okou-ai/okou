package ai.okou.android.connectors

import ai.okou.android.OkouTheme
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
class ConnectorAccountNamingSheetTest {
    @get:Rule val compose = createComposeRule()

    private val editor = newGmailEditor()
    private var confirmedDisplayName by mutableStateOf<String?>("")
    private var action by mutableStateOf<ConnectorAction?>(null)
    private var remoteDismissals = 0

    @Composable
    private fun NamingSheet() {
        val readFeedback = remember { SnackbarHostState() }
        val spec =
            rememberConnectorAccountNamingSheetSpec(
                editor = editor,
                connectorName = "Gmail",
                identity = "gmail@example.com",
                confirmedDisplayName = confirmedDisplayName,
                canModify = true,
                action = action,
                save = {},
                skip = {},
                onRemoteNamed = { remoteDismissals++ },
                readFeedback = readFeedback,
            )
        Column {
            spec.content(this)
            spec.actions?.invoke()
        }
    }

    @Test
    fun composingTextOnNamingSheetSurvivesRemoteReadbackUntilCommitted() {
        val connection = AtomicReference<InputConnection?>(null)
        val interceptor = PlatformTextInputInterceptor { request, _ ->
            connection.set(request.createInputConnection(EditorInfo()))
            try {
                awaitCancellation()
            } finally {
                connection.set(null)
            }
        }
        compose.setContent {
            OkouTheme(dark = false) {
                InterceptPlatformTextInput(interceptor) {
                    NamingSheet()
                }
            }
        }
        compose.onNodeWithTag("connector-input").performTouchInput { click() }.assertIsFocused()
        compose.waitUntil(5_000) { connection.get() != null }

        fun checkComposition(typed: String, remote: String, matchesConfirmed: Boolean) {
            compose.runOnIdle {
                assertTrue(checkNotNull(connection.get()).setComposingText(typed, 1))
            }
            if (matchesConfirmed) compose.onNodeWithText("Save").assertIsNotEnabled()
            compose.runOnIdle { confirmedDisplayName = remote }
            compose.runOnIdle {
                assertEquals(0, remoteDismissals)
                assertEquals(typed, editor.draft.input.text.toString())
                assertNotNull(editor.draft.input.composition)
            }
            compose.onNodeWithText("Save").assertIsEnabled()
        }

        checkComposition("Wo", "Remote Inbox", matchesConfirmed = false)
        checkComposition("Remote Inbox", "Remote Inbox 2", matchesConfirmed = true)

        // Committing the latest confirmed name restores pristine remote dismissal.
        compose.runOnIdle {
            val active = checkNotNull(connection.get())
            assertTrue(active.setComposingText("Remote Inbox 2", 1))
            assertTrue(active.finishComposingText())
        }
        compose.runOnIdle { assertNull(editor.draft.input.composition) }
        compose.onNodeWithText("Save").assertIsNotEnabled()
        compose.runOnIdle { confirmedDisplayName = "Remote Inbox 3" }
        compose.runOnIdle {
            assertEquals(1, remoteDismissals)
            assertEquals("Remote Inbox 2", editor.draft.input.text.toString())
        }
    }

    @Test
    fun remoteNameMatchingInputDuringSaveDismissesAfterSaveFails() {
        compose.setContent {
            OkouTheme(dark = false) {
                NamingSheet()
            }
        }
        compose.runOnIdle {
            editor.draft.input.edit { replace(0, length, "Remote Inbox") }
            editor.submitted = "Remote Inbox"
            action = ConnectorAction(editor.target, busy = true)
        }
        compose.runOnIdle { confirmedDisplayName = "Remote Inbox" }
        compose.runOnIdle {
            assertEquals(0, remoteDismissals)
            assertEquals("Remote Inbox", editor.draft.input.text.toString())
        }

        // Once the in-flight save fails, the matching remote name dismisses the sheet.
        compose.runOnIdle {
            action = ConnectorAction(editor.target, problem = ConnectorProblem.Failed)
        }
        compose.runOnIdle { assertEquals(1, remoteDismissals) }
    }
}
