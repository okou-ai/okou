package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatListReadFailure
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.displayUnreadAt
import ai.okou.android.chat.isUnread
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.push.NotificationDestination
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.share.IncomingShare
import android.content.Intent
import android.os.Looper
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import androidx.annotation.StringRes
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

private const val FEEDBACK_TIMEOUT_MILLIS = 5_000L
private const val SAVE_FAILED = "Couldn’t save. Your changes are kept."
private const val LINK_UNAVAILABLE = "This conversation link is unavailable."
private const val PROJECT_DELETE_FAILED = "Couldn’t delete the Project."
private const val CHAT_DELETE_FAILED = "Couldn’t delete the chat."

open class ChatListApplication : TestOkouApplication() {
    lateinit var fixture: ChatListApiFixture
    lateinit var cacheSnapshot: ChatCacheSnapshot
    val responseGate = CountDownLatch(1)

    override fun onCreate() {
        fixture = ChatListApiFixture()
        fixture.beforeResponse = { responseGate.await() }
        chatService = fixture.service
        searchService = fixture.service
        cacheSnapshot = ChatCacheSnapshot(noBackupFilesDir.resolve("chat-list"), chatCache)
        super.onCreate()
    }
}

class ChatListDraftApplication : ChatListApplication() {
    override fun onCreate() {
        super.onCreate()
        composerService = fixture.service
    }
}

class AssistantRecoveryFirstReadApplication : ChatListApplication() {
    val models = CompletableDeferred<UserModelCatalog>()

