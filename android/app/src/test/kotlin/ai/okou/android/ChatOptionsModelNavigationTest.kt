package ai.okou.android

import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.auth.*
import ai.okou.android.feature.composer.R as ComposerR
import ai.okou.android.settings.*
import android.os.SystemClock
import android.view.MotionEvent
import androidx.activity.ComponentDialog
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

class HeldModelDefaultApplication : DraftModelRootApplication() {
    val catalogGate = LatchGate()

    override fun onCreate() {
        super.onCreate()
        modelFixture.beforeCatalogReturn = { catalogGate.hold() }
    }
}

class CachedAutoModelApplication : DraftModelRootApplication() {
    @Volatile var failModels = true

    override fun onCreate() {
        super.onCreate()
        // Earlier installations can have a saved Auto selection without a refresh time.
        defaultModelStore.save(
            WorkspaceIdentity(
                BuildConfig.API_ORIGIN,
                "user-a",
                "session-a",
                "org-a",
                scopeHash(listOf("org:member")),
            ),
            DefaultModelRecord(confirmed = DefaultModelPreference("auto", null, emptyMap())),
        )
        val previous = fixture.chats.commandResponse
        fixture.chats.commandResponse = { request ->
            if (failModels && request.requestUrl?.encodedPath == "/api/v2/models")
                """{"code":"BAD_REQUEST","message":"Unavailable"}""".toJsonResponse(400)
            else previous(request)
        }
    }
}

@Config(application = DraftModelRootApplication::class)
internal class ChatOptionsModelNavigationTest : ChatComposerRootTestFixture() {
    @Test
    @Config(application = CachedAutoModelApplication::class)
    fun failedCatalogShowsCachedAutoUntilReopenConfirmsTheNewServerSelection() {
        val app = startApp<CachedAutoModelApplication>()
        clickThrough(text("New Message"), tag("message_input"))
        val mark = hasTestTag("composer-model")
        waitExists(mark and isEnabled())
        node(modelMark("Okou")).assertIsDisplayed().clickAndExpect { waitTag("model-picker") }
        waitExists(politeLiveRegion and hasText("Couldn’t load") and inTag("model-picker"))
        tag("chat-model-list").assertDoesNotExist()
        modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
        app.failModels = false
        node(mark).clickAndExpect { waitExists(modelRow("GPT 5.6 Sol")) }
        modelPickerBack().clickAndExpect { waitExists(modelMark("GPT 5.6 Sol") and isEnabled()) }
    }

    @Test
    @Config(application = HeldModelDefaultApplication::class)
    fun newChatConfirmsTheDefaultFromItsOwnReadAndPreservesAnExplicitAutoChoice() {
        val app = startApp<HeldModelDefaultApplication>()
        val releasePage = CountDownLatch(1)
        releaseLatches(app.catalogGate.release, releasePage) {
            awaitConversation { app.catalogGate.started.count == 0L }
            app.modelFixture.beforeCatalogReturn = { releasePage.await() }
            text("New Message").performClick()
            tag("message_input").assertDisplayedAndClick()
            node(modelMark("GPT 5.6 Sol")).assertDoesNotExist()
            releasePage.countDown()
            val picker = hasTestTag("model-picker")
            waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
            tag("composer-model").clickAndExpect { waitExists(picker) }
            chooseModel("Okou")
            app.catalogGate.release.countDown()
            app.modelFixture.gptFastAvailable = false
            val defaults = compose.runOnIdle {
                val session = compose.activity.sessionModel()
                checkNotNull(session.uiState.value.ready).settings.defaultModel.also {
                    it.invalidateRealtime()
                }
            }
            awaitConversation {
                defaults.state.value.selected?.let {
                    it.id == "gpt-test" && it.fastMultiplier == null
                } == true
            }
            node(modelRow("Okou")).assertIsDisplayed()
            assertTrue(app.modelFixture.writes.isEmpty())
            modelPickerBack().clickAndExpect { waitGone(picker) }
            node(modelMark("Okou")).assertIsDisplayed()
        }
    }

