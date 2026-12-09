package ai.okou.android

import ai.okou.android.api.generated.Workflows
import ai.okou.android.auth.SessionModel
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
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
                        Json.decodeFromString<Workflows>(
                            checkNotNull(response.getBody()).readUtf8(),
                        )
                    val leadingRows =
                        List(16) { index ->
                            catalog
                                .first()
                                .copy(
                                    id = UUID(0, index.toLong()).toString(),
                                    name = "directory-item-$index",
                                    displayName = "Directory item $index",
                                )
                        }
                    val filtered =
                        if (dropRelease.get()) catalog.filterNot { it.id == WORKFLOW_RELEASE }
                        else catalog
                    response.setBody(Json.encodeToString(leadingRows + filtered))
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
            app.fixture.additionalGithubRules = fillerGithubRules(10)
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
            app.fixture.additionalGithubRules = fillerGithubRules(10)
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

            compose.onNodeWithTag("workflow_tab_automations").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("Add automation").performClick()
            compose.mainClock.advanceTimeBy(300)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        waitForTag("workflow_editor_fields")
        compose.onNodeWithText("Add automation").assertIsDisplayed()
        compose.onNodeWithText("Edit instructions").assertDoesNotExist()
    }

    private fun fillerGithubRules(count: Int): List<String> =
        List(count) { index ->
            """{"id":"filler-$index","ownerUserId":"user-a","enabled":false,"chatThreadId":null,"nextRunAt":null,"lastRunAt":null,"official":null,"kind":"event","eventType":"github-pull-request","eventConfig":{"provider":"github","event":"pull_request","repository":"example/repo-$index","action":"opened","filters":{}},"schedule":null,"scheduleSummary":null}"""
        }
}
