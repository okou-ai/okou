package ai.okou.android

import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.UserPreferences
import ai.okou.android.auth.OpeningWorkspace
import ai.okou.android.auth.SessionModel
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.chat.ChatComposerModel
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ComposerJournalStore
import ai.okou.android.chat.ComposerPersistence
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.RunControlPhase
import ai.okou.android.chat.TextDisposition
import ai.okou.android.chat.plainText
import android.content.Intent
import android.os.Looper
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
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
            override suspend fun preferences(): UserPreferences {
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
            try {
                cleanup()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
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
        compose.onNodeWithText("New chat").performClick()
        val input = compose.onNodeWithTag("message_input")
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
        app.fixture.beforeListReturn = { containsCreatedChat ->
            if (containsCreatedChat) {
                listRequested.countDown()
                releaseList.await()
            }
        }
        app.contextGate.countDown()
        try {
            compose.onNodeWithText("New chat").performClick()
            val input = compose.onNodeWithTag("message_input").assertIsDisplayed()
            val send = compose.onNodeWithContentDescription("Send")
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }

            val selector = hasTestTag("chat-model-selector")
            val memberDefault = selector and hasContentDescription("Model, GPT 5.6 Sol")
            val auto = selector and hasContentDescription("Model, Okou")
            compose.waitUntilExactlyOneExists(memberDefault and isEnabled(), 8_000)
            compose.onNode(selector).performClick()
            val picker = hasTestTag("model-picker")
            compose.waitUntilExactlyOneExists(picker, 8_000)
            compose.onNode(hasText("Okou") and hasAnyAncestor(picker)).performClick()
            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(picker)).performClick()
            compose.waitUntilDoesNotExist(picker, 8_000)
            compose.onNode(auto).assertIsEnabled()

            val first = "The first message"
            val next = "Draft while sending"
            val updated = "Draft after receipt"
            input.performTextInput(first)
            send.assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
            compose.onNode(auto).assertIsNotEnabled()
            compose
                .onNodeWithContentDescription(app.getString(R.string.voice_record))
                .assertIsDisplayed()
                .assertIsEnabled()
            input.assertIsDisplayed().assertIsEnabled().performTextReplacement(next)
            send.assertIsNotEnabled()

            app.sendGate.countDown()
            awaitConversation {
                listRequested.count == 0L &&
                    editor?.uiState?.value?.entry(ComposerTarget())?.createdThreadId ==
                        pending.threadId
            }
            messageDelivery(pending.eventId, "Sending…").assertDoesNotExist()
            messageText(pending.eventId, first).assertIsDisplayed()
            // Keep the accepted chat's submitted override visible and disabled until list sync.
            compose.onNode(auto).assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithTag("chat-options-button").performClick()
            val row = hasTestTag("chat-options-model")
            compose.waitUntilExactlyOneExists(row, 8_000)
            compose.onNode(row).assertIsDisplayed().assertIsNotEnabled().assertTextContains("Okou")
            compose.onNode(row and hasText("GPT 5.6 Sol")).assertDoesNotExist()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            compose.waitUntilDoesNotExist(row, 8_000)
            input.assertIsDisplayed().assertIsEnabled().assertTextContains(next)
            send.assertIsNotEnabled()
            input.performTextReplacement(updated)
            assertEquals(
                updated,
                editor?.uiState?.value?.entry(ComposerTarget(pending.threadId))?.text,
            )

            releaseList.countDown()
            compose.waitUntilExactlyOneExists(hasText("New conversation"), 10_000)
            compose.waitUntilExactlyOneExists(auto and isEnabled(), 8_000)
            input.assertIsDisplayed().assertIsEnabled().assertTextContains(updated)
            send.assertIsEnabled()
            assertEquals(1, app.fixture.created.size)
            assertEquals(1, app.fixture.inputs.size)
        } finally {
            releaseList.countDown()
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
    private fun setReasoningEffort(position: Float) {
        compose.onNodeWithContentDescription("Reasoning effort").performSemanticsAction(
            SemanticsActions.SetProgress,
        ) {
            assertTrue(it(position))
        }
    }

    private fun assertReasoningEffort(label: String) {
        val slider = compose.onNodeWithContentDescription("Reasoning effort")
        assertEquals(
            label,
            slider.fetchSemanticsNode().config[SemanticsProperties.StateDescription],
        )
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun effortEditsPreserveUltrafastOnlyWhileTheSelectedModelOffersIt() {
        val app = compose.activity.application as DraftModelRootApplication
        app.contextGate.countDown()
        app.modelFixture.gptFastAvailable = false
        app.modelFixture.gptUltrafastAvailable = true
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
        val ready = compose.runOnIdle {
            checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
        }
        val tail = app.fixture.chats.rowEventTail()
        fun addChange(seq: Long, kind: String, field: String, value: String) {
            val event = chatEventWire(id = UUID.randomUUID().toString(), seq = seq, kind = kind)
            val fields = Json.parseToJsonElement(event).jsonObject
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
        val previous = app.fixture.chats.commandResponse
        app.fixture.chats.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath ==
                    "/api/chat-threads/$CHAT_PERSONAL/model-selection"
            ) {
                writes += Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                MockResponse().setResponseCode(204)
            } else previous(request)
        }
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("chat-options-button") and isEnabled(), 8_000)
        compose.waitUntilExactlyOneExists(
            hasTestTag("chat-model-selector") and hasContentDescription("Model, GPT 5.6 Sol"),
            8_000,
        )
        compose.onNodeWithTag("chat-options-button").performClick()
        val modelRow = hasTestTag("chat-options-model") and isEnabled()
        compose.waitUntilExactlyOneExists(modelRow, 8_000)
        compose.onNode(modelRow).performClick()
        compose.waitUntilExactlyOneExists(hasContentDescription("Reasoning effort"), 8_000)
        compose.waitUntilDoesNotExist(hasText("Fast mode"), 8_000)
        setReasoningEffort(0.05f)
        awaitConversation { writes.size == 1 }
        assertEquals("high", writes.first().getValue("reasoningEffort").jsonPrimitive.content)
        assertTrue(
            "Eligible Ultrafast was cleared: ${writes.first()}",
            "codexServiceTier" !in writes.first(),
        )

        fun offerOnly(tier: ChatArchiveChatThreadsItemServiceTier) {
            val ultrafast = tier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
            compose.runOnIdle {
                ready.settings.defaultModel.foreground(false)
                app.modelFixture.gptUltrafastAvailable = ultrafast
                app.modelFixture.gptFastAvailable = !ultrafast
                ready.settings.defaultModel.foreground(true)
            }
            val fast = hasText("Fast mode")
            if (ultrafast) compose.waitUntilDoesNotExist(fast, 8_000)
            else compose.waitUntilExactlyOneExists(fast, 8_000)
        }
        offerOnly(ChatArchiveChatThreadsItemServiceTier.PRIORITY)
        setReasoningEffort(0.95f)
        awaitConversation { writes.size == 2 }
        assertEquals("medium", writes.last().getValue("reasoningEffort").jsonPrimitive.content)
        assertEquals(JsonNull, writes.last().getValue("codexServiceTier"))

        // The server can have a newer speed while Android still shows Standard.
        offerOnly(ChatArchiveChatThreadsItemServiceTier.ULTRAFAST)
        setReasoningEffort(0.05f)
        awaitConversation { writes.size == 3 }
        assertEquals("high", writes.last().getValue("reasoningEffort").jsonPrimitive.content)
        assertTrue(
            "An effort edit from Standard sent a speed: ${writes.last()}",
            "codexServiceTier" !in writes.last(),
        )
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun conversationModelUpdatesImmediatelyAndSendUsesServerSettings() {
        val app = compose.activity.application as DraftModelRootApplication
        app.modelFixture.gptFastMultiplier = 2.75
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val releaseUncertainSave = CountDownLatch(1)
        val requests = ConcurrentLinkedQueue<JsonObject>()
        val previous = app.fixture.chats.commandResponse
        app.fixture.chats.commandResponse = { request ->
            if (
                request.requestUrl?.encodedPath !=
                    "/api/chat-threads/$CHAT_PERSONAL/model-selection"
            )
                previous(request)
            else {
                val body = Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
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
        }
        val modelRow = hasTestTag("chat-options-model") and isEnabled()
        fun openModel() {
            compose.onNodeWithTag("chat-options-button").performClick()
            compose.waitUntilExactlyOneExists(modelRow, 8_000)
            compose.onNode(modelRow).performClick()
        }
        fun closeModel() {
            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")),
                )
                .performClick()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 8_000)
            compose.onNodeWithText("Personal chat").performClick()
            compose.waitUntilExactlyOneExists(hasTestTag("message_input") and isEnabled(), 8_000)
            compose.onNodeWithTag("message_input").performTextInput("Preserve this draft")
            openModel()
            val auto = compose.onNodeWithText("Okou")
            val gpt = compose.onNodeWithText("GPT 5.6 Sol")
            val fast = compose.onNodeWithText("Fast mode")
            val picker = compose.onNodeWithTag("model-picker")
            val saving = hasText("Saving…")
            auto.assertIsSelected()
            fast.assertDoesNotExist()
            gpt.performClick().assertIsSelected()
            fast.assertIsOff()
            compose.onNodeWithText("2.75×", substring = true).assertExists()
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val pickerBounds = picker.getUnclippedBoundsInRoot()
            fast.performClick().assertIsOn()
            setReasoningEffort(0.05f)
            assertReasoningEffort("High")
            assertEquals(1, requests.size)
            compose.onNode(saving).assertDoesNotExist()
            assertEquals(pickerBounds, picker.getUnclippedBoundsInRoot())

            closeModel()
            val send = compose.onNodeWithContentDescription("Send")
            compose.onNodeWithTag("message_input").assertTextContains("Preserve this draft")
            send.assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.isNotEmpty() }
            val input = app.fixture.inputs.values.single()
            assertEquals(CHAT_PERSONAL, input.getValue("threadId").jsonPrimitive.content)
            assertEquals("Preserve this draft", input.getValue("prompt").jsonPrimitive.content)
            assertTrue(input.keys.none { it in setOf("inputModel", "model", "runOptions") })
            assertEquals(1, requests.size)

            val saveFailure = hasText("Couldn’t confirm the model change for this chat.")
            val inModelPicker = hasAnyAncestor(hasTestTag("model-picker"))
            val conversationFeedback = hasTestTag("conversation_feedback")
            openModel()
            release.countDown()
            compose.waitUntilExactlyOneExists(saveFailure and inModelPicker, 8_000)
            compose.onAllNodes(saveFailure).assertCountEquals(1)
            compose.waitUntilExactlyOneExists(hasText("Fast mode") and isOff(), 8_000)
            gpt.assertIsSelected()
            assertReasoningEffort("High")

            compose
                .onNode(
                    SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                        inModelPicker and
                        hasAnyDescendant(saveFailure),
                )
                .performSemanticsAction(SemanticsActions.Dismiss)
            compose.waitUntilDoesNotExist(saveFailure, 8_000)
            assertEquals(3, requests.size)
            fast.performClick().assertIsOn()
            awaitConversation { requests.size == 4 }
            val uncertainWrite = requests.elementAt(3)
            assertEquals("fast", uncertainWrite.getValue("codexServiceTier").jsonPrimitive.content)
            closeModel()
            releaseUncertainSave.countDown()
            compose.waitUntilExactlyOneExists(
                saveFailure and hasAnyAncestor(conversationFeedback),
                8_000,
            )
            compose.onAllNodes(saveFailure).assertCountEquals(1)
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.waitUntilDoesNotExist(saveFailure, 8_000)
            openModel()
            fast.assertIsOff()
            gpt.assertIsSelected()
            assertReasoningEffort("High")
            assertEquals(4, requests.size)
            fast.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            fast.assertIsFocused()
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
                app.modelFixture.gptFastAvailable = false
                defaultModel.foreground(true)
            }
            compose.waitUntilDoesNotExist(hasText("Fast mode"), 8_000)
            gpt.assertIsFocused()
            setReasoningEffort(0.95f)
            assertReasoningEffort("Medium")
            awaitConversation { requests.size == 5 }
            compose.waitUntilDoesNotExist(saving, 8_000)
            val tierWrite = requests.elementAt(1)
            assertEquals(JsonNull, requests.first().getValue("codexServiceTier"))
            assertEquals("fast", tierWrite.getValue("codexServiceTier").jsonPrimitive.content)
            assertTrue("reasoningEffort" !in tierWrite)
            val effortWrite = requests.elementAt(2)
            assertEquals("high", effortWrite.getValue("reasoningEffort").jsonPrimitive.content)
            assertTrue("codexServiceTier" !in effortWrite)
            val unsupportedTierWrite = requests.elementAt(4)
            assertEquals(
                "medium",
                unsupportedTierWrite.getValue("reasoningEffort").jsonPrimitive.content,
            )
            assertEquals(JsonNull, unsupportedTierWrite.getValue("codexServiceTier"))
            assertTrue(app.fixture.created.isEmpty())
            assertTrue(app.modelFixture.writes.isEmpty())

            compose.waitUntilDoesNotExist(saveFailure, 8_000)
            val effort = compose.onNodeWithContentDescription("Reasoning effort")
            effort.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            setReasoningEffort(1f)
            compose.waitUntilExactlyOneExists(saveFailure and inModelPicker, 8_000)
            assertReasoningEffort("Medium")
            effort.assertIsFocused()
            // Drive each transition without consuming the notice's accessible timeout.
            compose.mainClock.autoAdvance = false
            try {
                compose
                    .onNode(
                        hasContentDescription("Back") and
                            hasAnyAncestor(hasTestTag("model-picker")),
                    )
                    .performClick()
                compose.mainClock.advanceTimeBy(500)
                compose
                    .onNode(
                        hasContentDescription("Drag handle") and
                            SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss),
                    )
                    .performSemanticsAction(SemanticsActions.Dismiss)
                compose.mainClock.advanceTimeBy(500)
                compose
                    .onNode(saveFailure and hasAnyAncestor(conversationFeedback))
                    .assertIsDisplayed()
                compose.onAllNodes(saveFailure).assertCountEquals(1)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        } finally {
            release.countDown()
            releaseUncertainSave.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun newChatUsesItsDraftModelAndAdvancedOptionsOnFirstSend() {
        val app = compose.activity.application as DraftModelRootApplication
        app.modelFixture.gptFastMultiplier = 2.75
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.onNodeWithText("New chat").performClick()
            val editor = compose.onNodeWithTag("message_input")
            editor.performTextInput("Use my draft model")
            editor.assertIsFocused()
            compose.onNodeWithTag("chat-options-button").performClick()
            val modelRow = compose.onNodeWithTag("chat-options-model")
            compose.waitUntil(8_000) {
                compose
                    .onAllNodes(
                        hasTestTag("chat-options-model") and hasText("GPT 5.6 Sol") and isEnabled(),
                    )
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            modelRow.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            modelRow.assertIsFocused().performClick()
            val gpt = compose.onNodeWithText("GPT 5.6 Sol")
            val claude = compose.onNodeWithText("Claude Sonnet 5")
            val fast = compose.onNodeWithText("Fast mode")
            gpt.assertIsSelected()
            compose.onNodeWithText("2.75×", substring = true).assertExists()
            fast.assertIsOff().performClick().assertIsOn()
            claude.performClick().assertIsSelected()
            assertReasoningEffort("High")
            fast.assertDoesNotExist()
            gpt.performClick().assertIsSelected()
            fast.assertIsOff()
            setReasoningEffort(1f)
            fast.performClick().assertIsOn()
            compose
                .onNode(
                    hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")),
                )
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.waitUntil(5_000) {
                compose
                    .onAllNodes(hasTestTag("chat-options-model") and isFocused())
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            modelRow.assertTextContains("GPT 5.6 Sol").assertIsFocused()
            compose
                .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
                .performSemanticsAction(SemanticsActions.Dismiss)
            editor.assertIsFocused().assertTextContains("Use my draft model")
            compose
                .onNode(
                    hasTestTag("chat-model-selector") and
                        hasContentDescription("Model, GPT 5.6 Sol"),
                )
                .assertIsDisplayed()
        } finally {
            instrumentation.resetInTouchMode()
        }
        compose.onNodeWithContentDescription("Send").performClick()
        awaitConversation { app.fixture.inputs.isNotEmpty() }
        val request = app.fixture.created.single()
        assertEquals("gpt-test", request["model"]?.jsonPrimitive?.content)
        assertEquals("high", request["reasoningEffort"]?.jsonPrimitive?.content)
        assertEquals("priority", request["serviceTier"]?.jsonPrimitive?.content)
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
        try {
            awaitConversation { app.defaultRequested.count == 0L }
            app.modelFixture.beforeCatalogReturn = null
            compose.onNodeWithText("New chat").performClick()
            compose.onNodeWithTag("chat-options-button").performClick()
            // Only Okou is selectable, but we don't yet know whether it is selected.
            compose.waitUntilExactlyOneExists(model, 8_000)
            compose.onNode(model).assertIsDisplayed()
            compose.onNodeWithTag("chat-model-selector").assertDoesNotExist()
        } finally {
            app.releaseDefault.countDown()
        }
        compose.waitUntilExactlyOneExists(model and hasText("GPT 5.6 Sol"), 8_000)
        compose.onNode(model).assertTextContains("GPT 5.6 Sol").performClick()
        compose.onNodeWithText("GPT 5.6 Sol").assertIsNotEnabled().assertIsSelected()
        compose.onNodeWithText("Okou").performClick().assertIsSelected()
        compose
            .onNode(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")))
            .performClick()
        compose.onNodeWithTag("chat-options-model").assertDoesNotExist()
        compose.onNodeWithTag("chat-model-selector").assertDoesNotExist()
        compose.onNodeWithText("Chat options").assertIsDisplayed()
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun restoredModelPickerWaitsForCatalogAndFocusesItsDraftChoice() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        val catalogStarted = CountDownLatch(1)
        val releaseCatalog = CountDownLatch(1)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            val scenario = compose.activityRule.scenario
            scenario.recreate()
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            compose.onNodeWithTag("chat-options-button").performClick()
            val modelRow = hasTestTag("chat-options-model") and isEnabled()
            compose.waitUntilExactlyOneExists(modelRow, 8_000)
            compose.onNode(modelRow).performClick()
            val claude = hasText("Claude Sonnet 5")
            compose.onNode(claude).performClick().assertIsSelected()
            awaitConversation { editor?.uiState?.value?.persistence == ComposerPersistence.Durable }

            app.modelFixture.beforeCatalogReturn = {
                catalogStarted.countDown()
                releaseCatalog.await()
            }
            compose.runOnIdle { compose.activity.viewModelStore.clear() }
            scenario.recreate()
            compose.waitUntilExactlyOneExists(hasTestTag("model-picker"), 8_000)
            captureOwners()
            assertTrue(catalogStarted.await(5, TimeUnit.SECONDS))
            compose.onNodeWithText("Okou").assertDoesNotExist()

            releaseCatalog.countDown()
            compose.waitUntilExactlyOneExists(claude and isFocused(), 8_000)
            compose.onNode(claude).assertIsSelected().assertIsDisplayed()
        } finally {
            releaseCatalog.countDown()
            app.modelFixture.beforeCatalogReturn = null
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun restoredDraftKeepsDisplayedEffortWithoutReopeningThePicker() {
        val app = compose.activity.application as DraftModelRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        captureOwners()
        val prompt = "Send the restored model draft"
        compose.onNodeWithTag("message_input").performTextInput(prompt)
        compose.onNodeWithTag("chat-options-button").performClick()
        val model = hasTestTag("chat-options-model") and isEnabled()
        compose.waitUntilExactlyOneExists(model, 8_000)
        compose.onNode(model).performClick()
        compose.onNodeWithText("Claude Sonnet 5").performClick()
        compose.onNodeWithText("GPT 5.6 Sol").performClick()
        assertReasoningEffort("Medium")
        compose
            .onNode(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("model-picker")))
            .performClick()
        compose
            .onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        awaitConversation { editor?.uiState?.value?.persistence == ComposerPersistence.Durable }

        compose.activityRule.scenario.close()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            editorJob?.isCompleted == true && listJob?.isCompleted == true
        }
        runBlocking { checkNotNull(app.journalStore).close() }
        app.journalStore = ComposerJournalStore(app, app.journalDirectory)
        val fresh = ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java))
        replacement = fresh
        compose.onNodeWithText("New chat").performClick()
        compose.waitUntilExactlyOneExists(hasTestTag("message_input") and hasText(prompt), 10_000)
        var activity: MainActivity? = null
        fresh.onActivity { activity = it }
        captureOwners(checkNotNull(activity))
        compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
        awaitConversation { app.fixture.inputs.isNotEmpty() }
        val request = app.fixture.created.single()
        assertEquals("gpt-test", request["model"]?.jsonPrimitive?.content)
        assertEquals("medium", request["reasoningEffort"]?.jsonPrimitive?.content)
    }

    @Test
    fun unversionedJournalFallsBackSilentlyAndKeepsComposerEditableAndSendable() {
        val app = compose.activity.application as ComposerRootApplication
        cleanupApplication = app
        app.contextGate.countDown()
        app.sendGate.countDown()
        compose.onNodeWithText("New chat").performClick()
        compose.onNodeWithTag("message_input").performTextInput("Retained draft before retirement")
        captureOwners()
        compose.waitUntil(10_000) {
            compose.runOnIdle { editor?.uiState?.value?.persistence == ComposerPersistence.Durable }
        }
        compose.activityRule.scenario.close()
        compose.waitUntil(10_000) {
            shadowOf(Looper.getMainLooper()).idle()
            editorJob?.isCompleted != false && listJob?.isCompleted != false
        }
        runBlocking { checkNotNull(app.journalStore).close() }
        val file = checkNotNull(app.journalDirectory.listFiles()).single { it.extension == "json" }
        file.writeText("{}")
        val disk = Dispatchers.IO.limitedParallelism(1)
        val read = CountDownLatch(1)
        disk.dispatch(EmptyCoroutineContext) { read.await() }
        var activity: MainActivity? = null
        val early = "Typed before local storage responded"
        try {
            app.journalStore = ComposerJournalStore(app, app.journalDirectory, disk)
            val fresh = ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java))
            replacement = fresh
            compose.onNodeWithText("New chat").performClick()
            fresh.onActivity { activity = it }
            captureOwners(checkNotNull(activity))
            compose.onNodeWithTag("message_input").assertIsEnabled().performTextInput(early)
            compose.onNodeWithTag("message_input").assertTextContains(early)
            assertEquals(null, editor?.uiState?.value?.journal)
            assertEquals("{}", file.readText())
        } finally {
            read.countDown()
        }
        awaitConversation {
            editor?.uiState?.value?.let {
                it.persistence == ComposerPersistence.Durable && it.canSend(ComposerTarget())
            } == true
        }
        compose.onNodeWithTag("message_input").assertTextContains(early)
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
        val chats = compose.runOnIdle {
            checkNotNull(
                    ViewModelProvider(checkNotNull(activity))[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
                .chats
        }
        compose.onNodeWithContentDescription("Back").performClick()
        // Returning to the list restores the reads used by history warming.
        compose.waitUntil(10_000) {
            compose.runOnIdle { chats.warming.state.value.phase == ChatReadPhase.Ready }
        }
        assertEquals(0, app.fixture.chats.readRequests.get())
        compose.onNodeWithText("Personal chat").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("No messages yet").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("No messages yet").assertExists()
        val input = compose.onNodeWithTag("message_input").assertIsEnabled()
        val mic = compose.onNodeWithContentDescription(app.getString(R.string.voice_record))
        mic.assertIsDisplayed().assertIsEnabled()
        val emptyWidth = input.getUnclippedBoundsInRoot().width
        val send = compose.onNodeWithContentDescription("Send")
        send.assertDoesNotExist()

        // Block AtomicFile from creating either a journal or its temporary file.
        val directory = app.journalDirectory
        val saved = directory.resolveSibling(directory.name + "-saved")
        assertTrue(directory.renameTo(saved))
        directory.writeText("storage unavailable")
        try {
            val prompt = "Sent with failed local draft storage"
            input.performTextInput(prompt)
            input.assertTextContains(prompt)
            mic.assertDoesNotExist()
            assertEquals(emptyWidth, input.getUnclippedBoundsInRoot().width)
            compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
            send.assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            assertEquals(
                prompt,
                app.fixture.inputs.values.single().getValue("prompt").jsonPrimitive.content,
            )
        } finally {
            assertTrue(directory.delete())
            assertTrue(saved.renameTo(directory))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w540dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun shortConversationKeepsSpaceForTheTranscriptWhenTheDraftGrows() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Personal chat").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("Personal chat").performClick()
        captureOwners()
        val input = compose.onNodeWithTag("message_input").assertIsEnabled()
        val transcript = compose.onNodeWithTag("conversation").assertIsDisplayed()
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
        val initialBounds = transcript.getUnclippedBoundsInRoot()
        val draft = "First line\nSecond line\nThird line\nFinal line"
        enterDraft(draft)

        val finalBounds = transcript.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(initialBounds.bottom - initialBounds.top, finalBounds.bottom - finalBounds.top)
        val editor = input.fetchSemanticsNode().config
        assertEquals(draft, editor[SemanticsProperties.InputText].text)
        assertEquals(
            "First line Second line Third line Final line",
            editor[SemanticsProperties.EditableText].text,
        )
        compose.onNodeWithContentDescription("Send").assertIsDisplayed().assertIsEnabled()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ordinaryComposerKeepsSingleLineHeightAndPadsMultilineGrowth() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        captureOwners()
        val editor = hasTestTag("message_input") and isEnabled()
        compose.waitUntilExactlyOneExists(editor, 10_000)
        val input = compose.onNode(editor)
        val card = compose.onNodeWithTag("chat_input_card")

        input.performTextReplacement("First line")
        val single = card.getUnclippedBoundsInRoot()
        assertEquals(58.dp, single.bottom - single.top)

        for (draft in
            listOf("First line\nSecond line", "The message wraps onto a second visible line.")) {
            input.performTextReplacement(draft)
            val layouts = mutableListOf<TextLayoutResult>()
            input.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(layouts))
            }
            val text = layouts.single()
            assertEquals(draft, text.layoutInput.text.text)
            assertEquals(draft, 2, text.lineCount)
            val expected = with(compose.density) { text.size.height.toDp() } + 12.dp + 10.dp
            val grown = card.getUnclippedBoundsInRoot()
            assertEquals(expected.value, (grown.bottom - grown.top).value, 1f)
            assertEquals(single.bottom, grown.bottom)
            assertEquals(single.left, grown.left)
            assertEquals(single.right, grown.right)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h520dp")
    fun earlierRepliesExpandBelowTheSummaryWithoutMovingIt() {
        val app = compose.activity.application as ComposerRootApplication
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
        app.fixture.chats.historyRows = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toInt() ?: 0
            jsonResponse(
                """{"rows":[${rows.drop(since).joinToString(",")}],"cursor":{"lastEventId":"${id(4)}","lastSeqId":4},"hasMore":false}""",
            )
        }
        app.contextGate.countDown()
        compose.waitUntil(10_000) {
            compose.onAllNodesWithText("Personal chat").fetchSemanticsNodes().size == 1
        }
        compose.onNodeWithText("Personal chat").performClick()
        captureOwners()
        val summary = compose.onNodeWithTag("conversation_reply_summary")
        compose.waitUntilExactlyOneExists(hasTestTag("conversation_reply_summary"), 5_000)
        compose.waitUntil("latest conversation is displayed", 5_000) {
            app.fixture.chats.readRequests.get() > 0
        }
        // Wait for the independently laid out paragraph after Markdown rendering.
        compose.waitUntilExactlyOneExists(hasText(lastParagraph), 5_000)
        val resting = summary.assertIsDisplayed().getUnclippedBoundsInRoot()
        summary.performClick()
        compose.waitUntilExactlyOneExists(hasText(earlier), 5_000)
        val expanded = summary.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(resting.top, expanded.top)
        val firstReply = compose.onNodeWithText(earlier).assertIsDisplayed()
        assertTrue(firstReply.getUnclippedBoundsInRoot().top >= expanded.bottom)
        summary.performClick()
        compose.waitUntilDoesNotExist(hasText(earlier), 5_000)
        assertEquals(resting.top, summary.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun longDraftStaysOutOfActivityStateAndKeepsSelectionAcrossRecreation() {
        compose.onNodeWithText("New chat").performClick()
        val input = compose.onNodeWithTag("message_input")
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
        assertEquals(
            large,
            input.fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
        )
        assertEquals(
            TextRange(13),
            input.fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange],
        )
    }

    @Test
    fun firstInputIsVisibleThroughHeldSendListAndHistory() {
        val app = compose.activity.application as ComposerRootApplication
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
        app.fixture.beforeListReturn = { containsCreatedChat ->
            if (containsCreatedChat) {
                listStarted.countDown()
                list.await()
            }
        }
        app.fixture.beforeHistoryReturn = { id ->
            val created = app.fixture.created.singleOrNull()
            if (created?.getValue("clientThreadId")?.jsonPrimitive?.content == id) {
                historyStarted.countDown()
                history.await()
            }
        }
        app.contextGate.countDown()
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            compose.waitUntil(10_000) { editor?.uiState?.value?.journal != null }
            val prompt = "First message before the server responds"
            compose.onNodeWithTag("message_input").performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.onNodeWithTag("conversation").assertIsDisplayed()
            awaitConversation {
                app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
            }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            messageText(pending.eventId, prompt).assertIsDisplayed()
            messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
            messageText(pending.eventId, "Sending…").assertDoesNotExist()
            assertEquals(0, app.fixture.inputs.size)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("chat_${pending.threadId}").assertDoesNotExist()
            compose.onNodeWithText("New chat").performClick()
            messageText(pending.eventId, prompt).assertIsDisplayed()
            create.countDown()
            awaitConversation { app.fixture.inputs.size == 1 }
            messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
            val sendingBody = messageText(pending.eventId, prompt).getUnclippedBoundsInRoot()
            app.sendGate.countDown()
            awaitConversation {
                listStarted.count == 0L &&
                    editor
                        ?.uiState
                        ?.value
                        ?.entry(ComposerTarget(pending.threadId))
                        ?.receipt
                        ?.eventId == pending.eventId
            }
            messageText(pending.eventId, prompt).assertIsDisplayed()
            messageDelivery(pending.eventId, "Sending…").assertDoesNotExist()
            val acceptedBody = messageText(pending.eventId, prompt).getUnclippedBoundsInRoot()
            assertEquals(sendingBody.left, acceptedBody.left)
            assertEquals(sendingBody.right, acceptedBody.right)
            assertEquals(
                sendingBody.bottom - sendingBody.top,
                acceptedBody.bottom - acceptedBody.top,
            )
            assertEquals(1L, historyStarted.count)
            val input = compose.onNodeWithTag("message_input")
            val send = compose.onNodeWithContentDescription("Send")
            val firstChatDraft = "Draft for the accepted chat"
            val newChatDraft = "Draft for a different new chat"
            val reopenedDraft = "Draft edited after reopening"
            input.performTextInput(firstChatDraft)
            compose.onNodeWithContentDescription("Back").performClick()
            compose
                .onNode(hasText("New chat") and !hasTestTag("chat_${pending.threadId}"))
                .performClick()
            input.assertIsDisplayed().performTextInput(newChatDraft)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("chat_${pending.threadId}").assertIsDisplayed().performClick()
            messageText(pending.eventId, prompt).assertIsDisplayed()
            input.assertIsDisplayed().assertIsEnabled().assertTextContains(firstChatDraft)
            send.assertIsNotEnabled()
            input.performTextReplacement(reopenedDraft)
            list.countDown()
            awaitConversation { historyStarted.count == 0L }
            messageText(pending.eventId, prompt).assertIsDisplayed()
            input.assertTextContains(reopenedDraft)
            send.assertIsEnabled()
            assertEquals(newChatDraft, editor?.uiState?.value?.entry(ComposerTarget())?.text)
            val historyModel = compose.runOnIdle {
                checkNotNull(
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready,
                    )
                    .chats
                    .history
            }
            history.countDown()
            awaitConversation {
                pending.eventId in historyModel.uiState.value.transcript?.pendingInputIds.orEmpty()
            }
            messageText(pending.eventId, prompt).assertIsDisplayed()
            compose.onAllNodes(hasTestTag("message_${pending.eventId}")).assertCountEquals(1)
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            assertEquals(1, app.fixture.inputs.size)
        } finally {
            create.countDown()
            list.countDown()
            history.countDown()
        }
    }

    @Test
    fun pendingFirstSendStaysVisibleAcrossActivityRecreation() {
        val app = compose.activity.application as ComposerRootApplication
        val create = CountDownLatch(1)
        app.fixture.beforeCreateReturn = { create.await() }
        app.contextGate.countDown()
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            val prompt = "Keep the first send through recreation"
            compose.onNodeWithTag("message_input").performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").performClick()
            awaitConversation {
                app.fixture.requests.any { it.requestUrl?.encodedPath == "/api/chat/events" }
            }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            compose.activityRule.scenario.recreate()
            awaitConversation {
                compose.onAllNodesWithText(prompt).fetchSemanticsNodes().size == 1
            }
            messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
            app.sendGate.countDown()
            create.countDown()
            awaitConversation { app.fixture.inputs.containsKey(pending.eventId) }
            awaitConversation {
                editor?.uiState?.value?.entry(ComposerTarget(pending.threadId))?.receipt?.eventId ==
                    pending.eventId
            }
            assertEquals(setOf(pending.eventId), app.fixture.inputs.keys)
            assertEquals(1, app.fixture.created.size)
        } finally {
            create.countDown()
        }
    }

    @Test
    fun restoredAcceptedChatDeletedBeforeSnapshotDoesNotStayInTheInbox() {
        val app = compose.activity.application as ComposerRootApplication
        cleanupApplication = app
        val oldList = CountDownLatch(1)
        val detail = CountDownLatch(1)
        val detailRequested = AtomicBoolean(false)
        val cursorExpired = AtomicBoolean(false)
        app.contextGate.countDown()
        try {
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("chat_$CHAT_PERSONAL").fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithTag("chat_$CHAT_PERSONAL").assertIsDisplayed()
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            // The provisional conversation can start a list read before its first send completes.
            app.fixture.beforeListReturn = { containsCreatedChat ->
                if (containsCreatedChat) oldList.await()
            }
            compose.onNodeWithTag("message_input").performTextInput("An accepted first send")
            compose.onNodeWithContentDescription("Send").performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            app.sendGate.countDown()
            awaitConversation {
                val state = editor?.uiState?.value
                state?.entry(ComposerTarget())?.createdThreadId == pending.threadId &&
                    state.persistence == ComposerPersistence.Durable
            }
            compose.activityRule.scenario.close()
            compose.waitUntil(10_000) {
                shadowOf(Looper.getMainLooper()).idle()
                editorJob?.isCompleted == true && listJob?.isCompleted == true
            }
            oldList.countDown()
            runBlocking { checkNotNull(app.journalStore).close() }
            app.journalStore = ComposerJournalStore(app, app.journalDirectory)

            fun jsonResponse(body: String) =
                MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            val list = app.fixture.chats
            val reply = list.commandResponse
            list.commandResponse = { request ->
                if (
                    request.method == "GET" &&
                        request.requestUrl?.encodedPath == "/api/chat-threads/${pending.threadId}"
                ) {
                    detailRequested.set(true)
                    detail.await()
                    jsonResponse(
                            """{"error":{"code":"NOT_FOUND","message":"Chat thread not found"}}""",
                        )
                        .setResponseCode(404)
                } else reply(request)
            }
            list.events = { request ->
                val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLongOrNull()
                if (since != null && since < 40L) {
                    cursorExpired.set(true)
                    jsonResponse("{}").setResponseCode(410)
                } else jsonResponse("""{"events":[],"hasMore":false}""")
            }
            list.snapshot = {
                jsonResponse(
                    """{"url":"${list.server.url("/archive")}","expiresInSeconds":60,"latestEventId":"$HISTORY_LAST_EVENT","latestSeqId":40}""",
                )
            }
            list.archive = { jsonResponse("""{"chatThreads":[]}""") }

            val fresh = ActivityScenario.launch<MainActivity>(Intent(app, MainActivity::class.java))
            replacement = fresh
            var activity: MainActivity? = null
            fresh.onActivity { activity = it }
            val row = "chat_${pending.threadId}"
            awaitConversation { cursorExpired.get() }
            awaitConversation { detailRequested.get() }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag(row).fetchSemanticsNodes().size == 1
            }
            captureOwners(checkNotNull(activity))
            detail.countDown()
            awaitConversation {
                val state = editor?.uiState?.value
                state?.journal != null &&
                    state.entry(ComposerTarget()).createdThreadId == null &&
                    state.persistence == ComposerPersistence.Durable
            }
            compose.onNodeWithTag(row).assertDoesNotExist()
        } finally {
            oldList.countDown()
            detail.countDown()
        }
    }

    @Test
    fun firstInputKeepsItsEditorWhenTheChatRowAndHistoryArriveBeforeTheReceipt() {
        val app = compose.activity.application as ComposerRootApplication
        // An in-flight list refresh can expose the row and confirm the input through history
        // even while the send response is held. Let the user edit the pending chat first.
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { containsCreatedChat ->
            if (containsCreatedChat) check(releaseList.await(10, TimeUnit.SECONDS))
        }
        app.contextGate.countDown()
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            val chats = compose.runOnIdle {
                checkNotNull(
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready,
                    )
                    .chats
            }
            awaitConversation { editor?.uiState?.value?.journal != null }
            val prompt = "Input with a delayed receipt"
            compose.onNodeWithTag("message_input").performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            val pending = checkNotNull(editor?.uiState?.value?.entry(ComposerTarget())?.pending)
            compose.waitUntil("first input is visible before list confirmation", 10_000) {
                messageText(pending.eventId, prompt).isDisplayed()
            }
            messageDelivery(pending.eventId, "Sending…").assertIsDisplayed()
            compose.onNodeWithTag("message_input").performTextInput("Keep this newer draft")
            releaseList.countDown()
            compose.runOnIdle { chats.refreshList() }
            awaitConversation {
                pending.eventId in chats.history.uiState.value.transcript?.persistedIds.orEmpty()
            }
            messageText(pending.eventId, prompt).assertIsDisplayed()
            messageDelivery(pending.eventId, "Sending…").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("New conversation").performClick()
            compose.onNodeWithTag("message_input").assertTextContains("Keep this newer draft")
            app.sendGate.countDown()
            awaitConversation {
                editor?.uiState?.value?.entry(ComposerTarget(pending.threadId))?.receipt?.eventId ==
                    pending.eventId
            }
            messageText(pending.eventId, prompt).assertIsDisplayed()
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            compose.onNodeWithTag("message_input").assertTextContains("Keep this newer draft")
            compose.onNodeWithContentDescription("Send").assertIsEnabled()
            assertEquals(1, app.fixture.inputs.size)
        } finally {
            releaseList.countDown()
            app.sendGate.countDown()
        }
    }

    @Test
    fun heldDefaultReadAndDisconnectedSendPreserveNavigationNewerEditingAndOriginalReceipt() {
        val app = compose.activity.application as ComposerRootApplication
        compose.onNodeWithText("New chat").performClick()
        compose
            .onNodeWithTag("message_input")
            .assertIsEnabled()
            .performTextInput("Original **message** 👋")
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
        captureOwners()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithContentDescription("Chats").assertExists()
        compose.onNodeWithText("New chat").performClick()
        compose.onNodeWithTag("message_input").assertTextContains("Original **message** 👋")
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
        try {
            app.fixture.disconnectSend = true
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            compose.waitUntil(10_000) {
                // Drain the actual native owner as journal/HTTP completions return to Main.
                compose.onNodeWithTag("message_input").fetchSemanticsNode()
                app.fixture.inputs.size == 1 ||
                    editor?.uiState?.value?.persistence ==
                        ai.okou.android.chat.ComposerPersistence.Failed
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
            compose.onNodeWithTag("message_input").performTextInput("Newer draft 你好")
            app.sendGate.countDown()
            awaitConversation { checkStarted.count == 0L }
            messageDelivery(event, "Sending…").assertIsDisplayed()
            compose
                .onAllNodesWithText("Original **message** 👋", useUnmergedTree = true)
                .assertCountEquals(1)
            val pendingBody =
                messageText(event, "Original **message** 👋").getUnclippedBoundsInRoot()

            checkResponse.countDown()
            val thread =
                app.fixture.created.single().getValue("clientThreadId").jsonPrimitive.content
            awaitConversation {
                editor?.uiState?.value?.entry(ComposerTarget(thread))?.receipt?.disposition ==
                    TextDisposition.Queued &&
                    compose
                        .onAllNodesWithText("New conversation")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
            }
            val confirmedBody =
                messageText(event, "Original **message** 👋")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            assertEquals(pendingBody.left, confirmedBody.left)
            assertEquals(pendingBody.right, confirmedBody.right)
            messageDelivery(event, "Sending…").assertDoesNotExist()
            compose.onNodeWithText("Waiting to start").assertIsDisplayed()
            compose.onNodeWithTag("open_conversation_queue").assertDoesNotExist()
            compose.onNodeWithTag("message_input").assertTextContains("Newer draft 你好")
            compose.onNodeWithContentDescription("Send").assertIsEnabled()
            assertEquals(1, app.fixture.inputs.size)
            assertEquals(1, app.fixture.created.size)
            assertEquals(
                1,
                app.fixture.requests.count { it.requestUrl?.encodedPath == "/api/chat/events" },
            )
        } finally {
            checkResponse.countDown()
            historyResponse.countDown()
        }
    }

    @Test
    fun skippingAutomationTransfersFocusAndLeavesTheManualPromptInTheTranscript() {
        val app = compose.activity.application as ComposerRootApplication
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
                historyEventWire(
                    manualId,
                    1,
                    type = "input.prompt",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$manualText"}]}}""",
                    run = null,
                ),
                historyEventWire(
                    skipId,
                    2,
                    type = "input.automation",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"$skipName"}]}}""",
                    run = null,
                ),
                historyEventWire(
                    automationId,
                    3,
                    type = "input.automation",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"automation","workflowName":"$workflowName"}]}}""",
                    run = null,
                ),
            )
        val otherRows = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) otherRows(request)
            else {
                val skipped = skips.toList()
                val terminalRows = skipped.mapIndexed { index, event ->
                    historyEventWire(
                        event.getValue("clientEventId").jsonPrimitive.content,
                        4L + index,
                        type = "control.revoke",
                        payload = "null",
                        run = null,
                        revoke = event.getValue("revokesEventId").jsonPrimitive.content,
                    )
                }
                val events = queuedRows + terminalRows
                if (holdHistory.compareAndSet(true, false)) {
                    historyRequested.countDown()
                    releaseHistory.await()
                }
                val since = url.queryParameter("sinceSeqId")?.toInt() ?: 0
                val rows = events.drop(since).joinToString(",")
                val lastId =
                    skipped.lastOrNull()?.getValue("clientEventId")?.jsonPrimitive?.content
                        ?: automationId
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$lastId","lastSeqId":${events.size}},"hasMore":false}""",
                )
            }
        }
        val composerResponse = api.commandResponse
        api.commandResponse = { request ->
            val body =
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                )
                    Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                else null
            if (body != null && "revokesEventId" in body) {
                skips += body
                MockResponse().setResponseCode(503)
            } else composerResponse(request)
        }

        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        app.contextGate.countDown()
        try {
            compose.activityRule.scenario.recreate()
            compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
            compose.onNodeWithText("Personal chat").performClick()
            captureOwners()
            val ready = compose.runOnIdle {
                checkNotNull(
                    ViewModelProvider(compose.activity)[SessionModel::class.java]
                        .uiState
                        .value
                        .ready,
                )
            }
            awaitConversation {
                ready.chats.history.uiState.value.phase == HistoryPhase.Ready
            }
            messageText(manualId, manualText).assertIsDisplayed()
            compose
                .onNodeWithContentDescription(app.getString(R.string.conversation_queue_count, 2))
                .assertIsDisplayed()
            compose.onNodeWithTag("open_conversation_queue").performClick()
            val skipLabel = app.getString(R.string.conversation_skip_automation)
            val skip = compose.onNodeWithContentDescription("$skipLabel, $skipName")
            skip
                .assertIsEnabled()
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
            holdHistory.set(true)
            compose.runOnIdle { ready.chats.history.refresh() }
            awaitConversation { historyRequested.count == 0L }
            skip.performClick()
            compose.onNodeWithTag("message_$skipId").assertDoesNotExist()
            messageText(automationId, workflowName).assertIsDisplayed()
            compose.onNodeWithTag("message_$automationId").assertIsFocused()
            awaitConversation {
                ready.controls.uiState.value.pending.isEmpty()
            }
            assertEquals(
                skipId,
                skips.single().getValue("revokesEventId").jsonPrimitive.content,
            )
            assertTrue(
                skipId in ready.chats.history.uiState.value.transcript?.pendingInputIds.orEmpty(),
            )
            messageText(automationId, workflowName).assertIsDisplayed()
            compose.onNodeWithTag("message_$automationId").assertIsFocused()
            releaseHistory.countDown()
            awaitConversation {
                ready.chats.history.uiState.value.transcript?.pendingInputIds ==
                    setOf(manualId, automationId)
            }
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasAnyDescendant(hasTestTag("conversation_queue"))),
                )
                .performClick()
            compose
                .onNodeWithContentDescription(app.getString(R.string.conversation_queue_count, 1))
                .assertIsDisplayed()
            compose
                .onNodeWithTag("open_conversation_queue")
                .performSemanticsAction(SemanticsActions.RequestFocus)
                .assertIsFocused()
                .performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithContentDescription("$skipLabel, $workflowName").performClick()
            awaitConversation {
                ready.chats.history.uiState.value.transcript?.pendingInputIds == setOf(manualId)
            }
            val emptyQueue = "No queued items"
            compose.onNodeWithText(emptyQueue).assertIsDisplayed()
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasAnyDescendant(hasText(emptyQueue))),
                )
                .performClick()
            compose.onNodeWithTag("conversation").assertIsFocused()
            messageText(manualId, manualText).assertIsDisplayed()
        } finally {
            releaseHistory.countDown()
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun recoveredSkipFailureTakesPriorityAndMovesWithTheQueueSheet() {
        val app = compose.activity.application as ComposerRootApplication
        val api = app.fixture.chats
        val queuedId = UUID.randomUUID().toString()
        val prompt = "Restore this automation trigger"
        val queued =
            historyEventWire(
                queuedId,
                1,
                type = "input.automation",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$prompt"}]}}""",
                run = null,
            )
        val readsUnavailable = AtomicBoolean(false)
        val skips = AtomicInteger()
        val listEvents = api.rowEventTail()
        val otherRows = api.historyRows
        api.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL) otherRows(request)
            else if (readsUnavailable.get()) MockResponse().setResponseCode(400)
            else {
                val since = url.queryParameter("sinceSeqId")?.toInt() ?: 0
                val rows = if (since < 1) queued else ""
                jsonResponse(
                    """{"rows":[$rows],"cursor":{"lastEventId":"$queuedId","lastSeqId":1},"hasMore":false}""",
                )
            }
        }
        val otherCommands = api.commandResponse
        api.commandResponse = { request ->
            val body =
                if (
                    request.method == "POST" &&
                        request.requestUrl?.encodedPath == "/api/chat/events"
                )
                    Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                else null
            when {
                body != null && "revokesEventId" in body -> {
                    skips.incrementAndGet()
                    readsUnavailable.set(true)
                    jsonResponse("{}").setResponseCode(201)
                }
                request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                    listEvents.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                    MockResponse().setResponseCode(204)
                }
                request.requestUrl?.encodedPath in
                    setOf(
                        "/api/chat-threads/$CHAT_PERSONAL/mark-read",
                        "/api/chat-threads/$CHAT_PERSONAL/mark-unread",
                    ) -> MockResponse().setResponseCode(400)
                else -> otherCommands(request)
            }
        }

        app.contextGate.countDown()
        compose.waitUntilExactlyOneExists(hasText("Personal chat"), 10_000)
        compose.onNodeWithText("Personal chat").performClick()
        val ready = compose.runOnIdle {
            checkNotNull(
                ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
            )
        }
        val history = ready.chats.history
        awaitConversation {
            history.uiState.value.phase == HistoryPhase.Ready
        }
        val transcript = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val readingBounds = transcript.getUnclippedBoundsInRoot()
        val actions = compose.onNodeWithContentDescription("Chat actions")
        actions.performClick()
        compose.onNodeWithText("Archive chat").performClick()
        val undo = hasText("Undo")
        compose.waitUntilExactlyOneExists(undo, 10_000)
        compose.onNodeWithTag("open_conversation_queue").performClick()
        val skip =
            hasContentDescription(
                app.getString(R.string.conversation_skip_automation),
                substring = true,
            ) and hasAnyAncestor(hasTestTag("message_$queuedId"))
        compose.onNode(skip).assertIsEnabled().performClick()
        awaitConversation {
            history.uiState.value.phase == HistoryPhase.Failed &&
                ready.controls.uiState.value.phases.values.singleOrNull() == RunControlPhase.Unknown
        }
        compose.onNodeWithTag("message_$queuedId").assertDoesNotExist()

        readsUnavailable.set(false)
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        awaitConversation { history.uiState.value.phase == HistoryPhase.Ready }
        val failure = hasText(app.getString(R.string.conversation_skip_failed))
        compose.waitUntilExactlyOneExists(failure, 10_000)
        compose
            .onNode(
                failure and hasAnyAncestor(hasTestTag("queue_control_feedback")),
            )
            .assertIsDisplayed()
        messageText(queuedId, prompt).assertIsDisplayed()
        compose.onNode(skip).assertIsEnabled()
        assertEquals(1, skips.get())

        compose.mainClock.advanceTimeBy(2_500)
        compose
            .onNode(
                hasContentDescription("Back") and
                    hasAnyAncestor(hasAnyDescendant(hasTestTag("conversation_queue"))),
            )
            .performClick()
        val conversationHost = hasAnyAncestor(hasTestTag("conversation_feedback"))
        compose.onNode(failure and conversationHost).assertIsDisplayed()
        assertEquals(readingBounds, transcript.getUnclippedBoundsInRoot())
        compose.onNode(undo).assertDoesNotExist()

        actions.performClick()
        compose.onNode(hasText("Mark as read") or hasText("Mark as unread")).performClick()
        awaitConversation {
            ready.chats.uiState.value.rowActionFailures.any { !it.action.updatesChat }
        }
        val secondError = hasText("Couldn’t update the read status.") and conversationHost
        compose.onNode(failure).assertIsDisplayed()
        compose.onNode(secondError).assertDoesNotExist()

        compose.mainClock.advanceTimeBy(2_500)
        compose.onNode(failure).assertDoesNotExist()
        compose.onNode(secondError).assertIsDisplayed()
        compose.onNode(undo).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNode(secondError).assertDoesNotExist()
        compose.onNode(undo and conversationHost).assertIsDisplayed()
        assertEquals(readingBounds, transcript.getUnclippedBoundsInRoot())
    }

    @Test
    fun deliveredInputStatusKeepsTheBubbleWhenOlderQueuedHistoryArrives() {
        val app = compose.activity.application as ComposerRootApplication
        app.contextGate.countDown()
        app.fixture.disconnectSend = true
        app.fixture.inputDisposition = "consumed"
        val releaseList = CountDownLatch(1)
        app.fixture.beforeListReturn = { if (it) releaseList.await() }
        try {
            compose.onNodeWithText("New chat").performClick()
            captureOwners()
            awaitConversation { editor?.uiState?.value?.journal != null }
            val prompt = "Already delivered to the run"
            compose.onNodeWithTag("message_input").performTextInput(prompt)
            compose.onNodeWithContentDescription("Send").assertIsEnabled().performClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            val (eventId, input) = app.fixture.inputs.entries.single()
            val threadId = input.getValue("threadId").jsonPrimitive.content
            app.sendGate.countDown()
            awaitConversation {
                editor?.uiState?.value?.entry(ComposerTarget(threadId))?.receipt?.disposition ==
                    TextDisposition.Consumed
            }
            messageText(eventId, prompt).assertIsDisplayed()
            messageDelivery(eventId, "Sending…").assertDoesNotExist()
            releaseList.countDown()
            val history = compose.runOnIdle {
                checkNotNull(
                        ViewModelProvider(compose.activity)[SessionModel::class.java]
                            .uiState
                            .value
                            .ready,
                    )
                    .chats
                    .history
            }
            awaitConversation {
                eventId in history.uiState.value.transcript?.pendingInputIds.orEmpty()
            }
            messageText(eventId, prompt).assertIsDisplayed()
            compose.onNodeWithTag("conversation_queue").assertDoesNotExist()
            assertEquals(1, app.fixture.inputs.size)
        } finally {
            releaseList.countDown()
        }
    }
}
