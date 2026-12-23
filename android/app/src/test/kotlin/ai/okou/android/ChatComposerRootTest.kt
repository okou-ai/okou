package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerPersistence
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.OkouComposerSurfaceDefaults
import ai.okou.android.chat.PendingText
import ai.okou.android.chat.RunControlPhase
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.plainDraftDocument
import ai.okou.android.chat.plainText
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.preferences.MemberPreferences
import android.app.Activity
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentDialog
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.width
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

open class ComposerRootApplication : TestOkouApplication() {
    lateinit var fixture: ComposerApiFixture
    lateinit var cacheSnapshot: ChatCacheSnapshot
    val contextGate = CountDownLatch(1)
    val sendGate = CountDownLatch(1)
    var preferencesResponse = CompletableDeferred(Unit)
    val journalDirectory by lazy { noBackupFilesDir.resolve("composer-root-${UUID.randomUUID()}") }

    override fun onCreate() {
        fixture = ComposerApiFixture()
        fixture.beforeContextReturn = { contextGate.await() }
        fixture.beforeSendReturn = { sendGate.await() }
        chatService = fixture.service
        composerService = fixture.service
        workflows = fixture.service.workflowService
        controlService = fixture.service
        journalStore = ComposerJournalStore(this, journalDirectory)
        cacheSnapshot = ChatCacheSnapshot(noBackupFilesDir.resolve("chat-list"), chatCache)
        super.onCreate()
    }

    override fun createWorkspaceSession(
        identity: WorkspaceIdentity,
        tokens: WorkspaceTokenProvider,
    ): WorkspaceSession {
        val service = super.createWorkspaceSession(identity, tokens)
        return object : WorkspaceSession by service {
            override suspend fun preferences(): MemberPreferences {
                preferencesResponse.await()
                return service.preferences()
            }
        }
    }
}

open class DraftModelRootApplication : ComposerRootApplication() {
    internal lateinit var modelFixture: DefaultModelApiFixture

    override fun onCreate() {
        super.onCreate()
        modelFixture = DefaultModelApiFixture(fixture.chats)
        recoveryService = fixture.service
    }
}

internal abstract class ChatComposerRootTestFixture : MainActivityFixture() {
    protected var editorJob: Job? = null
        private set

    protected var listJob: Job? = null
        private set

    protected var historyJob: Job? = null
        private set

    protected var editor: ChatComposerModel? = null
        private set

    protected var replacement: ActivityScenario<MainActivity>? = null
    protected var cleanupApplication: ComposerRootApplication? = null

    protected fun openPersonalChat(capture: Boolean = true) {
        (compose.activity.application as ComposerRootApplication).contextGate.countDown()
        awaitLabel("Personal chat").performClick()
        if (capture) captureOwners()
    }

    protected fun messageText(eventId: String, text: String) =
        unmergedNode(hasText(text) and inTag("message_$eventId"))

    protected fun messageDelivery(eventId: String, status: String) =
        unmergedNode(
            stateDesc(status) and inTag("message_$eventId"),
        )

    /** The sending mark waits until a send turns out to be slow. */
    protected fun assertSlowSendShown(eventId: String) {
        compose.mainClock.advanceTimeBy(OkouMotion.sendingIndicatorDelayMillis + 100L)
        messageDelivery(eventId, "Sending…").assertIsDisplayed()
    }

    protected fun awaitConversation(condition: () -> Boolean) =
        compose.waitUntil(10_000) {
            // Drive composition and Main-looper HTTP completions before reading the fixture.
            compose.onAllNodesWithTag("conversation").fetchSemanticsNodes()
            condition()
        }

    protected fun captureOwners(activity: MainActivity = compose.activity): Unit =
        compose.runOnIdle {
            val state = activity.sessionModel().uiState.value
            val opened = state.opening as? OpeningWorkspace.Authorized
            val composer = checkNotNull(state.ready?.composer ?: opened?.composer)
            val chats = checkNotNull(state.ready?.chats ?: opened?.chats)
            editorJob = composer.viewModelScope.coroutineContext[Job]
            editor = composer
            listJob = chats.viewModelScope.coroutineContext[Job]
            val history = checkNotNull(state.ready?.history ?: opened?.history)
            historyJob = history.viewModelScope.coroutineContext[Job]
        }

    @After
    fun close() {
        val app = cleanupApplication ?: compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        app.sendGate.countDown()
        runAllCleanups(
            { replacement?.close() },
            { compose.activityRule.scenario.close() },
            {
                compose.waitUntil(10_000) {
                    // Finish cancellation callbacks on Robolectric's paused Main looper.
                    shadowOf(Looper.getMainLooper()).idle()
                    editorJob?.isCompleted != false &&
                        listJob?.isCompleted != false &&
                        historyJob?.isCompleted != false
                }
            },
            { runBlocking { checkNotNull(app.journalStore).close() } },
            { app.fixture.close() },
            { app.cacheSnapshot.restore() },
        )
    }
}

internal fun ChatComposerRootTestFixture.input() = tag("message_input")

internal fun ChatComposerRootTestFixture.sendButton() = desc("Send")

internal fun ChatComposerRootTestFixture.clickPickerBack() =
    node(hasContentDescription("Back") and inTag("model-picker")).performClick()

internal fun ChatComposerRootTestFixture.dismissSheet() =
    node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
        .performSemanticsAction(SemanticsActions.Dismiss)

internal fun ChatComposerRootTestFixture.pressDialogBack() = compose.runOnIdle {
    val dialog = ShadowDialog.getLatestDialog() as ComponentDialog
    dialog.onBackPressedDispatcher.onBackPressed()
}

internal fun ChatComposerRootTestFixture.readySession(activity: MainActivity = compose.activity) =
    compose.runOnIdle {
        checkNotNull(activity.sessionModel().uiState.value.ready)
    }

/** The open composer's model control, which names the chosen model in its state. */
internal fun modelMark(label: String) =
    hasTestTag("composer-model") and
        SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, label)

/** The open model sheet's row, which names the chosen model. */
internal fun modelRow(label: String) = hasTestTag("chat-model-list") and hasText(label)

/** Opens the model list and picks [label], which returns to the settings page. */
internal fun ChatComposerRootTestFixture.chooseModel(label: String) {
    val row = hasTestTag("chat-model-list") and isEnabled()
    waitExists(row)
    node(row).performClick()
    val choice = hasText(label) and isSelectable() and inTag("model-picker")
    waitExists(choice)
    node(choice).performScrollTo().performClick()
    waitExists(modelRow(label))
}

/** Picks [option] in the value menu of the row with [tag]. */
internal fun ChatComposerRootTestFixture.chooseValue(tag: String, option: String) {
    waitExists(hasTestTag(tag))
    tag(tag).performClick()
    val item = hasText(option) and hasAnyAncestor(isPopup())
    waitExists(item)
    node(item).performClick()
    waitGone(item)
}

private fun ChatComposerRootTestFixture.clickQueueBack(
    content: SemanticsMatcher = hasTestTag("conversation_queue"),
) = node(hasContentDescription("Back") and hasAnyAncestor(hasAnyDescendant(content))).performClick()

private fun SemanticsNodeInteraction.shown() = assertIsDisplayed()

private fun SemanticsNode.isShown() = layoutInfo.isPlaced && !boundsInRoot.isEmpty

private fun SemanticsNodeInteraction.gone() = assertDoesNotExist()

private fun ChatListApiFixture.interceptCommands(handler: (RecordedRequest) -> MockResponse?) {
    val prev = commandResponse
    commandResponse = { req -> handler(req) ?: prev(req) }
}

