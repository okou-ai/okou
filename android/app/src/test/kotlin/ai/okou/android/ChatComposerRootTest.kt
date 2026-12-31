package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ComposerPersistence as Persistence
import ai.okou.android.chat.ComposerTarget as Target
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R as ComposerR
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.*
import androidx.compose.ui.unit.*
import androidx.test.core.app.ActivityScenario
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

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
            handler(parseJsonObject(req.body.clone().readUtf8()))
        } else null
    }

private fun ActivityScenario<MainActivity>.activity(): MainActivity {
    var current: MainActivity? = null
    onActivity { current = it }
    return checkNotNull(current)
}

class UltrafastModelApplication : DraftModelRootApplication() {
    override fun onCreate() {
        super.onCreate()
        modelFixture.gptUltrafastAvailable = true
        val created =
            JsonObject(
                parseJsonObject(chatEventWire()) +
                    mapOf(
                        "selectedModel" to JsonPrimitive("gpt-test"),
                        "serviceTier" to JsonPrimitive("ultrafast"),
                    ),
            )
        fixture.chats.events = { request ->
            val since = request.requestUrl?.queryParameter("sinceSeqId")
            val events =
                if (since == null) ChatReplayFixture.eventsJson(created.toString())
                else ChatReplayFixture.eventsJson()
            events.toJsonResponse()
        }
    }
}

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

@Config(qualifiers = "en-rUS-w540dp-h320dp")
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
        val resume = hasText(str(CardsR.string.conversation_action_continue)) and hasClickAction()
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
}

