package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_LAST_EVENT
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
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.resolvePalette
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
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.MockResponse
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
        val reply = scrollEventId(2)
        val rows =
            listOf(
                RecoveryApiFixture.input(),
                historyEventWire(reply, 2, payload = """{"content":"Part of the report"}"""),
                historyEventWire(
                    scrollEventId(3),
                    3,
                    type = "output.error",
                    payload = """{"error":"Agent execution timed out after 120 seconds"}""",
                ),
            )
        fixture.setHistoryEvents(CHAT_PERSONAL, rows)
        val model = createListModel()
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme { ConversationRoute(model.history, CHAT_PERSONAL, list) }
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
        }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_failure_card"), 5_000)
        val card = compose.onNodeWithTag("conversation_failure_card")
        val body = compose.onNodeWithTag("message_$reply")
        val processing = compose.activity.getString(R.string.conversation_replying)
        val activity = compose.onNodeWithText(processing).assertIsDisplayed()
        val legacyBounds = card.getUnclippedBoundsInRoot()
        assertEquals(8.dp, legacyBounds.top - body.getUnclippedBoundsInRoot().bottom)
        assertTrue(activity.getUnclippedBoundsInRoot().top >= legacyBounds.bottom)
        compose.onNodeWithText("Time limit reached").assertIsDisplayed()

        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            rows + RecoveryApiFixture.failure("provider_request_timeout", seq = 4),
        )
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntilExactlyOneExists(hasText("The model response timed out"), 5_000)
        compose.onNodeWithText("Time limit reached").assertDoesNotExist()
        activity.assertDoesNotExist()
        val confirmedBounds = card.getUnclippedBoundsInRoot()
        assertEquals(8.dp, confirmedBounds.top - body.getUnclippedBoundsInRoot().bottom)
        assertEquals(legacyBounds.top, confirmedBounds.top)
        compose.onNodeWithTag("conversation_reply_header").assertIsDisplayed()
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
        val rows =
            listOf(
                    historyEventWire(
                        scrollEventId(17),
                        17,
                        type = "input.prompt",
                        payload =
                            """
                            {"userMessage":{"version":1,"parts":[
                                {"type":"text","text":${JsonPrimitive(authored)}},
                                {"type":"model","selectedModel":"fixture-internal-model"},
                                {"type":"additional_info","text":"internal context only"},
                                {"type":"source","kind":"slack"},
                                {"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","titleSnapshot":${JsonPrimitive(referenceTitle)}},
                                {"type":"file","fileId":"internal-file-id","filenameSnapshot":${JsonPrimitive(file)},"contentType":"application/pdf"},
                                {"type":"future","opaqueKey":8}
                            ]}}
                            """
                                .trimIndent(),
                    ),
                    historyEventWire(
                        scrollEventId(19),
                        19,
                        type = "input.prompt",
                        payload =
                            """
                            {"userMessage":{"version":1,"parts":[
                                {"type":"text","text":${JsonPrimitive(mcpPrompt)}},
                                {"type":"source","kind":"mcp","clientId":"fixture-client-id","clientName":${JsonPrimitive(clientName)}}
                            ]}}
                            """
                                .trimIndent(),
                    ),
                    historyEventWire(
                        scrollEventId(23),
                        23,
                        payload = """{"content":${JsonPrimitive(reply)}}""",
                    ),
                    historyEventWire(
                        scrollEventId(31),
                        31,
                        type = "usage.recorded",
                        payload = """{"usage":{"inputTokens":9}}""",
                    ),
                    historyEventWire(
                        scrollEventId(37),
                        37,
                        type = "run.completed",
                        payload = "null",
                    ),
                )
                .map { Json.parseToJsonElement(it).jsonObject }
        fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0L
            val tail = JsonArray(rows.filter { it.getValue("seqId").jsonPrimitive.long > after })
            jsonResponse(
                """{"rows":$tail,"cursor":{"lastEventId":"${scrollEventId(37)}","lastSeqId":37},"hasMore":false}""",
            )
        }
        val model = createListModel()
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme { ConversationRoute(model.history, CHAT_PERSONAL, list) }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase != HistoryPhase.Loading }
        }
        val history = model.history.uiState.value
        assertEquals(HistoryPhase.Ready, history.phase)
        assertTrue(scrollEventId(31) in history.transcript?.persistedIds.orEmpty())
        compose.onNodeWithText(reply).assertIsDisplayed()
        compose.onNodeWithText("$authored$referenceTitle").assertIsDisplayed()
        compose.onNodeWithText(file).assertIsDisplayed()
        compose.onNodeWithText(mcpPrompt).assertIsDisplayed()
        compose
            .onNodeWithText(compose.activity.getString(R.string.history_unsupported))
            .assertIsDisplayed()
        compose
            .onNode(
                hasText(clientName) or
                    hasText(compose.activity.getString(R.string.history_reference)),
            )
            .assertDoesNotExist()
        for (internal in
            listOf(
                "fixture-internal-model",
                "internal context only",
                "internal-file-id",
                "opaqueKey",
                "inputTokens",
            )) {
            compose.onNodeWithText(internal, substring = true).assertDoesNotExist()
        }
        compose.onNodeWithTag("message_${scrollEventId(31)}").assertDoesNotExist()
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
                val rows =
                    conversationTurns(listOfNotNull(displayed.value, nextReply.value), emptySet())
                val message = rows.messages.single()
                Column(Modifier.padding(horizontal = 16.dp)) {
                    ConversationMessageRow(message)
                    ConversationReplyActions(
                        message.replyTarget?.message,
                        artifacts = null,
                        onCopyFeedback = {},
                        onShare = null,
                        shareOpened = false,
                        usageRunId = null,
                        usageResult = null,
                        onUsage = {},
                        usageOpened = false,
                    )
                }
            }
        }
        val header = compose.onNodeWithText(compose.activity.getString(R.string.app_name))
        val row = compose.onNodeWithTag("conversation_reply_header").getUnclippedBoundsInRoot()
        val avatar = compose.onNodeWithTag("conversation_reply_avatar").getUnclippedBoundsInRoot()
        val copy =
            compose.onNode(
                hasContentDescription(
                    compose.activity.getString(R.string.conversation_copy_reply),
                ) and hasClickAction(),
            )
        copy.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        assertEquals(48.dp, row.bottom - row.top)
        assertEquals(32.dp, avatar.right - avatar.left)
        assertEquals(32.dp, avatar.bottom - avatar.top)
        assertEquals(8.dp, header.getUnclippedBoundsInRoot().left - avatar.right)
        val complete = "First chunk and the [release notes](https://example.org/releases)."
        val rendered = "First chunk and the release notes (https://example.org/releases)."
        compose.runOnIdle { displayed.value = reply(complete) }
        compose.waitUntilExactlyOneExists(hasText(rendered), 5_000)
        compose.onNodeWithText(rendered).assertIsDisplayed()
        assertEquals(
            avatar,
            compose.onNodeWithTag("conversation_reply_avatar").getUnclippedBoundsInRoot(),
        )
        // A following reply can receive whitespace before its usable body arrives.
        compose.runOnIdle { nextReply.value = reply(" ", id = "next-output") }
        copy.assertIsDisplayed().performTouchInput { click() }
        val clipboard =
            checkNotNull(compose.activity.getSystemService(ClipboardManager::class.java))
        compose.waitUntil(5_000) { clipboard.primaryClip != null }
        assertEquals(rendered, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
    }

    @After
    fun close() {
        try {
            compose.runOnIdle { owners.clear() }
            compose.waitUntil(10_000) { compose.runOnIdle { ownerJob?.isCompleted != false } }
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
                historyEventWire(scrollEventId(23), 23, CHAT_IN_PROJECT),
                historyEventWire(HISTORY_LAST_EVENT, 37, CHAT_IN_PROJECT, "run.completed", "null"),
                historyEventWire(scrollEventId(38), 38, CHAT_IN_PROJECT, "usage.recorded", "null"),
            )
        fixture.setHistoryEvents(CHAT_IN_PROJECT, originalRows)
        val readBoundaries = CopyOnWriteArrayList<String?>()
        fixture.beforeHistoryResponse = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments.last() == "mark-read") {
                readBoundaries += url.queryParameter("throughEventId")
            }
        }
        val visible = mutableStateOf(true)
        val model = createListModel()
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                ConversationRoute(model.history, CHAT_IN_PROJECT, list, visible = visible.value)
            }
        }
        compose.mainClock.advanceTimeBy(300)
        compose
            .onNode(hasContentDescription(compose.activity.getString(R.string.history_loading)))
            .assertDoesNotExist()
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
        awaitReadAcknowledgment(model, 1)
        compose.onNodeWithText("Native history", substring = true).assertIsDisplayed()
        fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            originalRows +
                historyEventWire(scrollEventId(39), 39, CHAT_IN_PROJECT, "usage.recorded", "null"),
        )
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                model.history.uiState.value.confirmation?.cursor?.seqId == 39L
            }
        }
        compose.waitForIdle()
        assertEquals(1, fixture.readRequests.get())
        compose.runOnIdle {
            val threads = model.uiState.value.threads
            model.history.open(threads.single { it.id == CHAT_PERSONAL })
            model.history.open(threads.single { it.id == CHAT_IN_PROJECT })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
        compose.onNodeWithText("Native history", substring = true).assertExists()
        compose.waitUntil(10_000) { compose.runOnIdle { fixture.readRequests.get() >= 2 } }
        assertEquals(2, fixture.readRequests.get())
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
        compose.waitForIdle()
        assertEquals(2, fixture.readRequests.get())
        compose.runOnIdle { visible.value = true }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                fixture.readRequests.get() >= 3 && model.history.uiState.value.confirmation != null
            }
        }
        assertEquals(3, fixture.readRequests.get())
        val beforeBackground = checkNotNull(model.history.uiState.value.confirmation).revision
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.runOnUiThread { model.history.refresh() }
        compose.waitUntil("history refresh while stopped", 10_000) {
            // The stopped activity has no resumed Compose root, but refresh posts to main.
            shadowOf(Looper.getMainLooper()).idle()
            (model.history.uiState.value.confirmation?.revision ?: 0) > beforeBackground
        }
        assertEquals(3, fixture.readRequests.get())
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                fixture.readRequests.get() >= 4 && model.history.uiState.value.confirmation != null
            }
        }
        assertEquals(4, fixture.readRequests.get())
        compose.onNodeWithTag("conversation").performScrollToIndex(0)
        compose.runOnIdle { visible.value = false }
        compose.waitForIdle()
        val successfulRead = fixture.historyMarkRead
        fixture.historyMarkRead = { MockResponse().setResponseCode(503) }
        compose.runOnIdle { visible.value = true }
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                model.history.readSessionFor(CHAT_IN_PROJECT)?.readState?.value ==
                    HistoryReadState.Failed
            }
        }
        compose.onNodeWithText(compose.activity.getString(R.string.retry)).assertDoesNotExist()
        compose.onNodeWithText("Native history", substring = true).assertExists()
        assertEquals(5, fixture.readRequests.get())
        fixture.historyMarkRead = successfulRead
        compose.runOnIdle { model.history.invalidate() }
        compose.waitUntil(10_000) { compose.runOnIdle { fixture.readRequests.get() >= 6 } }
        assertEquals(6, fixture.readRequests.get())
        assertEquals(List(6) { HISTORY_LAST_EVENT }, readBoundaries)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun returningFromAnArtifactRestoresItsFocusAfterANewReply() {
        val artifact = "/artifacts/aaaaaaaaaa.md"
        val replies =
            listOf(
                historyEventWire(
                    scrollEventId(1),
                    1,
                    payload = """{"content":"[Release checklist]($artifact)"}""",
                ),
                historyEventWire(
                    scrollEventId(2),
                    2,
                    payload = """{"content":"The rollout is now scheduled."}""",
                ),
            )
        val available = AtomicInteger(1)
        serveConversationRows(replies, available::get)
        val model = createListModel()
        var opened: Pair<String, String>? = null
        val restoreKey = mutableStateOf<String?>(null)
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    list,
                    artifactActions =
                        ChatArtifactActions(
                            open = { link, key -> opened = link to key },
                            restoreKey = restoreKey.value,
                            restored = { restoreKey.value = null },
                        ),
                )
            }
        }
        openPersonalHistory(model)
        val card = hasText("Release checklist") and hasClickAction()
        compose.waitUntilExactlyOneExists(card, 5_000)
        compose.onNode(card).performClick()
        val source = compose.runOnIdle { checkNotNull(opened) }
        assertEquals(artifact, source.first)

        compose.runOnIdle {
            available.set(2)
            model.history.refresh()
        }
        compose.waitUntilExactlyOneExists(hasText("The rollout is now scheduled."), 5_000)
        compose.waitUntilExactlyOneExists(card, 5_000)
        compose.runOnIdle { restoreKey.value = source.second }
        compose.onNode(card).assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleHistoryUsesRecoveryFeedbackUntilTheBarIsVisible() {
        var now = System.currentTimeMillis()
        val model = createListModel(wallMillis = { now })
        val recovering = mutableStateOf(true)
        val controls = compose.runOnUiThread {
            ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        RunControlsModel(
                            fixture.service,
                            RunControlOwners(),
                            fixture.identity,
                            model.history,
                            { true },
                            {},
                        )
                    }
                },
            )[RunControlsModel::class.java]
        }
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            val state by model.history.uiState.collectAsStateWithLifecycle()
            val output by model.history.output.state.collectAsStateWithLifecycle()
            val recoveryControls =
                if (recovering.value) {
                    val presentation =
                        conversationContent(
                            state.transcript,
                            output,
                            CHAT_IN_PROJECT,
                            emptyList(),
                            emptySet(),
                        )
                    ConversationRunControls(
                        controls,
                        CHAT_IN_PROJECT,
                        RunControlsState(),
                        state,
                        null,
                        emptyList(),
                        presentation,
                        recoveryInProgress = true,
                        output = output,
                    )
                } else null
            OkouTheme {
                ConversationRoute(model.history, CHAT_IN_PROJECT, list, controls = recoveryControls)
            }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
        val conversation = compose.onNodeWithTag("conversation")
        val reply = compose.onNodeWithTag("message_output").assertIsDisplayed()
        val syncLabel = compose.activity.getString(R.string.history_syncing)
        val bounds = reply.getUnclippedBoundsInRoot()
        val progress = hasContentDescription(syncLabel)
        val refreshRequested = CountDownLatch(1)
        val allowRefreshResponse = CountDownLatch(1)
        val historyRows = fixture.historyRows
        fixture.historyRows = { request ->
            refreshRequested.countDown()
            allowRefreshResponse.await()
            historyRows(request)
        }

        try {
            compose.runOnIdle {
                now += 600_001
                model.history.refresh()
            }
            compose.waitUntil(5_000) { refreshRequested.count == 0L }
            compose.onNode(progress).assertDoesNotExist()
            compose.runOnIdle { recovering.value = false }
            compose.onNode(progress).assertIsDisplayed()
            val bar = compose.onNodeWithTag("history_sync_progress").getUnclippedBoundsInRoot()
            val viewport = conversation.getUnclippedBoundsInRoot()
            assertEquals(viewport.top, bar.top)
            assertEquals(viewport.left, bar.left)
            assertEquals(viewport.right, bar.right)
            assertEquals(4.dp, bar.bottom - bar.top)
            assertEquals(bounds, reply.getUnclippedBoundsInRoot())
            compose.runOnIdle { recovering.value = true }
            compose.onNode(progress).assertIsDisplayed()
        } finally {
            allowRefreshResponse.countDown()
        }
        compose.waitUntilDoesNotExist(progress, 5_000)
        assertEquals(bounds, reply.getUnclippedBoundsInRoot())
    }

    @Test
    fun staleHistoryShowsProgressWhenThereAreNoVisibleMessages() {
        val eventId = scrollEventId(1)
        val usage =
            historyEventWire(
                id = eventId,
                seq = 1,
                thread = CHAT_IN_PROJECT,
                type = "usage.recorded",
                payload = "null",
            )
        fixture.historyRows = { request ->
            val rows = if (request.requestUrl?.queryParameter("sinceSeqId") == "1") "" else usage
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"$eventId","lastSeqId":1},"hasMore":false}""",
            )
        }
        var now = System.currentTimeMillis()
        val model = createListModel(wallMillis = { now })
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme { ConversationRoute(model.history, CHAT_IN_PROJECT, list) }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        val emptyHistory = compose.activity.getString(R.string.history_empty)
        compose.waitUntilExactlyOneExists(hasText(emptyHistory), 10_000)
        val art = compose.onNodeWithTag("content-empty-illustration")
        art.assertIsDisplayed()
        val refreshRequested = CountDownLatch(1)
        val allowRefreshResponse = CountDownLatch(1)
        val historyRows = fixture.historyRows
        fixture.historyRows = { request ->
            refreshRequested.countDown()
            allowRefreshResponse.await()
            historyRows(request)
        }
        val progress = hasContentDescription(compose.activity.getString(R.string.history_syncing))
        try {
            compose.runOnIdle {
                now += 600_001
                model.history.refresh()
            }
            compose.waitUntil(5_000) { refreshRequested.count == 0L }
            compose.onNode(progress).assertIsDisplayed()
            compose.onNodeWithText(emptyHistory).assertIsDisplayed()
            art.assertIsDisplayed()
        } finally {
            allowRefreshResponse.countDown()
        }
        compose.waitUntilDoesNotExist(progress, 5_000)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleSyncLetsTheRunningStatusProvideFeedbackWithoutMovingIt() {
        var now = System.currentTimeMillis()
        val model = openScrollHistory(AtomicInteger(12), wallMillis = { now })
        val status =
            compose.onNodeWithText(compose.activity.getString(R.string.conversation_processing))
        status.assertIsDisplayed()
        val statusBounds = status.getUnclippedBoundsInRoot()
        val syncLabel = compose.activity.getString(R.string.history_syncing)
        val refreshRequested = CountDownLatch(1)
        val allowRefreshResponse = CountDownLatch(1)
        val historyRows = fixture.historyRows
        fixture.historyRows = { request ->
            refreshRequested.countDown()
            allowRefreshResponse.await()
            historyRows(request)
        }
        try {
            compose.runOnIdle {
                now += 600_001
                model.history.refresh()
            }
            compose.waitUntil(5_000) { refreshRequested.count == 0L }
            assertTrue(model.history.uiState.value.refreshStartedStale)
            compose.onNode(hasContentDescription(syncLabel)).assertDoesNotExist()
            assertEquals(statusBounds, status.assertIsDisplayed().getUnclippedBoundsInRoot())
        } finally {
            allowRefreshResponse.countDown()
        }
        compose.waitUntil("the stale refresh is confirmed", 5_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
        assertEquals(statusBounds, status.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun staleSyncLetsTheQueuedTaskStatusProvideFeedback() {
        val eventId = scrollEventId(40)
        val prompt = "Please check the launch notes"
        val queuedInput =
            historyEventWire(
                id = eventId,
                seq = 40,
                thread = CHAT_IN_PROJECT,
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(prompt)}}]}}""",
                run = null,
            )
        fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull() ?: 0
            val rows = if (after < 40) queuedInput else ""
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"$eventId","lastSeqId":40},"hasMore":false}""",
            )
        }
        var now = System.currentTimeMillis()
        val model = createListModel(wallMillis = { now })
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme { ConversationRoute(model.history, CHAT_IN_PROJECT, list) }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.phase != HistoryPhase.Loading }
        }
        assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
        val queuedLabel = compose.activity.getString(R.string.conversation_run_queued)
        val status = compose.onNodeWithText(queuedLabel).assertIsDisplayed()
        val statusBounds = status.getUnclippedBoundsInRoot()
        val refreshRequested = CountDownLatch(1)
        val allowRefreshResponse = CountDownLatch(1)
        fixture.beforeHistoryResponse = { request ->
            if (request.requestUrl?.pathSegments?.lastOrNull() == "event-rows") {
                refreshRequested.countDown()
                allowRefreshResponse.await()
            }
        }
        try {
            compose.runOnIdle {
                now += 600_001
                model.history.refresh()
            }
            compose.waitUntil(5_000) { refreshRequested.count == 0L }
            assertTrue(model.history.uiState.value.refreshStartedStale)
            compose
                .onNode(hasContentDescription(compose.activity.getString(R.string.history_syncing)))
                .assertDoesNotExist()
            assertEquals(statusBounds, status.assertIsDisplayed().getUnclippedBoundsInRoot())
        } finally {
            allowRefreshResponse.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun queueScrollsThroughAutomationsInServerOrderWithoutMovingTheTranscript() {
        val events =
            listOf(
                historyEventWire(
                    scrollEventId(39),
                    39,
                    CHAT_IN_PROJECT,
                    "output.message",
                    """{"content":"Keep reading this reply"}""",
                ),
                historyEventWire(
                    scrollEventId(40),
                    40,
                    CHAT_IN_PROJECT,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"First waiting message"}]}}""",
                    run = null,
                ),
                historyEventWire(
                    scrollEventId(41),
                    41,
                    CHAT_IN_PROJECT,
                    "input.automation",
                    """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Morning brief","automationBrief":"Every day at 9:00 AM"}]}}""",
                    run = null,
                ),
            ) +
                (42..45).map { seq ->
                    historyEventWire(
                        scrollEventId(seq),
                        seq.toLong(),
                        CHAT_IN_PROJECT,
                        "input.automation",
                        """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"Waiting automation $seq"}]}}""",
                        run = null,
                    )
                }
        fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
            val rows = events.drop((after - 38).coerceIn(0, events.size)).joinToString(",")
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"${scrollEventId(45)}","lastSeqId":45},"hasMore":false}""",
            )
        }
        val model = createListModel()
        val queueOpen = mutableStateOf(false)
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                ConversationRoute(
                    model.history,
                    CHAT_IN_PROJECT,
                    list,
                    queueOpen = queueOpen.value,
                    dismissQueue = { queueOpen.value = false },
                )
            }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        compose.waitUntilExactlyOneExists(hasText("Keep reading this reply"), 10_000)
        val reply = compose.onNodeWithText("Keep reading this reply").assertIsDisplayed()
        compose.onNodeWithText("First waiting message").assertIsDisplayed()
        val beforeScroll = reply.getUnclippedBoundsInRoot()
        compose.runOnIdle { queueOpen.value = true }
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_queue"), 10_000)
        val queue = compose.onNodeWithTag("conversation_queue").assertIsDisplayed()
        compose.onNodeWithText("Queue (5)").assertIsDisplayed()
        compose.onNodeWithText("Morning brief").assertIsDisplayed()
        compose
            .onNode(
                hasText(compose.activity.getString(R.string.conversation_queue_automation)) and
                    hasAnyAncestor(hasTestTag("message_${scrollEventId(41)}")),
                useUnmergedTree = true,
            )
            .assertIsDisplayed()
        compose
            .onNode(hasContentDescription("Skip this automation, Morning brief"))
            .assertIsDisplayed()
        queue.performScrollToIndex(3)
        compose.onNodeWithText("Waiting automation 44").assertIsDisplayed()
        compose.runOnIdle { queueOpen.value = false }
        assertEquals(beforeScroll, reply.assertIsDisplayed().getUnclippedBoundsInRoot())
        compose.onNodeWithText("First waiting message").assertIsDisplayed()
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
            if (mounted.value) {
                OkouTheme {
                    ConversationRoute(model.history, CHAT_IN_PROJECT, list, visible = visible.value)
                }
            }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        val retryLabel = compose.activity.getString(R.string.retry)
        val skeleton = hasContentDescription(compose.activity.getString(R.string.history_loading))
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Failed }
        }
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle {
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
            compose.mainClock.advanceTimeUntil(128) {
                compose.onAllNodes(skeleton).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(skeleton).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNode(skeleton).assertIsDisplayed()
        val bounds = compose.onNode(skeleton).getUnclippedBoundsInRoot()
        compose.onNodeWithText(retryLabel).assertDoesNotExist()
        compose.runOnIdle { visible.value = true }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.history.uiState.value.consecutiveReadFailures > 0 }
        }
        compose.onNode(skeleton).assertIsDisplayed()
        assertEquals(bounds, compose.onNode(skeleton).getUnclippedBoundsInRoot())
        compose.onNodeWithText(retryLabel).assertDoesNotExist()
        compose.mainClock.autoAdvance = false
        try {
            fixture.historyRows = historyRows
            compose.waitUntil(10_000) {
                compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
            }
            val message = hasText("Hello history")
            compose.mainClock.advanceTimeUntil(1_000) {
                if (compose.onAllNodes(message).fetchSemanticsNodes().isNotEmpty()) true
                else {
                    compose.onNode(skeleton).assertIsDisplayed()
                    false
                }
            }
            compose.onNode(message).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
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
        compose.onNodeWithTag("conversation").performScrollToIndex(7)
        val jump = compose.onNodeWithTag("conversation_jump")
        val anchor = compose.onNodeWithTag("message_${scrollEventId(6)}").assertIsDisplayed()
        val bounds = anchor.getUnclippedBoundsInRoot()
        compose.runOnIdle {
            model.viewModelScope.launch {
                feedback.showSnackbar(
                    "Could not stop the task",
                    duration = SnackbarDuration.Indefinite,
                )
            }
        }
        compose.onNodeWithText("Could not stop the task").assertIsDisplayed()
        assertEquals(bounds, anchor.getUnclippedBoundsInRoot())
        receiveFirstReply(model, received)
        val surface =
            resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false).surfaceContainerLow
        val newReplyPixels = jump.assertIsDisplayed().captureToImage().toPixelMap()
        assertEquals(surface, newReplyPixels[newReplyPixels.width / 2, newReplyPixels.height / 6])
        assertEquals(bounds, anchor.getUnclippedBoundsInRoot())
        assertEquals(readCount, fixture.readRequests.get())
        val fadeWhileScrolled =
            compose
                .onNodeWithTag("conversation_reading_fade")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(24f, (fadeWhileScrolled.bottom - fadeWhileScrolled.top).value, 1f)
        val jumpBounds = jump.getUnclippedBoundsInRoot()
        val feedbackBounds =
            compose.onNodeWithTag("conversation_feedback").getUnclippedBoundsInRoot()
        assertEquals(8f, (feedbackBounds.top - jumpBounds.bottom).value, 1f)
        jump.performClick()
        compose.onNodeWithText("The first reply").assertIsDisplayed()
        compose.onNodeWithTag("conversation").assertIsFocused()
        compose.onNodeWithTag("conversation_reading_fade").assertDoesNotExist()
        awaitReadAcknowledgment(model, readCount + 1)
        jump.assertDoesNotExist()

        compose.onNodeWithTag("conversation").performScrollToIndex(7)
        val latestPixels =
            jump
                .assertContentDescriptionEquals(
                    compose.activity.getString(R.string.conversation_jump_latest),
                )
                .assertIsDisplayed()
                .captureToImage()
                .toPixelMap()
        assertEquals(surface, latestPixels[latestPixels.width / 2, latestPixels.height / 6])
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun newReplyKeepsTheCurrentMessageAfterASmallScrollAwayFromTheEnd() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        val readCount = fixture.readRequests.get()
        val anchor = compose.onNodeWithTag("message_${scrollEventId(12)}").assertIsDisplayed()
        val atEnd = anchor.getUnclippedBoundsInRoot()
        val density = compose.activity.resources.displayMetrics.density
        compose.onNodeWithTag("conversation").performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(0f, 8f * density))
        }
        val reading = anchor.getUnclippedBoundsInRoot()
        assertEquals(8.dp.value, (reading.bottom - atEnd.bottom).value, 1f)
        receiveFirstReply(model, received)
        assertEquals(reading, anchor.getUnclippedBoundsInRoot())
        assertEquals(readCount, fixture.readRequests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun anIncomingReplyFollowsTheEndWithoutAJumpAction() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        val readCount = fixture.readRequests.get()
        received.incrementAndGet()
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntilExactlyOneExists(hasText("The first reply"), 10_000)
        compose.onNodeWithText("The first reply").assertIsDisplayed()
        compose.onNodeWithTag("conversation_jump").assertDoesNotExist()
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
        compose.runOnIdle { model.history.refresh() }
        compose.waitUntilExactlyOneExists(hasText("The first reply"), 10_000)
        compose.onNodeWithText("The first reply").assertIsDisplayed()
        awaitReadAcknowledgment(model, readCountBeforeReply + 1)

        val conversation = compose.onNodeWithTag("conversation")
        val jump = hasTestTag("conversation_jump")
        val newReply =
            jump and
                hasContentDescription(compose.activity.getString(R.string.conversation_new_reply))
        conversation.performScrollToIndex(7)
        compose.waitUntilExactlyOneExists(jump, 10_000)
        val anchorTag = "message_${scrollEventId(6)}"
        val anchor = compose.onNodeWithTag(anchorTag).assertIsDisplayed()
        val bounds = anchor.getUnclippedBoundsInRoot()
        compose.waitUntil("the older anchor is recorded", 5_000) {
            compose.runOnIdle {
                runBlocking { model.history.restoreReadingAnchor(CHAT_IN_PROJECT) } != null
            }
        }

        compose.runOnIdle { showConversation.value = false }
        compose.waitUntilDoesNotExist(hasTestTag("conversation"), 5_000)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showConversation.value = true }
            compose.mainClock.advanceTimeUntil(1_000) {
                compose.onNodeWithText("The first reply").assertIsNotDisplayed()
                compose.onAllNodes(hasTestTag(anchorTag)).fetchSemanticsNodes().isNotEmpty()
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntilExactlyOneExists(jump, 10_000)
        assertEquals(bounds, anchor.getUnclippedBoundsInRoot())
        compose.onNode(newReply).assertDoesNotExist()
        assertEquals(readCountBeforeReply + 1, fixture.readRequests.get())

        compose.runOnIdle { showConversation.value = false }
        compose.waitUntilDoesNotExist(hasTestTag("conversation"), 5_000)
        // The first reopen can restore the anchor while its history refresh is still running.
        compose.waitUntil(10_000) {
            compose.runOnIdle {
                model.uiState.value.indicatorsPhase != ChatReadPhase.Loading &&
                    model.history.uiState.value.confirmation?.cursor?.seqId == 13L
            }
        }
        received.incrementAndGet()
        unread.set(true)
        compose.runOnIdle { model.refreshIndicators() }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.isUnread(CHAT_IN_PROJECT) }
        }
        compose.runOnIdle { showConversation.value = true }
        compose.waitUntilExactlyOneExists(newReply, 10_000)
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.history.uiState.value.confirmation?.cursor?.seqId == 14L }
        }
        assertEquals(bounds, anchor.getUnclippedBoundsInRoot())
        assertEquals(readCountBeforeReply + 1, fixture.readRequests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun firstReplyPreservesTheMessageUnderAnActiveDrag() {
        val received = AtomicInteger(12)
        val model = openScrollHistory(received)
        fun animatedAvatarCount() = compose.runOnIdle {
            (compose.activity.window.decorView as ViewGroup)
                .descendants
                .filterIsInstance<ImageView>()
                .count { it.drawable is AnimatedVectorDrawable }
        }
        val readCount = fixture.readRequests.get()
        val conversation = compose.onNodeWithTag("conversation")
        val anchor = compose.onNodeWithTag("message_${scrollEventId(12)}").assertIsDisplayed()
        val latest = anchor.getUnclippedBoundsInRoot()
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        val afterDrag =
            try {
                val reading = anchor.getUnclippedBoundsInRoot()
                assertTrue(reading.bottom > latest.bottom)
                assertEquals(1, animatedAvatarCount())
                receiveFirstReply(model, received)
                assertEquals(reading, anchor.getUnclippedBoundsInRoot())
                // The retained activity header belongs to the run before the incoming reply.
                assertEquals(0, animatedAvatarCount())
                conversation.performTouchInput { moveBy(Offset(x = 0f, y = 4.dp.toPx())) }
                val moved = anchor.getUnclippedBoundsInRoot()
                assertEquals(4f, (moved.bottom - reading.bottom).value, 1f)
                moved
            } finally {
                conversation.performTouchInput { cancel() }
            }
        assertEquals(afterDrag, anchor.getUnclippedBoundsInRoot())
        assertEquals(readCount, fixture.readRequests.get())
        compose.onNodeWithTag("conversation_jump").performClick()
        compose.onNodeWithText("The first reply").assertIsDisplayed()
        awaitReadAcknowledgment(model, readCount + 1)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun losingConversationAccessClearsAnActivelyDraggedTimeline() {
        val model = openScrollHistory(AtomicInteger(12))
        val conversation = compose.onNodeWithTag("conversation")
        val working =
            compose.onNodeWithText(compose.activity.getString(R.string.conversation_processing))
        conversation.performScrollToIndex(1)
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        try {
            working.assertIsDisplayed()
            fixture.historyDetail = { MockResponse().setResponseCode(403) }
            compose.runOnIdle { model.history.invalidateDetail(CHAT_IN_PROJECT) }
            compose.waitUntil(5_000) {
                compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Missing }
            }
            compose
                .onNodeWithText(compose.activity.getString(R.string.history_missing))
                .assertIsDisplayed()
            working.assertDoesNotExist()
        } finally {
            conversation.performTouchInput { cancel() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun confirmedAccessLossRemainsVisibleUntilAnAuthorizedHistoryRead() {
        val model = openScrollHistory(AtomicInteger(12))
        val originalRows = fixture.historyRows
        val missing = hasText(compose.activity.getString(R.string.history_missing))
        val lastMessage = hasText("Prompt number 12")
        fixture.historyRows = { MockResponse().setResponseCode(403) }
        compose.runOnIdle { model.history.invalidate(CHAT_IN_PROJECT) }
        compose.waitUntilExactlyOneExists(missing, 5_000)

        val recheckRequested = CountDownLatch(1)
        val completeRecheck = CountDownLatch(1)
        fixture.historyRows = { request ->
            recheckRequested.countDown()
            completeRecheck.await()
            originalRows(request)
        }
        try {
            compose.runOnIdle { model.history.invalidate(CHAT_IN_PROJECT) }
            compose.waitUntil("the history recheck has reached the server", 5_000) {
                compose.runOnIdle { recheckRequested.count == 0L }
            }
            compose.onNode(missing).assertIsDisplayed()
            compose.onNode(lastMessage).assertDoesNotExist()
        } finally {
            completeRecheck.countDown()
        }

        compose.waitUntilExactlyOneExists(lastMessage, 5_000)
        compose.onNode(missing).assertDoesNotExist()
    }

    private fun scrollEventId(sequence: Int) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

    private fun serveConversationRows(rows: List<String>, published: () -> Int = { rows.size }) {
        fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
            val last = published()
            val tail = rows.subList(after, last).joinToString(",")
            jsonResponse(
                """{"rows":[$tail],"cursor":{"lastEventId":"${scrollEventId(last)}","lastSeqId":$last},"hasMore":false}""",
            )
        }
    }

    private fun openPersonalHistory(model: ChatListModel) {
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
    }

    private fun openScrollHistory(
        received: AtomicInteger,
        showConversation: State<Boolean>? = null,
        wallMillis: () -> Long = System::currentTimeMillis,
        indicators: () -> MockResponse = { jsonResponse("""{"threads":{},"unreadAt":{}}""") },
        feedback: SnackbarHostState? = null,
    ): ChatListModel {
        fixture.indicators = indicators
        fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
            val last = received.get()
            val rows =
                ((after + 1)..last).joinToString(",") { sequence ->
                    val isReply = sequence > 12
                    historyEventWire(
                        id = scrollEventId(sequence),
                        seq = sequence.toLong(),
                        thread = CHAT_IN_PROJECT,
                        type =
                            when {
                                sequence == 1 || isReply -> "run.completed"
                                else -> "input.prompt"
                            },
                        payload =
                            when (sequence) {
                                1 -> "null"
                                13 -> """{"content":"The first reply"}"""
                                14 -> """{"content":"The next reply"}"""
                                else ->
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Prompt number $sequence"}]}}"""
                            },
                        run = "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}",
                    )
                }
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"${scrollEventId(last)}","lastSeqId":$last},"hasMore":false}""",
            )
        }
        val model = createListModel(wallMillis = wallMillis)
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            OkouTheme {
                if (showConversation?.value != false)
                    ConversationRoute(model.history, CHAT_IN_PROJECT, list, feedback = feedback)
            }
        }
        compose.waitUntil(10_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_IN_PROJECT })
        }
        compose.waitUntil("the first confirmed history is ready", 10_000) {
            compose.runOnIdle { model.history.uiState.value.phase != HistoryPhase.Loading }
        }
        assertEquals(HistoryPhase.Ready, model.history.uiState.value.phase)
        compose.onNodeWithText("Prompt number 12").assertIsDisplayed()
        awaitReadAcknowledgment(model, 1)
        return model
    }

    private fun awaitReadAcknowledgment(model: ChatListModel, expectedRequests: Int) {
        var requests = 0
        var readState: HistoryReadState? = null
        try {
            compose.waitUntil("mark-read request $expectedRequests is acknowledged", 10_000) {
                // Advancing the Compose clock alone does not drain Robolectric's main looper.
                compose.runOnIdle {
                    requests = fixture.readRequests.get()
                    readState = model.history.readSessionFor(CHAT_IN_PROJECT)?.readState?.value
                    requests >= expectedRequests && readState == HistoryReadState.Confirmed
                }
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
        compose.runOnIdle { model.history.invalidateLive(CHAT_IN_PROJECT) }
        compose.waitUntilExactlyOneExists(
            hasTestTag("conversation_jump") and
                hasContentDescription(compose.activity.getString(R.string.conversation_new_reply)),
            10_000,
        )
    }

    private fun createListModel(
        wallMillis: () -> Long = System::currentTimeMillis,
    ): ChatListModel = compose.runOnUiThread {
        val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
        cache = storage
        ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        ChatListModel(
                            fixture.service,
                            storage,
                            fixture.identity,
                            { true },
                            {},
                            wallMillis = wallMillis,
                        )
                    }
                },
            )[ChatListModel::class.java]
            .also {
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
            object : ConversationHistoryService {
                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyArchive(url: String): List<HistoryEvent> =
                    error("No archive for this fixture")

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    if (cursor.seqId >= sequence) return HistoryPage(emptyList(), cursor, false)
                    val id = "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"
                    return HistoryPage(
                        listOf(
                            HistoryEvent.decode(
                                historyEventWire(id, sequence, threadId, type = "run.completed"),
                            ),
                        ),
                        HistoryCursor(id, sequence),
                        false,
                    )
                }

                override suspend fun markRead(
                    threadId: String,
                    throughEventId: String?,
                ): ReadState {
                    markedSequences += checkNotNull(throughEventId).substringAfterLast('-').toLong()
                    return ReadState(CHAT_DATE)
                }
            }
        // Real, immediate IO failure lets the fixture deliver results during composition apply.
        val storage =
            ChatCacheStore(
                    compose.activity.application,
                    temporary.newFile(),
                    Dispatchers.Unconfined,
                )
                .also { cache = it }
        val lease = storage.open(fixture.identity) { true }
        val scope = CoroutineScope(Job() + Dispatchers.Unconfined)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                scope,
                { true },
                {},
                {},
                Dispatchers.Unconfined,
            )
        val thread =
            Json.decodeFromString<ChatArchive>(
                    """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"History thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}]}""",
                )
                .chatThreads
                .single()
        try {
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
            compose.runOnIdle { assertEquals(listOf(37L), markedSequences) }
            compose.mainClock.autoAdvance = false
            compose.runOnIdle {
                sequence = 53
                advanceAfterComposition.set(true)
                model.refresh()
            }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals(listOf(37L), markedSequences) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals(listOf(37L, 73L), markedSequences) }
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle {
                model.close()
                scope.cancel()
                lease.close()
            }
        }
    }

    @Test
    fun switchingThreadRebindsUsageViewportAndHidingDismissesTheUsagePanel() {
        val runByThread = mapOf(CHAT_PERSONAL to "run-personal", CHAT_IN_PROJECT to "run-project")
        val creditsByThread = mapOf(CHAT_PERSONAL to 11L, CHAT_IN_PROJECT to 29L)
        val usageReads = CopyOnWriteArrayList<Pair<String, List<String>>>()
        val service =
            object : ConversationHistoryService {
                override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

                override suspend fun historySnapshot(threadId: String): HistorySnapshot =
                    throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

                override suspend fun historyArchive(url: String): List<HistoryEvent> =
                    error("No archive for this fixture")

                override suspend fun historyRows(
                    threadId: String,
                    cursor: HistoryCursor,
                ): HistoryPage {
                    if (cursor.seqId >= 2L) return HistoryPage(emptyList(), cursor, false)
                    val run = runByThread.getValue(threadId)
                    val prefix = if (threadId == CHAT_PERSONAL) "1" else "2"
                    val replyId = "bbbbbbbb-bbbb-4bbb-8bbb-0000000000${prefix}1"
                    val usageId = "bbbbbbbb-bbbb-4bbb-8bbb-0000000000${prefix}2"
                    return HistoryPage(
                        listOf(
                            HistoryEvent.decode(
                                historyEventWire(
                                    replyId,
                                    1,
                                    threadId,
                                    payload = """{"content":"Reply for $threadId"}""",
                                    run = run,
                                ),
                            ),
                            HistoryEvent.decode(
                                historyEventWire(
                                    usageId,
                                    2,
                                    threadId,
                                    type = "run.completed",
                                    payload = "null",
                                    run = run,
                                ),
                            ),
                        ),
                        HistoryCursor(usageId, 2),
                        false,
                    )
                }

                override suspend fun markRead(threadId: String, throughEventId: String?) =
                    ReadState(CHAT_DATE)
            }
        val storage =
            ChatCacheStore(compose.activity.application, temporary.newFile(), Dispatchers.IO).also {
                cache = it
            }
        val lease = storage.open(fixture.identity) { true }
        val scope = CoroutineScope(Job() + Dispatchers.Main.immediate)
        val model =
            ConversationHistoryModel(
                service,
                lease,
                scope,
                { true },
                {},
                {},
                Dispatchers.IO,
                runUsageService = { threadId, runIds ->
                    usageReads += threadId to runIds
                    val total = creditsByThread.getValue(threadId)
                    runIds.associateWith {
                        SettledRunUsage(CanonicalInteger1, total, CHAT_DATE, emptyList())
                    }
                },
            )
        val threads =
            Json.decodeFromString<ChatArchive>(
                    """{"chatThreads":[
                    {"id":"$CHAT_PERSONAL","projectId":null,"title":"First","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null},
                    {"id":"$CHAT_IN_PROJECT","projectId":null,"title":"Second","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null}
                    ]}""",
                )
                .chatThreads
        val activeThreadId = mutableStateOf(CHAT_PERSONAL)
        val visible = mutableStateOf(true)
        try {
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
            compose.waitUntilExactlyOneExists(hasText("11"), 10_000)
            compose.onNode(hasContentDescription("Credit usage")).performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("conversation_credit_usage_panel"), 10_000)

            compose.runOnIdle { visible.value = false }
            compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()
            compose.runOnIdle { visible.value = true }
            compose.onNodeWithTag("conversation_credit_usage_panel").assertDoesNotExist()

            compose.runOnIdle {
                activeThreadId.value = CHAT_IN_PROJECT
                model.open(threads[1])
            }
            compose.waitUntilExactlyOneExists(hasText("29"), 10_000)
            assertTrue(usageReads.any { it == (CHAT_IN_PROJECT to listOf("run-project")) })
        } finally {
            compose.runOnIdle {
                model.close()
                scope.cancel()
                lease.close()
            }
        }
    }
}