private fun ChatListApiFixture.interceptModelSelection(handler: (JsonObject) -> MockResponse) =
    interceptCommands { req ->
        if (req.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/model-selection") {
            handler(Json.parseToJsonElement(req.body.clone().readUtf8()).jsonObject)
        } else null
    }

private fun ChatListApiFixture.interceptPersonalRows(handler: (RecordedRequest) -> MockResponse) {
    val prev = historyRows
    historyRows = { req ->
        if (checkNotNull(req.requestUrl).pathSegments[2] != CHAT_PERSONAL) prev(req)
        else handler(req)
    }
}

private fun RecordedRequest.postChatEventBody(): JsonObject? =
    if (method == "POST" && requestUrl?.encodedPath == "/api/chat/events")
        Json.parseToJsonElement(body.clone().readUtf8()).jsonObject
    else null

private fun historyPage(rows: List<String>, req: RecordedRequest, lastId: String): MockResponse {
    val since = req.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
    return jsonResponse(
        """{"rows":[${rows.drop(since).joinToString(",")}],"cursor":{"lastEventId":"$lastId","lastSeqId":${rows.size}},"hasMore":false}""",
    )
}

private fun userEvent(id: String, seq: Long, type: String, partJson: String) =
    historyEventWire(
        id,
        seq,
        type = type,
        payload = """{"userMessage":{"version":1,"parts":[$partJson]}}""",
        run = null,
    )

