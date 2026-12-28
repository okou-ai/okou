package ai.okou.android

import ai.okou.android.chat.*
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.feature.workflows.R as WorkflowsR
import ai.okou.android.workflows.WorkflowDraftOutcome
import android.os.Looper
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

internal class WorkflowReturnRootTest : WorkflowRootTestFixture() {
    @Test
    fun unavailableConnectorAnnouncesTheReadFailureAndReturnsToTheDraft() {
        app.connectorFixture.unavailableCatalogSlugs = setOf("gmail")
        openAddAutomation()
        selectGmailTrigger()
        val subject = desc("Subject contains")
        subject.performTextReplacement("Release summary")
        awaitText("View connections").performClick()
        val error = awaitText("Couldn’t load connectors.").assert(politeLiveRegion)
        val paneBounds = tag("connector-detail").bounds()
        val errorBounds = error.bounds()
        assertEquals(24.dp, errorBounds.top - paneBounds.top)
        assertEquals(20.dp, errorBounds.left - paneBounds.left)
        assertEquals(20.dp, paneBounds.right - errorBounds.right)
        tapUnavailableWorkspaceNotification()
        val failure = str(R.string.auth_switch_workspace_failed)
        assertDisplayed(awaitAnyMatch(hasText(failure) and inTag("connector-detail")), error)
        clickBackAndExpect { waitFor("View connections") }
        text(failure).assertDoesNotExist()
        subject.assertTextContains("Release summary")
        tag("workflow_save").assertIsNotEnabled()
    }

    @Test
    fun switchFailureKeepsItsDeadlineWhenConnectorPermissionsLoad() {
        openAddAutomation()
        selectGmailTrigger()
        awaitText("View connections").performClick()
        val permissions = awaitText("Permissions")
        val requested = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.connectorFixture.firewallCatalogStarted = requested
        app.connectorFixture.firewallCatalogGate = release
        releaseLatches(release) {
            permissions.scrollAndClick()
            await { requested.count == 0L }
            tapUnavailableWorkspaceNotification()
            val failure = hasText(str(R.string.auth_switch_workspace_failed))
            val inPermissions = failure and inTag("connector-permissions-screen")
            awaitAnyMatch(inPermissions).assertIsDisplayed()
            advance(2_000)
            release.signalAndAwait { waitForTag("connector-permissions-list") }
            node(inPermissions).assertIsDisplayed()
            advanceAndExpect(3_500) { node(failure).assertDoesNotExist() }
        }
    }

