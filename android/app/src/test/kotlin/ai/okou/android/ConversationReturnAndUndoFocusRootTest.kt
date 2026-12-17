package ai.okou.android

import ai.okou.android.artifacts.ConfirmedWorkflowResources
import ai.okou.android.artifacts.WorkflowResource
import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConversationHistorySync
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h840dp", application = ChatListApplication::class)
internal class ConversationReturnAndUndoFocusRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun conversationFindSurvivesRecreationAndRevealsOffscreenHitRowOnBack() = withHardwareKeyboard {
        val targetId = UUID(0, 1L).toString()
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val rows =
            (1..20).map { seq ->
                val id = UUID(0, seq.toLong()).toString()
                val label = "Launch marker %02d".format(seq)
                historyEventWire(
                    id = id,
                    seq = seq.toLong(),
                    type = "output.message",
                    payload = """{"content":"$label"}""",
                    createdAt =
                        today
                            .minusDays((20 - seq) / 7L)
                            .atTime(12, 0)
                            .atZone(zone)
                            .toInstant()
                            .plusSeconds(seq.toLong())
                            .toString(),
                )
            } +
                historyEventWire(
                    id = HISTORY_LAST_EVENT,
                    seq = 21L,
                    type = "run.completed",
                    payload = "null",
                )
        app.fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            app.responseGate.countDown()
            awaitListAndNames()
            compose.onNodeWithText("Personal chat").performClick()
            awaitText("Launch marker", partial = true)

            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithText("Find messages").performClick()
            val query = compose.onNodeWithTag("conversation_find_query")
            query.performTextInput("Launch marker")
            compose.waitUntilExactlyOneExists(hasFindMatchCount(20), 10_000)
            compose.onNodeWithText("Today").assertIsDisplayed()

            val findList =
                compose.onNode(
                    hasScrollToIndexAction() and hasAnyAncestor(hasTestTag("conversation_find")),
                )
            findList.performScrollToKey(targetId)
            val targetRow = compose.onNodeWithText("Launch marker 01", substring = true)
            targetRow.assertIsDisplayed().performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_find_hit"), 10_000)

            RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h300dp")
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)

            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("conversation_find").assertIsDisplayed()
            query.assertTextContains("Launch marker")
            compose.waitUntil(10_000) {
                compose
                    .onAllNodesWithText("Launch marker 01", substring = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            targetRow.assertIsDisplayed().assertIsFocused()
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun chatResourcesRevealsOffscreenWorkflowAndRelatedRowsAfterWindowShrink() =
        withHardwareKeyboard {
            val workflowTitle = "Release automation"
            val relatedTitle = "Related conversation"
            val fixture = ArtifactApiFixture(app.fixture, extraFiles = 14)
            fixture.install()
            val workflows = WorkflowApiFixture(chats = app.fixture)
            workflows.releaseTitle = workflowTitle
            installAutomationAndRelatedHistory(fixture.sourceTitle, workflowTitle, relatedTitle)
            val originalQualifiers = RuntimeEnvironment.getQualifiers()
            try {
                app.responseGate.countDown()
                awaitText(fixture.sourceTitle)
                seedWorkflowResource(workflowTitle)
                openChatResources(fixture.sourceTitle)
                awaitText(fixture.summary.title)
                awaitAutomationAndRelatedResources()

                val list = compose.onNodeWithTag("chat_resources_list")
                list.performScrollToKey("workflow:$WORKFLOW_RELEASE")
                val workflowRow = compose.onNodeWithText(workflowTitle).assertIsDisplayed()
                workflowRow.performClick()
                compose.waitUntilExactlyOneExists(hasTestTag("workflow_detail"), 10_000)

                RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h300dp")
                compose.activityRule.scenario.recreate()
                compose.waitUntilExactlyOneExists(hasTestTag("workflow_detail"), 10_000)
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

                workflowRow.assertIsDisplayed().assertIsFocused()

                list.performScrollToKey("related:$CHAT_IN_PROJECT")
                val relatedRow = compose.onNodeWithText(relatedTitle).assertIsDisplayed()
                relatedRow.performClick()
                compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)

                RuntimeEnvironment.setQualifiers("en-rUS-w412dp-h280dp")
                compose.activityRule.scenario.recreate()
                compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)
                compose.onNodeWithContentDescription("Back").performClick()

                relatedRow.assertIsDisplayed().assertIsFocused()
            } finally {
                RuntimeEnvironment.setQualifiers(originalQualifiers)
            }
        }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun chatResourcesFallsBackToNearestVisibleRowWhenRelatedRowDisappears() = withHardwareKeyboard {
        val workflowTitle = "Release automation"
        val relatedTitle = "Related conversation"
        val hideRelated = AtomicBoolean(false)
        val fixture = ArtifactApiFixture(app.fixture)
        fixture.install()
        val workflows = WorkflowApiFixture(chats = app.fixture)
        workflows.releaseTitle = workflowTitle
        installAutomationAndRelatedHistory(
            fixture.sourceTitle,
            workflowTitle,
            relatedTitle,
            hideRelated = hideRelated,
        )

        app.responseGate.countDown()
        awaitText(fixture.sourceTitle)
        seedWorkflowResource(workflowTitle)
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        awaitAutomationAndRelatedResources()

        val list = compose.onNodeWithTag("chat_resources_list")
        list.performScrollToKey("related:$CHAT_IN_PROJECT")
        compose.onNodeWithText(relatedTitle).assertIsDisplayed().performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("conversation"), 10_000)

        hideRelated.set(true)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText(relatedTitle).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText(workflowTitle).assertIsDisplayed().assertIsFocused()
    }

    @Test
    fun chatListUndoTimeoutRestoresListFocusInsteadOfSettings() = withHardwareKeyboard {
        installArchiveUndoHandler()
        app.responseGate.countDown()
        awaitListAndNames()

        compose.onNodeWithTag("chat_$CHAT_PERSONAL").performTouchInput { longClick() }
        compose.onNodeWithText("Archive chat").performClick()
        val undo = compose.onNodeWithText("Undo")
        compose.waitUntilExactlyOneExists(hasText("Undo") and isEnabled(), 10_000)
        undo.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

        advanceUndoTimeBy(5_500)
        undo.assertDoesNotExist()
        compose.onNodeWithTag("chat_list").assertIsFocused()
        compose.onNodeWithContentDescription("Settings").assertIsNotFocused()
    }

    @Test
    fun chatListUndoDismissRestoresOriginatingRowWhenVisibleOrListWhenGone() =
        withHardwareKeyboard {
            installArchiveUndoHandler()
            app.responseGate.countDown()
            awaitListAndNames()

            // Archive CHAT_PERSONAL in Inbox, then view Archived where CHAT_PERSONAL is visible.
            compose.onNodeWithTag("chat_$CHAT_PERSONAL").performTouchInput { longClick() }
            compose.onNodeWithText("Archive chat").performClick()
            compose.waitUntilExactlyOneExists(hasText("Undo") and isEnabled(), 10_000)

            compose.onNodeWithContentDescription("Filter").performClick()
            compose.onNodeWithText("Archived").performClick()
            val archivedRow = compose.onNodeWithTag("chat_$CHAT_PERSONAL")
            compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)

            val dismiss = compose.onNodeWithContentDescription("Dismiss")
            dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            dismiss.performKeyInput { pressKey(Key.Enter) }
            dismiss.assertDoesNotExist()
            archivedRow.assertIsDisplayed().assertIsFocused()

            // Now unarchive CHAT_PERSONAL while on Archived so the row leaves the list.
            archivedRow.performTouchInput { longClick() }
            compose.onNodeWithText("Unarchive chat").performClick()
            compose.waitUntilExactlyOneExists(hasText("Undo") and isEnabled(), 10_000)
            archivedRow.assertDoesNotExist()

            dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            dismiss.performKeyInput { pressKey(Key.Enter) }
            dismiss.assertDoesNotExist()
            compose.onNodeWithTag("chat_list").assertIsFocused()
            compose.onNodeWithContentDescription("Settings").assertIsNotFocused()
        }

    @Test
    fun chatListUndoTimeoutPreservesManualFocusAndConversationUndoDismissRestoresActions() =
        withHardwareKeyboard {
            installArchiveUndoHandler()
            app.responseGate.countDown()
            awaitListAndNames()

            // Manual focus move off the list Undo Snackbar is preserved when it times out.
            compose.onNodeWithTag("chat_$CHAT_PERSONAL").performTouchInput { longClick() }
            compose.onNodeWithText("Archive chat").performClick()
            val undo = compose.onNodeWithText("Undo")
            compose.waitUntilExactlyOneExists(hasText("Undo") and isEnabled(), 10_000)
            undo.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val otherControl = compose.onNodeWithContentDescription("Filter")
            otherControl.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

            advanceUndoTimeBy(5_500)
            undo.assertDoesNotExist()
            otherControl.assertIsFocused()

            // Conversation Undo Snackbar Dismiss restores focus to Chat actions.
            compose.onNodeWithContentDescription("Filter").performClick()
            compose.onNodeWithText("Archived").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
            compose.onNodeWithTag("chat_$CHAT_PERSONAL").performClick()
            awaitText("Native history reply")

            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithText("Unarchive chat").performClick()
            val conversationFeedback = hasAnyAncestor(hasTestTag("conversation_feedback"))
            val convDismiss =
                compose.onNode(hasText("Undo") and conversationFeedback).let {
                    compose.waitUntilExactlyOneExists(
                        hasText("Undo") and conversationFeedback and isEnabled(),
                        10_000,
                    )
                    compose.onNode(
                        androidx.compose.ui.test.hasContentDescription("Dismiss") and
                            conversationFeedback,
                    )
                }
            convDismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            convDismiss.performKeyInput { pressKey(Key.Enter) }
            convDismiss.assertDoesNotExist()
            compose.onNodeWithContentDescription("Chat actions").assertIsFocused()
        }

    @Test
    fun inlineArtifactLinksInTableAndDuplicateOccurrencesOpenInAppPreviewAndReturnFocus() =
        withHardwareKeyboard {
            val fixture = ArtifactApiFixture(app.fixture)
            fixture.install()
            val body =
                """
                /artifacts/artifacts2.md

                [Open summary again](/artifacts/artifacts2.md)

                | Artifact |
                | --- |
                | /artifacts/artifacts2.md |
                | https://pv-demo.okou.app/ |
                """
                    .trimIndent()
            val rows =
                listOf(
                    historyEventWire(
                        id = UUID(0, 1L).toString(),
                        seq = 1L,
                        type = "output.message",
                        payload = """{"content":${body.replace("\n", "\\n").let { "\"$it\"" }}}""",
                    ),
                    historyEventWire(
                        id = HISTORY_LAST_EVENT,
                        seq = 2L,
                        type = "run.completed",
                        payload = "null",
                    ),
                )
            app.fixture.setHistoryEvents(CHAT_PERSONAL, rows)
            app.responseGate.countDown()
            awaitText(fixture.sourceTitle)
            compose.onNodeWithText(fixture.sourceTitle).performClick()
            awaitText("Open summary again")

            val duplicateLink =
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                    hasAnyAncestor(hasText("Open summary again"))
            compose.onNodeWithText("Open summary again").performFirstLinkClick()
            val summaryFirstLine = fixture.summaryBody.lineSequence().first().substringAfter(". ")
            awaitText(summaryFirstLine, partial = true)
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            compose.onNodeWithContentDescription("Back").performClick()
            awaitText("Open summary again")
            compose.onNode(duplicateLink, useUnmergedTree = true).assertIsFocused()

            val tableLink =
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                    hasAnyAncestor(hasText("/artifacts/artifacts2.md"))
            compose.onNodeWithText("/artifacts/artifacts2.md").performFirstLinkClick()
            awaitText(summaryFirstLine, partial = true)
            assertNull(shadowOf(compose.activity).nextStartedActivity)

            compose.onNodeWithContentDescription("Back").performClick()
            awaitText("/artifacts/artifacts2.md")
            compose.onNode(tableLink, useUnmergedTree = true).assertIsFocused()

            val capabilityLink =
                SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                    hasAnyAncestor(hasText("https://pv-demo.okou.app/"))
            compose.onNodeWithText("https://pv-demo.okou.app/").performFirstLinkClick()
            awaitText("pv-demo.okou.app")
            compose.activityRule.scenario.recreate()
            awaitText("pv-demo.okou.app")
            // Simulate losing the in-memory visit that owns the capability URL.
            compose.runOnIdle { ready.chatArtifacts.showArtifactVisit(null) }
            compose.activityRule.scenario.recreate()
            awaitText("https://pv-demo.okou.app/")
            compose.onNode(capabilityLink, useUnmergedTree = true).assertIsFocused()
        }

    private fun installArchiveUndoHandler() {
        val events = app.fixture.rowEventTail()
        var seq = 24L
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                    val nextSeq = seq++
                    events.add(nextSeq to request.rowEvent(nextSeq, CHAT_PERSONAL, "archived"))
                    MockResponse().setResponseCode(204)
                }
                "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> {
                    val nextSeq = seq++
                    events.add(nextSeq to request.rowEvent(nextSeq, CHAT_PERSONAL, "unarchived"))
                    MockResponse().setResponseCode(204)
                }
                else -> null
            }
        }
    }

    private fun installAutomationAndRelatedHistory(
        sourceTitle: String,
        workflowTitle: String,
        relatedTitle: String,
        hideRelated: AtomicBoolean = AtomicBoolean(false),
    ) {
        val events = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null) events(request)
            else
                jsonResponse(
                    """{"events":[${chatEventWire(title = sourceTitle)},${chatEventWire(
                        id = "77777777-7777-4777-8777-777777777777",
                        seq = 23,
                        thread = CHAT_IN_PROJECT,
                        title = relatedTitle,
                    )}],"hasMore":false}""",
                )
        }
        val beforeHistory = app.fixture.historyRows
        app.fixture.historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
        app.fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) beforeHistory(request)
            else {
                val launch =
                    historyEventWire(
                        id = HISTORY_RUN,
                        seq = 1,
                        type = "input.automation",
                        payload =
                            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"$workflowTitle"}]}}""",
                    )
                val rows =
                    if ((url.queryParameter("sinceSeqId")?.toLong() ?: 0L) == 0L)
                        "$launch,${historyEventWire(type = "run.completed", payload = "null")}"
                    else ""
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":false}""",
                )
            }
        }
        val beforeCommand = app.fixture.commandResponse
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/relations/children" ->
                    jsonResponse("""{"items":[]}""")
                "/api/chat-threads/$CHAT_PERSONAL/relations/communications" ->
                    if (hideRelated.get()) jsonResponse("""{"items":[]}""")
                    else
                        jsonResponse(
                            """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"$relatedTitle","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}""",
                        )
                else -> beforeCommand(request)
            }
        }
    }

    private fun awaitAutomationAndRelatedResources() {
        val catalog = chatCatalog
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val state = catalog.value
                state.workflows.confirmedIds == setOf(WORKFLOW_RELEASE) &&
                    !state.workflows.checking &&
                    state.relatedChats.confirmed?.communicating != null &&
                    !state.relatedChats.checking &&
                    state.reading == null
            }
        }
    }

    private fun seedWorkflowResource(workflowTitle: String) {
        runBlocking {
            val store = ready.chats.cache
            val checkpoint =
                ConversationHistorySync(app.fixture.service).synchronize(CHAT_PERSONAL, null)
            val now = System.currentTimeMillis()
            store.saveHistory(checkpoint, now)
            store.saveWorkflowResources(
                CHAT_PERSONAL,
                ConfirmedWorkflowResources(
                    listOf(WorkflowResource(WORKFLOW_RELEASE, workflowTitle)),
                    now,
                ),
            )
        }
    }

    private fun awaitListAndNames() {
        awaitText("Personal chat")
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                val state =
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready
                        ?.chats
                        ?.uiState
                        ?.value ?: return@runOnIdle false
                state.confirmedAt != null &&
                    state.projectsPhase != ChatReadPhase.Loading &&
                    state.indicatorsPhase != ChatReadPhase.Loading
            }
        }
    }

    private fun advanceUndoTimeBy(millis: Long) {
        compose.runOnIdle { ShadowSystemClock.advanceBy(Duration.ofMillis(millis)) }
        compose.mainClock.advanceTimeBy(millis)
    }

    private fun withHardwareKeyboard(run: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            run()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
