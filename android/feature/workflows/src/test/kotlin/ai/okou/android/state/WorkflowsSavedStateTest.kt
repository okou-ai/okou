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
    fun workflowSavedStatesRestoreAcrossRecreationAndResetOnKeyChanges() {
        val restoration = StateRestorationTester(compose)
        var workflowId by mutableStateOf<String?>("wf-1")
        var tab by mutableStateOf(WorkflowTab.Automations)
        var editing by mutableStateOf(true)
        lateinit var visit: MutableState<WorkflowConnectorVisit?>
        lateinit var focusKey: MutableState<String?>
        lateinit var confirm: MutableState<Boolean>
        restoration.setContent {
            visit = rememberWorkflowConnectorVisit()
            focusKey = rememberWorkflowEditorReturnFocus(workflowId, tab)
            confirm = rememberWorkflowDiscardConfirmation(workflowId, editing)
        }

        compose.runOnIdle {
            assertNull(visit.value)
            assertNull(focusKey.value)
            assertFalse(confirm.value)
            visit.value = WorkflowConnectorVisit("gmail", "rule-42")
            focusKey.value = "rule:rule-7"
            confirm.value = true
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(WorkflowConnectorVisit("gmail", "rule-42"), visit.value)
            assertEquals("rule:rule-7", focusKey.value)
            assertTrue(confirm.value)
            visit.value = WorkflowConnectorVisit("google-calendar", null)
            tab = WorkflowTab.Instructions
        }
        compose.runOnIdle {
            assertNull(focusKey.value)
            focusKey.value = "instructions"
            workflowId = "wf-2"
        }
        compose.runOnIdle {
            assertNull(focusKey.value)
            assertFalse(confirm.value)
            confirm.value = true
            editing = false
        }
        compose.runOnIdle { assertFalse(confirm.value) }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle {
            assertEquals(WorkflowConnectorVisit("google-calendar", null), visit.value)
            visit.value = null
        }
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertNull(visit.value) }
    }
}