    @Test
    fun pendingDraftHandoffSurvivesRecreationAndReturnsToItsOriginatingTab() {
        app.gate.signalAndAwait { waitFor("Personal chat") }
        openWorkflowDetail()
        val instructions = tag("workflow_tab_instructions").assertIsSelected()
        val requestGate = LatchGate()
        app.fixture.beforeDraftRead = { requestGate.hold() }
        val scenario = compose.activityRule.scenario
        try {
            tag("workflow_use").assertEnabledAndClick()
            waitIdle { requestGate.started.count == 0L }
            tag("workflow_tab_automations").performClick().assertIsSelected()
            tag("workflow_toggle_weekday").assertIsNotEnabled()
            ruleNode("weekday", "Edit").assertIsNotEnabled()
            scenario.recreate()
            awaitTag("workflow_use").assertIsNotEnabled()
            val workflows = checkNotNull(readySession().workflows)
            scenario.moveToState(Lifecycle.State.CREATED)
            requestGate.release.countDown()
            await {
                shadowOf(Looper.getMainLooper()).idle()
                workflows.draftHandoff.value?.outcome == WorkflowDraftOutcome.Ready
            }
        } finally {
            requestGate.release.countDown()
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        awaitTag("message_input").assertTextContains("/release-review Keep my existing draft")
        compose.pressBackAndExpect { instructions.assertIsSelected() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun wideChatClosesSearchBeforeReturningToTheWorkflowTab() {
        openWorkflowDetail()
        val automations = tag("workflow_tab_automations")
        assertEquals(automations.bounds().right, tag("workflow_use").bounds().right)
        automations.performClick()
        useInChat("/release-review Keep my existing draft")
        openSearch("Release")
        back()
        assertMissingThenDisplayed(tag("chat_search_query"), tag("message_input"))
        clickBackAndExpect { automations.assertIsSelected() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun rejectedDeletionOfAWorkflowChatWaitsForReadFeedbackInTheWorkflow() =
        withPendingChatDeletion(failBeforeDelete = true) { chats, chat, releaseDelete ->
            tag("workflow_tab_instructions").assertIsSelected()
            tag("conversation").assertDoesNotExist()
            val readFeedback =
                awaitText(app.getString(WorkflowsR.string.workflow_refresh_failed))
                    .assertIsDisplayed()
            val feedback = text("Couldn’t finish changing the chat.")
            compose.runWithManualClock {
                releaseDelete.countDown()
                await {
                    advanceFrame()
                    compose.runOnIdle { chat !in chats.uiState.value.pendingRowActions }
                }
                advanceFrame()
                assertDisplayedWithout(readFeedback, feedback)
                advanceAndExpect(5_300) { assertMissingThenDisplayed(readFeedback, feedback) }
                advanceAndExpect(3_000) { feedback.assertIsDisplayed() }
                val automations = tag("workflow_tab_automations")
                automations.performClick()
                advanceAndExpect(250) { automations.assertIsSelected() }
                feedback.assertIsDisplayed()
                advanceAndExpect(2_250) { feedback.assertDoesNotExist() }
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun rejectedDeletionOfAWorkflowChatStaysInItsOriginatingWorkflow() =
        withPendingChatDeletion { chats, chat, releaseDelete ->
            tag("workflow_row_$WORKFLOW_SHARED").performClick().assertIsSelected()
            compose.runOnIdle { assertTrue(chat in chats.uiState.value.pendingRowActions) }
            releaseDelete.countDown()
            waitIdle { chat !in chats.uiState.value.pendingRowActions }
            assertMissing("Couldn’t finish changing the chat.")
        }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h800dp")
    fun workflowChatDeletionWaitsForConfirmedToolbarActions() {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val sendRecordedGate = LatchGate()
        releaseLatches(sendRecordedGate.release, releaseDelete) {
            val api = app.fixture.chats
            val started =
                holdStartedChatDeletion(
                    requested,
                    releaseDelete, // A persisted first input would confirm the chat even with the
                    // receipt held.
                    beforeChatRecorded = { api.setHistoryEvents(it, emptyList()) },
                ) {
                    sendRecordedGate.hold()
                }
            openWorkflowDetail()
            useInChat()
            desc("Send").assertEnabledAndClick()
            val ready = readySession()
            val chats = ready.chats
            await { sendRecordedGate.started.count == 0L }
            val chat = checkNotNull(started.get())
            compose.runOnIdle { chats.refreshList() }
            waitIdle("workflow chat listed with its initial history loaded") {
                val history = ready.history.uiState.value
                chats.uiState.value.threads.any { it.id == chat } &&
                    history.thread?.id == chat &&
                    history.confirmation != null
            }
            assertDisplayedWithout(awaitTag("conversation"), desc("Chat actions"))
            sendRecordedGate.release.signalAndAwait { waitForChatActions() }
            confirmChatDeletion()
            await { requested.count == 0L }
            tag("workflow_tab_instructions").assertIsSelected()
            tag("conversation").assertDoesNotExist()
            releaseDelete.countDown()
            waitIdle { chat !in chats.uiState.value.pendingRowActions }
            waitFor("Couldn’t finish changing the chat.")
        }
    }

    private fun withPendingChatDeletion(
        failBeforeDelete: Boolean = false,
        block: (chats: ChatListModel, chat: String, releaseDelete: CountDownLatch) -> Unit,
    ) {
        val requested = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        val failDetailRefresh = AtomicBoolean(false)
        val started = holdStartedChatDeletion(requested, releaseDelete, failDetailRefresh)
        releaseLatches(releaseDelete) {
            val chats = startChatFromWorkflow(started)
            val chat = checkNotNull(started.get())
            if (failBeforeDelete) failDetailRefresh.set(true)
            confirmChatDeletion()
            await { requested.count == 0L }
            block(chats, chat, releaseDelete)
        }
    }

    /** Records the chat that Use in chat creates, then holds and rejects its deletion. */
    private fun holdStartedChatDeletion(
        requested: CountDownLatch,
        releaseDelete: CountDownLatch,
        failDetailRefresh: AtomicBoolean = AtomicBoolean(false),
        beforeChatRecorded: (String) -> Unit = {},
        afterChatRecorded: () -> Unit = {},
    ): AtomicReference<String?> {
        val started = AtomicReference<String?>(null)
        val chats = app.fixture.chats
        val respond = chats.commandResponse
        chats.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            val recorded =
                request.method == "POST" &&
                    path in setOf("/api/chat/events", "/api/chat-threads") &&
                    parseJsonObject(request.body.clone().readUtf8()).let { wire ->
                        (path == "/api/chat-threads" || wire["destination"] != null) &&
                            wire["clientThreadId"]?.let {
                                started.compareAndSet(null, it.jsonPrimitive.content)
                            } == true
                    }
            if (recorded) beforeChatRecorded(checkNotNull(started.get()))
            when {
                request.method == "DELETE" &&
                    started.get()?.let { path == "/api/chat-threads/$it" } == true -> {
                    requested.signalAndAwait { releaseDelete.await() }
                    httpStatusResponse(400)
                }
                request.method == "GET" &&
                    path == "/api/workflows/$WORKFLOW_RELEASE" &&
                    failDetailRefresh.get() -> httpStatusResponse(400)
                else -> respond(request).also { if (recorded) afterChatRecorded() }
            }
        }
        return started
    }

    /**
     * Sends the Use in chat draft and waits until its confirmed conversation exposes toolbar
     * actions.
     */
    private fun startChatFromWorkflow(started: AtomicReference<String?>): ChatListModel {
        openWorkflowDetail()
        useInChat()
        desc("Send").assertEnabledAndClick()
        val chats = readySession().chats
        await {
            val id = started.get()
            id != null && compose.runOnIdle { chats.uiState.value.threads.any { it.id == id } }
        }
        waitForChatActions()
        return chats
    }

    private fun waitForChatActions() {
        waitExists(hasContentDescription("Chat actions") and isEnabled())
        tag("conversation").assertIsDisplayed()
    }

    private fun confirmChatDeletion() {
        desc("Chat actions").performClick()
        clickThrough("Manage chat", "Delete chat", "Delete")
    }

    @Test
    @KeyboardInput
    fun cancellingDiscardRestoresFocusToEditedScheduleControl() {
        openAutomations()
        ruleNode("weekday", "Edit").performClick()
        val frequency = desc("Frequency")
        frequency.performClick()
        inMenu("Daily").clickAndExpect { frequency.assertTextContains("Daily") }
        text("Cancel").performClick()
        text("Keep editing").assertIsDisplayed().clickAndExpect { frequency.assertIsFocused() }
    }

    @Test
    @KeyboardInput
    fun compactCatalogRevealsOffscreenRowAfterShrinkAndFallsBackWhenRemoved() {
        val dropRelease = AtomicBoolean(false)
        mapCatalog { catalog ->
            val leadingRows =
                List(16) { index ->
                    JsonObject(
                        catalog.first() +
                            mapOf(
                                "id" to JsonPrimitive(UUID(0, index.toLong()).toString()),
                                "name" to JsonPrimitive("directory-item-$index"),
                                "displayName" to JsonPrimitive("Directory item $index"),
                            ),
                    )
                }
            val filtered =
                if (dropRelease.get()) {
                    catalog.filterNot { it["id"]?.jsonPrimitive?.content == WORKFLOW_RELEASE }
                } else catalog
            leadingRows + filtered
        }
        withWindowEnvironment {
            app.gate.countDown()
            openWorkflowsHub()
            waitFor("Directory item 0")
            val row = tag("workflow_row_$WORKFLOW_RELEASE")
            row.assertDoesNotExist()
            node(hasScrollToIndexAction()).performScrollToKey(WORKFLOW_RELEASE)
            row.pressEnter()
            waitForTag("workflow_detail_title")
            resizeWindow("en-rUS-w412dp-h300dp")
            waitForTag("workflow_detail_title")
            tag("workflow_directory").assertDoesNotExist()
            compose.pressBackAndExpect { row.assertDisplayedAndFocused() }
            waitIdle {
                currentReadySession()?.workflows?.state?.value?.catalogRefreshing == false
            }
            row.pressEnter()
            waitForTag("workflow_detail_title")
            dropRelease.set(true)
            back()
            await { !hasAny(hasTestTag("workflow_row_$WORKFLOW_RELEASE")) }
            tag("workflow_row_a3333333-3333-4333-8333-333333333333").assertDisplayedAndFocused()
        }
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w412dp-h640dp")
    fun savingNewEventRuleRevealsOffscreenRowBelowStickyTabsAndFocusesEdit() {
        app.fixture.calendarConnected = true
        app.fixture.additionalRules = fillerGithubRules(10)
        openAutomations()
        val automationsTab = tag("workflow_tab_automations")
        awaitAnyMatch(hasText("Add automation")).pressEnter()
        text("Event").performClick()
        desc("Calendar ID").performTextReplacement("team@example.test")
        tag("workflow_save").assertIsEnabled().pressEnter()
        val ruleTag = "workflow_rule_calendar-created"
        val ruleRow = awaitAnyMatch(hasTestTag(ruleTag)).assertIsDisplayed()
        ruleNode("calendar-created", "Edit").assertDisplayedAndFocused()
        val diagnostic = "Expected newly created event rule below sticky tabs"
        assertTrue(diagnostic, ruleRow.bounds().top >= automationsTab.bounds().bottom - 1.dp)
    }

    @Test
    @KeyboardInput
    @Config(qualifiers = "en-rUS-w412dp-h640dp")
    fun editingAndCancellingOffscreenEventAndScheduleRulesRevealRowAndRestoreFocus() {
        app.fixture.calendarConnected = true
        app.fixture.calendarId = "primary"
        app.fixture.additionalRules = fillerGithubRules(10)
        withWindowEnvironment {
            openAutomations()
            val automationsTab = tag("workflow_tab_automations")
            // Edit and save an offscreen Google Calendar Event rule.
            val calendarTag = "workflow_rule_calendar-created"
            scrollToRule("calendar-created")
            waitForTag(calendarTag)
            val calendarEdit = ruleNode("calendar-created", "Edit")
            calendarEdit.pressEnter()
            waitForTag("workflow_save")
            desc("Calendar ID").performTextReplacement("ops@example.test")
            resizeWindow("en-rUS-w412dp-h360dp")
            awaitAnyMatch(hasTestTag("workflow_save")).assertIsEnabled().pressEnter()
            waitForTag(calendarTag)
            calendarEdit.assertDisplayedAndFocused()
            assertTrue(
                "Expected saved event rule below sticky tabs",
                tag(calendarTag).bounds().top >= automationsTab.bounds().bottom - 1.dp,
            )
            // Open and cancel an existing Event rule after window shrink leaves it offscreen.
            calendarEdit.pressEnter()
            waitForTag("workflow_save")
            resizeWindow("en-rUS-w412dp-h320dp")
            waitForTag("workflow_save")
            compose.pressBackAndExpect { waitForTag(calendarTag) }
            calendarEdit.assertDisplayedAndFocused()
            // Open and cancel an existing Schedule rule after window shrink leaves it
            // offscreen.
            val scheduleTag = "workflow_rule_weekday"
            scrollToRule("weekday")
            waitForTag(scheduleTag)
            val scheduleEdit = ruleNode("weekday", "Edit")
            scheduleEdit.pressEnter()
            waitForTag("workflow_save")
            resizeWindow("en-rUS-w412dp-h300dp")
            waitForTag("workflow_save")
            compose.pressBackAndExpect { waitForTag(scheduleTag) }
            scheduleEdit.assertDisplayedAndFocused()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWorkflowEditorRetainsDetailGeometryAndSeparatesEditors() {
        app.gate.countDown()
        openWorkflowDetail()
        val detailTitle = tag("workflow_detail_title").assertIsDisplayed()
        val detailTopBefore = detailTitle.bounds().top
        text("Edit instructions").clickAndExpect { waitForTag("workflow_editor_fields") }
        val nameField = desc("Display name")
        nameField.performClick()
        nameField.performTextReplacement("")
        compose.pressBackAndExpect { waitFor("Discard unsaved changes?") }
        compose.runWithManualClock {
            text("Discard").performClick()
            advance(48)
            assertEquals(detailTopBefore.value, detailTitle.bounds().top.value, 1f)
            tag("workflow_tab_automations").performSemanticsAction(SemanticsActions.OnClick)
            advanceFrame()
            text("Add automation").performSemanticsAction(SemanticsActions.OnClick)
            advance(300)
        }
        waitForTag("workflow_editor_fields")
        assertDisplayedWithout("Add automation", "Edit instructions")
    }

    @Test
    fun workflowFromResourcesInsideWorkflowChatPushesForwardAndReturnsThroughStack() {
        val chatsFixture = app.fixture.chats
        val sharedTitle = app.fixture.sharedTitle
        val started = AtomicReference<String?>(null)
        val workflowResponse = chatsFixture.commandResponse
        chatsFixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath
            if (
                request.method == "POST" && path in setOf("/api/chat/events", "/api/chat-threads")
            ) {
                val wire = parseJsonObject(request.body.clone().readUtf8())
                if (path == "/api/chat-threads" || wire["destination"] != null) {
                    val threadId = wire["clientThreadId"]?.jsonPrimitive?.content
                    if (threadId != null && started.compareAndSet(null, threadId))
                        chatsFixture.setChatHistory(
                            historyEventWire(
                                HISTORY_RUN,
                                1,
                                threadId,
                                type = "input.automation",
                                payload =
                                    """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_SHARED","workflowName":"$sharedTitle"}]}}""",
                            ),
                            completedEventWire(thread = threadId),
                            thread = threadId,
                        )
                }
            }
            workflowResponse(request)
        }
        app.gate.countDown()
        openWorkflowDetail()
        tag("workflow_use").clickAndExpect { waitForTag("message_input") }
        desc("Send").assertEnabledAndClick()
        val chats = readySession().chats
        await {
            val id = started.get()
            id != null && compose.runOnIdle { chats.uiState.value.threads.any { it.id == id } }
        }
        waitExists(hasContentDescription("Chat actions") and isEnabled())
        clickThrough(desc("Chat actions"), text("Chat resources"))
        // The catalog loads independently and inserts its empty notice above the tap target.
        waitFor("No artifacts yet")
        val workflowRow =
            hasText(sharedTitle) and
                inTag("chat_resources_list") and
                hasClickAction() and
                isEnabled()
        val row = awaitMatch(workflowRow).assertIsDisplayed()
        val title = text("Workflows")
        val enteringLeft = compose.runWithManualClockResult {
            row.performClick()
            compose.mainClock.advanceTimeUntil(timeoutMillis = 140) {
                nodeCount(hasText("Workflows")) == 1
            }
            advance(125)
            title.bounds().left
        }
        val settledLeft = title.bounds().left
        val message =
            "Expected workflow opened from Resources inside a workflow chat to push from the right of $settledLeft, saw $enteringLeft"
        assertTrue(message, enteringLeft > settledLeft)
        val workflowTitle = awaitAnyMatch(hasTestTag("workflow_detail_title"))
        workflowTitle.assertIsDisplayed().assertTextContains(sharedTitle)
        val gesture = PredictiveBackGesture(compose)
        gesture.assertSlides(workflowTitle)
        unmergedTag("chat_artifact_resources").assertExists()
        gesture.commit()
        waitForTag("chat_artifact_resources")
        compose.pressBackAndExpect { waitForTag("conversation") }
        back()
        awaitAnyMatch(hasTestTag("workflow_detail_title"))
            .assertIsDisplayed()
            .assertTextContains(app.fixture.releaseTitle)
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w1000dp-h800dp",
        application = WorkflowTriggerRootApplication::class,
    )
    fun catalogDenialMakesTheVisibleWorkflowTriggerStaticDuringSearch() {
        val gate = app.gate
        val requested = AtomicBoolean()
        interceptPath("/api/workflows") { _, _ ->
            requested.set(true)
            gate.await()
            httpStatusResponse(403)
        }
        awaitText("Personal chat").clickAndExpect { waitForWorkflowTrigger() }
        openSearch("Personal")
        await { requested.get() }
        node(hasTestTag(WorkflowTriggerTag) and hasClickAction()).assertIsDisplayed()
        gate.countDown()
        awaitMatch(hasTestTag(WorkflowTriggerTag) and !hasClickAction()).assertIsDisplayed()
    }

    @Test
    @KeyboardInput
    @Config(application = WorkflowTriggerRootApplication::class)
    fun triggerSourceOpensAutomationDetailsAndReturnsFocusToTheSource() {
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        val position = source.bounds()
        source.pressEnter()
        assertAutomationsOpen("Release checklist")
        recreate()
        assertAutomationsOpen()
        compose.pressBackAndExpect { waitExists(hasTestTag(WorkflowTriggerTag) and isFocused()) }
        assertEquals(position, source.bounds())
        assertDisplayed("Scheduled run started.")
    }

    @Test
    @KeyboardInput
    @Config(
        qualifiers = "en-rUS-w1000dp-h800dp",
        application = WorkflowTriggerRootApplication::class,
    )
    fun triggerSourceReturnsToTheConversationWithWorkspaceSearchStillOpen() {
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        val source = waitForWorkflowTrigger()
        openSearch("Personal")
        source.pressEnter()
        assertAutomationsOpen()
        compose.pressBackAndExpect { tag("chat_search_query").assertTextContains("Personal") }
        waitExists(hasTestTag(WorkflowTriggerTag) and isFocused())
    }

    @Test
    @Config(application = WorkflowTriggerRootApplication::class)
    fun deletingAWorkflowFromItsTriggerReturnsToChatWithoutALinkError() {
        val fixture = app.fixture
        interceptPath("/api/workflows/$WORKFLOW_RELEASE") { request, respond ->
            if (request.method == "DELETE") {
                fixture.releaseInCatalog = false
                MockResponse().setResponseCode(204)
            } else respond(request)
        }
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        waitForWorkflowTrigger(clickable = true).performClick()
        assertAutomationsOpen("Release checklist")
        desc("Actions for Release checklist").performClick()
        clickThrough(inMenu("Delete workflow"), text("Delete"))
        waitExists(hasTestTag(WorkflowTriggerTag) and !hasClickAction())
        awaitText("Scheduled run started.").assertIsDisplayed()
        text(app.getString(ConversationR.string.conversation_link_unavailable)).assertDoesNotExist()
        tag("workflow_detail_title").assertDoesNotExist()
    }

    @Test
    @Config(application = WorkflowTriggerRootApplication::class)
    fun missingWorkflowTriggerStillReportsALinkError() {
        interceptPath("/api/workflows/$WORKFLOW_RELEASE") { _, _ -> httpStatusResponse(404) }
        app.gate.countDown()
        awaitText("Personal chat").performClick()
        waitForWorkflowTrigger(clickable = true).performClick()
        awaitText(app.getString(ConversationR.string.conversation_link_unavailable))
            .assertIsDisplayed()
        node(hasTestTag(WorkflowTriggerTag) and !hasClickAction()).assertIsDisplayed()
    }

    @Test
    @Config(application = WorkflowTriggerRootApplication::class)
    fun triggerCanOpenAWorkflowCreatedSinceTheCatalogWasRead() {
        app.fixture.releaseInCatalog = false
        openHubWithCatalog(waitRowId = WORKFLOW_SHARED)
        back()
        app.fixture.releaseInCatalog = true
        awaitText("Personal chat").performClick()
        waitForWorkflowTrigger(clickable = true).performClick()
        assertAutomationsOpen("Release checklist")
    }

    private fun assertAutomationsOpen(title: String? = null) {
        val header = awaitTag("workflow_detail_title")
        if (title != null) header.assertTextContains(title)
        tag("workflow_tab_automations").assertIsSelected()
    }
}
