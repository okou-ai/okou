package ai.okou.android

import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.feature.conversation.R as ConversationR
import ai.okou.android.settings.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.*
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.*
import org.robolectric.annotation.*

internal class ChatRenameFormRootTest : ChatListRootTestFixture() {
    private fun startRename(): SemanticsNodeInteraction {
        startList()
        chooseRowManagement("Rename")
        return renameEditor()
    }

    private fun renameEditor() = desc("Chat title")

    private fun interceptPersonalRename(handler: (RecordedRequest) -> MockResponse?) =
        chatApp.fixture.interceptThread("rename", handler = handler)

    private fun installPersonalRename(
        events: MutableList<Pair<Long, String>> = chatApp.fixture.rowEventTail(),
        seqFor: (Int) -> Long = { 24L + events.size },
        beforeAttempt: (attempt: Int, title: String, eventId: String) -> MockResponse? =
            { _, _, _ ->
                null
            },
    ): AtomicInteger {
        val writes = AtomicInteger()
        interceptPersonalRename { request ->
            val attempt = writes.incrementAndGet()
            val body = request.jsonBody()
            val title = body.str("title")
            val eventId = body.str("eventId")
            beforeAttempt(attempt, title, eventId)
                ?: run {
                    events += renamedChatEvent(seqFor(attempt), title, eventId)
                    httpStatusResponse(204)
                }
        }
        return writes
    }

    private fun MutableList<Pair<Long, String>>.publishTitle(
        sequence: Long,
        title: String,
        eventId: String? = null,
    ) {
        this +=
            if (eventId != null) renamedChatEvent(sequence, title, id = eventId)
            else renamedChatEvent(sequence, title)
        refreshWorkspaceChats()
        awaitConfirmedTitle(title)
    }

    private fun scrollStatusChoicesTo(label: String): SemanticsNodeInteraction {
        node(keyDefined(SemanticsProperties.SelectableGroup)).performScrollToNode(hasText(label))
        return text(label)
    }