    override fun onCreate() {
        super.onCreate()
        recoveryService =
            object : AssistantRecoveryService by TestAssistantRecoveryService() {
                override suspend fun userModels() = models.await()
            }
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(RecoveryApiFixture.input(), RecoveryApiFixture.failure("execution_timeout")),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatRenameFormRootTest : ChatListRootTestFixture() {
    private fun renameEditor() = desc("New name")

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
        target.assertIsDisplayed()
        assertMissing(text("Archive chat"), text("Mute chat"), text("Pin chat"))

        text("Rename chat").performClick()
        renameEditor().assertIsFocused()
        back.performClick()
        target.assertIsDisplayed()
        text("Chat status").performClick()
        text("Urgent").assertIsDisplayed()
        back.performClick()
        text("Move chat").performClick()
        node(hasText("Research") and inDialog()).assertIsDisplayed()
        back.performClick()
        target.assertIsDisplayed()
        text("Delete chat").assertIsDisplayed()
        assertMissing(back, text("Archive chat"))
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementGroupsQuickActionsAboveEdits() {
        startList()
        chatRow().performClick()
        waitText("Hello history")
        openChatAction("Manage chat")
        val mute = text("Mute chat").assertIsDisplayed().bounds()
        val archive = text("Archive chat").assertIsDisplayed().bounds()
        assertEquals(mute.top, archive.top)
        assertTrue(mute.right <= archive.left)
        assertTrue(archive.bottom <= text("Rename chat").bounds().top)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h600dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementUsesReachableRowsForLargeLabels() = withLargeText {
        startList()
        chatRow().performClick()
        waitText("Hello history")
        desc("Chat actions").performClick()
        text("Manage chat").performScrollTo().assertIsDisplayed().performClick()
        val mute = text("Mute chat").bounds()
        val archive = text("Archive chat").bounds()
        assertTrue(mute.bottom <= archive.top)
        text("Delete chat").performScrollTo().assertIsDisplayed().assertHasClickAction()
    }

    @Test
    fun chatStatusRetriesFromTheListAndClearsFromTheConversation() = withKeyboardMode {
        val events = chatApp.fixture.rowEventTail()
        val gate = RequestGate()
        val writes =
            installPersonalRename(events) { attempt, _, _ ->
                if (attempt == 1) {
                    gate.hold()
                    httpStatusResponse(400)
                } else null
            }
        startList()
        chatRow().focusAndPress(Key.Menu)
        text("Manage chat").focusAndPress(Key.Enter)
        text("Chat status").performClick()
        val urgent = text("Urgent")
        val choiceBounds = urgent.bounds()
        val failure = str(R.string.chat_status_failed)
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
        urgent.assertIsEnabled().performClick()
        waitOne(hasChatRow() and hasText("🔥 Updated chat") and isFocused())
        assertMissing(urgent, text(failure))

        chatRow().performClick()
        chooseConversationManagement("Chat status")
        urgent.assertIsSelected().performClick()
        urgent.assertDoesNotExist()
        chooseConversationManagement("Chat status")
        scrollStatusChoicesTo("Clear status").performClick()
        waitText("Updated chat")
        text("Clear status").assertDoesNotExist()
        assertEquals(3, writes.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun chatStatusKeepsTheFailureAndRetryWhenNarrowingHidesTheList() {
        val writes = installPersonalRename { attempt, _, _ ->
            if (attempt == 1) httpStatusResponse(400) else null
        }
        startList()
        chatRow().performClick()
        chooseRowManagement("Chat status")
        text("Urgent").performClick()
        val failure = str(R.string.chat_status_failed)
        waitText(failure)

        withQualifiers("en-rUS-w400dp-h800dp", recreate = ::recreate) {
            tag("chat_list").assertDoesNotExist()
            text(failure).assertIsDisplayed()
            advance(FEEDBACK_TIMEOUT_MILLIS)
            text(failure).assertDoesNotExist()
            assertEquals(1, writes.get())
            text("Urgent").assertIsDisplayed().assertIsEnabled().performClick()
            waitText("🔥 Personal chat")
            assertMissing(text("Urgent"), text(failure))
            assertEquals(2, writes.get())
        }
    }

    @Test
    fun clearingStatusKeepsItsProgressRowWhenSyncRemovesTheEmoji() {
        val events = chatApp.fixture.rowEventTail()
        val gate = RequestGate()
        interceptPersonalRename {
            gate.enterChecked()
            httpStatusResponse(400)
        }
        startList()
        events.publishTitle(24, "🔥 Personal chat")
        chooseRowManagement("Chat status")
        val clear = scrollStatusChoicesTo("Clear status")
        val bounds = clear.bounds()
        gate.holdWhile {
            clear.performClick()
            waitStarted(gate)
            events.publishTitle(25, "Synced chat")
            clear.assertIsDisplayed().assertIsNotEnabled()
            assertEquals(bounds, clear.bounds())
            desc(UiR.string.settings_saving).assertIsDisplayed()
        }
        waitText(str(R.string.chat_status_failed))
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
        chooseRowManagement("Chat status")
        events.publishTitle(24, "🇯🇵 ✅ New 👩🏽‍💻 title")
        scrollStatusChoicesTo("Current status").assertIsSelected()
        scrollStatusChoicesTo("Remove first emoji").assertIsDisplayed()
        text("Shipped").assertIsDisplayed().performClick()
        waitOne(hasChatRow() and hasText("🚀 ✅ New 👩🏽‍💻 title"))
        text("Shipped").assertDoesNotExist()
    }

    @Test
    fun rejectedChatRenameKeepsEditingStateFromTheListAndConversation() = withKeyboardMode {
        val requests = AtomicInteger()
        interceptPersonalRename {
            requests.incrementAndGet()
            httpStatusResponse(400)
        }
        startList()
        val editor = node(hasSetTextAction() and hasContentDescription("New name"))

        fun rejectRename(proposed: String) {
            text("Manage chat").performClick()
            text("Rename chat").performClick()
            val save = text("Save")
            save.assertIsNotEnabled()
            editor.performTextReplacement("   Personal chat  ")
            save.assertIsNotEnabled()
            editor.replaceAndSelect(proposed, TextRange(2, 6)).assertIsFocused()
            editor.performImeAction()
            waitText(SAVE_FAILED)
            editor.assertTextContains(proposed).assertIsFocused()
            assertEquals(TextRange(2, 6), editor.selectionRange())
            save.assertIsEnabled()
            recreate()
            editor.assertTextContains(proposed).assertIsFocused()
            assertEquals(TextRange(2, 6), editor.selectionRange())
            text("Cancel").performClick()
            text(SAVE_FAILED).assertDoesNotExist()
        }

        val personal = chatRow()
        personal.focusAndPress(Key.Menu)
        rejectRename("Draft list title")
        personal.assertIsFocused().performClick()
        val actions = desc("Chat actions")
        actions.focusAndPress(Key.Enter)
        rejectRename("Draft conversation title")
        actions.assertIsFocused()
        text("Personal chat").assertIsDisplayed()
        assertEquals(2, requests.get())
    }

    @Test
    fun cancellingProjectRenameRestoresTheKeyboardOriginAfterRecreation() = withKeyboardMode {
        startList()
        val project = text("Research")
        val editor = desc("Project name")
        project.focusAndPress(Key.Menu)
        text("Rename").performClick()
        text("Cancel").performClick()
        project.assertIsFocused()

        project.press(Key.Menu)
        text("Rename").performClick()
        editor.assertIsFocused()

        recreate()
        editor.assertIsFocused()
        text("Cancel").performClick()

        editor.assertDoesNotExist()
        project.assertIsFocused()
    }

    @Test
    fun chatRenameUsesTheLatestConfirmedNameWhileKeepingEditsAndSelection() {
        val events = chatApp.fixture.rowEventTail()
        startList()
        chooseRowManagement("Rename chat")
        val editor = renameEditor()
        val save = text("Save")
        val saveBounds = save.bounds()
        text("Leading and trailing spaces are removed.").assertDoesNotExist()
        editor.performTextReplacement("")
        val required = str(UiR.string.okou_name_required)
        text(required, useUnmergedTree = true).assertIsDisplayed()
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

        editor.performTextReplacement("  Personal chat  ")
        save.assertIsNotEnabled()
        events.publishTitle(27, "Final title")
        editor.assertTextContains("  Personal chat  ")
        save.assertIsEnabled()

        editor.performTextReplacement("Final title")
        save.assertIsNotEnabled()
        events.publishTitle(28, "Settled title")
        editor.assertTextContains("Settled title")
        save.assertIsNotEnabled()
    }

    @Test
    fun lateCanonicalChatTitleKeepsNewEditsOpen() {
        val events = chatApp.fixture.rowEventTail()
        interceptPersonalRename { httpStatusResponse(400) }
        startList()
        chooseRowManagement("Rename chat")
        val editor = renameEditor()
        editor.performTextReplacement("First title")
        text("Save").performClick()
        waitText(SAVE_FAILED)

        editor.replaceAndSelect("New draft", TextRange(0, 3))
        events.publishTitle(24, "First title", HISTORY_LAST_EVENT)

        editor.assertTextContains("New draft").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        text("Save").assertIsEnabled()
    }

    @Test
    fun renamingFromTheConversationShowsTheConfirmedTitleWithoutASnackbar() {
        installPersonalRename()
        startList()
        chatRow().performClick()
        chooseConversationManagement("Rename chat")
        val editor = renameEditor()
        editor.performTextReplacement("Renamed conversation")
        text("Save").performClick()

        waitOne(hasText("Renamed conversation") and !hasSetTextAction())
        assertMissing(editor, text("Chat title saved"))
        text("Renamed conversation").assertIsDisplayed()
    }

    @Test
    fun chatRenameClosesWhenItsEventArrivesWithALaterTitle() {
        val events = chatApp.fixture.rowEventTail()
        val submittedId = AtomicReference<String>()
        val gate = RequestGate()
        interceptPersonalRename { request ->
            submittedId.set(request.commandEventId())
            gate.hold()
            httpStatusResponse(204)
        }
        startList()

        gate.holdWhile {
            val row = chatRow()
            chooseRowManagement("Rename chat")
            val editor = renameEditor()
            editor.performTextReplacement("Submitted title")
            text("Save").performClick()
            waitFor { submittedId.get() != null }
            events += renamedChatEvent(24, "Submitted title", id = checkNotNull(submittedId.get()))
            events.publishTitle(25, "Newer title", HISTORY_LAST_EVENT)

            assertMissing(editor, text("Chat title saved"))
            row.assert(hasText("Newer title"))
            chooseRowManagement("Rename chat")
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
        val gate = RequestGate()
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
                    gate.hold()
                    httpStatusResponse(503)
                } else {
                    check(name == "New draft")
                    check(id != firstEvent.get())
                    null
                }
            }
        startList()
        chooseRowManagement("Rename chat")
        val editor = renameEditor()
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
        save.assertIsEnabled().performClick()
        waitOne(hasChatRow() and hasText("New draft"))
        assertMissing(editor, text("Chat title saved"))
        text("New draft").assertIsDisplayed()
        assertEquals(2, requests.get())
    }

    @Test
    fun renameReceiptKeepsTheOldTitleWhenReenteredWhileSaving() {
        val gate = RequestGate()
        installPersonalRename { _, _, _ ->
            gate.enter()
            null
        }
        startList()
        chooseRowManagement("Rename chat")
        val editor = renameEditor()
        val save = text("Save")
        editor.performTextReplacement("Submitted title")
        gate.holdWhile {
            save.performClick()
            waitStarted(gate)
            text("Saving…").assertIsNotEnabled()
            editor.replaceAndSelect("Personal chat", TextRange(0, 3))
            editor.assertTextContains("Personal chat").assertIsFocused()
        }
        waitOne(hasText("Save") and isEnabled())
        editor.assertTextContains("Personal chat").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        editor.performTextReplacement("Submitted title")
        save.assertIsNotEnabled()
        editor.assertIsDisplayed()
        text("Chat title saved").assertDoesNotExist()
    }

    private val unreadRow = stateDesc("Unread")

    private fun chatsModel() = readySession().chats

    private fun awaitReadRequests(
        fixture: ChatListApiFixture,
        count: Int,
        timeoutMs: Long = 5_000,
    ) = waitIdle(timeoutMs) { fixture.readRequests.get() == count }

    private fun withCachedFixture(
        warm: Boolean = true,
        setup: (ChatListApiFixture) -> Unit = {},
        block: (ChatListApiFixture, () -> RequestGate) -> Unit,
    ) {
        val fixture = chatApp.fixture
        val markReadResponse = fixture.historyMarkRead
        val activeGates = mutableListOf<RequestGate>()
        val restores = mutableListOf<() -> Unit>()
        try {
            setup(fixture)
            startList()
            if (warm) waitFor { chatsModel().warming.state.value.phase == ChatReadPhase.Ready }
            block(fixture) {
                RequestGate().also { gate ->
                    activeGates += gate
                    restores += fixture.gateHistoryReads(gate)
                }
            }
        } finally {
            activeGates.forEach(RequestGate::release)
            restores.asReversed().forEach { it() }
            fixture.historyMarkRead = markReadResponse
        }
    }

    private fun ChatListApiFixture.configureUnreadReceipt(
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
            assertNull(chatsModel().history.uiState.value.confirmation)

            clickBack()
            text("No unread chats").assertIsDisplayed()
            row.assertDoesNotExist()

            sync.release()
            awaitHistoryPhase(HistoryPhase.Ready)
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun twoPaneWarmedUnreadChatClearsDotAndProjectCountBeforeHistorySyncAndReceiptFinish() =
        withGate { receipt ->
            val unread = AtomicBoolean(true)
            withCachedFixture(
                setup = { fixture -> fixture.configureUnreadReceipt(unread, receipt::enter) },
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
                assertNull(chatsModel().history.uiState.value.confirmation)
                projectChat.assertIsDisplayed().assert(!unreadRow)
                setResearchExpanded(false)
                project.assert(!unreadCount)

                receipt.release()
                sync.release()
                waitIdle {
                    chatsModel().history.uiState.value.phase == HistoryPhase.Ready &&
                        chatsModel().uiState.value.indicators?.unreadAt?.isEmpty() == true
                }
                compose.waitForIdle()
                assertEquals(1, fixture.readRequests.get())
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
                    jsonResponse("""{"lastReadAt":"$newer"}""")
                }
            },
        ) { fixture, gateHistory ->
            unreadAt.set(true)
            fixture.setHistoryEvents(
                CHAT_IN_PROJECT,
                listOf(
                    promptEventWire("input", 17, "Hello history", CHAT_IN_PROJECT),
                    historyEventWire("output", 23, CHAT_IN_PROJECT),
                    completedEventWire(thread = CHAT_IN_PROJECT),
                    historyEventWire(
                        "output-newer",
                        38,
                        CHAT_IN_PROJECT,
                        payload = """{"content":"**Fresh reply** after warming"}""",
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
                ),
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
            compose.waitForIdle()
            assertEquals(0, fixture.readRequests.get())
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            projectChat.assert(unreadRow)

            sync.release()
            waitText("Fresh reply", substring = true)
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
                    historyEventWire(
                        "00000000-0000-4000-8000-${replySeq.toString().padStart(12, '0')}",
                        replySeq,
                        CHAT_IN_PROJECT,
                        payload =
                            """{"content":"Detailed answer $turn\n\nLine two for turn $turn"}""",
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
            chatRow(CHAT_IN_PROJECT).performClick()
            awaitHistoryPhase(HistoryPhase.Ready)
            awaitReadRequests(fixture, 1)

            // Scroll away from the latest reply so a reading anchor is persisted.
            tag("conversation")
                .performScrollToNode(hasText("First turn question", substring = true))
            waitText("First turn question", substring = true, timeoutMillis = 5_000)
            compose.waitForIdle()
            clickBack()
            waitTag("chat_list", 5_000)

            unread.set(true)
            compose.runOnIdle { chatsModel().refreshIndicators() }
            waitIdle(5_000) { chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT) }

            val sync = gateHistory()
            chatRow(CHAT_IN_PROJECT).performClick()
            val newReply = hasText(str(R.string.conversation_new_reply))
            waitOne(newReply)
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))

            // Jumping to the latest cached reply marks read immediately while sync is still gated.
            node(newReply).performClick()
            awaitReadRequests(fixture, 2)
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            assertNull(chatsModel().history.uiState.value.confirmation)

            sync.release()
            awaitHistoryPhase(HistoryPhase.Ready)
            compose.waitForIdle()
            assertEquals(2, fixture.readRequests.get())
        }
    }

    @Test
    fun backToInboxKeepsKeyboardFocusWhenUnreadResultsChange() = withKeyboardMode { app ->
        val unread = AtomicBoolean(true)
        app.fixture.indicators = {
            unreadIndicatorsResponse(CHAT_PERSONAL.takeIf { unread.get() })
        }
        startList()
        openFilter("Unread")
        text("Personal chat").assertIsDisplayed()

        val back = text("Back to Inbox").requestFocusAndAssert()
        val before = back.bounds()
        unread.set(false)
        refreshWorkspaceChats()
        waitText("No unread chats", timeoutMillis = 5_000)
        back.assertIsDisplayed().assertIsFocused()
        assertEquals(before, back.bounds())

        unread.set(true)
        refreshWorkspaceChats()
        waitText("Personal chat", timeoutMillis = 5_000)
        back.assertIsFocused()
        assertEquals(before, back.bounds())
        back.press(Key.Enter)
        tag("chat_list").assertIsFocused()
        back.assertDoesNotExist()
    }
}

internal abstract class ChatListRootTestFixture : MainActivityComposeFixture {
    protected val motion = TestMotionDurationScale()

    @get:Rule
    override val compose = createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(motion))
    private var chatJob: Job? = null

    internal val chatApp: ChatListApplication
        get() = compose.activity.application as ChatListApplication

    protected fun sessionReady() =
        checkNotNull(
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
        )

    internal fun readySession() = compose.runOnIdle { sessionReady() }

    protected fun startList(): ChatListApplication = chatApp.also {
        it.responseGate.countDown()
        awaitListAndNames()
    }

    protected fun awaitInlineLink(label: String): SemanticsNodeInteraction {
        val link =
            keyDefined(SemanticsProperties.LinkTestMarker) and
                hasAnyAncestor(hasText(label, substring = true))
        waitExists(link, useUnmergedTree = true)
        return node(link, useUnmergedTree = true)
    }

    @Before
    fun retainActualOwnerForTeardown() {
        desc("Chats").assertExists()
        compose.runOnIdle { chatJob = sessionReady().chats.viewModelScope.coroutineContext[Job] }
    }

    @After
    fun close() {
        val app = chatApp
        app.responseGate.countDown()
        runAllCleanups(
            { compose.activityRule.scenario.close() },
            {
                compose.waitUntil(10_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    chatJob?.isCompleted != false
                }
            },
            { app.fixture.close() },
            { app.cacheSnapshot.restore() },
        )
    }

    protected fun setResearchExpanded(expanded: Boolean) {
        val project = hasText("Research")
        val before = if (expanded) SemanticsActions.Expand else SemanticsActions.Collapse
        val after = if (expanded) SemanticsActions.Collapse else SemanticsActions.Expand
        scrollListTo(project)
        node(project and keyDefined(before)).performClick()
        waitAny(project and keyDefined(after))
    }

    protected fun awaitRowActionSettled(id: String) =
        waitAny(hasChatRow(id) and keyDefined(SemanticsActions.OnLongClick))

    protected fun RecordedRequest.jsonCommandBody() = jsonBody()

    protected fun awaitListAndNames() = waitList {
        it.confirmedAt != null &&
            it.projectsPhase != ChatReadPhase.Loading &&
            it.indicatorsPhase != ChatReadPhase.Loading
    }

    internal fun currentList() = compose.runOnIdle {
        ViewModelProvider(compose.activity)[SessionModel::class.java]
            .uiState
            .value
            .ready
            ?.chats
            ?.uiState
            ?.value
    }

    protected fun refreshWorkspaceChats() {
        compose.runOnIdle { sessionReady().chats.refresh() }
    }

    protected fun invalidatePersonalHistory() {
        compose.runOnIdle { sessionReady().chats.history.invalidate(CHAT_PERSONAL) }
    }
}

private class RequestGate {
    private val started = CountDownLatch(1)
    val release = CountDownLatch(1)

    fun enter() {
        started.countDown()
        release.await()
    }

    fun enterChecked() {
        started.countDown()
        awaitLatch(release)
    }

    fun hold() = release.await()

    fun holdChecked() = awaitLatch(release)

    fun release() = release.countDown()

    val isStarted: Boolean
        get() = started.count == 0L

    inline fun <T> holdWhile(block: () -> T): T = releaseLatchesResult(release) { block() }
}

private inline fun withGate(block: (RequestGate) -> Unit) =
    RequestGate().run {
        releaseLatches(release) { block(this) }
    }

private inline fun withGates(block: (RequestGate, RequestGate) -> Unit) {
    val first = RequestGate()
    val second = RequestGate()
    releaseLatches(first.release, second.release) { block(first, second) }
}

private inline fun withGates(block: (RequestGate, RequestGate, RequestGate) -> Unit) {
    val first = RequestGate()
    val second = RequestGate()
    val third = RequestGate()
    releaseLatches(first.release, second.release, third.release) { block(first, second, third) }
}

private fun ChatListRootTestFixture.waitStarted(
    gate: RequestGate,
    timeoutMillis: Long = 10_000,
) = waitIdle(timeoutMillis) { gate.isStarted }

private fun stateDesc(value: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

private fun errorState(message: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.Error, message)

private fun keyDefined(key: SemanticsPropertyKey<*>) = SemanticsMatcher.keyIsDefined(key)

private fun hasChatRow(id: String = CHAT_PERSONAL) = hasTestTag("chat_$id")

private fun inTag(tag: String) = hasAnyAncestor(hasTestTag(tag))

private fun inListFeedback() = inTag("chat_list_feedback")

private fun listFeedback(text: String) = hasText(text) and inListFeedback()

private fun conversationFeedback(text: String) = hasText(text) and inTag("conversation_feedback")

private fun searchResult(text: String, substring: Boolean = false) =
    hasText(text, substring = substring) and inTag("chat_search_results")

private fun inDialog() = hasAnyAncestor(isDialog())

private fun dialogText(text: String, substring: Boolean = false) =
    hasText(text, substring = substring) and inDialog()

private fun awaitLatch(latch: CountDownLatch) = check(latch.await(10, TimeUnit.SECONDS))

private fun assertExists(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertExists()
}

private fun assertMinTouchTarget(bounds: DpRect) =
    assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)

private fun idleForSeconds(seconds: Long) =
    shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

private fun SemanticsNodeInteraction.requestFocusAndAssert(): SemanticsNodeInteraction =
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

private fun SemanticsNodeInteraction.secondaryClick(): SemanticsNodeInteraction =
    performMouseInput {
        click(button = MouseButton.Secondary)
    }

private fun SemanticsNodeInteraction.replaceAndSelect(
    text: String,
    selection: TextRange,
): SemanticsNodeInteraction {
    performTextReplacement(text)
    performTextInputSelection(selection)
    return this
}

private fun SemanticsNodeInteraction.longPress(): SemanticsNodeInteraction = performTouchInput {
    longClick()
}

private fun SemanticsNodeInteraction.longClickAction(): SemanticsNodeInteraction =
    performSemanticsAction(SemanticsActions.OnLongClick)

private fun SemanticsNodeInteraction.swipeArchive(): SemanticsNodeInteraction = performTouchInput {
    swipe(center.copy(x = width * 0.8f), center)
}

private fun SemanticsNodeInteraction.focusAndPress(key: Key): SemanticsNodeInteraction {
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    return press(key)
}

private fun SemanticsNodeInteraction.topPx() = fetchSemanticsNode().boundsInRoot.top

private fun SemanticsNodeInteraction.textStyle() = textLayoutResult().layoutInput.style

private fun SemanticsNodeInteraction.stateDescription() =
    fetchSemanticsNode().config[SemanticsProperties.StateDescription]

private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

private fun RecordedRequest.commandEventId() = jsonBody().str("eventId")

private fun RecordedRequest.lastSegment() = requestUrl?.pathSegments?.lastOrNull()

private fun RecordedRequest.queryParam(name: String) = requestUrl?.queryParameter(name)

internal inline fun ChatListRootTestFixture.withKeyboardMode(
    recreate: Boolean = true,
    block: (ChatListApplication) -> Unit,
) = compose.withKeyboardInput(recreate) { block(chatApp) }

internal inline fun ChatListRootTestFixture.withManualClock(block: () -> Unit) =
    compose.runWithManualClock(block)

private fun ChatListRootTestFixture.text(@StringRes id: Int) = text(str(id))

private fun ChatListRootTestFixture.desc(@StringRes id: Int) = desc(str(id))

private fun ChatListRootTestFixture.waitList(
    timeoutMillis: Long = 10_000,
    predicate: (ChatListUiState) -> Boolean,
) = waitFor(timeoutMillis) { currentList()?.let(predicate) == true }

private fun ChatListRootTestFixture.hasNodeCount(matcher: SemanticsMatcher, count: Int) =
    compose.onAllNodes(matcher).fetchSemanticsNodes().size == count

private fun ChatListRootTestFixture.invalidateRealtime(changes: ChatChanges) {
    (chatApp.realtimeService as TestRealtimeService).invalidate(changes)
}

private fun ChatListRootTestFixture.waitText(
    text: String,
    substring: Boolean = false,
    timeoutMillis: Long = 10_000,
) = waitOne(hasText(text, substring = substring), timeoutMillis)

private fun ChatListRootTestFixture.openPersonalChat() {
    text("Personal chat").performClick()
}

private fun ChatListRootTestFixture.openFind(query: String? = null): SemanticsNodeInteraction {
    openChatAction("Find messages")
    return tag("conversation_find_query").apply { if (query != null) performTextInput(query) }
}

private fun ChatListRootTestFixture.thread(id: String = CHAT_PERSONAL) =
    currentList()?.threads?.singleOrNull { it.id == id }

private fun ChatListRootTestFixture.confirmedThread(id: String = CHAT_PERSONAL) =
    currentList()?.confirmedThreads?.singleOrNull { it.id == id }

internal fun ChatListRootTestFixture.messageInput() =
    node(hasTestTag("message_input") and hasSetTextAction())

internal fun ChatListRootTestFixture.clickBack() {
    desc("Back").performClick()
}

internal fun ChatListRootTestFixture.scrollListTo(matcher: SemanticsMatcher) {
    tag("chat_list").performScrollToNode(matcher)
}

internal fun ChatListRootTestFixture.chooseRowAction(label: String, id: String = CHAT_PERSONAL) {
    chatRow(id).longPress()
    text(label).performClick()
}

internal fun ChatListRootTestFixture.chooseRowManagement(label: String) {
    chooseRowAction("Manage chat")
    text(label).performClick()
}

internal fun ChatListRootTestFixture.confirmProjectDelete(
    trigger: SemanticsNodeInteraction = text("Research"),
    viaSecondaryClick: Boolean = false,
) {
    if (viaSecondaryClick) trigger.secondaryClick() else trigger.longPress()
    text("Delete Project").performClick()
    text("Delete Project?").assertIsDisplayed()
    text("Delete Project").performClick()
}

internal fun ChatListRootTestFixture.awaitConfirmedTitle(
    title: String,
    id: String = CHAT_PERSONAL,
) = waitList { state -> state.confirmedThreads.any { it.id == id && it.title == title } }

internal fun ChatListRootTestFixture.awaitHistoryPhase(phase: HistoryPhase) {
    val history = readySession().chats.history
    waitIdle { history.uiState.value.phase == phase }
}

internal fun ChatListRootTestFixture.pressSystemBack() {
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
}

internal fun ChatListRootTestFixture.openFilter(label: String) {
    desc("Filter").performClick()
    text(label).performClick()
}

internal fun ChatListRootTestFixture.openChatAction(label: String) {
    desc("Chat actions").performClick()
    text(label).performClick()
}

internal fun ChatListRootTestFixture.chooseConversationManagement(label: String) {
    openChatAction("Manage chat")
    text(label).performClick()
}

internal fun ChatListRootTestFixture.openWorkspaceSearch(
    type: String? = null,
    query: String? = null,
) {
    desc("Search workspace").performClick()
    if (type != null) tag("search_type_$type").performClick()
    if (query != null) tag("chat_search_query").performTextInput(query)
}

internal fun ChatListRootTestFixture.chatRow(id: String = CHAT_PERSONAL) = tag("chat_$id")

internal fun ChatListRootTestFixture.waitFor(
    timeoutMillis: Long = 10_000,
    condition: () -> Boolean,
) = compose.waitUntil(timeoutMillis, condition)

internal fun ChatListRootTestFixture.waitOne(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 10_000,
) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis)

internal fun ChatListRootTestFixture.waitAnyText(
    text: String,
    substring: Boolean = false,
    timeoutMillis: Long = 10_000,
) = waitAny(hasText(text, substring = substring), timeoutMillis)

internal fun projectJson(
    id: String = CHAT_PROJECT,
    name: String = "Research",
    sortOrder: String? = null,
    archived: Boolean? = null,
): String {
    val rank = sortOrder?.let { ""","sortOrder":"$it"""" }.orEmpty()
    val archivedField = archived?.let { ""","archived":$it""" }.orEmpty()
    return """{"id":"$id","name":"$name"$rank$archivedField,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}"""
}

internal fun projectsSnapshotJson(vararg projects: String): MockResponse =
    jsonResponse(
        """{"projects":[${projects.joinToString(",")}],"latestEventId":null,"latestSeqId":0}""",
    )

internal fun projectEventJson(
    id: String,
    seq: Long,
    projectId: String,
    kind: String,
    name: String? = null,
    extra: String = "",
): String {
    val nameField = if (name == null) "null" else "\"$name\""
    return """{"id":"$id","seqId":$seq,"projectId":"$projectId","kind":"$kind","name":$nameField,"createdAt":"$CHAT_DATE"$extra}"""
}

internal fun ChatListApiFixture.projectEventTail(): MutableList<Pair<Long, String>> {
    val events = CopyOnWriteArrayList<Pair<Long, String>>()
    projectEvents = { request ->
        val since = request.queryParam("sinceSeqId")?.toLong() ?: 0L
        val tail = events.filter { it.first > since }.joinToString(",") { it.second }
        jsonResponse("""{"events":[$tail],"hasMore":false}""")
    }
    return events
}

internal fun ChatListApiFixture.setInitialEvents(events: String) {
    this.events = { request ->
        val rows = if (request.queryParam("sinceSeqId") == null) events else ""
        jsonResponse("""{"events":[$rows],"hasMore":false}""")
    }
}

internal fun ChatListApiFixture.setInitialEvents(events: List<String>) =
    setInitialEvents(events.joinToString(","))

internal fun ChatListApiFixture.setEmptyCatchUp() {
    historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
}

private fun ChatListApiFixture.gateHistoryReads(
    gate: RequestGate,
    includeCatchUp: Boolean = false,
): () -> Unit {
    val snapshotResponse = historySnapshot
    val rowsResponse = historyRows
    val catchUpResponse = historyCatchUp
    historySnapshot = {
        gate.enter()
        snapshotResponse()
    }
    historyRows = { request ->
        gate.enter()
        rowsResponse(request)
    }
    if (includeCatchUp) {
        historyCatchUp = { request ->
            gate.enter()
            catchUpResponse(request)
        }
    }
    return {
        historyRows = rowsResponse
        historySnapshot = snapshotResponse
        if (includeCatchUp) historyCatchUp = catchUpResponse
    }
}

private fun ChatListApiFixture.holdProjectDeleteGate(
    code: Int,
    retryAfter: String? = null,
    onHit: (RecordedRequest) -> Unit = {},
): RequestGate =
    RequestGate().also { gate ->
        interceptCommandPath("/api/projects/$CHAT_PROJECT", method = "DELETE") { request ->
            onHit(request)
            gate.enter()
            httpStatusResponse(code, retryAfter)
        }
    }

internal fun ChatListApiFixture.interceptThreadHistory(
    threadId: String = CHAT_PERSONAL,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse) -> MockResponse,
) {
    val previous = historyRows
    historyRows = { request ->
        if (request.requestUrl?.pathSegments?.getOrNull(2) == threadId) handler(request, previous)
        else previous(request)
    }
}

private fun ChatListApiFixture.interceptThread(
    action: String? = null,
    threadId: String = CHAT_PERSONAL,
    method: String? = null,
    handler: (RecordedRequest) -> MockResponse?,
) =
    interceptCommandPath(
        if (action == null) "/api/chat-threads/$threadId"
        else "/api/chat-threads/$threadId/$action",
        method = method,
        handler = handler,
    )

private fun ChatListApiFixture.installProjectMoveCommand(
    events: MutableList<Pair<Long, String>> = rowEventTail(),
    projectId: String = CHAT_PROJECT,
) {
    interceptThread("project", method = "PUT") { request ->
        val body = request.jsonBody()
        assertEquals(projectId, body.str("projectId"))
        events +=
            24L to
                chatEventWire(
                    id = body.str("eventId"),
                    seq = 24,
                    kind = "project_updated",
                    extra = ",\"projectId\":\"$projectId\"",
                )
        jsonResponse("""{"threadId":"$CHAT_PERSONAL","projectId":"$projectId"}""")
    }
}

private fun renamedChatEvent(
    seq: Long,
    title: String,
    id: String = "000000${seq.toString().padStart(2, '0')}-0000-4000-8000-000000000000",
) =
    seq to
        chatEventWire(id = id, seq = seq, thread = CHAT_PERSONAL, kind = "renamed", title = title)

private fun pinnedChatEvent(
    seq: Long,
    pinOrder: String,
    thread: String = CHAT_PERSONAL,
    id: String = "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
) =
    chatEventWire(
        id = id,
        seq = seq,
        thread = thread,
        kind = "pinned",
        extra = ",\"pinOrder\":\"$pinOrder\"",
    )

private fun projectChatEvent(
    seq: Long = 23,
    title: String = "Project chat",
    id: String = "77777777-7777-4777-8777-777777777777",
) =
    chatEventWire(
        id = id,
        seq = seq,
        thread = CHAT_IN_PROJECT,
        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
        title = title,
    )

private fun completedEventWire(
    id: String = HISTORY_LAST_EVENT,
    seq: Long = 37,
    thread: String = CHAT_PERSONAL,
    run: String? = HISTORY_RUN,
    createdAt: String = CHAT_DATE,
) = historyEventWire(id, seq, thread, "run.completed", "null", run = run, createdAt = createdAt)

private fun promptEventWire(
    id: String,
    seq: Long,
    text: String,
    thread: String = CHAT_PERSONAL,
    run: String? = HISTORY_RUN,
    revoke: String? = null,
) =
    historyEventWire(
        id = id,
        seq = seq,
        thread = thread,
        type = "input.prompt",
        payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}""",
        run = run,
        revoke = revoke,
    )

private fun unreadIndicatorsResponse(
    thread: String? = CHAT_IN_PROJECT,
    at: String = CHAT_DATE,
): MockResponse =
    if (thread == null) jsonResponse("""{"threads":{},"unreadAt":{}}""")
    else jsonResponse("""{"threads":{"$thread":"unread"},"unreadAt":{"$thread":"$at"}}""")

private fun historyRowsResponse(
    rows: String,
    lastEventId: String = HISTORY_LAST_EVENT,
    lastSeqId: Long = 37,
): MockResponse =
    jsonResponse(
        """{"rows":[$rows],"cursor":{"lastEventId":"$lastEventId","lastSeqId":$lastSeqId},"hasMore":false}""",
    )

internal fun ChatListApiFixture.installArchiveCommands(
    threadId: String = CHAT_PERSONAL,
    events: MutableList<Pair<Long, String>> = rowEventTail(),
    commands: MutableList<RecordedRequest>? = null,
    beforeUnarchive: () -> Unit = {},
    extra: MutableList<Pair<Long, String>>.(RecordedRequest) -> MockResponse? = { null },
): MutableList<Pair<Long, String>> {
    val nextSeq = AtomicLong(23)
    fun allocateSeq() = nextSeq.updateAndGet {
        maxOf(it, events.maxOfOrNull { e -> e.first } ?: 23L) + 1
    }
    commandResponse = { request ->
        when (request.requestUrl?.encodedPath) {
            "/api/chat-threads/$threadId/archive" -> {
                commands?.add(request)
                val seq = allocateSeq()
                events += seq to request.rowEvent(seq, threadId, "archived")
                httpStatusResponse(204)
            }
            "/api/chat-threads/$threadId/unarchive" -> {
                commands?.add(request)
                beforeUnarchive()
                val seq = allocateSeq()
                events += seq to request.rowEvent(seq, threadId, "unarchived")
                httpStatusResponse(204)
            }
            else -> events.extra(request)
        }
    }
    return events
}

private fun numberedChatEvents(
    range: IntRange,
    titlePrefix: String,
    idPrefix: String = "61000000",
    threadPrefix: String = "62000000",
    extraFor: (Int) -> String = { "" },
): String =
    range.joinToString(",") { index ->
        val suffix = index.toString().padStart(12, '0')
        chatEventWire(
            id = "$idPrefix-0000-4000-8000-$suffix",
            seq = index.toLong(),
            thread = "$threadPrefix-0000-4000-8000-$suffix",
            title = "$titlePrefix $index",
            extra = extraFor(index),
        )
    }

private fun searchMessageResult(
    content: String,
    ranges: List<Pair<Int, Int>>,
    role: String = "assistant",
    seqId: Int = 23,
    agentName: String? = "Okou",
): String {
    val agent = agentName?.let { """"agentName":"$it",""" }.orEmpty()
    val rangeJson = ranges.joinToString(",") { (s, e) -> """{"start":$s,"end":$e}""" }
    return """{"chatThreadId":"$CHAT_PERSONAL",$agent"matchedMessage":{"chatThreadId":"$CHAT_PERSONAL","role":"$role","content":${JsonPrimitive(content)},"createdAt":"$CHAT_DATE","seqId":$seqId,"runId":"$HISTORY_RUN"},"matchedRanges":[$rangeJson]}"""
}

private fun searchMessagesResponse(vararg items: String): MockResponse =
    jsonResponse("""{"results":[${items.joinToString(",")}]}""")

private fun searchMessageResponse(
    content: String,
    ranges: List<Pair<Int, Int>>,
    seqId: Int = 23,
    agentName: String? = "Okou",
): MockResponse =
    searchMessagesResponse(
        searchMessageResult(content, ranges, seqId = seqId, agentName = agentName),
    )

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w1000dp-h800dp",
    application = ChatListDraftApplication::class,
)
internal class ChatListDraftRootTest : ChatListRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun wideSingleLineComposerMatchesTheFloatingActionHeightAndBottom() {
        startList()
        val newChat = node(hasText("New chat") and hasClickAction())
        val composer = tag("chat_input_card", useUnmergedTree = true)
        val editor = hasTestTag("message_input") and hasSetTextAction()
        fun assertAligned() {
            waitOne(editor)
            val action = newChat.assertIsDisplayed().bounds()
            val card = composer.assertIsDisplayed().bounds()
            assertEquals(56.dp, action.bottom - action.top)
            assertEquals(action.top, card.top)
            assertEquals(action.bottom, card.bottom)
        }
        assertAligned()

        chatRow().performClick().assertIsSelected()
        assertAligned()
        node(editor).performTextInput("Draft")
        assertAligned()
    }

    @Test
    fun openedChatsDraftReadUpdatesTheMarkerBeforeTheListCatchesUp() {
        val webDraft = "Draft saved on Web"
        val app = startList()

        val glyph =
            node(
                hasTestTag("chat_draft_icon") and inTag("chat_$CHAT_PERSONAL"),
                useUnmergedTree = true,
            )
        glyph.assertDoesNotExist()
        app.fixture.setThreadDraft(CHAT_PERSONAL, webDraft)
        chatRow().performClick().assertIsSelected()
        waitOne(hasTestTag("message_input") and hasSetTextAction() and hasText(webDraft))
        glyph.assertIsDisplayed()
    }

    @Test
    fun draftMarkerAppearsBesideTheTitleAndKeepsTheActivityState() {
        val app = chatApp
        app.fixture.setThreadDraft(CHAT_PERSONAL, "Existing draft")
        app.fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    kind = "sort_touched",
                    extra = ",\"hasDraft\":true",
                ),
            ),
        )
        val inRow = inTag("chat_$CHAT_PERSONAL")
        val row = chatRow()
        val title = node(hasText("Personal chat") and inRow, useUnmergedTree = true)
        val glyph = node(hasTestTag("chat_draft_icon") and inRow, useUnmergedTree = true)
        startList()
        val rowBounds = row.bounds()
        val activity = row.stateDescription().removeSuffix(", Has draft")
        row.performClick().assertIsSelected()
        val icon = glyph.bounds()
        val marked = title.bounds()
        assertEquals(18.dp, icon.right - icon.left)
        assertEquals(8.dp, marked.left - icon.right)
        assertEquals(42.dp, marked.left - rowBounds.left)
        assertEquals(rowBounds, row.bounds())
        assertEquals("$activity, Has draft", row.stateDescription())

        val editor = messageInput()
        waitOne(hasTestTag("message_input") and hasSetTextAction())
        editor.performTextInput("A local draft")
        editor.performTextReplacement("")
        glyph.assertDoesNotExist()
        assertEquals(16.dp, title.bounds().left - rowBounds.left)
        assertEquals(activity, row.stateDescription())
        editor.performTextInput("A local draft")
        glyph.assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun notificationForOpenChatExitsShareSelectionAndRevealsTheRun() {
        val olderPrompt = "The notification target"
        withShareConversation(
            precedingPrompts = listOf(olderPrompt) + List(16) { "Later prompt ${it + 1}" },
            keyboard = true,
        ) {
            val chatActions = desc("Chat actions").requestFocusAndAssert()
            openShareSelection()
            desc("Close").assertIsFocused()
            text(olderPrompt).assertDoesNotExist()

            tapNotification(CHAT_PERSONAL)

            awaitRunAnchor()
            text(olderPrompt).assertIsDisplayed()
            text("Selected: 0").assertDoesNotExist()
            text("Keep this draft").assertIsDisplayed()
            chatActions.assertIsNotFocused()
            assertNull(readySession().chats.shareVisit.value)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun notificationForOpenChatClosesReplyShareWithoutReturningFocus() =
        withShareConversation(keyboard = true) {
            val shareReply = desc("Share reply").requestFocusAndAssert()
            openReplyShare()
            text("Only me").assertIsFocused()

            tapNotification(CHAT_PERSONAL)

            awaitRunAnchor()
            tag("conversation_share_panel").assertDoesNotExist()
            text("Keep this draft").assertIsDisplayed()
            shareReply.assertIsNotFocused()
            assertNull(readySession().chats.shareVisit.value)
            openReplyShare()
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun openingReplyShareDuringNotificationLookupKeepsTheCurrentChat() = withShareConversation {
        val destination = "aac21e05-9fce-4846-b127-bdcc18000001"
        withGate { lookup ->
            val events = chatApp.fixture.rowEventTail { lookup.enter() }
            events +=
                24L to
                    chatEventWire(
                        id = "aac21e05-9fce-4846-b127-bdcc18000002",
                        seq = 24,
                        thread = destination,
                        title = "Notification destination",
                    )
            tapNotification(destination)
            waitStarted(lookup, 5_000)
            assertEquals(destination, chatApp.notificationTaps.pending.value?.threadId)

            openReplyShare()
            lookup.release()
            waitFor(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                readySession().chats.uiState.value.threads.any { it.id == destination }
            }

            tag("conversation_share_panel").assertIsDisplayed()
            text("Personal chat").assertIsDisplayed()
            assertEquals(CHAT_PERSONAL, readySession().chats.shareVisit.value?.threadId)
            assertNull(chatApp.notificationTaps.pending.value)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun notificationForAnotherChatExitsShareSelection() = withShareConversation {
        openShareSelection()

        tapNotification(CHAT_IN_PROJECT)

        awaitRunAnchor()
        text("Project chat").assertIsDisplayed()
        text("Selected: 0").assertDoesNotExist()
        assertNull(readySession().chats.shareVisit.value)
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h780dp")
    fun incomingSystemShareClosesReplyShareAndOpensTheNewChatDraft() = withShareConversation {
        openReplyShare()

        val sharedText = "Shared to a new chat"
        compose.runOnIdle { chatApp.incomingShares.submit(IncomingShare(text = sharedText)) }

        waitAnyText(sharedText)
        tag("message_input").assertTextContains(sharedText)
        tag("conversation_share_panel").assertDoesNotExist()
        assertNull(readySession().chats.shareVisit.value)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun missingEmailAppShowsFeedbackInTheOriginatingConversation() {
        val app = chatApp
        app.fixture.historyReply = "Contact [Email support](mailto:support@example.org)."
        startList()
        openPersonalChat()
        val reply = "Contact Email support."
        waitText(reply)

        withCheckedActivities(app) {
            text(reply).performFirstLinkClick()
            val feedback = conversationFeedback(str(UiR.string.mail_app_unavailable))
            waitOne(feedback)
            node(feedback).assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun missingBrowserLeavesTheWalletCardInPlaceAndShowsConversationFeedback() {
        val app = chatApp
        app.fixture.historyReply =
            "https://hooks.stripe.com/3d_secure_2/hosted/example?signature=a_"
        startList()
        openPersonalChat()
        val label = str(R.string.handoff_wallet_open_link)
        waitText(label)
        val button = text(label).assertIsDisplayed()
        val card = tag("conversation_handoff")
        val cardHeight = card.bounds().height
        val feedback = conversationFeedback(str(UiR.string.browser_unavailable))

        withCheckedActivities(app) {
            button.performClick()
            waitOne(feedback)
            node(feedback).assertIsDisplayed()
            assertEquals(cardHeight, card.bounds().height)
        }
    }

    private fun withShareConversation(
        precedingPrompts: List<String>? = null,
        keyboard: Boolean = false,
        block: () -> Unit,
    ) {
        if (precedingPrompts == null) ConversationShareApiFixture(chatApp.fixture)
        else ConversationShareApiFixture(chatApp.fixture, precedingPrompts = precedingPrompts)
        val openAndRun = {
            chatApp.responseGate.countDown()
            waitAnyText("Personal chat")
            openPersonalChat()
            waitAnyText(SHARE_ANSWER)
            waitAnyText("Keep this draft")
            block()
        }
        if (keyboard) compose.withKeyboardInput(recreate = true, block = openAndRun)
        else openAndRun()
    }

    private fun openShareSelection() {
        openChatAction("Share conversation")
        waitAnyText("Selected: 0")
    }

    private fun openReplyShare() {
        desc("Share reply").performClick()
        waitAnyText("Who can view")
    }

    private fun tapNotification(threadId: String) {
        compose.runOnIdle {
            chatApp.notificationTaps.submit(
                NotificationDestination(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = threadId,
                    runId = HISTORY_RUN,
                    notificationId = "share-routing-notification",
                ),
            )
        }
    }

    private fun awaitRunAnchor() {
        waitTag("conversation_find_hit", 5_000)
        tag("conversation_find_hit").assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListRootTest : ChatListRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementKeepsMuteFocusedWhenSyncRemovesTheReadAction() = withKeyboardMode {
        assertMuteFocusAfterSync(startsStacked = false)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun conversationManagementRestoresMuteFocusWhenSyncReflowsLargeLabels() =
        withKeyboardMode(recreate = false) {
            withLargeText(1.8f) { assertMuteFocusAfterSync(startsStacked = true) }
        }

    private fun assertMuteFocusAfterSync(startsStacked: Boolean) {
        val events = chatApp.fixture.rowEventTail()
        startList()
        chatRow().performClick()
        waitText("Hello history")
        desc("Chat actions").focusAndPress(Key.Enter)
        text("Manage chat").focusAndPress(Key.Enter)
        text("Mark as unread").assertIsDisplayed()
        val mute = text("Mute chat").requestFocusAndAssert()
        val archive = text("Archive chat")
        if (startsStacked) assertTrue(mute.bounds().bottom <= archive.bounds().top)
        else assertEquals(mute.bounds().top, archive.bounds().top)

        events += 24L to ChatReplayFixture.event(24, "sort_touched", extra = ",\"muted\":true")
        refreshWorkspaceChats()
        waitText("Unmute chat")
        val unmute = text("Unmute chat").assertIsFocused()
        assertEquals(unmute.bounds().top, archive.bounds().top)
        text("Mark as unread").assertDoesNotExist()
    }

    @Test
    fun inPlaceRowMenuActionReturnsFocusToItsKeyboardTrigger() = withKeyboardMode {
        startList()
        scrollListTo(hasChatRow())
        val row = chatRow()
        row.focusAndPress(Key.Menu)
        text("Pin chat").performClick()
        row.assertIsFocused()
    }

    @Test
    fun projectKeepsItsTitleBoundsAndKeyboardFocusWhenItsStatusRefreshes() =
        withKeyboardMode { app ->
            val name = "Research notes and interview summaries for the next product planning review"
            app.fixture.projects = { projectsSnapshotJson(projectJson(name = name)) }
            val running = AtomicBoolean(false)
            app.fixture.indicators = {
                if (running.get())
                    jsonResponse("""{"threads":{"$CHAT_IN_PROJECT":"active"},"unreadAt":{}}""")
                else unreadIndicatorsResponse(null)
            }
            startList()
            val project = text(name).requestFocusAndAssert()
            val title = text(name, useUnmergedTree = true)
            val before = title.bounds()
            val header = project.bounds()
            assertEquals(56f, (header.bottom - header.top).value, 1f)

            running.set(true)
            invalidateRealtime(ChatChanges(indicators = true))
            waitOne(hasText(name) and stateDesc("Active 1"))
            project.assertIsFocused()
            assertEquals(before, title.bounds())
            assertEquals(header, project.bounds())
        }

    @Test
    fun projectToggleReflowsFollowingRowsWhileKeepingItsKeyboardFocus() = withKeyboardMode {
        startList()
        val expansion = readySession().projectExpansion
        waitFor { expansion.state.value.expandedIds != null }
        val heading = hasText("Research")
        val project = node(heading).requestFocusAndAssert()
        val followingChat = chatRow()
        val header = project.bounds()
        val collapsedTop = followingChat.bounds().top
        assertEquals(header.bottom, collapsedTop)
        withManualClock {
            fun toggle(key: Key, newAction: SemanticsPropertyKey<*>) {
                project.press(key)
                val updated = heading and keyDefined(newAction)
                waitFor {
                    advanceFrame()
                    hasAny(updated)
                }
                advance(64)
                project.assertIsFocused()
                assertEquals(header, project.bounds())
            }

            toggle(Key.Enter, SemanticsActions.Collapse)
            val openingTop = followingChat.bounds().top
            advance(250)
            val expandedTop = followingChat.bounds().top
            assertTrue(
                "Opening row is in motion: $collapsedTop, $openingTop, $expandedTop",
                openingTop > collapsedTop && openingTop < expandedTop,
            )

            val child = chatRow(CHAT_IN_PROJECT).bounds()
            assertEquals(header.bottom, child.top)
            assertEquals(child.bottom, expandedTop)
            assertEquals(24f, (child.left - header.left).value, 1f)
            assertEquals(56f, (child.bottom - child.top).value, 1f)

            toggle(Key.Spacebar, SemanticsActions.Expand)
            val closingTop = followingChat.bounds().top
            assertTrue(
                "Closing row is in motion: $collapsedTop, $closingTop, $expandedTop",
                closingTop > collapsedTop && closingTop < expandedTop,
            )
            advance(250)
            assertEquals(collapsedTop, followingChat.bounds().top)
            chatRow(CHAT_IN_PROJECT).assertDoesNotExist()

            compose.runOnIdle { motion.scaleFactor = 0f }
            toggle(Key.Enter, SemanticsActions.Collapse)
            assertEquals(expandedTop, followingChat.bounds().top)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceSearchPillOpensUnifiedHubCategoriesOnNarrowScreen() {
        startList()
        val search = desc("Search workspace")
        fun searchEdge(): List<Color> {
            val pixels = search.captureToImage().toPixelMap()
            return (0..5).map { pixels[pixels.width / 2, it] }
        }
        val idleEdge = searchEdge()
        search.assertIsDisplayed().assertIsEnabled().assertHasClickAction().performTouchInput {
            click()
        }
        for (chipTag in
            listOf(
                "search_type_All",
                "search_type_Chats",
                "search_type_Messages",
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )) {
            tag(chipTag).performScrollTo().assertIsDisplayed()
        }
        val connectorLabel = "Connectors"
        val connectorLayout = text(connectorLabel, useUnmergedTree = true).textLayoutResult()
        assertEquals(1, connectorLayout.lineCount)
        assertEquals(connectorLabel.length, connectorLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(connectorLayout.size.width >= connectorLayout.multiParagraph.maxIntrinsicWidth)
        desc("Back").performTouchInput { click() }
        search.assertIsDisplayed().assertIsNotFocused()
        assertEquals(idleEdge, searchEdge())
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun heldHistoryWarmingFailureKeepsFirstDisplayAndSelectedConversationUsable() =
        withGate { warming ->
            val app = chatApp
            app.fixture.historyCatchUp = {
                warming.enter()
                httpStatusResponse(503)
            }
            startList()
            waitStarted(warming)
            desc("Chats").assertExists()
            assertEquals(0, app.fixture.readRequests.get())
            val chats = readySession().chats
            scrollListTo(hasText("Personal chat"))
            openPersonalChat()
            awaitHistoryPhase(HistoryPhase.Ready)
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            text("Native history", substring = true).assertExists()
            compose.openChatListSettings()
            text("Display mode").assertExists()
            warming.release()
            waitIdle { chats.warming.state.value.phase == ChatReadPhase.Failed }
            text("Display mode").assertExists()
            clickBack()
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            text("Native history", substring = true).assertExists()
        }

    @Test
    fun compactBackShowsTheOptimisticFilterAndFailureRestoresTheRow() {
        val app = chatApp
        val markRead = RequestGate()
        app.fixture.historyMarkRead = {
            markRead.hold()
            httpStatusResponse(503)
        }
        startList()
        markRead.holdWhile {
            openFilter("Unread")
            setResearchExpanded(true)
            val row = chatRow(CHAT_IN_PROJECT)
            row.performClick()
            waitText("Native history", substring = true, timeoutMillis = 5_000)
            waitIdle(5_000) { app.fixture.readRequests.get() == 1 }
            tag("chat_list").assertDoesNotExist()
            clickBack()
            text("No unread chats").assertIsDisplayed()
            row.assertDoesNotExist()

            markRead.release()
            waitOne(hasChatRow(CHAT_IN_PROJECT), 5_000)
            row.assertIsDisplayed().assert(stateDesc("Unread"))
            assertTrue(checkNotNull(currentList()).rowActionFailures.isEmpty())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun selectedConversationKeepsNavigationUsableAndOnlyVisibleConfirmedContentMarksRead() {
        val app = chatApp
        val fixture = app.fixture
        val historyGate = RequestGate()
        val refreshGate = RequestGate()
        val receiptGate = RequestGate()
        val pendingRead = AtomicBoolean(true)
        val indicatorReads = AtomicInteger()
        fixture.indicators = {
            indicatorReads.incrementAndGet()
            unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { pendingRead.get() })
        }
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            receiptGate.hold()
            pendingRead.set(false)
            markReadResponse()
        }
        val rowsResponse = fixture.historyRows
        val restoreHistory = fixture.gateHistoryReads(historyGate, includeCatchUp = true)
        try {
            releaseLatches(historyGate.release, refreshGate.release, receiptGate.release) {
                startList()
                val unreadCount = stateDesc("Unread 1")
                val project = node(hasText("Research") and inTag("chat_list")).assert(unreadCount)
                setResearchExpanded(true)
                scrollListTo(hasText("Project chat"))
                text("Project chat").performClick()
                waitStarted(historyGate)
                tag("conversation").assertExists()
                val loadingLabel = str(R.string.history_loading)
                advance(160)
                waitDesc(loadingLabel, 5_000)
                compose.openChatListSettings()
                text("Display mode").assertExists()
                historyGate.release()
                val chats = readySession().chats
                val model = chats.history
                fun awaitHistorySettledReady() {
                    waitIdle { model.uiState.value.phase != HistoryPhase.Loading }
                    assertEquals(
                        model.uiState.value.toString(),
                        HistoryPhase.Ready,
                        model.uiState.value.phase,
                    )
                }
                awaitHistorySettledReady()
                assertEquals(0, app.fixture.readRequests.get())
                clickBack()
                tag("conversation").performScrollToNode(hasText("Native history", substring = true))
                text("Native history", substring = true).assertExists()
                waitIdle { app.fixture.readRequests.get() >= 1 }
                assertEquals(1, app.fixture.readRequests.get())
                val projectChat = chatRow(CHAT_IN_PROJECT)
                projectChat.assertIsDisplayed().assert(!stateDesc("Unread"))
                setResearchExpanded(false)
                project.assert(!unreadCount)
                projectChat.assertDoesNotExist()
                setResearchExpanded(true)
                projectChat.assertExists()
                receiptGate.release()
                waitIdle {
                    chats.uiState.value.indicatorsPhase == ChatReadPhase.Ready &&
                        chats.uiState.value.indicators?.threads?.isEmpty() == true
                }
                assertTrue(indicatorReads.get() >= 2)
                // Returning from Settings starts a history read. Finish it before installing the
                // gate for a distinct explicit refresh, which otherwise coalesces with that read.
                awaitHistoryPhase(HistoryPhase.Ready)
                tag("conversation").performScrollToIndex(1)
                val message = text("Hello history")
                val input = messageInput()
                val messageBounds = message.bounds()
                val inputBounds = input.bounds()
                fixture.historyRows = { request ->
                    refreshGate.enter()
                    rowsResponse(request)
                }
                compose.runOnIdle { model.refresh() }
                waitStarted(refreshGate)
                advance(300)
                desc(loadingLabel).assertDoesNotExist()
                assertEquals(messageBounds, message.bounds())
                assertEquals(inputBounds, input.bounds())
                refreshGate.release()
                awaitHistorySettledReady()
                assertEquals(messageBounds, message.bounds())
                assertEquals(inputBounds, input.bounds())
                assertExists(tag("conversation"), tag("chat_list"))
            }
        } finally {
            restoreHistory()
            fixture.historyMarkRead = markReadResponse
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun unavailableProjectsDoNotRevokeTheWorkspaceOrHideAuthorizedOutsideChats() {
        val app = chatApp
        app.fixture.projects = {
            jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Project not found"}}""")
                .setResponseCode(404)
        }
        app.responseGate.countDown()
        waitAnyText("Project information is temporarily unavailable.")
        awaitListAndNames()
        node(listFeedback("Project information is temporarily unavailable.")).assertIsDisplayed()
        scrollListTo(hasText("Personal chat"))
        text("Personal chat").assertExists()
        compose.openChatListSettings()
        text("Display mode").assertExists()
    }

    @Test
    fun lateProjectHeadersPreserveTheVisibleChatAndItsOffset() = withGate { projects ->
        val app = chatApp
        val projectResponse = app.fixture.projects
        app.fixture.projects = {
            projects.enter()
            projectResponse()
        }
        val rows =
            numberedChatEvents(1..190, "Startup chat") {
                if (it <= 160) ",\"projectId\":\"$CHAT_PROJECT\"" else ""
            }
        // The anchor sits below a pin and its separator both before and after Project metadata.
        val pin = pinnedChatEvent(191, "a0", "62000000-0000-4000-8000-000000000190")
        app.fixture.setInitialEvents("$rows,$pin")
        app.responseGate.countDown()
        waitList { projects.isStarted && it.source == ChatListSource.Network }
        val list = tag("chat_list")
        val projectChat = text("Startup chat 160").assertIsDisplayed()
        val projectInset = projectChat.fetchSemanticsNode().boundsInRoot.left
        text("Research").assertDoesNotExist()

        // The header will replace 160 rows, taking the anchor outside Compose's key window.
        list.performScrollToIndex(165)
        list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 12f)) }
        val anchor = text("Startup chat 185").assertIsDisplayed()
        val anchorBounds = anchor.bounds()
        assertTrue(projectInset > anchor.fetchSemanticsNode().boundsInRoot.left)
        projects.release()
        awaitListAndNames()
        assertEquals(anchorBounds, anchor.bounds())

        list.performScrollToIndex(0)
        text("Research").assertIsDisplayed()
        projectChat.assertDoesNotExist()
        setResearchExpanded(true)
        projectChat.assertIsDisplayed()
        assertEquals(projectInset, projectChat.fetchSemanticsNode().boundsInRoot.left)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun expiredSignedStorageKeepsTheWorkspaceOpenAndRetriesWithAFreshDescriptor() {
        val app = chatApp
        val descriptors = AtomicInteger()
        val archives = AtomicInteger()
        val archiveGate = RequestGate()
        app.fixture.snapshot = {
            val url = app.fixture.server.url("/archive?attempt=${descriptors.incrementAndGet()}")
            jsonResponse(
                """{"url":"$url","expiresInSeconds":60,"latestEventId":null,"latestSeqId":null}""",
            )
        }
        app.fixture.archive = {
            if (archives.incrementAndGet() == 1) httpStatusResponse(403)
            else {
                archiveGate.hold()
                jsonResponse("""{"chatThreads":[]}""")
            }
        }
        archiveGate.holdWhile {
            openWorkspaceSearch()
            app.responseGate.countDown()
            waitList { it.listReadFailure == ChatListReadFailure.Retrying }
            advance(280)
            desc(R.string.chat_loading).assertIsDisplayed()
            text(UiR.string.chat_list_first_load_failed).assertDoesNotExist()
            tag("chat_search").assertExists()
            idleForSeconds(3)
            waitFor { archives.get() >= 2 }
        }
        waitAnyText("Project chat")
        assertTrue(descriptors.get() >= 2)
        clickBack()
        compose.openChatListSettings()
        text("Display mode").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1280dp-h800dp")
    fun wideConversationSyncProgressSpansThePaneAndPreservesContentBounds() {
        val app = startList()
        openPersonalChat()
        waitText("Hello history")
        val history = readySession().chats.history
        awaitHistoryPhase(HistoryPhase.Ready)
        val timeline = tag("conversation")
        val composer = tag("chat_composer")
        val reply = text("Hello history")
        val timelineBounds = timeline.bounds()
        val composerBounds = composer.bounds()
        val replyBounds = reply.bounds()
        val sync = hasContentDescription(str(R.string.history_syncing))
        val successfulRows = app.fixture.historyRows
        app.fixture.historyRows = { httpStatusResponse(503) }
        try {
            compose.runOnIdle { history.refresh() }
            for (failures in 1..3) {
                waitIdle(5_000) { history.uiState.value.consecutiveReadFailures >= failures }
                if (failures < 3) {
                    node(sync).assertDoesNotExist()
                    idleForSeconds(3)
                }
            }

            node(sync).assertIsDisplayed()
            val bar = tag("history_sync_progress").bounds()
            val list = tag("chat_list").bounds()
            assertEquals(list.right + 1.dp, bar.left)
            assertEquals(compose.onRoot().bounds().right, bar.right)
            assertEquals(timelineBounds.top, bar.top)
            assertEquals(4.dp, bar.bottom - bar.top)
            assertEquals(768.dp, timelineBounds.right - timelineBounds.left)
            assertEquals(timelineBounds, timeline.bounds())
            assertEquals(composerBounds, composer.bounds())
            assertEquals(replyBounds, reply.bounds())
        } finally {
            app.fixture.historyRows = successfulRows
        }
        idleForSeconds(6)
        waitGone(sync, 5_000)
        assertEquals(replyBounds, reply.bounds())
        assertEquals(composerBounds, composer.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun heldTransportKeepsNavigationAndRestoresTheListWithProjectStatus() {
        desc("Chats").assertExists()
        waitDesc("Loading chats…", 5_000)
        desc("Loading chats…").assertExists()
        desc("Switch workspace", substring = true).performClick()
        text("Workspace B").assertExists()
        node(hasText("Workspace A") and isSelectable()).assertIsSelected().performClick()
        compose.openChatListSettings()
        text("Display mode").assertExists()
        chatApp.responseGate.countDown()
        clickBack()
        awaitListAndNames()
        val unread = stateDesc("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        fun assertProjectWeight(expected: FontWeight) {
            assertEquals(expected, text("Research", useUnmergedTree = true).textStyle().fontWeight)
        }
        scrollListTo(hasText("Research"))
        text("Research").assert(projectUnreadCount)
        assertProjectWeight(FontWeight.SemiBold)
        text("Project chat").assertDoesNotExist()
        setResearchExpanded(true)
        assertProjectWeight(FontWeight.Normal)
        scrollListTo(hasText("Project chat"))
        waitAny(hasText("Project chat") and unread)
        text("Project chat").assert(unread)
        setResearchExpanded(false)
        text("Research").assert(projectUnreadCount)
        assertProjectWeight(FontWeight.SemiBold)
        text("Project chat").assertDoesNotExist()
        tag("chat_list").performScrollToIndex(0)
        openFilter("Archived")
        scrollListTo(hasText("No archived chats"))
        text("No archived chats").assertExists()
        recreate()
        awaitListAndNames()
        scrollListTo(hasText("No archived chats"))
        text("No archived chats").assertExists()
    }

    @Test
    fun aTerminalRefreshNotifiesOnceAndKeepsAnEmptyFilterVisible() {
        val app = startList()
        openFilter("Archived")
        val empty = text("No archived chats")
        val emptyBounds = empty.bounds()
        val notice = str(R.string.chat_search_saved_chats)
        val normalEvents = app.fixture.events

        app.fixture.events = { httpStatusResponse(503) }
        refreshWorkspaceChats()

        waitList { it.listPhase == ChatReadPhase.Failed }
        tag("chat_filter_heading").assert(hasText("Archived"))
        empty.assertExists()
        assertMissing(text(notice), desc("Syncing chats…"))

        app.fixture.events = { httpStatusResponse(400) }
        idleForSeconds(3)
        waitText(notice)
        assertEquals(emptyBounds, empty.bounds())
        tag("chat_list_first_read_status").assertDoesNotExist()

        app.fixture.events = normalEvents
        refreshWorkspaceChats()
        waitGone(hasText(notice))
        assertEquals(emptyBounds, empty.bounds())

        app.fixture.events = { httpStatusResponse(400) }
        refreshWorkspaceChats()
        waitText(notice)
        text("Back to Inbox").performClick()
        text("Personal chat").assertIsDisplayed()
        text(notice).assertDoesNotExist()
        openFilter("Archived")
        empty.assertIsDisplayed()
        text(notice).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun returningToInboxRestoresItsScrollPositionAndFocus() = withKeyboardMode { app ->
        app.fixture.setInitialEvents(numberedChatEvents(1..24, "Inbox chat"))
        startList()
        val list = tag("chat_list")
        val chat = "Inbox chat 12"
        list.performScrollToNode(hasText(chat))
        val row = text(chat).assertIsDisplayed()
        val top = row.topPx()
        openFilter("Archived")
        tag("chat_filter_heading").assert(hasText("Archived"))
        text("No archived chats").assertIsDisplayed()
        text("Back to Inbox").focusAndPress(Key.Enter)
        list.assertIsFocused()
        row.assertIsDisplayed()
        assertEquals(top, row.topPx())
    }

    private fun awaitIndicatorRetryProgress() {
        val mainLooper = shadowOf(Looper.getMainLooper())
        waitFor {
            mainLooper.idleFor(3, TimeUnit.SECONDS)
            currentList()?.indicatorsRetryProgressVisible == true
        }
    }

    @Test
    fun initialUnreadKeepsItsSkeletonThroughTemporaryFailuresAndRecoversAutomatically() =
        withGate { firstRead ->
            val app = chatApp
            val attempts = AtomicInteger()
            val indicators = app.fixture.indicators
            app.fixture.indicators = {
                val attempt = attempts.incrementAndGet()
                if (attempt == 1) firstRead.hold()
                if (attempt <= 3) httpStatusResponse(503) else indicators()
            }
            val filter = desc("Filter")
            app.responseGate.countDown()
            waitList { it.confirmedAt != null }
            text("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = str(R.string.chat_loading)
            waitDesc(loading)
            val skeleton = desc(loading)
            val loadingBounds = skeleton.bounds()
            val toolbarBounds = filter.bounds()

            firstRead.release()
            awaitIndicatorRetryProgress()
            assertEquals(3, attempts.get())
            assertEquals(loadingBounds, skeleton.bounds())
            assertMissing(
                desc(R.string.chat_syncing),
                tag("chat_list_first_read_status"),
                text("No unread chats"),
            )
            assertEquals(toolbarBounds, filter.bounds())

            idleForSeconds(6)
            awaitListAndNames()
            assertEquals(4, attempts.get())
            skeleton.assertDoesNotExist()
            setResearchExpanded(true)
            text("Project chat").assertIsDisplayed()
        }

    @Test
    fun indicatorRetriesStayQuietAndTerminalFailureKeepsTheConfirmedFilter() {
        val app = startList()
        app.fixture.indicators = { httpStatusResponse(503) }
        invalidateRealtime(ChatChanges(indicators = true))
        awaitIndicatorRetryProgress()

        val refreshFailure = text(R.string.chat_refresh_failed)
        val syncBar = desc(R.string.chat_syncing)
        text("Personal chat").assertIsDisplayed()
        assertMissing(refreshFailure, syncBar)

        openFilter("Archived")
        val empty = text("No archived chats").assertIsDisplayed()
        val before = empty.bounds()
        assertMissing(refreshFailure, syncBar)

        app.fixture.indicators = { httpStatusResponse(400) }
        idleForSeconds(6)
        val message = str(R.string.chat_refresh_failed)
        waitText(message)
        assertEquals(before, empty.bounds())
        val feedback = tag("chat_list_feedback").bounds()
        assertTrue(refreshFailure.bounds().top > empty.bounds().bottom)
        assertTrue(feedback.top > empty.bounds().bottom)
        text("Back to Inbox").performClick()
        waitGone(hasText(message))
        text("Personal chat").assertIsDisplayed()
    }

    @Test
    fun definitiveInitialUnreadFailureReplacesTheSkeletonInPlace() = withGate { firstRead ->
        val app = chatApp
        app.fixture.indicators = {
            firstRead.hold()
            httpStatusResponse(400)
        }
        val loadFailure = "Couldn’t load"
        val filter = desc("Filter")
        app.responseGate.countDown()
        waitList { it.confirmedAt != null }
        text("Personal chat").assertIsDisplayed()
        openFilter("Unread")
        val loading = str(R.string.chat_loading)
        waitDesc(loading)
        text(loadFailure).assertDoesNotExist()
        val toolbarBounds = filter.bounds()
        val heading = tag("chat_filter_heading").bounds()

        firstRead.release()
        awaitListAndNames()
        val status = text(loadFailure).assertIsDisplayed()
        val illustration = tag("content-read-failure-illustration")
        illustration.assertIsDisplayed().assertWidthIsEqualTo(160.dp)
        assertMissing(
            desc(loading),
            text("No unread chats"),
            text("Try again"),
            text(R.string.chat_refresh_failed),
        )
        val statusBounds = status.bounds()
        val illustrationBounds = illustration.bounds()
        assertTrue(illustrationBounds.top > heading.bottom)
        assertEquals(16.dp, statusBounds.top - illustrationBounds.bottom)
        val listBounds = tag("chat_list").bounds()
        val listCenter = (listBounds.left + listBounds.right) / 2
        val statusCenter = (statusBounds.left + statusBounds.right) / 2
        assertTrue(abs((listCenter - statusCenter).value) <= 1f)
        assertEquals(
            LiveRegionMode.Polite,
            status.fetchSemanticsNode().config[SemanticsProperties.LiveRegion],
        )
        val style = status.textStyle()
        assertEquals(16.sp, style.fontSize)
        assertEquals(24.sp, style.lineHeight)
        assertEquals(FontWeight.Medium, style.fontWeight)
        assertEquals(toolbarBounds, filter.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun aShortPaneScrollsNewChatWithTheRows() {
        chatApp.fixture.setInitialEvents(numberedChatEvents(1..14, "Short pane chat"))
        startList()
        text("New chat").assertIsDisplayed()
        scrollListTo(hasText("Short pane chat 1"))
        text("Short pane chat 1").assertIsDisplayed()
        text("New chat").assertDoesNotExist()
        tag("chat_list").performScrollToIndex(0)
        text("New chat").assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatConversationLinkRootTest : ChatListRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unavailableLinkTemporarilyReplacesConversationUndo() {
        val fixture = chatApp.fixture
        fixture.historyReply =
            "[Unavailable conversation](/chats/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa)"
        fixture.installArchiveCommands()
        startList()
        chatRow().performClick()
        awaitInlineLink("Unavailable conversation")
        chooseConversationManagement("Archive chat")
        val undo = conversationFeedback("Undo")
        waitOne(undo and isEnabled())

        text("Unavailable conversation", substring = true).performFirstLinkClick()
        val unavailable = conversationFeedback(LINK_UNAVAILABLE)
        waitOne(unavailable)
        node(unavailable).assertIsDisplayed()
        node(undo).assertDoesNotExist()
        withKeyboardMode(recreate = false) {
            val timeline = tag("conversation")
            timeline.focus()
            timeline.assertIsFocused()
            advance(FEEDBACK_TIMEOUT_MILLIS)
            node(undo and isEnabled()).assertIsDisplayed()
            timeline.assertIsFocused()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp-notnight")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun messageLinkOpensTheNativeReadingTargetAndReturnsToTheSourceDraft() =
        withKeyboardMode { app ->
            val title =
                "Project update with the complete launch checklist, outstanding decisions, " +
                    "and next steps for the whole team"
            app.fixture.historyReply =
                "Read [$title](/chats/$CHAT_IN_PROJECT#event-output).\n\n" +
                    "[Unavailable conversation](/chats/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa)"
            // Keep background warming from supplying the target before the held read.
            app.fixture.setEmptyCatchUp()
            withGate { destinationRead ->
                app.fixture.interceptThreadHistory(CHAT_IN_PROJECT) { request, next ->
                    destinationRead.enter()
                    next(request)
                }
                startList()
                openPersonalChat()
                val source = text("Read ", substring = true)
                val link = awaitInlineLink(title)
                val layout = source.textLayoutResult()
                val annotated = layout.layoutInput.text
                val range = annotated.getLinkAnnotations(0, annotated.length).single()
                assertTrue(
                    layout.getLineForOffset(range.start) < layout.getLineForOffset(range.end - 1),
                )
                val linkStyle = checkNotNull(range.item.styles?.style)
                val onSurface = resolvePalette(OkouColorPalette.DEFAULT, dark = false).onSurface
                assertEquals(onSurface, linkStyle.color)
                assertEquals(TextDecoration.Underline, linkStyle.textDecoration)
                val editor = messageInput()
                editor.performTextInput("Source draft")
                val sourceBounds = source.bounds()
                link.focusAndPress(Key.Enter)
                val destination = hasText("Project chat") and !inTag("chat_list")
                waitOne(destination)
                waitStarted(destinationRead)
                tag("conversation_find_hit").assertDoesNotExist()

                recreate()
                waitOne(destination)
                destinationRead.release()
                waitTag("conversation_find_hit")
                tag("chat_list").assertIsDisplayed()
                editor.assert(hasText("Source draft").not())

                clickBack()
                waitAnyText("Source draft")
                source.assertIsDisplayed()
                assertEquals(sourceBounds, source.bounds())
                link.assertIsFocused()
                awaitInlineLink("Unavailable conversation")
                text("Unavailable conversation", substring = true).performFirstLinkClick()
                text(LINK_UNAVAILABLE).assertIsDisplayed()
                editor.assertTextContains("Source draft")
            }
        }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun triggerSourceOpensTheExactRunAndReturnsToItsOriginalRow() = withKeyboardMode { app ->
        val originRun = "a2251dc3-3333-4333-8333-333333333333"
        val missingRun = "a2251dc3-4444-4444-8444-444444444444"
        val first = "a2251dc3-5555-4555-8555-555555555555"
        val second = "a2251dc3-6666-4666-8666-666666666666"
        fun triggered(runId: String, seq: Long, sourceRun: String) =
            listOf(
                historyEventWire(
                    runId,
                    seq,
                    type = "input.automation",
                    payload =
                        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"A run in the watched chat thread completed."},{"type":"chat_thread","threadId":"$CHAT_IN_PROJECT","runId":"$sourceRun","titleSnapshot":"Launch planning"}]}}""",
                    run = runId,
                ),
                completedEventWire(
                    UUID.nameUUIDFromBytes("$runId-completed".toByteArray()).toString(),
                    seq + 1,
                    run = runId,
                ),
            )
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            triggered(first, 1, originRun) + triggered(second, 3, missingRun),
        )
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                promptEventWire(originRun, 1, "Target run input", CHAT_IN_PROJECT, run = originRun),
                completedEventWire(
                    "a2251dc3-7777-4777-8777-777777777777",
                    2,
                    CHAT_IN_PROJECT,
                    run = originRun,
                ),
                promptEventWire(HISTORY_LAST_EVENT, 3, "Another run input", CHAT_IN_PROJECT),
            ),
        )
        startList()
        openPersonalChat()
        val sourceTag = "trigger_source_$first"
        waitTag(sourceTag)
        val source = tag(sourceTag)
        val sourceBounds = source.bounds()
        source.requestFocusAndAssert().performClick()
        waitTag("conversation_find_hit")
        text("Target run input").assertIsDisplayed()
        clickBack()
        waitOne(hasTestTag(sourceTag) and isFocused())
        assertEquals(sourceBounds, source.bounds())

        val missingTag = "trigger_source_$second"
        tag("conversation").performScrollToKey(second)
        tag(missingTag).performClick()
        waitText(LINK_UNAVAILABLE)
        node(hasTestTag(missingTag) and hasClickAction()).assertDoesNotExist()
        tag(missingTag).assertIsDisplayed()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun forkSourceOpensTheExactOutputAndKeepsUnavailableLabels() {
        val app = chatApp
        val output = "e2251dc3-3333-4333-8333-333333333333"
        val first = "e2251dc3-4444-4444-8444-444444444444"
        val missing = "e2251dc3-5555-4555-8555-555555555555"
        fun fork(id: String, seq: Long, thread: String) =
            historyEventWire(
                id,
                seq,
                type = "input.prompt",
                run = id,
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Different direction"},{"type":"chat_fork","threadId":"$thread","runId":"$HISTORY_RUN","eventId":"$output","titleSnapshot":"Planning"}]}}""",
            )
        app.fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(fork(first, 1, CHAT_IN_PROJECT), fork(missing, 2, missing)),
        )
        app.fixture.setHistoryEvents(
            CHAT_IN_PROJECT,
            listOf(
                promptEventWire(HISTORY_RUN, 1, "Start of run", CHAT_IN_PROJECT),
                historyEventWire(
                    output,
                    2,
                    CHAT_IN_PROJECT,
                    payload = """{"content":"Selected answer"}""",
                ),
                completedEventWire(seq = 3, thread = CHAT_IN_PROJECT),
            ),
        )
        startList()
        openPersonalChat()
        val source = hasTestTag("trigger_source_$first") and hasClickAction()
        waitOne(source)
        val unavailable = hasTestTag("trigger_source_$missing")
        node(unavailable).assertIsDisplayed()
        node(unavailable and hasClickAction()).assertDoesNotExist()
        node(source).performClick()
        waitTag("conversation_find_hit")
        text("Selected answer").assertIsDisplayed()
        clickBack()
        waitOne(source)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun linkedConversationReturnsToSourceWhenTheDestinationIsDeletedElsewhere() {
        val fixture = chatApp.fixture
        fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        val remoteEvents = fixture.rowEventTail()
        startList()
        openPersonalChat()
        awaitInlineLink("Project update")
        val editor = messageInput()
        editor.performTextInput("Source draft")
        text("Project update", substring = true).performFirstLinkClick()
        val detailTitle = !inTag("chat_list")
        waitOne(hasText("Project chat") and detailTitle)

        remoteEvents +=
            24L to chatEventWire(UUID.randomUUID().toString(), 24, CHAT_IN_PROJECT, "deleted")
        refreshWorkspaceChats()
        waitFor { thread(CHAT_IN_PROJECT) == null }
        waitText(LINK_UNAVAILABLE)
        node(hasText("Personal chat") and detailTitle).assertIsDisplayed()
        editor.assertTextContains("Source draft")
    }

    @Test
    fun messageLinkUsesCachedHistoryWhenTheRequestFails() {
        val fixture = chatApp.fixture
        fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT#event-output)"
        fixture.setEmptyCatchUp()
        val historyUnavailable = AtomicBoolean(false)
        fixture.interceptThreadHistory(CHAT_IN_PROJECT) { request, next ->
            if (historyUnavailable.get())
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            else next(request)
        }
        startList()
        openPersonalChat()
        awaitInlineLink("Project update")
        val link = text("Project update", substring = true)
        val hit = hasTestTag("conversation_find_hit")

        link.performFirstLinkClick()
        waitOne(hit)
        clickBack()
        text("Personal chat").assertIsDisplayed()
        awaitInlineLink("Project update")

        historyUnavailable.set(true)
        link.performFirstLinkClick()
        waitOne(hit)
        text("Project chat").assertIsDisplayed()
        text(LINK_UNAVAILABLE).assertDoesNotExist()
    }

    @Test
    fun returningThroughAnInlineLinkPreservesTheWorkspaceSearch() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startList()
        openWorkspaceSearch(query = "personal")
        val query = tag("chat_search_query")
        waitText("Personal chat")
        openPersonalChat()
        val link = hasText("Project update", substring = true)
        awaitInlineLink("Project update")
        node(link).performFirstLinkClick()
        waitText("Project chat")

        pressSystemBack()
        waitOne(link)
        text("Personal chat").assertIsDisplayed()
        pressSystemBack()
        query.assertIsDisplayed().assertTextContains("personal")
        text("Personal chat").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun systemBackRespectsTheOrderOfWideSearchAndConversationLinks() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startList()
        openPersonalChat()
        awaitInlineLink("Project update")
        openWorkspaceSearch(query = "personal")
        val query = tag("chat_search_query")
        val detail = !hasAnyAncestor(hasTestTag("chat_list") or hasTestTag("chat_search"))
        val source = node(hasText("Personal chat") and detail).assertIsDisplayed()
        val destination = node(hasText("Project chat") and detail)
        val link = text("Project update", substring = true)
        link.performFirstLinkClick()
        destination.assertIsDisplayed()
        query.assertTextContains("personal")

        pressSystemBack()
        source.assertIsDisplayed()
        query.assertIsDisplayed().assertTextContains("personal")
        pressSystemBack()
        query.assertDoesNotExist()
        source.assertIsDisplayed()

        awaitInlineLink("Project update")
        link.performFirstLinkClick()
        destination.assertIsDisplayed()
        openWorkspaceSearch(query = "project")
        pressSystemBack()
        query.assertDoesNotExist()
        destination.assertIsDisplayed()
        pressSystemBack()
        source.assertIsDisplayed()
    }

    @Test
    fun webpageLinksOpenFromParagraphsAndQuotedTablesWithoutLeavingTheConversation() {
        chatApp.fixture.historyReply =
            """
            Read [Release notes](https://example.org/releases?version=2).

            > | Check | Result |
            > | --- | --- |
            > | Build | [Build details](https://example.org/build/42) |
            """
                .trimIndent()
        startList()
        openPersonalChat()
        awaitInlineLink("Release notes")
        val linkNode = text("Release notes", substring = true)
        val layout = linkNode.textLayoutResult().layoutInput
        assertEquals(16.sp, layout.style.fontSize)
        assertEquals(24.sp, layout.style.lineHeight)
        val linkStyle =
            checkNotNull(
                layout.text.getLinkAnnotations(0, layout.text.length).single().item.styles?.style,
            )
        assertEquals(FontWeight.SemiBold, linkStyle.fontWeight)
        assertEquals(TextDecoration.Underline, linkStyle.textDecoration)
        fun assertOpensUrl(node: SemanticsNodeInteraction, url: String) {
            node.performFirstLinkClick()
            val intent = shadowOf(compose.activity).nextStartedActivity
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals(url, intent.dataString)
            node.assertIsDisplayed()
        }
        assertOpensUrl(linkNode, "https://example.org/releases?version=2")
        awaitInlineLink("Build details")
        assertOpensUrl(text("Build details", substring = true), "https://example.org/build/42")
    }

    @Test
    fun reversingSearchEntryCancelsAnInProgressRowLongPress() {
        startList()
        val row = chatRow()
        val manage = text("Manage chat")
        withManualClock {
            row.performTouchInput { down(center) }
            // Activate the controls without releasing the finger on the row.
            tag("workspace_search_entry").performSemanticsAction(SemanticsActions.OnClick)
            advanceFrame()
            compose.waitForIdle()
            advance(80)
            tag("chat_search_query").assertIsDisplayed()
            row.assertDoesNotExist()
            desc("Back").performSemanticsAction(SemanticsActions.OnClick)
            advanceFrame()
            compose.waitForIdle()
            advance(ViewConfiguration.getLongPressTimeout().toLong())
            row.assertIsDisplayed()
            manage.assertDoesNotExist()
            row.performTouchInput { up() }
        }
        manage.assertDoesNotExist()
        row.longPress()
        manage.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchExpandsInTheListPaneAndContractsOnSystemBack() {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("chat_search_bar")
        val closed = entry.bounds()
        withManualClock {
            entry.performClick()
            advance(96)
            val opening = field.bounds()
            advance(250)
            val open = field.bounds()

            pressSystemBack()
            advance(96)
            val closing = entry.bounds()
            advance(250)
            assertEquals(closed, entry.bounds())

            for (frame in listOf(opening, open, closing)) {
                assertEquals(closed.left, frame.left)
                assertEquals(closed.top, frame.top)
                assertEquals(closed.bottom, frame.bottom)
            }
            assertTrue(
                "Opening width $opening lies between $closed and $open",
                opening.right > closed.right && opening.right < open.right,
            )
            assertTrue(
                "Closing width $closing lies between $open and $closed",
                closing.right > closed.right && closing.right < open.right,
            )

            compose.runOnIdle { motion.scaleFactor = 0f }
            entry.performClick()
            advance(48)
            assertEquals(open, field.bounds())
            tag("chat_search_query").assertIsFocused()
            tag("chat_list").assertDoesNotExist()
            pressSystemBack()
            advance(48)
            assertEquals(closed, entry.bounds())
            tag("chat_list").assertIsDisplayed()
            field.assertDoesNotExist()
        }
    }

    @Test
    fun closingHidesSearchImmediatelyWhileContractingAndReopenStartsFresh() = verifySearchExit {
        clickBack()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingAWideChatResultRetainsTheOutgoingQueryAndCategory() = verifySearchExit {
        node(searchResult("Project chat")).performClick()
    }

    private fun verifySearchExit(closeSearch: () -> Unit) {
        startList()
        val entry = tag("workspace_search_entry")
        val closed = entry.bounds()
        val query = tag("chat_search_query")
        val chats = tag("search_type_Chats")
        entry.performClick()
        chats.performClick()
        query.performTextInput("project")
        chats.assertIsSelected()
        withManualClock {
            closeSearch()
            advance(48)
            assertMissing(query, chats, tag("chat_search"))
            tag("chat_search_query", useUnmergedTree = true).assertTextContains("project")
            tag("search_type_Chats", useUnmergedTree = true).assertIsSelected()
            assertTrue(
                "Expected search entry to still be contracting at 48ms",
                entry.bounds().right > closed.right,
            )

            entry.performClick()
            advance(48)
            query.assertIsFocused().performTextInput("new visit")
            advance(400)
            query.assertTextContains("new visit")
            tag("search_type_All").assertIsSelected()
        }
    }

    @Test
    fun backDuringOpeningReversesTheFieldFromItsCurrentWidth() {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("chat_search_bar")
        val closed = entry.bounds()
        withManualClock {
            entry.performClick()
            advance(96)
            val midway = field.bounds()
            clickBack()
            advanceFrame()
            val reversal = entry.bounds()
            assertTrue(
                "Expected a continuous reversal from $midway, saw $reversal",
                reversal.right > closed.right &&
                    reversal.right in (midway.right - 24.dp)..(midway.right + 24.dp),
            )
            advance(64)
            assertTrue(entry.bounds().right < reversal.right)
            advance(400)
            assertEquals(closed, entry.bounds())
            tag("chat_list").assertIsDisplayed()
            tag("chat_search_query").assertDoesNotExist()
        }
    }

    @Test
    fun returningFromASearchResultStartsWithTheExpandedToolbar() {
        startList()
        tag("workspace_search_entry").performClick()
        val field = tag("chat_search_bar")
        val expanded = field.bounds()
        node(searchResult("Personal chat")).performClick()
        val conversationLeft = tag("conversation").assertIsDisplayed().bounds().left
        withManualClock {
            clickBack()
            advance(32)
            val returning = field.bounds()
            assertTrue(
                "Expected expanded toolbar underlay to parallax from left of $expanded within " +
                    "25%, saw $returning",
                (expanded.left - returning.left).value in 1f..100.5f,
            )
            assertEquals(expanded.top, returning.top)
            assertTrue(
                abs(
                    (expanded.right - expanded.left).value -
                        (returning.right - returning.left).value,
                ) < 1f,
            )
            advance(48)
            val laterReturning = field.bounds()
            assertTrue(
                "Expected returning underlay to move right toward $expanded from $returning, " +
                    "saw $laterReturning",
                laterReturning.left > returning.left && laterReturning.left < expanded.left,
            )
            val exitingConversation = tag("conversation", useUnmergedTree = true).bounds()
            assertTrue(
                "Expected exiting conversation to slide right of $conversationLeft, " +
                    "saw $exitingConversation",
                exitingConversation.left > conversationLeft,
            )
            advance(250)
            assertEquals(expanded, field.bounds())
            tag("chat_list", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    @Test
    fun aTerminalIndicatorFailureNotifiesWhenTheFirstListArrives() = withGate { finishList ->
        val fixture = chatApp.fixture
        val listEvents = fixture.events
        fixture.events = { request ->
            finishList.holdChecked()
            listEvents(request)
        }
        fixture.indicators = { httpStatusResponse(400) }
        val snackbar = listFeedback(str(R.string.chat_refresh_failed))

        chatApp.responseGate.countDown()
        waitList { it.indicatorsPhase == ChatReadPhase.Failed }
        assertNull(currentList()?.confirmedAt)
        text(R.string.chat_refresh_failed).assertDoesNotExist()

        finishList.release()
        awaitListAndNames()
        text("Personal chat").assertIsDisplayed()
        waitOne(snackbar, 5_000)
        node(snackbar).assertIsDisplayed()
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w320dp-h800dp",
        application = AssistantRecoveryFirstReadApplication::class,
    )
    fun recoveryDetailsUseDelayedAccessibleFeedbackWithMotionDisabled() {
        val app = compose.activity.application as AssistantRecoveryFirstReadApplication
        startList()
        val recovery = compose.runOnIdle {
            motion.scaleFactor = 0f
            val workspace = sessionReady()
            // Let the app load history before measuring the card's presentation.
            val chat = workspace.chats.uiState.value.threads.single { it.id == CHAT_PERSONAL }
            workspace.chats.history.open(chat)
            workspace.recovery
        }
        val skeleton = tag("assistant_recovery_skeleton")
        val loadingLabel = "Loading recovery options…"
        val action = hasText("Continue") and hasClickAction()
        try {
            compose.waitUntil("Recovery details are pending", 10_000) {
                compose.runOnIdle { recovery.uiState.value.phase == ChatReadPhase.Loading }
            }
            withManualClock {
                openPersonalChat()
                waitFor {
                    advanceFrame()
                    hasAny(hasText("Time limit reached"))
                }
                advance(208)
                assertMissing(text(loadingLabel), skeleton, node(action))

                advance(80)
                skeleton.assertContentDescriptionEquals(loadingLabel).assertIsDisplayed()
                text(loadingLabel).assertDoesNotExist()
            }
        } finally {
            app.models.complete(
                UserModelCatalog(DefaultModelPreference(null, null, emptyMap()), emptyList()),
            )
        }
        waitOne(action)
        node(action).assertIsDisplayed()
        skeleton.assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatSearchRootTest : ChatListRootTestFixture() {
    @Test
    fun findWaitsForTheInitialHistoryAndUsesTheEnteredQueryWhenItArrives() = withGate { history ->
        val fixture = chatApp.fixture
        // Batch catch-up can populate the transcript before the conversation opens.
        val catchUpResponse = fixture.historyCatchUp
        fixture.historyCatchUp = { request ->
            history.hold()
            catchUpResponse(request)
        }
        fixture.interceptThreadHistory { request, next ->
            history.enter()
            next(request)
        }
        startList()
        openPersonalChat()
        waitStarted(history)
        openFind("Native history")
        val loading =
            hasContentDescription(str(R.string.history_loading)) and inTag("conversation_find")
        advance(ContentReadFeedbackDelayMillis)
        waitOne(loading, 5_000)
        text("No matching messages").assertDoesNotExist()
        history.release()
        waitOne(hasFindMatchCount(1))
        text("Native history reply").assertIsDisplayed()
    }

    @Test
    fun titleSearchRestoresTheQueryAfterOpeningAnArchivedChatAndRecreating() {
        chatApp.fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                projectChatEvent(),
                chatEventWire(
                    id = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
                    seq = 24,
                    thread = CHAT_IN_PROJECT,
                    kind = "archived",
                ),
            ),
        )
        startList()
        val entry = tag("workspace_search_entry")
        val initialBounds = entry.bounds()
        assertEquals(8.dp, initialBounds.left - tag("workspace_search_leading").bounds().right)
        assertEquals(8.dp, desc("Filter").bounds().left - initialBounds.right)
        entry.performClick()
        val barBounds = tag("chat_search_bar").bounds()
        val query = tag("chat_search_query").assert(hasContentDescription("Search workspace"))
        val allResultsTouchTop =
            with(compose.density) {
                tag("search_type_All").fetchSemanticsNode().touchBoundsInRoot.top.toDp()
            }
        assertEquals(initialBounds.left, barBounds.left)
        assertEquals(initialBounds.top, barBounds.top)
        assertEquals(initialBounds.bottom, barBounds.bottom)
        assertEquals(barBounds, query.bounds())
        assertEquals(8.dp, allResultsTouchTop - barBounds.bottom)
        text("Recent chats").assertExists()
        query.performTextInput("project")
        query.performTextInputSelection(TextRange(3))
        text("Personal chat").assertDoesNotExist()
        text("Research · Archived").assertExists()
        withManualClock {
            text("Project chat").performClick()
            advance(48)
            desc("Back").assertExists()
            recreate()
        }
        tag("conversation").assertExists()
        pressSystemBack()

        query.assert(hasText("project"))
        assertEquals(TextRange(3), query.selectionRange())
        text("Project chat").assertExists()
        clickBack()
        tag("chat_list").assertExists()
        entry.assertIsNotFocused()
        text("Project chat").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h460dp")
    fun keyboardBackRestoresTheMovedRecentChat() = withKeyboardMode { app ->
        val threads = List(8) { UUID.randomUUID().toString() }
        val events = threads.mapIndexed { index, id ->
            chatEventWire(UUID.randomUUID().toString(), 17L + index, id, title = "Visit $index")
        }
        app.fixture.historyThreadIds = threads.toSet()
        app.fixture.setInitialEvents(events)
        startList()
        val ready = readySession()
        runBlocking { threads.forEach { app.searchRecents.record(ready.identity, it) } }

        openWorkspaceSearch()
        waitText("Recently opened", timeoutMillis = 5_000)
        tag("chat_search_results").performScrollToNode(hasText("Visit 0"))
        text("Visit 0").performClick()
        tag("conversation").assertIsDisplayed()
        waitIdle(5_000) { ready.search.recentlyOpened.value.firstOrNull() == threads.first() }
        pressSystemBack()

        waitOne(hasText("Visit 0") and isFocused(), 5_000)
        text("Visit 0").assertIsDisplayed().assertIsFocused()
        clickBack()
        tag("workspace_search_entry").assertIsFocused()
    }

    @Test
    fun pastedTitleRetainsItsUnicodeAndMatchesTheWholeQuery() {
        val app = chatApp
        val prefix = "a".repeat(255)
        val title = "$prefix🧪 release"
        val other = "$prefix🔔 release"
        app.fixture.setInitialEvents(
            listOf(chatEventWire(title = title), projectChatEvent(title = other)),
        )
        app.responseGate.countDown()
        waitAnyText(title)
        openWorkspaceSearch(query = title)
        tag("chat_search_query").assert(hasText(title))
        tag("chat_search_results").performScrollToNode(hasText(title))
        text(other).assertDoesNotExist()
        node(searchResult(title)).performClick()
        tag("conversation").assertExists()
        clickBack()
        tag("chat_search_query").assert(hasText(title))
    }

    @Test
    fun titleSearchKeepsTheResultAndOverlaysARefreshFailureUntilRecovery() {
        val app = startList()
        openWorkspaceSearch(type = "Chats")
        val input = tag("chat_search_query")
        input.performClick()
        input.performTextInput("personal")
        val result = text("Personal chat")
        val resultBounds = result.bounds()
        val events = app.fixture.events
        app.fixture.events = { httpStatusResponse(400) }
        invalidateRealtime(ChatChanges(list = true))

        val notice = hasText(str(R.string.chat_search_saved_chats))
        waitOne(notice, 5_000)
        result.assertIsDisplayed()
        assertTrue(node(notice).bounds().top >= resultBounds.bottom)
        assertEquals(resultBounds, result.bounds())
        text(UiR.string.okou_retry).assertDoesNotExist()
        input.assertIsFocused().assert(hasText("personal"))
        app.fixture.events = events
        invalidateRealtime(ChatChanges(list = true))
        waitGone(notice, 5_000)
        assertEquals(resultBounds, result.bounds())
    }

    @Test
    fun workspaceMessageSearchRestoresItsTypeKeepsUserTextLiteralAndOpensTheExactEvent() {
        val fixture = chatApp.fixture
        val body =
            "See the [documentation](https://example.org/history).\n\n**Native history** reply"
        val userPrompt = "Please find **history** notes."
        val linkMatch = body.indexOf("history")
        val replyMatch = body.lastIndexOf("history")
        val userMatch = userPrompt.indexOf("history")
        fixture.historyReply = body
        fixture.searchMessages = { request ->
            assertEquals("history", request.queryParam("keyword"))
            assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            searchMessagesResponse(
                searchMessageResult(
                    body,
                    listOf(
                        linkMatch to linkMatch + "history".length,
                        replyMatch to replyMatch + "history".length,
                    ),
                ),
                searchMessageResult(
                    userPrompt,
                    listOf(userMatch to userMatch + "history".length),
                    role = "user",
                    seqId = 22,
                    agentName = null,
                ),
            )
        }
        startList()
        openWorkspaceSearch()
        text("Messages").performClick()
        val field = tag("chat_search_query")
        field.performTextInput("history")
        val match = searchResult("Native history reply")
        waitOne(match, 5_000)
        node(searchResult(userPrompt)).assertIsDisplayed()
        node(match).performClick()
        waitTag("message_output", 5_000)
        tag("message_output").assertIsDisplayed()
        waitTag("conversation_find_hit", 5_000)
        tag("conversation_find_hit").assertIsNotFocused().assertTextEquals("Native history reply")
        openChatAction("Find messages")
        tag("conversation_find").assertIsDisplayed()
        pressSystemBack()
        tag("conversation").assertIsDisplayed()
        tag("conversation_find_hit").assertDoesNotExist()
        pressSystemBack()
        field.assert(hasText("history"))
        val messagesTab = node(hasText("Messages") and isSelectable())
        messagesTab.assertIsSelected()
        node(match).assertIsDisplayed()
        desc("Clear search").performClick()
        field.assertIsFocused()
        messagesTab.assertIsSelected()
        text("Enter a keyword to search").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun keyboardSearchRevealsOnlyTheMatchedFoldedTurnInDetail() = withKeyboardMode {
        val fixture = FoldedWorkspaceSearchFixture(chatApp.fixture)
        startList()
        chatRow().performClick()

        val summary = hasTestTag("conversation_reply_summary")
        val matchedSummary = summary and inTag("message_${fixture.matchedFinalId}")
        val otherSummary = summary and inTag("message_${fixture.otherFinalId}")
        fun disclosure(@StringRes id: Int) =
            SemanticsMatcher("reply disclosure matches") { node ->
                node.config.getOrNull(SemanticsProperties.StateDescription)?.endsWith(str(id)) ==
                    true
            }
        val collapsed = disclosure(UiR.string.okou_collapsed)
        val expanded = disclosure(UiR.string.okou_expanded)
        waitExists(otherSummary, 5_000, useUnmergedTree = true)
        node(matchedSummary, useUnmergedTree = true).assert(collapsed)
        node(otherSummary, useUnmergedTree = true).assert(collapsed)

        openWorkspaceSearch("Messages", fixture.keyword)
        val result = searchResult(fixture.hit, substring = true)
        waitOne(result, 5_000)
        node(searchResult(fixture.otherHit)).assertIsDisplayed()
        val row = node(result)
        val snippet =
            row.fetchSemanticsNode().config[SemanticsProperties.Text].single {
                it.text == fixture.hit
            }
        val expectedMatches =
            Regex.fromLiteral(fixture.keyword).findAll(fixture.hit).map { it.range }
        assertEquals(expectedMatches.toList(), snippet.spanStyles.map { it.start until it.end })
        row.performClick()

        val focused = hasTestTag("conversation_find_hit") and isFocused()
        waitOne(focused, 5_000)
        node(focused).assertIsDisplayed().assertTextEquals(fixture.hit)
        text(fixture.leadingParagraph).assertIsDisplayed()
        node(matchedSummary, useUnmergedTree = true).assert(expanded)
        node(otherSummary, useUnmergedTree = true).assert(collapsed)
        assertMissing(text(fixture.otherEarlierReply), tag("chat_search"))
        assertTrue(node(focused).bounds().left > tag("chat_list").bounds().right)
        chatRow().assertIsSelected()
    }

    @Test
    fun workspaceMessageSearchRevealsTheMatchedCellOutsideTheHorizontalViewport() {
        val fixture = chatApp.fixture
        val query = "approval"
        val cellText = "Launch approval"
        val body =
            "| Phase | Build | Tests | Assets | Docs | Region | Owner |\n" +
                "| --- | --- | --- | --- | --- | --- | --- |\n" +
                "| Release | Ready | Passed | Ready | Sent | EU | $cellText |"
        val start = body.indexOf(query)
        fixture.historyReply = body
        fixture.searchMessages = { request ->
            assertEquals(query, request.queryParam("keyword"))
            searchMessageResponse(body, listOf(start to start + query.length), agentName = null)
        }
        startList()
        openWorkspaceSearch("Messages", query)
        val result = searchResult(cellText, substring = true)
        waitOne(result, 5_000)
        node(result).performClick()

        val match = hasTestTag("conversation_find_hit") and hasText(cellText)
        waitOne(match, 5_000)
        val bounds =
            node(match).assertIsDisplayed().assertIsNotFocused().assertTextEquals(cellText).bounds()
        val conversation = tag("conversation").bounds()
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid = node(keyDefined(horizontal) and hasAnyDescendant(match))
        assertTrue(grid.fetchSemanticsNode().config[horizontal].value() > 0f)
        assertTrue(bounds.right - bounds.left in 64.dp..240.dp)
        assertTrue(bounds.left >= conversation.left + 24.dp)
        assertTrue(bounds.right <= conversation.right - 24.dp)
    }

    @Test
    fun workspaceMessageSearchReportsMissingChatListAndShowsTheHitAfterRefresh() {
        val app = chatApp
        val fixture = app.fixture
        val chatEvents = fixture.events
        fixture.events = { httpStatusResponse(400) }
        fixture.searchMessages = { searchMessageResponse("Native history reply", listOf(7 to 14)) }
        app.responseGate.countDown()
        openWorkspaceSearch("Messages", "history")

        waitOne(searchResult(str(UiR.string.chat_list_first_load_failed)), 5_000)
        text("No matching messages").assertDoesNotExist()

        val retry = node(searchResult(str(UiR.string.okou_retry)))
        retry.assertDoesNotExist()
        withGate { read ->
            fixture.events = { request ->
                read.enter()
                chatEvents(request)
            }
            refreshWorkspaceChats()
            waitStarted(read, 5_000)
            retry.assertDoesNotExist()
        }
        val hit = searchResult("Native history reply")
        waitOne(hit, 5_000)
        node(hit).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h820dp")
    fun workspaceMessageSearchCatchesUpAnAlreadyOpenHistoryBeforeRevealingTheHit() {
        val fixture = chatApp.fixture
        fixture.historyReply =
            List(40) { "Cached history paragraph ${it + 1}" }.joinToString("\n\n")
        val hitText = "New search message"
        val eventId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        fixture.searchMessages = { searchMessageResponse(hitText, listOf(4 to 10), seqId = 41) }
        startList()
        val history = readySession().chats.history
        chatRow().performClick()
        awaitHistoryPhase(HistoryPhase.Ready)

        withGate { staleRead ->
            val nextReadIsStale = AtomicBoolean(true)
            val allowCatchUp = AtomicBoolean()
            fixture.interceptThreadHistory { request, next ->
                if (request.queryParam("sinceSeqId") != "37") {
                    next(request)
                } else if (nextReadIsStale.getAndSet(false)) {
                    staleRead.enter()
                    next(request)
                } else if (!allowCatchUp.get()) {
                    httpStatusResponse(400)
                } else {
                    historyRowsResponse(
                        historyEventWire(
                            id = eventId,
                            seq = 41,
                            payload = """{"content":"$hitText"}""",
                        ),
                        eventId,
                        41,
                    )
                }
            }
            invalidatePersonalHistory()
            waitStarted(staleRead)
            openWorkspaceSearch("Messages", "search")
            val hit = searchResult(hitText)
            waitOne(hit, 5_000)
            node(hit).performClick()
            tag("chat_search").assertDoesNotExist()
            staleRead.release()

            awaitHistoryPhase(HistoryPhase.Failed)
            tag("conversation").performScrollToKey("input")
            desc("Back to latest").assertIsDisplayed()
            allowCatchUp.set(true)
            compose.runOnIdle { history.refresh() }
            waitTag("conversation_find_hit")
            tag("conversation_find_hit").assertIsNotFocused()
            text(hitText).assertIsDisplayed()
            chatRow().assertIsSelected()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardFindRestoresQueryAndFocusAfterAFoldedReply() = withKeyboardMode { app ->
        val fixture = app.fixture
        val folded = "Folded staging instructions. Keep the folded staging checklist."
        fixture.setEmptyCatchUp()
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(
                promptEventWire("input", 17, "Hello history"),
                historyEventWire(
                    "earlier",
                    22,
                    payload =
                        """{"content":"## Earlier draft\n\n$folded\n\nReview this after launch."}""",
                ),
                historyEventWire("output", 23),
                completedEventWire(),
            ),
        )
        startList()
        openPersonalChat()
        waitAnyText("Native history", substring = true)
        text(folded).assertDoesNotExist()

        val query = openFind().assertIsFocused()
        val fieldBounds = query.bounds()
        assertTrue(fieldBounds.bottom - fieldBounds.top >= 48.dp)
        assertTrue(fieldBounds.left > tag("chat_list").bounds().right)
        val draftQuery = "  FOLDED   STAGING  "
        query.performTextInput(draftQuery)
        waitAny(hasFindMatchCount(1))
        text(folded, substring = true).performClick()
        val hit = tag("conversation_find_hit")
        waitAny(hasTestTag("conversation_find_hit") and isFocused())
        hit.assertIsDisplayed().assertIsFocused().assertTextContains(folded)
        text("Earlier draft").assertExists()

        fun hitBackground(): Color = hit.captureToImage().toPixelMap().let { it[it.width / 2, 1] }
        val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val hitBounds = hit.bounds()
        advance(1_000)
        assertEquals(palette.secondaryContainer, hitBackground())
        advance(1_048)
        assertEquals(
            "The Find highlight should clear after two seconds",
            palette.background,
            hitBackground(),
        )
        hit.assertIsDisplayed().assertIsFocused()
        assertEquals(hitBounds, hit.bounds())

        clickBack()
        query.assertTextContains(draftQuery)
        waitAnyText(folded, substring = true)
        text(folded, substring = true).assertIsFocused()
        desc("Clear search").performClick()
        query.assertIsFocused()
        waitAnyText("Hello history")
        text("Hello history").assertIsDisplayed()
        clickBack()
        hit.assertDoesNotExist()
        tag("conversation").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun findIncludesAManualPromptBeforeAndAfterItsRunClaimsIt() {
        val fixture = chatApp.fixture
        val prompt = "Add the launch checklist"
        val queuedId = HISTORY_LAST_EVENT
        val deliveredId = "88888888-8888-4888-8888-888888888889"
        val queued = promptEventWire(queuedId, 37, prompt, run = null)
        val delivered = promptEventWire(deliveredId, 38, prompt, revoke = queuedId)
        fixture.setEmptyCatchUp()
        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(queued))
        startList()
        openPersonalChat()
        val queue = tag("open_conversation_queue")
        waitText(prompt)
        text(prompt).assertIsDisplayed()
        queue.assertDoesNotExist()

        val oneMatch = hasFindMatchCount(1)
        openFind("launch checklist")
        waitOne(oneMatch)
        text(prompt).assertIsDisplayed()
        node(hasContentDescription("Back") and inTag("conversation_find")).performClick()

        fixture.setHistoryEvents(CHAT_PERSONAL, listOf(queued, delivered))
        invalidatePersonalHistory()
        waitTag("message_$deliveredId")
        queue.assertDoesNotExist()
        openFind("launch checklist")
        waitOne(oneMatch)
        text(prompt).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingFindFromTheHitRestoresTheResultsAndClosingItReturnsToTheKeyboardTrigger() =
        withKeyboardMode {
            startList()
            openPersonalChat()
            waitText("Native history reply")

            val actions = desc("Chat actions").requestFocusAndAssert()
            val query = openFind().assertIsFocused()
            query.performTextInput("Native history")
            waitOne(hasFindMatchCount(1))
            val result = text("Native history reply")
            result.performClick()
            waitTag("conversation_find_hit")

            openChatAction("Find messages")
            query.assertTextContains("Native history")
            waitOne(hasFindMatchCount(1))
            result.assertIsFocused()

            clickBack()
            actions.assertIsFocused()
        }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun findAndWorkspaceSearchKeepTheirOwnBackAndFocus() {
        val app = startList()
        openPersonalChat()
        waitText("Native history reply")

        val workspaceSearch = tag("chat_search")
        val workspaceEntry = desc("Search workspace")
        val workspaceQuery = tag("chat_search_query")
        workspaceEntry.performClick()
        val query = openFind().assertIsFocused()
        node(hasContentDescription("Back") and inTag("conversation_find")).performClick()
        query.assertDoesNotExist()
        workspaceSearch.assertIsDisplayed()
        workspaceQuery.performTouchInput { click() }.assertIsFocused()

        openFind("Native history")
        waitOne(hasFindMatchCount(1))
        pressSystemBack()
        workspaceSearch.assertDoesNotExist()
        query.assertIsDisplayed().assertTextContains("Native history")

        text("Native history reply").performClick()
        waitTag("conversation_find_hit")
        workspaceEntry.performClick()
        val workspaceSearchAncestor = inTag("chat_search")
        val hitBack = node(hasContentDescription("Back") and !workspaceSearchAncestor)
        workspaceQuery.assertIsFocused()
        // Deliver the tap without advancing a frame for the returned Find results.
        withManualClock {
            hitBack.performClick()
            workspaceQuery.assert(!isFocused())
            workspaceQuery
                .performTouchInput {
                    down(center)
                    up()
                }
                .assertIsFocused()
        }
        waitOne(hasFindMatchCount(1))
        workspaceSearch.assertIsDisplayed()
        query.assertIsDisplayed().assertTextContains("Native history")

        workspaceQuery.assertIsFocused().performTextInput("project")
        app.fixture.interceptThreadHistory { _, _ -> httpStatusResponse(403) }
        invalidatePersonalHistory()
        waitText(str(UiR.string.history_missing))
        query.assertDoesNotExist()
        workspaceQuery.assertIsFocused().assertTextContains("project")
        node(hasContentDescription("Back") and workspaceSearchAncestor).performClick()
        workspaceSearch.assertDoesNotExist()
        text(UiR.string.history_missing).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingTheCurrentChatFromWorkspaceSearchReturnsToTheConversation() {
        startList()
        openPersonalChat()
        waitText("Native history reply")
        openChatAction("Find messages")
        val find = tag("conversation_find").assertIsDisplayed()

        openWorkspaceSearch(query = "personal")
        node(searchResult("Personal chat")).performClick()

        assertMissing(tag("chat_search"), find)
        text("Native history reply").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun findKeepsItsSnapshotDuringSyncAndClosesWhenTheConversationBecomesUnavailable() {
        val fixture = startList().fixture
        scrollListTo(hasText("Personal chat"))
        openPersonalChat()
        val history = readySession().chats.history
        awaitHistoryPhase(HistoryPhase.Ready)

        val query = openFind("Native history")
        waitOne(hasFindMatchCount(1))
        val lastRead = compose.runOnIdle { history.uiState.value.confirmation }
        withGate { refresh ->
            fixture.interceptThreadHistory { request, next ->
                refresh.enter()
                next(request)
            }
            invalidatePersonalHistory()
            waitStarted(refresh)
            query.assertIsFocused()
            text("Native history reply").assertIsDisplayed()
        }
        waitIdle {
            val current = history.uiState.value
            current.phase == HistoryPhase.Ready && current.confirmation != lastRead
        }
        node(hasFindMatchCount(1)).assertIsDisplayed()

        fixture.interceptThreadHistory { _, _ -> httpStatusResponse(403) }
        invalidatePersonalHistory()
        val missing = str(UiR.string.history_missing)
        waitText(missing)
        assertMissing(tag("conversation_find"), text("Native history reply"), tag("message_input"))
        text(missing).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun findKeepsTheMatchedTextVisibleWhenTheExcerptWraps() {
        val fixture = chatApp.fixture
        val term = "M".repeat(38)
        val reply = "W".repeat(26) + " " + term
        fixture.setEmptyCatchUp()
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            listOf(historyEventWire(payload = """{"content":"$reply"}""", run = null)),
        )
        startList()
        scrollListTo(hasText("Personal chat"))
        openPersonalChat()
        waitText(reply)
        openFind(term)
        waitOne(hasFindMatchCount(1))

        val layout =
            node(hasText(term, substring = true) and !hasSetTextAction(), useUnmergedTree = true)
                .textLayoutResult()
        val match = layout.layoutInput.text.spanStyles.single()
        assertTrue(
            "The bold match must fit in the two-line result excerpt",
            layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) >= match.end,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListRowActionsRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS")
    fun chatRowReadActionsReconcileAndSurfaceFailedWrites() {
        val fixture = chatApp.fixture
        val unread = AtomicBoolean(true)
        val rejectUnread = AtomicBoolean(true)
        fixture.indicators = { unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { unread.get() }) }
        fixture.historyDetail = {
            if (unread.get()) jsonResponse("""{"lastReadAt":null}""")
            else jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
        }
        fixture.interceptThread("mark-read", CHAT_IN_PROJECT, "POST") {
            if (it.bodySize != 0L) null
            else {
                unread.set(false)
                jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
            }
        }
        fixture.interceptThread("mark-unread", CHAT_IN_PROJECT, "POST") {
            if (it.bodySize != 0L) null
            else if (rejectUnread.get()) httpStatusResponse(409)
            else {
                unread.set(true)
                jsonResponse("""{"lastReadAt":null}""")
            }
        }
        startList()
        setResearchExpanded(true)
        val target = hasText("Project chat")
        scrollListTo(target)
        val unreadStatus = stateDesc("Unread")
        val available = keyDefined(SemanticsActions.OnLongClick)
        fun awaitAction(status: SemanticsMatcher) = waitAny(target and status and available)
        fun choose(label: String) {
            node(target).longClickAction()
            node(target and inTag("workspace_popup")).assertDoesNotExist()
            text(label).performClick()
        }
        awaitAction(unreadStatus)
        choose("Mark as read")
        awaitAction(!unreadStatus)
        choose("Mark as unread")
        waitAnyText("Couldn’t update the read status.")
        awaitAction(!unreadStatus)
        rejectUnread.set(false)
        choose("Mark as unread")
        awaitAction(unreadStatus)
        tag("conversation").assertDoesNotExist()
    }

    @Test
    fun markAllReadUsesTheWorkspaceCommandAndRefreshesActiveAndUnreadChats() {
        val fixture = chatApp.fixture
        val newer = "2026-11-13T00:01:00.000Z"
        val completed = AtomicBoolean(false)
        val indicatorRequest = AtomicReference<RecordedRequest?>()
        val writes = CopyOnWriteArrayList<RecordedRequest>()
        val writeGate = RequestGate()
        fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                projectChatEvent(seq = 18, id = UUID.randomUUID().toString()),
                chatEventWire(UUID.randomUUID().toString(), 19, CHAT_IN_PROJECT, "archived"),
            ),
        )
        fixture.indicators = {
            if (completed.get()) unreadIndicatorsResponse(CHAT_PERSONAL, newer)
            else
                jsonResponse(
                    """{"threads":{"$CHAT_PERSONAL":"active","$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
        }
        fixture.commandResponse = { request ->
            val path = request.requestUrl?.encodedPath.orEmpty()
            when {
                path == "/api/indicators" -> {
                    indicatorRequest.set(request)
                    null
                }
                request.method == "POST" && path.endsWith("/mark-read") -> {
                    writes.add(request)
                    writeGate.holdChecked()
                    completed.set(true)
                    httpStatusResponse(204)
                }
                else -> null
            }
        }
        startList()
        val filter = desc("Filter")
        waitOne(hasText("Personal chat") and stateDesc("Active"))
        assertEquals(null, checkNotNull(indicatorRequest.get()).queryParam("includeActiveUnread"))

        openFilter("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        waitOne(hasText("Research") and projectUnreadCount)
        assertMissing(text("Personal chat"), text("Project chat"))

        filter.performClick()
        writeGate.holdWhile {
            text("Mark all as read").assertIsEnabled().performClick()
            waitFor { writes.isNotEmpty() }
            val request = writes.single()
            assertEquals("/api/chat-thread-unreads/mark-read", request.requestUrl?.encodedPath)
            assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            assertEquals("{}", request.body.readUtf8())

            text("Research").assert(projectUnreadCount)
            filter.performClick()
            text("Mark all as read").assertIsNotEnabled()
            node(hasText("Unread") and inTag("workspace_popup")).performClick()
        }

        waitOne(hasText("Personal chat") and stateDesc("Unread"))
        text("Research").assertDoesNotExist()
        assertEquals(1, writes.size)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun muteConfirmsAnUncertainWriteAndUnmuteRequiresAcknowledgement() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val rejectRead = AtomicBoolean(true)
        val unread = AtomicBoolean(true)
        val indicatorsUnavailable = AtomicBoolean(false)
        val indicatorsGate = RequestGate()
        val indicatorsExited = AtomicBoolean(false)
        fixture.indicators = {
            if (indicatorsUnavailable.get()) {
                try {
                    indicatorsGate.enterChecked()
                    httpStatusResponse(503)
                } finally {
                    indicatorsExited.set(true)
                }
            } else unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { unread.get() })
        }
        fixture.interceptThread("mute", CHAT_IN_PROJECT, "POST") { request ->
            commands += request
            events +=
                24L to request.rowEvent(24, CHAT_IN_PROJECT, "sort_touched", ",\"muted\":true")
            httpStatusResponse(503)
        }
        fixture.interceptThread("mark-read", CHAT_IN_PROJECT, "POST") { request ->
            commands += request
            if (rejectRead.get()) httpStatusResponse(503)
            else {
                unread.set(false)
                jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
            }
        }
        fixture.interceptThread("unmute", CHAT_IN_PROJECT, "POST") { request ->
            commands += request
            events +=
                25L to request.rowEvent(25, CHAT_IN_PROJECT, "sort_touched", ",\"muted\":false")
            httpStatusResponse(204)
        }
        startList()
        setResearchExpanded(true)
        val target = hasText("Project chat")
        val row = node(target)
        scrollListTo(target)
        val unreadBadge = stateDesc("Unread")
        waitAny(target and unreadBadge)
        indicatorsUnavailable.set(true)
        val available = keyDefined(SemanticsActions.OnLongClick)
        val muted = stateDesc("Muted")
        indicatorsGate.holdWhile {
            row.secondaryClick()
            text("Mute chat").performClick()
            waitStarted(indicatorsGate)
            waitAny(target and muted and available)
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            assertFalse(indicatorsExited.get())
            text("Couldn’t confirm the chat change.").assertDoesNotExist()
            row.longClickAction()
            assertMissing(text("Mark as read"), text("Mark as unread"))
            assertFalse(indicatorsExited.get())
            text("Unmute chat").performClick()
            waitAnyText("Couldn’t complete “Unmute chat”.")
            row.assert(muted)
            text("Refresh chats").assertDoesNotExist()
            assertEquals(listOf("mute", "mark-read"), commands.map { it.lastSegment() })

            rejectRead.set(false)
            awaitRowActionSettled(CHAT_IN_PROJECT)
            row.longClickAction()
            text("Unmute chat").performClick()
            waitAny(target and !muted and available)
            row.assert(!unreadBadge)
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            row.longClickAction()
            assertExists(text("Mark as unread"), text("Mute chat"))
            assertFalse(indicatorsExited.get())
            assertEquals(
                listOf("mute", "mark-read", "mark-read", "unmute"),
                commands.map { it.lastSegment() },
            )
            assertEquals(2, commands.mapNotNull { it.queryParam("eventId") }.distinct().size)
        }
        indicatorsUnavailable.set(false)
        refreshWorkspaceChats()
        waitList { it.indicatorsPhase == ChatReadPhase.Ready }
        scrollListTo(target)
        row.longClickAction()
        assertExists(text("Mark as unread"), text("Mute chat"))
    }

    @Test
    fun markingReadInUnreadCanBeUndoneThroughCanonicalReadActions() = withKeyboardMode { app ->
        val unread = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<String>()
        val readGate = RequestGate()
        val undoGate = RequestGate()
        val fixture = app.fixture
        fixture.indicators = { unreadIndicatorsResponse(CHAT_PERSONAL.takeIf { unread.get() }) }
        fixture.interceptThread("mark-read") {
            commands += "read"
            readGate.holdChecked()
            unread.set(false)
            jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
        }
        fixture.interceptThread("mark-unread") {
            commands += "unread"
            undoGate.holdChecked()
            unread.set(true)
            jsonResponse("""{"lastReadAt":null}""")
        }
        startList()
        openFilter("Unread")
        val row = chatRow()
        scrollListTo(hasChatRow())
        val undo = text("Undo")
        readGate.holdWhile {
            row.performTouchInput { swipe(center.copy(x = width * 0.2f), center) }
            waitFor { commands.size == 1 }
            assertMissing(row, undo)
        }
        waitText("Chat marked as read")
        row.assertDoesNotExist()
        undoGate.holdWhile {
            undo.press(Key.Tab)
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 2 }
            waitOne(hasChatRow() and isFocused(), 5_000)
            row.assertIsDisplayed()
            undo.assertDoesNotExist()
            assertFalse(unread.get())
        }
        waitList { unread.get() && commands.size == 2 && it.rowUndo == null }
        row.assertExists()
        assertEquals(listOf("read", "unread"), commands.toList())
        undo.assertDoesNotExist()
    }

    @Test
    fun aCommittedArchiveSwipeOffersUndoAcrossFiltersAndRename() = withKeyboardMode { app ->
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val renameGate = RequestGate()
        val undoGate = RequestGate()
        app.fixture.installArchiveCommands(commands = commands, beforeUnarchive = undoGate::hold) {
            request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                commands += request
                renameGate.hold()
                val body = request.jsonBody()
                add(renamedChatEvent(25, body.str("title"), id = body.str("eventId")))
                httpStatusResponse(204)
            } else null
        }
        startList()
        val row = chatRow()
        scrollListTo(hasChatRow())
        val left = row.bounds().left
        row.performTouchInput { swipe(center, center.copy(x = centerX - 44.dp.toPx())) }
        row.assertIsDisplayed()
        assertEquals(left, row.bounds().left)
        row.performTouchInput {
            swipe(center, center.copy(x = centerX - 90.dp.toPx(), y = centerY - 120.dp.toPx()))
        }
        assertEquals(left, row.bounds().left)
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-104.dp.toPx(), 0f))
            moveTo(center + Offset(-96.dp.toPx(), 72.dp.toPx()))
            up()
        }
        row.assertIsDisplayed()
        assertEquals(left, row.bounds().left)
        assertTrue(commands.isEmpty())

        row.swipeArchive()
        waitAnyText("Chat archived")
        row.assertDoesNotExist()
        openFilter("Archived")
        val undo = text("Undo").assertIsDisplayed()
        val undoBounds = undo.bounds()
        val dismissBounds = desc("Dismiss").bounds()
        val messageBounds = text("Chat archived").bounds()
        assertEquals(
            (messageBounds.top + messageBounds.bottom).value / 2,
            (undoBounds.top + undoBounds.bottom).value / 2,
            1f,
        )
        assertEquals(4f, (dismissBounds.left - undoBounds.right).value, 1f)
        assertMinTouchTarget(undoBounds)
        assertMinTouchTarget(dismissBounds)
        awaitRowActionSettled(CHAT_PERSONAL)
        renameGate.holdWhile {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameThread(CHAT_PERSONAL, "Weekly brief") }
            waitFor { commands.size == 2 }
            undo.assertIsDisplayed().assertIsNotEnabled()
        }
        awaitRowActionSettled(CHAT_PERSONAL)
        assertEquals(2, commands.size)
        undoGate.holdWhile {
            undo.assertIsEnabled().press(Key.Tab)
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 3 }
            waitOne(hasTestTag("chat_list") and isFocused(), 5_000)
            assertMissing(row, undo)
            tag("chat_filter_heading").assert(hasText("Archived"))
        }
        waitList {
            thread()?.let { t -> !t.archived && t.title == "Weekly brief" } == true &&
                commands.size == 3 &&
                it.rowUndo == null
        }
        assertEquals(listOf("archive", "rename", "unarchive"), commands.map { it.lastSegment() })
        undo.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun deletingTheSelectedChatRequiresConfirmationAndReturnsToTheListWhilePending() =
        withGate { delete ->
            val fixture = chatApp.fixture
            val requests = AtomicInteger()
            val events = fixture.rowEventTail()
            fixture.interceptThread(method = "DELETE") { request ->
                requests.incrementAndGet()
                delete.enter()
                events += 24L to request.rowEvent(24, CHAT_PERSONAL, "deleted")
                httpStatusResponse(204)
            }
            startList()
            val row = chatRow()
            scrollListTo(hasChatRow())
            row.performClick()
            tag("conversation").assertExists()
            fun openConfirmation() {
                chooseRowManagement("Delete chat")
                text("Delete chat?").assertIsDisplayed()
            }
            openConfirmation()
            text("Cancel").performClick()
            row.assertIsDisplayed().assertIsSelected()
            assertEquals(0, requests.get())

            openConfirmation()
            text("Delete chat").performClick()
            waitStarted(delete)
            assertMissing(row, tag("conversation"), text("Undo"))
            tag("workspace_new_chat").assertExists()
            delete.release()
            waitList { list ->
                CHAT_PERSONAL !in list.pendingRowActions &&
                    list.threads.none { it.id == CHAT_PERSONAL }
            }
            row.assertDoesNotExist()
            assertEquals(1, requests.get())
        }

    @Test
    fun deletingAnActiveConversationShowsTheRejectionInTheReturnedInbox() =
        withPendingRejectedDelete { delete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.performClick()
            desc("Chat actions").performClick()
            confirmChatDelete()
            waitStarted(delete)
            row.assertDoesNotExist()

            delete.release()
            val notice = listFeedback(CHAT_DELETE_FAILED)
            waitOne(notice)
            row.assertIsDisplayed()

            chatRow(CHAT_IN_PROJECT).performClick()
            clickBack()
            row.assertIsDisplayed()
            node(notice).assertDoesNotExist()
        }

    @Test
    fun inboxDeleteRejectionArrivingAfterAnExitAndReturnDoesNotReplay() =
        withPendingRejectedDelete { delete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitStarted(delete)
            chatRow(CHAT_IN_PROJECT).performClick()
            tag("chat_list").assertDoesNotExist()
            clickBack()
            tag("chat_list").assertIsDisplayed()

            delete.release()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assertIsDisplayed()
            text(CHAT_DELETE_FAILED).assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneSearchRetiresLateInboxDeleteFeedbackAndKeepsConversationVisible() =
        withPendingRejectedDelete { delete ->
            setResearchExpanded(true)
            chatRow(CHAT_IN_PROJECT).performClick()
            val conversation = tag("conversation").assertIsDisplayed()
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitStarted(delete)
            openWorkspaceSearch()
            assertDisplayed(tag("chat_search"), conversation)

            delete.release()
            waitList { list ->
                CHAT_PERSONAL !in list.pendingRowActions &&
                    list.threads.any { it.id == CHAT_PERSONAL && it.hidden != true }
            }
            val failure = text(CHAT_DELETE_FAILED)
            failure.assertDoesNotExist()
            node(hasContentDescription("Back") and inTag("chat_search")).performClick()
            assertDisplayed(row, conversation)
            failure.assertDoesNotExist()
        }

    private fun confirmChatDelete() {
        text("Manage chat").performClick()
        text("Delete chat").performClick()
        text("Delete chat?").assertIsDisplayed()
        text("Delete chat").performClick()
    }

    private fun withPendingRejectedDelete(exercise: (RequestGate) -> Unit) = withGate { delete ->
        chatApp.fixture.interceptThread(method = "DELETE") {
            delete.enterChecked()
            httpStatusResponse(400)
        }
        startList()
        exercise(delete)
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun aRejectedArchiveSwipeRestoresTheRowDuringRefreshAndCanBeRetried() =
        withGates { read, write ->
            val fixture = chatApp.fixture
            val requests = AtomicInteger()
            val holdRead = AtomicBoolean(false)
            val events = fixture.rowEventTail()
            val eventResponse = fixture.events
            fixture.events = { request ->
                if (holdRead.get() && request.queryParam("sinceSeqId") != null) read.enter()
                eventResponse(request)
            }
            fixture.interceptThread("archive") { request ->
                if (requests.incrementAndGet() == 1) {
                    write.enter()
                    httpStatusResponse(400)
                } else {
                    events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
                    httpStatusResponse(204)
                }
            }
            startList()
            val row = chatRow()
            scrollListTo(hasChatRow())
            holdRead.set(true)
            refreshWorkspaceChats()
            waitStarted(read)
            row.swipeArchive()
            waitStarted(write)
            row.assertDoesNotExist()
            write.release()
            waitAnyText("Couldn’t complete “Archive chat”.")
            row.assertIsDisplayed()
            assertMissing(text("Refresh chats"), text("Undo"))
            awaitRowActionSettled(CHAT_PERSONAL)

            read.release()
            row.swipeArchive()
            waitAnyText("Chat archived")
            row.assertDoesNotExist()
            assertEquals(2, requests.get())
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListFeedbackRootTest : ChatListRootTestFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactConversationKeepsArchiveUndoBetweenJumpAndComposer() {
        val fixture = chatApp.fixture
        fixture.historyReply = List(32) { "Reply paragraph ${it + 1}." }.joinToString("\n\n")
        fixture.installArchiveCommands()
        startList()
        chatRow().performClick()
        waitText("Reply paragraph 32.")
        tag("conversation").performScrollToNode(hasText("Hello history"))
        val jump = hasTestTag("conversation_jump")
        waitOne(jump)
        val composer = tag("chat_composer").assertIsDisplayed()
        val bottom = composer.bounds().bottom
        chooseConversationManagement("Archive chat")
        waitAny(hasText("Undo") and isEnabled())
        val feedbackBounds = tag("conversation_feedback").assertIsDisplayed().bounds()
        val jumpBounds = node(jump).assertIsDisplayed().bounds()
        assertEquals(
            "Gap below the reading jump",
            8f,
            (feedbackBounds.top - jumpBounds.bottom).value,
            1f,
        )
        assertEquals(8f, (composer.bounds().top - feedbackBounds.bottom).value, 1f)
        assertMinTouchTarget(text("Undo").bounds())
        text("Undo").assertIsDisplayed().performClick()
        tag("conversation").assertIsDisplayed()
        assertEquals(bottom, composer.assertIsDisplayed().bounds().bottom)
        clickBack()
        waitAny(hasChatRow())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun splitConversationKeepsArchiveFeedbackWithTheInitiatingConversation() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val accept = AtomicBoolean(false)
        fixture.interceptThread("archive") { request ->
            if (!accept.get()) httpStatusResponse(400)
            else {
                events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
                httpStatusResponse(204)
            }
        }
        startList()
        val row = chatRow()
        row.performClick()

        fun assertConversationFeedback(message: String) {
            waitAnyText(message)
            tag("conversation_feedback").assertIsDisplayed()
            tag("chat_list_feedback").assertDoesNotExist()
        }
        chooseConversationManagement("Archive chat")
        assertConversationFeedback("Couldn’t complete “Archive chat”.")
        row.assertIsDisplayed()

        accept.set(true)
        chooseConversationManagement("Archive chat")
        assertConversationFeedback("Undo")
        row.assertDoesNotExist()

        withQualifiers("en-rUS-w400dp-h800dp", recreate = ::recreate) {
            compose.activityRule.scenario.onActivity {
                assertEquals(400, it.resources.configuration.screenWidthDp)
            }
            tag("chat_list").assertDoesNotExist()
            assertConversationFeedback("Undo")

            clickBack()
            tag("chat_list").assertIsDisplayed()
            text("Undo").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aConversationFailureAndListFeedbackAreVisibleAtTheSameTime() {
        val delete = chatApp.fixture.holdProjectDeleteGate(503, retryAfter = "0")
        chatApp.fixture.interceptThread("archive") { httpStatusResponse(400) }
        startList()
        chatRow().performClick()
        delete.holdWhile {
            confirmProjectDelete(viaSecondaryClick = true)
            waitStarted(delete)
            text("Delete Project?").assertDoesNotExist()
        }
        val projectFailure = listFeedback(PROJECT_DELETE_FAILED)
        waitOne(projectFailure)

        chooseConversationManagement("Archive chat")
        waitOne(conversationFeedback("Couldn’t complete “Archive chat”."))
        node(projectFailure).assertIsDisplayed()
        assertMissing(
            node(listFeedback("Try again")),
            node(hasContentDescription("Dismiss") and inListFeedback()),
        )
    }

    @Test
    fun notificationSwitchFailurePausesOnlyTheRemainingListUndoTime() {
        archivePersonalChatForUndo()
        advanceUndoTimeBy(2_000)
        val failure = str(R.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitOne(listFeedback(failure))
        text(failure).assertIsDisplayed()
        text("Undo").assertDoesNotExist()

        advance(FEEDBACK_TIMEOUT_MILLIS)
        node(listFeedback("Undo")).assertIsDisplayed()
        advance(1_250)
        text("Undo").assertIsDisplayed()
        advance(2_750)
        text("Undo").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun notificationSwitchFailureLeavesTheAdjacentListUndoRunning() {
        archivePersonalChatForUndo()
        setResearchExpanded(true)
        chatRow(CHAT_IN_PROJECT).performClick()
        waitTag("conversation")
        advanceUndoTimeBy(2_000)
        val failure = str(R.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitOne(conversationFeedback(failure))
        text(failure).assertIsDisplayed()
        node(listFeedback("Undo")).assertIsDisplayed()
        advance(3_500)
        text("Undo").assertDoesNotExist()
        node(conversationFeedback(failure)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun notificationSwitchFailureDoesNotFollowTheSharedHostToAnotherChat() {
        startList()
        setResearchExpanded(true)
        chatRow().performClick()
        waitTag("conversation")
        val failure = str(R.string.auth_switch_workspace_failed)
        tapUnavailableWorkspaceNotification()
        waitOne(conversationFeedback(failure))
        chatRow(CHAT_IN_PROJECT).performClick()
        awaitHistoryPhase(HistoryPhase.Ready)
        text(failure).assertDoesNotExist()
        chatRow().performClick()
        tag("conversation").assertIsDisplayed()
        text(failure).assertDoesNotExist()
    }

    @Test
    fun allRejectedBatchReadsTemporarilyReplaceTheListUndo() {
        chatApp.fixture.installArchiveCommands { request ->
            if (request.lastSegment() == "mark-read") httpStatusResponse(409) else null
        }
        startList()
        chooseRowAction("Archive chat")
        val undo = hasText("Undo")
        waitOne(undo)

        openFilter("Mark all as read")
        val failure = hasText("Couldn’t mark chats as read.")
        waitOne(failure)
        node(undo).assertDoesNotExist()
        text("Research").assert(stateDesc("Unread 1"))

        advance(FEEDBACK_TIMEOUT_MILLIS)
        node(failure).assertDoesNotExist()
        node(undo).performClick()
        waitOne(hasChatRow())
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun archiveUndoExpiresAfterFiveSecondsAndReplacementRestartsFullTimeout() {
        archivePersonalChatForUndo()
        val undo = text("Undo")
        advance(4_500)
        undo.assertIsDisplayed()
        advance(800)
        assertMissing(undo, chatRow())

        openFilter("Archived")
        waitOne(hasChatRow())
        chooseRowAction("Unarchive chat")
        waitText("Chat unarchived")
        advanceUndoTimeBy(2_000)

        openFilter("Inbox")
        waitOne(hasChatRow() and keyDefined(SemanticsActions.OnLongClick))
        chooseRowAction("Archive chat")
        waitText("Chat archived")
        val replacement = text("Chat archived")
        advance(3_600)
        replacement.assertIsDisplayed()
        advance(1_800)
        replacement.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun archiveUndoRetainsTheAccessibilityTimeoutAcrossActivityRecreation() {
        val accessibility =
            checkNotNull(compose.activity.getSystemService(AccessibilityManager::class.java))
        try {
            shadowOf(accessibility).setInteractiveUiTimeout(8_000)
            archivePersonalChatForUndo()
            val undo = text("Undo")
            advanceUndoTimeBy(5_500)
            undo.assertIsDisplayed()
            recreate()
            undo.assertIsDisplayed()
            advance(1_500)
            undo.assertIsDisplayed()
            advance(1_400)
            undo.assertDoesNotExist()
        } finally {
            shadowOf(accessibility).setInteractiveUiTimeout(0)
        }
    }

    private fun archivePersonalChatForUndo() {
        chatApp.fixture.installArchiveCommands()
        startList()
        chooseRowAction("Archive chat")
        waitOne(hasText("Undo") and isEnabled())
    }

    private fun advanceUndoTimeBy(millis: Long) {
        // The Compose test clock advances coroutines, while elapsed Android uptime tracks pauses.
        compose.runOnIdle { ShadowSystemClock.advanceBy(Duration.ofMillis(millis)) }
        advance(millis)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun onlyTheInterruptedUndoPausesWhileListErrorsFinishInOrder() {
        chatApp.fixture.installArchiveCommands { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_IN_PROJECT/archive" -> {
                    add(25L to request.rowEvent(25, CHAT_IN_PROJECT, "archived"))
                    httpStatusResponse(204)
                }
                "/api/chat-threads/$CHAT_IN_PROJECT/unarchive" -> httpStatusResponse(400)
                "/api/chat-thread-unreads/mark-read" -> httpStatusResponse(409)
                else -> null
            }
        }
        startList()
        chatRow().performClick()
        chooseConversationManagement("Archive chat")
        val listUndo = listFeedback("Undo")
        val conversationUndo = conversationFeedback("Undo")
        waitOne(conversationUndo)

        setResearchExpanded(true)
        chooseRowAction("Archive chat", CHAT_IN_PROJECT)
        waitOne(listUndo)
        node(conversationUndo).assertIsDisplayed()
        advanceUndoTimeBy(2_000)

        openFilter("Archived")
        chooseRowAction("Unarchive chat", CHAT_IN_PROJECT)
        val firstError = listFeedback("Couldn’t complete “Unarchive chat”.")
        waitOne(firstError)

        openFilter("Mark all as read")
        waitList { it.markAllReadFailures.isNotEmpty() }
        val secondError = listFeedback("Couldn’t mark chats as read.")
        node(firstError).assertIsDisplayed()
        node(secondError).assertDoesNotExist()
        advance(FEEDBACK_TIMEOUT_MILLIS)
        node(secondError).assertIsDisplayed()
        node(conversationUndo).assertDoesNotExist()
        advance(FEEDBACK_TIMEOUT_MILLIS)
        node(listUndo).assertIsDisplayed()
        advance(1_250)
        node(listUndo).assertIsDisplayed()
        advance(2_750)
        node(listUndo).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun archiveAndRestoreUpdatePlacementAndKeepTheOpenConversation() =
        withGates { readback, unarchive ->
            val fixture = chatApp.fixture
            val commands = CopyOnWriteArrayList<RecordedRequest>()
            fixture.installArchiveCommands(
                events = fixture.rowEventTail { if (it == 23L) readback.enter() },
                commands = commands,
                beforeUnarchive = unarchive::holdChecked,
            )
            startList()
            val target = hasChatRow()
            val row = node(target)
            scrollListTo(target)
            row.performClick()
            waitAnyText("Native history", substring = true)
            row.performTouchInput {
                val second = center.copy(x = width * 0.45f)
                down(0, center.copy(x = width * 0.8f))
                down(1, second)
                up(0)
                moveTo(1, second.copy(x = second.x - 20.dp.toPx()))
                up(1)
            }
            row.assertIsDisplayed()
            row.performTouchInput {
                val first = center.copy(x = width * 0.8f)
                val second = center.copy(x = width * 0.55f)
                down(0, first)
                moveTo(0, first.copy(x = first.x - 24.dp.toPx()))
                down(1, second)
                up(0)
                moveTo(1, second.copy(x = second.x - 84.dp.toPx()))
                up(1)
            }
            row.assertIsDisplayed()
            assertTrue(commands.isEmpty())
            chooseRowAction("Archive chat")
            waitStarted(readback)
            row.assertDoesNotExist()
            tag("conversation").assertExists()
            readback.release()
            waitGone(target)
            openFilter("Archived")
            val filterLayout = tag("chat_filter_heading", useUnmergedTree = true).textLayoutResult()
            assertEquals("Archived".length, filterLayout.getLineEnd(0, visibleEnd = true))
            scrollListTo(target)
            awaitRowActionSettled(CHAT_PERSONAL)
            row.longClickAction()
            text("Unarchive chat").performClick()
            waitFor { commands.size == 2 }
            assertMissing(row, text("Chat unarchived"))
            unarchive.release()
            waitText("Chat unarchived")
            text("Undo").assertIsDisplayed()
            openFilter("Inbox")
            scrollListTo(target)
            assertExists(row, tag("conversation"))
            awaitRowActionSettled(CHAT_PERSONAL)
            assertEquals(listOf("archive", "unarchive"), commands.map { it.lastSegment() })
            assertEquals(2, commands.mapNotNull { it.queryParam("eventId") }.distinct().size)
        }

    @Test
    fun chatTitleWaitsForConfirmationWhilePinningAppearsImmediately() =
        withGates { readback, rename, pin ->
            val renameEvent = AtomicReference<String>()
            val fixture = chatApp.fixture
            val events = fixture.rowEventTail { readback.enter() }
            val commands = CopyOnWriteArrayList<RecordedRequest>()
            fixture.interceptThread("rename", method = "POST") { request ->
                commands += request
                val body = request.jsonBody()
                renameEvent.set(
                    renamedChatEvent(24, body.str("title"), id = body.str("eventId")).second,
                )
                rename.hold()
                httpStatusResponse(503)
            }
            fixture.interceptThread("pin", method = "POST") { request ->
                commands += request
                pin.hold()
                val rank = request.queryParam("pinOrder")
                events +=
                    25L to request.rowEvent(25, CHAT_PERSONAL, "pinned", ",\"pinOrder\":\"$rank\"")
                httpStatusResponse(204)
            }
            fixture.interceptThread("unpin", method = "POST") { request ->
                commands += request
                events += 26L to request.rowEvent(26, CHAT_PERSONAL, "unpinned")
                httpStatusResponse(204)
            }
            startList()
            waitAnyText("Personal chat")
            val row = chatRow()
            val model = readySession().chats
            compose.runOnIdle {
                model.renameThread(CHAT_PERSONAL, "   ")
                model.renameThread(CHAT_PERSONAL, "Personal chat")
                model.renameThread(CHAT_PERSONAL, "  Weekly brief  ")
                assertEquals(
                    ChatRowAction.Rename,
                    model.uiState.value.pendingRowActions[CHAT_PERSONAL],
                )
            }
            waitIdle { renameEvent.get() != null }
            row.assert(hasText("Personal chat"))
            rename.release()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assert(hasText("Personal chat"))
            assertEquals(1, commands.size)
            events += 24L to checkNotNull(renameEvent.get())
            refreshWorkspaceChats()
            // Drain Android Main so the list worker can finish a prior read and start this one.
            waitStarted(readback)
            row.assert(hasText("Personal chat"))
            readback.release()
            waitAnyText("Weekly brief")

            val pinned = stateDesc("Active, Pinned")
            val personal = hasChatRow()
            row.longClickAction()
            text("Manage chat").assertExists()
            text("Pin chat").performClick()
            waitAny(personal and stateDesc("Active, Pinned, Updating chat…"))
            pin.release()
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal and pinned)
            row.longClickAction()
            text("Unpin chat").performClick()
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal and !pinned)
            tag("conversation").assertDoesNotExist()
            assertEquals(listOf("rename", "pin", "unpin"), commands.map { it.lastSegment() })
            assertEquals("Weekly brief", commands[0].jsonBody().str("title"))
            assertEquals("a0", commands[1].queryParam("pinOrder"))
            val renameId = commands[0].commandEventId()
            assertEquals(renameId, UUID.fromString(renameId).toString())
            assertEquals(
                3,
                (listOf(renameId) + commands.drop(1).mapNotNull { it.queryParam("eventId") })
                    .distinct()
                    .size,
            )
        }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListProjectsRootTest : ChatListRootTestFixture() {
    @Test
    fun emptyListActionsWaitForTheFirstConfirmedChatSnapshot() {
        val app = chatApp
        val chatsGate = RequestGate()
        app.fixture.events = { request ->
            val initialRead = request.queryParam("sinceSeqId") == null
            if (initialRead) chatsGate.hold()
            val events = if (initialRead) chatEventWire() else ""
            jsonResponse("""{"events":[$events],"hasMore":false}""")
        }
        val project = text("Research")
        val action = text("New chat in this Project")
        val archiveEmpty = text("No archived chats")
        chatsGate.holdWhile {
            app.responseGate.countDown()
            waitText("Research")
            scrollListTo(hasText("Research"))
            project.performClick()
            project.assert(keyDefined(SemanticsActions.Collapse))
            action.assertDoesNotExist()

            openFilter("Archived")
            tag("chat_filter_heading").assert(hasText("Archived"))
            archiveEmpty.assertDoesNotExist()
            text("Back to Inbox").assertIsDisplayed().performClick()
            project.assertIsDisplayed()
        }

        waitText("New chat in this Project")
        assertMinTouchTarget(action.assertIsEnabled().bounds())
        val actionStyle = text("New chat in this Project", useUnmergedTree = true).textStyle()
        assertEquals(16.sp, actionStyle.fontSize)
        assertEquals(24.sp, actionStyle.lineHeight)
        assertEquals(FontWeight.Normal, actionStyle.fontWeight)
        openFilter("Archived")
        waitText("No archived chats")
        val emptyBounds = archiveEmpty.assertIsDisplayed().bounds()
        val backToInbox = text("Back to Inbox")
        val art = tag("content-empty-illustration").assertIsDisplayed().bounds()
        assertEquals(130f, (art.bottom - art.top).value, 1f)
        assertEquals(16f, (emptyBounds.top - art.bottom).value, 1f)
        assertTrue(art.top > backToInbox.bounds().bottom)
        assertEquals((emptyBounds.left + emptyBounds.right).value, (art.left + art.right).value, 2f)
        backToInbox.performClick()
        waitText("New chat in this Project")
        action.performClick()
        node(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        assertDisplayed(desc("Send to Research"), tag("message_input"))
    }

    @Test
    fun aPopulatedProjectStartsItsOwnChatFromTheRowMenu() {
        startList()
        scrollListTo(hasText("Research"))
        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        node(hasText("Research").and(inTag("workspace_popup"))).assertDoesNotExist()
        text("New chat in this Project").performClick()
        node(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        assertDisplayed(desc("Send to Research"), tag("message_input"))
    }

    @Test
    fun successfulProjectRenameClosesWithTheNameReturnedByTheServer() {
        val fixture = chatApp.fixture
        val writeSent = AtomicBoolean()
        val readback = RequestGate()
        val readEvents = fixture.projectEvents
        fixture.projectEvents = { request ->
            if (writeSent.get()) readback.enter()
            readEvents(request)
        }
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") {
            writeSent.set(true)
            jsonResponse(projectJson(name = "Newer name"))
        }
        startList()

        readback.holdWhile {
            text("Research").longPress()
            text("Rename").performClick()
            val editor = desc("Project name")
            editor.performTextReplacement("Submitted name")
            editor.assertTextContains("Submitted name")
            text("Save").assertIsEnabled()
            editor.performImeAction()
            waitText("Newer name")

            assertMissing(editor, text("Project name saved"))
            text("Newer name").assertIsDisplayed()
            waitStarted(readback)
            text("Newer name").longPress()
            text("Rename").assertIsEnabled().performClick()
            editor.assertTextContains("Newer name")
            text("Save").assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w450dp-h850dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ambiguousProjectRenameReportsFailureForANewerDraftAndAppliesTheLateEventSilently() {
        val fixture = chatApp.fixture
        val pending = RequestGate()
        val writes = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            val body = request.jsonBody()
            check(body.str("name") == "Field notes")
            writes += body.str("eventId")
            pending.hold()
            httpStatusResponse(503)
        }
        val projectEvents = fixture.projectEventTail()
        val readProjectEvents = fixture.projectEvents
        fixture.projectEvents = { request ->
            reads.incrementAndGet()
            readProjectEvents(request)
        }
        startList()
        val editor = desc("Project name")
        val save = text("Save")
        var beforeSaveReads = 0
        pending.holdWhile {
            text("Research").longPress()
            text("Rename").performClick()
            editor.performTextReplacement("a".repeat(121))
            val nameTooLong = str(R.string.chat_project_name_too_long, 120)
            val lengthError = text(nameTooLong, useUnmergedTree = true)
            lengthError.assertDoesNotExist()
            val fieldBounds = editor.bounds()
            val saveBounds = save.bounds()
            save.performClick()
            lengthError.assertIsDisplayed()
            editor.assert(errorState(nameTooLong))
            assertEquals(fieldBounds, editor.bounds())
            assertEquals(saveBounds, save.bounds())
            assertTrue(writes.isEmpty())
            editor.performTextReplacement("  Field notes  ")
            lengthError.assertDoesNotExist()
            assertEquals(saveBounds, save.bounds())
            val beforeSave = System.currentTimeMillis()
            beforeSaveReads = reads.get()
            save.performClick()
            waitFor { writes.size == 1 }
            val operationId = UUID.fromString(writes.first())
            val issuedAt = operationId.mostSignificantBits ushr 16
            assertEquals(7, operationId.version())
            assertEquals(2, operationId.variant())
            assertTrue(issuedAt in beforeSave..System.currentTimeMillis())
            editor.assertTextContains("  Field notes  ")
            assertEquals(saveBounds, text(UiR.string.settings_saving).assertIsNotEnabled().bounds())
            text("Cancel").assertIsNotEnabled()
            assertEquals("Research", currentList()?.projects?.single()?.name)
            editor.replaceAndSelect("New project draft", TextRange(2, 6))
        }
        waitText(SAVE_FAILED)
        editor
            .assertTextContains("New project draft")
            .assertIsFocused()
            .assert(errorState(SAVE_FAILED))
        assertEquals(TextRange(2, 6), editor.selectionRange())
        save.assertIsEnabled()
        assertEquals(beforeSaveReads, reads.get())
        assertEquals("Research", currentList()?.projects?.single()?.name)
        projectEvents +=
            1L to projectEventJson(writes.single(), 1, CHAT_PROJECT, "renamed", "Field notes")
        refreshWorkspaceChats()
        waitList { it.projects.singleOrNull()?.name == "Field notes" }
        editor.assertTextContains("New project draft")
        save.assertIsEnabled()
        assertMissing(text(SAVE_FAILED), text("Project name saved"))
        editor.performTextReplacement("  Field notes  ")
        save.assertIsNotEnabled()
        assertEquals(1, writes.size)
        text("Cancel").performClick()
        editor.assertDoesNotExist()
        text("Field notes").assertIsDisplayed()
    }

    @Test
    fun rejectedProjectRenameLeavesTheListAndUndoInPlace() {
        val rename = RequestGate()
        chatApp.fixture.installArchiveCommands { request ->
            if (request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT") {
                rename.enter()
                httpStatusResponse(409)
            } else null
        }
        startList()
        val chat = chatRow()
        text("Research").performClick()
        val projectChild = chatRow(CHAT_IN_PROJECT)
        val positionBeforeRejection = rename.holdWhile {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameProject(CHAT_PROJECT, "Field notes") }
            waitStarted(rename)
            text("Research").assertIsDisplayed()

            scrollListTo(hasChatRow())
            chat.swipeArchive()
            waitAnyText("Chat archived")
            projectChild.assertIsDisplayed().bounds().top
        }
        waitList { it.projectRenameRejection?.projectId == CHAT_PROJECT }
        text("Research").assertIsDisplayed()
        assertEquals(positionBeforeRejection, projectChild.bounds().top)
        text("Undo").assertIsDisplayed().assertIsEnabled().performClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        chat.assertIsDisplayed()
    }

    @Test
    fun keyboardMoveFocusesTheCollapsedDestinationWithoutOpeningIt() = withKeyboardProjectMove {
        chatRow().focusAndPress(Key.Menu)
        text("Manage chat").focusAndPress(Key.Enter)
        text("Move chat").focusAndPress(Key.Enter)
        chooseResearchByKeyboard()

        assertCollapsedProjectMove()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMovePickerFocusesTheVisibleProjectWhenTheFilterExcludesTheChat() =
        withKeyboardProjectMove(includeSecondProject = true) {
            openPersonalConversation()
            openFilter("Unread")

            val filterHeading = tag("chat_filter_heading").assert(hasText("Unread"))
            chatRow().assertDoesNotExist()
            text("Research").assertIsDisplayed()

            openConversationMovePicker()
            assertTrue(
                node(dialogText("New Project")).bounds().top <
                    node(dialogText("Research")).bounds().top,
            )
            node(dialogText("Archived destination")).assertDoesNotExist()
            chooseResearchByKeyboard()

            assertCollapsedProjectMove()
            filterHeading.assert(hasText("Unread"))
            assertDisplayed(text("Personal chat"), text("Hello history"))
        }

    @Test
    fun compactConversationMoveKeepsTheOriginFocusedAndSettlesSilently() = withKeyboardProjectMove {
        openPersonalConversation()
        chooseConversationMove()

        assertMoveSettledSilently()
        tag("chat_list").assertDoesNotExist()
        desc("Chat actions").assertIsFocused()
        text("Hello history").assertIsDisplayed()

        clickBack()
        tag("chat_list").assertIsDisplayed()
        assertMissing(chatRow(), tag("chat_list_feedback"))
    }

    private fun withKeyboardProjectMove(
        includeSecondProject: Boolean = false,
        block: () -> Unit,
    ) = withKeyboardMode { app ->
        if (includeSecondProject) {
            app.fixture.projects = {
                projectsSnapshotJson(
                    projectJson(),
                    projectJson("77777777-7777-4777-8777-777777777777", "Delivery"),
                    projectJson(
                        "88888888-8888-4888-8888-888888888888",
                        "Archived destination",
                        archived = true,
                    ),
                )
            }
        }
        app.fixture.installProjectMoveCommand()
        startList()
        block()
    }

    private fun openPersonalConversation() {
        chatRow().performClick()
        waitText("Hello history")
    }

    private fun chooseConversationMove() {
        openConversationMovePicker()
        chooseResearchByKeyboard()
    }

    private fun openConversationMovePicker() {
        desc("Chat actions").focusAndPress(Key.Enter)
        text("Manage chat").focusAndPress(Key.Enter)
        text("Move chat").focusAndPress(Key.Enter)
    }

    private fun chooseResearchByKeyboard() {
        node(dialogText("Research")).focusAndPress(Key.Enter)
    }

    private fun assertCollapsedProjectMove() {
        assertMoveSettledSilently()
        node(hasText("Research") and inTag("chat_list"))
            .assertIsFocused()
            .assert(keyDefined(SemanticsActions.Expand))
        assertMissing(chatRow(), text("Project chat"))
    }

    private fun assertMoveSettledSilently() {
        waitList { list ->
            CHAT_PERSONAL !in list.pendingRowActions &&
                list.confirmedThreads.singleOrNull { it.id == CHAT_PERSONAL }?.projectId ==
                    CHAT_PROJECT
        }
        assertMissing(tag("chat_list_feedback"), tag("conversation_feedback"))
    }

    @Test
    fun optimisticProjectDeletionClosesDialogImmediatelyAndRollsBackWithSnackbar() =
        withKeyboardMode { app ->
            val deleteIds = CopyOnWriteArrayList<String>()
            app.fixture.setInitialEvents(
                listOf(
                    chatEventWire(),
                    projectChatEvent(),
                    pinnedChatEvent(24, "a0"),
                    pinnedChatEvent(25, "a2", CHAT_IN_PROJECT),
                ),
            )
            val delete =
                app.fixture.holdProjectDeleteGate(503, retryAfter = "0") {
                    deleteIds += it.commandEventId()
                }
            startList()
            val projectRow = text("Research")
            projectRow.focusAndPress(Key.Menu)
            text("Delete Project").performClick()
            text("Delete Project?").assertIsDisplayed()
            node(dialogText("Research", substring = true)).assertIsDisplayed()
            assertEquals(0, deleteIds.size)
            text("Cancel").performClick()
            text("Delete Project?").assertDoesNotExist()
            projectRow.assertIsFocused()

            projectRow.press(Key.Menu)
            text("Delete Project").performClick()
            text("Delete Project?").assertIsDisplayed()
            delete.holdWhile {
                text("Delete Project").assertIsEnabled().performClick()
                assertMissing(text("Delete Project?"), text("Research"))
                assertDisplayed(chatRow(), chatRow(CHAT_IN_PROJECT))
                assertTrue(chatRow().topPx() < chatRow(CHAT_IN_PROJECT).topPx())
                waitFor { deleteIds.size == 1 }
            }
            val failure = listFeedback(PROJECT_DELETE_FAILED)
            waitOne(failure)
            text("Delete Project?").assertDoesNotExist()
            assertDisplayed(text("Research"), node(failure))
            node(listFeedback("Try again")).assertDoesNotExist()
            assertEquals(3, deleteIds.size)
            assertEquals(1, deleteIds.distinct().size)
            assertEquals(CHAT_PROJECT, thread(CHAT_IN_PROJECT)?.projectId)
        }

    @Test
    fun unknownProjectDeletionDoesNotReplayFeedbackAfterLeavingTheList() {
        val delete = chatApp.fixture.holdProjectDeleteGate(503, retryAfter = "0")
        startList()
        delete.holdWhile {
            confirmProjectDelete()
            waitStarted(delete)
            text("Delete Project?").assertDoesNotExist()
            chatRow().performClick()
            tag("chat_list").assertDoesNotExist()

            delete.release()
            waitList { it.projectList.pendingDeletes.isEmpty() }
            text(PROJECT_DELETE_FAILED).assertDoesNotExist()

            clickBack()
            text("Research").assertIsDisplayed()
            text(PROJECT_DELETE_FAILED).assertDoesNotExist()
        }
    }

    @Test
    fun movingAChatPreservesAQueuedProjectDeletionError() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val delete = fixture.holdProjectDeleteGate(409)
        fixture.interceptThread("archive") { httpStatusResponse(400) }
        fixture.installProjectMoveCommand(events)
        startList()
        val archiveError = listFeedback("Couldn’t complete “Archive chat”.")
        val projectError = listFeedback(PROJECT_DELETE_FAILED)
        delete.holdWhile {
            confirmProjectDelete()
            waitStarted(delete)
            text("Delete Project?").assertDoesNotExist()

            chooseRowAction("Archive chat")
            waitOne(archiveError)

            delete.release()
            waitList { list ->
                list.projectList.pendingDeletes.isEmpty() &&
                    list.projectList.deleteFeedback.singleOrNull()?.projectId == CHAT_PROJECT
            }
            node(archiveError).assertIsDisplayed()
            node(projectError).assertDoesNotExist()
            chooseRowManagement("Move chat")
            node(dialogText("Research")).performClick()
            waitFor { thread()?.projectId == CHAT_PROJECT }

            advance(FEEDBACK_TIMEOUT_MILLIS)
            node(projectError).assertIsDisplayed()
        }
    }

    @Test
    fun projectDeletionRegroupsChatsWithoutAdditionalSuccessFeedback() {
        val fixture = chatApp.fixture
        val chatReadAvailable = AtomicBoolean(false)
        val events = fixture.rowEventTail()
        val projectEvents = fixture.projectEventTail()
        val readChatEvents = fixture.events
        fixture.events = { request ->
            if (projectEvents.isNotEmpty() && !chatReadAvailable.get()) httpStatusResponse(503)
            else readChatEvents(request)
        }
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "DELETE") { request ->
            events +=
                24L to
                    chatEventWire(
                        "00000024-0000-4000-8000-000000000000",
                        24,
                        CHAT_IN_PROJECT,
                        "project_updated",
                        extra = ",\"projectId\":null",
                    )
            projectEvents +=
                1L to projectEventJson(request.commandEventId(), 1, CHAT_PROJECT, "deleted")
            httpStatusResponse(204)
        }
        startList()
        confirmProjectDelete()

        assertMissing(text("Delete Project?"), text("Research"))
        waitList { it.projects.isEmpty() && it.projectList.pendingDeletes.isEmpty() }
        val deletionMessage = "Project deleted and its chats moved outside Projects."
        assertNull(checkNotNull(thread(CHAT_IN_PROJECT)).projectId)
        assertEquals(CHAT_PROJECT, confirmedThread(CHAT_IN_PROJECT)?.projectId)
        text("Project chat").assertIsDisplayed()
        text(deletionMessage).assertDoesNotExist()

        chatReadAvailable.set(true)
        refreshWorkspaceChats()
        waitList { state ->
            val confirmed = state.confirmedThreads.singleOrNull { it.id == CHAT_IN_PROJECT }
            confirmed != null &&
                confirmed.projectId == null &&
                !state.projectList.isDeleting(CHAT_PROJECT)
        }
        text("Project chat").assertIsDisplayed()
        text(deletionMessage).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun projectPinMoveRestoresTheFailedRankAndAcceptsItsLateEvent() {
        val fixture = chatApp.fixture
        val neighbor = "99999999-9999-4999-8999-999999999999"
        val outside = "18888888-8888-4888-8888-888888888888"
        fun seed(seq: Long, id: String, title: String, rank: String, project: Boolean) =
            listOf(
                chatEventWire(
                    id = "00000000-0000-4000-8000-${seq.toString().padStart(12, '0')}",
                    seq = seq,
                    thread = id,
                    title = title,
                    extra = if (project) ",\"projectId\":\"$CHAT_PROJECT\"" else "",
                ),
                pinnedChatEvent(seq + 1, rank, id),
            )
        fixture.setInitialEvents(
            seed(17, CHAT_PERSONAL, "First Project pin", "a0", true) +
                seed(19, neighbor, "Neighbor pin", "a1", true) +
                seed(21, CHAT_IN_PROJECT, "Tied Project pin", "a1", true) +
                seed(23, outside, "Outside pin", "a1", false),
        )
        val events = fixture.rowEventTail()
        val rejectMoved = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        fixture.commandResponse = { request ->
            val url = request.requestUrl
            if (request.method != "POST" || request.lastSegment() != "pin-order") null
            else {
                val id = checkNotNull(url).pathSegments[2]
                commands += request
                if (id == CHAT_PERSONAL && rejectMoved.get()) httpStatusResponse(503)
                else {
                    val seq = 24L + commands.size
                    val body = request.jsonBody()
                    events +=
                        seq to
                            chatEventWire(
                                body.str("eventId"),
                                seq,
                                id,
                                "sort_touched",
                                extra = ",\"pinOrder\":${body.getValue("pinOrder")}",
                            )
                    httpStatusResponse(204)
                }
            }
        }
        startList()
        setResearchExpanded(true)
        val first = chatRow()
        val target = chatRow(neighbor)
        val failedMove = "Couldn’t complete “Move down”."
        first.longClickAction()
        text("Move up").assertDoesNotExist()
        text("Move down").performClick()
        waitAnyText(failedMove)
        text("Refresh chats").assertDoesNotExist()
        assertTrue(first.topPx() < target.topPx())
        assertEquals(2, commands.size)
        val lost = commands.last().jsonBody()
        events +=
            26L to
                chatEventWire(
                    lost.str("eventId"),
                    26,
                    kind = "sort_touched",
                    extra = ",\"pinOrder\":${lost.getValue("pinOrder")}",
                )
        refreshWorkspaceChats()
        waitFor { confirmedThread()?.pinOrder == "a2" }
        advance(FEEDBACK_TIMEOUT_MILLIS)
        text(failedMove).assertDoesNotExist()
        rejectMoved.set(false)
        first.longClickAction()
        text("Move up").performClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        waitFor { first.topPx() < target.topPx() }
        assertTrue(first.topPx() < chatRow(CHAT_IN_PROJECT).topPx())
        assertEquals(
            listOf(CHAT_IN_PROJECT to "a3", CHAT_PERSONAL to "a2", CHAT_PERSONAL to "a0"),
            commands.map { command ->
                command.requestUrl?.pathSegments?.get(2) to command.jsonBody().str("pinOrder")
            },
        )
        assertEquals(3, commands.map { it.commandEventId() }.toSet().size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneProjectDeletionClearsOpenConversationSubtitleAndRestoresOnRollback() {
        val delete = chatApp.fixture.holdProjectDeleteGate(409)
        startList()
        text("Research").performClick()
        chatRow(CHAT_IN_PROJECT).performClick()
        waitFor { hasNodeCount(hasText("Research"), 2) }
        delete.holdWhile {
            confirmProjectDelete(node(hasText("Research") and inTag("chat_list")))
            waitStarted(delete)
            assertMissing(text("Delete Project?"), text("Research"))
            assertNull(checkNotNull(thread(CHAT_IN_PROJECT)).projectId)
        }
        waitOne(listFeedback(PROJECT_DELETE_FAILED))
        waitFor { hasNodeCount(hasText("Research"), 2) }
        assertEquals(CHAT_PROJECT, thread(CHAT_IN_PROJECT)?.projectId)
    }

    @Test
    @Config(qualifiers = "en-rUS-w440dp-h900dp-440dpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun scaledSkeletonMatchesLoadedProjectAndChatRows() = withLargeText {
        advance(320)
        val placeholders =
            compose.onAllNodesWithTag("chat_list_skeleton_row", useUnmergedTree = true)
        val projectSlot = placeholders[0].assertIsDisplayed().bounds()
        val chatSlot = placeholders[1].assertIsDisplayed().bounds()
        startList()
        val project = text("Research").bounds()
        val chat = chatRow().bounds()
        assertEquals(projectSlot.top, project.top)
        assertEquals(projectSlot.bottom, project.bottom)
        assertEquals(chatSlot.top, chat.top)
        assertEquals(chatSlot.bottom, chat.bottom)
        assertTrue(
            "Expected a scaled placeholder row: $projectSlot",
            projectSlot.bottom - projectSlot.top > 56.dp,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun rowHoverAndKeyboardFocusKeepTheirOwnFeedback() = withKeyboardMode {
        startList()
        val chat = chatRow()
        val project = text("Research")
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val ordinaryHover = colors.onSurface.copy(alpha = .08f).compositeOver(colors.surface)
        val selectedHover =
            colors.onSecondaryContainer.copy(alpha = .08f).compositeOver(colors.secondaryContainer)

        project.requestFocusAndAssert()
        assertFocusOutline(project, colors.surface, colors.onSurface)
        project.performMouseInput { moveTo(center) }
        assertFocusOutline(project, ordinaryHover, colors.onSurface)
        chat.performMouseInput { moveTo(center) }
        project.assertIsFocused()
        assertFocusOutline(project, colors.surface, colors.onSurface)
        val chatPixels = chat.captureToImage().toPixelMap()
        assertColorClose(chatPixels[chatPixels.width / 2, 0], ordinaryHover)
        chat.performMouseInput { exit() }
        // Keep the native press ripple out of the hover and focus captures.
        chat
            .performSemanticsAction(SemanticsActions.OnClick)
            .assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        chat.requestFocusAndAssert()
        assertFocusOutline(chat, colors.secondaryContainer, colors.onSecondaryContainer)
        chat.performMouseInput { enter(center) }
        assertFocusOutline(chat, selectedHover, colors.onSecondaryContainer)
    }

    @Test
    fun emptyInboxWaitsForProjectsAndRecoversFromTheirFirstFailure() = withGate { projects ->
        val fixture = chatApp.fixture
        fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
        fixture.projects = {
            projects.holdChecked()
            httpStatusResponse(400)
        }
        val loading = hasContentDescription(str(R.string.chat_loading))
        val inboxEmpty = text(R.string.chat_empty)
        val failure = hasTestTag("content-read-failure-illustration")
        val sitting = tag("content-empty-illustration")

        chatApp.responseGate.countDown()
        waitList { it.confirmedAt != null }
        waitOne(loading, 5_000)
        assertMissing(inboxEmpty, sitting)
        openFilter("Archived")
        assertDisplayed(text("No archived chats"), sitting)
        text("Back to Inbox").performClick()

        projects.release()
        waitOne(failure, 5_000)
        assertDisplayed(node(failure), text(UiR.string.composer_new))
        assertMissing(
            node(loading),
            inboxEmpty,
            sitting,
            text(R.string.chat_metadata_unavailable),
        )

        fixture.projects = { projectsSnapshotJson() }
        refreshWorkspaceChats()
        waitText(str(R.string.chat_empty), timeoutMillis = 5_000)
        assertDisplayed(inboxEmpty, sitting)
        node(failure).assertDoesNotExist()
    }

    @Test
    fun aLateProjectFailureDoesNotNotifyAfterReturningToTheList() = withGate { project ->
        val fixture = startList().fixture
        fixture.projectEvents = {
            project.enterChecked()
            httpStatusResponse(400)
        }
        val snackbar = listFeedback(str(R.string.chat_metadata_unavailable))

        refreshWorkspaceChats()
        waitStarted(project)
        openPersonalChat()
        tag("conversation").assertIsDisplayed()
        tag("chat_list").assertDoesNotExist()
        clickBack()
        text("Personal chat").assertIsDisplayed()

        project.release()
        waitList { it.projectsPhase == ChatReadPhase.Failed }
        text(R.string.chat_metadata_unavailable).assertDoesNotExist()

        refreshWorkspaceChats()
        waitOne(snackbar, 5_000)
        node(snackbar).assertIsDisplayed()
    }
}
