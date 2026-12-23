package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.AssistantRecoveryService
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatListReadFailure
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.chat.displayUnreadAt
import ai.okou.android.chat.isUnread
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.push.NotificationDestination
import ai.okou.android.settings.DefaultModelPreference
import ai.okou.android.settings.UserModelCatalog
import ai.okou.android.share.IncomingShare
import android.content.Intent
import android.os.Looper
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityManager
import androidx.annotation.StringRes
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.LiveRegionMode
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
import androidx.compose.ui.test.getUnclippedBoundsInRoot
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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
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
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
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
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

private const val FEEDBACK_TIMEOUT_MILLIS = 5_000L
private const val SAVE_FAILED = "Couldn’t save. Your changes are kept."
private const val LINK_UNAVAILABLE = "This conversation link is unavailable."
private const val PROJECT_DELETE_FAILED = "Couldn’t delete the project."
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
    private fun renameEditor() = desc("Chat title")

    private fun interceptPersonalRename(handler: (RecordedRequest) -> MockResponse?) =
        chatApp.fixture.interceptThread("rename", handler = handler)

    @Test
    fun chatStatusRetriesFromTheListAndClearsFromTheConversation() = withKeyboardMode {
        val events = chatApp.fixture.rowEventTail()
        val writes = AtomicInteger()
        val release = CountDownLatch(1)
        interceptPersonalRename { request ->
            val body = request.jsonCommandBody()
            if (writes.incrementAndGet() == 1) {
                release.await()
                httpStatusResponse(400)
            } else {
                events +=
                    renamedChatEvent(24L + events.size, body.str("title"), body.str("eventId"))
                httpStatusResponse(204)
            }
        }
        startList()
        chatRow().focusAndPress(Key.Menu)
        text("Status").performClick()
        val urgent = text("Urgent")
        val choiceBounds = urgent.bounds()
        val failure = str(R.string.chat_status_failed)
        text(failure).assertDoesNotExist()
        releaseLatches(release) {
            urgent.performClick()
            waitFor { writes.get() == 1 }
            urgent.assertIsNotEnabled()
            assertEquals(choiceBounds, urgent.bounds())
            text("Done").assertIsNotEnabled()
            assertEquals("Personal chat", thread()?.title)
            events += renamedChatEvent(24, "Updated chat")
            refreshWorkspaceChats()
            awaitConfirmedTitle("Updated chat")
            desc(UiR.string.settings_saving).assertIsDisplayed()
            urgent.assertIsNotEnabled()
        }
        waitText(failure)
        assertEquals(choiceBounds, urgent.bounds())
        urgent.assertIsEnabled().performClick()
        // As on iOS, the status emoji stands in the row's status column, read first in its state.
        waitOne(hasChatRow() and hasText("Updated chat") and rowStatus("🔥") and isFocused())
        assertMissing(urgent, text(failure))

        chatRow().performClick()
        openChatAction("Status")
        urgent.assertIsSelected().performClick()
        urgent.assertDoesNotExist()
        openChatAction("Status")
        node(keyDefined(SemanticsProperties.SelectableGroup))
            .performScrollToNode(hasText("Clear status"))
        text("Clear status").performClick()
        waitText("Updated chat")
        text("Clear status").assertDoesNotExist()
        assertEquals(3, writes.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun chatStatusKeepsTheFailureAndRetryWhenNarrowingHidesTheList() {
        val events = chatApp.fixture.rowEventTail()
        val writes = AtomicInteger()
        interceptPersonalRename { request ->
            if (writes.incrementAndGet() == 1) httpStatusResponse(400)
            else {
                val body = request.jsonCommandBody()
                events += renamedChatEvent(24, body.str("title"), body.str("eventId"))
                httpStatusResponse(204)
            }
        }
        startList()
        chatRow().performClick()
        chooseRowAction("Status")
        text("Urgent").performClick()
        val failure = str(R.string.chat_status_failed)
        waitText(failure)

        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("en-rUS-w400dp-h800dp")
            recreate()
            tag("chat_list").assertDoesNotExist()
            text(failure).assertIsDisplayed()
            advance(FEEDBACK_TIMEOUT_MILLIS)
            text(failure).assertDoesNotExist()
            assertEquals(1, writes.get())
            text("Urgent").assertIsDisplayed().assertIsEnabled().performClick()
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
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        interceptPersonalRename {
            started.countDown()
            awaitLatch(release)
            httpStatusResponse(400)
        }
        startList()
        events += renamedChatEvent(24, "🔥 Personal chat")
        refreshWorkspaceChats()
        awaitConfirmedTitle("🔥 Personal chat")
        chooseRowAction("Status")
        node(keyDefined(SemanticsProperties.SelectableGroup))
            .performScrollToNode(hasText("Clear status"))
        val clear = text("Clear status")
        val bounds = clear.bounds()
        releaseLatches(release) {
            clear.performClick()
            waitLatch(started)
            events += renamedChatEvent(25, "Synced chat")
            refreshWorkspaceChats()
            awaitConfirmedTitle("Synced chat")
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
        interceptPersonalRename { request ->
            val body = request.jsonCommandBody()
            events += renamedChatEvent(25, body.str("title"), body.str("eventId"))
            httpStatusResponse(204)
        }
        startList()
        chooseRowAction("Status")
        events += renamedChatEvent(24, "🇯🇵 ✅ New 👩🏽‍💻 title")
        refreshWorkspaceChats()
        awaitConfirmedTitle("🇯🇵 ✅ New 👩🏽‍💻 title")
        val list = node(keyDefined(SemanticsProperties.SelectableGroup))
        list.performScrollToNode(hasText("Current status"))
        text("Current status").assertIsSelected()
        list.performScrollToNode(hasText("Remove first emoji"))
        text("Remove first emoji").assertIsDisplayed()
        text("Shipped").assertIsDisplayed().performClick()
        waitOne(hasChatRow() and hasText("✅ New 👩🏽‍💻 title") and rowStatus("🚀"))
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
        val editor = node(hasSetTextAction() and hasContentDescription("Chat title"))

        fun rejectRename(proposed: String) {
            text("Rename").performClick()
            val save = text("Save")
            save.assertIsNotEnabled()
            editor.performTextReplacement("   Personal chat  ")
            save.assertIsNotEnabled()
            editor.replaceAndSelect(proposed, TextRange(2, 6)).assertIsFocused()
            save.performClick()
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
        chooseRowAction("Rename")
        val editor = renameEditor()
        val save = text("Save")
        val saveBounds = save.bounds()
        text("Leading and trailing spaces are removed.").assertDoesNotExist()
        editor.performTextReplacement("")
        val required = str(R.string.chat_rename_required)
        text(required, useUnmergedTree = true).assertIsDisplayed()
        editor.assert(errorState(required))
        save.assertIsNotEnabled()
        assertEquals(saveBounds, save.bounds())
        editor.performTextReplacement("Personal chat")

        fun publishTitle(sequence: Long, title: String, eventId: String? = null) {
            events +=
                if (eventId != null) renamedChatEvent(sequence, title, id = eventId)
                else renamedChatEvent(sequence, title)
            refreshWorkspaceChats()
            awaitConfirmedTitle(title)
        }

        publishTitle(24, "Remote title", HISTORY_LAST_EVENT)
        editor.assertTextContains("Remote title").assertIsFocused()
        save.assertIsNotEnabled()

        editor.replaceAndSelect("Personal chat", TextRange(1, 4))
        save.assertIsEnabled()
        publishTitle(25, "Newer title")
        editor.assertTextContains("Personal chat").assertIsFocused()
        assertEquals(TextRange(1, 4), editor.selectionRange())
        save.assertIsEnabled()

        publishTitle(26, "Personal chat")
        editor.assertTextContains("Personal chat")
        save.assertIsNotEnabled()

        editor.performTextReplacement("  Personal chat  ")
        save.assertIsNotEnabled()
        publishTitle(27, "Final title")
        editor.assertTextContains("  Personal chat  ")
        save.assertIsEnabled()

        editor.performTextReplacement("Final title")
        save.assertIsNotEnabled()
        publishTitle(28, "Settled title")
        editor.assertTextContains("Settled title")
        save.assertIsNotEnabled()
    }

    @Test
    fun lateCanonicalChatTitleKeepsNewEditsOpen() {
        val events = chatApp.fixture.rowEventTail()
        interceptPersonalRename { httpStatusResponse(400) }
        startList()
        chooseRowAction("Rename")
        val editor = renameEditor()
        editor.performTextReplacement("First title")
        text("Save").performClick()
        waitText(SAVE_FAILED)

        editor.replaceAndSelect("New draft", TextRange(0, 3))
        events += renamedChatEvent(24, "First title", id = HISTORY_LAST_EVENT)
        refreshWorkspaceChats()
        awaitConfirmedTitle("First title")

        editor.assertTextContains("New draft").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        text("Save").assertIsEnabled()
    }

    @Test
    fun renamingFromTheConversationShowsTheConfirmedTitleWithoutASnackbar() {
        val events = chatApp.fixture.rowEventTail()
        interceptPersonalRename { request ->
            val body = request.jsonCommandBody()
            events += renamedChatEvent(24, body.str("title"), id = body.str("eventId"))
            httpStatusResponse(204)
        }
        startList()
        chatRow().performClick()
        openChatAction("Rename")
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
        val releaseWrite = CountDownLatch(1)
        interceptPersonalRename { request ->
            submittedId.set(request.commandEventId())
            releaseWrite.await()
            httpStatusResponse(204)
        }
        startList()

        releaseLatches(releaseWrite) {
            val row = chatRow()
            chooseRowAction("Rename")
            val editor = renameEditor()
            editor.performTextReplacement("Submitted title")
            text("Save").performClick()
            waitFor { submittedId.get() != null }
            events += renamedChatEvent(24, "Submitted title", id = checkNotNull(submittedId.get()))
            events += renamedChatEvent(25, "Newer title", id = HISTORY_LAST_EVENT)
            refreshWorkspaceChats()
            awaitConfirmedTitle("Newer title")

            assertMissing(editor, text("Chat title saved"))
            row.assert(hasText("Newer title"))
            chooseRowAction("Rename")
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
        val releaseFirstWrite = CountDownLatch(1)
        val requests = AtomicInteger()
        val reads = AtomicInteger()
        val readEvents = fixture.events
        fixture.events = { request ->
            reads.incrementAndGet()
            readEvents(request)
        }
        interceptPersonalRename { request ->
            val body = request.jsonCommandBody()
            val name = body.str("title")
            val id = body.str("eventId")
            if (requests.incrementAndGet() == 1) {
                check(name == "Design notes")
                firstEvent.set(id)
                releaseFirstWrite.await()
                httpStatusResponse(503)
            } else {
                check(name == "New draft")
                check(id != firstEvent.get())
                events += renamedChatEvent(26, name, id = id)
                httpStatusResponse(204)
            }
        }
        startList()
        chooseRowAction("Rename")
        val editor = renameEditor()
        // The dialog is 360 dp wide at most, with 24 dp around its content.
        editor.assertWidthIsEqualTo(312.dp)
        val bounds = editor.bounds()
        assertTrue(bounds.bottom - bounds.top >= 56.dp)
        val selection = TextRange(3, 9)
        editor.replaceAndSelect("   Design notes  ", selection)
        val save = text("Save")
        val saveBounds = save.bounds()
        val beforeSave = reads.get()
        releaseLatches(releaseFirstWrite) {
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
        events += renamedChatEvent(25, "Remote title", id = HISTORY_LAST_EVENT)
        refreshWorkspaceChats()
        awaitConfirmedTitle("Remote title")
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
        val events = chatApp.fixture.rowEventTail()
        val releaseWrite = CountDownLatch(1)
        val started = CountDownLatch(1)
        interceptPersonalRename { request ->
            val id = request.commandEventId()
            started.countDown()
            releaseWrite.await()
            events += renamedChatEvent(24, "Submitted title", id = id)
            httpStatusResponse(204)
        }
        startList()
        chooseRowAction("Rename")
        val editor = renameEditor()
        val save = text("Save")
        editor.performTextReplacement("Submitted title")
        releaseLatches(releaseWrite) {
            save.performClick()
            waitLatch(started)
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

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h400dp")
    fun chatRenameKeepsTheEditorAndActionsReachableInAShortWindow() {
        startList()
        chooseRowAction("Rename")
        assertDisplayed(renameEditor(), text("Save"), text("Cancel"))
        text("Cancel").performClick()
        renameEditor().assertDoesNotExist()
        chatRow().assertIsDisplayed()
    }
}

internal abstract class ChatListRootTestFixture : MainActivityComposeFixture {
    protected val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }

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
            SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                hasAnyAncestor(hasText(label, substring = true))
        compose.waitUntil(10_000) {
            compose.onAllNodes(link, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        return compose.onNode(link, useUnmergedTree = true)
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
        val failures = mutableListOf<Throwable>()
        for (cleanup in
            listOf<() -> Unit>(
                { compose.activityRule.scenario.close() },
                {
                    compose.waitUntil(10_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        chatJob?.isCompleted != false
                    }
                },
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

    protected fun setResearchExpanded(expanded: Boolean) {
        val project = hasText("Research")
        val before = if (expanded) SemanticsActions.Expand else SemanticsActions.Collapse
        val after = if (expanded) SemanticsActions.Collapse else SemanticsActions.Expand
        tag("chat_list").performScrollToNode(project)
        compose.onNode(project.and(SemanticsMatcher.keyIsDefined(before))).performClick()
        compose.waitUntil(10_000) {
            compose
                .onAllNodes(project.and(SemanticsMatcher.keyIsDefined(after)))
                .fetchSemanticsNodes()
                .isNotEmpty()
        }
    }

    protected fun awaitRowActionSettled(id: String) {
        val menuAvailable =
            hasTestTag("chat_$id").and(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        compose.waitUntil(10_000) {
            compose.onAllNodes(menuAvailable).fetchSemanticsNodes().isNotEmpty()
        }
    }

    protected fun RecordedRequest.jsonCommandBody() =
        Json.parseToJsonElement(body.clone().readUtf8()).jsonObject

    protected fun awaitListAndNames() {
        compose.waitUntil(10_000) {
            val state = currentList() ?: return@waitUntil false
            state.confirmedAt != null &&
                state.projectsPhase != ChatReadPhase.Loading &&
                state.indicatorsPhase != ChatReadPhase.Loading
        }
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
}

private fun stateDesc(value: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value)

private fun errorState(message: String) =
    SemanticsMatcher.expectValue(SemanticsProperties.Error, message)

private fun keyDefined(key: SemanticsPropertyKey<*>) = SemanticsMatcher.keyIsDefined(key)

private fun hasChatRow(id: String = CHAT_PERSONAL) = hasTestTag("chat_$id")

/** A chat row whose status column shows [emoji]: TalkBack reads it first in the row's state. */
private fun rowStatus(emoji: String) =
    SemanticsMatcher("Row status $emoji") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.startsWith(emoji) == true
    }

private fun inTag(tag: String) = hasAnyAncestor(hasTestTag(tag))

private fun hasRowState(state: String) =
    SemanticsMatcher("Row state $state") {
        it.config.getOrNull(SemanticsProperties.StateDescription)?.split(", ")?.contains(state) ==
            true
    }

private fun inListFeedback() = inTag("chat_list_feedback")

private fun inConversationFeedback() = inTag("conversation_feedback")

private fun inSearchResults() = inTag("chat_search_results")

private fun inDialog() = hasAnyAncestor(isDialog())

private fun awaitLatch(latch: CountDownLatch) = check(latch.await(10, TimeUnit.SECONDS))

private fun assertDisplayed(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertIsDisplayed()
}

private fun assertMissing(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertDoesNotExist()
}

private fun assertExists(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
    it.assertExists()
}

private fun assertMinTouchTarget(bounds: DpRect) =
    assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)

private fun idleForSeconds(seconds: Long) =
    shadowOf(Looper.getMainLooper()).idleFor(seconds, TimeUnit.SECONDS)

private fun SemanticsNodeInteraction.requestFocusAndAssert(): SemanticsNodeInteraction =
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

private fun SemanticsNodeInteraction.press(key: Key): SemanticsNodeInteraction = performKeyInput {
    pressKey(key)
}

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

// A full swipe, as on iOS: from beside the end edge past half the row.
private fun SemanticsNodeInteraction.swipeArchive(): SemanticsNodeInteraction = performTouchInput {
    swipe(center.copy(x = width - 8.dp.toPx()), center.copy(x = width * 0.2f))
}

private fun SemanticsNodeInteraction.focusAndPress(key: Key): SemanticsNodeInteraction {
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    return press(key)
}

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.topPx() = fetchSemanticsNode().boundsInRoot.top

private fun SemanticsNodeInteraction.selectionRange(): TextRange =
    fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

private fun RecordedRequest.commandEventId() =
    Json.parseToJsonElement(body.clone().readUtf8()).jsonObject.str("eventId")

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

private fun ChatListRootTestFixture.waitLatch(
    latch: CountDownLatch,
    timeoutMillis: Long = 10_000,
) = waitIdle(timeoutMillis) { latch.count == 0L }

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
    // The menu scrolls where the window is shorter than it.
    text(label).performScrollTo().performClick()
}

internal fun ChatListRootTestFixture.confirmProjectDelete(
    trigger: SemanticsNodeInteraction = text("Research"),
    viaSecondaryClick: Boolean = false,
) {
    if (viaSecondaryClick) trigger.performMouseInput { click(button = MouseButton.Secondary) }
    else trigger.longPress()
    text("Delete project").performClick()
    text("Delete project?").assertIsDisplayed()
    text("Delete project").performClick()
}

internal fun ChatListRootTestFixture.awaitConfirmedTitle(
    title: String,
    id: String = CHAT_PERSONAL,
) = waitFor {
    currentList()?.confirmedThreads?.any { it.id == id && it.title == title } == true
}

internal fun ChatListRootTestFixture.awaitHistoryPhase(phase: HistoryPhase) {
    val history = readySession().chats.history
    waitFor { compose.runOnIdle { history.uiState.value.phase == phase } }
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

internal fun ChatListRootTestFixture.openWorkspaceSearch(
    type: String? = null,
    query: String? = null,
) {
    desc("Search").performClick()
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
) =
    compose.waitUntil(timeoutMillis) {
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
    }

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

internal fun ChatListApiFixture.holdProjectDelete(
    code: Int,
    retryAfter: String? = null,
    onHit: (RecordedRequest) -> Unit = {},
): Pair<CountDownLatch, CountDownLatch> {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    interceptCommandPath("/api/projects/$CHAT_PROJECT", method = "DELETE") { request ->
        onHit(request)
        started.countDown()
        release.await()
        httpStatusResponse(code, retryAfter)
    }
    return started to release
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

private fun renamedChatEvent(
    seq: Long,
    title: String,
    id: String = "000000${seq.toString().padStart(2, '0')}-0000-4000-8000-000000000000",
) =
    seq to
        chatEventWire(id = id, seq = seq, thread = CHAT_PERSONAL, kind = "renamed", title = title)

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
    extra: MutableList<Pair<Long, String>>.(RecordedRequest) -> MockResponse? = { null },
): MutableList<Pair<Long, String>> {
    val events = rowEventTail()
    val nextSeq = AtomicLong(24)
    commandResponse = { request ->
        when (request.requestUrl?.encodedPath) {
            "/api/chat-threads/$threadId/archive" -> {
                val seq = nextSeq.getAndIncrement()
                events += seq to request.rowEvent(seq, threadId, "archived")
                httpStatusResponse(204)
            }
            "/api/chat-threads/$threadId/unarchive" -> {
                val seq = nextSeq.getAndIncrement()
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
    threadId: String = CHAT_PERSONAL,
): String {
    val agent = agentName?.let { """"agentName":"$it",""" }.orEmpty()
    val rangeJson = ranges.joinToString(",") { (s, e) -> """{"start":$s,"end":$e}""" }
    return """{"chatThreadId":"$threadId",$agent"matchedMessage":{"chatThreadId":"$threadId","role":"$role","content":${JsonPrimitive(content)},"createdAt":"$CHAT_DATE","seqId":$seqId,"runId":"$HISTORY_RUN"},"matchedRanges":[$rangeJson]}"""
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
        val newChat = node(hasText("New Message") and hasClickAction())
        val composer = tag("chat_input_card", useUnmergedTree = true)
        val editor = hasTestTag("message_input") and hasSetTextAction()
        fun assertAligned(singleLine: Boolean = true) {
            waitOne(editor)
            val action = newChat.assertIsDisplayed().bounds()
            val card = composer.assertIsDisplayed().bounds()
            // The bar's New Message capsule and the single-line composer share the 48 dp target.
            assertEquals(48.dp, action.bottom - action.top)
            if (singleLine) assertEquals(action.top, card.top)
            assertEquals(action.bottom, card.bottom)
        }
        assertAligned()

        chatRow().performClick().assertIsSelected()
        assertAligned()
        // Typing opens the composer upward by design; it stays on the bar's bottom edge.
        node(editor).performTextInput("Draft")
        assertAligned(singleLine = false)
    }

    @Test
    fun openedChatsDraftReadUpdatesTheMarkerAfterAnOlderIndex() {
        val webDraft = "Draft saved on Web"
        val app = startList()
        waitFor { currentList()?.draftThreadIds?.isEmpty() == true }

        val row = chatRow()
        row.assert(!hasRowState("Has draft"))
        app.fixture.setThreadDraft(CHAT_PERSONAL, webDraft)
        row.performClick().assertIsSelected()
        waitOne(hasTestTag("message_input") and hasSetTextAction() and hasText(webDraft))
        // The working chat keeps its spinner in the trailing column; the row names the draft.
        waitOne(hasTestTag("chat_$CHAT_PERSONAL") and hasRowState("Has draft"))
    }

    @Test
    // Row geometry needs real font metrics.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun draftMarkerAppearsBesideTheTitleAndKeepsTheActivityState() {
        val app = chatApp
        app.fixture.setThreadDraft(CHAT_PERSONAL, "Existing draft")
        val releaseIndex = CountDownLatch(1)
        app.fixture.draftIndex = {
            releaseIndex.await()
            jsonResponse("""{"draftThreadIds":["$CHAT_PERSONAL"]}""")
        }
        val inRow = inTag("chat_$CHAT_PERSONAL")
        val row = chatRow()
        val title = node(hasText("Personal chat") and inRow, useUnmergedTree = true)
        val glyph = node(hasTestTag("chat_draft_icon") and inRow, useUnmergedTree = true)
        releaseLatches(releaseIndex) {
            startList()
            glyph.assertDoesNotExist()
            val before = title.bounds()
            val rowBounds = row.bounds()
            // The iOS sidebar row: 48 dp tall, the title past the 12 dp inset, the 22 dp status
            // column and its 10 dp gap.
            assertEquals(44.dp, before.left - rowBounds.left)
            assertEquals(48.dp, rowBounds.bottom - rowBounds.top)
            val activity =
                row.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)

            releaseIndex.countDown()
            waitFor { currentList()?.draftThreadIds == setOf(CHAT_PERSONAL) }
            row.performClick().assertIsSelected()
            // As on iOS the trailing column draws one mark: this working chat keeps its spinner
            // over the draft's pencil, and the row announces both. The title does not move.
            assertEquals("Active", activity)
            glyph.assertDoesNotExist()
            assertEquals(before.left, title.bounds().left)
            assertEquals(rowBounds, row.bounds())
            assertEquals(
                listOfNotNull(activity, "Has draft").joinToString(),
                row.fetchSemanticsNode().config[SemanticsProperties.StateDescription],
            )

            val editor = messageInput()
            waitOne(hasTestTag("message_input") and hasSetTextAction())
            editor.performTextInput("A local draft")
            editor.performTextReplacement("")
            glyph.assertDoesNotExist()
            assertEquals(before.left, title.bounds().left)
            assertEquals(
                activity,
                row.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription),
            )
            editor.performTextInput("A local draft")
            row.assert(hasRowState("Has draft"))
            glyph.assertDoesNotExist()
        }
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
            text("0 selected").assertDoesNotExist()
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
        val started = CountDownLatch(1)
        val resolve = CountDownLatch(1)
        val events =
            chatApp.fixture.rowEventTail {
                started.countDown()
                resolve.await()
            }
        events +=
            24L to
                chatEventWire(
                    id = "aac21e05-9fce-4846-b127-bdcc18000002",
                    seq = 24,
                    thread = destination,
                    title = "Notification destination",
                )
        releaseLatches(resolve) {
            tapNotification(destination)
            waitFor(5_000) { started.count == 0L }
            assertEquals(destination, chatApp.notificationTaps.pending.value?.threadId)

            openReplyShare()
            resolve.countDown()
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
        text("0 selected").assertDoesNotExist()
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

        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            text(reply).performFirstLinkClick()
            val feedback =
                hasText(str(UiR.string.mail_app_unavailable)) and inConversationFeedback()
            waitOne(feedback)
            node(feedback).assertIsDisplayed()
        } finally {
            android.checkActivities(false)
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
        val card = tag("conversation_handoff")
        val cardHeight = card.bounds().height
        card.performClick()
        val button = hasText(label) and hasClickAction() and hasAnyAncestor(isDialog())
        waitOne(button)
        val feedback = hasText(str(UiR.string.browser_unavailable)) and inConversationFeedback()

        val android = shadowOf(app)
        android.checkActivities(true)
        try {
            node(button).performClick()
            waitOne(feedback)
            node(feedback).assertIsDisplayed()
            assertEquals(cardHeight, card.bounds().height)
        } finally {
            android.checkActivities(false)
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
        openChatAction("Share chat")
        waitAnyText("0 selected")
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
        val anchor = hasTestTag("conversation_find_hit")
        waitOne(anchor, 5_000)
        node(anchor).assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListSyncAndRecoveryRootTest : ChatListRootTestFixture() {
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
        block: (ChatListApiFixture, (CountDownLatch, CountDownLatch?) -> Unit) -> Unit,
    ) {
        val fixture = chatApp.fixture
        val rowsResponse = fixture.historyRows
        val snapshotResponse = fixture.historySnapshot
        val markReadResponse = fixture.historyMarkRead
        val activeGates = mutableListOf<CountDownLatch>()
        try {
            setup(fixture)
            startList()
            if (warm) waitFor { chatsModel().warming.state.value.phase == ChatReadPhase.Ready }
            block(fixture) { gate, requested ->
                activeGates += gate
                fixture.historySnapshot = {
                    requested?.countDown()
                    gate.await()
                    snapshotResponse()
                }
                fixture.historyRows = { request ->
                    requested?.countDown()
                    gate.await()
                    rowsResponse(request)
                }
            }
        } finally {
            activeGates.forEach(CountDownLatch::countDown)
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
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
        val syncRequested = CountDownLatch(1)
        val syncGate = CountDownLatch(1)
        val unread = AtomicBoolean(true)
        withCachedFixture(setup = { it.configureUnreadReceipt(unread) }) { fixture, gateHistory ->
            gateHistory(syncGate, syncRequested)
            openFilter("Unread")
            setResearchExpanded(true)
            val row = chatRow(CHAT_IN_PROJECT)
            row.performClick()

            waitText("Native history", substring = true, timeoutMillis = 5_000)
            waitIdle(5_000) { syncRequested.count == 0L && fixture.readRequests.get() == 1 }
            assertNull(chatsModel().history.uiState.value.confirmation)

            clickBack()
            text("No unread chats").assertIsDisplayed()
            row.assertDoesNotExist()

            syncGate.countDown()
            awaitHistoryPhase(HistoryPhase.Ready)
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun twoPaneWarmedUnreadChatClearsDotAndProjectCountBeforeHistorySyncAndReceiptFinish() {
        val syncGate = CountDownLatch(1)
        val receiptRequested = CountDownLatch(1)
        val receiptGate = CountDownLatch(1)
        val unread = AtomicBoolean(true)
        releaseLatches(receiptGate) {
            withCachedFixture(
                setup = { fixture ->
                    fixture.configureUnreadReceipt(unread) {
                        receiptRequested.countDown()
                        receiptGate.await()
                    }
                },
            ) { fixture, gateHistory ->
                gateHistory(syncGate, null)
                val unreadCount = stateDesc("Unread 1")
                val project = node(hasText("Research") and inTag("chat_list")).assert(unreadCount)
                setResearchExpanded(true)
                val projectChat = chatRow(CHAT_IN_PROJECT)
                projectChat.assert(unreadRow).performClick()

                waitText("Native history", substring = true, timeoutMillis = 5_000)
                waitIdle(5_000) {
                    receiptRequested.count == 0L &&
                        !chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT)
                }
                assertNull(chatsModel().history.uiState.value.confirmation)
                projectChat.assertIsDisplayed().assert(!unreadRow)
                setResearchExpanded(false)
                project.assert(!unreadCount)

                receiptGate.countDown()
                syncGate.countDown()
                waitIdle {
                    chatsModel().history.uiState.value.phase == HistoryPhase.Ready &&
                        chatsModel().uiState.value.indicators?.unreadAt?.isEmpty() == true
                }
                compose.waitForIdle()
                assertEquals(1, fixture.readRequests.get())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w900dp-h800dp")
    fun staleCachedTranscriptPreservesUnreadUntilNewerReplyArrives() {
        val newer = "2026-11-13T00:00:01.000Z"
        val newerRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val syncGate = CountDownLatch(1)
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
            gateHistory(syncGate, null)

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

            syncGate.countDown()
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
        val syncGate = CountDownLatch(1)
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
            waitOne(hasTestTag("chat_list"), 5_000)

            unread.set(true)
            compose.runOnIdle { chatsModel().refreshIndicators() }
            waitIdle(5_000) { chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT) }

            gateHistory(syncGate, null)
            chatRow(CHAT_IN_PROJECT).performClick()
            val newReply = hasContentDescription(str(R.string.conversation_new_reply))
            waitOne(newReply)
            compose.waitForIdle()
            assertEquals(1, fixture.readRequests.get())
            assertTrue(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))

            // Jumping to the latest cached reply marks read immediately while sync is still gated.
            node(newReply).performClick()
            awaitReadRequests(fixture, 2)
            assertFalse(chatsModel().uiState.value.isUnread(CHAT_IN_PROJECT))
            assertNull(chatsModel().history.uiState.value.confirmation)

            syncGate.countDown()
            awaitHistoryPhase(HistoryPhase.Ready)
            compose.waitForIdle()
            assertEquals(2, fixture.readRequests.get())
        }
    }

    @Test
    fun showAllKeepsKeyboardFocusWhenUnreadResultsChange() = withKeyboardMode { app ->
        val unread = AtomicBoolean(true)
        app.fixture.indicators = {
            unreadIndicatorsResponse(CHAT_PERSONAL.takeIf { unread.get() })
        }
        startList()
        openFilter("Unread")
        text("Personal chat").assertIsDisplayed()

        val back = text("Show all chats").requestFocusAndAssert()
        val before = back.bounds()
        unread.set(false)
        refreshWorkspaceChats()
        waitText("No unread chats", timeoutMillis = 5_000)
        back.assertIsDisplayed().assertIsFocused()
        // The way back ends the list, so it moves up under the line that replaces the chats.
        assertEquals(text("No unread chats").bounds().bottom, back.bounds().top)
        assertEquals(before.left, back.bounds().left)

        unread.set(true)
        refreshWorkspaceChats()
        waitText("Personal chat", timeoutMillis = 5_000)
        back.assertIsFocused()
        assertEquals(before, back.bounds())
        back.press(Key.Enter)
        tag("chat_list").assertIsFocused()
        back.assertDoesNotExist()
    }

    @Test
    fun emptyInboxWaitsForProjectsAndRecoversFromTheirFirstFailure() {
        val finishProjects = CountDownLatch(1)
        val fixture = chatApp.fixture
        fixture.events = { jsonResponse("""{"events":[],"hasMore":false}""") }
        fixture.projects = {
            awaitLatch(finishProjects)
            httpStatusResponse(400)
        }
        val loading = hasText(str(R.string.chat_loading))
        val inboxEmpty = text(R.string.chat_empty)
        // As in the iOS sidebar, an empty list and a failed first read are quiet lines.
        val failure = hasTestTag("chat_list_first_read_status")
        val illustration = tag("content-empty-illustration")

        releaseLatches(finishProjects) {
            chatApp.responseGate.countDown()
            waitFor { currentList()?.confirmedAt != null }
            waitOne(loading, 5_000)
            assertMissing(inboxEmpty, illustration)
            openFilter("Archived")
            assertDisplayed(text("No archived chats"))
            illustration.assertDoesNotExist()
            text("Show all chats").performClick()

            finishProjects.countDown()
            waitOne(failure, 5_000)
            assertDisplayed(node(failure), text(R.string.chat_new_message))
            assertMissing(
                node(loading),
                inboxEmpty,
                text(R.string.chat_metadata_unavailable),
            )

            fixture.projects = { projectsSnapshotJson() }
            refreshWorkspaceChats()
            waitText(str(R.string.chat_empty), timeoutMillis = 5_000)
            assertDisplayed(inboxEmpty)
            illustration.assertDoesNotExist()
            node(failure).assertDoesNotExist()
        }
    }

    @Test
    fun aTerminalIndicatorFailureNotifiesWhenTheFirstListArrives() {
        val finishList = CountDownLatch(1)
        val fixture = chatApp.fixture
        val listEvents = fixture.events
        fixture.events = { request ->
            awaitLatch(finishList)
            listEvents(request)
        }
        fixture.indicators = { httpStatusResponse(400) }
        val snackbar = hasText(str(R.string.chat_refresh_failed)) and inListFeedback()

        releaseLatches(finishList) {
            chatApp.responseGate.countDown()
            waitFor { currentList()?.indicatorsPhase == ChatReadPhase.Failed }
            assertNull(currentList()?.confirmedAt)
            text(R.string.chat_refresh_failed).assertDoesNotExist()

            finishList.countDown()
            awaitListAndNames()
            text("Personal chat").assertIsDisplayed()
            waitOne(snackbar, 5_000)
            node(snackbar).assertIsDisplayed()
        }
    }

    @Test
    fun aLateProjectFailureDoesNotNotifyAfterReturningToTheList() {
        val fixture = startList().fixture
        val started = CountDownLatch(1)
        val finishProject = CountDownLatch(1)
        fixture.projectEvents = {
            started.countDown()
            awaitLatch(finishProject)
            httpStatusResponse(400)
        }
        val snackbar = hasText(str(R.string.chat_metadata_unavailable)) and inListFeedback()

        releaseLatches(finishProject) {
            refreshWorkspaceChats()
            waitLatch(started)
            openPersonalChat()
            tag("conversation").assertIsDisplayed()
            tag("chat_list").assertDoesNotExist()
            clickBack()
            text("Personal chat").assertIsDisplayed()

            finishProject.countDown()
            waitFor { currentList()?.projectsPhase == ChatReadPhase.Failed }
            text(R.string.chat_metadata_unavailable).assertDoesNotExist()

            refreshWorkspaceChats()
            waitOne(snackbar, 5_000)
            node(snackbar).assertIsDisplayed()
        }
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
            animationScale.floatValue = 0f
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
                    compose.mainClock.advanceTimeByFrame()
                    compose
                        .onAllNodesWithText("Time limit reached")
                        .fetchSemanticsNodes()
                        .isNotEmpty()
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
internal class ChatListRootTest : ChatListRootTestFixture() {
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
    // Row geometry needs real font metrics.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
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
            // A 48 dp sidebar row, as on iOS.
            assertEquals(48f, (header.bottom - header.top).value, 1f)

            running.set(true)
            (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(indicators = true))
            waitOne(hasText(name) and stateDesc("Active 1"))
            project.assertIsFocused()
            assertEquals(before, title.bounds())
            assertEquals(header, project.bounds())
        }

    @Test
    // Row geometry needs real font metrics.
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun projectToggleReflowsFollowingRowsWhileKeepingItsKeyboardFocus() = withKeyboardMode {
        startList()
        val expansion = readySession().projectExpansion
        waitFor { expansion.state.value.expandedIds != null }
        val heading = hasText("Research")
        val project = node(heading).requestFocusAndAssert()
        val followingChat = chatRow()
        val header = project.bounds()
        val collapsedTop = followingChat.bounds().top
        // As on iOS, a hairline 8 dp above and below closes the projects before the inbox chats.
        val divider = ProjectsDividerHeight
        assertEquals(divider.value, (collapsedTop - header.bottom).value, 0.5f)
        withManualClock {
            fun toggle(key: Key, newAction: SemanticsPropertyKey<*>) {
                project.press(key)
                val updated = heading and keyDefined(newAction)
                waitFor {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodes(updated).fetchSemanticsNodes().isNotEmpty()
                }
                advance(64)
                project.assertIsFocused()
                assertEquals(header, project.bounds())
            }

            toggle(Key.Enter, SemanticsActions.Collapse)
            val openingTop = followingChat.bounds().top
            // The disclosure is a spring: past its visible motion it still has to come to rest.
            advance(1_000)
            val expandedTop = followingChat.bounds().top
            assertTrue(
                "Opening row is in motion: $collapsedTop, $openingTop, $expandedTop",
                openingTop > collapsedTop && openingTop < expandedTop,
            )

            // A project's chats sit under its name, past the folder's 22 dp status column and
            // its 10 dp gap.
            val child = chatRow(CHAT_IN_PROJECT).bounds()
            assertEquals(header.bottom, child.top)
            assertEquals(divider.value, (expandedTop - child.bottom).value, 0.5f)
            assertEquals(32f, (child.left - header.left).value, 1f)
            assertEquals(48f, (child.bottom - child.top).value, 1f)

            toggle(Key.Spacebar, SemanticsActions.Expand)
            val closingTop = followingChat.bounds().top
            assertTrue(
                "Closing row is in motion: $collapsedTop, $closingTop, $expandedTop",
                closingTop > collapsedTop && closingTop < expandedTop,
            )
            advance(1_000)
            assertEquals(collapsedTop, followingChat.bounds().top)
            chatRow(CHAT_IN_PROJECT).assertDoesNotExist()

            compose.runOnIdle { animationScale.floatValue = 0f }
            toggle(Key.Enter, SemanticsActions.Collapse)
            assertEquals(expandedTop, followingChat.bounds().top)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceSearchPillOpensUnifiedHubCategoriesOnNarrowScreen() {
        startList()
        val search = desc("Search")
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
    fun heldHistoryWarmingFailureKeepsFirstDisplayAndSelectedConversationUsable() {
        val app = chatApp
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        app.fixture.historyCatchUp = {
            entered.countDown()
            release.await()
            httpStatusResponse(503)
        }
        releaseLatches(release) {
            startList()
            waitLatch(entered)
            desc("Chats").assertExists()
            assertEquals(0, app.fixture.readRequests.get())
            val chats = readySession().chats
            scrollListTo(hasText("Personal chat"))
            openPersonalChat()
            awaitHistoryPhase(HistoryPhase.Ready)
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            text("Native history", substring = true).assertExists()
            compose.openChatListSettings()
            text("Appearance").assertExists()
            release.countDown()
            waitIdle { chats.warming.state.value.phase == ChatReadPhase.Failed }
            text("Appearance").assertExists()
            clickBack()
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            text("Native history", substring = true).assertExists()
        }
    }

    @Test
    fun compactBackShowsTheOptimisticFilterAndFailureRestoresTheRow() {
        val app = chatApp
        val failed = CountDownLatch(1)
        app.fixture.historyMarkRead = {
            failed.await()
            httpStatusResponse(503)
        }
        startList()
        releaseLatches(failed) {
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

            failed.countDown()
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
        val historyRequested = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val refreshGate = CountDownLatch(1)
        val receiptGate = CountDownLatch(1)
        val pendingRead = AtomicBoolean(true)
        val indicatorReads = AtomicInteger()
        fixture.indicators = {
            indicatorReads.incrementAndGet()
            unreadIndicatorsResponse(CHAT_IN_PROJECT.takeIf { pendingRead.get() })
        }
        val markReadResponse = fixture.historyMarkRead
        fixture.historyMarkRead = {
            receiptGate.await()
            pendingRead.set(false)
            markReadResponse()
        }
        val snapshotResponse = fixture.historySnapshot
        val rowsResponse = fixture.historyRows
        val catchUpResponse = fixture.historyCatchUp
        fun awaitHistoryResponse() {
            historyRequested.countDown()
            gate.await()
        }
        fixture.historySnapshot = {
            awaitHistoryResponse()
            snapshotResponse()
        }
        fixture.historyRows = { request ->
            awaitHistoryResponse()
            rowsResponse(request)
        }
        fixture.historyCatchUp = { request ->
            awaitHistoryResponse()
            catchUpResponse(request)
        }
        try {
            releaseLatches(gate, refreshGate, receiptGate) {
                startList()
                val unreadCount = stateDesc("Unread 1")
                val project = node(hasText("Research") and inTag("chat_list")).assert(unreadCount)
                setResearchExpanded(true)
                scrollListTo(hasText("Project chat"))
                text("Project chat").performClick()
                waitLatch(historyRequested)
                tag("conversation").assertExists()
                val loadingLabel = str(R.string.history_loading)
                advance(160)
                waitOne(hasContentDescription(loadingLabel), 5_000)
                compose.openChatListSettings()
                text("Appearance").assertExists()
                gate.countDown()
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
                receiptGate.countDown()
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
                val refreshRequested = CountDownLatch(1)
                fixture.historyRows = { request ->
                    refreshRequested.countDown()
                    refreshGate.await()
                    rowsResponse(request)
                }
                compose.runOnIdle { model.refresh() }
                waitLatch(refreshRequested)
                advance(300)
                desc(loadingLabel).assertDoesNotExist()
                assertEquals(messageBounds, message.bounds())
                assertEquals(inputBounds, input.bounds())
                refreshGate.countDown()
                awaitHistorySettledReady()
                assertEquals(messageBounds, message.bounds())
                assertEquals(inputBounds, input.bounds())
                assertExists(tag("conversation"), tag("chat_list"))
            }
        } finally {
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyCatchUp = catchUpResponse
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
        node(hasText("Project information is temporarily unavailable.") and inListFeedback())
            .assertIsDisplayed()
        scrollListTo(hasText("Personal chat"))
        text("Personal chat").assertExists()
        compose.openChatListSettings()
        text("Appearance").assertExists()
    }

    @Test
    fun lateProjectHeadersPreserveTheVisibleChatAndItsOffset() {
        val app = chatApp
        val projectRequested = CountDownLatch(1)
        val projectGate = CountDownLatch(1)
        val projectResponse = app.fixture.projects
        app.fixture.projects = {
            projectRequested.countDown()
            projectGate.await()
            projectResponse()
        }
        val rows =
            numberedChatEvents(1..190, "Startup chat") {
                if (it <= 160) ",\"projectId\":\"$CHAT_PROJECT\"" else ""
            }
        // The anchor sits below a pin and its separator both before and after Project metadata.
        val pin =
            chatEventWire(
                seq = 191,
                thread = "62000000-0000-4000-8000-000000000190",
                kind = "pinned",
                extra = ",\"pinOrder\":\"a0\"",
            )
        app.fixture.setInitialEvents("$rows,$pin")
        releaseLatches(projectGate) {
            app.responseGate.countDown()
            waitFor {
                projectRequested.count == 0L && currentList()?.source == ChatListSource.Network
            }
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
            projectGate.countDown()
            awaitListAndNames()
            assertEquals(anchorBounds, anchor.bounds())

            list.performScrollToIndex(0)
            text("Research").assertIsDisplayed()
            projectChat.assertDoesNotExist()
            setResearchExpanded(true)
            projectChat.assertIsDisplayed()
            assertEquals(projectInset, projectChat.fetchSemanticsNode().boundsInRoot.left)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun expiredSignedStorageKeepsTheWorkspaceOpenAndRetriesWithAFreshDescriptor() {
        val app = chatApp
        val descriptors = AtomicInteger()
        val archives = AtomicInteger()
        val finishArchive = CountDownLatch(1)
        app.fixture.snapshot = {
            val url = app.fixture.server.url("/archive?attempt=${descriptors.incrementAndGet()}")
            jsonResponse(
                """{"url":"$url","expiresInSeconds":60,"latestEventId":null,"latestSeqId":null}""",
            )
        }
        app.fixture.archive = {
            if (archives.incrementAndGet() == 1) httpStatusResponse(403)
            else {
                finishArchive.await()
                jsonResponse("""{"chatThreads":[]}""")
            }
        }
        releaseLatches(finishArchive) {
            openWorkspaceSearch()
            app.responseGate.countDown()
            waitFor { currentList()?.listReadFailure == ChatListReadFailure.Retrying }
            advance(280)
            text(R.string.chat_loading).assertIsDisplayed()
            text(UiR.string.chat_list_first_load_failed).assertDoesNotExist()
            tag("chat_search").assertExists()
            idleForSeconds(3)
            waitFor { archives.get() >= 2 }
        }
        waitAnyText("Project chat")
        assertTrue(descriptors.get() >= 2)
        clickBack()
        compose.openChatListSettings()
        text("Appearance").assertExists()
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
        val sync = hasText(str(R.string.chat_sync_failed))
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
            assertEquals(760.dp, timelineBounds.right - timelineBounds.left)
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
        waitOne(hasText("Loading chats…"), 5_000)
        text("Loading chats…").assertExists()
        desc("Switch workspace", substring = true).performClick()
        text("Workspace B").assertExists()
        node(hasText("Workspace A") and isSelectable()).assertIsSelected().performClick()
        compose.openChatListSettings()
        text("Appearance").assertExists()
        chatApp.responseGate.countDown()
        clickBack()
        awaitListAndNames()
        val unread = stateDesc("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        fun assertProjectWeight(expected: FontWeight) {
            assertEquals(
                expected,
                text("Research", useUnmergedTree = true)
                    .textLayoutResult()
                    .layoutInput
                    .style
                    .fontWeight,
            )
        }
        // As on iOS, a project's name stays regular: the folded folder's badge and the row's
        // state carry its unread chats.
        scrollListTo(hasText("Research"))
        text("Research").assert(projectUnreadCount)
        tag("project_unread_badge", useUnmergedTree = true).assertIsDisplayed()
        assertProjectWeight(FontWeight.Normal)
        text("Project chat").assertDoesNotExist()
        setResearchExpanded(true)
        tag("project_unread_badge", useUnmergedTree = true).assertDoesNotExist()
        assertProjectWeight(FontWeight.Normal)
        scrollListTo(hasText("Project chat"))
        waitAny(hasText("Project chat") and unread)
        text("Project chat").assert(unread)
        setResearchExpanded(false)
        text("Research").assert(projectUnreadCount)
        tag("project_unread_badge", useUnmergedTree = true).assertIsDisplayed()
        assertProjectWeight(FontWeight.Normal)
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
        val notice = str(R.string.chat_sync_failed)
        val normalEvents = app.fixture.events

        app.fixture.events = { httpStatusResponse(503) }
        refreshWorkspaceChats()

        waitFor { currentList()?.listPhase == ChatReadPhase.Failed }
        desc("Filter").assert(stateDesc("Archived"))
        empty.assertExists()
        text(notice).assertDoesNotExist()

        app.fixture.events = { httpStatusResponse(400) }
        idleForSeconds(3)
        waitText(notice)
        assertEquals(emptyBounds, empty.bounds())
        tag("chat_list_first_read_status").assertDoesNotExist()

        app.fixture.events = normalEvents
        text(R.string.recovery_retry).performClick()
        waitGone(hasText(notice))
        assertEquals(emptyBounds, empty.bounds())

        app.fixture.events = { httpStatusResponse(400) }
        refreshWorkspaceChats()
        waitText(notice)
        text("Show all chats").performClick()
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
        desc("Filter").assert(stateDesc("Archived"))
        text("No archived chats").assertIsDisplayed()
        text("Show all chats").focusAndPress(Key.Enter)
        list.assertIsFocused()
        row.assertIsDisplayed()
        assertEquals(top, row.topPx())
    }

    private fun awaitThirdIndicatorFailure(attempts: AtomicInteger) {
        val mainLooper = shadowOf(Looper.getMainLooper())
        waitFor {
            mainLooper.idleFor(3, TimeUnit.SECONDS)
            attempts.get() >= 3
        }
    }

    @Test
    fun initialUnreadKeepsItsLoadingRowThroughTemporaryFailuresAndRecoversAutomatically() {
        val app = chatApp
        val attempts = AtomicInteger()
        val firstRead = CountDownLatch(1)
        val indicators = app.fixture.indicators
        app.fixture.indicators = {
            val attempt = attempts.incrementAndGet()
            if (attempt == 1) firstRead.await()
            if (attempt <= 3) httpStatusResponse(503) else indicators()
        }
        val filter = desc("Filter")
        releaseLatches(firstRead) {
            app.responseGate.countDown()
            waitFor { currentList()?.confirmedAt != null }
            text("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = str(R.string.chat_loading)
            waitOne(hasText(loading))
            val skeleton = text(loading)
            val loadingBounds = skeleton.bounds()
            val toolbarBounds = filter.bounds()

            firstRead.countDown()
            awaitThirdIndicatorFailure(attempts)
            assertEquals(3, attempts.get())
            assertEquals(loadingBounds, skeleton.bounds())
            assertMissing(tag("chat_list_first_read_status"), text("No unread chats"))
            assertEquals(toolbarBounds, filter.bounds())

            idleForSeconds(6)
            awaitListAndNames()
            assertEquals(4, attempts.get())
            skeleton.assertDoesNotExist()
            setResearchExpanded(true)
            text("Project chat").assertIsDisplayed()
        }
    }

    @Test
    fun indicatorRetriesStayQuietAndTerminalFailureKeepsTheConfirmedFilter() {
        val app = startList()
        val attempts = AtomicInteger()
        app.fixture.indicators = {
            attempts.incrementAndGet()
            httpStatusResponse(503)
        }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(indicators = true))
        awaitThirdIndicatorFailure(attempts)

        val refreshFailure = text(R.string.chat_refresh_failed)
        text("Personal chat").assertIsDisplayed()
        refreshFailure.assertDoesNotExist()

        openFilter("Archived")
        val empty = text("No archived chats").assertIsDisplayed()
        val before = empty.bounds()
        refreshFailure.assertDoesNotExist()

        app.fixture.indicators = { httpStatusResponse(400) }
        idleForSeconds(6)
        val message = str(R.string.chat_refresh_failed)
        waitText(message)
        assertEquals(before, empty.bounds())
        val feedback = tag("chat_list_feedback").bounds()
        assertTrue(refreshFailure.bounds().top > empty.bounds().bottom)
        assertTrue(feedback.top > empty.bounds().bottom)
        text("Show all chats").performClick()
        waitGone(hasText(message))
        text("Personal chat").assertIsDisplayed()
    }

    @Test
    fun definitiveInitialUnreadFailureReplacesTheLoadingRowAndOffersRetry() {
        val app = chatApp
        val firstRead = CountDownLatch(1)
        app.fixture.indicators = {
            firstRead.await()
            httpStatusResponse(400)
        }
        val loadFailure = "Your chats could not be loaded. Try updating again."
        val filter = desc("Filter")
        releaseLatches(firstRead) {
            app.responseGate.countDown()
            waitFor { currentList()?.confirmedAt != null }
            text("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = str(R.string.chat_loading)
            waitOne(hasText(loading))
            text(loadFailure).assertDoesNotExist()
            val toolbarBounds = filter.bounds()
            val forYou = tag("for_you_entry").bounds()

            firstRead.countDown()
            awaitListAndNames()
            // As the iOS sidebar states a failed first read: one quiet line where the rows would
            // start, with Retry on it and no illustration.
            text(loadFailure).assertIsDisplayed()
            tag("content-read-failure-illustration").assertDoesNotExist()
            assertMissing(
                text(loading),
                text("No unread chats"),
                text(R.string.chat_refresh_failed),
            )
            val status = tag("chat_list_first_read_status")
            assertTrue(status.bounds().top >= forYou.bottom)
            assertEquals(
                LiveRegionMode.Polite,
                status.fetchSemanticsNode().config[SemanticsProperties.LiveRegion],
            )
            assertEquals(
                15.sp,
                text(loadFailure, useUnmergedTree = true)
                    .textLayoutResult()
                    .layoutInput
                    .style
                    .fontSize,
            )
            assertEquals(toolbarBounds, filter.bounds())

            app.fixture.indicators = { jsonResponse("""{"threads":{},"unreadAt":{}}""") }
            text("Retry").performClick()
            waitText("No unread chats")
            status.assertDoesNotExist()
        }
    }

    @Test
    fun aProjectRefreshFailureOverlaysTheListWithoutMovingItsScrollAnchor() {
        val app = chatApp
        app.fixture.setInitialEvents(numberedChatEvents(1..22, "Inbox row", "67000000", "68000000"))
        startList()
        scrollListTo(hasText("Inbox row 12"))
        val row = text("Inbox row 12")
        val before = row.bounds()
        val healthyProjects = app.fixture.projectEvents
        app.fixture.projectEvents = { httpStatusResponse(400) }
        refreshWorkspaceChats()
        val message = "Project information is temporarily unavailable."
        waitText(message)
        assertDisplayed(text(message), tag("chat_list_feedback"))
        assertEquals(before, row.bounds())

        app.fixture.projectEvents = healthyProjects
        refreshWorkspaceChats()
        waitGone(hasText(message))
        assertEquals(before, row.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun aShortPaneScrollsNewChatWithTheRows() {
        chatApp.fixture.setInitialEvents(numberedChatEvents(1..14, "Short pane chat"))
        startList()
        text("New Message").assertIsDisplayed()
        scrollListTo(hasText("Short pane chat 1"))
        text("Short pane chat 1").assertIsDisplayed()
        text("New Message").assertDoesNotExist()
        tag("chat_list").performScrollToIndex(0)
        text("New Message").assertIsDisplayed()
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
        openChatAction("Archive chat")
        val feedback = inConversationFeedback()
        val undo = hasText("Undo") and feedback
        waitOne(undo and isEnabled())

        text("Unavailable conversation", substring = true).performFirstLinkClick()
        val unavailable = hasText(LINK_UNAVAILABLE) and feedback
        waitOne(unavailable)
        node(unavailable).assertIsDisplayed()
        node(undo).assertDoesNotExist()
        withKeyboardMode(recreate = false) {
            val timeline = tag("conversation")
            timeline.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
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
            val destinationRequested = CountDownLatch(1)
            val destinationResponse = CountDownLatch(1)
            app.fixture.interceptThreadHistory(CHAT_IN_PROJECT) { request, next ->
                destinationRequested.countDown()
                destinationResponse.await()
                next(request)
            }
            releaseLatches(destinationResponse) {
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
                assertNull(linkStyle.textDecoration)
                val editor = messageInput()
                editor.performTextInput("Source draft")
                val sourceBounds = source.bounds()
                link.focusAndPress(Key.Enter)
                val destination = hasText("Project chat") and !inTag("chat_list")
                waitOne(destination)
                waitLatch(destinationRequested)
                tag("conversation_find_hit").assertDoesNotExist()

                recreate()
                waitOne(destination)
                destinationResponse.countDown()
                waitOne(hasTestTag("conversation_find_hit"))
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
        waitOne(hasTestTag(sourceTag))
        val source = tag(sourceTag)
        val sourceBounds = source.bounds()
        source.requestFocusAndAssert().performClick()
        waitOne(hasTestTag("conversation_find_hit"))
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
        waitOne(hasTestTag("conversation_find_hit"))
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
        assertEquals(OkouTypography.bodyLarge.fontSize, layout.style.fontSize)
        assertEquals(OkouTypography.bodyLarge.lineHeight, layout.style.lineHeight)
        val linkStyle =
            checkNotNull(
                layout.text.getLinkAnnotations(0, layout.text.length).single().item.styles?.style,
            )
        // As on iOS, a content link keeps the text's weight in the link blue, without an underline.
        assertNull(linkStyle.fontWeight)
        assertEquals(okouColors(dark = false).tokens.link, linkStyle.color)
        assertNull(linkStyle.textDecoration)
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
        val rename = text("Rename")
        withManualClock {
            row.performTouchInput { down(center) }
            // Activate the controls without releasing the finger on the row.
            tag("workspace_search_entry").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            advance(80)
            tag("chat_search_query").assertIsDisplayed()
            row.assertDoesNotExist()
            desc("Back").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            advance(ViewConfiguration.getLongPressTimeout().toLong())
            row.assertIsDisplayed()
            rename.assertDoesNotExist()
            row.performTouchInput { up() }
        }
        rename.assertDoesNotExist()
        row.longPress()
        rename.assertIsDisplayed()
    }

    @Test fun phoneSearchExpandsAndContractsInPlace() = verifyTransition { clickBack() }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchExpandsInTheListPaneAndContractsOnSystemBack() = verifyTransition {
        pressSystemBack()
    }

    @Test
    fun closingHidesSearchImmediatelyWhileContractingAndReopenStartsFresh() =
        verifySearchExit("All") { clickBack() }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingAWideChatResultRetainsTheOutgoingQueryAndCategory() =
        verifySearchExit("Chats") {
            node(hasText("Project chat") and inSearchResults()).performClick()
        }

    private fun verifySearchExit(type: String, closeSearch: () -> Unit) {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("workspace_search_field")
        val closed = field.bounds()
        val query = tag("chat_search_query")
        val category = tag("search_type_$type")
        entry.performClick()
        category.performClick()
        query.performTextInput("project")
        category.assertIsSelected()
        withManualClock {
            closeSearch()
            advance(48)
            assertMissing(query, category, tag("chat_search"))
            tag("chat_search_query", useUnmergedTree = true).assertTextContains("project")
            tag("search_type_$type", useUnmergedTree = true).assertIsSelected()
            assertTrue(
                "Expected the header's search field to still be contracting at 48ms",
                field.bounds().right > closed.right,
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
        val field = tag("workspace_search_field")
        val closed = field.bounds()
        withManualClock {
            entry.performClick()
            advance(96)
            val midway = field.bounds()
            clickBack()
            compose.mainClock.advanceTimeByFrame()
            val reversal = field.bounds()
            assertTrue(
                "Expected a continuous reversal from $midway, saw $reversal",
                reversal.right > closed.right &&
                    reversal.right in (midway.right - 24.dp)..(midway.right + 24.dp),
            )
            advance(64)
            assertTrue(field.bounds().right < reversal.right)
            advance(400)
            assertEquals(closed, field.bounds())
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
        node(hasText("Personal chat") and inSearchResults()).performClick()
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

    /**
     * Search opens in place over the inbox header from the bottom bar's search button: the home row
     * fades out, Back and the field fade in, and the field grows from its empty slot across the
     * header, then contracts back into it on close.
     */
    private fun verifyTransition(closeSearch: () -> Unit) {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("workspace_search_field")
        val filter = desc("Filter")
        val searchBack = node(hasContentDescription("Back") and inTag("workspace_search_leading"))
        val closed = field.bounds()
        val entryBounds = entry.bounds()
        filter.assertIsDisplayed()
        searchBack.assertDoesNotExist()
        withManualClock {
            entry.performClick()
            advance(96)
            val opening = field.bounds()
            advance(250)
            val open = field.bounds()
            filter.assertDoesNotExist()
            searchBack.assertIsDisplayed()
            tag("chat_search_bar").assertIsDisplayed()

            closeSearch()
            advance(96)
            val closing = field.bounds()
            advance(250)
            assertEquals(closed, field.bounds())
            filter.assertIsDisplayed()
            searchBack.assertDoesNotExist()
            assertEquals(entryBounds, entry.bounds())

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

            compose.runOnIdle { animationScale.floatValue = 0f }
            entry.performClick()
            advance(48)
            assertEquals(open, field.bounds())
            tag("chat_search_query").assertIsFocused()
            tag("chat_list").assertDoesNotExist()
            closeSearch()
            advance(48)
            assertEquals(closed, field.bounds())
            tag("chat_list").assertIsDisplayed()
            tag("chat_search_bar").assertDoesNotExist()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatSearchRootTest : ChatListRootTestFixture() {
    @Test
    fun findWaitsForTheInitialHistoryAndUsesTheEnteredQueryWhenItArrives() {
        val fixture = chatApp.fixture
        val historyRequested = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Batch catch-up can populate the transcript before the conversation opens.
        val catchUpResponse = fixture.historyCatchUp
        fixture.historyCatchUp = { request ->
            release.await()
            catchUpResponse(request)
        }
        fixture.interceptThreadHistory { request, next ->
            historyRequested.countDown()
            release.await()
            next(request)
        }
        releaseLatches(release) {
            startList()
            openPersonalChat()
            waitLatch(historyRequested)
            openFind("Native history")
            val loading =
                hasContentDescription(str(R.string.history_loading)) and inTag("conversation_find")
            advance(ContentReadFeedbackDelayMillis)
            waitOne(loading, 5_000)
            text("No matching messages").assertDoesNotExist()
            release.countDown()
            waitOne(hasFindMatchCount(1))
            text("Native history reply").assertIsDisplayed()
        }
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
        // Search starts from the bottom bar's round button and opens in place over the header.
        val entry = tag("workspace_search_entry")
        val entryBounds = entry.bounds()
        val headerBounds = desc("Filter").bounds()
        entry.performClick()
        val barBounds = tag("chat_search_bar").bounds()
        val query = tag("chat_search_query").assert(hasContentDescription("Search"))
        val allResultsTouchTop =
            with(compose.density) {
                tag("search_type_All").fetchSemanticsNode().touchBoundsInRoot.top.toDp()
            }
        assertTrue(barBounds.bottom < entryBounds.top)
        assertTrue(barBounds.top <= headerBounds.bottom && barBounds.bottom >= headerBounds.top)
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
        waitText("Recent chats", timeoutMillis = 5_000)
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
        node(hasText(title) and inSearchResults()).performClick()
        tag("conversation").assertExists()
        clickBack()
        tag("chat_search_query").assert(hasText(title))
    }

    @Test
    fun titleSearchKeepsTheResultAndOverlaysARefreshFailureUntilRecovery() {
        val app = startList()
        val realtime = app.realtimeService as TestRealtimeService
        openWorkspaceSearch(type = "Chats")
        val input = tag("chat_search_query")
        input.performClick()
        input.performTextInput("personal")
        val result = text("Personal chat")
        val resultBounds = result.bounds()
        val events = app.fixture.events
        app.fixture.events = { httpStatusResponse(400) }
        realtime.invalidate(ChatChanges(list = true))

        val notice = hasText(str(R.string.chat_search_saved_chats))
        waitOne(notice, 5_000)
        result.assertIsDisplayed()
        assertTrue(node(notice).bounds().top >= resultBounds.bottom)
        assertEquals(resultBounds, result.bounds())
        text(UiR.string.okou_retry).assertDoesNotExist()
        input.assertIsFocused().assert(hasText("personal"))
        app.fixture.events = events
        realtime.invalidate(ChatChanges(list = true))
        waitGone(notice, 5_000)
        assertEquals(resultBounds, result.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideTitleSearchReturnsTheListAndOpensTheResultInDetail() {
        startList()
        openPersonalChat()
        openWorkspaceSearch()
        tag("conversation").assertExists()
        text("Chats").performClick()
        val query = tag("chat_search_query")
        query.performTextInput("missing")
        text("No results").assertExists()
        text("Search all types").performClick()
        text("All").assertIsSelected()
        query.assert(hasText("missing"))
        desc("Clear search").performClick()
        query.assertIsFocused().performTextInput("CHAT")
        val results = inSearchResults()
        val project = node(hasText("Project chat") and results)
        val personal = node(hasText("Personal chat") and results)
        assertTrue(project.topPx() < personal.topPx())
        project.performClick()
        tag("chat_search").assertDoesNotExist()
        assertExists(tag("chat_list"), tag("conversation"))
        chatRow(CHAT_IN_PROJECT).assertDoesNotExist()
        setResearchExpanded(true)
        chatRow(CHAT_IN_PROJECT).assertIsSelected()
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
                    threadId = CHAT_IN_PROJECT,
                ),
            )
        }
        startList()
        openWorkspaceSearch()
        text("Messages").performClick()
        val field = tag("chat_search_query")
        field.performTextInput("history")
        val results = inSearchResults()
        val match = hasText("Native history reply") and results
        waitOne(match, 5_000)
        node(hasText(userPrompt) and results).assertIsDisplayed()
        node(match).performClick()
        waitOne(hasTestTag("message_output"), 5_000)
        tag("message_output").assertIsDisplayed()
        waitOne(hasTestTag("conversation_find_hit"), 5_000)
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
        text("Find a message by any word in it.").assertIsDisplayed()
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
        val collapsed = disclosure(R.string.conversation_replies_collapsed)
        val expanded = disclosure(R.string.conversation_replies_expanded)
        waitFor(5_000) {
            compose.onAllNodes(otherSummary, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        node(matchedSummary, useUnmergedTree = true).assert(collapsed)
        node(otherSummary, useUnmergedTree = true).assert(collapsed)

        openWorkspaceSearch("Messages", fixture.keyword)
        val results = inSearchResults()
        val result = hasText(fixture.hit, substring = true) and results
        waitOne(result, 5_000)
        // One row stands for the chat: its first hit, and how many there are.
        node(hasText(fixture.otherHit) and results).assertDoesNotExist()
        val row = node(result).assertTextContains("2 matches", substring = true)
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
        // Columns share the page while they fit; a long note takes the table past it.
        val notes = "Checked on every supported device before the release. ".repeat(8).trim()
        val body =
            "| Phase | Build | Tests | Assets | Docs | Region | Owner |\n" +
                "| --- | --- | --- | --- | --- | --- | --- |\n" +
                "| $notes | Ready | Passed | Ready | Sent | EU | $cellText |"
        val start = body.indexOf(query)
        fixture.historyReply = body
        fixture.searchMessages = { request ->
            assertEquals(query, request.queryParam("keyword"))
            searchMessageResponse(body, listOf(start to start + query.length), agentName = null)
        }
        startList()
        openWorkspaceSearch("Messages", query)
        val result = hasText(cellText, substring = true) and inSearchResults()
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
        assertTrue(bounds.right - bounds.left in 24.dp..240.dp)
        assertTrue(bounds.left >= conversation.left + 24.dp)
        // The last column ends on the page margin.
        assertTrue("Cell $bounds in $conversation", bounds.right <= conversation.right - 16.dp)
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

        val results = inSearchResults()
        waitOne(hasText(str(UiR.string.chat_list_first_load_failed)) and results, 5_000)
        text("No results").assertDoesNotExist()

        val retry = node(hasText(str(UiR.string.okou_retry)) and results)
        retry.assertDoesNotExist()
        val readStarted = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        fixture.events = { request ->
            readStarted.countDown()
            finishRead.await()
            chatEvents(request)
        }
        releaseLatches(finishRead) {
            refreshWorkspaceChats()
            waitLatch(readStarted, 5_000)
            retry.assertDoesNotExist()
        }
        val hit = hasText("Native history reply") and results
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

        val staleRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nextReadIsStale = AtomicBoolean(true)
        val allowCatchUp = AtomicBoolean()
        fixture.interceptThreadHistory { request, next ->
            if (request.queryParam("sinceSeqId") != "37") {
                next(request)
            } else if (nextReadIsStale.getAndSet(false)) {
                staleRead.countDown()
                release.await()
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
        releaseLatches(release) {
            compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
            waitLatch(staleRead)
            openWorkspaceSearch("Messages", "search")
            val hit = hasText(hitText) and inSearchResults()
            waitOne(hit, 5_000)
            node(hit).performClick()
            tag("chat_search").assertDoesNotExist()
            release.countDown()

            awaitHistoryPhase(HistoryPhase.Failed)
            tag("conversation").performScrollToKey("input")
            desc("Back to latest").assertIsDisplayed()
            allowCatchUp.set(true)
            compose.runOnIdle { history.refresh() }
            waitOne(hasTestTag("conversation_find_hit"))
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
        fixture.historyRows = { request ->
            val thread = checkNotNull(request.requestUrl).pathSegments[2]
            val after = request.queryParam("sinceSeqId")?.toLong() ?: 0
            val rows =
                listOf(
                        17L to promptEventWire("input", 17, "Hello history", thread),
                        22L to
                            historyEventWire(
                                "earlier",
                                22,
                                thread,
                                payload =
                                    """{"content":"## Earlier draft\n\n$folded\n\nReview this after launch."}""",
                            ),
                        23L to historyEventWire("output", 23, thread),
                        37L to completedEventWire(thread = thread),
                    )
                    .filter { (seq, _) -> seq > after }
                    .joinToString(",") { it.second }
            historyRowsResponse(rows)
        }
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
        val deliveryAvailable = AtomicBoolean(false)
        fixture.setEmptyCatchUp()
        fixture.historyRows = { request ->
            val after = request.queryParam("sinceSeqId")?.toLong() ?: 0
            val hasDelivery = deliveryAvailable.get()
            val rows =
                listOfNotNull(
                    queued.takeIf { after < 37 },
                    delivered.takeIf { hasDelivery && after < 38 },
                )
            historyRowsResponse(
                rows.joinToString(","),
                if (hasDelivery) deliveredId else queuedId,
                if (hasDelivery) 38L else 37L,
            )
        }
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

        deliveryAvailable.set(true)
        val history = readySession().chats.history
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        waitOne(hasTestTag("message_$deliveredId"))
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
            waitOne(hasTestTag("conversation_find_hit"))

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
        val workspaceEntry = desc("Search")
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
        waitOne(hasTestTag("conversation_find_hit"))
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
        val history = readySession().chats.history
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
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
        node(hasText("Personal chat") and inSearchResults()).performClick()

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
        val refreshStarted = CountDownLatch(1)
        val finishRefresh = CountDownLatch(1)
        fixture.interceptThreadHistory { request, next ->
            refreshStarted.countDown()
            finishRefresh.await()
            next(request)
        }
        releaseLatches(finishRefresh) {
            compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
            waitLatch(refreshStarted)
            query.assertIsFocused()
            text("Native history reply").assertIsDisplayed()
        }
        waitIdle {
            val current = history.uiState.value
            current.phase == HistoryPhase.Ready && current.confirmation != lastRead
        }
        node(hasFindMatchCount(1)).assertIsDisplayed()

        fixture.interceptThreadHistory { _, _ -> httpStatusResponse(403) }
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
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
        // Longer than one line of the bold excerpt but within two (18 Ms a line at w400dp).
        val term = "M".repeat(30)
        val reply = "W".repeat(26) + " " + term
        fixture.setEmptyCatchUp()
        fixture.historyRows = { request ->
            val after = request.queryParam("sinceSeqId")?.toLong() ?: 0
            val thread = checkNotNull(request.requestUrl).pathSegments[2]
            val rows =
                if (after >= 37) ""
                else
                    historyEventWire(
                        thread = thread,
                        payload = """{"content":"$reply"}""",
                        run = null,
                    )
            historyRowsResponse(rows)
        }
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
        assertEquals("The wrapped excerpt starts at the match", 0, match.start)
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
        val target = hasChatRow(CHAT_IN_PROJECT)
        scrollListTo(target)
        val unreadStatus = stateDesc("Unread")
        val available = keyDefined(SemanticsActions.OnLongClick)
        fun awaitAction(status: SemanticsMatcher) = waitAny(target and status and available)
        fun choose(label: String) {
            node(target).longClickAction()
            // The menu names its chat, as on iOS.
            node(hasText("Project chat") and inTag("workspace_popup")).assertIsDisplayed()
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
        val releaseWrite = CountDownLatch(1)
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
                    awaitLatch(releaseWrite)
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
        releaseLatches(releaseWrite) {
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
        val indicatorsEntered = CountDownLatch(1)
        val releaseIndicators = CountDownLatch(1)
        val indicatorsExited = AtomicBoolean(false)
        fixture.indicators = {
            if (indicatorsUnavailable.get()) {
                indicatorsEntered.countDown()
                try {
                    awaitLatch(releaseIndicators)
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
        val target = hasChatRow(CHAT_IN_PROJECT)
        val row = node(target)
        scrollListTo(target)
        val unreadBadge = stateDesc("Unread")
        waitAny(target and unreadBadge)
        indicatorsUnavailable.set(true)
        val available = keyDefined(SemanticsActions.OnLongClick)
        val muted = stateDesc("Muted")
        releaseLatches(releaseIndicators) {
            row.secondaryClick()
            text("Mute chat").performClick()
            waitLatch(indicatorsEntered)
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
        waitFor { currentList()?.indicatorsPhase == ChatReadPhase.Ready }
        scrollListTo(target)
        row.longClickAction()
        assertExists(text("Mark as unread"), text("Mute chat"))
    }

    @Test
    fun markingReadInUnreadCanBeUndoneThroughCanonicalReadActions() = withKeyboardMode { app ->
        val unread = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<String>()
        val releaseRead = CountDownLatch(1)
        val releaseUndo = CountDownLatch(1)
        val fixture = app.fixture
        fixture.indicators = { unreadIndicatorsResponse(CHAT_PERSONAL.takeIf { unread.get() }) }
        fixture.interceptThread("mark-read") {
            commands += "read"
            awaitLatch(releaseRead)
            unread.set(false)
            jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
        }
        fixture.interceptThread("mark-unread") {
            commands += "unread"
            awaitLatch(releaseUndo)
            unread.set(true)
            jsonResponse("""{"lastReadAt":null}""")
        }
        startList()
        openFilter("Unread")
        val row = chatRow()
        scrollListTo(hasChatRow())
        val undo = text("Undo")
        releaseLatches(releaseRead) {
            row.performTouchInput { swipe(centerLeft, centerRight) }
            waitFor { commands.size == 1 }
            assertMissing(row, undo)
        }
        waitText("Chat marked as read")
        row.assertDoesNotExist()
        releaseLatches(releaseUndo) {
            undo.press(Key.Tab)
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 2 }
            waitOne(hasChatRow() and isFocused(), 5_000)
            row.assertIsDisplayed()
            undo.assertDoesNotExist()
            assertFalse(unread.get())
        }
        waitFor { unread.get() && commands.size == 2 && currentList()?.rowUndo == null }
        row.assertExists()
        assertEquals(listOf("read", "unread"), commands.toList())
        undo.assertDoesNotExist()
    }

    @Test
    fun aCommittedArchiveSwipeOffersUndoAcrossFiltersAndRename() = withKeyboardMode { app ->
        val fixture = app.fixture
        val events = fixture.rowEventTail()
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val releaseRename = CountDownLatch(1)
        val releaseUndo = CountDownLatch(1)
        fixture.interceptThread("archive") { request ->
            commands += request
            events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
            httpStatusResponse(204)
        }
        fixture.interceptThread("unarchive") { request ->
            commands += request
            releaseUndo.await()
            events += 26L to request.rowEvent(26, CHAT_PERSONAL, "unarchived")
            httpStatusResponse(204)
        }
        fixture.interceptThread("rename") { request ->
            commands += request
            releaseRename.await()
            val body = request.jsonCommandBody()
            events += renamedChatEvent(25, body.str("title"), id = body.str("eventId"))
            httpStatusResponse(204)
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
        // The snackbar's actions keep the iOS 8 dp spacing.
        assertEquals(8f, (dismissBounds.left - undoBounds.right).value, 1f)
        assertMinTouchTarget(undoBounds)
        assertMinTouchTarget(dismissBounds)
        awaitRowActionSettled(CHAT_PERSONAL)
        releaseLatches(releaseRename) {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameThread(CHAT_PERSONAL, "Weekly brief") }
            waitFor { commands.size == 2 }
            undo.assertIsDisplayed().assertIsNotEnabled()
        }
        awaitRowActionSettled(CHAT_PERSONAL)
        assertEquals(2, commands.size)
        releaseLatches(releaseUndo) {
            undo.assertIsEnabled().press(Key.Tab)
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 3 }
            waitOne(hasTestTag("chat_list") and isFocused(), 5_000)
            assertMissing(row, undo)
            desc("Filter").assert(stateDesc("Archived"))
        }
        waitFor {
            thread()?.let { !it.archived && it.title == "Weekly brief" } == true &&
                commands.size == 3 &&
                currentList()?.rowUndo == null
        }
        assertEquals(listOf("archive", "rename", "unarchive"), commands.map { it.lastSegment() })
        undo.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun deletingTheSelectedChatRequiresConfirmationAndReturnsToTheListWhilePending() {
        val fixture = chatApp.fixture
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val events = fixture.rowEventTail()
        fixture.interceptThread(method = "DELETE") { request ->
            requests.incrementAndGet()
            started.countDown()
            release.await()
            events += 24L to request.rowEvent(24, CHAT_PERSONAL, "deleted")
            httpStatusResponse(204)
        }
        releaseLatches(release) {
            startList()
            val row = chatRow()
            scrollListTo(hasChatRow())
            row.performClick()
            tag("conversation").assertExists()
            fun openConfirmation() {
                chooseRowAction("Delete chat")
                text("Delete chat?").assertIsDisplayed()
            }
            openConfirmation()
            text("Cancel").performClick()
            row.assertIsDisplayed().assertIsSelected()
            assertEquals(0, requests.get())

            openConfirmation()
            text(UiR.string.okou_action_delete).performClick()
            waitLatch(started)
            assertMissing(row, tag("conversation"), text("Undo"))
            tag("workspace_new_chat").assertExists()
            release.countDown()
            waitFor {
                currentList()?.let { list ->
                    CHAT_PERSONAL !in list.pendingRowActions &&
                        list.threads.none { it.id == CHAT_PERSONAL }
                } == true
            }
            row.assertDoesNotExist()
            assertEquals(1, requests.get())
        }
    }

    @Test
    fun deletingAnActiveConversationShowsTheRejectionInTheReturnedInbox() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.performClick()
            desc("Chat actions").performClick()
            confirmChatDelete()
            waitLatch(deleteStarted)
            row.assertDoesNotExist()

            rejectDelete.countDown()
            val notice = hasText(CHAT_DELETE_FAILED) and inListFeedback()
            waitOne(notice)
            row.assertIsDisplayed()

            chatRow(CHAT_IN_PROJECT).performClick()
            clickBack()
            row.assertIsDisplayed()
            node(notice).assertDoesNotExist()
        }

    @Test
    fun inboxDeleteRejectionArrivingAfterAnExitAndReturnDoesNotReplay() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitLatch(deleteStarted)
            chatRow(CHAT_IN_PROJECT).performClick()
            tag("chat_list").assertDoesNotExist()
            clickBack()
            tag("chat_list").assertIsDisplayed()

            rejectDelete.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assertIsDisplayed()
            text(CHAT_DELETE_FAILED).assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneSearchRetiresLateInboxDeleteFeedbackAndKeepsConversationVisible() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            chatRow(CHAT_IN_PROJECT).performClick()
            val conversation = tag("conversation").assertIsDisplayed()
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitLatch(deleteStarted)
            openWorkspaceSearch()
            assertDisplayed(tag("chat_search"), conversation)

            rejectDelete.countDown()
            waitFor {
                currentList()?.let { list ->
                    CHAT_PERSONAL !in list.pendingRowActions &&
                        list.threads.any { it.id == CHAT_PERSONAL && it.hidden != true }
                } == true
            }
            val failure = text(CHAT_DELETE_FAILED)
            failure.assertDoesNotExist()
            node(hasContentDescription("Back") and inTag("chat_search")).performClick()
            assertDisplayed(row, conversation)
            failure.assertDoesNotExist()
        }

    private fun confirmChatDelete() {
        text("Delete chat").performClick()
        text("Delete chat?").assertIsDisplayed()
        text(UiR.string.okou_action_delete).performClick()
    }

    private fun withPendingRejectedDelete(exercise: (CountDownLatch, CountDownLatch) -> Unit) {
        val deleteStarted = CountDownLatch(1)
        val rejectDelete = CountDownLatch(1)
        chatApp.fixture.interceptThread(method = "DELETE") {
            deleteStarted.countDown()
            awaitLatch(rejectDelete)
            httpStatusResponse(400)
        }
        startList()
        releaseLatches(rejectDelete) { exercise(deleteStarted, rejectDelete) }
    }

    @Test
    @Config(qualifiers = "en-rUS")
    fun aRejectedArchiveSwipeRestoresTheRowDuringRefreshAndCanBeRetried() {
        val fixture = chatApp.fixture
        val requests = AtomicInteger()
        val holdRead = AtomicBoolean(false)
        val reading = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val rejectWrite = CountDownLatch(1)
        val events = fixture.rowEventTail()
        val eventResponse = fixture.events
        fixture.events = { request ->
            if (holdRead.get() && request.queryParam("sinceSeqId") != null) {
                reading.countDown()
                releaseRead.await()
            }
            eventResponse(request)
        }
        fixture.interceptThread("archive") { request ->
            if (requests.incrementAndGet() == 1) {
                writing.countDown()
                rejectWrite.await()
                httpStatusResponse(400)
            } else {
                events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
                httpStatusResponse(204)
            }
        }
        releaseLatches(rejectWrite, releaseRead) {
            startList()
            val row = chatRow()
            scrollListTo(hasChatRow())
            holdRead.set(true)
            refreshWorkspaceChats()
            waitLatch(reading)
            row.swipeArchive()
            waitLatch(writing)
            row.assertDoesNotExist()
            rejectWrite.countDown()
            waitAnyText("Couldn’t complete “Archive chat”.")
            row.assertIsDisplayed()
            assertMissing(text("Refresh chats"), text("Undo"))
            awaitRowActionSettled(CHAT_PERSONAL)

            releaseRead.countDown()
            row.swipeArchive()
            waitAnyText("Chat archived")
            row.assertDoesNotExist()
            assertEquals(2, requests.get())
        }
    }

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
        openChatAction("Archive chat")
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
        openChatAction("Archive chat")
        assertConversationFeedback("Couldn’t complete “Archive chat”.")
        row.assertIsDisplayed()

        accept.set(true)
        openChatAction("Archive chat")
        assertConversationFeedback("Undo")
        row.assertDoesNotExist()

        val originalQualifiers = RuntimeEnvironment.getQualifiers()
        try {
            RuntimeEnvironment.setQualifiers("en-rUS-w400dp-h800dp")
            recreate()
            compose.activityRule.scenario.onActivity {
                assertEquals(400, it.resources.configuration.screenWidthDp)
            }
            tag("chat_list").assertDoesNotExist()
            assertConversationFeedback("Undo")

            clickBack()
            tag("chat_list").assertIsDisplayed()
            text("Undo").assertDoesNotExist()
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aConversationFailureAndListFeedbackAreVisibleAtTheSameTime() {
        val (deleteStarted, releaseDelete) =
            chatApp.fixture.holdProjectDelete(503, retryAfter = "0")
        chatApp.fixture.interceptThread("archive") { httpStatusResponse(400) }
        startList()
        chatRow().performClick()
        releaseLatches(releaseDelete) {
            confirmProjectDelete(viaSecondaryClick = true)
            waitLatch(deleteStarted)
            text("Delete project?").assertDoesNotExist()
        }
        val inList = inListFeedback()
        waitOne(hasText(PROJECT_DELETE_FAILED) and inList)

        openChatAction("Archive chat")
        waitOne(hasText("Couldn’t complete “Archive chat”.") and inConversationFeedback())
        node(hasText(PROJECT_DELETE_FAILED) and inList).assertIsDisplayed()
        assertMissing(
            node(hasText("Try again") and inList),
            node(hasContentDescription("Dismiss") and inList),
        )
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

        openFilter("Chats")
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
        openChatAction("Archive chat")
        val listHost = inListFeedback()
        val conversationHost = inConversationFeedback()
        val undo = hasText("Undo")
        waitOne(undo and conversationHost)

        setResearchExpanded(true)
        chooseRowAction("Archive chat", CHAT_IN_PROJECT)
        waitOne(undo and listHost)
        node(undo and conversationHost).assertIsDisplayed()
        advanceUndoTimeBy(2_000)

        openFilter("Archived")
        chooseRowAction("Unarchive chat", CHAT_IN_PROJECT)
        val firstError = hasText("Couldn’t complete “Unarchive chat”.") and listHost
        waitOne(firstError)

        openFilter("Mark all as read")
        waitFor { currentList()?.markAllReadFailures?.isNotEmpty() == true }
        val secondError = hasText("Couldn’t mark chats as read.") and listHost
        node(firstError).assertIsDisplayed()
        node(secondError).assertDoesNotExist()
        advance(FEEDBACK_TIMEOUT_MILLIS)
        node(secondError).assertIsDisplayed()
        node(undo and conversationHost).assertDoesNotExist()
        advance(FEEDBACK_TIMEOUT_MILLIS)
        node(undo and listHost).assertIsDisplayed()
        advance(1_250)
        node(undo and listHost).assertIsDisplayed()
        advance(2_750)
        node(undo and listHost).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun archiveAndRestoreUpdatePlacementAndKeepTheOpenConversation() {
        val fixture = chatApp.fixture
        val readback = CountDownLatch(1)
        val release = CountDownLatch(1)
        val releaseUnarchive = CountDownLatch(1)
        val events = fixture.rowEventTail {
            if (it == 23L) {
                readback.countDown()
                release.await()
            }
        }
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        fixture.interceptThread("archive", method = "POST") { request ->
            commands += request
            events += 24L to request.rowEvent(24, CHAT_PERSONAL, "archived")
            httpStatusResponse(204)
        }
        fixture.interceptThread("unarchive", method = "POST") { request ->
            commands += request
            awaitLatch(releaseUnarchive)
            events += 25L to request.rowEvent(25, CHAT_PERSONAL, "unarchived")
            httpStatusResponse(204)
        }
        releaseLatches(release, releaseUnarchive) {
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
            waitLatch(readback)
            row.assertDoesNotExist()
            tag("conversation").assertExists()
            release.countDown()
            waitFor { compose.onAllNodes(target).fetchSemanticsNodes().isEmpty() }
            openFilter("Archived")
            desc("Filter").assert(stateDesc("Archived"))
            scrollListTo(target)
            awaitRowActionSettled(CHAT_PERSONAL)
            row.longClickAction()
            text("Unarchive chat").performClick()
            waitFor { commands.size == 2 }
            assertMissing(row, text("Chat unarchived"))
            releaseUnarchive.countDown()
            waitText("Chat unarchived")
            text("Undo").assertIsDisplayed()
            openFilter("Chats")
            scrollListTo(target)
            assertExists(row, tag("conversation"))
            awaitRowActionSettled(CHAT_PERSONAL)
            assertEquals(listOf("archive", "unarchive"), commands.map { it.lastSegment() })
            assertEquals(2, commands.mapNotNull { it.queryParam("eventId") }.distinct().size)
        }
    }

    @Test
    fun chatTitleWaitsForConfirmationWhilePinningAppearsImmediately() {
        val readback = CountDownLatch(1)
        val release = CountDownLatch(1)
        val renameResponse = CountDownLatch(1)
        val pinResponse = CountDownLatch(1)
        val renameEvent = AtomicReference<String>()
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail {
            readback.countDown()
            release.await()
        }
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        fixture.interceptThread("rename", method = "POST") { request ->
            commands += request
            val body = request.jsonCommandBody()
            renameEvent.set(
                renamedChatEvent(24, body.str("title"), id = body.str("eventId")).second,
            )
            renameResponse.await()
            httpStatusResponse(503)
        }
        fixture.interceptThread("pin", method = "POST") { request ->
            commands += request
            pinResponse.await()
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
        releaseLatches(renameResponse, release, pinResponse) {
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
            renameResponse.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assert(hasText("Personal chat"))
            assertEquals(1, commands.size)
            events += 24L to checkNotNull(renameEvent.get())
            refreshWorkspaceChats()
            // Drain Android Main so the list worker can finish a prior read and start this one.
            waitLatch(readback)
            row.assert(hasText("Personal chat"))
            release.countDown()
            waitAnyText("Weekly brief")

            val pinned = stateDesc("Active, Pinned")
            val personal = hasChatRow()
            row.longClickAction()
            text("Rename").assertExists()
            text("Pin chat").performClick()
            waitAny(personal and stateDesc("Active, Pinned, Updating chat…"))
            pinResponse.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal and pinned)
            row.longClickAction()
            text("Unpin chat").performClick()
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal and !pinned)
            tag("conversation").assertDoesNotExist()
            assertEquals(listOf("rename", "pin", "unpin"), commands.map { it.lastSegment() })
            assertEquals("Weekly brief", commands[0].jsonCommandBody().str("title"))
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
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatListProjectsRootTest : ChatListRootTestFixture() {
    @Test
    fun emptyListActionsWaitForTheFirstConfirmedChatSnapshot() {
        val app = chatApp
        val releaseChats = CountDownLatch(1)
        app.fixture.events = { request ->
            val initialRead = request.queryParam("sinceSeqId") == null
            if (initialRead) releaseChats.await()
            val events = if (initialRead) chatEventWire() else ""
            jsonResponse("""{"events":[$events],"hasMore":false}""")
        }
        val project = text("Research")
        val emptyProject = text("No chats yet")
        val archiveEmpty = text("No archived chats")
        releaseLatches(releaseChats) {
            app.responseGate.countDown()
            waitText("Research")
            scrollListTo(hasText("Research"))
            project.performClick()
            project.assert(keyDefined(SemanticsActions.Collapse))
            emptyProject.assertDoesNotExist()

            openFilter("Archived")
            archiveEmpty.assertDoesNotExist()
            openFilter("Chats")
            project.assertIsDisplayed()
        }

        // As iOS words it: a quiet footnote under the project's name.
        waitText("No chats yet")
        val emptyProjectStyle =
            text("No chats yet", useUnmergedTree = true).textLayoutResult().layoutInput.style
        assertEquals(OkouTypography.bodySmall.fontSize, emptyProjectStyle.fontSize)
        openFilter("Archived")
        waitText("No archived chats")
        // One quiet line under For You, with no illustration, then the way back.
        val emptyBounds = archiveEmpty.assertIsDisplayed().bounds()
        val showAll = text("Show all chats")
        tag("content-empty-illustration").assertDoesNotExist()
        assertTrue(emptyBounds.top >= tag("for_you_entry").bounds().bottom)
        assertMinTouchTarget(showAll.bounds())
        assertTrue(emptyBounds.bottom <= showAll.bounds().top)
        val emptyStyle =
            text("No archived chats", useUnmergedTree = true).textLayoutResult().layoutInput.style
        assertEquals(OkouTypography.bodyMedium.fontSize, emptyStyle.fontSize)
        showAll.performClick()
        waitText("No chats yet")
        startProjectChat()
    }

    @Test
    fun aPopulatedProjectStartsItsOwnChatFromTheRowMenu() {
        startList()
        startProjectChat()
    }

    private fun startProjectChat() {
        scrollListTo(hasText("Research"))
        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        text("New chat").performClick()
        node(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        assertDisplayed(desc("Send to Research"), tag("message_input"))
    }

    @Test
    fun successfulProjectRenameClosesWithTheNameReturnedByTheServer() {
        val fixture = chatApp.fixture
        val writeSent = AtomicBoolean()
        val readbackStarted = CountDownLatch(1)
        val releaseReadback = CountDownLatch(1)
        val readEvents = fixture.projectEvents
        fixture.projectEvents = { request ->
            if (writeSent.get()) {
                readbackStarted.countDown()
                releaseReadback.await()
            }
            readEvents(request)
        }
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") {
            writeSent.set(true)
            jsonResponse(projectJson(name = "Newer name"))
        }
        startList()

        releaseLatches(releaseReadback) {
            text("Research").longPress()
            text("Rename").performClick()
            val editor = desc("Project name")
            editor.performTextReplacement("Submitted name")
            editor.assertTextContains("Submitted name")
            text("Save").assertIsEnabled().performClick()
            waitText("Newer name")

            assertMissing(editor, text("Project name saved"))
            text("Newer name").assertIsDisplayed()
            waitLatch(readbackStarted)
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
        val pending = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        val committed = AtomicReference<String?>()
        fixture.interceptCommandPath("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            val body = request.jsonCommandBody()
            check(body.str("name") == "Field notes")
            writes += body.str("eventId")
            pending.await()
            httpStatusResponse(503)
        }
        fixture.projectEvents = { request ->
            reads.incrementAndGet()
            val event = committed.get()?.takeIf { request.queryParam("sinceSeqId") == "0" }
            val rows =
                if (event == null) ""
                else projectEventJson(event, 1, CHAT_PROJECT, "renamed", "Field notes")
            jsonResponse("""{"events":[$rows],"hasMore":false}""")
        }
        startList()
        val editor = desc("Project name")
        val save = text("Save")
        var beforeSaveReads = 0
        releaseLatches(pending) {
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
        committed.set(writes.single())
        refreshWorkspaceChats()
        waitFor { currentList()?.projects?.singleOrNull()?.name == "Field notes" }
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
        val renameStarted = AtomicBoolean()
        val releaseRename = CountDownLatch(1)
        chatApp.fixture.installArchiveCommands { request ->
            if (request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT") {
                renameStarted.set(true)
                releaseRename.await()
                httpStatusResponse(409)
            } else null
        }
        startList()
        val chat = chatRow()
        text("Research").performClick()
        val projectChild = chatRow(CHAT_IN_PROJECT)
        val positionBeforeRejection =
            releaseLatchesResult(releaseRename) {
                val chats = readySession().chats
                compose.runOnIdle { chats.renameProject(CHAT_PROJECT, "Field notes") }
                waitFor { renameStarted.get() }
                text("Research").assertIsDisplayed()

                scrollListTo(hasChatRow())
                chat.swipeArchive()
                waitAnyText("Chat archived")
                projectChild.assertIsDisplayed().bounds().top
            }
        waitFor { currentList()?.projectRenameRejection?.projectId == CHAT_PROJECT }
        text("Research").assertIsDisplayed()
        assertEquals(positionBeforeRejection, projectChild.bounds().top)
        text("Undo").assertIsDisplayed().assertIsEnabled().performClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        chat.assertIsDisplayed()
    }

    @Test
    fun keyboardMoveFocusesTheCollapsedDestinationWithoutOpeningIt() = withKeyboardProjectMove {
        chatRow().focusAndPress(Key.Menu)
        text("Move to project").focusAndPress(Key.Enter)
        chooseResearchByKeyboard()

        assertCollapsedProjectMove()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMoveFocusesTheVisibleProjectWhenTheFilterExcludesTheChat() =
        withKeyboardProjectMove {
            openPersonalConversation()
            openFilter("Unread")

            val filter = desc("Filter").assert(stateDesc("Unread"))
            chatRow().assertDoesNotExist()
            text("Research").assertIsDisplayed()

            chooseConversationMove()

            assertCollapsedProjectMove()
            filter.assert(stateDesc("Unread"))
            text("Hello history").assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMovePickerFocusesTheCollapsedDestinationInTheVisibleList() =
        withKeyboardProjectMove(includeSecondProject = true) {
            openPersonalConversation()
            openConversationMovePicker()
            val picker = inDialog()
            assertTrue(
                node(hasText("Research") and picker).bounds().top <
                    node(hasText("New project") and picker).bounds().top,
            )
            node(hasText("Archived destination") and picker).assertDoesNotExist()
            chooseResearchByKeyboard()

            assertCollapsedProjectMove()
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
        val events = app.fixture.rowEventTail()
        app.fixture.interceptThread("project", method = "PUT") { request ->
            val body = request.jsonCommandBody()
            assertEquals(CHAT_PROJECT, body.str("projectId"))
            events +=
                24L to
                    chatEventWire(
                        id = body.str("eventId"),
                        seq = 24,
                        kind = "project_updated",
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    )
            jsonResponse("""{"threadId":"$CHAT_PERSONAL","projectId":"$CHAT_PROJECT"}""")
        }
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
        text("Move to project").focusAndPress(Key.Enter)
    }

    private fun chooseResearchByKeyboard() {
        node(hasText("Research") and inDialog()).focusAndPress(Key.Enter)
    }

    private fun assertCollapsedProjectMove() {
        assertMoveSettledSilently()
        node(hasText("Research") and inTag("chat_list"))
            .assertIsFocused()
            .assert(keyDefined(SemanticsActions.Expand))
        assertMissing(chatRow(), text("Project chat"))
    }

    private fun assertMoveSettledSilently() {
        waitFor {
            val list = currentList() ?: return@waitFor false
            CHAT_PERSONAL !in list.pendingRowActions && confirmedThread()?.projectId == CHAT_PROJECT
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
                    chatEventWire(
                        "00000024-0000-4000-8000-000000000000",
                        24,
                        kind = "pinned",
                        extra = ",\"pinOrder\":\"a0\"",
                    ),
                    chatEventWire(
                        "00000025-0000-4000-8000-000000000000",
                        25,
                        CHAT_IN_PROJECT,
                        "pinned",
                        extra = ",\"pinOrder\":\"a2\"",
                    ),
                ),
            )
            val (_, releaseDelete) =
                app.fixture.holdProjectDelete(503, retryAfter = "0") {
                    deleteIds += it.commandEventId()
                }
            startList()
            val projectRow = text("Research")
            projectRow.focusAndPress(Key.Menu)
            text("Delete project").performClick()
            text("Delete project?").assertIsDisplayed()
            node(hasText(str(R.string.chat_project_delete_description)) and inDialog())
                .assertIsDisplayed()
            assertEquals(0, deleteIds.size)
            text("Cancel").performClick()
            text("Delete project?").assertDoesNotExist()
            projectRow.assertIsFocused()

            projectRow.press(Key.Menu)
            text("Delete project").performClick()
            text("Delete project?").assertIsDisplayed()
            releaseLatches(releaseDelete) {
                text("Delete project").assertIsEnabled().performClick()
                assertMissing(text("Delete project?"), text("Research"))
                assertDisplayed(chatRow(), chatRow(CHAT_IN_PROJECT))
                assertTrue(chatRow().topPx() < chatRow(CHAT_IN_PROJECT).topPx())
                waitFor { deleteIds.size == 1 }
            }
            val inList = inListFeedback()
            val failure = hasText(PROJECT_DELETE_FAILED) and inList
            waitOne(failure)
            text("Delete project?").assertDoesNotExist()
            assertDisplayed(text("Research"), node(failure))
            node(hasText("Try again") and inList).assertDoesNotExist()
            assertEquals(3, deleteIds.size)
            assertEquals(1, deleteIds.distinct().size)
            assertEquals(CHAT_PROJECT, thread(CHAT_IN_PROJECT)?.projectId)
        }

    @Test
    fun unknownProjectDeletionDoesNotReplayFeedbackAfterLeavingTheList() {
        val (deleteStarted, releaseDelete) =
            chatApp.fixture.holdProjectDelete(503, retryAfter = "0")
        startList()
        releaseLatches(releaseDelete) {
            confirmProjectDelete()
            waitLatch(deleteStarted)
            text("Delete project?").assertDoesNotExist()
            chatRow().performClick()
            tag("chat_list").assertDoesNotExist()

            releaseDelete.countDown()
            waitFor { currentList()?.projectList?.pendingDeletes?.isEmpty() == true }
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
        val (deleteStarted, releaseDelete) = fixture.holdProjectDelete(409)
        fixture.interceptThread("archive") { httpStatusResponse(400) }
        fixture.interceptThread("project") { request ->
            events +=
                24L to
                    chatEventWire(
                        id = request.commandEventId(),
                        seq = 24,
                        kind = "project_updated",
                        extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    )
            jsonResponse("""{"threadId":"$CHAT_PERSONAL","projectId":"$CHAT_PROJECT"}""")
        }
        startList()
        val inList = inListFeedback()
        val archiveError = hasText("Couldn’t complete “Archive chat”.") and inList
        val projectError = hasText(PROJECT_DELETE_FAILED) and inList
        releaseLatches(releaseDelete) {
            confirmProjectDelete()
            waitLatch(deleteStarted)
            text("Delete project?").assertDoesNotExist()

            chooseRowAction("Archive chat")
            waitOne(archiveError)

            releaseDelete.countDown()
            waitFor {
                val list = currentList() ?: return@waitFor false
                list.projectList.pendingDeletes.isEmpty() &&
                    list.projectList.deleteFeedback.singleOrNull()?.projectId == CHAT_PROJECT
            }
            node(archiveError).assertIsDisplayed()
            node(projectError).assertDoesNotExist()
            chooseRowAction("Move to project")
            node(hasText("Research") and inDialog()).performClick()
            waitFor { thread()?.projectId == CHAT_PROJECT }

            advance(FEEDBACK_TIMEOUT_MILLIS)
            node(projectError).assertIsDisplayed()
        }
    }

    @Test
    fun projectDeletionRegroupsChatsWithoutAdditionalSuccessFeedback() {
        val fixture = chatApp.fixture
        val deletionId = AtomicReference<String>()
        val chatReadAvailable = AtomicBoolean(false)
        val events = fixture.rowEventTail()
        val readChatEvents = fixture.events
        fixture.events = { request ->
            if (deletionId.get() != null && !chatReadAvailable.get()) httpStatusResponse(503)
            else readChatEvents(request)
        }
        fixture.projectEvents = { request ->
            val since = request.queryParam("sinceSeqId")?.toLong() ?: 0
            val id = deletionId.get()
            val tail =
                if (id == null || since >= 1) ""
                else projectEventJson(id, 1, CHAT_PROJECT, "deleted")
            jsonResponse("""{"events":[$tail],"hasMore":false}""")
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
            deletionId.set(request.commandEventId())
            httpStatusResponse(204)
        }
        startList()
        confirmProjectDelete()

        assertMissing(text("Delete project?"), text("Research"))
        waitFor {
            val state = currentList() ?: return@waitFor false
            state.projects.isEmpty() && state.projectList.pendingDeletes.isEmpty()
        }
        val deletionMessage = "Project deleted and its chats moved outside Projects."
        assertNull(checkNotNull(thread(CHAT_IN_PROJECT)).projectId)
        assertEquals(CHAT_PROJECT, confirmedThread(CHAT_IN_PROJECT)?.projectId)
        text("Project chat").assertIsDisplayed()
        text(deletionMessage).assertDoesNotExist()

        chatReadAvailable.set(true)
        refreshWorkspaceChats()
        waitFor {
            val state = currentList() ?: return@waitFor false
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
                chatEventWire(
                    id = "00000000-0000-4000-8000-${(seq + 1).toString().padStart(12, '0')}",
                    seq = seq + 1,
                    thread = id,
                    kind = "pinned",
                    extra = ",\"pinOrder\":\"$rank\"",
                ),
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
                    val body = request.jsonCommandBody()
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
        val lost = commands.last().jsonCommandBody()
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
                command.requestUrl?.pathSegments?.get(2) to
                    command.jsonCommandBody().str("pinOrder")
            },
        )
        assertEquals(3, commands.map { it.commandEventId() }.toSet().size)
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneProjectDeletionClearsOpenConversationSubtitleAndRestoresOnRollback() {
        val (deleteStarted, releaseDelete) = chatApp.fixture.holdProjectDelete(409)
        startList()
        text("Research").performClick()
        chatRow(CHAT_IN_PROJECT).performClick()
        waitFor { compose.onAllNodesWithText("Research").fetchSemanticsNodes().size == 2 }
        releaseLatches(releaseDelete) {
            confirmProjectDelete(node(hasText("Research") and inTag("chat_list")))
            waitLatch(deleteStarted)
            assertMissing(text("Delete project?"), text("Research"))
            assertNull(checkNotNull(thread(CHAT_IN_PROJECT)).projectId)
        }
        waitOne(hasText(PROJECT_DELETE_FAILED) and inListFeedback())
        waitFor { compose.onAllNodesWithText("Research").fetchSemanticsNodes().size == 2 }
        assertEquals(CHAT_PROJECT, thread(CHAT_IN_PROJECT)?.projectId)
    }
}

/** The projects' closing hairline with 8 dp above and below it. */
private val ProjectsDividerHeight = 16.5.dp
