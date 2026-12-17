package ai.okou.android.state

import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
class WorkflowsSavedStateTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun workflowConnectorVisitRestoresSlugAndOptionalRuleIdAcrossRecreation() {
        val restoration = StateRestorationTester(compose)
        var observed: WorkflowConnectorVisit? = null
        restoration.setContent {
            var visit by rememberWorkflowConnectorVisit()
            SideEffect { observed = visit }
            OkouTheme(false) {
                Button(onClick = { visit = WorkflowConnectorVisit("gmail", "rule-42") }) {
                    Text("Visit rule connector")
                }
                Button(onClick = { visit = WorkflowConnectorVisit("google-calendar", null) }) {
                    Text("Visit editor connector")
                }
                Button(onClick = { visit = null }) { Text("Clear visit") }
            }
        }

        compose.onNodeWithText("Visit rule connector").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(WorkflowConnectorVisit("gmail", "rule-42"), observed) }

        compose.onNodeWithText("Visit editor connector").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(WorkflowConnectorVisit("google-calendar", null), observed)
        }

        compose.onNodeWithText("Clear visit").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(observed) }
    }

    @Test
    fun workflowEditorReturnFocusRestoresAndResetsWhenKeyChanges() {
        val restoration = StateRestorationTester(compose)
        var workflowId by mutableStateOf<String?>("wf-1")
        var tab by mutableStateOf(WorkflowTab.Automations)
        var observed: String? = null
        restoration.setContent {
            var focusKey by rememberWorkflowEditorReturnFocus(workflowId, tab)
            SideEffect { observed = focusKey }
            OkouTheme(false) {
                Button(onClick = { focusKey = "rule:rule-7" }) { Text("Save focus key") }
            }
        }

        compose.onNodeWithText("Save focus key").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals("rule:rule-7", observed) }

        compose.runOnIdle { tab = WorkflowTab.Instructions }
        compose.runOnIdle { assertNull(observed) }
    }

    @Test
    fun workflowDiscardConfirmationRestoresAndResetsWhenEditingEnds() {
        val restoration = StateRestorationTester(compose)
        var workflowId by mutableStateOf<String?>("wf-1")
        var editing by mutableStateOf(true)
        var observed = false
        restoration.setContent {
            var confirm by rememberWorkflowDiscardConfirmation(workflowId, editing)
            SideEffect { observed = confirm }
            OkouTheme(false) {
                Button(onClick = { confirm = true }) { Text("Ask discard") }
            }
        }

        compose.onNodeWithText("Ask discard").performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertTrue(observed) }

        compose.runOnIdle { editing = false }
        compose.runOnIdle { assertFalse(observed) }
    }
}