    @Test
    fun rowManagementIdentifiesTheChatAndReturnsFromEachEditorWithoutReopeningTheMenu() {
        startList()
        chooseRowAction("Manage chat")
        val target = node(hasText("Personal chat") and inDialog())
        val back = node(hasContentDescription("Back") and inDialog())
        assertDisplayedWithout(target, text("Archive chat"), text("Mute chat"), text("Pin chat"))

        text("Rename").clickAndExpect { renameEditor().assertIsFocused() }
        back.clickAndExpect { target.assertIsDisplayed() }
        text("Status").clickAndExpect { assertDisplayed("Urgent") }
        clickThrough(back, text("Move to project"))
        node(hasText("Research") and inDialog()).assertIsDisplayed()
        back.clickAndExpect { assertDisplayed(target, text("Delete chat")) }
        assertMissing(back, text("Archive chat"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementGroupsQuickActionsAboveEdits() {
        startChatFromRow()
        waitText("Hello history")
        openChatAction("Manage chat")
        val mute = text("Mute chat").displayedBounds()
        val archive = text("Archive chat").displayedBounds()
        assertEquals(mute.top, archive.top)
        assertTrue(mute.right <= archive.left)
        assertTrue(archive.bottom <= text("Rename").bounds().top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h600dp", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementUsesReachableRowsForLargeLabels() {
        assertFontScale(2f)
        startChatFromRow()
        waitText("Hello history")
        desc("Chat actions").performClick()
        text("Manage chat").scrollAndAssertDisplayed().performClick()
        val mute = text("Mute chat").bounds()
        val archive = text("Archive chat").bounds()
        assertTrue(mute.bottom <= archive.top)
        text("Delete chat").scrollAndAssertDisplayed().assertHasClickAction()
    }

    @Test
    @KeyboardInput
    fun chatStatusRetriesFromTheListAndClearsFromTheConversation() {
        val events = chatApp.fixture.rowEventTail()
        val gate = LatchGate()
        val writes =
            installPersonalRename(events) { attempt, _, _ ->
                if (attempt == 1) {
                    gate.release.await()
                    httpStatusResponse(400)
                } else null
            }
        startList()
        chatRow().focusAndPress(Key.Menu)
        clickThrough("Manage chat", "Status")
        val urgent = text("Urgent")
        val choiceBounds = urgent.bounds()
        val failure = str(ChatListR.string.chat_status_failed)
        text(failure).assertDoesNotExist()
        gate.holdWhile {
            urgent.performClick()
            waitFor { writes.get() == 1 }
            urgent.assertIsNotEnabled()
            assertEquals(choiceBounds, urgent.bounds())
            text("Done").assertIsNotEnabled()
            assertEquals("Personal chat", thread()?.title)
            events.publishTitle(24, "Updated chat")
            desc(UiR.string.settings_saving).assertIsDisplayed()
            urgent.assertIsNotEnabled()
        }
        waitText(failure)
        assertEquals(choiceBounds, urgent.bounds())
        urgent.assertEnabledAndClick()
        // As on iOS, the status emoji stands in the row's status column, read first in its state.
        waitExists(hasChatRow() and hasText("Updated chat") and rowStatus("🔥") and isFocused())
        assertMissing(urgent, text(failure))
        chatRow().performClick()
        chooseConversationManagement("Status")
        urgent.assertIsSelected().clickAndExpect { urgent.assertDoesNotExist() }
        chooseConversationManagement("Status")
        scrollStatusChoicesTo("Clear status").clickAndExpect { waitText("Updated chat") }
        assertMissing("Clear status")
        assertEquals(3, writes.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun chatStatusKeepsTheFailureAndRetryWhenNarrowingHidesTheList() {
        val writes = installPersonalRename { attempt, _, _ ->
            if (attempt == 1) httpStatusResponse(400) else null
        }
        startChatFromRow()
        chooseRowManagement("Status")
        text("Urgent").performClick()
        val failure = str(ChatListR.string.chat_status_failed)
        waitText(failure)
        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("en-rUS-w400dp-h800dp")
            recreate()
            assertMissingThenDisplayed(tag("chat_list"), text(failure))
            advanceAndExpect(FEEDBACK_TIMEOUT_MILLIS) { text(failure).assertDoesNotExist() }
            assertEquals(1, writes.get())
            text("Urgent").assertIsDisplayed().assertEnabledAndClick()
            waitText("🔥 Personal chat")
            assertMissing(text("Urgent"), text(failure))
            assertEquals(2, writes.get())
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    fun clearingStatusKeepsItsProgressRowWhenSyncRemovesTheEmoji() {
        val events = chatApp.fixture.rowEventTail()
        val gate = LatchGate()
        interceptPersonalRename {
            gate.hold(10)
            httpStatusResponse(400)
        }
        startList()
        events.publishTitle(24, "🔥 Personal chat")
        chooseRowManagement("Status")
        val clear = scrollStatusChoicesTo("Clear status")
        val bounds = clear.bounds()
        gate.holdWhile {
            clear.clickAndExpect { waitStarted(gate) }
            events.publishTitle(25, "Synced chat")
            clear.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(bounds, clear.bounds())
            desc(UiR.string.settings_saving).assertIsDisplayed()
        }
        waitText(str(ChatListR.string.chat_status_failed))
        clear.assertDoesNotExist()
        text("Shipped").assertIsEnabled()
        assertEquals("Synced chat", thread()?.title)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h400dp")
    fun chatStatusUsesTheLatestTitleAndKeepsTheLastChoiceReachable() {
        val events = chatApp.fixture.rowEventTail()
        installPersonalRename(events)
        startList()
        chooseRowManagement("Status")
        events.publishTitle(24, "🇯🇵 ✅ New 👩🏽‍💻 title")
        scrollStatusChoicesTo("Current status").assertIsSelected()
        scrollStatusChoicesTo("Remove first emoji").assertIsDisplayed()
        text("Shipped").assertDisplayedAndClick()
        waitExists(hasChatRow() and hasText("✅ New 👩🏽‍💻 title") and rowStatus("🚀"))
        text("Shipped").assertDoesNotExist()
    }

    @Test
    @KeyboardInput
    fun rejectedChatRenameKeepsEditingStateFromTheListAndConversation() {
        val requests = AtomicInteger()
        interceptPersonalRename {
            requests.incrementAndGet()
            httpStatusResponse(400)
        }
        startList()
        val editor = node(hasSetTextAction() and hasContentDescription("Chat title"))
        fun rejectRename(proposed: String) {
            clickThrough("Manage chat", "Rename")
            val save = text("Save")
            save.assertIsNotEnabled()
            editor.replaceTextAndExpect("   Personal chat  ") { save.assertIsNotEnabled() }
            editor.replaceAndSelect(proposed, TextRange(2, 6)).assertIsFocused()
            save.clickAndExpect { waitText(SAVE_FAILED) }
            editor.assertTextContains(proposed).assertIsFocused()
            assertEquals(TextRange(2, 6), editor.selectionRange())
            save.assertIsEnabled()
            recreate()
            editor.assertTextContains(proposed).assertIsFocused()
            assertEquals(TextRange(2, 6), editor.selectionRange())
            text("Cancel").clickAndExpect { text(SAVE_FAILED).assertDoesNotExist() }
        }
        val personal = chatRow()
        personal.focusAndPress(Key.Menu)
        rejectRename("Draft list title")
        personal.assertIsFocused().performClick()
        val actions = desc("Chat actions")
        actions.focusAndPress(Key.Enter)
        rejectRename("Draft conversation title")
        actions.assertIsFocused()
        assertDisplayed("Personal chat")
        assertEquals(2, requests.get())
    }

    @Test
    @KeyboardInput
    fun cancellingProjectRenameRestoresTheKeyboardOriginAfterRecreation() {
        startList()
        val project = text("Research")
        val editor = desc("Project name")
        project.focusAndPress(Key.Menu)
        clickThrough("Rename", "Cancel")
        project.assertIsFocused()
        project.press(Key.Menu)
        text("Rename").clickAndExpect { editor.assertIsFocused() }
        recreate()
        editor.assertIsFocused()
        text("Cancel").clickAndExpect { editor.assertDoesNotExist() }
        project.assertIsFocused()
    }

    @Test
    fun chatRenameUsesTheLatestConfirmedNameWhileKeepingEditsAndSelection() {
        val events = chatApp.fixture.rowEventTail()
        val editor = startRename()
        val save = text("Save")
        val saveBounds = save.bounds()
        assertMissing("Leading and trailing spaces are removed.")
        editor.performTextReplacement("")
        val required = str(UiR.string.okou_name_required)
        unmergedText(required).assertIsDisplayed()
        editor.assert(errorState(required))
        save.assertIsNotEnabled()
        assertEquals(saveBounds, save.bounds())
        editor.performTextReplacement("Personal chat")
        events.publishTitle(24, "Remote title", HISTORY_LAST_EVENT)
        editor.assertTextContains("Remote title").assertIsFocused()
        save.assertIsNotEnabled()
        editor.replaceAndSelect("Personal chat", TextRange(1, 4))
        save.assertIsEnabled()
        events.publishTitle(25, "Newer title")
        editor.assertTextContains("Personal chat").assertIsFocused()
        assertEquals(TextRange(1, 4), editor.selectionRange())
        save.assertIsEnabled()
        events.publishTitle(26, "Personal chat")
        editor.assertTextContains("Personal chat")
        save.assertIsNotEnabled()
        editor.replaceTextAndExpect("  Personal chat  ") { save.assertIsNotEnabled() }
        events.publishTitle(27, "Final title")
        editor.assertTextContains("  Personal chat  ")
        save.assertIsEnabled()
        editor.replaceTextAndExpect("Final title") { save.assertIsNotEnabled() }
        events.publishTitle(28, "Settled title")
        editor.assertTextContains("Settled title")
        save.assertIsNotEnabled()
    }

    @Test
    fun lateCanonicalChatTitleKeepsNewEditsOpen() {
        val events = chatApp.fixture.rowEventTail()
        interceptPersonalRename { httpStatusResponse(400) }
        val editor = startRename()
        editor.performTextReplacement("First title")
        text("Save").clickAndExpect { waitText(SAVE_FAILED) }
        editor.replaceAndSelect("New draft", TextRange(0, 3))
        events.publishTitle(24, "First title", HISTORY_LAST_EVENT)
        editor.assertTextContains("New draft").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        text("Save").assertIsEnabled()
    }

    @Test
    fun renamingFromTheConversationShowsTheConfirmedTitleWithoutASnackbar() {
        installPersonalRename()
        startChatFromRow()
        chooseConversationManagement("Rename")
        val editor = renameEditor()
        editor.performTextReplacement("Renamed conversation")
        text("Save").performClick()

        waitExists(hasText("Renamed conversation") and !hasSetTextAction())
        assertMissing(editor, text("Chat title saved"))
        assertDisplayed("Renamed conversation")
    }

    @Test
    fun chatRenameClosesWhenItsEventArrivesWithALaterTitle() {
        val events = chatApp.fixture.rowEventTail()
        val submittedId = AtomicReference<String>()
        val gate = LatchGate()
        interceptPersonalRename { request ->
            submittedId.set(request.commandEventId())
            gate.release.await()
            httpStatusResponse(204)
        }
        startList()
        gate.holdWhile {
            val row = chatRow()
            chooseRowManagement("Rename")
            val editor = renameEditor()
            editor.performTextReplacement("Submitted title")
            text("Save").clickAndExpect { waitFor { submittedId.get() != null } }
            events += renamedChatEvent(24, "Submitted title", id = checkNotNull(submittedId.get()))
            events.publishTitle(25, "Newer title", HISTORY_LAST_EVENT)
            assertMissing(editor, text("Chat title saved"))
            row.assert(hasText("Newer title"))
            chooseRowManagement("Rename")
            editor.assertTextContains("Newer title")
            text("Save").assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h892dp")
    fun ambiguousChatRenameReportsFailureForANewerDraftAndRestoresSave() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val firstEvent = AtomicReference<String>()
        val gate = LatchGate()
        val reads = AtomicInteger()
        val readEvents = fixture.events
        fixture.events = { request ->
            reads.incrementAndGet()
            readEvents(request)
        }
        val requests =
            installPersonalRename(events, seqFor = { 26L }) { attempt, name, id ->
                if (attempt == 1) {
                    check(name == "Design notes")
                    firstEvent.set(id)
                    gate.release.await()
                    httpStatusResponse(503)
                } else {
                    check(name == "New draft")
                    check(id != firstEvent.get())
                    null
                }
            }
        val editor = startRename()
        editor.assertWidthIsEqualTo(608.dp)
        val bounds = editor.bounds()
        assertTrue(bounds.bottom - bounds.top >= 56.dp)
        val selection = TextRange(3, 9)
        editor.replaceAndSelect("   Design notes  ", selection)
        val save = text("Save")
        val saveBounds = save.bounds()
        val beforeSave = reads.get()
        gate.holdWhile {
            save.performClick()
            waitFor { firstEvent.get() != null }
            text("Saving…").assertIsNotEnabled()
            editor.replaceAndSelect("New draft", selection)
        }
        waitText(SAVE_FAILED)
        editor.assertTextContains("New draft").assert(errorState(SAVE_FAILED))
        assertEquals(selection, editor.selectionRange())
        assertEquals(saveBounds, save.assertIsEnabled().bounds())
        assertEquals(beforeSave, reads.get())
        assertEquals("Personal chat", thread()?.title)
        recreate()
        waitText(SAVE_FAILED)
        editor.assertTextContains("New draft").assertIsFocused()
        events += renamedChatEvent(24, "Design notes", id = checkNotNull(firstEvent.get()))
        events.publishTitle(25, "Remote title", HISTORY_LAST_EVENT)
        editor.assertTextContains("New draft")
        assertMissing(text(SAVE_FAILED), text("Chat title saved"))
        save.assertIsEnabled().clickAndExpect { waitExists(hasChatRow() and hasText("New draft")) }
        assertMissing(editor, text("Chat title saved"))
        assertDisplayed("New draft")
        assertEquals(2, requests.get())
    }

    @Test
    fun renameReceiptKeepsTheOldTitleWhenReenteredWhileSaving() {
        val gate = LatchGate()
        installPersonalRename { _, _, _ ->
            gate.hold()
            null
        }
        val editor = startRename()
        val save = text("Save")
        editor.performTextReplacement("Submitted title")
        gate.holdWhile {
            save.clickAndExpect { waitStarted(gate) }
            text("Saving…").assertIsNotEnabled()
            editor.replaceAndSelect("Personal chat", TextRange(0, 3))
            editor.assertTextContains("Personal chat").assertIsFocused()
        }
        waitExists(hasText("Save") and isEnabled())
        editor.assertTextContains("Personal chat").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        editor.replaceTextAndExpect("Submitted title") { save.assertIsNotEnabled() }
        assertDisplayedWithout(editor, text("Chat title saved"))
    }

    private val unreadRow = stateDesc("Unread")

    private fun chatsModel() = readySession().chats

    private fun awaitReadRequests(fixture: ChatApi, count: Int, timeoutMs: Long = 5_000) =
        waitIdle(timeoutMs) { fixture.readRequests.get() == count }

    private fun withCachedFixture(
        warm: Boolean = true,
        setup: (ChatApi) -> Unit = {},
        block: (ChatApi, () -> LatchGate) -> Unit,
    ) {
        val fixture = chatApp.fixture
        val markReadResponse = fixture.historyMarkRead
        val activeGates = mutableListOf<LatchGate>()
        val restores = mutableListOf<() -> Unit>()
        try {
            setup(fixture)
            startList()
            if (warm)
                waitFor { readySession().entries.warming.state.value.phase == ChatReadPhase.Ready }
            block(fixture) {
                LatchGate().also { gate ->
                    activeGates += gate
                    restores += fixture.gateHistoryReads(gate)
                }
            }
        } finally {
            activeGates.forEach { it.release.countDown() }
            restores.asReversed().forEach { it() }
            fixture.historyMarkRead = markReadResponse
        }
    }

    private fun ChatApi.configureUnreadReceipt(
        unread: AtomicBoolean,
        beforeMarkRead: () -> Unit = {},
    ) {
        indicators = { unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { unread.get() }) }
        val markRead = historyMarkRead
        historyMarkRead = {
            beforeMarkRead()
            unread.set(false)
            markRead()
        }
    }

    @Test
    fun compactQuickBackFromWarmedUnreadChatClearsUnreadBeforeHistorySyncFinishes() {
        val unread = AtomicBoolean(true)
        withCachedFixture(setup = { it.configureUnreadReceipt(unread) }) { fixture, gateHistory ->
            val sync = gateHistory()
            openFilter("Unread")
            setResearchExpanded(true)
            val row = chatRow(CHAT_IN_PROJECT)
            row.performClick()
            waitText("Native history", substring = true, timeoutMillis = 5_000)
            waitIdle(5_000) { sync.isStarted && fixture.readRequests.get() == 1 }
            assertNull(readySession().history.uiState.value.confirmation)
            clickBackAndExpect { assertDisplayedWithout(text("No unread chats"), row) }

            sync.release.signalAndAwait { awaitHistoryPhase(HistoryPhase.Ready) }
            compose.expectAfterIdle { assertEquals(1, fixture.readRequests.get()) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun twoPaneWarmedUnreadChatClearsDotAndProjectCountBeforeHistorySyncAndReceiptFinish() =
        withGate { receipt ->
            val unread = AtomicBoolean(true)
            withCachedFixture(
                setup = { fixture -> fixture.configureUnreadReceipt(unread, { receipt.hold() }) },
            ) { fixture, gateHistory ->
                val sync = gateHistory()
                val unreadCount = stateDesc("Unread 1")
                val project = node(hasText("Research") and inTag("chat_list")).assert(unreadCount)
                setResearchExpanded(true)
                val projectChat = chatRow(CHAT_IN_PROJECT)
                projectChat.assert(unreadRow).performClick()
                waitText("Native history", substring = true, timeoutMillis = 5_000)
                waitIdle(5_000) {
                    receipt.isStarted && !chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT)
                }
                assertNull(readySession().history.uiState.value.confirmation)
                projectChat.assertIsDisplayed().assert(!unreadRow)
                setResearchExpanded(false)
                project.assert(!unreadCount)

                receipt.release.countDown()
                sync.release.countDown()
                waitIdle {
                    readySession().history.uiState.value.phase == HistoryPhase.Ready &&
                        chatsModel().uiState.value.indicators?.unreadAt?.isEmpty() == true
                }
                compose.expectAfterIdle { assertEquals(1, fixture.readRequests.get()) }
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun staleCachedTranscriptPreservesUnreadUntilNewerReplyArrives() {
        val newer = "2026-11-13T00:00:01.000Z"
        val newerRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val unreadAt = AtomicBoolean(false)
        val readSettled = AtomicBoolean(false)
        withCachedFixture(
            setup = { fixture ->
                fixture.indicators = {
                    val at =
                        when {
                            readSettled.get() -> null
                            unreadAt.get() -> newer
                            else -> CHAT_DATE
                        }
                    unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { at != null }, at ?: CHAT_DATE)
                }
                fixture.historyMarkRead = {
                    readSettled.set(true)
                    """{"lastReadAt":"$newer"}""".toJsonResponse()
                }
            },
        ) { fixture, gateHistory ->
            unreadAt.set(true)
            fixture.setChatHistory(
                promptEventWire("input", 17, "Hello history", CHAT_IN_PROJECT),
                historyEventWire("output", 23, CHAT_IN_PROJECT),
                completedEventWire(thread = CHAT_IN_PROJECT),
                replyEventWire(
                    "output-newer",
                    38,
                    "**Fresh reply** after warming",
                    thread = CHAT_IN_PROJECT,
                    run = newerRun,
                    createdAt = newer,
                ),
                completedEventWire(
                    "88888888-8888-4888-8888-888888888889",
                    39,
                    CHAT_IN_PROJECT,
                    newerRun,
                    newer,
                ),
                thread = CHAT_IN_PROJECT,
            )
            val sync = gateHistory()
            compose.runOnIdle { chatsModel().refreshIndicators() }
            waitIdle(5_000) {
                chatsModel().uiState.value.displayUnreadAt?.get(CHAT_IN_PROJECT) == newer
            }
            setResearchExpanded(true)
            val projectChat = chatRow(CHAT_IN_PROJECT)
            projectChat.assert(unreadRow).performClick()
            waitText("Native history", substring = true, timeoutMillis = 5_000)
            compose.expectAfterIdle { assertEquals(0, fixture.readRequests.get()) }
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            projectChat.assert(unreadRow)

            sync.release.signalAndAwait { waitText("Fresh reply", substring = true) }
            awaitReadRequests(fixture, 1, timeoutMs = 10_000)
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            projectChat.assert(!unreadRow)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun scrolledUpCachedUnreadChatPreservesUnreadAndMarksReadOnNewReplyJumpBeforeSyncFinishes() {
        val longRows =
            (1..12).flatMap { turn ->
                val inputSeq = turn * 2L - 1
                val replySeq = turn * 2L
                val turnRun = "99999999-9999-4999-8999-${turn.toString().padStart(12, '0')}"
                val promptText = if (turn == 1) "First turn question" else "Question $turn"
                listOf(
                    promptEventWire(
                        "00000000-0000-4000-8000-${inputSeq.toString().padStart(12, '0')}",
                        inputSeq,
                        promptText,
                        CHAT_IN_PROJECT,
                        turnRun,
                    ),
                    replyEventWire(
                        "00000000-0000-4000-8000-${replySeq.toString().padStart(12, '0')}",
                        replySeq,
                        "Detailed answer $turn\n\nLine two for turn $turn",
                        thread = CHAT_IN_PROJECT,
                        run = turnRun,
                    ),
                )
            } +
                completedEventWire(
                    thread = CHAT_IN_PROJECT,
                    run = "99999999-9999-4999-8999-000000000012",
                )
        val unread = AtomicBoolean(false)
        withCachedFixture(
            warm = false,
            setup = { fixture ->
                fixture.setHistoryEvents(CHAT_IN_PROJECT, longRows)
                fixture.configureUnreadReceipt(unread)
            },
        ) { fixture, gateHistory ->
            setResearchExpanded(true)
            chatRow(CHAT_IN_PROJECT).clickAndExpect { awaitHistoryPhase(HistoryPhase.Ready) }
            awaitReadRequests(fixture, 1)
            // Scroll away from the latest reply so a reading anchor is persisted.
            tag("conversation")
                .performScrollToNode(hasText("First turn question", substring = true))
            waitText("First turn question", substring = true, timeoutMillis = 5_000)
            compose.waitForIdle()
            clickBackAndExpect { waitTag("chat_list", 5_000) }
            unread.set(true)
            compose.runOnIdle { chatsModel().refreshIndicators() }
            waitIdle(5_000) { chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT) }
            val sync = gateHistory()
            chatRow(CHAT_IN_PROJECT).performClick()
            val newReply = hasContentDescription(str(ConversationR.string.conversation_new_reply))
            waitExists(newReply)
            compose.expectAfterIdle { assertEquals(1, fixture.readRequests.get()) }
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            // Jumping to the latest cached reply marks read immediately while sync is still gated.
            node(newReply).clickAndExpect { awaitReadRequests(fixture, 2) }
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            assertNull(readySession().history.uiState.value.confirmation)

            sync.release.signalAndAwait { awaitHistoryPhase(HistoryPhase.Ready) }
            compose.expectAfterIdle { assertEquals(2, fixture.readRequests.get()) }
        }
    }

    @Test
    @KeyboardInput
    fun backToInboxKeepsKeyboardFocusWhenUnreadResultsChange() {
        val app = chatApp
        val unread = AtomicBoolean(true)
        app.fixture.indicators = { unreadIndicatorsResponse(CHAT_PERSONAL.takeIf { unread.get() }) }
        startList()
        openFilter("Unread")
        assertDisplayed("Personal chat")
        val back = text("Show all chats").requestFocusAndAssert()
        unread.set(false)
        refreshWorkspaceChats()
        waitText("No unread chats", timeoutMillis = 5_000)
        back.assertDisplayedAndFocused()
        unread.set(true)
        refreshWorkspaceChats()
        waitText("Personal chat", timeoutMillis = 5_000)
        back.assertIsFocused()
        back.press(Key.Enter)
        tag("chat_list").assertIsFocused()
        back.assertDoesNotExist()
    }
}

/** A chat row whose status column shows [emoji]: TalkBack reads it first in the row's state. */
private fun rowStatus(emoji: String) =
    SemanticsMatcher("Row status $emoji") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.startsWith(emoji) == true
    }
