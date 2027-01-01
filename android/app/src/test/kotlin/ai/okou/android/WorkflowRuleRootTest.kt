package ai.okou.android

import ai.okou.android.chat.*
import androidx.compose.ui.input.key.Key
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

internal class WorkflowRuleRootTest : WorkflowRootTestFixture() {
    @Test
    @Config(qualifiers = "de-rDE-w900dp-h820dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideEditorPreservesTheScrolledFilterStripAtLargeText() {
        assertFontScale(2f)
        openWorkflowDetail()
        selectScope("Nur ich")
        val tab = tag("search_type_Workflows").assertIsSelected()
        val scrolledBounds = tab.bounds()
        text("Anweisungen bearbeiten").clickAndExpect { assertEquals(scrolledBounds, tab.bounds()) }
        text("Abbrechen").performClick()
        assertEquals(scrolledBounds, tab.assertIsEnabled().bounds())
    }

    @Test
    @KeyboardInput
    fun pendingRuleKeepsTheConfirmedStatusAndFocusedActionUntilTheReceipt() {
        val fixture = app.fixture
        fixture.active.set(true)
        openAutomations()
        val enabled = ruleNode("weekday", "Enabled")
        val toggle = tag("workflow_toggle_weekday")
        val bounds = toggle.assertIsEnabled().bounds()
        withGate({ fixture.beforeWeekdayToggle = it }) { requested ->
            toggle.pressEnter()
            waitIdle { requested.count == 0L }
            enabled.assertIsDisplayed()
            val actual =
                toggle
                    .assertIsNotEnabled()
                    .assertIsFocused()
                    .assertContentDescriptionEquals("Pause")
                    .assert(stateDesc("Saving…"))
                    .bounds()
            assertEquals(bounds, actual)
            toggle.press(Key.Enter)
        }
        awaitAnyMatch(hasText("Paused") and ruleAncestor("weekday")).assertIsDisplayed()
        toggle.assertIsEnabled().assertIsFocused().assertTextContains("Enable")
        assertEquals(1, requestCount("/api/workflow-automations/weekday/disable"))
    }

    @Test
    fun connectorRuleWaitsForConnectionAvailabilityBeforeEnabling() {
        withGate({ app.fixture.beforeConnectionsRead = it }) {
            openAutomations()
            tag("workflow_toggle_gmail").assertIsNotEnabled()
            assertMissing("View connections")
        }
        waitFor("Paused · Needs connection")
        text("View connections").assertIsEnabled()
    }

    @Test
    fun disconnectedGmailRuleKeepsItsSenderConditionWhenPaused() {
        openDisconnectedGmailRule()
        scrollToRule("gmail")
        tag("workflow_toggle_gmail").assertIsDisplayed().assertTextContains("Pause").performClick()
        waitFor("Paused · Needs connection")
        assertDisplayed(
            "Sender contains release@example.test",
            "Connect Gmail to enable this automation.",
        )
        text("View connections").assertIsEnabled()
    }

    private fun openDisconnectedGmailRule() {
        app.fixture.gmailEnabled.set(true)
        app.fixture.setGmailSenderContains("release@example.test")
        openAutomations()
        waitFor("Enabled · Needs connection")
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEditorOpensCalendarInTheWideConnectorPaneAndReturnsToItsDraft() {
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(connectorAccountAccess = true),
        )
        openAddAutomation()
        text("Event").performClick().assertIsSelected()
        assertDisplayed("Google Calendar · Event created")
        val calendar = desc("Calendar ID")
        calendar.performTextReplacement("test-calendar")
        awaitText("View connections").clickAndExpect { waitFor("Connect") }
        assertDisplayed(tag("connector-detail"), text("Google Calendar"))
        clickBackAndExpect { waitFor("View connections") }
        calendar.assertTextContains("test-calendar")
        tag("workflow_save").assertIsNotEnabled()
    }
}
