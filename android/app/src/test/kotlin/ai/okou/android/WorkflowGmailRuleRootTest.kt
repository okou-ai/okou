package ai.okou.android

import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchBody
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchCc
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchFrom
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchSubject
import ai.okou.android.api.generated.WorkflowAutomationVariant3EventConfigMatchTo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w1180dp-h900dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowGmailRuleRootTest : WorkflowRootTestFixture() {
    @Test
    fun gmailSubjectDisclosesItsRequiredErrorOnlyAfterEditedBlur() = withHardwareKeyboard {
        app.connectorFixture.authorizeGmail()
        app.fixture.gmailConnected.set(true)
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        compose.onNodeWithText("Add automation").performClick()
        selectGmailTrigger()
        val subject = compose.onNodeWithContentDescription("Subject contains")
        val error = "Enter text to match in the subject."
        val help = compose.onNodeWithText(error, useUnmergedTree = true)
        val cancel = compose.onNodeWithText("Cancel")
        val save = compose.onNodeWithTag("workflow_save")
        save.assertIsNotEnabled()
        subject.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        cancel.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        help.assertDoesNotExist()

        subject.performSemanticsAction(SemanticsActions.RequestFocus)
        subject.performTextReplacement(" ")
        help.assertDoesNotExist()
        save.assertIsNotEnabled()
        cancel.performSemanticsAction(SemanticsActions.RequestFocus)
        help
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
            )

        subject.performTextReplacement("Shipping status")
        help.assertDoesNotExist()
        save.assertIsEnabled()
    }

    @Test
    fun gmailRuleShowsAllSavedConditionsWhenConnectionNeedsAttention() {
        app.fixture.gmailEnabled.set(true)
        app.fixture.gmailConfig =
            app.fixture.gmailConfig.copy(
                threadId = "release-thread-64",
                match =
                    WorkflowAutomationVariant3EventConfigMatch(
                        from =
                            WorkflowAutomationVariant3EventConfigMatchFrom(
                                contains = "release@example.test",
                            ),
                        subject =
                            WorkflowAutomationVariant3EventConfigMatchSubject(
                                contains = "Release",
                                doesNotContain = "newsletter",
                            ),
                        body =
                            WorkflowAutomationVariant3EventConfigMatchBody(
                                doesNotContainAny = listOf("draft, only", "internal"),
                            ),
                        to =
                            WorkflowAutomationVariant3EventConfigMatchTo(
                                contains = "team@example.test",
                                containsAny = listOf("release@example.test", "ops@example.test"),
                            ),
                        cc =
                            WorkflowAutomationVariant3EventConfigMatchCc(
                                doesNotContain = "archive@example.test",
                            ),
                    ),
            )
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_tab_automations").performClick()
        waitFor("Enabled · Needs connection")
        scrollToRule("gmail")

        val inRule = hasAnyAncestor(hasTestTag("workflow_rule_gmail"))
        for (label in
            listOf(
                "Gmail message received",
                "Thread ID is “release-thread-64”",
                "Sender contains release@example.test",
                "Recipient contains “team@example.test”",
                "Recipient contains any of “release@example.test”, “ops@example.test”",
                "Cc does not contain “archive@example.test”",
                "Subject contains “Release”",
                "Subject does not contain “newsletter”",
                "Body does not contain any of “draft, only”, “internal”",
                "Connect Gmail to resume this rule.",
            )) {
            compose.onNode(hasText(label) and inRule).assertIsDisplayed()
        }
        compose.onNode(hasText("View connections") and inRule).assertIsEnabled()
        compose.onNode(hasText("Pause") and inRule).assertIsEnabled()
    }
}
