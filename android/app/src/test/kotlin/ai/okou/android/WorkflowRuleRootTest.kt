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
    @KeyboardInput
    fun closingInstructionsEditorReturnsKeyboardFocusToItsAction() {
        openWorkflowDetail()
        val edit = text("Edit instructions")
        edit.pressEnter()
        text("Cancel").pressEnter()
        edit.assertIsFocused().press(Key.Enter)
        val field = desc("Workflow instructions")
        val draft = "Prepare the release.\n![Checklist](<https://example.test/checklist.png>)"
        field.performTextReplacement(draft)
        text("Cancel").pressEnter()
        text(discardMessage()).assertIsDisplayed()
        text("Keep editing").pressEnter()
        field.assertTextContains(draft)
        text("Cancel").pressEnter()
        text("Discard").pressEnter()
        edit.assertIsFocused()
        tag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
    }

    @Test
    @KeyboardInput
    fun frequencyMenuMarksItsValueAndReturnsKeyboardFocus() {
        openAddAutomation(keyboard = true)
        val weekdays = text("Weekdays")
        val selected = inMenu("Weekdays")
        val daily = inMenu("Daily")
        weekdays.pressEnter()
        inMenu("Weekdays", useUnmergedTree = true).assertLabelLarge()
        val popup = tag("workspace_popup").bounds()
        val row = selected.bounds()
        assertEquals(244.dp, popup.width)
        assertEquals(popup.width, row.width)
        assertTrue(row.height >= 48.dp)
        selected.assertIsSelected().assertIsFocused().press(Key.Tab)
        weekdays.assertIsFocused().press(Key.Enter)
        selected.assertIsSelected().assertIsFocused().press(Key.Escape)
        weekdays.assertIsFocused().press(Key.Enter)
        selected.assertIsFocused().press(Key.DirectionDown)
        daily.assertIsFocused().press(Key.Enter)
        text("Daily").assertIsFocused()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun schedulePresetsKeepTheirDraftsAndReturnToTheConfirmedRule() {
        openAddAutomation(WORKFLOW_SHARED, keyboard = true)
        val frequency = desc("Frequency")
        val monthDay = desc("Day of month")
        val monday = desc("Monday")
        val wednesday = desc("Wednesday")
        val save = tag("workflow_save")
        val firstDay = inMenu("Day 1")
        val lastDay = inMenu("Day 31")
        fun chooseFrequency(label: String) {
            frequency.pressEnter()
            inMenu(label).clickAndExpect { frequency.assertIsFocused().assertTextContains(label) }
        }
        fun chooseLastDay() {
            monthDay.pressEnter()
            firstDay.assertIsFocused().press(Key.MoveEnd)
            lastDay.assertIsFocused().press(Key.Enter)
            monthDay.assertIsFocused().assertTextContains("Day 31")
        }
        chooseFrequency("Weekly")
        save.assertIsNotEnabled()
        val neighbor = wednesday.bounds()
        monday.pressEnter().assertIsFocused().assertIsSelected()
        assertEquals(neighbor, wednesday.bounds())
        save.assertIsEnabled()
        wednesday.pressEnter().assertIsFocused().assertIsSelected()
        chooseFrequency("Monthly")
        save.assertIsNotEnabled()
        chooseLastDay()
        monthDay.pressEnter()
        lastDay.assertIsDisplayed().assertIsSelected().assertIsFocused().press(Key.Escape)
        monthDay.assertIsFocused().assertTextContains("Day 31")
        chooseFrequency("Weekly")
        monday.assertIsSelected()
        wednesday.assertIsSelected()
        chooseFrequency("Monthly")
        monthDay.assertTextContains("Day 31")
        chooseFrequency("Weekly")
        save.assertIsEnabled().pressEnter()
        val rule = "shared-weekday"
        val edit = ruleNode(rule, "Edit")
        waitForTag("workflow_rule_$rule")
        edit.assertIsFocused()
        ruleNode(rule, "Weekly on Mon and Wed at 09:00").assertIsDisplayed()
        val path = "/api/workflows/$WORKFLOW_SHARED/automations"
        assertScheduleRequest("POST", path, "0 9 * * 1,3", "UTC", enabled = false)
        edit.pressEnter()
        monday.assertIsSelected()
        wednesday.assertIsSelected()
        save.assertIsNotEnabled()
        monday.pressEnter().pressEnter()
        save.assertIsNotEnabled()
        chooseFrequency("Monthly")
        save.assertIsNotEnabled()
        chooseLastDay()
        save.assertIsEnabled().pressEnter()
        waitFor("Monthly on day 31 at 09:00")
        edit.assertIsFocused()
        assertScheduleRequest(
            "PATCH",
            "/api/workflow-automations/$rule",
            "0 9 31 * *",
            "UTC",
            setOf("schedule"),
        )
        assertDisplayed("Paused")
    }

    @Test
    fun newScheduleUsesTheLocalTimezoneBeforePreferencesSync() {
        openWorkflowDetail()
        val pendingWrite = CompletableDeferred<Unit>()
        app.preferenceWrite = { _, save ->
            pendingWrite.await()
            save()
        }
        completeOnExit(pendingWrite) {
            val preferences = readySession().preferences
            compose.runOnIdle {
                preferences.selectTimezone("Asia/Tokyo")
                assertEquals("UTC", preferences.uiState.value.confirmed.timezone)
            }
            tag("workflow_tab_automations").performClick()
            text("Add automation").assertEnabledAndClick()
            assertDisplayed("Tokyo (UTC+9)")
        }
    }

    @Test
    @KeyboardInput
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun discardConfirmationKeepsBothActionsReachableAfterResizingAtLargeText() {
        withWindowEnvironment {
            openEditInstructions()
            val input = desc("Display name")
            input.performTextReplacement("Prepare the release")
            val selection = TextRange(2, 8)
            input.focus().assertIsFocused().performTextInputSelection(selection)
            text("Cancel").performClick()
            val heading = "Discard unsaved changes?"
            waitFor(heading)
            resizeWindow("en-rUS-w900dp-h280dp", 2f)
            compose.activityRule.scenario.onActivity {
                assertEquals(280, it.resources.configuration.screenHeightDp)
                assertEquals(2f, it.resources.configuration.fontScale, 0f)
            }
            waitFor(heading)
            assertDisplayed(text(heading), text(discardMessage()))
            text("Keep editing").scrollAndAssertDisplayed().performClick()
            input.assertIsFocused().assertTextContains("Prepare the release")
            assertEquals(selection, input.selectionRange())
            text("Cancel").scrollAndAssertDisplayed().performClick()
            text("Discard").scrollAndAssertDisplayed().performClick()
            awaitTag("workflow_detail_title").assertTextContains(app.fixture.releaseTitle)
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideEditorKeepsTheDirectoryVisibleAndRestoresItsInputOnReturn() {
        openWorkflowDetail()
        val query = tag("chat_search_query")
        query.performTextReplacement("Release")
        selectScope("Only me")
        val row = tag("workflow_row_$WORKFLOW_RELEASE")
        waitForSettledReleaseRow()
        val originalRow = row.assertIsEnabled().bounds()
        val scope = tag("workflow_scope_filter")
        assertScopeState("Only me")
        val clear = desc("Clear search")
        val edit = text("Edit instructions")
        fun assertDirectoryState(enabled: Boolean) {
            fun SemanticsNodeInteraction.checkEnabled() =
                if (enabled) assertIsEnabled() else assertIsNotEnabled()
            query.checkEnabled().assertTextContains("Release")
            clear.checkEnabled()
            scope.checkEnabled()
            assertScopeState("Only me")
            assertEquals(originalRow, row.checkEnabled().bounds())
        }
        edit.pressEnter()
        assertDirectoryState(enabled = false)
        text("Cancel").pressEnter()
        edit.assertIsFocused()
        assertDirectoryState(enabled = true)
    }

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
    @Config(qualifiers = "de-rDE-w360dp-h840dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun automationHeadingAndActionStayReadableInANarrowWindowAtLargeText() {
        assertFontScale(2f)
        compose.activityRule.scenario.onActivity {
            assertEquals(360, it.resources.configuration.screenWidthDp)
        }
        openAutomations()
        val title = unmergedText("Deine Automatisierungen")
        val add = text("Automatisierung hinzufügen")
        val layout = title.textLayoutResult()
        // The two words may take a line each, but no word breaks.
        assertTrue("Heading ${layout.size} and action ${add.bounds()}", layout.lineCount <= 2)
        if (layout.lineCount == 2) assertEquals("Deine ".length, layout.getLineEnd(0))
        title.assertIsDisplayed()
        add.assertIsDisplayed().assertEnabledAndClick()
        tag("workflow_save").assertIsDisplayed()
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
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workspaceGithubAppCanEnableTheRuleWithoutAPersonalConnector() {
        app.fixture.githubAppInstalled = true
        clickGithubRuleToggle { text("Repository · example/release").assertIsDisplayed() }
        awaitAnyMatch(hasText("Enabled") and ruleAncestor("github")).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun personalGithubConnectorCannotEnableTheRuleWithoutAWorkspaceApp() {
        app.fixture.githubAppInstalled = false
        app.fixture.githubAccountConnected = true
        clickGithubRuleToggle()
        await { requestCount("/api/workflow-automations/github/enable", "POST") > 0 }
        awaitAnyMatch(hasText("Couldn’t change this automation.") and ruleAncestor("github"))
            .assertIsDisplayed()
        ruleNode("github", "Paused").assertIsDisplayed()
    }

    private fun clickGithubRuleToggle(beforeClick: () -> Unit = {}) {
        openAutomations()
        waitFor("Paused · Needs connection")
        scrollToRule("github")
        beforeClick()
        tag("workflow_toggle_github").scrollAndAssertDisplayed().assertEnabledAndClick()
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun memberCanCreateEditEnableAndPauseTheirRuleOnASharedWorkflow() {
        openWorkflowDetail(WORKFLOW_SHARED)
        assertMissing("Edit instructions")
        val useBounds = tag("workflow_use").bounds()
        tag("workflow_tab_automations").clickAndExpect { assertDisplayed("No automations yet") }
        val add = text("Add automation").assertIsEnabled()
        val addBounds = add.bounds()
        assertTrue(addBounds.height >= 48.dp)
        val addLabel = unmergedText("Add automation")
        addLabel.assertButtonLabel()
        val addTextBounds = addLabel.bounds()
        // At least the capsule's 20dp on both sides; a short label is centred in the minimum width.
        assertTrue(addTextBounds.left - addBounds.left >= 20.dp)
        assertEquals(addTextBounds.left - addBounds.left, addBounds.right - addTextBounds.right)
        add.pressEnter()
        val save = tag("workflow_save").assertIsEnabled()
        val saveBounds = save.bounds()
        val mode = text("Schedule").assertIsSelected().assertIsEnabled()
        val modeBounds = mode.bounds()
        assertTrue(saveBounds.height >= 48.dp)
        assertEquals(useBounds.right, saveBounds.right)
        val time = desc("Time")
        assertTrue(time.bounds().height >= 56.dp)
        time.pressEnter()
        confirmWorkflowTime(9, 30)
        val timezone = tag("workflow_timezone")
        timezone.pressEnter()
        awaitMainMatch(hasText("Coordinated Universal Time (UTC+0)") and isSelectable())
            .assertIsSelected()
            .assertIsFocused()
        val kathmandu = android.icu.util.TimeZone.getCanonicalID("Asia/Kathmandu")
        node(hasScrollToIndexAction() and hasAnyAncestor(isDialog())).performScrollToKey(kathmandu)
        node(hasText("Kathmandu (UTC+5:45)") and isSelectable()).pressEnter()
        timezone.assertIsFocused().assertTextContains("Kathmandu (UTC+5:45)")
        val createPath = "/api/workflows/$WORKFLOW_SHARED/automations"
        withGate({ app.fixture.beforeSharedScheduleCreate = it }) {
            save.pressEnter()
            await { requestCount(createPath, "POST") > 0 }
            save.assertIsNotEnabled().assertIsFocused()
            assertEquals(modeBounds, mode.assertIsSelected().assertIsNotEnabled().bounds())
            time.assertIsNotEnabled().assertTextContains("09:30")
        }
        waitFor("Weekdays at 09:30")
        waitFor("Paused")
        assertEquals(addBounds, add.bounds())
        assertScheduleRequest("POST", createPath, "30 9 * * 1-5", kathmandu, enabled = false)
        val edit = ruleNode("shared-weekday", "Edit")
        edit.assertIsFocused().pressEnter()
        time.pressEnter()
        confirmWorkflowTime(10, 0)
        save.assertIsEnabled().pressEnter()
        waitFor("Weekdays at 10:00")
        edit.assertIsFocused()
        val toggle = tag("workflow_toggle_shared-weekday")
        toggle.assertIsEnabled().pressEnter()
        waitFor("Enabled")
        toggle.assertIsFocused().assertIsEnabled().press(Key.Enter)
        waitFor("Paused")
        toggle.assertIsFocused()
        assertDisplayed("Weekdays at 10:00")
    }

    @Test
    fun calendarRuleComparesAndValidatesTheSavedCalendarId() {
        app.fixture.calendarId = "primary"
        openAutomations()
        val ruleId = "calendar-created"
        scrollToRule(ruleId)
        waitAny(hasTestTag("workflow_toggle_$ruleId") and isEnabled())
        val edit = ruleNode(ruleId, "Edit")
        val save = tag("workflow_save")
        val calendar = desc("Calendar ID")
        edit.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("workflow_save")
        calendar.replaceTextAndExpect("  primary ") { save.assertIsNotEnabled() }
        compose.pressBackAndExpect { save.assertDoesNotExist() }
        edit.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        waitForTag("workflow_save")
        val longestId = "c".repeat(1024)
        calendar.performTextReplacement(" ${longestId}x ")
        save.assertIsNotEnabled()
        assertMissing("Use 1,024 characters or fewer.")
        calendar.performImeAction()
        assertDisplayed("Use 1,024 characters or fewer.")
        calendar.performTextReplacement(" $longestId ")
        assertMissing("Use 1,024 characters or fewer.")
        save.assertIsEnabled().clickAndExpect { waitForTag("workflow_rule_$ruleId") }
        assertEquals(longestId, app.fixture.calendarId)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEventsCanBeCreatedAndEditedWithTheirOriginalEventType() {
        app.fixture.calendarConnected = true
        openAddAutomation()
        text("Event").performClick()
        val save = tag("workflow_save")
        val calendar = desc("Calendar ID")
        val updated = "Calendar event updated"
        text("Google Calendar · Event created").performClick()
        assertDisplayed("Calendar event canceled")
        text(updated).performClick()
        calendar.performTextReplacement("team@example.test")
        save.assertEnabledAndClick()
        val ruleId = "calendar-updated"
        waitForTag("workflow_rule_$ruleId")
        ruleNode(ruleId, "Paused").assertIsDisplayed()
        fun JsonObject.eventName() = getValue("eventConfig").jsonObject.str("event")
        val request = requestJson("POST") { it.endsWith("/automations") }
        assertEquals("google-calendar-event-updated", request.str("eventType"))
        assertEquals("event_updated", request.eventName())
        ruleNode(ruleId, "Edit").assertIsDisplayed().clickAndExpect { waitForTag("workflow_save") }
        text(updated).assertIsDisplayed()
        calendar.replaceTextAndExpect(" team@example.test ") { save.assertIsNotEnabled() }
        val editedCalendarId = "new@example.test"
        calendar.performTextReplacement(editedCalendarId)
        save.assertEnabledAndClick()
        waitExists(hasText(editedCalendarId) and ruleAncestor(ruleId))
        val actualEventName = requestJson("PATCH") { it.endsWith("/calendar-updated") }.eventName()
        assertEquals("event_updated", actualEventName)
    }

    @Test
    @KeyboardInput
    fun returningWithAConnectedAccountKeepsFocusOnTheSameRule() {
        openDisconnectedGmailRule()
        val condition = text("Sender contains release@example.test").assertIsDisplayed()
        val guidance = text("Connect Gmail to resume this automation.").assertIsDisplayed()
        tag("workflow_toggle_gmail").assertIsEnabled().assertTextContains("Pause")
        text("View connections").focus().assertIsFocused().clickAndExpect { waitFor("Gmail") }
        waitFor("Connect")
        clickBackAndExpect { waitFor("Enabled · Needs connection") }
        condition.assertIsDisplayed()
        text("View connections").assertIsFocused().clickAndExpect { waitFor("Connect") }
        authorizeGmailAndReturn()
        tag("workflow_tab_automations").assertIsSelected()
        tag("workflow_toggle_gmail").assertIsFocused()
        assertDisplayedWithout(condition, guidance)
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
    fun calendarRuleRetainsItsCalendarIdWhenTheServiceRequiresReconnection() {
        app.fixture.gmailConnected.set(true)
        app.fixture.calendarId = "launches@example.test"
        app.fixture.calendarWarning = "reconnect_required"
        openAutomations()
        val ruleId = "calendar-created"
        scrollToRule(ruleId)
        waitFor("Paused · Needs connection")
        assertDisplayed(
            ruleNode(ruleId, "launches@example.test"),
            ruleNode(ruleId, "Connect Google Calendar to enable this automation."),
        )
        ruleNode(ruleId, "View connections").assertIsEnabled()
        tag("workflow_toggle_$ruleId").assertDoesNotExist()
        app.fixture.calendarWarning = null
        (app.realtimeService as TestRealtimeService).invalidate(
            ChatChanges(connectorSlugs = setOf("google-calendar")),
        )
        waitAny(hasTestTag("workflow_toggle_$ruleId") and isEnabled())
    }

    @Test
    @KeyboardInput
    fun connectingAnAccountPreservesTheSharedRuleEditorAndEnablesSave() {
        val add = text("Add automation")
        val save = tag("workflow_save")
        val connection = text("View connections")
        val subject = desc("Subject contains")
        withGate({ app.fixture.beforeConnectionsRead = it }) {
            openAddAutomation(WORKFLOW_SHARED, keyboard = true)
            text(app.fixture.sharedTitle).assertIsDisplayed()
            selectGmailTrigger()
            subject.performTextInput("Release summary")
            text("Schedule").performClick().assertIsSelected()
            text("Event").performClick().assertIsSelected()
            assertDisplayed("Gmail · Message received")
            subject.assertTextContains("Release summary")
            save.assertIsNotEnabled()
            connection.assertDoesNotExist()
        }
        waitFor("View connections")
        save.assertIsNotEnabled()
        val connectionBounds = connection.bounds()
        val betweenActions =
            text("Cancel").bounds().right < connectionBounds.left &&
                connectionBounds.right < save.bounds().left
        assertTrue(betweenActions)
        connection.focus().assertIsFocused().clickAndExpect { waitFor("Connect") }
        authorizeGmailAndReturn()
        subject.assertTextContains("Release summary")
        save.assertIsEnabled().assertIsFocused()
        text("Cancel").pressEnter()
        text("Discard").pressEnter()
        add.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun calendarEditorOpensCalendarInTheWideConnectorPaneAndReturnsToItsDraft() {
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_PRIMARY)
        app.connectorFixture.removeAccount(CONNECTOR_CALENDAR_SECONDARY)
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

    private fun assertScheduleRequest(
        method: String,
        path: String,
        cron: String,
        timezone: String,
        exactKeys: Set<String>? = null,
        enabled: Boolean? = null,
    ) {
        val body = requestJson(method) { it == path }
        if (exactKeys != null) assertEquals(exactKeys, body.keys)
        if (enabled != null) assertEquals(enabled, body.getValue("enabled").jsonPrimitive.boolean)
        val schedule = body.getValue("schedule").jsonObject
        assertEquals(cron, schedule.str("cronExpression"))
        assertEquals(timezone, schedule.str("timezone"))
    }
}

private fun WorkflowRootTestFixture.authorizeGmailAndReturn() {
    app.connectorFixture.authorizeGmail()
    app.fixture.gmailConnected.set(true)
    clickBackAndExpect { await { !hasAny(hasText("View connections")) } }
}