private fun ActivityScenario<MainActivity>.activity(): MainActivity {
    var current: MainActivity? = null
    onActivity { current = it }
    return checkNotNull(current)
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class ComposerDraftResyncRootTest : ChatComposerRootTestFixture() {
    @Test
    fun foregroundReconnectUpdatesTheFocusedEditorWithoutReopeningTheChat() {
        val app = compose.activity.application as ComposerRootApplication
        val path = "/api/chat-threads/$CHAT_PERSONAL/draft"
        app.fixture.drafts[path] = plainDraftDocument("Original")
        openPersonalChat()
        waitExists(hasTestTag("message_input") and hasText("Original"))
        input().performClick().assertIsFocused()
        app.fixture.drafts[path] = plainDraftDocument("Edited elsewhere")
        (app.realtimeService as TestRealtimeService).invalidate()
        waitExists(hasTestTag("message_input") and hasText("Edited elsewhere"))
        input().assertIsFocused().assertTextContains("Edited elsewhere")
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w540dp-h320dp",
    application = ComposerRootApplication::class,
)
internal class ConversationPanelSendRootTest : ChatComposerRootTestFixture() {
    private val app
        get() = compose.activity.application as ComposerRootApplication

    @Test
    @Config(application = DraftModelRootApplication::class, qualifiers = "en-rUS-w1200dp-h800dp")
    fun addToChatBlocksLateContinuationAndSendButLeavesAnAcceptedContinuationAlone() {
        val remote = RecoveryApiFixture(app.fixture.chats)
        remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure("execution_timeout"))
        openPersonalChat()
        val draft = "Keep this unsent draft"
        input().performTextInput(draft)
        val resume = hasText(str(UiR.string.conversation_action_continue)) and hasClickAction()
        val options = tag("chat-options-button")
        clickBeforeNextFrame(options, awaitMatch(resume and isEnabled()), sendButton())
        awaitTagNode("chat-options-files").assertIsDisplayed()
        pressDialogBack()
        waitGone(hasTestTag("connector-sheet"))
        input().assertTextContains(draft)
        assertTrue(remote.inputs.isEmpty())

        // Reverse the order. Covering the editor must not cancel an accepted continuation.
        clickBeforeNextFrame(node(resume), options)
        awaitTagNode("chat-options-files").assertIsDisplayed()
        awaitConversation { remote.inputs.isNotEmpty() }
        pressDialogBack()
        waitGone(hasTestTag("connector-sheet"))
        input().assertTextContains(draft)
        val sent = remote.inputs.single()
        assertEquals(CHAT_PERSONAL, sent.str("threadId"))
        assertEquals("continue", sent.str("prompt"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun choosingAFileFromAReplyBlocksSendUntilThePickerReturns() {
        app.fixture.chats.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEventWire("invoice-request", 1, "Check the invoice"),
                replyEventWire(
                    "output",
                    2,
                    "[Choose file](/chats/$CHAT_PERSONAL#gmail-attachment)",
                ),
                completedEventWire(seq = 3),
            ),
        )
        openPersonalChat()
        val choose = hasTestTag("gmail-attachment-choose-file")
        val pick = awaitMatch(choose and isEnabled())
        val draft = "Keep this while choosing a file"
        input().performTextInput(draft)
        clickBeforeNextFrame(pick, sendButton())
        node(choose).assertIsNotEnabled()
        input().assertTextContains(draft)
        compose.activityRule.scenario.onActivity { activity ->
            val launch = checkNotNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals(Intent.ACTION_OPEN_DOCUMENT, launch.intent.action)
            assertTrue(
                activity.activityResultRegistry.dispatchResult(
                    launch.requestCode,
                    Activity.RESULT_CANCELED,
                    null,
                ),
            )
        }
        node(choose).assertIsEnabled()
        sendPreservedDraft(draft)
    }

    @Test
    fun openingTheQueueBlocksTheOldSendUntilTheUserReturns() {
        val id = UUID.randomUUID().toString()
        val queued = userEvent(id, 1, "input.automation", """{"type":"text","text":"Brief"}""")
        app.fixture.chats.interceptPersonalRows { historyPage(listOf(queued), it, id) }
        openPersonalChat()
        val queue = awaitTagNode("open_conversation_queue")
        awaitConversation { editor?.uiState?.value?.journal != null }
        val draft = "Send after leaving the queue"
        input().performTextInput(draft)
        clickBeforeNextFrame(queue, sendButton())
        waitTag("conversation_queue")
        clickQueueBack()
        waitGone(hasTestTag("conversation_queue"))
        sendPreservedDraft(draft)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun managingTheChatBlocksTheOldSendUntilDismissal() {
        openPersonalChat()
        awaitConversation { editor?.uiState?.value?.journal != null }
        val draft = "Send after managing this chat"
        input().performTextInput(draft)
        desc("Chat actions").performClick()
        clickBeforeNextFrame(text("Manage chat").performScrollTo(), sendButton())
        text("Rename").performScrollTo().assertIsDisplayed()
        pressDialogBack()
        waitGone(hasText("Rename"))
        sendPreservedDraft(draft)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun replyPanelsBlockSendUntilDismissed() {
        ConversationUsageApiFixture(app.fixture.chats)
        openPersonalChat()
        val usage = awaitMatch(hasContentDescription("Credit usage") and isEnabled())
        val bad = awaitMatch(hasContentDescription("Bad response") and isEnabled() and isOff())
        awaitConversation { editor?.uiState?.value?.journal != null }
        val draft = "Send after reviewing the reply"
        input().performTextInput(draft)

        clickBeforeNextFrame(usage, sendButton())
        awaitLabel("Total credits").assertIsDisplayed()
        pressDialogBack()
        waitGone(hasTestTag("conversation_credit_usage_panel"))
        input().assertTextContains(draft)
        clickBeforeNextFrame(bad, sendButton())
        waitTag("response_feedback_sheet")
        text("Cancel").performClick()
        waitGone(hasTestTag("response_feedback_sheet"))
        sendPreservedDraft(draft)
    }

    private fun sendPreservedDraft(draft: String) {
        input().assertTextContains(draft)
        assertTrue(app.fixture.requests.none { it.path == "/api/chat/events" })

        app.sendGate.countDown()
        sendButton().assertIsEnabled().performClick()
        val target = ComposerTarget(CHAT_PERSONAL)
        awaitConversation { editor?.uiState?.value?.entry(target)?.receipt != null }
        val accepted = app.fixture.inputs.values.single()
        assertEquals(CHAT_PERSONAL, accepted.str("threadId"))
        assertEquals(draft, accepted.str("prompt"))
    }
}

@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class ChatComposerRootTest : ChatComposerRootTestFixture() {
    private val rootApp: ComposerRootApplication
        get() = compose.activity.application as ComposerRootApplication

    private val draftApp: DraftModelRootApplication
        get() = compose.activity.application as DraftModelRootApplication

    private fun chooseEffort(label: String) = chooseValue("chat-model-effort", label)

    private fun chooseSpeed(label: String) = chooseValue("chat-model-speed", label)

    private fun assertEffort(label: String) {
        val _ = tag("chat-model-effort").assertTextContains(label)
    }

    private fun assertSpeed(label: String) {
        val _ = tag("chat-model-speed").assertTextContains(label)
    }

    private fun assertModel(label: String) {
        val _ = tag("chat-model-list").assertTextContains(label)
    }

    private fun openModelPicker() {
        // The one-line composer keeps the mark composed but not placed.
        if (compose.onAllNodesWithTag("composer-model").fetchSemanticsNodes().none { it.isShown() })
            input().performClick()
        val mark = hasTestTag("composer-model") and isEnabled()
        waitExists(mark)
        node(mark).performClick()
        waitExists(hasTestTag("model-picker"))
    }

    private fun closeModelPicker() {
        clickPickerBack()
        waitGone(hasTestTag("model-picker"))
    }

    private fun sendNewChat(
        prompt: String,
        waitForInput: Boolean = true,
        checkEnabled: Boolean = true,
    ): PendingText {
        val app = rootApp
        text("New Message").performClick()
        captureOwners()
        awaitConversation { editor?.uiState?.value?.journal != null }
        input().performTextInput(prompt)
        val send = sendButton()
        if (checkEnabled) send.assertIsEnabled()
        send.performClick()
        if (waitForInput) awaitConversation { app.fixture.inputs.size == 1 }
        else {
            tag("conversation").shown()
            awaitConversation {
                app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
            }
        }
        return checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
    }

    private fun receiptFor(threadId: String) =
        editor?.uiState?.value?.entry(ComposerTarget(threadId))?.receipt

    private fun awaitDurable(extra: (ComposerState) -> Boolean = { true }) = awaitConversation {
        editor?.uiState?.value?.let {
            it.persistence == ComposerPersistence.Durable && extra(it)
        } == true
    }

    private fun assertSending(eventId: String, shown: Boolean = true) {
        if (shown) assertSlowSendShown(eventId) else messageDelivery(eventId, "Sending…").gone()
    }

    private fun closeActivityAndJournal(
        app: ComposerRootApplication,
        beforeStoreClose: () -> Unit = {},
    ) {
        compose.activityRule.scenario.close()
        waitMainIdle {
            editorJob?.isCompleted == true &&
                listJob?.isCompleted == true &&
                historyJob?.isCompleted == true
        }
        beforeStoreClose()
        runBlocking { checkNotNull(app.journalStore).close() }
    }

    private fun launchReplacement(app: ComposerRootApplication) =
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).also {
            replacement = it
        }

    private fun refreshDefaultModel(configure: () -> Unit) {
        val defaultModel = readySession().settings.defaultModel
        compose.runOnIdle {
            defaultModel.foreground(false)
            configure()
            defaultModel.foreground(true)
        }
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun effortEditsPreserveUltrafastOnlyWhileTheSelectedModelOffersIt() {
        val app = draftApp
        app.contextGate.countDown()
        app.modelFixture.gptFastAvailable = false
        app.modelFixture.gptUltrafastAvailable = true
        waitExists(hasText("Personal chat"))
        val ready = readySession()
        val tail = app.fixture.chats.rowEventTail()
        fun addChange(seq: Long, kind: String, field: String, value: String) {
            val fields =
                Json.parseToJsonElement(
                        chatEventWire(UUID.randomUUID().toString(), seq, kind = kind),
                    )
                    .jsonObject
            tail += seq to JsonObject(fields + (field to JsonPrimitive(value))).toString()
        }
        addChange(24, "model_selection_updated", "selectedModel", "gpt-test")
        addChange(25, "service_tier_updated", "serviceTier", "ultrafast")
        compose.runOnIdle { ready.chats.refresh() }
        awaitConversation {
            ready.chats.uiState.value.confirmedThreads
                .firstOrNull { it.id == CHAT_PERSONAL }
                ?.serviceTier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
        }
        val writes = ConcurrentLinkedQueue<JsonObject>()
        app.fixture.chats.interceptModelSelection { body ->
            writes += body
            MockResponse().setResponseCode(204)
        }
        text("Personal chat").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        openModelPicker()
        waitExists(modelRow("GPT 5.6 Sol"))
        waitExists(hasTestTag("chat-model-effort"))
        waitGone(hasTestTag("chat-model-speed"))
        fun assertEffortWrite(
            label: String,
            n: Int,
            effort: String,
            preservedMessage: String? = null,
        ) {
            chooseEffort(label)
            awaitConversation { writes.size == n }
            val write = writes.last()
            assertEquals(effort, write.str("reasoningEffort"))
            if (preservedMessage == null) assertEquals(JsonNull, write.getValue("codexServiceTier"))
            else assertTrue("$preservedMessage: $write", "codexServiceTier" !in write)
        }
        assertEffortWrite("High", 1, "high", preservedMessage = "Eligible Ultrafast was cleared")
        fun offerOnly(tier: ChatArchiveChatThreadsItemServiceTier) {
            val ultrafast = tier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
            refreshDefaultModel {
                app.modelFixture.gptUltrafastAvailable = ultrafast
                app.modelFixture.gptFastAvailable = !ultrafast
            }
            val speed = hasTestTag("chat-model-speed")
            if (ultrafast) waitGone(speed) else waitExists(speed)
        }
        offerOnly(ChatArchiveChatThreadsItemServiceTier.PRIORITY)
        assertEffortWrite("Medium", 2, "medium")
        // The server can have a newer speed while Android still shows Standard.
        offerOnly(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST)
        assertEffortWrite(
            "High",
            3,
            "high",
            preservedMessage = "An effort edit from Standard sent a speed",
        )
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun conversationModelUpdatesImmediatelyAndSendUsesServerSettings() {
        val app = draftApp
        app.modelFixture.gptFastMultiplier = 2.75
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        val requestGate = LatchGate()
        val releaseUncertainSave = CountDownLatch(1)
        val requests = ConcurrentLinkedQueue<JsonObject>()
        app.fixture.chats.interceptModelSelection { body ->
            requests += body
            val attempt = requests.size
            if (attempt == 2 || attempt == 6) {
                jsonResponse("""{"code":"BAD_REQUEST","message":"Unavailable"}""")
                    .setResponseCode(400)
            } else {
                when (attempt) {
                    1 -> {
                        requestGate.hold()
                    }
                    4 -> releaseUncertainSave.await()
                }
                MockResponse().setResponseCode(204).apply {
                    if (attempt == 4) setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            }
        }
        withTouchMode(false) {
            releaseLatches(requestGate.release, releaseUncertainSave) {
                awaitLabel("Personal chat").performClick()
                waitExists(hasTestTag("message_input") and isEnabled())
                input().performTextInput("Preserve this draft")
                openModelPicker()
                val fast = tag("chat-model-speed")
                val picker = tag("model-picker")
                val saving = hasText("Saving…")
                assertModel("Okou")
                fast.gone()
                chooseModel("GPT 5.6 Sol")
                assertSpeed("Standard")
                partialText("2.75×").assertExists()
                assertTrue(requestGate.started.await(5, TimeUnit.SECONDS))
                val pickerBounds = picker.bounds()
                chooseSpeed("Fast")
                assertSpeed("Fast")
                chooseEffort("High")
                assertEffort("High")
                assertEquals(1, requests.size)
                node(saving).gone()
                assertEquals(pickerBounds, picker.bounds())
                closeModelPicker()
                input().assertTextContains("Preserve this draft")
                sendButton().assertIsEnabled().performClick()
                awaitConversation { app.fixture.inputs.isNotEmpty() }
                val sent = app.fixture.inputs.values.single()
                assertEquals(CHAT_PERSONAL, sent.str("threadId"))
                assertEquals("Preserve this draft", sent.str("prompt"))
                assertTrue(sent.keys.none { it in setOf("inputModel", "model", "runOptions") })
                assertEquals(1, requests.size)
                val saveFailure = hasText("Couldn’t save the model change for this chat.")
                val unconfirmed = hasText("Couldn’t confirm the model change for this chat.")
                val saveNotice = saveFailure or unconfirmed
                val inPicker = inTag("model-picker")
                val inFeedback = inTag("conversation_feedback")
                fun waitSingleNotice(message: SemanticsMatcher, host: SemanticsMatcher) {
                    waitExists(message and host)
                    compose.onAllNodes(saveNotice).assertCountEquals(1)
                }
                openModelPicker()
                requestGate.release.countDown()
                waitSingleNotice(saveFailure, inPicker)
                waitExists(hasTestTag("chat-model-speed") and hasText("Standard"))
                assertModel("GPT 5.6 Sol")
                assertEffort("High")
                node(
                        SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                            inPicker and
                            hasAnyDescendant(saveFailure),
                    )
                    .performSemanticsAction(SemanticsActions.Dismiss)
                waitGone(saveNotice)
                assertEquals(3, requests.size)
                chooseSpeed("Fast")
                assertSpeed("Fast")
                awaitConversation { requests.size == 4 }
                assertEquals("fast", requests.elementAt(3).str("codexServiceTier"))
                closeModelPicker()
                releaseUncertainSave.countDown()
                waitSingleNotice(unconfirmed, inFeedback)
                text("Try again").gone()
                waitGone(saveNotice)
                openModelPicker()
                assertSpeed("Standard")
                assertModel("GPT 5.6 Sol")
                assertEffort("High")
                assertEquals(4, requests.size)
                fast.focusAndAssert().assertIsFocused()
                refreshDefaultModel { app.modelFixture.gptFastAvailable = false }
                waitGone(hasTestTag("chat-model-speed"))
                waitExists(hasTestTag("chat-model-list") and isFocused())
                chooseEffort("Medium")
                assertEffort("Medium")
                awaitConversation { requests.size == 5 }
                waitGone(saving)
                assertEquals(JsonNull, requests.first().getValue("codexServiceTier"))
                val tierWrite = requests.elementAt(1)
                assertEquals("fast", tierWrite.str("codexServiceTier"))
                assertTrue("reasoningEffort" !in tierWrite)
                val effortWrite = requests.elementAt(2)
                assertEquals("high", effortWrite.str("reasoningEffort"))
                assertTrue("codexServiceTier" !in effortWrite)
                val unsupportedTierWrite = requests.elementAt(4)
                assertEquals("medium", unsupportedTierWrite.str("reasoningEffort"))
                assertEquals(JsonNull, unsupportedTierWrite.getValue("codexServiceTier"))
                assertTrue(app.fixture.created.isEmpty())
                assertTrue(app.modelFixture.writes.isEmpty())
                waitGone(saveNotice)
                chooseEffort("High")
                waitSingleNotice(saveFailure, inPicker)
                assertEffort("Medium")
                // Drive each transition without consuming the notice's accessible timeout.
                compose.mainClock.autoAdvance = false
                try {
                    clickPickerBack()
                    advance(500)
                    node(saveFailure and inFeedback).shown()
                    compose.onAllNodes(saveNotice).assertCountEquals(1)
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
        }
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun newChatUsesItsDraftModelAndAdvancedOptionsOnFirstSend() {
        val app = draftApp
        app.modelFixture.gptFastMultiplier = 2.75
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            text("New Message").performClick()
            val editor = input()
            editor.performTextInput("Use my draft model")
            editor.assertIsFocused()
            waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
            openModelPicker()
            val fast = tag("chat-model-speed")
            assertModel("GPT 5.6 Sol")
            partialText("2.75×").assertExists()
            assertSpeed("Standard")
            chooseSpeed("Fast")
            assertSpeed("Fast")
            chooseModel("Claude Sonnet 5")
            assertEffort("High")
            fast.gone()
            chooseModel("GPT 5.6 Sol")
            assertSpeed("Standard")
            chooseEffort("High")
            chooseSpeed("Fast")
            closeModelPicker()
            editor.assertIsFocused().assertTextContains("Use my draft model")
            node(modelMark("GPT 5.6 Sol")).shown()
        }
        sendButton().performClick()
        awaitConversation { app.fixture.inputs.isNotEmpty() }
        val req = app.fixture.created.single()
        assertEquals("gpt-test", req["model"]?.jsonPrimitive?.content)
        assertEquals("high", req["reasoningEffort"]?.jsonPrimitive?.content)
        assertEquals("priority", req["serviceTier"]?.jsonPrimitive?.content)
        assertTrue(app.modelFixture.writes.isEmpty())
    }

    @Test
    @Config(application = HeldModelDefaultApplication::class)
    fun switchingToAutoHidesTheModelMarkWhenNamedModelsAreUnavailable() {
        val app = compose.activity.application as HeldModelDefaultApplication
        cleanupApplication = app
        app.contextGate.countDown()
        app.modelFixture.planRestricted = true
        val attention = modelMark("GPT 5.6 Sol, Model settings need attention")
        releaseLatches(app.releaseDefault) {
            awaitConversation { app.defaultRequested.count == 0L }
            app.modelFixture.beforeCatalogReturn = null
            text("New Message").performClick()
            input().performClick()
            // The page confirms the saved, restricted model without waiting for startup.
            waitExists(attention and isEnabled())
        }
        openModelPicker()
        tag("chat-model-list").assertTextContains("GPT 5.6 Sol").performClick()
        node(hasText("GPT 5.6 Sol") and isSelectable()).assertIsNotEnabled().assertIsSelected()
        node(hasText("Okou") and isSelectable()).performClick()
        waitExists(modelRow("Okou"))
        closeModelPicker()
        tag("composer-model").gone()
        input().shown()
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun restoredModelPickerWaitsForCatalogAndItsListFocusesTheDraftChoice() {
        val app = draftApp
        cleanupApplication = app
        app.contextGate.countDown()
        val catalogGate = LatchGate()
        withTouchMode(false) {
            try {
                val scenario = compose.activityRule.scenario
                scenario.recreate()
                text("New Message").performClick()
                captureOwners()
                openModelPicker()
                chooseModel("Claude Sonnet 5")
                awaitDurable()
                app.modelFixture.beforeCatalogReturn = {
                    catalogGate.hold()
                }
                compose.runOnIdle { compose.activity.viewModelStore.clear() }
                scenario.recreate()
                waitExists(hasTestTag("model-picker"))
                captureOwners()
                assertTrue(catalogGate.started.await(5, TimeUnit.SECONDS))
                tag("chat-model-list").gone()
                catalogGate.release.countDown()
                waitExists(modelRow("Claude Sonnet 5"))
                tag("chat-model-list").performClick()
                val claude = hasText("Claude Sonnet 5") and isSelectable()
                waitExists(claude and isFocused())
                node(claude).assertIsSelected().shown()
            } finally {
                catalogGate.release.countDown()
                app.modelFixture.beforeCatalogReturn = null
            }
        }
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun restoredDraftKeepsDisplayedEffortWithoutReopeningThePicker() {
        val app = draftApp
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        text("New Message").performClick()
        captureOwners()
        val prompt = "Send the restored model draft"
        input().performTextInput(prompt)
        openModelPicker()
        chooseModel("Claude Sonnet 5")
        chooseModel("GPT 5.6 Sol")
        assertEffort("Medium")
        closeModelPicker()
        awaitDurable()
        closeActivityAndJournal(app)
        app.journalStore = ComposerJournalStore(app, app.journalDirectory)
        val fresh = launchReplacement(app)
        text("New Message").performClick()
        waitExists(hasTestTag("message_input") and hasText(prompt))
        captureOwners(fresh.activity())
        sendButton().assertIsEnabled().performClick()
        awaitConversation { app.fixture.inputs.isNotEmpty() }
        val req = app.fixture.created.single()
        assertEquals("gpt-test", req["model"]?.jsonPrimitive?.content)
        assertEquals("medium", req["reasoningEffort"]?.jsonPrimitive?.content)
    }

    @Test
    fun unversionedJournalFallsBackSilentlyAndKeepsComposerEditableAndSendable() {
        val app = rootApp
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        text("New Message").performClick()
        input().performTextInput("Retained draft before retirement")
        captureOwners()
        waitIdle { editor?.uiState?.value?.persistence == ComposerPersistence.Durable }
        closeActivityAndJournal(app)
        val file = checkNotNull(app.journalDirectory.listFiles()).single { it.extension == "json" }
        file.writeText("{}")
        val disk = Dispatchers.IO.limitedParallelism(1)
        val read = CountDownLatch(1)
        disk.dispatch(EmptyCoroutineContext) { read.await() }
        var activity: MainActivity? = null
        val early = "Typed before local storage responded"
        releaseLatches(read) {
            app.journalStore = ComposerJournalStore(app, app.journalDirectory, disk)
            val fresh = launchReplacement(app)
            text("New Message").performClick()
            activity = fresh.activity()
            captureOwners(checkNotNull(activity))
            input().assertIsEnabled().performTextInput(early)
            input().assertTextContains(early)
            assertEquals(null, editor?.uiState?.value?.journal)
            assertEquals("{}", file.readText())
        }
        awaitDurable { it.canSend(ComposerTarget()) }
        input().assertTextContains(early)
        sendButton().assertIsEnabled()
        text(app.getString(UiR.string.okou_retry)).gone()
        val warming = readySession(checkNotNull(activity)).entries.warming
        clickBack()
        // Returning to the list restores the reads used by history warming.
        waitIdle { warming.state.value.phase == ChatReadPhase.Ready }
        assertEquals(0, app.fixture.chats.readRequests.get())
        text("Personal chat").performClick()
        awaitLabel("No messages yet").assertExists()
        val input = input().assertIsEnabled()
        val mic = desc(app.getString(R.string.voice_record)).shown().assertIsEnabled()
        // Focus opens the surface; Send waits beside the microphone, and typing enables it without
        // moving either or changing the editor's width.
        input.performSemanticsAction(SemanticsActions.RequestFocus)
        input.assertIsFocused()
        mic.shown()
        val emptyWidth = input.bounds().width
        val send = sendButton()
        send.shown().assertIsNotEnabled()
        val micBounds = mic.bounds()
        // Block AtomicFile from creating either a journal or its temporary file.
        val directory = app.journalDirectory
        val saved = directory.resolveSibling(directory.name + "-saved")
        assertTrue(directory.renameTo(saved))
        directory.writeText("storage unavailable")
        try {
            val prompt = "Sent with failed local draft storage"
            input.performTextInput(prompt)
            input.assertTextContains(prompt)
            assertEquals(micBounds, mic.shown().bounds())
            assertEquals(emptyWidth, input.bounds().width)
            text(app.getString(UiR.string.okou_retry)).gone()
            send.assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            assertEquals(prompt, app.fixture.inputs.values.single().str("prompt"))
        } finally {
            assertTrue(directory.delete())
            assertTrue(saved.renameTo(directory))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w540dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortConversationKeepsSpaceForTheTranscriptWhenTheDraftGrows() {
        val app = rootApp
        openPersonalChat()
        val input = input().assertIsEnabled()
        val transcript = tag("conversation").shown()
        val saving = hasText("Saving draft on this device…") or hasText("Syncing draft…")
        fun enterDraft(text: String) {
            input.performTextReplacement(text)
            compose.waitUntil(10_000) {
                !hasAny(saving) &&
                    app.fixture.drafts["/api/chat-threads/$CHAT_PERSONAL/draft"]?.plainText() ==
                        text
            }
        }
        enterDraft("First line")
        val initialBounds = transcript.bounds()
        val draft = "First line\nSecond line\nThird line\nFinal line"
        enterDraft(draft)
        val finalBounds = transcript.shown().bounds()
        assertEquals(initialBounds.bottom - initialBounds.top, finalBounds.bottom - finalBounds.top)
        val editor = input.fetchSemanticsNode().config
        assertEquals(draft, editor[SemanticsProperties.InputText].text)
        assertEquals(
            "First line Second line Third line Final line",
            editor[SemanticsProperties.EditableText].text,
        )
        sendButton().shown().assertIsEnabled()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ordinaryComposerOpensToTwoLinesAndPadsMultilineGrowth() {
        openPersonalChat()
        val editor = hasTestTag("message_input") and isEnabled()
        val input = awaitMatch(editor)
        val card = tag("chat_input_card")
        // With text the surface opens (iOS): 17 dp above the text, the 62 dp toolbar row below,
        // and room for two lines even when the draft has one.
        val surfaceChrome =
            OkouComposerSurfaceDefaults.OpenTop + OkouComposerSurfaceDefaults.OpenBottom
        val lineHeight = with(compose.density) { 24.sp.toDp() }
        input.performTextReplacement("First line")
        val single = card.bounds()
        assertEquals((lineHeight * 2 + surfaceChrome).value, (single.bottom - single.top).value, 1f)
        for ((draft, lines) in
            listOf(
                "First line\nSecond line" to 2,
                "The message wraps onto a second visible line in the composer." to 2,
                "First line\nSecond line\nThird line" to 3,
            )) {
            input.performTextReplacement(draft)
            val layouts = mutableListOf<TextLayoutResult>()
            input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(draft, it(layouts))
            }
            val text = layouts.single()
            assertEquals(draft, draft, text.layoutInput.text.text)
            assertEquals(draft, lines, text.lineCount)
            // Trimming the font's outer leading can make two lines shorter than the open minimum.
            val contentHeight = with(compose.density) { text.size.height.toDp() }
            val expected = maxOf(lineHeight * 2, contentHeight) + surfaceChrome
            val grown = card.bounds()
            assertEquals(draft, expected.value, (grown.bottom - grown.top).value, 1f)
            assertEquals(draft, single.bottom, grown.bottom)
            assertEquals(draft, single.left, grown.left)
            assertEquals(draft, single.right, grown.right)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h520dp")
    fun earlierRepliesExpandBelowTheSummaryWithoutMovingIt() {
        val app = rootApp
        val earlier = "The website copy is checked."
        val lastParagraph = "Record the final decisions in the release notes."
        val latest =
            "The release materials are ready.\n\n" +
                "The website and email are confirmed. Two checks remain before launch.\n\n" +
                "Please share the updated checklist with all channel owners.\n\n" +
                lastParagraph
        fun id(seq: Long) = "50624000-0000-4000-8000-${seq.toString().padStart(12, '0')}"
        fun reply(seq: Long, text: String) = replyEventWire(id(seq), seq, text)
        val rows =
            listOf(
                reply(1, "$earlier\n\nUse the approved release links."),
                reply(2, "The email draft is checked."),
                reply(3, latest),
                completedEventWire(id(4), 4),
            )
        app.fixture.chats.historyCatchUp = { MockResponse().setResponseCode(503) }
        app.fixture.chats.historyRows = { req -> historyPage(rows, req, id(4)) }
        openPersonalChat()
        val summary = tag("conversation_reply_summary")
        waitTag("conversation_reply_summary", 5_000)
        compose.waitUntil("latest conversation is displayed", 5_000) {
            app.fixture.chats.readRequests.get() > 0
        }
        // Wait for the independently laid out paragraph after Markdown rendering.
        waitExists(hasText(lastParagraph), 5_000)
        val resting = summary.shown().bounds()
        summary.performClick()
        waitExists(hasText(earlier), 5_000)
        val expanded = summary.shown().bounds()
        assertEquals(resting.top, expanded.top)
        assertTrue(text(earlier).shown().bounds().top >= expanded.bottom)
        summary.performClick()
        waitGone(hasText(earlier), 5_000)
        assertEquals(resting.top, summary.bounds().top)
    }

    @Test
    fun longDraftStaysOutOfActivityStateAndKeepsSelectionAcrossRecreation() {
        text("New Message").performClick()
        val input = input()
        val large = "Long chat draft 你好 👋 ".repeat(5_000)
        input.performTextReplacement(large)
        input.performTextInputSelection(TextRange(13, 29))
        assertEquals(TextRange(13, 29), input.selectionRange())
        // Native focus loss collapses an active selection; preserve the cursor on recreation.
        input.performTextInputSelection(TextRange(13))
        captureOwners()
        // Recreation runs the same complete Activity budget check as every Debug save.
        recreate()
        val restored = input.fetchSemanticsNode().config
        assertEquals(large, restored[SemanticsProperties.EditableText].text)
        assertEquals(TextRange(13), restored[SemanticsProperties.TextSelectionRange])
    }

    @Test
    fun firstInputIsVisibleThroughHeldSendListAndHistory() {
        val app = rootApp
        val create = CountDownLatch(1)
        val list = CountDownLatch(1)
        val history = CountDownLatch(1)
        val listStarted = CountDownLatch(1)
        val historyStarted = CountDownLatch(1)
        app.fixture.beforeCreateReturn = { create.await() }
        // Hold both ways a confirmed queue entry can replace the accepted bubble.
        app.fixture.beforeInputStatusReturn = { history.await() }
        app.fixture.chats.historyCatchUp = {
            jsonResponse("""{"events":{},"notFoundThreads":[]}""")
        }
        // A list read can see the new chat while its create response is still held.
        app.fixture.beforeListReturn = { created ->
            if (created) {
                listStarted.countDown()
                list.await()
            }
        }
        app.fixture.beforeHistoryReturn = { id ->
            if (app.fixture.created.singleOrNull()?.str("clientThreadId") == id) {
                historyStarted.countDown()
                history.await()
            }
        }
        app.contextGate.countDown()
        releaseLatches(create, list, history) {
            val prompt = "First message before the server responds"
            val pending = sendNewChat(prompt, waitForInput = false)
            messageText(pending.eventId, prompt).shown()
            assertSending(pending.eventId)
            messageText(pending.eventId, "Sending…").gone()
            assertEquals(0, app.fixture.inputs.size)
            clickBack()
            tag("chat_${pending.threadId}").gone()
            text("New Message").performClick()
            messageText(pending.eventId, prompt).shown()
            create.countDown()
            awaitConversation { app.fixture.inputs.size == 1 }
            assertSending(pending.eventId)
            val sendingBody = messageText(pending.eventId, prompt).bounds()
            app.sendGate.countDown()
            awaitConversation {
                listStarted.count == 0L && receiptFor(pending.threadId)?.eventId == pending.eventId
            }
            messageText(pending.eventId, prompt).shown()
            assertSending(pending.eventId, shown = false)
            val acceptedBody = messageText(pending.eventId, prompt).bounds()
            assertEquals(sendingBody.left, acceptedBody.left)
            assertEquals(sendingBody.right, acceptedBody.right)
            assertEquals(
                sendingBody.bottom - sendingBody.top,
                acceptedBody.bottom - acceptedBody.top,
            )
            assertEquals(1L, historyStarted.count)
            val input = input()
            val send = sendButton()
            val firstChatDraft = "Draft for the accepted chat"
            val newChatDraft = "Draft for a different new chat"
            val reopenedDraft = "Draft edited after reopening"
            input.performTextInput(firstChatDraft)
            clickBack()
            node(hasText("New Message") and !hasTestTag("chat_${pending.threadId}")).performClick()
            input.shown().performTextInput(newChatDraft)
            clickBack()
            tag("chat_${pending.threadId}").shown().performClick()
            messageText(pending.eventId, prompt).shown()
            input.shown().assertIsEnabled().assertTextContains(firstChatDraft)
            send.assertIsNotEnabled()
            input.performTextReplacement(reopenedDraft)
            list.countDown()
            awaitConversation { historyStarted.count == 0L }
            messageText(pending.eventId, prompt).shown()
            input.assertTextContains(reopenedDraft)
            send.assertIsEnabled()
            assertEquals(newChatDraft, editor?.uiState?.value?.entry(ComposerTarget())?.text)
            val historyModel = readySession().history
            history.countDown()
            awaitConversation {
                pending.eventId in historyModel.uiState.value.transcript?.pendingInputIds.orEmpty()
            }
            messageText(pending.eventId, prompt).shown()
            compose.onAllNodes(hasTestTag("message_${pending.eventId}")).assertCountEquals(1)
            tag("open_conversation_queue").gone()
            assertEquals(1, app.fixture.inputs.size)
        }
    }

    @Test
    fun pendingFirstSendStaysVisibleAcrossActivityRecreation() {
        val app = rootApp
        val create = CountDownLatch(1)
        app.fixture.beforeCreateReturn = { create.await() }
        app.contextGate.countDown()
        releaseLatches(create) {
            val prompt = "Keep the first send through recreation"
            val pending = sendNewChat(prompt, waitForInput = false, checkEnabled = false)
            recreate()
            awaitConversation {
                nodeCount(hasText(prompt)) == 1
            }
            assertSending(pending.eventId)
            app.sendGate.countDown()
            create.countDown()
            awaitConversation { app.fixture.inputs.containsKey(pending.eventId) }
            awaitConversation { receiptFor(pending.threadId)?.eventId == pending.eventId }
            assertEquals(setOf(pending.eventId), app.fixture.inputs.keys)
            assertEquals(1, app.fixture.created.size)
        }
    }

    @Test
    fun restoredAcceptedChatDeletedBeforeSnapshotDoesNotStayInTheInbox() {
        val app = rootApp
        cleanupApplication = app
        val oldList = CountDownLatch(1)
        val detail = CountDownLatch(1)
        val detailRequested = AtomicBoolean(false)
        val cursorExpired = AtomicBoolean(false)
        app.contextGate.countDown()
        releaseLatches(oldList, detail) {
            awaitTagNode("chat_$CHAT_PERSONAL").shown()
            // The provisional conversation can start a list read before its first send completes.
            app.fixture.beforeListReturn = { if (it) oldList.await() }
            val pending = sendNewChat("An accepted first send", checkEnabled = false)
            app.sendGate.countDown()
            awaitDurable { it.entry(ComposerTarget()).createdThreadId == pending.threadId }
            closeActivityAndJournal(app, beforeStoreClose = { oldList.countDown() })
            app.journalStore = ComposerJournalStore(app, app.journalDirectory)
            val list = app.fixture.chats
            val archiveUrl = list.server.url("/archive")
            list.interceptCommands { req ->
                if (
                    req.method == "GET" &&
                        req.requestUrl?.encodedPath == "/api/chat-threads/${pending.threadId}"
                ) {
                    detailRequested.set(true)
                    detail.await()
                    errorResponse("NOT_FOUND", "Chat thread not found", 404)
                } else null
            }
            list.events = { req ->
                val since = req.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull()
                if (since != null && since < 40L) {
                    cursorExpired.set(true)
                    jsonResponse("{}").setResponseCode(410)
                } else jsonResponse("""{"events":[],"hasMore":false}""")
            }
            list.snapshot = {
                jsonResponse(
                    """{"url":"$archiveUrl","expiresInSeconds":60,"latestEventId":"$HISTORY_LAST_EVENT","latestSeqId":40}""",
                )
            }
            list.archive = { jsonResponse("""{"chatThreads":[]}""") }
            val activity = launchReplacement(app).activity()
            val row = "chat_${pending.threadId}"
            awaitConversation { cursorExpired.get() }
            awaitConversation { detailRequested.get() }
            waitTag(row)
            captureOwners(activity)
            detail.countDown()
            awaitDurable {
                it.journal != null && it.entry(ComposerTarget()).createdThreadId == null
            }
            tag(row).gone()
        }
    }

    @Test
    fun firstInputKeepsItsEditorWhenTheChatRowAndHistoryArriveBeforeTheReceipt() {
        val app = rootApp
        // An in-flight list refresh can expose the row and confirm the input through history
        // even while the send response is held. Let the user edit the pending chat first.
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { if (it) check(releaseList.await(10, TimeUnit.SECONDS)) }
        app.contextGate.countDown()
        releaseLatches(releaseList, app.sendGate) {
            val prompt = "Input with a delayed receipt"
            val pending = sendNewChat(prompt)
            val ready = readySession()
            compose.waitUntil("first input is visible before list confirmation", 10_000) {
                messageText(pending.eventId, prompt).isDisplayed()
            }
            assertSending(pending.eventId)
            input().performTextInput("Keep this newer draft")
            releaseList.countDown()
            compose.runOnIdle { ready.chats.refreshList() }
            awaitConversation {
                pending.eventId in ready.history.uiState.value.transcript?.persistedIds.orEmpty()
            }
            messageText(pending.eventId, prompt).shown()
            assertSending(pending.eventId, shown = false)
            clickBack()
            text("New conversation").performClick()
            input().assertTextContains("Keep this newer draft")
            app.sendGate.countDown()
            awaitConversation { receiptFor(pending.threadId)?.eventId == pending.eventId }
            messageText(pending.eventId, prompt).shown()
            tag("open_conversation_queue").gone()
            input().assertTextContains("Keep this newer draft")
            sendButton().assertIsEnabled()
            assertEquals(1, app.fixture.inputs.size)
        }
    }

    @Test
    fun heldDefaultReadAndDisconnectedSendPreserveNavigationNewerEditingAndOriginalReceipt() {
        val app = rootApp
        text("New Message").performClick()
        input().assertIsEnabled().performTextInput("Original **message** 👋")
        sendButton().assertIsEnabled()
        captureOwners()
        clickBack()
        desc("Chats").assertExists()
        text("New Message").performClick()
        input().assertTextContains("Original **message** 👋")
        val checkGate = LatchGate()
        val historyResponse = CountDownLatch(1)
        app.fixture.beforeInputStatusReturn = {
            checkGate.hold()
        }
        // Keep history unavailable across the transition from pending to confirmed.
        app.fixture.chats.historyCatchUp = {
            jsonResponse("""{"events":{},"notFoundThreads":[]}""")
        }
        app.fixture.beforeHistoryReturn = { threadId ->
            if (
                app.fixture.created.any { it["clientThreadId"]?.jsonPrimitive?.content == threadId }
            ) {
                historyResponse.await()
            }
        }
        releaseLatches(checkGate.release, historyResponse) {
            app.fixture.disconnectSend = true
            sendButton().assertIsEnabled().performClick()
            compose.waitUntil(10_000) {
                // Drain the actual native owner as journal/HTTP completions return to Main.
                input().fetchSemanticsNode()
                app.fixture.inputs.size == 1 ||
                    editor?.uiState?.value?.persistence == ComposerPersistence.Failed
            }
            assertEquals(
                "${editor?.uiState?.value}; requests=${app.fixture.requests.map { it.path }}",
                1,
                app.fixture.inputs.size,
            )
            app.contextGate.countDown()
            val event = app.fixture.inputs.keys.single()
            compose.waitUntil("the original submitted message is displayed", 10_000) {
                messageText(event, "Original **message** 👋").isDisplayed()
            }
            input().performTextInput("Newer draft 你好")
            app.sendGate.countDown()
            awaitConversation { checkGate.started.count == 0L }
            assertSending(event)
            compose
                .onAllNodesWithText("Original **message** 👋", useUnmergedTree = true)
                .assertCountEquals(1)
            val pendingBody = messageText(event, "Original **message** 👋").bounds()

            checkGate.release.countDown()
            val thread = app.fixture.created.single().str("clientThreadId")
            awaitConversation {
                receiptFor(thread)?.disposition == TextDisposition.Queued &&
                    hasAny(hasText("New conversation"))
            }
            val confirmedBody = messageText(event, "Original **message** 👋").shown().bounds()
            assertEquals(pendingBody.left, confirmedBody.left)
            assertEquals(pendingBody.right, confirmedBody.right)
            assertSending(event, shown = false)
            text("Waiting in queue…").shown()
            tag("open_conversation_queue").gone()
            input().assertTextContains("Newer draft 你好")
            sendButton().assertIsEnabled()
            assertEquals(1, app.fixture.inputs.size)
            assertEquals(1, app.fixture.created.size)
            assertEquals(
                1,
                app.fixture.requests.count { it.requestUrl?.encodedPath == "/api/chat/events" },
            )
        }
    }

    @Test
    fun skippingAutomationTransfersFocusAndLeavesTheManualPromptInTheTranscript() {
        val app = rootApp
        val api = app.fixture.chats
        val manualId = UUID.randomUUID().toString()
        val skipId = UUID.randomUUID().toString()
        val automationId = UUID.randomUUID().toString()
        val holdHistory = AtomicBoolean(false)
        val historyRequestedGate = LatchGate()
        val skips = ConcurrentLinkedQueue<JsonObject>()
        val manualText = "Keep this manual message"
        val skipName = "Skip the morning brief"
        val workflowName = "Keep this automation"
        val queuedRows =
            listOf(
                userEvent(manualId, 1, "input.prompt", """{"type":"text","text":"$manualText"}"""),
                userEvent(
                    skipId,
                    2,
                    "input.automation",
                    """{"type":"automation","workflowName":"$skipName"}""",
                ),
                userEvent(
                    automationId,
                    3,
                    "input.automation",
                    """{"type":"automation","workflowName":"$workflowName"}""",
                ),
            )
        api.interceptPersonalRows { req ->
            val skipped = skips.toList()
            val terminalRows = skipped.mapIndexed { index, event ->
                historyEventWire(
                    event.str("clientEventId"),
                    4L + index,
                    type = "control.revoke",
                    payload = "null",
                    run = null,
                    revoke = event.str("revokesEventId"),
                )
            }
            if (holdHistory.compareAndSet(true, false)) {
                historyRequestedGate.hold()
            }
            historyPage(
                queuedRows + terminalRows,
                req,
                skipped.lastOrNull()?.str("clientEventId") ?: automationId,
            )
        }
        api.interceptCommands { req ->
            val body = req.postChatEventBody()
            if (body != null && "revokesEventId" in body) {
                skips += body
                MockResponse().setResponseCode(503)
            } else null
        }

        withTouchMode(false) {
            releaseLatches(historyRequestedGate.release) {
                app.contextGate.countDown()
                recreate()
                openPersonalChat()
                val ready = readySession()
                val history = ready.history
                awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
                messageText(manualId, manualText).shown()
                desc(str(R.string.conversation_queue_count, 2)).shown()
                tag("open_conversation_queue").performClick()
                val skipLabel = str(R.string.conversation_skip_automation)
                val skip =
                    desc("$skipLabel, $skipName")
                        .assertIsEnabled()
                        .focus(assertSuccess = false)
                        .assertIsFocused()
                holdHistory.set(true)
                compose.runOnIdle { history.refresh() }
                awaitConversation { historyRequestedGate.started.count == 0L }
                skip.performClick()
                tag("message_$skipId").gone()
                messageText(automationId, workflowName).shown()
                tag("message_$automationId").assertIsFocused()
                awaitConversation { ready.controls.uiState.value.pending.isEmpty() }
                assertEquals(skipId, skips.single().str("revokesEventId"))
                assertTrue(skipId in history.uiState.value.transcript?.pendingInputIds.orEmpty())
                messageText(automationId, workflowName).shown()
                tag("message_$automationId").assertIsFocused()
                historyRequestedGate.release.countDown()
                awaitConversation {
                    history.uiState.value.transcript?.pendingInputIds ==
                        setOf(manualId, automationId)
                }
                clickQueueBack()
                desc(str(R.string.conversation_queue_count, 1)).shown()
                tag("open_conversation_queue")
                    .focus(assertSuccess = false)
                    .assertIsFocused()
                    .press(Key.Enter)
                desc("$skipLabel, $workflowName").performClick()
                awaitConversation {
                    history.uiState.value.transcript?.pendingInputIds == setOf(manualId)
                }
                val emptyQueue = "No queued items"
                text(emptyQueue).shown()
                clickQueueBack(hasText(emptyQueue))
                tag("conversation").assertIsFocused()
                messageText(manualId, manualText).shown()
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w540dp-h320dp")
    fun switchFailureUsesTheFullScreenQueueAndKeepsItsDeadlineAfterBack() {
        val id = UUID.randomUUID().toString()
        val queued = userEvent(id, 1, "input.automation", """{"type":"text","text":"Brief"}""")
        rootApp.fixture.chats.interceptPersonalRows { historyPage(listOf(queued), it, id) }
        openPersonalChat(capture = false)
        awaitTagNode("open_conversation_queue").performClick()
        waitTag("conversation_queue")
        tapUnavailableWorkspaceNotification()
        val failure = hasText(str(R.string.auth_switch_workspace_failed))
        val inQueue = failure and inTag("queue_control_feedback")
        awaitMatch(inQueue).shown()
        compose.onAllNodes(failure).assertCountEquals(1)
        advance(2_000)
        clickQueueBack()
        node(failure and inTag("conversation_feedback")).shown()
        compose.onAllNodes(failure).assertCountEquals(1)
        advance(3_500)
        node(failure).gone()
    }

    @Test
    fun recoveredSkipFailureTakesPriorityAndMovesWithTheQueueSheet() {
        val app = rootApp
        val api = app.fixture.chats
        val queuedId = UUID.randomUUID().toString()
        val prompt = "Restore this automation trigger"
        val queued =
            userEvent(queuedId, 1, "input.automation", """{"type":"text","text":"$prompt"}""")
        val readsUnavailable = AtomicBoolean(false)
        val skips = AtomicInteger()
        val listEvents = api.rowEventTail()
        api.interceptPersonalRows { req ->
            if (readsUnavailable.get()) MockResponse().setResponseCode(400)
            else historyPage(listOf(queued), req, queuedId)
        }
        api.interceptCommands { req ->
            val body = req.postChatEventBody()
            when {
                body != null && "revokesEventId" in body -> {
                    skips.incrementAndGet()
                    readsUnavailable.set(true)
                    jsonResponse("{}").setResponseCode(201)
                }
                req.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                    listEvents.add(24L to req.rowEvent(24, CHAT_PERSONAL, "archived"))
                    MockResponse().setResponseCode(204)
                }
                req.requestUrl?.encodedPath in
                    setOf(
                        "/api/chat-threads/$CHAT_PERSONAL/mark-read",
                        "/api/chat-threads/$CHAT_PERSONAL/mark-unread",
                    ) -> MockResponse().setResponseCode(400)
                else -> null
            }
        }
        openPersonalChat(capture = false)
        val ready = readySession()
        val history = ready.history
        awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
        val transcript = tag("conversation").shown()
        val readingBounds = transcript.bounds()
        val actions = desc("Chat actions")
        actions.performClick()
        clickThrough("Manage chat", "Archive chat")
        val undo = hasText("Undo")
        waitExists(undo)
        tag("open_conversation_queue").performClick()
        val skip =
            hasContentDescription(str(R.string.conversation_skip_automation), substring = true) and
                inTag("message_$queuedId")
        node(skip).assertIsEnabled().performClick()
        awaitConversation {
            history.uiState.value.phase == HistoryPhase.Failed &&
                ready.controls.uiState.value.phases.values.singleOrNull() == RunControlPhase.Unknown
        }
        tag("message_$queuedId").gone()
        readsUnavailable.set(false)
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
        val failure = hasText(str(R.string.conversation_skip_failed))
        waitExists(failure)
        node(failure and inTag("queue_control_feedback")).shown()
        messageText(queuedId, prompt).shown()
        node(skip).assertIsEnabled()
        assertEquals(1, skips.get())
        advance(2_500)
        clickQueueBack()
        val conversationHost = inTag("conversation_feedback")
        node(failure and conversationHost).shown()
        assertEquals(readingBounds, transcript.bounds())
        node(undo).gone()
        actions.performClick()
        text("Manage chat").performClick()
        node(hasText("Mark as read") or hasText("Mark as unread")).performClick()
        awaitConversation {
            ready.chats.uiState.value.rowActionFailures.any { !it.action.updatesChat }
        }
        val secondError = hasText("Couldn’t update the read status.") and conversationHost
        node(failure).shown()
        node(secondError).gone()
        advance(2_500)
        node(failure).gone()
        node(secondError).shown()
        node(undo).gone()
        advance(5_000)
        node(secondError).gone()
        node(undo and conversationHost).shown()
        assertEquals(readingBounds, transcript.bounds())
    }

    @Test
    fun deliveredInputStatusKeepsTheBubbleWhenOlderQueuedHistoryArrives() {
        val app = rootApp
        app.contextGate.countDown()
        app.fixture.disconnectSend = true
        app.fixture.inputDisposition = "consumed"
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { if (it) releaseList.await() }
        releaseLatches(releaseList) {
            val prompt = "Already delivered to the run"
            sendNewChat(prompt)
            val (eventId, sent) = app.fixture.inputs.entries.single()
            val threadId = sent.str("threadId")
            app.sendGate.countDown()
            awaitConversation { receiptFor(threadId)?.disposition == TextDisposition.Consumed }
            messageText(eventId, prompt).shown()
            assertSending(eventId, shown = false)
            releaseList.countDown()
            val history = readySession().history
            awaitConversation {
                eventId in history.uiState.value.transcript?.pendingInputIds.orEmpty()
            }
            messageText(eventId, prompt).shown()
            tag("conversation_queue").gone()
            assertEquals(1, app.fixture.inputs.size)
        }
    }
}

private fun SemanticsNodeInteraction.focusAndAssert() =
    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
