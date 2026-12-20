package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
import ai.okou.android.waitThroughRetries
import android.content.ClipboardManager
import android.graphics.drawable.AnimatedVectorDrawable
import android.os.Looper
import android.view.ViewGroup
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class ConversationRouteTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val owners = ViewModelStore()
    private val fixture = ChatListApiFixture()
    private var cache: ChatCacheStore? = null
    private var ownerJob: Job? = null

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun failureUpgradeKeepsItsGapBelowAnExistingReply() {
        val rows =
            listOf(
                RecoveryApiFixture.input(),
                seqEvent(2, payload = replyPayload("Part of the report")),
                seqEvent(
                    3,
                    type = "output.error",
                    payload = """{"error":"Agent execution timed out after 120 seconds"}""",
                ),
            )
        fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        val model = openRoute(CHAT_PERSONAL, timeoutMs = 5_000)
        waitOne(hasTestTag("conversation_failure_card"), 5_000)
        val card = tag("conversation_failure_card")
        val body = tag("message_${scrollEventId(2)}")
        val activity = text(str(R.string.conversation_replying)).assertIsDisplayed()
        val legacyBounds = card.bounds()
        assertEquals(8.dp, legacyBounds.top - body.bounds().bottom)
        assertTrue(activity.bounds().top >= legacyBounds.bottom)
        text("Time limit reached").assertIsDisplayed()

        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            rows + RecoveryApiFixture.failure("provider_request_timeout", seq = 4),
        )
        onIdle { model.history.invalidate(CHAT_PERSONAL) }
        waitOne(hasText("The model response timed out"), 5_000)
        text("Time limit reached").assertDoesNotExist()
        activity.assertDoesNotExist()
        val confirmedBounds = card.bounds()
        assertEquals(8.dp, confirmedBounds.top - body.bounds().bottom)
        assertEquals(legacyBounds.top, confirmedBounds.top)
        tag("conversation_reply_header").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun canonicalHistoryShowsAuthoredJsonAndReferenceTitlesWithoutInternalPayloads() {
        val authored = """{"color":"blue"}"""
        val referenceTitle = "Launch decision"
        val file = "checklist.pdf"
        val mcpPrompt = "Please check the release date."
        val clientName = "Fixture MCP client"
        val reply = """{"status":"ready"}"""
        fun row(seq: Int, type: String = "output.message", payload: String) =
            seq to seqEvent(seq, type = type, payload = payload)
        val rows =
            listOf(
                row(
                    17,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[""" +
                        """{"type":"text","text":${JsonPrimitive(authored)}},""" +
                        """{"type":"model","selectedModel":"fixture-internal-model"},""" +
                        """{"type":"additional_info","text":"internal context only"},""" +
                        """{"type":"source","kind":"slack"},""" +
                        """{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":${JsonPrimitive(referenceTitle)}},""" +
                        """{"type":"file","fileId":"internal-file-id","filenameSnapshot":${JsonPrimitive(file)},"contentType":"application/pdf"},""" +
                        """{"type":"future","opaqueKey":8}]}}""",
                ),
                row(
                    19,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[""" +
                        """{"type":"text","text":${JsonPrimitive(mcpPrompt)}},""" +
                        """{"type":"source","kind":"mcp","clientId":"fixture-client-id","clientName":${JsonPrimitive(clientName)}}]}}""",
                ),
                row(23, payload = replyPayload(reply)),
                row(31, "usage.recorded", """{"usage":{"inputTokens":9}}"""),
                row(37, "run.completed", "null"),
            )
        fixture.historyRows = { req ->
            val after = sinceSeq(req)
            rowsJson(rows.filter { it.first > after }.joinToString(",") { it.second }, 37)
        }
        val model = openRoute(CHAT_PERSONAL)
        assertTrue(
            scrollEventId(31) in model.history.uiState.value.transcript?.persistedIds.orEmpty(),
        )
        val shown =
            listOf(
                reply,
                "$authored$referenceTitle",
                file,
                mcpPrompt,
                str(R.string.history_unsupported),
            )
        shown.forEach { text(it).assertIsDisplayed() }
        compose
            .onNode(hasText(clientName) or hasText(str(R.string.history_reference)))
            .assertDoesNotExist()
        val hidden =
            listOf(
                "fixture-internal-model",
                "internal context only",
                "internal-file-id",
                "opaqueKey",
                "inputTokens",
            )
        hidden.forEach { text(it, substring = true).assertDoesNotExist() }
        tag("message_${scrollEventId(31)}").assertDoesNotExist()
    }

    @Test
    fun bottomCopyActionCopiesTheCurrentReplyAfterAStreamUpdate() {
        fun reply(text: String, id: String = "output") =
            HistoryMessage(
                id,
                null,
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, text)),
            )
        val displayed = mutableStateOf(reply("First chunk"))
        val nextReply = mutableStateOf<HistoryMessage?>(null)
        compose.setContent {
            OkouTheme {
                val message =
                    conversationTurns(listOfNotNull(displayed.value, nextReply.value), emptySet())
                        .messages
                        .single()
                Column(Modifier.padding(horizontal = 16.dp)) {
                    ConversationMessageRow(message)
                    ConversationReplyActions(
                        actions =
                            ResolvedTurnActions(copyReply = message.turnActions?.reply?.message),
                    )
                }
            }
        }
        val row = tag("conversation_reply_header").bounds()
        val avatar = tag("conversation_reply_avatar").bounds()
        val copy = compose.onNode(desc(R.string.conversation_copy_reply) and hasClickAction())
        copy.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        assertEquals(48.dp, row.bottom - row.top)
        assertEquals(32.dp, avatar.right - avatar.left)
        assertEquals(32.dp, avatar.bottom - avatar.top)
        assertEquals(8.dp, text(str(UiR.string.app_name)).bounds().left - avatar.right)
        val rendered = "First chunk and the release notes (https://example.org/releases)."
        onIdle {
            displayed.value =
                reply("First chunk and the [release notes](https://example.org/releases).")
        }
        waitOne(hasText(rendered), 5_000)
        text(rendered).assertIsDisplayed()
        assertEquals(avatar, tag("conversation_reply_avatar").bounds())
        // A following reply can receive whitespace before its usable body arrives.
        onIdle { nextReply.value = reply(" ", id = "next-output") }
        copy.assertIsDisplayed().performTouchInput { click() }
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.waitUntil(5_000) { clipboard.primaryClip != null }
        assertEquals(rendered, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @After
    fun close() {
        try {
            onIdle { owners.clear() }
            waitOnIdle { ownerJob?.isCompleted != false }
        } finally {
            try {
                runBlocking { cache?.close() }
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun visibleVisitsTrackSelectionLifecycleAndReadRecovery() {
        val originalRows =
            listOf(
                seqEvent(23, CHAT_IN_PROJECT),
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_IN_PROJECT, "run.completed", "null"),
                seqEvent(38, CHAT_IN_PROJECT, "usage.recorded", "null"),
            )
        fixture.setHistoryEvents(CHAT_IN_PROJECT, originalRows)
        val readBoundaries = CopyOnWriteArrayList<String?>()
        fixture.beforeHistoryResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments.last() == "mark-read")
                readBoundaries += url.queryParameter("throughEventId")
        }
        val visible = mutableStateOf(true)
        val model = createListModel()
        val h = model.history
        fun setVisible(shown: Boolean) {
            onIdle { visible.value = shown }
            if (!shown) compose.waitForIdle()
        }
        fun awaitReads(count: Int, confirmed: Boolean = false) {
            waitOnIdle {
                fixture.readRequests.get() >= count &&
                    (!confirmed || h.uiState.value.confirmation != null)
            }
            assertEquals(count, fixture.readRequests.get())
        }
        setRouteContent(model) {
            ConversationRoute(h, CHAT_IN_PROJECT, it, visible = visible.value)
        }
        compose.mainClock.advanceTimeBy(300)
        compose.onNode(desc(R.string.history_loading)).assertDoesNotExist()
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        awaitReadAcknowledgment(model, 1)
        text("Native history", substring = true).assertIsDisplayed()
        fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            originalRows + seqEvent(39, CHAT_IN_PROJECT, "usage.recorded", "null"),
        )
        onIdle { h.refresh() }
        waitOnIdle { h.uiState.value.confirmation?.cursor?.seqId == 39L }
        compose.waitForIdle()
        assertEquals(1, fixture.readRequests.get())
        onIdle {
            val threads = model.uiState.value.threads
            h.open(threads.single { it.id == CHAT_PERSONAL })
            h.open(threads.single { it.id == CHAT_IN_PROJECT })
        }
        waitHistoryPhase(model, HistoryPhase.Ready)
        text("Native history", substring = true).assertExists()
        awaitReads(2)
        setVisible(false)
        onIdle { h.refresh() }
        waitHistoryPhase(model, HistoryPhase.Ready)
        compose.waitForIdle()
        assertEquals(2, fixture.readRequests.get())
        setVisible(true)
        awaitReads(3, confirmed = true)
        val beforeBackground = checkNotNull(h.uiState.value.confirmation).revision
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.runOnUiThread { h.refresh() }
        compose.waitUntil("history refresh while stopped", 10_000) {
            // The stopped activity has no resumed Compose root, but refresh posts to main.
            shadowOf(Looper.getMainLooper()).idle()
            (h.uiState.value.confirmation?.revision ?: 0) > beforeBackground
        }
        assertEquals(3, fixture.readRequests.get())
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        awaitReads(4, confirmed = true)
        tag("conversation").performScrollToIndex(0)
        setVisible(false)
        val successfulRead = fixture.historyMarkRead
        fixture.historyMarkRead = { MockResponse().setResponseCode(503) }
        setVisible(true)
        waitOnIdle {
            h.readSessionFor(CHAT_IN_PROJECT)?.readState?.value == HistoryReadState.Failed
        }
        text(str(UiR.string.okou_retry)).assertDoesNotExist()
        text("Native history", substring = true).assertExists()
        assertEquals(5, fixture.readRequests.get())
        fixture.historyMarkRead = successfulRead
        onIdle { h.invalidate() }
        awaitReads(6)
        assertEquals(List(6) { HISTORY_LAST_EVENT }, readBoundaries)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun touchReturnFromAnArtifactConsumesTheRequestAfterANewReply() {
        val artifact = "/artifacts/aaaaaaaaaa.md"
        val replies =
            listOf(
                seqEvent(1, payload = replyPayload("[Release checklist]($artifact)")),
                seqEvent(2, payload = replyPayload("The rollout is now scheduled.")),
            )
        val available = AtomicInteger(1)
        fixture.historyRows = { req ->
            val last = available.get()
            rowsJson(replies.subList(sinceSeq(req).toInt(), last).joinToString(","), last)
        }
        val model = createListModel()
        var opened: Pair<String, String>? = null
        val restoreKey = mutableStateOf<String?>(null)
        setRouteContent(model) {
            ConversationRoute(
                model.history,
                CHAT_PERSONAL,
                it,
                artifactActions =
                    ChatArtifactActions(
                        open = { link, key -> opened = link to key },
                        restoreKey = restoreKey.value,
                        restored = { restoreKey.value = null },
                    ),
            )
        }
        openThread(model, CHAT_PERSONAL, waitReady = true, timeoutMs = 5_000)
        val card = hasText("Release checklist") and hasClickAction()
        waitOne(card, 5_000)
        compose.onNode(card).performClick()
        val source = onIdle { checkNotNull(opened) }
        assertEquals(artifact, source.first)

        onIdle {
            available.set(2)
            model.history.refresh()
        }
        waitOne(hasText("The rollout is now scheduled."), 5_000)
        waitOne(card, 5_000)
        onIdle { restoreKey.value = source.second }
        compose.onNode(card).assertIsDisplayed().assertIsNotFocused()
        onIdle { assertTrue(restoreKey.value == null) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleHistoryUsesRecoveryFeedbackUntilTheBarIsVisible() {
        var now = System.currentTimeMillis()
        val model = createListModel { now }
        val recovering = mutableStateOf(true)
        val controls = provideModel {
            RunControlsModel(
                fixture.service,
                RunControlOwners(),
                fixture.identity,
                model.history,
                { true },
                {},
            )
        }
        setRouteContent(model) { list ->
            val state by model.history.uiState.collectAsStateWithLifecycle()
            val output by model.history.output.state.collectAsStateWithLifecycle()
            val recoveryControls =
                if (!recovering.value) null
                else
                    ConversationRunControls(
                        controls,
                        CHAT_IN_PROJECT,
                        RunControlsState(),
                        state,
                        null,
                        emptyList(),
                        conversationContent(
                            state.transcript,
                            output,
                            CHAT_IN_PROJECT,
                            emptyList(),
                            emptySet(),
                        ),
                        recoveryInProgress = true,
                        output = output,
                    )
            ConversationRoute(model.history, CHAT_IN_PROJECT, list, controls = recoveryControls)
        }
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        val reply = tag("message_output").assertIsDisplayed()
        val bounds = reply.bounds()
        val progress = desc(R.string.history_syncing)
        withGatedHistoryRows({
            now += 600_001
            model.history.refresh()
        }) {
            compose.onNode(progress).assertDoesNotExist()
            onIdle { recovering.value = false }
            compose.onNode(progress).assertIsDisplayed()
            val bar = tag("history_sync_progress").bounds()
            val viewport = tag("conversation").bounds()
            assertEquals(viewport.top, bar.top)
            assertEquals(viewport.left, bar.left)
            assertEquals(viewport.right, bar.right)
            assertEquals(4.dp, bar.bottom - bar.top)
            assertEquals(bounds, reply.bounds())
            onIdle { recovering.value = true }
            compose.onNode(progress).assertIsDisplayed()
        }
        waitNone(progress)
        assertEquals(bounds, reply.bounds())
    }

    @Test
    fun staleHistoryShowsProgressWhenThereAreNoVisibleMessages() {
        val usage = seqEvent(1, CHAT_IN_PROJECT, "usage.recorded", "null")
        fixture.historyRows = { req -> rowsJson(if (sinceSeq(req) == 1L) "" else usage, 1) }
        var now = System.currentTimeMillis()
        val model = openRoute(CHAT_IN_PROJECT, wallMillis = { now })
        val emptyHistory = str(R.string.history_empty)
        waitOne(hasText(emptyHistory))
        val art = tag("content-empty-illustration").assertIsDisplayed()
        val progress = desc(R.string.history_syncing)
        withGatedHistoryRows({
            now += 600_001
            model.history.refresh()
        }) {
            compose.onNode(progress).assertIsDisplayed()
            text(emptyHistory).assertIsDisplayed()
            art.assertIsDisplayed()
        }
        waitNone(progress)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleSyncLetsTheRunningStatusProvideFeedbackWithoutMovingIt() {
        var now = System.currentTimeMillis()
        val model = openScrollHistory(wallMillis = { now })
        val (status, statusBounds) =
            verifyStaleSyncHiddenByStatus(
                model,
                R.string.conversation_processing,
                { now += 600_001 },
            )
        waitOnIdle(5_000, "the stale refresh is confirmed") {
            model.history.uiState.value.phase == HistoryPhase.Ready
        }
        assertEquals(statusBounds, status.assertIsDisplayed().bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleSyncLetsTheQueuedTaskStatusProvideFeedback() {
        val queued =
            seqEvent(
                40,
                CHAT_IN_PROJECT,
                "input.prompt",
                textPromptPayload("Please check the launch notes"),
                run = null,
            )
        fixture.historyRows = { req -> rowsJson(if (sinceSeq(req) < 40) queued else "", 40) }
        var now = System.currentTimeMillis()
        val model = openRoute(CHAT_IN_PROJECT, wallMillis = { now })
        verifyStaleSyncHiddenByStatus(
            model,
            R.string.conversation_run_queued,
            { now += 600_001 },
            true,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun queueScrollsThroughAutomationsInServerOrderWithoutMovingTheTranscript() {
        fun automation(seq: Int, name: String, brief: String? = null) =
            seqEvent(
                seq,
                CHAT_IN_PROJECT,
                "input.automation",
                """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"$name"${brief?.let { ""","automationBrief":"$it"""" }.orEmpty()}}]}}""",
                run = null,
            )
        val events =
            listOf(
                seqEvent(39, CHAT_IN_PROJECT, payload = replyPayload("Keep reading this reply")),
                seqEvent(
                    40,
                    CHAT_IN_PROJECT,
                    "input.prompt",
                    textPromptPayload("First waiting message"),
                    run = null,
                ),
                automation(41, "Morning brief", "Every day at 9:00 AM"),
            ) + (42..45).map { automation(it, "Waiting automation $it") }
        fixture.historyRows = { req ->
            val drop = (sinceSeq(req).toInt() - 38).coerceIn(0, events.size)
            rowsJson(events.drop(drop).joinToString(","), 45)
        }
        val model = createListModel()
        val queueOpen = mutableStateOf(false)
        setRouteContent(model) {
            ConversationRoute(
                model.history,
                CHAT_IN_PROJECT,
                it,
                queueOpen = queueOpen.value,
                dismissQueue = { queueOpen.value = false },
            )
        }
        openThread(model, CHAT_IN_PROJECT)
        waitOne(hasText("Keep reading this reply"))
        val reply = text("Keep reading this reply").assertIsDisplayed()
        text("First waiting message").assertIsDisplayed()
        val beforeScroll = reply.bounds()
        onIdle { queueOpen.value = true }
        waitOne(hasTestTag("conversation_queue"))
        val queue = tag("conversation_queue").assertIsDisplayed()
        text("Queue (5)").assertIsDisplayed()
        text("Morning brief").assertIsDisplayed()
        compose
            .onNode(
                hasText(str(R.string.conversation_queue_automation)) and
                    hasAnyAncestor(hasTestTag("message_${scrollEventId(41)}")),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
        compose.onNode(desc("Skip this automation, Morning brief")).assertIsDisplayed()
        queue.performScrollToIndex(3)
        text("Waiting automation 44").assertIsDisplayed()
        onIdle { queueOpen.value = false }
        assertEquals(beforeScroll, reply.assertIsDisplayed().bounds())
        text("First waiting message").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun conversationKeepsOneSkeletonAcrossTheFirstReadAndVisitRetry() {
        val visible = mutableStateOf(false)
        val mounted = mutableStateOf(false)
        val model = createListModel()
        val historyRows = fixture.historyRows
        fixture.historyRows = { MockResponse().setResponseCode(503) }
        fixture.historyCatchUp = { MockResponse().setResponseCode(503) }
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            if (mounted.value)
                OkouTheme {
                    ConversationRoute(model.history, CHAT_IN_PROJECT, list, visible = visible.value)
                }
        }
        openThread(model, CHAT_IN_PROJECT)
        val retryLabel = str(UiR.string.okou_retry)
        val skeleton = desc(R.string.history_loading)
        waitHistoryPhase(model, HistoryPhase.Failed, 5_000)
        withManualClock {
            onIdle {
                org.robolectric.shadows.ShadowSystemClock.advanceBy(
                    java.time.Duration.ofMillis(250),
                )
                assertTrue(
                    checkNotNull(model.history.uiState.value.readRound)
                        .elapsedNow()
                        .inWholeMilliseconds >= 250,
                )
                mounted.value = true
            }
            compose.mainClock.advanceTimeUntil(128) { hasNode(skeleton) }
            compose.onNode(skeleton).assertIsDisplayed()
        }
        val bounds = compose.onNode(skeleton).assertIsDisplayed().bounds()
        text(retryLabel).assertDoesNotExist()
        onIdle { visible.value = true }
        waitOnIdle(5_000) { model.history.uiState.value.consecutiveReadFailures > 0 }
        assertEquals(bounds, compose.onNode(skeleton).assertIsDisplayed().bounds())
        text(retryLabel).assertDoesNotExist()
        withManualClock {
            fixture.historyRows = historyRows
            compose.waitThroughRetries {
                onIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
            }
            val message = hasText("Hello history")
            compose.mainClock.advanceTimeUntil(1_000) {
                if (hasNode(message)) true
                else {
                    compose.onNode(skeleton).assertIsDisplayed()
                    false
                }
            }
            compose.onNode(message).assertIsDisplayed()
        }
        compose.onNode(skeleton).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp-notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun firstReplyPreservesAnOlderAnchorAndDefersReadUntilJumpingToLatest() {
        val received = AtomicInteger(12)
        val feedback = SnackbarHostState()
        val model = openScrollHistory(received, feedback = feedback)
        val readCount = fixture.readRequests.get()
        val conversation = tag("conversation")
        conversation.performScrollToIndex(7)
        val jump = tag("conversation_jump")
        val anchor = tag("message_${scrollEventId(6)}").assertIsDisplayed()
        val bounds = anchor.bounds()
        onIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(
                    "Could not stop the task",
                    duration = SnackbarDuration.Indefinite,
                )
            }
        }
        text("Could not stop the task").assertIsDisplayed()
        assertEquals(bounds, anchor.bounds())
        receiveFirstReply(model, received)
        val surface = resolvePalette(OkouColorPalette.DEFAULT, dark = false).surfaceContainerLow
        fun assertJumpSurface() {
            val pixels = jump.assertIsDisplayed().captureToImage().toPixelMap()
            assertEquals(surface, pixels[pixels.width / 2, pixels.height / 6])
        }
        assertJumpSurface()
        assertEquals(bounds, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
        val fade = tag("conversation_reading_fade").assertIsDisplayed().bounds()
        assertEquals(24f, (fade.bottom - fade.top).value, 1f)
        assertEquals(
            8f,
            (tag("conversation_feedback").bounds().top - jump.bounds().bottom).value,
            1f,
        )
        jump.performClick()
        text("The first reply").assertIsDisplayed()
        conversation.assertIsNotFocused()
        tag("conversation_reading_fade").assertDoesNotExist()
        awaitReadAcknowledgment(model, readCount + 1)
        jump.assertDoesNotExist()

        conversation.performScrollToIndex(7)
        jump.assertContentDescriptionEquals(str(R.string.conversation_jump_latest))
        assertJumpSurface()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun newReplyKeepsTheCurrentMessageAfterASmallScrollAwayFromTheEnd() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        val readCount = fixture.readRequests.get()
        val anchor = tag("message_${scrollEventId(12)}").assertIsDisplayed()
        val atEnd = anchor.bounds()
        val density = compose.activity.resources.displayMetrics.density
        tag("conversation").performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(0f, 8f * density))
        }
        val reading = anchor.bounds()
        assertEquals(8.dp.value, (reading.bottom - atEnd.bottom).value, 1f)
        receiveFirstReply(model, received)
        assertEquals(reading, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun anIncomingReplyFollowsTheEndWithoutAJumpAction() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        val readCount = fixture.readRequests.get()
        received.incrementAndGet()
        onIdle { model.history.refresh() }
        waitOne(hasText("The first reply"))
        text("The first reply").assertIsDisplayed()
        tag("conversation_jump").assertDoesNotExist()
        awaitReadAcknowledgment(model, readCount + 1)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun reopeningAnOlderPositionOnlyShowsNewReplyForUnreadContent() {
        val showConversation = mutableStateOf(true)
        val unread = AtomicBoolean(false)
        val received = AtomicInteger(12)
        val model =
            openScrollHistory(
                received,
                showConversation,
                indicators = {
                    if (unread.get())
                        jsonResponse(
                            """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                        )
                    else jsonResponse("""{"threads":{},"unreadAt":{}}""")
                },
            )
        val readCountBeforeReply = fixture.readRequests.get()
        received.incrementAndGet()
        onIdle { model.history.refresh() }
        waitOne(hasText("The first reply"))
        text("The first reply").assertIsDisplayed()
        awaitReadAcknowledgment(model, readCountBeforeReply + 1)

        val jump = hasTestTag("conversation_jump")
        val newReply = jump and desc(R.string.conversation_new_reply)
        tag("conversation").performScrollToIndex(7)
        waitOne(jump)
        val anchorTag = "message_${scrollEventId(6)}"
        val anchor = tag(anchorTag).assertIsDisplayed()
        val bounds = anchor.bounds()
        waitOnIdle(5_000, "the older anchor is recorded") {
            runBlocking { model.history.restoreReadingAnchor(CHAT_IN_PROJECT) } != null
        }
        fun hideConversation() {
            onIdle { showConversation.value = false }
            waitNone(hasTestTag("conversation"))
        }
        hideConversation()
        withManualClock {
            onIdle { showConversation.value = true }
            compose.mainClock.advanceTimeUntil(1_000) {
                text("The first reply").assertIsNotDisplayed()
                hasNode(hasTestTag(anchorTag))
            }
        }
        waitOne(jump)
        assertEquals(bounds, anchor.bounds())
        compose.onNode(newReply).assertDoesNotExist()
        assertEquals(readCountBeforeReply + 1, fixture.readRequests.get())

        hideConversation()
        // The first reopen can restore the anchor while its history refresh is still running.
        waitOnIdle {
            model.uiState.value.indicatorsPhase != ChatReadPhase.Loading &&
                model.history.uiState.value.confirmation?.cursor?.seqId == 13L
        }
        received.incrementAndGet()
        unread.set(true)
        onIdle { model.refreshIndicators() }
        waitOnIdle { model.uiState.value.isUnread(CHAT_IN_PROJECT) }
        onIdle { showConversation.value = true }
        waitOne(newReply)
        waitOnIdle { model.history.uiState.value.confirmation?.cursor?.seqId == 14L }
        assertEquals(bounds, anchor.bounds())
        assertEquals(readCountBeforeReply + 1, fixture.readRequests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun firstReplyPreservesTheMessageUnderAnActiveDrag() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        fun animatedAvatarCount() = onIdle {
            (compose.activity.window.decorView as ViewGroup)
                .descendants
                .filterIsInstance<ImageView>()
                .count { it.drawable is AnimatedVectorDrawable }
        }
        val readCount = fixture.readRequests.get()
        val conversation = tag("conversation")
        val anchor = tag("message_${scrollEventId(12)}").assertIsDisplayed()
        val latest = anchor.bounds()
        val afterDrag =
            withActiveDrag(conversation) {
                val reading = anchor.bounds()
                assertTrue(reading.bottom > latest.bottom)
                assertEquals(1, animatedAvatarCount())
                receiveFirstReply(model, received)
                assertEquals(reading, anchor.bounds())
                // The retained activity header belongs to the run before the incoming reply.
                assertEquals(0, animatedAvatarCount())
                conversation.performTouchInput { moveBy(Offset(x = 0f, y = 4.dp.toPx())) }
                val moved = anchor.bounds()
                assertEquals(4f, (moved.bottom - reading.bottom).value, 1f)
                moved
            }
        assertEquals(afterDrag, anchor.bounds())
        assertEquals(readCount, fixture.readRequests.get())
        tag("conversation_jump").performClick()
        text("The first reply").assertIsDisplayed()
        awaitReadAcknowledgment(model, readCount + 1)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun losingConversationAccessClearsAnActivelyDraggedTimeline() {
        val model = openScrollHistory()
        val conversation = tag("conversation")
        val working = text(str(R.string.conversation_processing))
        conversation.performScrollToIndex(1)
        withActiveDrag(conversation) {
            working.assertIsDisplayed()
            fixture.historyDetail = { MockResponse().setResponseCode(403) }
            onIdle { model.history.invalidateDetail(CHAT_IN_PROJECT) }
            waitHistoryPhase(model, HistoryPhase.Missing, 5_000)
            text(str(UiR.string.history_missing)).assertIsDisplayed()
            working.assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun confirmedAccessLossRemainsVisibleUntilAnAuthorizedHistoryRead() {
        val model = openScrollHistory()
        val originalRows = fixture.historyRows
        val missing = hasText(str(UiR.string.history_missing))
        val lastMessage = hasText("Prompt number 12")
        fixture.historyRows = { MockResponse().setResponseCode(403) }
        onIdle { model.history.invalidate(CHAT_IN_PROJECT) }
        waitOne(missing, 5_000)

        fixture.historyRows = originalRows
        withGatedHistoryRows(
            trigger = { model.history.invalidate(CHAT_IN_PROJECT) },
            awaitDescription = "the history recheck has reached the server",
        ) {
            compose.onNode(missing).assertIsDisplayed()
            compose.onNode(lastMessage).assertDoesNotExist()
        }
        waitOne(lastMessage, 5_000)
        compose.onNode(missing).assertDoesNotExist()
    }

    private fun str(resId: Int): String = compose.activity.getString(resId)

    private fun tag(name: String) = compose.onNodeWithTag(name)

    private fun text(value: String, substring: Boolean = false) =
        compose.onNodeWithText(value, substring = substring)

    private fun desc(text: String) = hasContentDescription(text)

    private fun desc(resId: Int) = hasContentDescription(str(resId))

    private fun hasNode(matcher: SemanticsMatcher) =
        compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    private fun waitOne(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        compose.waitUntilExactlyOneExists(matcher, timeoutMs)

    private fun waitNone(matcher: SemanticsMatcher, timeoutMs: Long = 5_000) =
        compose.waitUntilDoesNotExist(matcher, timeoutMs)

    private fun waitOnIdle(
        timeoutMs: Long = 10_000,
        description: String? = null,
        condition: () -> Boolean,
    ) {
        val check = { compose.runOnIdle(condition) }
        if (description != null) compose.waitUntil(description, timeoutMs, check)
        else compose.waitUntil(timeoutMs, check)
    }

    private fun scrollEventId(sequence: Int) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

    private fun seqEvent(
        seq: Int,
        thread: String = CHAT_PERSONAL,
        type: String = "output.message",
        payload: String = "{\"content\":\"**Native history** reply\"}",
        run: String? = HISTORY_RUN,
    ) = historyEventWire(scrollEventId(seq), seq.toLong(), thread, type, payload, run)

    private fun replyPayload(content: String) = """{"content":${JsonPrimitive(content)}}"""

    private fun textPromptPayload(content: String) =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(content)}}]}}"""

    private fun sinceSeq(request: RecordedRequest) =
        request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0L

    private fun rowsJson(rows: String, lastSeqId: Int) =
        jsonResponse(
            """{"rows":[$rows],"cursor":{"lastEventId":"${scrollEventId(lastSeqId)}","lastSeqId":$lastSeqId},"hasMore":false}""",
        )

    private inline fun <reified T : ViewModel> provideModel(crossinline create: () -> T): T =
        compose.runOnUiThread {
            ViewModelProvider(owners, viewModelFactory { initializer { create() } })[T::class.java]
        }

    private fun setRouteContent(
        model: ChatListModel,
        content: @Composable (State<ChatListUiState>) -> Unit,
    ) {
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme { content(list) }
        }
    }

    private fun openRoute(
        threadId: String,
        wallMillis: () -> Long = System::currentTimeMillis,
        timeoutMs: Long = 10_000,
    ): ChatListModel =
        createListModel(wallMillis).also { model ->
            setRouteContent(model) { ConversationRoute(model.history, threadId, it) }
            openThread(model, threadId, waitReady = true, timeoutMs = timeoutMs)
        }

    private fun openThread(
        model: ChatListModel,
        threadId: String,
        waitReady: Boolean = false,
        timeoutMs: Long = 10_000,
    ) {
        waitOnIdle(timeoutMs) { model.uiState.value.listPhase == ChatReadPhase.Ready }
        onIdle { model.history.open(model.uiState.value.threads.single { it.id == threadId }) }
        if (waitReady) {
            waitOnIdle(timeoutMs) { model.history.uiState.value.phase != HistoryPhase.Loading }
            assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
        }
    }

    private fun waitHistoryPhase(
        model: ChatListModel,
        phase: HistoryPhase,
        timeoutMs: Long = 10_000,
    ) = waitOnIdle(timeoutMs) { model.history.uiState.value.phase == phase }

    private fun withManualClock(block: () -> Unit) {
        compose.mainClock.autoAdvance = false
        try {
            block()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun <T> withActiveDrag(conversation: SemanticsNodeInteraction, block: () -> T): T {
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        return try {
            block()
        } finally {
            conversation.performTouchInput { cancel() }
        }
    }

    private fun verifyStaleSyncHiddenByStatus(
        model: ChatListModel,
        statusRes: Int,
        advanceClock: () -> Unit,
        interceptBeforeResponse: Boolean = false,
    ) =
        text(str(statusRes)).assertIsDisplayed().let { status ->
            val bounds = status.bounds()
            withGatedHistoryRows(
                {
                    advanceClock()
                    model.history.refresh()
                },
                interceptBeforeResponse = interceptBeforeResponse,
            ) {
                assertTrue(model.history.uiState.value.refreshStartedStale)
                compose.onNode(desc(R.string.history_syncing)).assertDoesNotExist()
                assertEquals(bounds, status.assertIsDisplayed().bounds())
            }
            status to bounds
        }

    private fun withGatedHistoryRows(
        trigger: () -> Unit,
        awaitDescription: String = "history refresh reached server",
        interceptBeforeResponse: Boolean = false,
        block: () -> Unit,
    ) {
        val requested = CountDownLatch(1)
        val allowResponse = CountDownLatch(1)
        if (interceptBeforeResponse) {
            fixture.beforeHistoryResponse = { request ->
                if (request.requestUrl?.pathSegments?.lastOrNull() == "event-rows") {
                    requested.countDown()
                    allowResponse.await()
                }
            }
        } else {
            val previous = fixture.historyRows
            fixture.historyRows = { request ->
                requested.countDown()
                allowResponse.await()
                previous(request)
            }
        }
        try {
            onIdle(trigger)
            waitOnIdle(5_000, awaitDescription) { requested.count == 0L }
            block()
        } finally {
            allowResponse.countDown()
        }
    }

    private fun openScrollHistory(
        received: AtomicInteger = AtomicInteger(12),
        showConversation: State<Boolean>? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        indicators: () -> MockResponse = { jsonResponse("""{"threads":{},"unreadAt":{}}""") },
        feedback: SnackbarHostState? = null,
    ): ChatListModel {
        fixture.indicators = indicators
        fixture.historyRows = { request ->
            val last = received.get()
            val rows =
                ((sinceSeq(request).toInt() + 1)..last).joinToString(",") { seq ->
                    seqEvent(
                        seq,
                        CHAT_IN_PROJECT,
                        if (seq == 1 || seq > 12) "run.completed" else "input.prompt",
                        when (seq) {
                            1 -> "null"
                            13 -> replyPayload("The first reply")
                            14 -> replyPayload("The next reply")
                            else -> textPromptPayload("Prompt number $seq")
                        },
                        "bbbbbbbb-bbbb-4bbb-8bbb-${seq.toString().padStart(12, '0')}",
                    )
                }
            rowsJson(rows, last)
        }
        val model = createListModel(wallMillis)
        setRouteContent(model) { list ->
            if (showConversation?.value != false)
                ConversationRoute(model.history, CHAT_IN_PROJECT, list, feedback = feedback)
        }
        openThread(model, CHAT_IN_PROJECT, waitReady = true)
        text("Prompt number 12").assertIsDisplayed()
        awaitReadAcknowledgment(model, 1)
        return model
    }

    private fun awaitReadAcknowledgment(model: ChatListModel, expectedRequests: Int) {
        var requests = 0
        var readState: HistoryReadState? = null
        try {
            waitOnIdle(10_000, "mark-read request $expectedRequests is acknowledged") {
                // Advancing the Compose clock alone does not drain Robolectric's main looper.
                requests = fixture.readRequests.get()
                readState = model.history.readSessionFor(CHAT_IN_PROJECT)?.readState?.value
                requests >= expectedRequests && readState == HistoryReadState.Confirmed
            }
        } catch (error: ComposeTimeoutException) {
            throw AssertionError(
                "Expected $expectedRequests mark-read requests and a confirmed receipt, " +
                    "observed $requests requests and receipt state $readState.",
                error,
            )
        }
        assertEquals(expectedRequests, requests)
    }

    private fun receiveFirstReply(model: ChatListModel, received: AtomicInteger) {
        received.incrementAndGet()
        onIdle { model.history.invalidateLive(CHAT_IN_PROJECT) }
        waitOne(hasTestTag("conversation_jump") and desc(R.string.conversation_new_reply))
    }

    private fun createListModel(wallMillis: () -> Long = System::currentTimeMillis): ChatListModel =
        provideModel {
            val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
            cache = storage
            ChatListModel(
                fixture.service,
                storage,
                fixture.identity,
                { true },
                {},
                wallMillis = wallMillis,
            )
        }
        .also {
            compose.runOnUiThread {
                ownerJob = it.viewModelScope.coroutineContext[Job]
                it.refresh()
            }
        }

    @Test
    fun anEffectCannotAcknowledgeContentThatArrivedAfterItsComposition() {
        var sequence = 37L
        val markedSequences = mutableListOf<Long>()
        val advanceAfterComposition = AtomicBoolean()
        val service =
            directHistoryService(
                onMarkRead = { _, through ->
                    markedSequences += checkNotNull(through).substringAfterLast('-').toLong()
                    ReadState(CHAT_DATE)
                },
            ) { threadId, cursor ->
                if (cursor.seqId >= sequence) HistoryPage(emptyList(), cursor, false)
                else {
                    val id = scrollEventId(sequence.toInt())
                    HistoryPage(
                        listOf(
                            HistoryEvent.decode(
                                historyEventWire(id, sequence, threadId, "run.completed"),
                            ),
                        ),
                        HistoryCursor(id, sequence),
                        false,
                    )
                }
            }
        val thread = decodeThreads(CHAT_PERSONAL to "History thread").single()
        // Real, immediate IO failure lets the fixture deliver results during composition apply.
        withDirectHistoryModel(service, Dispatchers.Unconfined, Dispatchers.Unconfined) { model ->
            compose.runOnUiThread { model.open(thread) }
            compose.setContent {
                val confirmation = model.uiState.collectAsStateWithLifecycle().value.confirmation
                DisposableEffect(confirmation) {
                    if (advanceAfterComposition.getAndSet(false)) {
                        sequence = 73
                        model.refresh()
                    }
                    onDispose {}
                }
                OkouTheme {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        remember { mutableStateOf(ChatListUiState()) },
                    )
                }
            }
            compose.waitForIdle()
            onIdle { assertEquals(listOf(37L), markedSequences) }
            withManualClock {
                onIdle {
                    sequence = 53
                    advanceAfterComposition.set(true)
                    model.refresh()
                }
                compose.mainClock.advanceTimeByFrame()
                onIdle { assertEquals(listOf(37L), markedSequences) }
                compose.mainClock.advanceTimeByFrame()
                onIdle { assertEquals(listOf(37L, 73L), markedSequences) }
            }
        }
    }

    @Test
    fun switchingThreadRebindsUsageViewportAndHidingDismissesTheUsagePanel() {
        val runByThread = mapOf(CHAT_PERSONAL to "run-personal", CHAT_IN_PROJECT to "run-project")
        val creditsByThread = mapOf(CHAT_PERSONAL to 11L, CHAT_IN_PROJECT to 29L)
        val usageReads = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val service = directHistoryService { threadId, cursor ->
            if (cursor.seqId >= 2L) HistoryPage(emptyList(), cursor, false)
            else {
                val run = runByThread.getValue(threadId)
                val prefix = if (threadId == CHAT_PERSONAL) "1" else "2"
                val replyId = "bbbbbbbb-bbbb-4bbb-8bbb-0000000000${prefix}1"
                val usageId = "bbbbbbbb-bbbb-4bbb-8bbb-0000000000${prefix}2"
                val reply =
                    historyEventWire(
                        replyId,
                        1,
                        threadId,
                        payload = replyPayload("Reply for $threadId"),
                        run = run,
                    )
                val done = historyEventWire(usageId, 2, threadId, "run.completed", "null", run)
                HistoryPage(
                    listOf(HistoryEvent.decode(reply), HistoryEvent.decode(done)),
                    HistoryCursor(usageId, 2),
                    false,
                )
            }
        }
        val threads = decodeThreads(CHAT_PERSONAL to "First", CHAT_IN_PROJECT to "Second")
        val activeThreadId = mutableStateOf(CHAT_PERSONAL)
        val visible = mutableStateOf(true)
        withDirectHistoryModel(
            service,
            Dispatchers.IO,
            Dispatchers.Main.immediate,
            runUsageService = { threadId, runIds ->
                usageReads += threadId to runIds
                val total = creditsByThread.getValue(threadId)
                runIds.associateWith {
                    SettledRunUsage(CanonicalInteger1, total, CHAT_DATE, emptyList())
                }
            },
        ) { model ->
            compose.runOnUiThread { model.open(threads[0]) }
            compose.setContent {
                OkouTheme {
                    ConversationRoute(
                        model,
                        activeThreadId.value,
                        remember { mutableStateOf(ChatListUiState()) },
                        visible = visible.value,
                    )
                }
            }
            waitOne(hasText("11"))
            compose.onNode(desc("Credit usage")).performClick()
            waitOne(hasTestTag("conversation_credit_usage_panel"))
            onIdle { visible.value = false }
            tag("conversation_credit_usage_panel").assertDoesNotExist()
            onIdle { visible.value = true }
            tag("conversation_credit_usage_panel").assertDoesNotExist()
            onIdle {
                activeThreadId.value = CHAT_IN_PROJECT
                model.open(threads[1])
            }
            waitOne(hasText("29"))
            assertTrue(usageReads.any { it == (CHAT_IN_PROJECT to listOf("run-project")) })
        }
    }

    private fun decodeThreads(vararg specs: Pair<String, String>) =
        Json.decodeFromString<ChatArchive>(
                """{"chatThreads":[${
                    specs.joinToString(",") { (id, title) ->
                        """{"id":"$id","projectId":null,"title":"$title","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}"""
                    }
                }]}""",
            )
            .chatThreads

    private fun withDirectHistoryModel(
        service: ConversationHistoryService,
        ioDispatcher: CoroutineDispatcher,
        scopeDispatcher: CoroutineDispatcher,
        runUsageService: ConversationRunUsageService? = null,
        block: (ConversationHistoryModel) -> Unit,
    ) {
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFile(), ioDispatcher).also {
                cache = it
            }
        val lease = storage.open(fixture.identity) { true }
        val scope = CoroutineScope(Job() + scopeDispatcher)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                scope,
                { true },
                {},
                {},
                ioDispatcher,
                runUsageService = runUsageService,
            )
        try {
            block(model)
        } finally {
            onIdle {
                model.close()
                scope.cancel()
                lease.close()
            }
        }
    }

    private fun directHistoryService(
        onMarkRead: suspend (String, String?) -> ReadState = { _, _ -> ReadState(CHAT_DATE) },
        rows: suspend (String, HistoryCursor) -> HistoryPage,
    ) =
        object : ConversationHistoryService {
            override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

            override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

            override suspend fun historyArchive(url: String): List<HistoryEvent> =
                error("No archive for this fixture")

            override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                rows(threadId, cursor)

            override suspend fun markRead(threadId: String, throughEventId: String?) =
                onMarkRead(threadId, throughEventId)
        }
}
