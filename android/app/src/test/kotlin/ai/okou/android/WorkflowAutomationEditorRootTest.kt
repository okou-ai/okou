package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal class WorkflowAutomationEditorRootTest : WorkflowRootTestFixture() {
    private fun chooseZone(key: String, label: String) {
        tag("workflow_timezone").scrollAndClick()
        awaitMainMatch(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
            .performScrollToKey(key)
        node(hasText(label) and isSelectable()).performClick()
    }

    @Test
    fun rejectedCronKeepsItsErrorAcrossAZoneRefreshUntilTheUserEditsIt() {
        val fixture = app.fixture
        fun rules(zone: String) =
            listOf(fixture.schedule("rejected-cron", cron = "*/9 * * * *", timezone = zone))
        fixture.additionalRules = rules("UTC")
        openAutomations()
        ruleNode("rejected-cron", "Edit").performClick()
        val cron = desc("Custom cron")
        cron.performScrollTo().performTextReplacement("61 9 * * *")
        // The detail read after the failed PATCH picks up another device's timezone.
        fixture.additionalRules = rules("Asia/Tokyo")
        val save = tag("workflow_save")
        save.assertIsEnabled().clickAndExpect { waitAny(hasText("Tokyo (UTC+9)")) }
        assertEquals(1, requestCount("/api/workflow-automations/rejected-cron", "PATCH"))
        val error = text("Couldn’t save. Your changes are kept.")
        error.assertIsDisplayed()
        cron.assertTextContains("61 9 * * *")
        save.assertIsEnabled()
        cron.replaceTextAndExpect("*/7 * * * *") { error.assertDoesNotExist() }
    }

    @Test
    fun returningToUtcReleasesTheZoneForLaterRefreshes() {
        val fixture = app.fixture
        fixture.additionalRules =
            listOf(fixture.schedule("weekly", cron = "0 9 * * 1", timezone = "UTC"))
        openAutomations()
        ruleNode("weekly", "Edit").performClick()
        val save = tag("workflow_save")
        save.assertIsNotEnabled()
        // Abidjan also uses UTC+0, but it is a distinct choice.
        chooseZone("Africa/Abidjan", "Abidjan (UTC+0)")
        save.assertIsEnabled()
        chooseZone("Etc/UTC", "Coordinated Universal Time (UTC+0)")
        save.assertIsNotEnabled()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        fixture.additionalRules = listOf(fixture.schedule("weekly", cron = "0 9 * * 1"))
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitAny(hasText("Shanghai (UTC+8)"))
        save.assertIsNotEnabled()
        text("Cancel").clickAndExpect { waitForTag("workflow_rule_weekly") }
    }

    @Test
    fun weeklyEditorAcceptsANewDayOnResumeAndRetainsOnlyTheEditedTime() {
        val fixture = app.fixture
        fixture.additionalRules = listOf(fixture.schedule("weekly", cron = "0 9 * * 1"))
        openAutomations()
        ruleNode("weekly", "Edit").clickAndExpect { desc("Monday").assertIsSelected() }
        desc("Time").scrollAndClick()
        confirmWorkflowTime(10, 0)
        tag("workflow_save").assertIsEnabled()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        fixture.additionalRules = listOf(fixture.schedule("weekly", cron = "0 9 * * 2"))
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitAny(hasContentDescription("Tuesday") and isSelected())
        desc("Monday").assertIsNotSelected()
        desc("Time").assertTextContains("10:00").scrollAndClick()
        confirmWorkflowTime(9, 0)
        tag("workflow_save").assertIsNotEnabled()
        text("Cancel").clickAndExpect { waitForTag("workflow_rule_weekly") }
        ruleNode("weekly", "Edit").assertIsDisplayed()
    }

    @Test
    fun repeatedHourRulesWithLowercaseZoneKeepOffsetsInListConfirmationAndEditor() {
        app.fixture.useRepeatedHourRules()
        openAutomations()
        val first = "London (UTC+1)"
        val second = "London (UTC+0)"
        ruleNode("first", "Time zone · $first").assertIsDisplayed()
        ruleNode("second", "Time zone · $second").scrollAndAssertDisplayed()
        node(hasContentDescription(first, substring = true) and ruleAncestor("first"))
            .scrollAndClick()
        inMenu("Delete automation").performClick()
        node(hasText(first, substring = true) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        text("Cancel").performClick()
        assertEquals(0, requestCount("/api/workflow-automations/first", "DELETE"))
        ruleNode("first", "Edit").performClick()
        val zone = tag("workflow_timezone")
        zone.performScrollTo().assertTextContains(first).performClick()
        awaitMainMatch(hasText(first) and isSelectable()).assertIsSelected().performClick()
        text("UTC+1").assertIsSelected()
        desc("Date").scrollAndClick()
        text(compose.activity.getString(android.R.string.ok)).performClick()
        text("UTC+1").assertIsSelected()
        desc("Time").scrollAndClick()
        confirmWorkflowTime(1, 15)
        text("UTC+1").assertIsSelected()
        tag("workflow_save").assertIsNotEnabled()
        chooseZone("Asia/Tokyo", "Tokyo (UTC+9)")
        tag("workflow_save").assertIsEnabled()
        chooseZone("Europe/London", first)
        text("UTC+1").assertIsNotSelected()
        text("UTC+0").assertIsNotSelected()
        tag("workflow_save").assertIsNotEnabled()
        text("UTC+1").scrollAndClick()
        tag("workflow_save").assertIsNotEnabled()
        text("UTC+0").scrollAndClick()
        zone.assertTextContains(second)
        tag("workflow_save").assertIsEnabled()
    }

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

    @Test
    @KeyboardInput
    fun reopeningWorkflowTimezonePickerAcrossRepeatedHoursUpdatesOffsetAndRestoresFocus() {
        app.fixture.useRepeatedHourRules()
        openAutomations()
        ruleNode("first", "Edit").performClick()
        val zone = tag("workflow_timezone").performScrollTo()
        zone.assertTextContains("London (UTC+1)").pressEnter()
        awaitMainMatch(hasText("London (UTC+1)") and isSelectable())
            .assertIsSelected()
            .assertIsFocused()
        pressDialogBack()
        zone.assertIsFocused()

        // Reopen in the same offset period: selection and focus restore synchronously.
        zone.pressEnter()
        node(hasText("London (UTC+1)") and isSelectable())
            .assertIsDisplayed()
            .assertIsSelected()
            .assertIsFocused()
        pressDialogBack()
        zone.assertIsFocused()

        // Switching the repeated-hour schedule offset refreshes picker choices to UTC+0.
        text("UTC+0").scrollAndClick()
        zone.performScrollTo().assertTextContains("London (UTC+0)").pressEnter()
        awaitMainMatch(hasText("London (UTC+0)") and isSelectable())
            .assertIsSelected()
            .assertIsFocused()
        pressDialogBack()
        zone.assertIsFocused()
    }
}
