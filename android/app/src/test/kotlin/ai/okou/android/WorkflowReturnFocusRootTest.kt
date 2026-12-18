package ai.okou.android

import ai.okou.android.auth.SessionModel
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h840dp",
    application = WorkflowRootApplication::class,
)
internal class WorkflowReturnFocusRootTest : WorkflowRootTestFixture() {
    @Test
    fun compactCatalogRevealsOffscreenRowAfterShrinkAndFallsBackWhenRemoved() =
        withHardwareKeyboard {
            val dropRelease = AtomicBoolean(false)
            val service = app.fixture.chats
            val respond = service.commandResponse
            service.commandResponse = { request ->
                val response = respond(request)
                if (request.requestUrl?.encodedPath == "/api/workflows") {
                    checkNotNull(response)
                    val catalog =
                        Json.parseToJsonElement(checkNotNull(response.getBody()).readUtf8())
                            .jsonArray
                            .map { it.jsonObject }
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
                            catalog.filterNot {
                                it["id"]?.jsonPrimitive?.content == WORKFLOW_RELEASE
                            }
                        } else catalog
                    response.setBody(JsonArray(leadingRows + filtered).toString())
                } else response
            }
            val originalQualifiers = RuntimeEnvironment.getQualifiers()
            try {
                app.gate.countDown()
                openWorkflowsHub()
                waitFor("Directory item 0")
                val row = compose.onNodeWithTag("workflow_row_$WORKFLOW_RELEASE")
                compose.onNode(hasScrollToIndexAction()).performScrollToKey(WORKFLOW_RELEASE)
                row.pressEnter()
                waitForTag("workflow_detail_title")

                RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h300dp")
                compose.activityRule.scenario.recreate()
                waitForTag("workflow_detail_title")
                compose.onNodeWithTag("workflow_directory").assertDoesNotExist()

                back()
                row.assertIsDisplayed().assertIsFocused()
                compose.waitUntil(10_000) {
                    compose.runOnIdle {
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready
                            ?.workflows
                            ?.state
                            ?.value
                            ?.catalogRefreshing == false
                    }
                }

                row.pressEnter()
                waitForTag("workflow_detail_title")
                dropRelease.set(true)
                back()
                compose.waitUntil(10_000) {
                    compose
                        .onAllNodesWithTag("workflow_row_$WORKFLOW_RELEASE")
                        .fetchSemanticsNodes()
                        .isEmpty()
                }
                compose
                    .onNodeWithTag("workflow_row_a3333333-3333-4333-8333-333333333333")
                    .assertIsDisplayed()
                    .assertIsFocused()
            } finally {
                RuntimeEnvironment.setQualifiers(originalQualifiers)
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h640dp")
    fun savingNewEventRuleRevealsOffscreenRowBelowStickyTabsAndFocusesEdit() =
        withHardwareKeyboard {
            app.fixture.calendarConnected = true
            app.fixture.additionalRules = fillerGithubRules(10)
            openWorkflowDetail()
            val automationsTab = compose.onNodeWithTag("workflow_tab_automations")
            automationsTab.performClick()
            waitFor("Add automation")

            compose.onNodeWithText("Add automation").pressEnter()
            compose.onNodeWithText("Event").performClick()
            val calendar = compose.onNodeWithContentDescription("Calendar ID")
            calendar.performTextReplacement("team@example.test")
            val save = compose.onNodeWithTag("workflow_save")
            save.assertIsEnabled().pressEnter()

            val ruleTag = "workflow_rule_calendar-created"
            waitForTag(ruleTag)
            val ruleRow = compose.onNodeWithTag(ruleTag).assertIsDisplayed()
            val edit = compose.onNode(hasText("Edit") and hasAnyAncestor(hasTestTag(ruleTag)))
            edit.assertIsDisplayed().assertIsFocused()
            assertTrue(
                "Expected newly created event rule below sticky tabs",
                ruleRow.getUnclippedBoundsInRoot().top >=
                    automationsTab.getUnclippedBoundsInRoot().bottom - 1.dp,
            )
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h640dp")
    fun editingAndCancellingOffscreenEventAndScheduleRulesRevealRowAndRestoreFocus() =
        withHardwareKeyboard {
            app.fixture.calendarConnected = true
            app.fixture.calendarId = "primary"
            app.fixture.additionalRules = fillerGithubRules(10)
            val originalQualifiers = RuntimeEnvironment.getQualifiers()
            try {
                openWorkflowDetail()
                val automationsTab = compose.onNodeWithTag("workflow_tab_automations")
                automationsTab.performClick()
                val detailList =
                    compose.onNode(
                        hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("workflow_detail")),
                    )

                // Edit and save an offscreen Google Calendar Event rule.
                val calendarTag = "workflow_rule_calendar-created"
                detailList.performScrollToKey("calendar-created")
                waitForTag(calendarTag)
                val calendarEdit =
                    compose.onNode(hasText("Edit") and hasAnyAncestor(hasTestTag(calendarTag)))
                calendarEdit.pressEnter()
                waitForTag("workflow_save")
                compose
                    .onNodeWithContentDescription("Calendar ID")
                    .performTextReplacement("ops@example.test")
                RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h360dp")
                compose.activityRule.scenario.recreate()
                waitForTag("workflow_save")
                compose.onNodeWithTag("workflow_save").assertIsEnabled().pressEnter()

                waitForTag(calendarTag)
                calendarEdit.assertIsDisplayed().assertIsFocused()
                assertTrue(
                    "Expected saved event rule below sticky tabs",
                    compose.onNodeWithTag(calendarTag).getUnclippedBoundsInRoot().top >=
                        automationsTab.getUnclippedBoundsInRoot().bottom - 1.dp,
                )

                // Open and cancel an existing Event rule after window shrink leaves it offscreen.
                calendarEdit.pressEnter()
                waitForTag("workflow_save")
                RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h320dp")
                compose.activityRule.scenario.recreate()
                waitForTag("workflow_save")
                back()

                waitForTag(calendarTag)
                calendarEdit.assertIsDisplayed().assertIsFocused()

                // Open and cancel an existing Schedule rule after window shrink leaves it
                // offscreen.
                val scheduleTag = "workflow_rule_weekday"
                detailList.performScrollToKey("weekday")
                waitForTag(scheduleTag)
                val scheduleEdit =
                    compose.onNode(hasText("Edit") and hasAnyAncestor(hasTestTag(scheduleTag)))
                scheduleEdit.pressEnter()
                waitForTag("workflow_save")
                RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h300dp")
                compose.activityRule.scenario.recreate()
                waitForTag("workflow_save")
                back()

                waitForTag(scheduleTag)
                scheduleEdit.assertIsDisplayed().assertIsFocused()
            } finally {
                RuntimeEnvironment.setQualifiers(originalQualifiers)
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideWorkflowEditorRetainsDetailGeometryAndSeparatesEditors() {
        app.gate.countDown()
        openWorkflowDetail()
        val detailTitle = compose.onNodeWithTag("workflow_detail_title").assertIsDisplayed()
        val detailTopBefore = detailTitle.getUnclippedBoundsInRoot().top

        compose.onNodeWithText("Edit instructions").performClick()
        waitForTag("workflow_editor_fields")
        val nameField = compose.onNodeWithContentDescription("Display name")
        nameField.performClick()
        nameField.performTextReplacement("")
        back()
        waitFor("Discard unsaved changes?")

        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithText("Discard").performClick()
            compose.mainClock.advanceTimeBy(48)
            assertEquals(
                detailTopBefore.value,
                detailTitle.getUnclippedBoundsInRoot().top.value,
                1f,
            )

            compose
                .onNodeWithTag("workflow_tab_automations")
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            compose
                .onNodeWithText("Add automation")
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeBy(300)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        waitForTag("workflow_editor_fields")
        compose.onNodeWithText("Add automation").assertIsDisplayed()
        compose.onNodeWithText("Edit instructions").assertDoesNotExist()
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
                val wire = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                if (path == "/api/chat-threads" || wire["destination"] != null) {
                    val threadId = wire["clientThreadId"]?.jsonPrimitive?.content
                    if (threadId != null && started.compareAndSet(null, threadId)) {
                        chatsFixture.setHistoryEvents(
                            threadId,
                            listOf(
                                historyEventWire(
                                    id = HISTORY_RUN,
                                    seq = 1,
                                    thread = threadId,
                                    type = "input.automation",
                                    payload =
                                        """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_SHARED","workflowName":"$sharedTitle"}]}}""",
                                ),
                                historyEventWire(
                                    thread = threadId,
                                    type = "run.completed",
                                    payload = "null",
                                ),
                            ),
                        )
                    }
                }
            }
            workflowResponse(request)
        }

        app.gate.countDown()
        openWorkflowDetail()
        compose.onNodeWithTag("workflow_use").performClick()
        waitForTag("message_input")
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        val chats = compose.runOnIdle {
            checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
                .chats
        }
        compose.waitUntil(10_000) {
            val id = started.get()
            id != null && compose.runOnIdle { chats.uiState.value.threads.any { it.id == id } }
        }
        compose.waitUntilExactlyOneExists(
            hasContentDescription("Chat actions") and isEnabled(),
            10_000,
        )

        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithText("Chat resources").performClick()
        // The catalog loads independently and inserts its empty notice above the tap target.
        waitFor("No artifacts yet")
        val workflowRow =
            hasText(sharedTitle) and
                hasAnyAncestor(hasTestTag("chat_resources_list")) and
                hasClickAction() and
                isEnabled()
        compose.waitUntilExactlyOneExists(workflowRow, 10_000)
        val row = compose.onNode(workflowRow).assertIsDisplayed()

        val title = compose.onNodeWithText("Workflows")
        compose.mainClock.autoAdvance = false
        val enteringLeft: Dp
        try {
            row.performClick()
            compose.mainClock.advanceTimeUntil(timeoutMillis = 140) {
                compose.onAllNodesWithText("Workflows").fetchSemanticsNodes().size == 1
            }
            compose.mainClock.advanceTimeBy(125)
            enteringLeft = title.getUnclippedBoundsInRoot().left
        } finally {
            compose.mainClock.autoAdvance = true
        }
        val settledLeft = title.getUnclippedBoundsInRoot().left
        assertTrue(
            "Expected workflow opened from Resources inside a workflow chat to push from the right of $settledLeft, saw $enteringLeft",
            enteringLeft > settledLeft,
        )
        waitForTag("workflow_detail_title")
        val workflowTitle = compose.onNodeWithTag("workflow_detail_title")
        workflowTitle.assertIsDisplayed().assertTextContains(sharedTitle)

        val gesture = PredictiveBackGesture(compose)
        gesture.assertSlides(workflowTitle)
        compose.onNodeWithTag("chat_artifact_resources", useUnmergedTree = true).assertExists()
        gesture.commit()
        waitForTag("chat_artifact_resources")
        back()
        waitForTag("conversation")
        back()
        waitForTag("workflow_detail_title")
        compose
            .onNodeWithTag("workflow_detail_title")
            .assertIsDisplayed()
            .assertTextContains(app.fixture.releaseTitle)
    }

    private fun fillerGithubRules(count: Int): List<String> =
        List(count) { index ->
            """{"id":"filler-$index","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/repo-$index","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""
        }
}
