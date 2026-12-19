package ai.okou.android.state

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
@Config(sdk = [35])
class WorkflowsSavedStateTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun workflowConnectorVisitRestoresSlugAndOptionalRuleIdAcrossRecreation() {
        val restoration = StateRestorationTester(compose)
        lateinit var visit: MutableState<WorkflowConnectorVisit?>
        restoration.setContent { visit = rememberWorkflowConnectorVisit() }

        compose.runOnIdle {
            assertNull(visit.value)
            visit.value = WorkflowConnectorVisit("gmail", "rule-42")
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(WorkflowConnectorVisit("gmail", "rule-42"), visit.value)
            visit.value = WorkflowConnectorVisit("google-calendar", null)
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(WorkflowConnectorVisit("google-calendar", null), visit.value)
            visit.value = null
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(visit.value) }
    }

    @Test
    fun workflowEditorReturnFocusRestoresAndResetsWhenKeyChanges() {
        val restoration = StateRestorationTester(compose)
        var workflowId by mutableStateOf<String?>("wf-1")
        lateinit var focusKey: MutableState<String?>
        restoration.setContent {
            val initial = "rule:bound".takeIf { workflowId == "wf-1" }
            focusKey = rememberWorkflowEditorReturnFocus(workflowId, initial)
        }

        compose.runOnIdle {
            assertEquals("rule:bound", focusKey.value)
            focusKey.value = null
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertNull(focusKey.value)
            focusKey.value = "rule:rule-7"
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals("rule:rule-7", focusKey.value)
            focusKey.value = "instructions"
            workflowId = "wf-2"
        }
        compose.runOnIdle { assertNull(focusKey.value) }
    }

    @Test
    fun workflowDiscardConfirmationRestoresAndResetsWhenEditingEnds() {
        val restoration = StateRestorationTester(compose)
        var workflowId by mutableStateOf<String?>("wf-1")
        var editing by mutableStateOf(true)
        lateinit var confirm: MutableState<Boolean>
        restoration.setContent {
            confirm = rememberWorkflowDiscardConfirmation(workflowId, editing)
        }

        compose.runOnIdle {
            assertFalse(confirm.value)
            confirm.value = true
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertTrue(confirm.value)
            workflowId = "wf-2"
        }
        compose.runOnIdle {
            assertFalse(confirm.value)
            confirm.value = true
            editing = false
        }
        compose.runOnIdle { assertFalse(confirm.value) }
    }
}