    @Test
    fun modelMarkOpensModelDirectlyAndRestoresTheDraftOnBack() {
        val app = startDraftApp()
        text("New Message").performClick()
        val editor = tag("message_input")
        editor.performClick().performTextInput("Model draft")
        editor.performTextInputSelection(TextRange(5))
        waitExists(modelMark("GPT 5.6 Sol") and isEnabled())
        clickBeforeNextFrame(tag("composer-model"), sendButton())
        waitTag("model-picker")
        chooseModel("Claude Sonnet 5")
        modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
        tag("chat-options-files").assertDoesNotExist()
        node(modelMark("Claude Sonnet 5") and isEnabled()).assertIsDisplayed()
        assertDraftPreserved(editor, "Model draft", TextRange(5))
        assertTrue(app.fixture.created.isEmpty())
        assertEquals(0, app.modelFixture.writes.size)
    }

    @Test
    fun keyboardReturnsToTheEditorWhenTheModelMarkDisappears() {
        val _ = startDraftApp { it.modelFixture.planRestricted = true }
        compose.withKeyboardInput {
            waitExists(hasText("Personal chat"))
            text("New Message").performSemanticsAction(SemanticsActions.OnClick)
            val picker = hasTestTag("model-picker")
            tag("message_input").performClick().assertIsFocused()
            val mark = hasTestTag("composer-model") and isEnabled()
            awaitMatch(mark).performSemanticsAction(SemanticsActions.OnClick)
            waitExists(picker)
            tag("chat-model-list").performSemanticsAction(SemanticsActions.OnClick)
            val okou = hasText("Okou") and isSelectable()
            awaitMatch(okou).performSemanticsAction(SemanticsActions.OnClick)
            waitExists(modelRow("Okou"))
            modelPickerBack().performSemanticsAction(SemanticsActions.OnClick)
            waitGone(picker)
            tag("composer-model").assertDoesNotExist()
            tag("message_input").assertIsFocused()
        }
    }

    @Test
    fun switchFailureClearsTheDraftComposerAndKeepsItsDeadlineInTheModelPicker() {
        val _ = startDraftApp()
        clickThrough(text("New Message"), tag("message_input"))
        val picker = hasTestTag("composer-model") and isEnabled()
        waitExists(picker)
        val failure = hasText(str(R.string.auth_switch_workspace_failed))
        tapUnavailableWorkspaceNotification()
        waitExists(failure and inTag("conversation_feedback"))
        val feedback = tag("conversation_feedback").displayedBounds()
        assertTrue(feedback.bottom + 8.dp <= tag("chat_composer").bounds().top)
        advance(2_000)
        node(picker).performClick()
        awaitMatch(failure and inTag("model-picker")).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        dismissByDragHandle()
        waitGone(hasTestTag("model-picker"))
        node(failure and inTag("conversation_feedback")).assertIsDisplayed()
        compose.onAllNodes(failure).assertCountEquals(1)
        advanceAndExpect(3_500) { assertMissingThenDisplayed(node(failure), tag("chat_composer")) }
    }