internal class ChatComposerRootTest : ChatComposerRootTestFixture() {
    private val rootApp: ComposerRootApplication
        get() = compose.activity.application as ComposerRootApplication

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
        awaitMatch(hasTestTag("composer-model") and isEnabled()).performClick()
        waitExists(hasTestTag("model-picker"))
    }

    private fun closeModelPicker() {
        clickPickerBack()
        waitGone(hasTestTag("model-picker"))
    }

    private fun awaitDurable(extra: (ComposerState) -> Boolean = { true }) = awaitConversation {
        editor?.uiState?.value?.let { it.persistence == Persistence.Durable && extra(it) } == true
    }

    private fun refreshDefaultModel(configure: () -> Unit) {
        val defaultModel = readySession().settings.defaultModel
        onIdle {
            defaultModel.foreground(false)
            configure()
            defaultModel.foreground(true)
        }
    }

    private fun sendNewDraft(edit: (DefaultModelApiFixture) -> Unit = {}): JsonObject {
        val app = rootApp as DraftModelRootApplication
        app.contextGate.countDown()
        app.sendGate.countDown()
        clickThrough(text("New Message"), input())
        input().performTextInput("First message")
        waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
        edit(app.modelFixture)
        sendButton().assertEnabledAndClick()
        awaitConversation { app.fixture.inputs.isNotEmpty() }
        assertTrue(app.modelFixture.writes.isEmpty())
        return app.fixture.inputs.values.single()
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun untouchedDraftInheritsTheServerDefaultAtSendTime() {
        val sent = sendNewDraft()
        assertFalse("model" in sent)
        assertFalse("runOptions" in sent)
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun choosingOkouPinsAutoEvenWithANamedDefault() {
        val sent = sendNewDraft {
            openModelPicker()
            chooseModel("Okou")
            closeModelPicker()
        }
        assertEquals(JsonNull, sent.getValue("model"))
        assertTrue(sent.getValue("runOptions").jsonObject.isEmpty())
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun firstInputSendsTheDraftEffortAndSpeedWithoutChangingTheDefault() {
        val sent = sendNewDraft {
            openModelPicker()
            chooseSpeed("Fast")
            chooseEffort("High")
            closeModelPicker()
        }
        assertEquals("gpt-test", sent.str("model"))
        val options = sent.getValue("runOptions").jsonObject
        assertEquals("high", options.str("reasoningEffort"))
        assertEquals("fast", options.str("codexServiceTier"))
    }

    @Test
    @Config(application = DraftModelRootApplication::class)
    fun aNewPlanRestrictionKeepsTheDraftModelButDropsItsEffortAndSpeedAtSend() {
        val sent = sendNewDraft { catalog ->
            openModelPicker()
            chooseEffort("High")
            chooseSpeed("Fast")
            refreshDefaultModel { catalog.planRestricted = true }
            waitGone(hasTestTag("chat-model-effort"))
            tag("chat-model-speed").gone()
            assertModel("GPT 5.6 Sol")
            closeModelPicker()
        }
        assertEquals("gpt-test", sent.str("model"))
        assertTrue(sent.getValue("runOptions").jsonObject.isEmpty())
    }

    @Test
    @Config(application = UltrafastModelApplication::class)
    fun changingEffortLeavesTheConfirmedUltrafastTierUntouched() {
        val requests = ConcurrentLinkedQueue<JsonObject>()
        rootApp.fixture.chats.interceptModelSelection { body ->
            requests += body
            MockResponse().setResponseCode(204)
        }
        openPersonalChat()
        waitExists(hasTestTag("message_input") and isEnabled())
        openModelPicker()
        assertSpeed("Ultrafast")
        chooseEffort("High")
        awaitConversation { requests.isNotEmpty() }
        val patch = requests.single()
        assertEquals("gpt-test", patch.str("model"))
        assertEquals("high", patch.str("reasoningEffort"))
        assertFalse("codexServiceTier" in patch)
        assertSpeed("Ultrafast")
    }

    @Test
    @Config(application = HeldModelDefaultApplication::class)
    fun conversationModelUpdatesImmediatelyAndSendUsesServerSettings() {
        val app = startWithModelCatalog { gptFastMultiplier = 2.75 }
        app.sendGate.countDown()
        val requestGate = LatchGate()
        val releaseUncertainSave = CountDownLatch(1)
        val requests = ConcurrentLinkedQueue<JsonObject>()
        app.fixture.chats.interceptModelSelection { body ->
            requests += body
            val attempt = requests.size
            if (attempt == 2 || attempt == 6) {
                """{"code":"BAD_REQUEST","message":"Unavailable"}""".toJsonResponse(400)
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
                sendButton().assertEnabledAndClick()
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
                requestGate.release.signalAndAwait { waitSingleNotice(saveFailure, inPicker) }
                waitExists(hasTestTag("chat-model-speed") and hasText("Standard"))
                assertModel("GPT 5.6 Sol")
                assertEffort("High")
                val matcher =
                    SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss) and
                        inPicker and
                        hasAnyDescendant(saveFailure)
                node(matcher).performSemanticsAction(SemanticsActions.Dismiss)
                waitGone(saveNotice)
                assertEquals(3, requests.size)
                chooseSpeed("Fast")
                assertSpeed("Fast")
                awaitConversation { requests.size == 4 }
                assertEquals("fast", requests.elementAt(3).str("codexServiceTier"))
                closeModelPicker()
                releaseUncertainSave.signalAndAwait { waitSingleNotice(unconfirmed, inFeedback) }
                text("Try again").gone()
                advanceAndExpect(5_500) { node(saveNotice).gone() }
                openModelPicker()
                assertSpeed("Standard")
                assertModel("GPT 5.6 Sol")
                assertEffort("High")
                assertEquals(4, requests.size)
                fast.focusAndAssert().assertIsFocused()
                refreshDefaultModel { app.modelFixture.gptFastAvailable = false }
                waitGone(hasTestTag("chat-model-speed"))
                tag("chat-model-list").assertFocusedWhenDialogGainsFocus()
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
                assertAllTrue(app.fixture.created.isEmpty(), app.modelFixture.writes.isEmpty())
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
    @Config(application = HeldComposerJournalApplication::class)
    fun unversionedJournalFallsBackSilentlyAndKeepsComposerEditableAndSendable() {
        val app = rootApp as HeldComposerJournalApplication
        app.contextGate.countDown()
        app.sendGate.countDown()
        val directory = app.journalDirectory
        val early = "Typed before local storage responded"
        val file =
            releaseLatchesResult(app.readDrafts) {
                waitIdle { compose.activity.sessionModel().uiState.value.ready != null }
                val journal =
                    directory.resolve("${readySession().identity.workspaceStorageKey()}.json")
                directory.mkdirs()
                journal.writeText("{}")
                text("New Message").performClick()
                captureOwners()
                input().assertIsEnabled().performTextInput(early)
                input().assertTextContains(early)
                assertNull(editor?.uiState?.value?.journal)
                assertEquals("{}", journal.readText())
                journal
            }
        awaitDurable { it.canSend(Target()) }
        assertNotEquals("{}", file.readText())
        input().assertTextContains(early)
        sendButton().assertIsEnabled()
        text(app.getString(UiR.string.okou_retry)).gone()
        val warming = readySession().entries.warming
        clickBack()
        // Returning to the list restores the reads used by history warming.
        waitIdle { warming.state.value.phase == ChatReadPhase.Ready }
        assertEquals(0, app.fixture.chats.readRequests.get())
        text("Personal chat").clickAndExpect { awaitLabel("No messages yet").assertExists() }
        val input = input().assertIsEnabled()
        val mic = desc(app.getString(ComposerR.string.voice_record)).shown().assertIsEnabled()
        // Focus opens the surface; Send waits beside the microphone, and typing enables it without
        // moving either or changing the editor's width.
        input.focus(assertSuccess = false)
        input.assertIsFocused()
        mic.shown()
        val emptyWidth = input.bounds().width
        val send = sendButton()
        send.shown().assertIsNotEnabled()
        val micBounds = mic.bounds()
        // Block the store from creating either a journal or its temporary file.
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
            send.assertEnabledAndClick()
            awaitConversation { app.fixture.inputs.size == 1 }
            assertEquals(prompt, app.fixture.inputs.values.single().str("prompt"))
        } finally {
            assertTrue(directory.delete())
            assertTrue(saved.renameTo(directory))
        }
    }
}

private fun SemanticsNodeInteraction.focusAndAssert() =
    performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
