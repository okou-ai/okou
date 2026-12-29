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

@Config(qualifiers = "en-rUS-w1180dp-h900dp")
internal class WorkflowEventRuleRootTest : WorkflowRootTestFixture() {
    @Test
    @KeyboardInput
    fun gmailSubjectDisclosesItsRequiredErrorOnlyAfterEditedBlur() {
        app.connectorFixture.authorizeGmail()
        app.fixture.gmailConnected.set(true)
        openAddAutomation()
        selectGmailTrigger()
        val subject = desc("Subject contains")
        val help = unmergedText("Enter text to match in the subject.")
        val cancel = text("Cancel")
        val save = tag("workflow_save")
        save.assertIsNotEnabled()
        subject.focus().assertIsFocused()
        cancel.focus().assertIsFocused()
        help.assertDoesNotExist()
        subject.focus()
        subject.replaceTextAndExpect(" ") { help.assertDoesNotExist() }
        save.assertIsNotEnabled()
        cancel.focus()
        help.assertIsDisplayed().assert(politeLiveRegion)
        subject.replaceTextAndExpect("Shipping status") { help.assertDoesNotExist() }
        save.assertIsEnabled()
    }
}