    @Test
    fun modelBackStaysInSameSheetAndDismissClosesDirectlyWithSnackbarHandoff() {
        val _ =
            startDraftApp(releaseSend = true) { app ->
                val previous = app.fixture.chats.commandResponse
                app.fixture.chats.commandResponse = { request ->
                    if (
                        request.requestUrl?.encodedPath ==
                            "/api/chat-threads/$CHAT_PERSONAL/model-selection"
                    )
                        """{"code":"BAD_REQUEST","message":"Unavailable"}""".toJsonResponse(400)
                    else previous(request)
                }
            }
        compose.withKeyboardInput {
            awaitLabel("Personal chat").performClick()
            val editor = awaitMatch(hasTestTag("message_input") and isEnabled())
            editor.performClick().assertIsFocused().performTextInput("Model draft")
            editor.performTextInputSelection(TextRange(5))
            awaitMatch(hasTestTag("composer-model") and isEnabled()).performClick()
            waitExists(hasTestTag("chat-model-list") and isEnabled())
            val sheetDialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
            tag("chat-model-list").performClick()
            val choice = hasText("GPT 5.6 Sol") and isSelectable()
            waitExists(choice)
            compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }
            // Header Back returns from the list to the settings page in the same sheet.
            modelPickerBack().clickAndExpect { waitExists(hasTestTag("chat-model-list")) }
            waitGone(choice)
            compose.runOnIdle { assertSame(sheetDialog, ShadowDialog.getLatestDialog()) }
            // Trigger a save failure, then dismiss Model directly to the composer.
            val saveFailure = hasText("Couldn’t save the model change for this chat.")
            val inModelPicker = inTag("model-picker")
            tag("chat-model-list").performClick()
            awaitMatch(choice).clickAndExpect { waitExists(saveFailure and inModelPicker) }
            waitExists(saveFailure and inModelPicker)
            compose.runWithManualClock {
                dismissByDragHandle()
                advanceAndExpect(500) { assertMissing(tag("model-picker")) }
                node(saveFailure and inTag("conversation_feedback")).assertIsDisplayed()
                compose.onAllNodes(saveFailure).assertCountEquals(1)
            }
            node(modelMark("Okou")).assertIsDisplayed()
            assertDraftPreserved(editor, "Model draft", TextRange(5))
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun wideCenteredModelDialogSeparatesOutsideDismissFromSystemBack() {
        val _ = startDraftApp(releaseSend = true)
        val editor = awaitMatch(hasTestTag("message_input") and isEnabled())
        editor.performClick().assertIsFocused().performTextInput("Wide model")
        editor.performTextInputSelection(TextRange(4))
        awaitMatch(hasTestTag("composer-model") and isEnabled()).performClick()
        val row = hasTestTag("chat-model-list") and isEnabled()
        waitExists(row)
        val dialog = compose.runOnIdle { ShadowDialog.getLatestDialog() }
        node(row).performClick()
        val choice = hasText("GPT 5.6 Sol") and isSelectable()
        waitExists(choice)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
        // System Back returns to the settings page inside the same centered Dialog.
        compose.runOnIdle { (dialog as ComponentDialog).onBackPressedDispatcher.onBackPressed() }
        waitExists(row)
        waitGone(choice)
        compose.runOnIdle { assertSame(dialog, ShadowDialog.getLatestDialog()) }
        // Outside click closes Model directly to the composer.
        compose.runOnIdle {
            val decor = checkNotNull(dialog.window).decorView
            val downTime = SystemClock.uptimeMillis()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val event = MotionEvent.obtain(downTime, downTime, action, 1f, decor.height / 2f, 0)
                try {
                    decor.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        waitGone(hasTestTag("model-picker"))
        assertDraftPreserved(editor, "Wide model", TextRange(4))
    }

    @Test
    fun addToChatOffersFilesAndClearDraftAndLeavesTheModelToTheComposer() {
        val app = startDraftApp()
        text("New Message").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-files") and isEnabled())
        text(str(ComposerR.string.chat_options_title)).assertIsDisplayed()
        val row = tag("chat-options-files").displayedBounds()
        val title = unmergedText(str(ComposerR.string.chat_attachment_files)).bounds()
        // 16 dp row edge, the 28 dp icon slot and the 12 dp gap after it.
        assertEquals(56.dp, title.left - row.left)
        assertMissing(tag("chat-options-model"), tag("chat-options-clear"))
        dismissSheet()
        waitGone(hasTestTag("connector-sheet"))
        tag("message_input").performClick().performTextInput("Nothing to keep")
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-clear") and isEnabled())
        tag("chat-options-clear").clickAndExpect { waitGone(hasTestTag("connector-sheet")) }
        waitExists(
            hasTestTag("message_input") and hasSetTextAction() and !hasText("Nothing to keep"),
        )
        assertTrue(app.fixture.created.isEmpty())
    }

    @Test
    fun visualizationEditsTheSameDraftAndRestoresTheCaretWithoutSending() {
        val app = startDraftApp()
        text("New Message").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        val editor = tag("message_input")
        editor.performClick().performTextInput("Quarterly results")
        editor.performTextInputSelection(TextRange(4))
        tag("chat-options-button").performClick()
        waitExists(hasText("Visualization") and isEnabled())
        text("Visualization").scrollAndClick()
        waitExists(hasText("Report"))
        val inSheet = inTag("connector-sheet")
        node(hasText("Report") and inSheet).scrollAndClick().assertIsSelected()
        node(hasText("Line chart") and inSheet).scrollAndClick().assertIsOn()
        dismissSheet()
        waitGone(hasTestTag("connector-sheet"))
        assertDraftPreserved(editor, "Quarterly results", TextRange(4))
        clickBeforeNextFrame(text("Report · Line chart"), sendButton())
        awaitLabel("No preference").scrollAndClick()
        node(hasText("Line chart") and inSheet).performScrollTo().assertIsOn()
        node(hasContentDescription("Back") and inSheet).performClick()
        waitGone(hasTestTag("connector-sheet"))
        text("Line chart").assertIsDisplayed()
        desc("Clear selections").clickAndExpect { text("Line chart").assertDoesNotExist() }
        assertDraftPreserved(editor, "Quarterly results", TextRange(4))
        assertTrue(app.fixture.created.isEmpty())
    }

    @Test
    fun visualizationRemainsAvailableWhileTheModelMarkStaysHidden() {
        val _ = startDraftApp {
            it.modelFixture.onlyAuto = true
            it.modelFixture.selectAutoElsewhere()
        }
        compose.activityRule.scenario.recreate()
        waitExists(hasText("Personal chat"))
        text("New Message").performClick()
        waitExists(hasTestTag("chat-options-button") and isEnabled())
        tag("message_input").clickAndExpect { waitGone(hasTestTag("composer-model")) }
        tag("chat-options-button").performClick()
        waitExists(hasTestTag("chat-options-files") and isEnabled())
        waitGone(hasTestTag("chat-options-model"))
        text(str(ComposerR.string.chat_options_title)).assertIsDisplayed()
        text(str(ComposerR.string.visualization_title)).assertIsEnabled()
    }

    @Test
    fun existingUltrafastChatClearsToStandardPreservesEffortAndRollsBack() {
        val (app, writes) = openExistingUltrafastChat { attempt ->
            if (attempt == 2)
                """{"code":"BAD_REQUEST","message":"Unavailable"}""".toJsonResponse(400)
            else MockResponse().setResponseCode(204)
        }
        val ready = readySession()
        val inPopup = hasAnyAncestor(isPopup())
        val standardOption = hasText("Standard") and inPopup
        val fastOption = hasText("Fast") and inPopup
        val saveFailure = hasText("Couldn’t save the model change for this chat.")

        tag("chat-model-speed").assertTextContains("Ultrafast")
        chooseValue("chat-model-effort", "High")
        awaitConversation { writes.size == 1 }
        val effortWrite = writes.elementAt(0)
        assertEquals("high", effortWrite.str("reasoningEffort"))
        assertTrue("codexServiceTier" !in effortWrite)
        tag("chat-model-speed").assertTextContains("Ultrafast")

        tag("chat-model-speed").performClick()
        waitExists(standardOption)
        node(standardOption).assertIsNotSelected()
        node(fastOption).assertIsNotSelected()
        compose.onAllNodes(hasText("Ultrafast") and inPopup).assertCountEquals(0)
        node(standardOption).clickAndExpect { waitGone(standardOption) }

        waitExists(saveFailure and inTag("model-picker"))
        waitExists(hasTestTag("chat-model-speed") and hasText("Ultrafast"))
        assertEquals(2, writes.size)
        val failedClear = writes.elementAt(1)
        assertEquals(JsonNull, failedClear.getValue("codexServiceTier"))
        assertTrue("reasoningEffort" !in failedClear)

        tag("chat-model-speed").performClick()
        waitExists(standardOption)
        node(standardOption).assertIsNotSelected()
        node(fastOption).assertIsNotSelected()
        node(standardOption).clickAndExpect { waitGone(standardOption) }

        awaitConversation {
            val state = ready.chats.uiState.value
            writes.size == 3 &&
                state.conversationModelEdits(CHAT_PERSONAL)?.pending.isNullOrEmpty() &&
                state.confirmedThreads.firstOrNull { it.id == CHAT_PERSONAL }?.serviceTier == null
        }
        waitExists(hasTestTag("chat-model-speed") and hasText("Standard"))
        val confirmedClear = writes.elementAt(2)
        assertEquals(JsonNull, confirmedClear.getValue("codexServiceTier"))
        assertTrue("reasoningEffort" !in confirmedClear)

        tag("chat-model-speed").performClick()
        waitExists(standardOption)
        node(standardOption).assertIsSelected()
        node(fastOption).assertIsNotSelected()
        node(standardOption).clickAndExpect { waitGone(standardOption) }
        onIdle { assertEquals(3, writes.size) }
        assertTrue(app.modelFixture.writes.isEmpty())
    }

    @Test
    fun existingUltrafastChatSwitchesToFastAndKeepsNewChatDraftsIndependent() {
        val (app, writes) = openExistingUltrafastChat { attempt ->
            if (attempt == 1)
                """{"code":"BAD_REQUEST","message":"Unavailable"}""".toJsonResponse(400)
            else MockResponse().setResponseCode(204)
        }
        val ready = readySession()
        val inPopup = hasAnyAncestor(isPopup())
        val standardOption = hasText("Standard") and inPopup
        val fastOption = hasText("Fast") and inPopup
        val saveFailure = hasText("Couldn’t save the model change for this chat.")

        tag("chat-model-speed").assertTextContains("Ultrafast")
        chooseValue("chat-model-speed", "Fast")
        waitExists(saveFailure and inTag("model-picker"))
        waitExists(hasTestTag("chat-model-speed") and hasText("Ultrafast"))
        assertEquals(1, writes.size)
        val failedFast = writes.elementAt(0)
        assertEquals("fast", failedFast.str("codexServiceTier"))
        assertTrue("reasoningEffort" !in failedFast)

        // New-chat drafts inherit member defaults instead of the existing chat's Ultrafast tier.
        modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
        clickBackAndExpect { desc("Chats").assertExists() }
        text("New Message").performClick()
        awaitMatch(hasTestTag("message_input") and isEnabled()).performClick()
        awaitMatch(hasTestTag("composer-model") and isEnabled()).performClick()
        waitExists(modelRow("GPT 5.6 Sol"))
        waitExists(hasTestTag("chat-model-speed") and hasText("Standard"))
        tag("chat-model-speed").performClick()
        waitExists(standardOption)
        node(standardOption).assertIsSelected()
        node(fastOption).assertIsNotSelected()
        node(standardOption).clickAndExpect { waitGone(standardOption) }
        modelPickerBack().clickAndExpect { waitGone(hasTestTag("model-picker")) }
        clickBackAndExpect { desc("Chats").assertExists() }

        awaitLabel("Personal chat").performClick()
        awaitMatch(hasTestTag("message_input") and isEnabled()).performClick()
        awaitMatch(hasTestTag("composer-model") and isEnabled()).performClick()
        waitExists(hasTestTag("chat-model-speed") and hasText("Ultrafast"))
        chooseValue("chat-model-speed", "Fast")
        awaitConversation {
            val state = ready.chats.uiState.value
            writes.size == 2 &&
                state.conversationModelEdits(CHAT_PERSONAL)?.pending.isNullOrEmpty() &&
                state.confirmedThreads.firstOrNull { it.id == CHAT_PERSONAL }?.serviceTier ==
                    ChatArchiveChatThreadsItemServiceTier.PRIORITY
        }
        waitExists(hasTestTag("chat-model-speed") and hasText("Fast"))
        val confirmedFast = writes.elementAt(1)
        assertEquals("fast", confirmedFast.str("codexServiceTier"))
        assertTrue("reasoningEffort" !in confirmedFast)

        tag("chat-model-speed").performClick()
        waitExists(fastOption)
        node(fastOption).assertIsSelected()
        node(standardOption).assertIsNotSelected()
        node(fastOption).clickAndExpect { waitGone(fastOption) }
        onIdle { assertEquals(2, writes.size) }
        assertTrue(app.modelFixture.writes.isEmpty())
    }

    private fun openExistingUltrafastChat(
        onWrite: (attempt: Int) -> MockResponse,
    ): Pair<DraftModelRootApplication, ConcurrentLinkedQueue<JsonObject>> {
        val app = startDraftApp {
            it.modelFixture.gptFastAvailable = true
            it.modelFixture.gptUltrafastAvailable = true
        }
        waitExists(hasText("Personal chat"))
        val ready = readySession()
        val tail = app.fixture.chats.rowEventTail()
        fun addChange(seq: Long, kind: String, field: String, value: String) {
            val fields =
                parseJsonObject(chatEventWire(UUID.randomUUID().toString(), seq, kind = kind))
            tail += seq to JsonObject(fields + (field to JsonPrimitive(value))).toString()
        }
        addChange(24, "model_selection_updated", "selectedModel", "gpt-test")
        addChange(25, "service_tier_updated", "serviceTier", "ultrafast")
        onIdle { ready.chats.refresh() }
        awaitConversation {
            ready.chats.uiState.value.confirmedThreads
                .firstOrNull { it.id == CHAT_PERSONAL }
                ?.serviceTier == ChatArchiveChatThreadsItemServiceTier.ULTRAFAST
        }
        val writes = ConcurrentLinkedQueue<JsonObject>()
        val previous = app.fixture.chats.commandResponse
        val modelSelectionPath = "/api/chat-threads/$CHAT_PERSONAL/model-selection"
        app.fixture.chats.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == modelSelectionPath) {
                writes += parseJsonObject(request.body.clone().readUtf8())
                onWrite(writes.size)
            } else {
                previous(request)
            }
        }
        awaitLabel("Personal chat").performClick()
        awaitMatch(hasTestTag("message_input") and isEnabled()).performClick()
        awaitMatch(hasTestTag("composer-model") and isEnabled()).performClick()
        waitExists(modelRow("GPT 5.6 Sol"))
        waitExists(hasTestTag("chat-model-speed"))
        return app to writes
    }

    private inline fun <reified A : DraftModelRootApplication> startApp(
        releaseSend: Boolean = false,
        configure: (A) -> Unit = {},
    ): A =
        (compose.activity.application as A).also { app ->
            cleanupApplication = app
            configure(app)
            app.contextGate.countDown()
            if (releaseSend) app.sendGate.countDown()
        }

    private fun startDraftApp(
        releaseSend: Boolean = false,
        configure: (DraftModelRootApplication) -> Unit = {},
    ): DraftModelRootApplication = startApp(releaseSend, configure)

    private fun assertDraftPreserved(
        editor: SemanticsNodeInteraction,
        text: String,
        range: TextRange,
    ) {
        editor.assertTextContains(text).assertIsFocused()
        assertEquals(range, editor.selectionRange())
    }

    private fun inTag(name: String) = hasAnyAncestor(hasTestTag(name))

    private fun modelPickerBack() = node(hasContentDescription("Back") and inTag("model-picker"))
}
