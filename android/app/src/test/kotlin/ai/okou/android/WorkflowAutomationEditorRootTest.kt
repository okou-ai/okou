package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal class WorkflowAutomationEditorRootTest : WorkflowRootTestFixture() {
    @Test
    fun senderOnlyGmailFilterCanBeRemovedWithoutEnablingUnfilteredMail() {
        app.connectorFixture.authorizeGmail()
        app.fixture.gmailConnected.set(true)
        openAddAutomation()
        selectGmailTrigger()
        text("Choose a filter").scrollAndClick()
        inMenu("Sender contains …").performClick()
        desc("Sender contains …").performTextInput("@example.org")
        tag("workflow_save").assertIsEnabled()
        text("Remove").scrollAndClick()
        tag("workflow_save").assertIsNotEnabled()
        text("Match all incoming mail").scrollAndClick()
        tag("workflow_save").assertIsEnabled()
    }

    @Test
    fun deleteConfirmsOneRuleAndLeavesTheOtherEditableAfterARejection() {
        app.fixture.useRepeatedHourRules()
        openAutomations()
        fun delete(id: String, offset: String) {
            node(hasContentDescription(offset, substring = true) and ruleAncestor(id))
                .scrollAndClick()
            inMenu("Delete automation").performClick()
            text("Delete").performClick()
        }
        delete("first", "London (UTC+1)")
        await { !hasAny(hasTestTag("workflow_rule_first")) }
        tag("workflow_rule_first").assertDoesNotExist()
        assertEquals(1, requestCount("/api/workflow-automations/first", "DELETE"))
        delete("second", "London (UTC+0)")
        waitAny(hasText("Couldn’t complete this action. Check the result before retrying."))
        text("Cancel").clickAndExpect { ruleNode("second", "Edit").assertIsEnabled() }
        assertEquals(1, requestCount("/api/workflow-automations/second", "DELETE"))
    }
}
