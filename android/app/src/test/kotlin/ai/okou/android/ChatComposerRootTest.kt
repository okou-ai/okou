package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerPersistence
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.PendingText
import ai.okou.android.chat.RunControlPhase
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.plainText
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.preferences.MemberPreferences
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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

internal abstract class ChatComposerRootTestFixture {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    protected var editorJob: Job? = null
        private set

    protected var listJob: Job? = null
        private set

    protected var editor: ChatComposerModel? = null
        private set

    protected var replacement: ActivityScenario<MainActivity>? = null
    protected var cleanupApplication: ComposerRootApplication? = null

    protected fun messageText(eventId: String, text: String) =
        compose.onNode(
            hasText(text) and hasAnyAncestor(hasTestTag("message_$eventId")),
            useUnmergedTree = true,
        )

    protected fun messageDelivery(eventId: String, status: String) =
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, status) and
                hasAnyAncestor(hasTestTag("message_$eventId")),
            useUnmergedTree = true,
        )

    protected fun awaitConversation(condition: () -> Boolean) {
        compose.waitUntil(10_000) {
            // Drive composition and Main-looper HTTP completions before reading the fixture.
            compose.onAllNodesWithTag("conversation").fetchSemanticsNodes()
            condition()
        }
    }

    protected fun captureOwners(activity: MainActivity = compose.activity) {
        compose.runOnIdle {
            val state = ViewModelProvider(activity)[SessionModel::class.java].uiState.value
            val opened = state.opening as? OpeningWorkspace.Authorized
            val composer = checkNotNull(state.ready?.composer ?: opened?.composer)
            val chats = checkNotNull(state.ready?.chats ?: opened?.chats)
            editorJob = composer.viewModelScope.coroutineContext[Job]
            editor = composer
            listJob = chats.viewModelScope.coroutineContext[Job]
        }
    }

    @After
    fun close() {
        val app = cleanupApplication ?: compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        app.sendGate.countDown()
        val failures = mutableListOf<Throwable>()
        for (cleanup in
            listOf<() -> Unit>(
                { replacement?.close() },
                { compose.activityRule.scenario.close() },
                {
                    compose.waitUntil(10_000) {
                        // Finish cancellation callbacks on Robolectric's paused Main looper.
                        shadowOf(Looper.getMainLooper()).idle()
                        editorJob?.isCompleted != false && listJob?.isCompleted != false
                    }
                },
                { runBlocking { checkNotNull(app.journalStore).close() } },
                { app.fixture.close() },
                { app.cacheSnapshot.restore() },
            )) {
            runCatching(cleanup).onFailure(failures::add)
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

private fun ChatComposerRootTestFixture.tag(name: String) = compose.onNodeWithTag(name)

private fun ChatComposerRootTestFixture.text(value: String, sub: Boolean = false) =
    compose.onNodeWithText(value, substring = sub)

private fun ChatComposerRootTestFixture.desc(value: String) =
    compose.onNodeWithContentDescription(value)

private fun ChatComposerRootTestFixture.node(m: SemanticsMatcher) = compose.onNode(m)

private fun ChatComposerRootTestFixture.waitExists(m: SemanticsMatcher, ms: Long = 8_000) =
    compose.waitUntilExactlyOneExists(m, ms)

private fun ChatComposerRootTestFixture.waitGone(m: SemanticsMatcher, ms: Long = 8_000) =
    compose.waitUntilDoesNotExist(m, ms)

private fun ChatComposerRootTestFixture.input() = tag("message_input")

private fun ChatComposerRootTestFixture.sendButton() = desc("Send")

private fun ChatComposerRootTestFixture.clickBack() = desc("Back").performClick()

private fun ChatComposerRootTestFixture.clickPickerBack() =
    node(hasContentDescription("Back") and inTag("model-picker")).performClick()

private fun ChatComposerRootTestFixture.dismissSheet() =
    node(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
        .performSemanticsAction(SemanticsActions.Dismiss)

private fun ChatComposerRootTestFixture.readySession(activity: MainActivity = compose.activity) =
    compose.runOnIdle {
        checkNotNull(ViewModelProvider(activity)[SessionModel::class.java].uiState.value.ready)
    }

private fun inTag(name: String) = hasAnyAncestor(hasTestTag(name))

private fun withNonTouchMode(block: () -> Unit) {
    val inst = InstrumentationRegistry.getInstrumentation()
    inst.setInTouchMode(false)
    try {
        block()
    } finally {
        inst.resetInTouchMode()
    }
}

private fun withLatches(vararg latches: CountDownLatch, block: () -> Unit) {
    try {
        block()
    } finally {
        latches.forEach(CountDownLatch::countDown)
    }
}

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.shown() = assertIsDisplayed()

private fun SemanticsNodeInteraction.gone() = assertDoesNotExist()

private fun SemanticsNodeInteraction.focusAndAssert() =
    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }

private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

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

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp",
    application = ComposerRootApplication::class,
)
internal class NewChatComposerContinuityTest : ChatComposerRootTestFixture() {
    @Test
    fun selectionFromThePreviousFramePreservesAReplacedDraft() {
        text("New chat").performClick()
        val input = input()
        input.performTextReplacement("Earlier text")
        captureOwners()
        val select =
            checkNotNull(input.fetchSemanticsNode().config[SemanticsActions.SetSelection].action)
        val target = ComposerTarget()
        val composer = checkNotNull(editor)
        compose.runOnIdle {
            composer.edit(target, "Restored draft")
            assertTrue(select(1, 1, false))
            assertEquals("Restored draft", composer.uiState.value.entry(target).text)
        }
        input.assertTextContains("Restored draft")
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun nextDraftStaysEditableUntilTheAcceptedChatAppearsInTheList() {
        val app = compose.activity.application as ComposerRootApplication
        val listRequested = CountDownLatch(1)
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { created ->
            if (created) {
                listRequested.countDown()
                releaseList.await()
            }
        }
        app.contextGate.countDown()
        withLatches(releaseList) {
            text("New chat").performClick()
            val input = input().shown()
            val send = sendButton()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }

            val selector = hasTestTag("chat-model-selector")
            val auto = selector and hasContentDescription("Model, Okou")
            waitExists(selector and hasContentDescription("Model, GPT 5.6 Sol") and isEnabled())
            node(selector).performClick()
            val picker = hasTestTag("model-picker")
            waitExists(picker)
            node(hasText("Okou") and hasAnyAncestor(picker)).performClick()
            clickPickerBack()
            waitGone(picker)
            node(auto).assertIsEnabled()

            val first = "The first message"
            val next = "Draft while sending"
            val updated = "Draft after receipt"
            input.performTextInput(first)
            send.assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            messageDelivery(pending.eventId, "Sending…").shown()
            node(auto).assertIsNotEnabled()
            desc(app.getString(R.string.voice_record)).shown().assertIsEnabled()
            input.shown().assertIsEnabled().performTextReplacement(next)
            send.assertIsNotEnabled()

            app.sendGate.countDown()
            awaitConversation {
                listRequested.count == 0L &&
                    editor?.uiState?.value?.entry(ComposerTarget())?.createdThreadId ==
                        pending.threadId
            }
            messageDelivery(pending.eventId, "Sending…").gone()
            messageText(pending.eventId, first).shown()
            // Keep the accepted chat's submitted override visible and disabled until list sync.
            node(auto).shown().assertIsNotEnabled()
            tag("chat-options-button").performClick()
            val row = hasTestTag("chat-options-model")
            waitExists(row)
            node(row).shown().assertIsNotEnabled().assertTextContains("Okou")
            node(row and hasText("GPT 5.6 Sol")).gone()
            dismissSheet()
            waitGone(row)
            input.shown().assertIsEnabled().assertTextContains(next)
            send.assertIsNotEnabled()
            input.performTextReplacement(updated)
            assertEquals(
                updated,
                editor?.uiState?.value?.entry(ComposerTarget(pending.threadId))?.text,
            )

            releaseList.countDown()
            waitExists(hasText("New conversation"), 10_000)
            waitExists(auto and isEnabled())
            input.shown().assertIsEnabled().assertTextContains(updated)
            send.assertIsEnabled()
            assertEquals(1, app.fixture.created.size)
            assertEquals(1, app.fixture.inputs.size)
        }
    }
}

@RunWith(RobolectricTestRunner::class)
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

    private fun setReasoningEffort(position: Float) {
        desc("Reasoning effort").performSemanticsAction(SemanticsActions.SetProgress) {
            assertTrue(it(position))
        }
    }

    private fun assertReasoningEffort(label: String) =
        assertEquals(
            label,
            desc("Reasoning effort")
                .fetchSemanticsNode()
                .config[SemanticsProperties.StateDescription],
        )

    private fun openModelPicker() {
        tag("chat-options-button").performClick()
        val modelRow = hasTestTag("chat-options-model") and isEnabled()
        waitExists(modelRow)
        node(modelRow).performClick()
    }

    private fun closeModelPicker() {
        clickPickerBack()
        dismissSheet()
    }

    private fun openPersonalChat(capture: Boolean = true) {
        rootApp.contextGate.countDown()
        waitExists(hasText("Personal chat"), 10_000)
        text("Personal chat").performClick()
        if (capture) captureOwners()
    }

    private fun sendNewChat(
        prompt: String,
        waitForInput: Boolean = true,
        checkEnabled: Boolean = true,
    ): PendingText {
        val app = rootApp
        text("New chat").performClick()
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
        val node = messageDelivery(eventId, "Sending…")
        if (shown) node.shown() else node.gone()
    }

    private fun clickQueueBack(content: SemanticsMatcher = hasTestTag("conversation_queue")) =
        node(hasContentDescription("Back") and hasAnyAncestor(hasAnyDescendant(content)))
            .performClick()

    private fun closeActivityAndJournal(
        app: ComposerRootApplication,
        beforeStoreClose: () -> Unit = {},
    ) {
        compose.activityRule.scenario.close()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            editorJob?.isCompleted == true && listJob?.isCompleted == true
        }
        beforeStoreClose()
        runBlocking { checkNotNull(app.journalStore).close() }
    }

    private fun launchReplacement(app: ComposerRootApplication) =
        ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java)).also {
            replacement = it
        }

    private fun refreshDefaultModel(configure: () -> Unit) {
        compose.runOnIdle {
            val defaultModel =
                checkNotNull(
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready,
                    )
                    .settings
                    .defaultModel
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
        waitExists(
            hasTestTag("chat-model-selector") and hasContentDescription("Model, GPT 5.6 Sol"),
        )
        openModelPicker()
        waitExists(hasContentDescription("Reasoning effort"))
        waitGone(hasText("Fast mode"))
        fun assertEffortWrite(
            pos: Float,
            n: Int,
            effort: String,
            preservedMessage: String? = null,
        ) {
            setReasoningEffort(pos)
            awaitConversation { writes.size == n }
            val write = writes.last()
            assertEquals(effort, write.str("reasoningEffort"))
            if (preservedMessage == null) assertEquals(JsonNull, write.getValue("codexServiceTier"))
            else assertTrue("$preservedMessage: $write", "codexServiceTier" !in write)
        }
        assertEffortWrite(0.05f, 1, "high", preservedMessage = "Eligible Ultrafast was cleared")

        fun offerOnly(tier: ChatArchiveChatThreadsItemServiceTier) {
            val ultrafast = tier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
            refreshDefaultModel {
                app.modelFixture.gptUltrafastAvailable = ultrafast
                app.modelFixture.gptFastAvailable = !ultrafast
            }
            if (ultrafast) waitGone(hasText("Fast mode")) else waitExists(hasText("Fast mode"))
        }
        offerOnly(ChatArchiveChatThreadsItemServiceTier.PRIORITY)
        assertEffortWrite(0.95f, 2, "medium")
        // The server can have a newer speed while Android still shows Standard.
        offerOnly(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST)
        assertEffortWrite(
            0.05f,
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
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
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
                        started.countDown()
                        release.await()
                    }
                    4 -> releaseUncertainSave.await()
                }
                MockResponse().setResponseCode(204).apply {
                    if (attempt == 4) setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            }
        }
        withNonTouchMode {
            withLatches(release, releaseUncertainSave) {
                waitExists(hasText("Personal chat"))
                text("Personal chat").performClick()
                waitExists(hasTestTag("message_input") and isEnabled())
                input().performTextInput("Preserve this draft")
                openModelPicker()
                val auto = text("Okou")
                val gpt = text("GPT 5.6 Sol")
                val fast = text("Fast mode")
                val picker = tag("model-picker")
                val saving = hasText("Saving…")
                auto.assertIsSelected()
                fast.gone()
                gpt.performClick().assertIsSelected()
                fast.assertIsOff()
                text("2.75×", sub = true).assertExists()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val pickerBounds = picker.bounds()
                fast.performClick().assertIsOn()
                setReasoningEffort(0.05f)
                assertReasoningEffort("High")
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

                val saveFailure = hasText("Couldn’t confirm the model change for this chat.")
                val inPicker = inTag("model-picker")
                val inFeedback = inTag("conversation_feedback")
                fun waitSingleFailure(host: SemanticsMatcher) {
                    waitExists(saveFailure and host)
                    compose.onAllNodes(saveFailure).assertCountEquals(1)
                }
                openModelPicker()
                release.countDown()
                waitSingleFailure(inPicker)
                waitExists(hasText("Fast mode") and isOff())
                gpt.assertIsSelected()
                assertReasoningEffort("High")

                node(
                        SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                            inPicker and
                            hasAnyDescendant(saveFailure),
                    )
                    .performSemanticsAction(SemanticsActions.Dismiss)
                waitGone(saveFailure)
                assertEquals(3, requests.size)
                fast.performClick().assertIsOn()
                awaitConversation { requests.size == 4 }
                assertEquals("fast", requests.elementAt(3).str("codexServiceTier"))
                closeModelPicker()
                releaseUncertainSave.countDown()
                waitSingleFailure(inFeedback)
                text("Try again").gone()
                waitGone(saveFailure)
                openModelPicker()
                fast.assertIsOff()
                gpt.assertIsSelected()
                assertReasoningEffort("High")
                assertEquals(4, requests.size)
                fast.focusAndAssert().assertIsFocused()
                refreshDefaultModel { app.modelFixture.gptFastAvailable = false }
                waitGone(hasText("Fast mode"))
                gpt.assertIsFocused()
                setReasoningEffort(0.95f)
                assertReasoningEffort("Medium")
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

                waitGone(saveFailure)
                val effort = desc("Reasoning effort")
                effort.focusAndAssert()
                setReasoningEffort(1f)
                waitExists(saveFailure and inPicker)
                assertReasoningEffort("Medium")
                effort.assertIsFocused()
                // Drive each transition without consuming the notice's accessible timeout.
                compose.mainClock.autoAdvance = false
                try {
                    clickPickerBack()
                    compose.mainClock.advanceTimeBy(500)
                    node(
                            hasContentDescription("Drag handle") and
                                SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
                        )
                        .performSemanticsAction(SemanticsActions.Dismiss)
                    compose.mainClock.advanceTimeBy(500)
                    node(saveFailure and inFeedback).shown()
                    compose.onAllNodes(saveFailure).assertCountEquals(1)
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
        withNonTouchMode {
            compose.activityRule.scenario.recreate()
            text("New chat").performClick()
            val editor = input()
            editor.performTextInput("Use my draft model")
            editor.assertIsFocused()
            tag("chat-options-button").performClick()
            val modelRow = tag("chat-options-model")
            waitExists(hasTestTag("chat-options-model") and hasText("GPT 5.6 Sol") and isEnabled())
            modelRow.focusAndAssert().assertIsFocused().performClick()
            val gpt = text("GPT 5.6 Sol")
            val fast = text("Fast mode")
            gpt.assertIsSelected()
            text("2.75×", sub = true).assertExists()
            fast.assertIsOff().performClick().assertIsOn()
            text("Claude Sonnet 5").performClick().assertIsSelected()
            assertReasoningEffort("High")
            fast.gone()
            gpt.performClick().assertIsSelected()
            fast.assertIsOff()
            setReasoningEffort(1f)
            fast.performClick().assertIsOn()
            node(hasContentDescription("Back") and inTag("model-picker"))
                .performSemanticsAction(SemanticsActions.OnClick)
            waitExists(hasTestTag("chat-options-model") and isFocused(), 5_000)
            modelRow.assertTextContains("GPT 5.6 Sol").assertIsFocused()
            dismissSheet()
            editor.assertIsFocused().assertTextContains("Use my draft model")
            node(hasTestTag("chat-model-selector") and hasContentDescription("Model, GPT 5.6 Sol"))
                .shown()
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
    fun switchingToAutoHidesModelEntryWhenNamedModelsAreUnavailable() {
        val app = compose.activity.application as HeldModelDefaultApplication
        cleanupApplication = app
        app.contextGate.countDown()
        app.modelFixture.planRestricted = true
        val model = hasTestTag("chat-options-model") and isEnabled()
        withLatches(app.releaseDefault) {
            awaitConversation { app.defaultRequested.count == 0L }
            app.modelFixture.beforeCatalogReturn = null
            text("New chat").performClick()
            tag("chat-options-button").performClick()
            // Only Okou is selectable, but we don't yet know whether it is selected.
            waitExists(model)
            node(model).shown()
            tag("chat-model-selector").gone()
        }
        waitExists(model and hasText("GPT 5.6 Sol"))
        node(model).assertTextContains("GPT 5.6 Sol").performClick()
        text("GPT 5.6 Sol").assertIsNotEnabled().assertIsSelected()
        text("Okou").performClick().assertIsSelected()
        clickPickerBack()
        tag("chat-options-model").gone()
        tag("chat-model-selector").gone()
        text("Chat options").shown()
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun restoredModelPickerWaitsForCatalogAndFocusesItsDraftChoice() {
        val app = draftApp
        cleanupApplication = app
        app.contextGate.countDown()
        val catalogStarted = CountDownLatch(1)
        val releaseCatalog = CountDownLatch(1)
        withNonTouchMode {
            try {
                val scenario = compose.activityRule.scenario
                scenario.recreate()
                text("New chat").performClick()
                captureOwners()
                openModelPicker()
                val claude = hasText("Claude Sonnet 5")
                node(claude).performClick().assertIsSelected()
                awaitDurable()

                app.modelFixture.beforeCatalogReturn = {
                    catalogStarted.countDown()
                    releaseCatalog.await()
                }
                compose.runOnIdle { compose.activity.viewModelStore.clear() }
                scenario.recreate()
                waitExists(hasTestTag("model-picker"))
                captureOwners()
                assertTrue(catalogStarted.await(5, TimeUnit.SECONDS))
                text("Okou").gone()

                releaseCatalog.countDown()
                waitExists(claude and isFocused())
                node(claude).assertIsSelected().shown()
            } finally {
                releaseCatalog.countDown()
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
        text("New chat").performClick()
        captureOwners()
        val prompt = "Send the restored model draft"
        input().performTextInput(prompt)
        openModelPicker()
        text("Claude Sonnet 5").performClick()
        text("GPT 5.6 Sol").performClick()
        assertReasoningEffort("Medium")
        closeModelPicker()
        awaitDurable()

        closeActivityAndJournal(app)
        app.journalStore = ComposerJournalStore(app, app.journalDirectory)
        val fresh = launchReplacement(app)
        text("New chat").performClick()
        waitExists(hasTestTag("message_input") and hasText(prompt), 10_000)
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
        text("New chat").performClick()
        input().performTextInput("Retained draft before retirement")
        captureOwners()
        compose.waitUntil(10_000) {
            compose.runOnIdle { editor?.uiState?.value?.persistence == ComposerPersistence.Durable }
        }
        closeActivityAndJournal(app)
        val file = checkNotNull(app.journalDirectory.listFiles()).single { it.extension == "json" }
        file.writeText("{}")
        val disk = Dispatchers.IO.limitedParallelism(1)
        val read = CountDownLatch(1)
        disk.dispatch(EmptyCoroutineContext) { read.await() }
        var activity: MainActivity? = null
        val early = "Typed before local storage responded"
        withLatches(read) {
            app.journalStore = ComposerJournalStore(app, app.journalDirectory, disk)
            val fresh = launchReplacement(app)
            text("New chat").performClick()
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
        val chats = readySession(checkNotNull(activity)).chats
        clickBack()
        // Returning to the list restores the reads used by history warming.
        compose.waitUntil(10_000) {
            compose.runOnIdle { chats.warming.state.value.phase == ChatReadPhase.Ready }
        }
        assertEquals(0, app.fixture.chats.readRequests.get())
        text("Personal chat").performClick()
        waitExists(hasText("No messages yet"), 10_000)
        text("No messages yet").assertExists()
        val input = input().assertIsEnabled()
        val mic = desc(app.getString(R.string.voice_record)).shown().assertIsEnabled()
        val emptyWidth = input.bounds().width
        val send = sendButton()
        send.gone()

        // Block AtomicFile from creating either a journal or its temporary file.
        val directory = app.journalDirectory
        val saved = directory.resolveSibling(directory.name + "-saved")
        assertTrue(directory.renameTo(saved))
        directory.writeText("storage unavailable")
        try {
            val prompt = "Sent with failed local draft storage"
            input.performTextInput(prompt)
            input.assertTextContains(prompt)
            mic.gone()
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
                compose.onAllNodes(saving).fetchSemanticsNodes().isEmpty() &&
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
    fun ordinaryComposerKeepsSingleLineHeightAndPadsMultilineGrowth() {
        openPersonalChat()
        val editor = hasTestTag("message_input") and isEnabled()
        waitExists(editor, 10_000)
        val input = node(editor)
        val card = tag("chat_input_card")

        input.performTextReplacement("First line")
        val single = card.bounds()
        assertEquals(58.dp, single.bottom - single.top)

        for (draft in
            listOf("First line\nSecond line", "The message wraps onto a second visible line.")) {
            input.performTextReplacement(draft)
            val layouts = mutableListOf<TextLayoutResult>()
            input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(draft, it(layouts))
            }
            val text = layouts.single()
            assertEquals(draft, draft, text.layoutInput.text.text)
            assertEquals(draft, 2, text.lineCount)
            val expected = with(compose.density) { text.size.height.toDp() } + 12.dp + 10.dp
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
        fun reply(seq: Long, text: String) =
            historyEventWire(id(seq), seq, payload = """{"content":${JsonPrimitive(text)}}""")
        val rows =
            listOf(
                reply(1, "$earlier\n\nUse the approved release links."),
                reply(2, "The email draft is checked."),
                reply(3, latest),
                historyEventWire(id(4), 4, type = "run.completed", payload = "null"),
            )
        app.fixture.chats.historyCatchUp = { MockResponse().setResponseCode(503) }
        app.fixture.chats.historyRows = { req -> historyPage(rows, req, id(4)) }
        openPersonalChat()
        val summary = tag("conversation_reply_summary")
        waitExists(hasTestTag("conversation_reply_summary"), 5_000)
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
        text("New chat").performClick()
        val input = input()
        val large = "Long chat draft 你好 👋 ".repeat(5_000)
        input.performTextReplacement(large)
        input.performTextInputSelection(TextRange(13, 29))
        assertEquals(
            TextRange(13, 29),
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
        // Native focus loss collapses an active selection; preserve the cursor on recreation.
        input.performTextInputSelection(TextRange(13))
        captureOwners()
        // Recreation runs the same complete Activity budget check as every Debug save.
        compose.activityRule.scenario.recreate()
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
        withLatches(create, list, history) {
            val prompt = "First message before the server responds"
            val pending = sendNewChat(prompt, waitForInput = false)
            messageText(pending.eventId, prompt).shown()
            assertSending(pending.eventId)
            messageText(pending.eventId, "Sending…").gone()
            assertEquals(0, app.fixture.inputs.size)
            clickBack()
            tag("chat_${pending.threadId}").gone()
            text("New chat").performClick()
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
            node(hasText("New chat") and !hasTestTag("chat_${pending.threadId}")).performClick()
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
            val historyModel = readySession().chats.history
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
        withLatches(create) {
            val prompt = "Keep the first send through recreation"
            val pending = sendNewChat(prompt, waitForInput = false, checkEnabled = false)
            compose.activityRule.scenario.recreate()
            awaitConversation {
                compose.onAllNodesWithText(prompt).fetchSemanticsNodes().size == 1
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
        withLatches(oldList, detail) {
            waitExists(hasTestTag("chat_$CHAT_PERSONAL"), 10_000)
            tag("chat_$CHAT_PERSONAL").shown()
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
                    jsonResponse(
                            """{"error":{"code":"NOT_FOUND","message":"Chat thread not found"}}""",
                        )
                        .setResponseCode(404)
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
            waitExists(hasTestTag(row), 10_000)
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
        withLatches(releaseList, app.sendGate) {
            val prompt = "Input with a delayed receipt"
            val pending = sendNewChat(prompt)
            val chats = readySession().chats
            compose.waitUntil("first input is visible before list confirmation", 10_000) {
                messageText(pending.eventId, prompt).isDisplayed()
            }
            assertSending(pending.eventId)
            input().performTextInput("Keep this newer draft")
            releaseList.countDown()
            compose.runOnIdle { chats.refreshList() }
            awaitConversation {
                pending.eventId in chats.history.uiState.value.transcript?.persistedIds.orEmpty()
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
        text("New chat").performClick()
        input().assertIsEnabled().performTextInput("Original **message** 👋")
        sendButton().assertIsEnabled()
        captureOwners()
        clickBack()
        desc("Chats").assertExists()
        text("New chat").performClick()
        input().assertTextContains("Original **message** 👋")
        val checkStarted = CountDownLatch(1)
        val checkResponse = CountDownLatch(1)
        val historyResponse = CountDownLatch(1)
        app.fixture.beforeInputStatusReturn = {
            checkStarted.countDown()
            checkResponse.await()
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
        withLatches(checkResponse, historyResponse) {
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
            awaitConversation { checkStarted.count == 0L }
            assertSending(event)
            compose
                .onAllNodesWithText("Original **message** 👋", useUnmergedTree = true)
                .assertCountEquals(1)
            val pendingBody = messageText(event, "Original **message** 👋").bounds()

            checkResponse.countDown()
            val thread = app.fixture.created.single().str("clientThreadId")
            awaitConversation {
                receiptFor(thread)?.disposition == TextDisposition.Queued &&
                    compose
                        .onAllNodesWithText("New conversation")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            val confirmedBody = messageText(event, "Original **message** 👋").shown().bounds()
            assertEquals(pendingBody.left, confirmedBody.left)
            assertEquals(pendingBody.right, confirmedBody.right)
            assertSending(event, shown = false)
            text("Waiting to start").shown()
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
        val historyRequested = CountDownLatch(1)
        val releaseHistory = CountDownLatch(1)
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
                historyRequested.countDown()
                releaseHistory.await()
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

        withNonTouchMode {
            withLatches(releaseHistory) {
                app.contextGate.countDown()
                compose.activityRule.scenario.recreate()
                openPersonalChat()
                val ready = readySession()
                val history = ready.chats.history
                awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
                messageText(manualId, manualText).shown()
                desc(app.getString(R.string.conversation_queue_count, 2)).shown()
                tag("open_conversation_queue").performClick()
                val skipLabel = app.getString(R.string.conversation_skip_automation)
                val skip =
                    desc("$skipLabel, $skipName")
                        .assertIsEnabled()
                        .performSemanticsAction(SemanticsActions.RequestFocus)
                        .assertIsFocused()
                holdHistory.set(true)
                compose.runOnIdle { history.refresh() }
                awaitConversation { historyRequested.count == 0L }
                skip.performClick()
                tag("message_$skipId").gone()
                messageText(automationId, workflowName).shown()
                tag("message_$automationId").assertIsFocused()
                awaitConversation { ready.controls.uiState.value.pending.isEmpty() }
                assertEquals(skipId, skips.single().str("revokesEventId"))
                assertTrue(skipId in history.uiState.value.transcript?.pendingInputIds.orEmpty())
                messageText(automationId, workflowName).shown()
                tag("message_$automationId").assertIsFocused()
                releaseHistory.countDown()
                awaitConversation {
                    history.uiState.value.transcript?.pendingInputIds ==
                        setOf(manualId, automationId)
                }
                clickQueueBack()
                desc(app.getString(R.string.conversation_queue_count, 1)).shown()
                tag("open_conversation_queue")
                    .performSemanticsAction(SemanticsActions.RequestFocus)
                    .assertIsFocused()
                    .performKeyInput { pressKey(Key.Enter) }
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
        val history = ready.chats.history
        awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
        val transcript = tag("conversation").shown()
        val readingBounds = transcript.bounds()
        val actions = desc("Chat actions")
        actions.performClick()
        text("Archive chat").performClick()
        val undo = hasText("Undo")
        waitExists(undo, 10_000)
        tag("open_conversation_queue").performClick()
        val skip =
            hasContentDescription(
                app.getString(R.string.conversation_skip_automation),
                substring = true,
            ) and inTag("message_$queuedId")
        node(skip).assertIsEnabled().performClick()
        awaitConversation {
            history.uiState.value.phase == HistoryPhase.Failed &&
                ready.controls.uiState.value.phases.values.singleOrNull() == RunControlPhase.Unknown
        }
        tag("message_$queuedId").gone()

        readsUnavailable.set(false)
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
        val failure = hasText(app.getString(R.string.conversation_skip_failed))
        waitExists(failure, 10_000)
        node(failure and inTag("queue_control_feedback")).shown()
        messageText(queuedId, prompt).shown()
        node(skip).assertIsEnabled()
        assertEquals(1, skips.get())

        compose.mainClock.advanceTimeBy(2_500)
        clickQueueBack()
        val conversationHost = inTag("conversation_feedback")
        node(failure and conversationHost).shown()
        assertEquals(readingBounds, transcript.bounds())
        node(undo).gone()

        actions.performClick()
        node(hasText("Mark as read") or hasText("Mark as unread")).performClick()
        awaitConversation {
            ready.chats.uiState.value.rowActionFailures.any { !it.action.updatesChat }
        }
        val secondError = hasText("Couldn’t update the read status.") and conversationHost
        node(failure).shown()
        node(secondError).gone()

        compose.mainClock.advanceTimeBy(2_500)
        node(failure).gone()
        node(secondError).shown()
        node(undo).gone()
        compose.mainClock.advanceTimeBy(5_000)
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
        withLatches(releaseList) {
            val prompt = "Already delivered to the run"
            sendNewChat(prompt)
            val (eventId, sent) = app.fixture.inputs.entries.single()
            val threadId = sent.str("threadId")
            app.sendGate.countDown()
            awaitConversation { receiptFor(threadId)?.disposition == TextDisposition.Consumed }
            messageText(eventId, prompt).shown()
            assertSending(eventId, shown = false)
            releaseList.countDown()
            val history = readySession().chats.history
            awaitConversation {
                eventId in history.uiState.value.transcript?.pendingInputIds.orEmpty()
            }
            messageText(eventId, prompt).shown()
            tag("conversation_queue").gone()
            assertEquals(1, app.fixture.inputs.size)
        }
    }
}
