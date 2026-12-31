package ai.okou.android

import ai.okou.android.CatalogStart.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import ai.okou.android.designsystem.foundations.*
import android.os.*
import android.view.*
import android.webkit.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.core.view.children
import java.io.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlin.math.*
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.*
import org.robolectric.annotation.*

private fun ArtifactCatalogRootTestFixture.awaitRelatedChatsConfirmed(
    description: String = "confirmed related chats",
    extra: () -> Boolean = { true },
) {
    val chatResources = chatCatalog
    waitMainIdle(description) {
        val related = chatResources.value.relatedChats.confirmed
        extra() && related?.created != null && related.communicating != null
    }
}

private fun ArtifactCatalogRootTestFixture.assertPredictiveBackCancelThenCommit(
    sliding: SemanticsNodeInteraction,
    duringFirst: () -> Unit = {},
    afterCancel: () -> Unit = {},
    beforeCommit: () -> Unit = {},
) {
    PredictiveBackGesture(compose).apply {
        assertSlides(sliding)
        duringFirst()
        cancel()
        sliding.assertIsDisplayed()
        afterCancel()
        assertSlides(sliding)
        beforeCommit()
        commit()
    }
}

internal class ArtifactCatalogAccessRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun chatResourcesClosesAnOpenPreviewWhenConversationAccessIsLost() {
        val fixture = installAndOpen(RESOURCES, clickItem = { it.summary.title })
        awaitText(fixture.summary.title)
        desc("Back to chat resources").assertIsDisplayed()
        app.fixture.historyDetail = { httpStatusResponse(403) }
        compose.runOnIdle { ready.history.invalidateDetail(CHAT_PERSONAL) }
        val unavailable = "This conversation was deleted or is unavailable."
        awaitText(unavailable)
        assertInitialReadFeedback(unavailable)
        assertMissing(text(fixture.summary.title), desc("Back to chat resources"))
        desc("Back").assertIsDisplayed()
    }

    @Test
    fun chatResourcesRechecksAnOpenCatalogAfterRealtimeResync() {
        val fixture = installAndOpen(RESOURCES, awaitItem = { it.summary.title })
        fixture.removedCatalogIds = fixture.allItems.map { it.id }.toSet()
        realtime.invalidate()
        awaitText("No chat resources yet")
        assertDisplayedWithout(tag("content-empty-illustration"), text(fixture.summary.title))
    }

    private fun assertInitialReadFeedback(text: String) {
        val feedback = text(text).assertIsDisplayed().assert(politeLiveRegion)
        val label = feedback.bounds()
        val area = tag("artifact_read_error_area").bounds()
        assertEquals(16.dp, label.left - area.left)
        assertEquals(16.dp, area.right - label.right)
        assertEquals(24.dp, label.top - area.top)
        feedback.assertCatalogTypography(15.sp)
    }

    private fun installRelatedChats(
        fixture: ArtifactApiFixture,
        communicationStatus: AtomicInteger = AtomicInteger(200),
    ) {
        fixture.install()
        installSecondChat(fixture.sourceTitle, "Handoff conversation")
        interceptChatRelations(
            children = {
                """{"items":[{"id":"$CHAT_PERSONAL","threadId":"$CHAT_IN_PROJECT","title":"Original title","status":"idle","sourceRunId":"$CHAT_PERSONAL","createdAt":"2026-01-01T00:00:00Z"}]}"""
                    .toJsonResponse()
            },
        ) {
            if (communicationStatus.get() != 200) httpStatusResponse(communicationStatus.get())
            else
                """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Handoff conversation","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}"""
                    .toJsonResponse()
        }
    }

    @Test
    fun forwardingOriginFollowsWorkspaceTitleAndVisibilityWithoutPeerRows() {
        val fixture = installFixture { showOnlyFiles() }
        installSecondChat(fixture.sourceTitle, "")
        interceptChatRelations()
        val events = app.fixture.rowEventTail()
        val origin =
            """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$HISTORY_RUN","titleSnapshot":"Old title"}"""
        app.fixture.setChatHistory(
            promptPayloadWire(HISTORY_RUN, 1, promptPartsPayload(origin)),
            completedEventWire(),
        )
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText(fixture.summary.title)
        awaitMatch(hasText("Origin") and hasText("New chat")).assertIsDisplayed()

        events += 24L to ChatReplayFixture.event(24, "archived", CHAT_IN_PROJECT)
        events += 25L to ChatReplayFixture.event(25, "renamed", CHAT_IN_PROJECT, "Renamed source")
        onIdle { ready.chats.refresh() }
        awaitMatch(hasText("Origin") and hasText("Renamed source")).assertIsDisplayed()

        events +=
            26L to
                ChatReplayFixture.event(
                    26,
                    "sort_touched",
                    CHAT_IN_PROJECT,
                    extra = ""","hidden":true""",
                )
        onIdle { ready.chats.refresh() }
        waitTextGone("Renamed source")
        assertMissing("Origin")
        assertDisplayed(fixture.summary.title)
    }

    @Test
    @KeyboardInput
    fun relatedChatsDeduplicateAndReturnToTheResourcesList() {
        val fixture = ArtifactApiFixture(app.fixture)
        val communicationStatus = AtomicInteger(200)
        installRelatedChats(fixture, communicationStatus)
        app.responseGate.countDown()
        openChatResources(fixture.sourceTitle)
        awaitText("Handoff conversation")
        assertMissing("Original title")
        text("Handoff conversation").assertHeightIsAtLeast(56.dp).focusAndPress(Key.Enter)
        tag("chat_artifact_resources").assertDoesNotExist()
        val chat = tag("conversation").assertIsDisplayed()
        val underlay = unmergedTag("chat_artifact_resources")
        assertPredictiveBackCancelThenCommit(
            chat,
            duringFirst = {
                underlay.assertExists()
                tag("chat_artifact_resources").assertDoesNotExist()
            },
            afterCancel = { underlay.assertDoesNotExist() },
            beforeCommit = { underlay.assertExists() },
        )
        awaitText("Related chats")
        awaitMatch(hasText("Handoff conversation") and isFocused()).assertIsDisplayed()
        communicationStatus.set(400)
        realtime.invalidate()
        val failure = "Couldn’t load related chats"
        awaitText(failure)
        node(hasText(failure) and inTag("artifact_refresh_feedback")).assertIsDisplayed()
        assertDisplayed("Handoff conversation")
        communicationStatus.set(403)
        realtime.invalidate()
        waitTextGone("Handoff conversation")
        awaitText("Related chats are no longer available")
        assertMissing("Handoff conversation")
    }

    @Test
    @Config(application = ArtifactWorkflowResourcesApplication::class)
    fun workflowResourcesRecheckAfterResyncDuringAnOlderRead() {
        val workflowVisible = AtomicBoolean(true)
        val workflowReads = AtomicInteger()
        val releaseFirstRead = CountDownLatch(1)
        val forbidden = """{"error":{"code":"FORBIDDEN","message":"Workflows unavailable"}}"""
        val (artifacts, workflows) =
            setupWorkflowResources("Weekly release workflow", "Weekly release workflow") { req, resp
                ->
                if (req.requestUrl?.encodedPath == "/api/workflows") {
                    val res =
                        if (workflowVisible.get()) resp(req) else forbidden.toJsonResponse(403)
                    if (workflowReads.incrementAndGet() == 1) releaseFirstRead.await()
                    res
                } else resp(req)
            }
        releaseLatches(releaseFirstRead) {
            openChatResources(artifacts.sourceTitle)
            awaitSyncing { workflowReads.get() == 1 }
            awaitText(artifacts.summary.title)
            tag("chat_resources_list").performScrollToNode(hasText(workflows.releaseTitle))
            text(workflows.releaseTitle).assertIsDisplayed()
            val artifactReads = artifacts.syncReads.get()
            workflowVisible.set(false)
            realtime.invalidate()
            compose.waitUntil(10_000) {
                hasAny(hasTestTag("chat_resources_list")) &&
                    artifacts.syncReads.get() > artifactReads
            }
            assertEquals(1, workflowReads.get())
            releaseFirstRead.signalAndAwait { waitTextGone(workflows.releaseTitle) }
            assertEquals(2, workflowReads.get())
            assertDisplayed("Slack")
        }
    }

    private fun setupWorkflowResources(
        releaseTitle: String,
        seedTitle: String? = null,
        interceptRelations: Boolean = false,
        communications: () -> MockResponse = { EMPTY_ITEMS_JSON.toJsonResponse() },
        onCommand: (RecordedRequest, (RecordedRequest) -> MockResponse?) -> MockResponse?,
    ): Pair<ArtifactApiFixture, WorkflowApiFixture> {
        val artifacts = installFixture()
        val workflows =
            WorkflowApiFixture(chats = app.fixture).apply { this.releaseTitle = releaseTitle }
        interceptCommands(onCommand)
        if (interceptRelations) interceptChatRelations(communications = communications)
        installAutomationHistory()
        app.responseGate.countDown()
        if (seedTitle != null) {
            awaitText(artifacts.sourceTitle)
            seedAutomationResources(seedTitle)
        }
        return artifacts to workflows
    }

    private fun awaitSyncing(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            hasAny(hasContentDescription("Syncing chat resources")) && condition()
        }

    private fun seedAutomationResources(workflowTitle: String) = runBlocking {
        val store = workspaceCache
        val checkpoint =
            ConversationHistorySync(app.fixture.service.conversation)
                .synchronize(CHAT_PERSONAL, null)
        val now = System.currentTimeMillis()
        store.saveHistory(checkpoint, now)
        val items = listOf(WorkflowResource(WORKFLOW_RELEASE, workflowTitle))
        val resources = ConfirmedWorkflowResources(items, now - 11 * 60_000)
        ChatArtifactCache(store).saveWorkflowResources(resources)
    }

    private fun installAutomationHistory() {
        val before = app.fixture.historyRows
        app.fixture.historyCatchUp = { emptyCatchUpResponse() }
        val payload =
            """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowId":"$WORKFLOW_RELEASE","workflowName":"Historical workflow title"},{"type":"source","kind":"slack"}]}}"""
        val launch = historyEventWire(HISTORY_RUN, 1, type = "input.automation", payload = payload)
        val completed = completedEventWire()
        app.fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) before(request)
            else {
                val rows =
                    if ((url.queryParameter("sinceSeqId")?.toLong() ?: 0L) == 0L)
                        "$launch,$completed"
                    else ""
                historyRowsResponse(rows)
            }
        }
    }
}
