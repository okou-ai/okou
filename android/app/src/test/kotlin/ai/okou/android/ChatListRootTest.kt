package ai.okou.android

import ai.okou.android.auth.SessionModel
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatListReadFailure
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.HistoryPhase
import ai.okou.android.core.ui.R as UiR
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
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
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
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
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
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal class ChatRenameFormRootTest : ChatListRootTestFixture() {
    @Test
    fun rejectedChatRenameKeepsEditingStateFromTheListAndConversation() = withKeyboardMode { app ->
        val requests = AtomicInteger()
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") {
            requests.incrementAndGet()
            httpStatusResponse(400)
        }
        startList()
        val editor = compose.onNode(hasSetTextAction() and hasContentDescription("New name"))
        val failure = "Couldn’t save. Your changes are kept."

        fun rejectRename(proposed: String) {
            text("Rename chat").performClick()
            val save = text("Save")
            save.assertIsNotEnabled()
            editor.performTextReplacement("   Personal chat  ")
            save.assertIsNotEnabled()
            editor.performTextReplacement(proposed)
            editor.performTextInputSelection(TextRange(2, 6))
            editor.assertIsFocused()
            save.performClick()
            waitOne(hasText(failure))
            editor.assertTextContains(proposed).assertIsFocused()
            assertEquals(TextRange(2, 6), editor.selectionRange())
            save.assertIsEnabled()
            compose.activityRule.scenario.recreate()
            editor.assertTextContains(proposed).assertIsFocused()
            assertEquals(TextRange(2, 6), editor.selectionRange())
            text("Cancel").performClick()
            text(failure).assertDoesNotExist()
        }

        val personal = chatRow()
        personal.focusAndPress(Key.Menu)
        rejectRename("Draft list title")
        personal.assertIsFocused()
        personal.performClick()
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

        project.performKeyInput { pressKey(Key.Menu) }
        text("Rename").performClick()
        editor.assertIsFocused()

        compose.activityRule.scenario.recreate()
        editor.assertIsFocused()
        text("Cancel").performClick()

        editor.assertDoesNotExist()
        project.assertIsFocused()
    }

    @Test
    fun chatRenameUsesTheLatestConfirmedNameWhileKeepingEditsAndSelection() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        startList()
        chooseRowAction("Rename chat")
        val editor = desc("New name")
        val save = text("Save")
        val saveBounds = save.bounds()
        text("Leading and trailing spaces are removed.").assertDoesNotExist()
        editor.performTextReplacement("")
        val required = app.getString(R.string.chat_rename_required)
        text(required, useUnmergedTree = true).assertIsDisplayed()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, required))
        save.assertIsNotEnabled()
        assertEquals(saveBounds, save.bounds())
        editor.performTextReplacement("Personal chat")

        fun publishTitle(sequence: Long, eventId: String, title: String) {
            events.add(
                sequence to chatEventWire(eventId, sequence, kind = "renamed", title = title),
            )
            refreshWorkspaceChats()
            awaitConfirmedTitle(title)
        }

        publishTitle(24, HISTORY_LAST_EVENT, "Remote title")
        editor.assertTextContains("Remote title").assertIsFocused()
        save.assertIsNotEnabled()

        editor.performTextReplacement("Personal chat")
        editor.performTextInputSelection(TextRange(1, 4))
        save.assertIsEnabled()
        publishTitle(25, "00000025-0000-4000-8000-000000000000", "Newer title")
        editor.assertTextContains("Personal chat").assertIsFocused()
        assertEquals(TextRange(1, 4), editor.selectionRange())
        save.assertIsEnabled()

        publishTitle(26, "00000026-0000-4000-8000-000000000000", "Personal chat")
        editor.assertTextContains("Personal chat")
        save.assertIsNotEnabled()

        editor.performTextReplacement("  Personal chat  ")
        save.assertIsNotEnabled()
        publishTitle(27, "00000027-0000-4000-8000-000000000000", "Final title")
        editor.assertTextContains("  Personal chat  ")
        save.assertIsEnabled()

        editor.performTextReplacement("Final title")
        save.assertIsNotEnabled()
        publishTitle(28, "00000028-0000-4000-8000-000000000000", "Settled title")
        editor.assertTextContains("Settled title")
        save.assertIsNotEnabled()
    }

    @Test
    fun lateCanonicalChatTitleKeepsNewEditsOpen() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") {
            httpStatusResponse(400)
        }
        startList()
        chooseRowAction("Rename chat")
        val editor = desc("New name")
        editor.performTextReplacement("First title")
        text("Save").performClick()
        waitOne(hasText("Couldn’t save. Your changes are kept."))

        editor.performTextReplacement("New draft")
        editor.performTextInputSelection(TextRange(0, 3))
        events.add(
            24L to chatEventWire(HISTORY_LAST_EVENT, 24, kind = "renamed", title = "First title"),
        )
        refreshWorkspaceChats()
        awaitConfirmedTitle("First title")

        editor.assertTextContains("New draft").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        text("Save").assertIsEnabled()
    }

    @Test
    fun renamingFromTheConversationShowsTheConfirmedTitleWithoutASnackbar() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
            val body = request.jsonCommandBody()
            val id = body.getValue("eventId").jsonPrimitive.content
            val title = body.getValue("title").jsonPrimitive.content
            events += 24L to chatEventWire(id, 24, CHAT_PERSONAL, "renamed", title = title)
            httpStatusResponse(204)
        }
        startList()
        chatRow().performClick()
        openChatAction("Rename chat")
        val editor = desc("New name")
        editor.performTextReplacement("Renamed conversation")
        text("Save").performClick()

        waitOne(hasText("Renamed conversation") and !hasSetTextAction())
        editor.assertDoesNotExist()
        text("Renamed conversation").assertIsDisplayed()
        text("Chat title saved").assertDoesNotExist()
    }

    @Test
    fun chatRenameClosesWhenItsEventArrivesWithALaterTitle() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        val submittedId = AtomicReference<String>()
        val releaseWrite = CountDownLatch(1)
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
            submittedId.set(request.commandEventId())
            releaseWrite.await()
            httpStatusResponse(204)
        }
        startList()

        releaseLatches(releaseWrite) {
            val row = chatRow()
            chooseRowAction("Rename chat")
            val editor = desc("New name")
            editor.performTextReplacement("Submitted title")
            text("Save").performClick()
            waitFor { submittedId.get() != null }
            events.addAll(
                listOf(
                    24L to
                        chatEventWire(
                            checkNotNull(submittedId.get()),
                            24,
                            kind = "renamed",
                            title = "Submitted title",
                        ),
                    25L to
                        chatEventWire(
                            HISTORY_LAST_EVENT,
                            25,
                            kind = "renamed",
                            title = "Newer title",
                        ),
                ),
            )
            refreshWorkspaceChats()
            awaitConfirmedTitle("Newer title")

            editor.assertDoesNotExist()
            row.assert(hasText("Newer title"))
            text("Chat title saved").assertDoesNotExist()
            chooseRowAction("Rename chat")
            editor.assertTextContains("Newer title")
            val _ = text("Save").assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h892dp")
    fun ambiguousChatRenameReportsFailureForANewerDraftAndRestoresSave() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        val firstEvent = AtomicReference<String>()
        val releaseFirstWrite = CountDownLatch(1)
        val requests = AtomicInteger()
        val reads = AtomicInteger()
        val readEvents = app.fixture.events
        app.fixture.events = { request ->
            reads.incrementAndGet()
            readEvents(request)
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
            val body = request.jsonCommandBody()
            val name = body.getValue("title").jsonPrimitive.content
            val id = body.getValue("eventId").jsonPrimitive.content
            if (requests.incrementAndGet() == 1) {
                check(name == "Design notes")
                firstEvent.set(id)
                releaseFirstWrite.await()
                httpStatusResponse(503)
            } else {
                check(name == "New draft")
                check(id != firstEvent.get())
                events.add(26L to chatEventWire(id, 26, CHAT_PERSONAL, "renamed", title = name))
                httpStatusResponse(204)
            }
        }
        startList()
        chooseRowAction("Rename chat")
        val editor = desc("New name")
        editor.assertWidthIsEqualTo(608.dp)
        val bounds = editor.bounds()
        assertTrue(bounds.bottom - bounds.top >= 56.dp)
        editor.performTextReplacement("   Design notes  ")
        val selection = TextRange(3, 9)
        editor.performTextInputSelection(selection)
        val save = text("Save")
        val saveBounds = save.bounds()
        val beforeSave = reads.get()
        releaseLatches(releaseFirstWrite) {
            save.performClick()
            waitFor { firstEvent.get() != null }
            text("Saving…").assertIsNotEnabled()
            editor.performTextReplacement("New draft")
            editor.performTextInputSelection(selection)
        }
        val failure = "Couldn’t save. Your changes are kept."
        waitOne(hasText(failure, substring = false))
        editor.assertTextContains("New draft")
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, failure))
        assertEquals(selection, editor.selectionRange())
        assertEquals(saveBounds, save.assertIsEnabled().bounds())
        assertEquals(beforeSave, reads.get())
        assertEquals(
            "Personal chat",
            currentList()?.threads?.first { it.id == CHAT_PERSONAL }?.title,
        )

        compose.activityRule.scenario.recreate()
        waitOne(hasText(failure, substring = false))
        editor.assertTextContains("New draft").assertIsFocused()
        events.addAll(
            listOf(
                24L to
                    chatEventWire(
                        checkNotNull(firstEvent.get()),
                        24,
                        CHAT_PERSONAL,
                        "renamed",
                        title = "Design notes",
                    ),
                25L to
                    chatEventWire(HISTORY_LAST_EVENT, 25, kind = "renamed", title = "Remote title"),
            ),
        )
        refreshWorkspaceChats()
        awaitConfirmedTitle("Remote title")
        editor.assertTextContains("New draft")
        text(failure).assertDoesNotExist()
        text("Chat title saved").assertDoesNotExist()
        save.assertIsEnabled().performClick()
        waitOne(hasTestTag("chat_$CHAT_PERSONAL") and hasText("New draft"))
        editor.assertDoesNotExist()
        text("New draft").assertIsDisplayed()
        text("Chat title saved").assertDoesNotExist()
        assertEquals(2, requests.get())
    }

    @Test
    fun renameReceiptKeepsTheOldTitleWhenReenteredWhileSaving() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        val releaseWrite = CountDownLatch(1)
        val started = CountDownLatch(1)
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
            val id = request.commandEventId()
            started.countDown()
            releaseWrite.await()
            events.add(
                24L to chatEventWire(id, 24, CHAT_PERSONAL, "renamed", title = "Submitted title"),
            )
            httpStatusResponse(204)
        }
        startList()
        chooseRowAction("Rename chat")
        val editor = desc("New name")
        val save = text("Save")
        editor.performTextReplacement("Submitted title")
        releaseLatches(releaseWrite) {
            save.performClick()
            waitFor { started.count == 0L }
            text("Saving…").assertIsNotEnabled()
            editor.performTextReplacement("Personal chat")
            editor.performTextInputSelection(TextRange(0, 3))
            val _ = editor.assertTextContains("Personal chat").assertIsFocused()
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
        chooseRowAction("Rename chat")
        desc("New name").assertIsDisplayed()
        text("Save").assertIsDisplayed()
        text("Cancel").assertIsDisplayed()
        desc("Back").assertIsDisplayed().performClick()
        desc("New name").assertDoesNotExist()
        chatRow().assertIsDisplayed()
    }
}

internal abstract class ChatListRootTestFixture {
    protected val animationScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = animationScale.floatValue
        }

    @get:Rule val compose = createAndroidComposeRule<MainActivity>(ComposeUiTestConfig(motion))
    private var chatJob: Job? = null

    internal val chatApp: ChatListApplication
        get() = compose.activity.application as ChatListApplication

    private fun sessionReady() =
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
        compose.onNodeWithContentDescription("Chats").assertExists()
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
        compose.onNodeWithTag("chat_list").performScrollToNode(project)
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

private fun inTag(tag: String) = hasAnyAncestor(hasTestTag(tag))

private fun SemanticsNodeInteraction.longPress(): SemanticsNodeInteraction = performTouchInput {
    longClick()
}

private fun SemanticsNodeInteraction.focusAndPress(key: Key): SemanticsNodeInteraction {
    performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
    return performKeyInput { pressKey(key) }
}

private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

private fun SemanticsNodeInteraction.selectionRange(): TextRange =
    fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

private fun RecordedRequest.commandEventId() =
    Json.parseToJsonElement(body.clone().readUtf8())
        .jsonObject
        .getValue("eventId")
        .jsonPrimitive
        .content

private inline fun ChatListRootTestFixture.withKeyboardMode(
    recreate: Boolean = true,
    block: (ChatListApplication) -> Unit,
) = compose.withKeyboardInput(recreate) { block(chatApp) }

private inline fun ChatListRootTestFixture.withManualClock(block: () -> Unit) =
    compose.runWithManualClock(block)

private fun ChatListRootTestFixture.tag(tag: String, useUnmergedTree: Boolean = false) =
    compose.onNodeWithTag(tag, useUnmergedTree = useUnmergedTree)

private fun ChatListRootTestFixture.text(
    text: String,
    substring: Boolean = false,
    useUnmergedTree: Boolean = false,
) = compose.onNodeWithText(text, substring = substring, useUnmergedTree = useUnmergedTree)

private fun ChatListRootTestFixture.desc(label: String, substring: Boolean = false) =
    compose.onNodeWithContentDescription(label, substring = substring)

private fun ChatListRootTestFixture.clickBack() {
    desc("Back").performClick()
}

private fun ChatListRootTestFixture.scrollListTo(matcher: SemanticsMatcher) {
    tag("chat_list").performScrollToNode(matcher)
}

private fun ChatListRootTestFixture.chooseRowAction(label: String, id: String = CHAT_PERSONAL) {
    chatRow(id).longPress()
    text(label).performClick()
}

private fun ChatListRootTestFixture.confirmProjectDelete(
    trigger: SemanticsNodeInteraction = text("Research"),
    viaSecondaryClick: Boolean = false,
) {
    if (viaSecondaryClick) trigger.performMouseInput { click(button = MouseButton.Secondary) }
    else trigger.longPress()
    text("Delete Project").performClick()
    text("Delete Project?").assertIsDisplayed()
    text("Delete Project").performClick()
}

private fun ChatListRootTestFixture.awaitConfirmedTitle(title: String, id: String = CHAT_PERSONAL) =
    waitFor {
        currentList()?.confirmedThreads?.any { it.id == id && it.title == title } == true
    }

private fun ChatListRootTestFixture.awaitHistoryPhase(phase: HistoryPhase) {
    val history = readySession().chats.history
    waitFor { compose.runOnIdle { history.uiState.value.phase == phase } }
}

private fun ChatListRootTestFixture.pressSystemBack() {
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
}

private fun ChatListRootTestFixture.openFilter(label: String) {
    desc("Filter").performClick()
    text(label).performClick()
}

private fun ChatListRootTestFixture.openChatAction(label: String) {
    desc("Chat actions").performClick()
    text(label).performClick()
}

private fun ChatListRootTestFixture.openWorkspaceSearch(
    type: String? = null,
    query: String? = null,
) {
    desc("Search workspace").performClick()
    if (type != null) tag("search_type_$type").performClick()
    if (query != null) tag("chat_search_query").performTextInput(query)
}

private fun ChatListRootTestFixture.chatRow(id: String = CHAT_PERSONAL) = tag("chat_$id")

private fun ChatListRootTestFixture.waitFor(
    timeoutMillis: Long = 10_000,
    condition: () -> Boolean,
) = compose.waitUntil(timeoutMillis, condition)

private fun ChatListRootTestFixture.waitOne(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 10_000,
) = compose.waitUntilExactlyOneExists(matcher, timeoutMillis)

private fun ChatListRootTestFixture.waitAny(
    matcher: SemanticsMatcher,
    timeoutMillis: Long = 10_000,
) =
    compose.waitUntil(timeoutMillis) {
        compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
    }

private fun ChatListRootTestFixture.waitAnyText(
    text: String,
    substring: Boolean = false,
    timeoutMillis: Long = 10_000,
) =
    compose.waitUntil(timeoutMillis) {
        compose.onAllNodesWithText(text, substring = substring).fetchSemanticsNodes().isNotEmpty()
    }

private fun ChatListApiFixture.setInitialEvents(events: String) {
    this.events = { request ->
        val rows = if (request.requestUrl?.queryParameter("sinceSeqId") == null) events else ""
        jsonResponse("""{"events":[$rows],"hasMore":false}""")
    }
}

private fun ChatListApiFixture.setInitialEvents(events: List<String>) =
    setInitialEvents(events.joinToString(","))

private fun ChatListApiFixture.setEmptyCatchUp() {
    historyCatchUp = { jsonResponse("""{"events":{},"notFoundThreads":[]}""") }
}

private fun ChatListApiFixture.interceptCommand(
    path: String,
    method: String? = null,
    handler: (RecordedRequest) -> MockResponse?,
) {
    val previous = commandResponse
    commandResponse = { request ->
        if (
            request.requestUrl?.encodedPath == path && (method == null || request.method == method)
        ) {
            handler(request)
        } else previous(request)
    }
}

private fun ChatListApiFixture.holdProjectDelete(
    code: Int,
    retryAfter: String? = null,
    onHit: (RecordedRequest) -> Unit = {},
): Pair<CountDownLatch, CountDownLatch> {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)
    interceptCommand("/api/projects/$CHAT_PROJECT", method = "DELETE") { request ->
        onHit(request)
        started.countDown()
        release.await()
        httpStatusResponse(code, retryAfter)
    }
    return started to release
}

private fun ChatListApiFixture.interceptThreadHistory(
    threadId: String = CHAT_PERSONAL,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse) -> MockResponse,
) {
    val previous = historyRows
    historyRows = { request ->
        if (request.requestUrl?.pathSegments?.getOrNull(2) == threadId) handler(request, previous)
        else previous(request)
    }
}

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

private fun ChatListApiFixture.installArchiveCommands(
    threadId: String = CHAT_PERSONAL,
    extra: MutableList<Pair<Long, String>>.(RecordedRequest) -> MockResponse? = { null },
): MutableList<Pair<Long, String>> {
    val events = rowEventTail()
    commandResponse = { request ->
        when (request.requestUrl?.encodedPath) {
            "/api/chat-threads/$threadId/archive" -> {
                events.add(24L to request.rowEvent(24, threadId, "archived"))
                httpStatusResponse(204)
            }
            "/api/chat-threads/$threadId/unarchive" -> {
                events.add(25L to request.rowEvent(25, threadId, "unarchived"))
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

private fun searchMessageResponse(
    content: String,
    ranges: List<Pair<Int, Int>>,
    role: String = "assistant",
    seqId: Int = 23,
    agentName: String? = "Okou",
): MockResponse {
    val agent = agentName?.let { """"agentName":"$it",""" }.orEmpty()
    val rangeJson = ranges.joinToString(",") { (s, e) -> """{"start":$s,"end":$e}""" }
    return jsonResponse(
        """{"results":[{"chatThreadId":"$CHAT_PERSONAL",$agent"matchedMessage":{"chatThreadId":"$CHAT_PERSONAL","role":"$role","content":${JsonPrimitive(content)},"createdAt":"$CHAT_DATE","seqId":$seqId,"runId":"$HISTORY_RUN"},"matchedRanges":[$rangeJson]}]}""",
    )
}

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
        val newChat = compose.onNode(hasText("New chat") and hasClickAction())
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
        compose.onNode(editor).performTextInput("Draft")
        assertAligned()
    }

    @Test
    fun openedChatsDraftReadUpdatesTheMarkerAfterAnOlderIndex() {
        val webDraft = "Draft saved on Web"
        val app = startList()
        waitFor { currentList()?.draftThreadIds?.isEmpty() == true }

        val row = hasTestTag("chat_$CHAT_PERSONAL")
        val glyph =
            compose.onNode(
                hasTestTag("chat_draft_icon") and hasAnyAncestor(row),
                useUnmergedTree = true,
            )
        glyph.assertDoesNotExist()
        app.fixture.setThreadDraft(CHAT_PERSONAL, webDraft)
        compose.onNode(row).performClick().assertIsSelected()
        waitOne(hasTestTag("message_input") and hasSetTextAction() and hasText(webDraft))
        glyph.assertIsDisplayed()
    }

    @Test
    fun draftMarkerAppearsBesideTheTitleAndKeepsTheActivityState() {
        val app = chatApp
        app.fixture.setThreadDraft(CHAT_PERSONAL, "Existing draft")
        val releaseIndex = CountDownLatch(1)
        app.fixture.draftIndex = {
            releaseIndex.await()
            jsonResponse("""{"draftThreadIds":["$CHAT_PERSONAL"]}""")
        }
        val rowTag = hasTestTag("chat_$CHAT_PERSONAL")
        val row = compose.onNode(rowTag)
        val title =
            compose.onNode(
                hasText("Personal chat") and hasAnyAncestor(rowTag),
                useUnmergedTree = true,
            )
        val glyph =
            compose.onNode(
                hasTestTag("chat_draft_icon") and hasAnyAncestor(rowTag),
                useUnmergedTree = true,
            )
        releaseLatches(releaseIndex) {
            startList()
            glyph.assertDoesNotExist()
            val before = title.bounds()
            val rowBounds = row.bounds()
            assertEquals(16.dp, before.left - rowBounds.left)
            assertEquals(56.dp, rowBounds.bottom - rowBounds.top)
            val activity = row.fetchSemanticsNode().config[SemanticsProperties.StateDescription]

            releaseIndex.countDown()
            waitFor { currentList()?.draftThreadIds == setOf(CHAT_PERSONAL) }
            row.performClick().assertIsSelected()
            val icon = glyph.bounds()
            val marked = title.bounds()
            assertEquals(18.dp, icon.right - icon.left)
            assertEquals(8.dp, marked.left - icon.right)
            assertEquals(26.dp, marked.left - before.left)
            assertEquals(rowBounds, row.bounds())
            assertEquals(
                "$activity, Has draft",
                row.fetchSemanticsNode().config[SemanticsProperties.StateDescription],
            )

            val editor = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
            waitOne(hasTestTag("message_input") and hasSetTextAction())
            editor.performTextInput("A local draft")
            editor.performTextReplacement("")
            glyph.assertDoesNotExist()
            assertEquals(before.left, title.bounds().left)
            assertEquals(
                activity,
                row.fetchSemanticsNode().config[SemanticsProperties.StateDescription],
            )
            editor.performTextInput("A local draft")
            val _ = glyph.assertExists()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class ChatListRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun inPlaceRowMenuActionReturnsFocusToItsKeyboardTrigger() = withKeyboardMode {
        startList()
        val target = hasTestTag("chat_$CHAT_PERSONAL")
        scrollListTo(target)
        val row = compose.onNode(target)
        row.focusAndPress(Key.Menu)
        text("Pin chat").performClick()
        row.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun projectKeepsItsTitleBoundsAndKeyboardFocusWhenItsStatusRefreshes() =
        withKeyboardMode { app ->
            val name = "Research notes and interview summaries for the next product planning review"
            app.fixture.projects = {
                jsonResponse(
                    """{"projects":[{"id":"$CHAT_PROJECT","name":"$name","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}],"latestEventId":null,"latestSeqId":0}""",
                )
            }
            val running = AtomicBoolean(false)
            app.fixture.indicators = {
                if (running.get())
                    jsonResponse("""{"threads":{"$CHAT_IN_PROJECT":"active"},"unreadAt":{}}""")
                else unreadIndicatorsResponse(null)
            }
            startList()
            val project = text(name)
            val title = text(name, useUnmergedTree = true)
            project.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val before = title.bounds()
            val header = project.bounds()
            assertEquals(56f, (header.bottom - header.top).value, 1f)

            running.set(true)
            (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(indicators = true))
            waitOne(hasText(name) and stateDesc("Active 1"))
            project.assertIsFocused()
            assertEquals(before, title.bounds())
            assertEquals(header, project.bounds())
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun projectToggleReflowsFollowingRowsWhileKeepingItsKeyboardFocus() = withKeyboardMode {
        startList()
        val expansion = readySession().projectExpansion
        waitFor { expansion.state.value.expandedIds != null }
        val heading = hasText("Research")
        val project = compose.onNode(heading)
        val followingChat = chatRow()
        project.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val header = project.bounds()
        val collapsedTop = followingChat.bounds().top
        assertEquals(header.bottom, collapsedTop)
        withManualClock {
            fun toggle(key: Key, newAction: SemanticsPropertyKey<*>) {
                project.performKeyInput { pressKey(key) }
                val updated = heading.and(SemanticsMatcher.keyIsDefined(newAction))
                waitFor {
                    compose.mainClock.advanceTimeByFrame()
                    compose.onAllNodes(updated).fetchSemanticsNodes().isNotEmpty()
                }
                compose.mainClock.advanceTimeBy(64)
                project.assertIsFocused()
                assertEquals(header, project.bounds())
            }

            toggle(Key.Enter, SemanticsActions.Collapse)
            val openingTop = followingChat.bounds().top
            compose.mainClock.advanceTimeBy(250)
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
            compose.mainClock.advanceTimeBy(250)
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
            waitFor { compose.runOnIdle { entered.count == 0L } }
            desc("Chats").assertExists()
            assertEquals(0, app.fixture.readRequests.get())
            val chats = readySession().chats
            scrollListTo(hasText("Personal chat"))
            text("Personal chat").performClick()
            awaitHistoryPhase(HistoryPhase.Ready)
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            text("Native history", substring = true).assertExists()
            compose.openChatListSettings()
            text("Display mode").assertExists()
            release.countDown()
            waitFor {
                compose.runOnIdle { chats.warming.state.value.phase == ChatReadPhase.Failed }
            }
            text("Display mode").assertExists()
            clickBack()
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            val _ = text("Native history", substring = true).assertExists()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
            waitOne(hasText("Native history", substring = true), 5_000)
            waitFor(5_000) { compose.runOnIdle { app.fixture.readRequests.get() == 1 } }
            tag("chat_list").assertDoesNotExist()
            clickBack()
            text("No unread chats").assertIsDisplayed()
            row.assertDoesNotExist()

            failed.countDown()
            waitOne(hasTestTag("chat_$CHAT_IN_PROJECT"), 5_000)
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
            unreadIndicatorsResponse(if (pendingRead.get()) CHAT_IN_PROJECT else null)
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
            startList()
            val unreadCount = stateDesc("Unread 1")
            val project =
                compose.onNode(hasText("Research") and inTag("chat_list")).assert(unreadCount)
            setResearchExpanded(true)
            scrollListTo(hasText("Project chat"))
            text("Project chat").performClick()
            waitFor { compose.runOnIdle { historyRequested.count == 0L } }
            tag("conversation").assertExists()
            val loadingLabel = app.getString(R.string.history_loading)
            compose.mainClock.advanceTimeBy(160)
            waitOne(hasContentDescription(loadingLabel), 5_000)
            compose.openChatListSettings()
            text("Display mode").assertExists()
            gate.countDown()
            val chats = readySession().chats
            val model = chats.history
            waitFor { compose.runOnIdle { model.uiState.value.phase != HistoryPhase.Loading } }
            assertEquals(
                model.uiState.value.toString(),
                HistoryPhase.Ready,
                model.uiState.value.phase,
            )
            assertEquals(0, app.fixture.readRequests.get())
            clickBack()
            tag("conversation").performScrollToNode(hasText("Native history", substring = true))
            text("Native history", substring = true).assertExists()
            waitFor { compose.runOnIdle { app.fixture.readRequests.get() >= 1 } }
            assertEquals(1, app.fixture.readRequests.get())
            val unread = stateDesc("Unread")
            val projectChat = chatRow(CHAT_IN_PROJECT)
            projectChat.assertIsDisplayed().assert(!unread)
            setResearchExpanded(false)
            project.assert(!unreadCount)
            projectChat.assertDoesNotExist()
            setResearchExpanded(true)
            projectChat.assertExists()
            receiptGate.countDown()
            waitFor {
                compose.runOnIdle {
                    chats.uiState.value.indicatorsPhase == ChatReadPhase.Ready &&
                        chats.uiState.value.indicators?.threads?.isEmpty() == true
                }
            }
            assertTrue(indicatorReads.get() >= 2)
            // Returning from Settings starts a history read. Finish it before installing the
            // gate for a distinct explicit refresh, which otherwise coalesces with that read.
            awaitHistoryPhase(HistoryPhase.Ready)
            tag("conversation").performScrollToIndex(1)
            val message = text("Hello history")
            val input = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
            val messageBounds = message.bounds()
            val inputBounds = input.bounds()
            val refreshRequested = CountDownLatch(1)
            fixture.historyRows = { request ->
                refreshRequested.countDown()
                refreshGate.await()
                rowsResponse(request)
            }
            compose.runOnIdle { model.refresh() }
            waitFor { refreshRequested.count == 0L }
            compose.mainClock.advanceTimeBy(300)
            desc(loadingLabel).assertDoesNotExist()
            assertEquals(messageBounds, message.bounds())
            assertEquals(inputBounds, input.bounds())
            refreshGate.countDown()
            waitFor { compose.runOnIdle { model.uiState.value.phase != HistoryPhase.Loading } }
            assertEquals(
                model.uiState.value.toString(),
                HistoryPhase.Ready,
                model.uiState.value.phase,
            )
            assertEquals(messageBounds, message.bounds())
            assertEquals(inputBounds, input.bounds())
            tag("conversation").assertExists()
            tag("chat_list").assertExists()
        } finally {
            gate.countDown()
            refreshGate.countDown()
            receiptGate.countDown()
            fixture.historyRows = rowsResponse
            fixture.historySnapshot = snapshotResponse
            fixture.historyCatchUp = catchUpResponse
            fixture.historyMarkRead = markReadResponse
        }
    }

    @Test
    fun unavailableProjectsDoNotRevokeTheWorkspaceOrHideAuthorizedOutsideChats() {
        val app = chatApp
        app.fixture.projects = {
            jsonResponse("""{"error":{"code":"NOT_FOUND","message":"Project not found"}}""")
                .setResponseCode(404)
        }
        app.responseGate.countDown()
        waitAnyText("Project information is temporarily unavailable.")
        awaitListAndNames()
        compose
            .onNode(
                hasText("Project information is temporarily unavailable.") and
                    inTag("chat_list_feedback"),
            )
            .assertIsDisplayed()
        scrollListTo(hasText("Personal chat"))
        text("Personal chat").assertExists()
        compose.openChatListSettings()
        text("Display mode").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
            val projectChat = text("Startup chat 160")
            projectChat.assertIsDisplayed()
            val projectInset = projectChat.fetchSemanticsNode().boundsInRoot.left
            text("Research").assertDoesNotExist()

            // The header will replace 160 rows, taking the anchor outside Compose's key window.
            list.performScrollToIndex(165)
            list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 12f)) }
            val anchor = text("Startup chat 185")
            anchor.assertIsDisplayed()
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
            compose.mainClock.advanceTimeBy(280)
            desc(app.getString(R.string.chat_loading)).assertIsDisplayed()
            text(app.getString(UiR.string.chat_list_first_load_failed)).assertDoesNotExist()
            tag("chat_search").assertExists()
            shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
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
        text("Personal chat").performClick()
        waitOne(hasText("Hello history"))
        val history = readySession().chats.history
        awaitHistoryPhase(HistoryPhase.Ready)
        val timeline = tag("conversation")
        val composer = tag("chat_composer")
        val reply = text("Hello history")
        val timelineBounds = timeline.bounds()
        val composerBounds = composer.bounds()
        val replyBounds = reply.bounds()
        val sync = hasContentDescription(compose.activity.getString(R.string.history_syncing))
        val successfulRows = app.fixture.historyRows
        app.fixture.historyRows = { httpStatusResponse(503) }
        try {
            compose.runOnIdle { history.refresh() }
            for (failures in 1..3) {
                waitFor(5_000) {
                    compose.runOnIdle {
                        history.uiState.value.consecutiveReadFailures >= failures
                    }
                }
                if (failures < 3) {
                    compose.onNode(sync).assertDoesNotExist()
                    shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
                }
            }

            compose.onNode(sync).assertIsDisplayed()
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
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        compose.waitUntilDoesNotExist(sync, 5_000)
        assertEquals(replyBounds, reply.bounds())
        assertEquals(composerBounds, composer.bounds())
    }

    @Test
    fun heldTransportKeepsNavigationAndRestoresTheListWithProjectStatus() {
        desc("Chats").assertExists()
        val skeleton = desc("Loading chats…")
        waitOne(hasContentDescription("Loading chats…"), 5_000)
        skeleton.assertExists()
        desc("Switch workspace", substring = true).performClick()
        text("Workspace B").assertExists()
        compose.onNode(hasText("Workspace A") and isSelectable()).assertIsSelected().performClick()
        compose.openChatListSettings()
        text("Display mode").assertExists()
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
        scrollListTo(hasText("Research"))
        text("Research").assert(projectUnreadCount)
        assertProjectWeight(FontWeight.SemiBold)
        text("Project chat").assertDoesNotExist()
        setResearchExpanded(true)
        assertProjectWeight(FontWeight.Normal)
        scrollListTo(hasText("Project chat"))
        waitAny(hasText("Project chat").and(unread))
        text("Project chat").assert(unread)
        setResearchExpanded(false)
        text("Research").assert(projectUnreadCount)
        assertProjectWeight(FontWeight.SemiBold)
        text("Project chat").assertDoesNotExist()
        tag("chat_list").performScrollToIndex(0)
        openFilter("Archived")
        scrollListTo(hasText("No archived chats"))
        text("No archived chats").assertExists()
        compose.activityRule.scenario.recreate()
        awaitListAndNames()
        scrollListTo(hasText("No archived chats"))
        text("No archived chats").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aTerminalRefreshNotifiesOnceAndKeepsAnEmptyFilterVisible() {
        val app = startList()
        openFilter("Archived")
        val empty = text("No archived chats")
        val emptyBounds = empty.bounds()
        val notice = compose.activity.getString(R.string.chat_search_saved_chats)
        val normalEvents = app.fixture.events

        app.fixture.events = { httpStatusResponse(503) }
        refreshWorkspaceChats()

        waitFor { currentList()?.listPhase == ChatReadPhase.Failed }
        tag("chat_filter_heading").assert(hasText("Archived"))
        empty.assertExists()
        text(notice).assertDoesNotExist()
        desc("Syncing chats…").assertDoesNotExist()

        app.fixture.events = { httpStatusResponse(400) }
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        waitOne(hasText(notice))
        assertEquals(emptyBounds, empty.bounds())
        tag("chat_list_first_read_status").assertDoesNotExist()

        app.fixture.events = normalEvents
        refreshWorkspaceChats()
        compose.waitUntilDoesNotExist(hasText(notice), 10_000)
        assertEquals(emptyBounds, empty.bounds())

        app.fixture.events = { httpStatusResponse(400) }
        refreshWorkspaceChats()
        waitOne(hasText(notice))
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
        val top = row.fetchSemanticsNode().boundsInRoot.top
        openFilter("Archived")
        tag("chat_filter_heading").assert(hasText("Archived"))
        text("No archived chats").assertIsDisplayed()
        text("Back to Inbox").focusAndPress(Key.Enter)
        list.assertIsFocused()
        row.assertIsDisplayed()
        assertEquals(top, row.fetchSemanticsNode().boundsInRoot.top)
    }

    private fun awaitIndicatorRetryProgress() {
        val mainLooper = shadowOf(Looper.getMainLooper())
        waitFor {
            mainLooper.idleFor(3, TimeUnit.SECONDS)
            currentList()?.indicatorsRetryProgressVisible == true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun initialUnreadKeepsItsSkeletonThroughTemporaryFailuresAndRecoversAutomatically() {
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
            val loading = compose.activity.getString(R.string.chat_loading)
            waitOne(hasContentDescription(loading))
            val skeleton = desc(loading)
            val loadingBounds = skeleton.bounds()
            val toolbarBounds = filter.bounds()

            firstRead.countDown()
            awaitIndicatorRetryProgress()
            assertEquals(3, attempts.get())
            assertEquals(loadingBounds, skeleton.bounds())
            desc(compose.activity.getString(R.string.chat_syncing)).assertDoesNotExist()
            tag("chat_list_first_read_status").assertDoesNotExist()
            text("No unread chats").assertDoesNotExist()
            assertEquals(toolbarBounds, filter.bounds())

            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            awaitListAndNames()
            assertEquals(4, attempts.get())
            skeleton.assertDoesNotExist()
            setResearchExpanded(true)
            val _ = text("Project chat").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun indicatorRetriesStayQuietAndTerminalFailureKeepsTheConfirmedFilter() {
        val app = startList()
        app.fixture.indicators = { httpStatusResponse(503) }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(indicators = true))
        awaitIndicatorRetryProgress()

        val refreshFailure = text(compose.activity.getString(R.string.chat_refresh_failed))
        val syncBar = desc(compose.activity.getString(R.string.chat_syncing))
        text("Personal chat").assertIsDisplayed()
        refreshFailure.assertDoesNotExist()
        syncBar.assertDoesNotExist()

        openFilter("Archived")
        val empty = text("No archived chats")
        empty.assertIsDisplayed()
        val before = empty.bounds()
        refreshFailure.assertDoesNotExist()
        syncBar.assertDoesNotExist()

        app.fixture.indicators = { httpStatusResponse(400) }
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        val message = compose.activity.getString(R.string.chat_refresh_failed)
        waitOne(hasText(message))
        assertEquals(before, empty.bounds())
        val feedback = tag("chat_list_feedback").bounds()
        assertTrue(refreshFailure.bounds().top > empty.bounds().bottom)
        assertTrue(feedback.top > empty.bounds().bottom)
        text("Back to Inbox").performClick()
        compose.waitUntilDoesNotExist(hasText(message), 10_000)
        text("Personal chat").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun definitiveInitialUnreadFailureReplacesTheSkeletonInPlace() {
        val app = chatApp
        val firstRead = CountDownLatch(1)
        app.fixture.indicators = {
            firstRead.await()
            httpStatusResponse(400)
        }
        val loadFailure = "Couldn’t load"
        val filter = desc("Filter")
        releaseLatches(firstRead) {
            app.responseGate.countDown()
            waitFor { currentList()?.confirmedAt != null }
            text("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = compose.activity.getString(R.string.chat_loading)
            waitOne(hasContentDescription(loading))
            text(loadFailure).assertDoesNotExist()
            val toolbarBounds = filter.bounds()
            val heading = tag("chat_filter_heading").bounds()

            firstRead.countDown()
            awaitListAndNames()
            val status = text(loadFailure)
            val illustration = tag("content-read-failure-illustration")
            status.assertIsDisplayed()
            illustration.assertIsDisplayed().assertWidthIsEqualTo(160.dp)
            desc(loading).assertDoesNotExist()
            text("No unread chats").assertDoesNotExist()
            text("Try again").assertDoesNotExist()
            text(app.getString(R.string.chat_refresh_failed)).assertDoesNotExist()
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
            val style = status.textLayoutResult().layoutInput.style
            assertEquals(16.sp, style.fontSize)
            assertEquals(24.sp, style.lineHeight)
            assertEquals(FontWeight.Medium, style.fontWeight)
            assertEquals(toolbarBounds, filter.bounds())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
        waitOne(hasText(message))
        text(message).assertIsDisplayed()
        assertEquals(before, row.bounds())
        tag("chat_list_feedback").assertIsDisplayed()

        app.fixture.projectEvents = healthyProjects
        refreshWorkspaceChats()
        compose.waitUntilDoesNotExist(hasText(message), 10_000)
        assertEquals(before, row.bounds())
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
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class ChatConversationLinkRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unavailableLinkTemporarilyReplacesConversationUndo() {
        val app = chatApp
        app.fixture.historyReply =
            "[Unavailable conversation](/chats/aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa)"
        app.fixture.installArchiveCommands()
        startList()
        chatRow().performClick()
        awaitInlineLink("Unavailable conversation")
        openChatAction("Archive chat")
        val feedback = inTag("conversation_feedback")
        val undo = hasText("Undo") and feedback
        waitOne(undo and isEnabled())

        text("Unavailable conversation", substring = true).performFirstLinkClick()
        val unavailable = hasText("This conversation link is unavailable.") and feedback
        waitOne(unavailable)
        compose.onNode(unavailable).assertIsDisplayed()
        compose.onNode(undo).assertDoesNotExist()
        withKeyboardMode(recreate = false) {
            val timeline = tag("conversation")
            timeline.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            timeline.assertIsFocused()
            compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
            compose.onNode(undo and isEnabled()).assertIsDisplayed()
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
                text("Personal chat").performClick()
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
                val editor = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
                editor.performTextInput("Source draft")
                val sourceBounds = source.bounds()
                link.focusAndPress(Key.Enter)
                val destination = hasText("Project chat") and !inTag("chat_list")
                waitOne(destination)
                waitFor { destinationRequested.count == 0L }
                tag("conversation_find_hit").assertDoesNotExist()

                compose.activityRule.scenario.recreate()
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
                text("This conversation link is unavailable.").assertIsDisplayed()
                val _ = editor.assertTextContains("Source draft")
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
                historyEventWire(
                    UUID.nameUUIDFromBytes("$runId-completed".toByteArray()).toString(),
                    seq + 1,
                    type = "run.completed",
                    payload = "null",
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
                historyEventWire(
                    originRun,
                    1,
                    CHAT_IN_PROJECT,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Target run input"}]}}""",
                    run = originRun,
                ),
                historyEventWire(
                    "a2251dc3-7777-4777-8777-777777777777",
                    2,
                    CHAT_IN_PROJECT,
                    "run.completed",
                    payload = "null",
                    run = originRun,
                ),
                historyEventWire(
                    HISTORY_LAST_EVENT,
                    3,
                    CHAT_IN_PROJECT,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Another run input"}]}}""",
                ),
            ),
        )
        startList()
        text("Personal chat").performClick()
        val sourceTag = "trigger_source_$first"
        waitOne(hasTestTag(sourceTag))
        val source = tag(sourceTag)
        val sourceBounds = source.bounds()
        source.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        source.performClick()
        waitOne(hasTestTag("conversation_find_hit"))
        text("Target run input").assertIsDisplayed()
        clickBack()
        waitOne(hasTestTag(sourceTag) and isFocused())
        assertEquals(sourceBounds, source.bounds())

        val missingTag = "trigger_source_$second"
        tag("conversation").performScrollToKey(second)
        tag(missingTag).performClick()
        waitOne(hasText("This conversation link is unavailable."))
        compose.onNode(hasTestTag(missingTag) and hasClickAction()).assertDoesNotExist()
        tag(missingTag).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
                historyEventWire(
                    HISTORY_RUN,
                    1,
                    CHAT_IN_PROJECT,
                    "input.prompt",
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Start of run"}]}}""",
                ),
                historyEventWire(
                    output,
                    2,
                    CHAT_IN_PROJECT,
                    payload = """{"content":"Selected answer"}""",
                ),
                historyEventWire(HISTORY_LAST_EVENT, 3, CHAT_IN_PROJECT, "run.completed", "null"),
            ),
        )
        startList()
        text("Personal chat").performClick()
        val source = hasTestTag("trigger_source_$first") and hasClickAction()
        waitOne(source)
        val unavailable = hasTestTag("trigger_source_$missing")
        compose.onNode(unavailable).assertIsDisplayed()
        compose.onNode(unavailable and hasClickAction()).assertDoesNotExist()
        compose.onNode(source).performClick()
        waitOne(hasTestTag("conversation_find_hit"))
        text("Selected answer").assertIsDisplayed()
        clickBack()
        waitOne(source)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun linkedConversationReturnsToSourceWhenTheDestinationIsDeletedElsewhere() {
        val app = chatApp
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        val remoteEvents = app.fixture.rowEventTail()
        startList()
        text("Personal chat").performClick()
        awaitInlineLink("Project update")
        val editor = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
        editor.performTextInput("Source draft")
        text("Project update", substring = true).performFirstLinkClick()
        val detailTitle = !inTag("chat_list")
        waitOne(hasText("Project chat") and detailTitle)

        remoteEvents.add(
            24L to chatEventWire(UUID.randomUUID().toString(), 24, CHAT_IN_PROJECT, "deleted"),
        )
        refreshWorkspaceChats()
        waitFor { currentList()?.threads?.none { it.id == CHAT_IN_PROJECT } == true }
        waitOne(hasText("This conversation link is unavailable."))
        compose.onNode(hasText("Personal chat") and detailTitle).assertIsDisplayed()
        editor.assertTextContains("Source draft")
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun messageLinkUsesCachedHistoryWhenTheRequestFails() {
        val app = chatApp
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT#event-output)"
        app.fixture.setEmptyCatchUp()
        val historyUnavailable = AtomicBoolean(false)
        app.fixture.interceptThreadHistory(CHAT_IN_PROJECT) { request, next ->
            if (historyUnavailable.get())
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            else next(request)
        }
        startList()
        text("Personal chat").performClick()
        awaitInlineLink("Project update")
        val link = text("Project update", substring = true)
        val hit = hasTestTag("conversation_find_hit")
        val unavailable = hasText("This conversation link is unavailable.")

        link.performFirstLinkClick()
        waitOne(hit)
        clickBack()
        text("Personal chat").assertIsDisplayed()
        awaitInlineLink("Project update")

        historyUnavailable.set(true)
        link.performFirstLinkClick()
        waitOne(hit)
        text("Project chat").assertIsDisplayed()
        compose.onNode(unavailable).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun returningThroughAnInlineLinkPreservesTheWorkspaceSearch() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startList()
        openWorkspaceSearch(query = "personal")
        val query = tag("chat_search_query")
        waitOne(hasText("Personal chat"))
        text("Personal chat").performClick()
        val link = hasText("Project update", substring = true)
        awaitInlineLink("Project update")
        compose.onNode(link).performFirstLinkClick()
        waitOne(hasText("Project chat"))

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
        text("Personal chat").performClick()
        awaitInlineLink("Project update")
        openWorkspaceSearch(query = "personal")
        val query = tag("chat_search_query")
        val detail = !hasAnyAncestor(hasTestTag("chat_list") or hasTestTag("chat_search"))
        val source = compose.onNode(hasText("Personal chat") and detail)
        val destination = compose.onNode(hasText("Project chat") and detail)
        source.assertIsDisplayed()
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
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
        text("Personal chat").performClick()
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
        linkNode.performFirstLinkClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://example.org/releases?version=2", intent.dataString)
        linkNode.assertIsDisplayed()

        awaitInlineLink("Build details")
        val quoted = text("Build details", substring = true)
        quoted.performFirstLinkClick()
        val quotedIntent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, quotedIntent.action)
        assertEquals("https://example.org/build/42", quotedIntent.dataString)
        quoted.assertIsDisplayed()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class WorkspaceSearchTransitionRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun reversingSearchEntryCancelsAnInProgressRowLongPress() {
        startList()
        val row = chatRow()
        val rename = text("Rename chat")
        withManualClock {
            row.performTouchInput { down(center) }
            // Activate the controls without releasing the finger on the row.
            tag("workspace_search_entry").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            tag("chat_search_query").assertIsDisplayed()
            row.assertDoesNotExist()
            desc("Back").performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(ViewConfiguration.getLongPressTimeout().toLong())
            row.assertIsDisplayed()
            rename.assertDoesNotExist()
            row.performTouchInput { up() }
        }
        rename.assertDoesNotExist()
        row.longPress()
        rename.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun phoneSearchExpandsAndContractsInPlace() {
        verifyTransition { clickBack() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchExpandsInTheListPaneAndContractsOnSystemBack() {
        verifyTransition { pressSystemBack() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun closingHidesSearchImmediatelyWhileContractingAndReopenStartsFresh() {
        verifySearchExit { clickBack() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun openingAWideChatResultRetainsTheOutgoingQueryAndCategory() {
        verifySearchExit {
            compose.onNode(hasText("Project chat") and inTag("chat_search_results")).performClick()
        }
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
            compose.mainClock.advanceTimeBy(48)
            query.assertDoesNotExist()
            chats.assertDoesNotExist()
            tag("chat_search").assertDoesNotExist()
            tag("chat_search_query", useUnmergedTree = true).assertTextContains("project")
            tag("search_type_Chats", useUnmergedTree = true).assertIsSelected()
            assertTrue(
                "Expected search entry to still be contracting at 48ms",
                entry.bounds().right > closed.right,
            )

            entry.performClick()
            compose.mainClock.advanceTimeBy(48)
            query.assertIsFocused().performTextInput("new visit")
            compose.mainClock.advanceTimeBy(400)
            query.assertTextContains("new visit")
            tag("search_type_All").assertIsSelected()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun backDuringOpeningReversesTheFieldFromItsCurrentWidth() {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("chat_search_bar")
        val closed = entry.bounds()
        withManualClock {
            entry.performClick()
            compose.mainClock.advanceTimeBy(96)
            val midway = field.bounds()
            clickBack()
            compose.mainClock.advanceTimeByFrame()
            val reversal = entry.bounds()
            assertTrue(
                "Expected a continuous reversal from $midway, saw $reversal",
                reversal.right > closed.right &&
                    reversal.right in (midway.right - 24.dp)..(midway.right + 24.dp),
            )
            compose.mainClock.advanceTimeBy(64)
            assertTrue(entry.bounds().right < reversal.right)
            compose.mainClock.advanceTimeBy(400)
            assertEquals(closed, entry.bounds())
            tag("chat_list").assertIsDisplayed()
            tag("chat_search_query").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun returningFromASearchResultStartsWithTheExpandedToolbar() {
        startList()
        tag("workspace_search_entry").performClick()
        val field = tag("chat_search_bar")
        val expanded = field.bounds()
        compose.onNode(hasText("Personal chat") and inTag("chat_search_results")).performClick()
        val conversation = tag("conversation").assertIsDisplayed()
        val conversationLeft = conversation.bounds().left
        withManualClock {
            clickBack()
            compose.mainClock.advanceTimeBy(32)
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
            compose.mainClock.advanceTimeBy(48)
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
            compose.mainClock.advanceTimeBy(250)
            assertEquals(expanded, field.bounds())
            tag("chat_list", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    private fun verifyTransition(closeSearch: () -> Unit) {
        startList()
        val entry = tag("workspace_search_entry")
        val field = tag("chat_search_bar")
        val closed = entry.bounds()
        withManualClock {
            entry.performClick()
            compose.mainClock.advanceTimeBy(96)
            val opening = field.bounds()
            compose.mainClock.advanceTimeBy(250)
            val open = field.bounds()

            closeSearch()
            compose.mainClock.advanceTimeBy(96)
            val closing = entry.bounds()
            compose.mainClock.advanceTimeBy(250)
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

            compose.runOnIdle { animationScale.floatValue = 0f }
            entry.performClick()
            compose.mainClock.advanceTimeBy(48)
            assertEquals(open, field.bounds())
            tag("chat_search_query").assertIsFocused()
            tag("chat_list").assertDoesNotExist()
            closeSearch()
            compose.mainClock.advanceTimeBy(48)
            assertEquals(closed, entry.bounds())
            tag("chat_list").assertIsDisplayed()
            field.assertDoesNotExist()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class ChatSearchRootTest : ChatListRootTestFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun findWaitsForTheInitialHistoryAndUsesTheEnteredQueryWhenItArrives() {
        val app = chatApp
        val fixture = app.fixture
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
            text("Personal chat").performClick()
            waitFor { compose.runOnIdle { historyRequested.count == 0L } }
            openChatAction("Find messages")
            tag("conversation_find_query").performTextInput("Native history")
            val loading =
                hasContentDescription(app.getString(R.string.history_loading)) and
                    inTag("conversation_find")
            compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis)
            waitOne(loading, 5_000)
            text("No matching messages").assertDoesNotExist()
            release.countDown()
            waitOne(hasFindMatchCount(1))
            val _ = text("Native history reply").assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun titleSearchRestoresTheQueryAfterOpeningAnArchivedChatAndRecreating() {
        val app = chatApp
        app.fixture.setInitialEvents(
            listOf(
                chatEventWire(),
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    title = "Project chat",
                ),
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
        val logo = tag("workspace_search_leading")
        val initialBounds = entry.bounds()
        assertEquals(8.dp, initialBounds.left - logo.bounds().right)
        val filter = desc("Filter")
        assertEquals(8.dp, filter.bounds().left - initialBounds.right)
        entry.performClick()
        val barBounds = tag("chat_search_bar").bounds()
        val query = tag("chat_search_query")
        query.assert(hasContentDescription("Search workspace"))
        val inputBounds = query.bounds()
        val allResultsTouchTop =
            with(compose.density) {
                tag("search_type_All").fetchSemanticsNode().touchBoundsInRoot.top.toDp()
            }
        assertEquals(initialBounds.left, barBounds.left)
        assertEquals(initialBounds.top, barBounds.top)
        assertEquals(initialBounds.bottom, barBounds.bottom)
        assertEquals(barBounds, inputBounds)
        assertEquals(8.dp, allResultsTouchTop - barBounds.bottom)
        text("Recent chats").assertExists()
        query.performTextInput("project")
        query.performTextInputSelection(TextRange(3))
        text("Personal chat").assertDoesNotExist()
        text("Research · Archived").assertExists()
        withManualClock {
            text("Project chat").performClick()
            compose.mainClock.advanceTimeBy(48)
            desc("Back").assertExists()
            compose.activityRule.scenario.recreate()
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
            chatEventWire(
                id = UUID.randomUUID().toString(),
                seq = 17L + index,
                thread = id,
                title = "Visit $index",
            )
        }
        app.fixture.historyThreadIds = threads.toSet()
        app.fixture.setInitialEvents(events)
        startList()
        val ready = readySession()
        runBlocking { threads.forEach { app.searchRecents.record(ready.identity, it) } }

        openWorkspaceSearch()
        waitOne(hasText("Recently opened"), 5_000)
        tag("chat_search_results").performScrollToNode(hasText("Visit 0"))
        text("Visit 0").performClick()
        tag("conversation").assertIsDisplayed()
        waitFor(5_000) {
            compose.runOnIdle { ready.search.recentlyOpened.value.firstOrNull() == threads.first() }
        }
        pressSystemBack()

        waitOne(hasText("Visit 0") and isFocused(), 5_000)
        text("Visit 0").assertIsDisplayed().assertIsFocused()
        clickBack()
        tag("workspace_search_entry").assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun pastedTitleRetainsItsUnicodeAndMatchesTheWholeQuery() {
        val app = chatApp
        val prefix = "a".repeat(255)
        val title = "$prefix🧪 release"
        val other = "$prefix🔔 release"
        app.fixture.setInitialEvents(
            listOf(
                chatEventWire(title = title),
                chatEventWire(
                    id = "77777777-7777-4777-8777-777777777777",
                    seq = 23,
                    thread = CHAT_IN_PROJECT,
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                    title = other,
                ),
            ),
        )
        app.responseGate.countDown()
        waitAnyText(title)
        openWorkspaceSearch(query = title)
        tag("chat_search_query").assert(hasText(title))
        tag("chat_search_results").performScrollToNode(hasText(title))
        text(other).assertDoesNotExist()
        compose.onNode(hasText(title) and inTag("chat_search_results")).performClick()
        tag("conversation").assertExists()
        clickBack()
        tag("chat_search_query").assert(hasText(title))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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

        val notice = hasText(app.getString(R.string.chat_search_saved_chats))
        waitOne(notice, 5_000)
        result.assertIsDisplayed()
        assertTrue(compose.onNode(notice).bounds().top >= resultBounds.bottom)
        assertEquals(resultBounds, result.bounds())
        text(app.getString(UiR.string.okou_retry)).assertDoesNotExist()
        input.assertIsFocused().assert(hasText("personal"))
        app.fixture.events = events
        realtime.invalidate(ChatChanges(list = true))
        compose.waitUntilDoesNotExist(notice, 5_000)
        assertEquals(resultBounds, result.bounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideTitleSearchReturnsTheListAndOpensTheResultInDetail() {
        startList()
        text("Personal chat").performClick()
        openWorkspaceSearch()
        tag("conversation").assertExists()
        text("Chats").performClick()
        tag("chat_search_query").performTextInput("missing")
        text("No matching chats").assertExists()
        text("Search all types").performClick()
        text("All").assertIsSelected()
        tag("chat_search_query").assert(hasText("missing"))
        desc("Clear search").performClick()
        tag("chat_search_query").assertIsFocused().performTextInput("CHAT")
        val results = inTag("chat_search_results")
        val project = compose.onNode(hasText("Project chat") and results)
        val personal = compose.onNode(hasText("Personal chat") and results)
        assertTrue(
            project.fetchSemanticsNode().boundsInRoot.top <
                personal.fetchSemanticsNode().boundsInRoot.top,
        )
        project.performClick()
        tag("chat_search").assertDoesNotExist()
        tag("chat_list").assertExists()
        tag("conversation").assertExists()
        chatRow(CHAT_IN_PROJECT).assertDoesNotExist()
        setResearchExpanded(true)
        chatRow(CHAT_IN_PROJECT).assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun workspaceMessageSearchRestoresItsTypeAndOpensTheExactEvent() {
        val app = chatApp
        val body =
            "See the [documentation](https://example.org/history).\n\n**Native history** reply"
        val linkMatch = body.indexOf("history")
        val replyMatch = body.lastIndexOf("history")
        app.fixture.historyReply = body
        app.fixture.searchMessages = { request ->
            assertEquals("history", request.requestUrl?.queryParameter("keyword"))
            assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            searchMessageResponse(
                body,
                listOf(
                    linkMatch to linkMatch + "history".length,
                    replyMatch to replyMatch + "history".length,
                ),
            )
        }
        startList()
        openWorkspaceSearch()
        text("Messages").performClick()
        val field = tag("chat_search_query")
        field.performTextInput("history")
        val match = hasText("Native history reply") and inTag("chat_search_results")
        waitOne(match, 5_000)
        compose.onNode(match).performClick()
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
        compose.onNode(hasText("Messages") and isSelectable()).assertIsSelected()
        compose.onNode(match).assertIsDisplayed()
        desc("Clear search").performClick()
        field.assertIsFocused()
        compose.onNode(hasText("Messages") and isSelectable()).assertIsSelected()
        text("Enter a keyword to search").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun workspaceMessageSearchKeepsUserDisplayTextLiteral() {
        val app = chatApp
        val prompt = "Please find **release** notes."
        val start = prompt.indexOf("release")
        app.fixture.searchMessages = { request ->
            assertEquals("release", request.requestUrl?.queryParameter("keyword"))
            searchMessageResponse(
                prompt,
                listOf(start to start + "release".length),
                role = "user",
                seqId = 22,
                agentName = null,
            )
        }
        startList()
        openWorkspaceSearch("Messages", "release")
        val result = hasText(prompt) and inTag("chat_search_results")
        waitOne(result, 5_000)
        compose.onNode(result).assertIsDisplayed()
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
                node.config
                    .getOrNull(SemanticsProperties.StateDescription)
                    ?.endsWith(compose.activity.getString(id)) == true
            }
        val collapsed = disclosure(R.string.conversation_replies_collapsed)
        val expanded = disclosure(R.string.conversation_replies_expanded)
        waitFor(5_000) {
            compose.onAllNodes(otherSummary, useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        compose.onNode(matchedSummary, useUnmergedTree = true).assert(collapsed)
        compose.onNode(otherSummary, useUnmergedTree = true).assert(collapsed)

        openWorkspaceSearch("Messages", fixture.keyword)
        val results = inTag("chat_search_results")
        val result = hasText(fixture.hit, substring = true) and results
        waitOne(result, 5_000)
        compose.onNode(hasText(fixture.otherHit) and results).assertIsDisplayed()
        val row = compose.onNode(result)
        val preview = row.fetchSemanticsNode().config[SemanticsProperties.Text]
        val snippet = preview.single { it.text == fixture.hit }
        val expectedMatches =
            Regex.fromLiteral(fixture.keyword).findAll(fixture.hit).map { it.range }
        assertEquals(expectedMatches.toList(), snippet.spanStyles.map { it.start until it.end })
        row.performClick()

        val focused = hasTestTag("conversation_find_hit") and isFocused()
        waitOne(focused, 5_000)
        compose.onNode(focused).assertIsDisplayed().assertTextEquals(fixture.hit)
        text(fixture.leadingParagraph).assertIsDisplayed()
        compose.onNode(matchedSummary, useUnmergedTree = true).assert(expanded)
        compose.onNode(otherSummary, useUnmergedTree = true).assert(collapsed)
        text(fixture.otherEarlierReply).assertDoesNotExist()
        tag("chat_search").assertDoesNotExist()
        val list = tag("chat_list").bounds()
        assertTrue(compose.onNode(focused).bounds().left > list.right)
        chatRow().assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun workspaceMessageSearchRevealsTheMatchedCellOutsideTheHorizontalViewport() {
        val app = chatApp
        val query = "approval"
        val cellText = "Launch approval"
        val body =
            "| Phase | Build | Tests | Assets | Docs | Region | Owner |\n" +
                "| --- | --- | --- | --- | --- | --- | --- |\n" +
                "| Release | Ready | Passed | Ready | Sent | EU | $cellText |"
        val start = body.indexOf(query)
        app.fixture.historyReply = body
        app.fixture.searchMessages = { request ->
            assertEquals(query, request.requestUrl?.queryParameter("keyword"))
            searchMessageResponse(body, listOf(start to start + query.length), agentName = null)
        }
        startList()
        openWorkspaceSearch("Messages", query)
        val result = hasText(cellText, substring = true) and inTag("chat_search_results")
        waitOne(result, 5_000)
        compose.onNode(result).performClick()

        val match = hasTestTag("conversation_find_hit") and hasText(cellText)
        waitOne(match, 5_000)
        val cell =
            compose
                .onNode(match)
                .assertIsDisplayed()
                .assertIsNotFocused()
                .assertTextEquals(cellText)
        val bounds = cell.bounds()
        val conversation = tag("conversation").bounds()
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid =
            compose.onNode(SemanticsMatcher.keyIsDefined(horizontal) and hasAnyDescendant(match))
        assertTrue(grid.fetchSemanticsNode().config[horizontal].value() > 0f)
        assertTrue(bounds.right - bounds.left in 64.dp..240.dp)
        assertTrue(bounds.left >= conversation.left + 24.dp)
        assertTrue(bounds.right <= conversation.right - 24.dp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun workspaceMessageSearchReportsMissingChatListAndShowsTheHitAfterRefresh() {
        val app = chatApp
        val fixture = app.fixture
        val chatEvents = fixture.events
        fixture.events = { httpStatusResponse(400) }
        fixture.searchMessages = { searchMessageResponse("Native history reply", listOf(7 to 14)) }
        app.responseGate.countDown()
        openWorkspaceSearch("Messages", "history")

        val results = inTag("chat_search_results")
        val unavailable = hasText(app.getString(UiR.string.chat_list_first_load_failed)) and results
        waitOne(unavailable, 5_000)
        text("No matching messages").assertDoesNotExist()

        val retry = hasText(app.getString(UiR.string.okou_retry)) and results
        compose.onNode(retry).assertDoesNotExist()
        val readStarted = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        fixture.events = { request ->
            readStarted.countDown()
            finishRead.await()
            chatEvents(request)
        }
        releaseLatches(finishRead) {
            refreshWorkspaceChats()
            waitFor(5_000) { readStarted.count == 0L }
            compose.onNode(retry).assertDoesNotExist()
        }
        val hit = hasText("Native history reply") and results
        waitOne(hit, 5_000)
        compose.onNode(hit).assertIsDisplayed()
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
            if (request.requestUrl?.queryParameter("sinceSeqId") != "37") {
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
            waitFor { staleRead.count == 0L }
            openWorkspaceSearch("Messages", "search")
            val hit = hasText(hitText) and inTag("chat_search_results")
            waitOne(hit, 5_000)
            compose.onNode(hit).performClick()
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
            val _ = chatRow().assertIsSelected()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun keyboardFindRestoresQueryAndFocusAfterAFoldedReply() = withKeyboardMode { app ->
        val folded = "Folded staging instructions. Keep the folded staging checklist."
        app.fixture.setEmptyCatchUp()
        app.fixture.historyRows = { request ->
            val thread = checkNotNull(request.requestUrl).pathSegments[2]
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
            val rows =
                listOf(
                        17L to
                            historyEventWire(
                                "input",
                                17,
                                thread,
                                "input.prompt",
                                """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Hello history"}]}}""",
                            ),
                        22L to
                            historyEventWire(
                                "earlier",
                                22,
                                thread,
                                payload =
                                    """{"content":"## Earlier draft\n\n$folded\n\nReview this after launch."}""",
                            ),
                        23L to historyEventWire("output", 23, thread),
                        37L to
                            historyEventWire(
                                HISTORY_LAST_EVENT,
                                37,
                                thread,
                                "run.completed",
                                "null",
                            ),
                    )
                    .filter { (seq, _) -> seq > after }
                    .joinToString(",") { it.second }
            historyRowsResponse(rows)
        }
        startList()
        text("Personal chat").performClick()
        waitAnyText("Native history", substring = true)
        text(folded).assertDoesNotExist()

        openChatAction("Find messages")
        val query = tag("conversation_find_query")
        query.assertIsFocused()
        val fieldBounds = query.bounds()
        val listBounds = tag("chat_list").bounds()
        assertTrue(fieldBounds.bottom - fieldBounds.top >= 48.dp)
        assertTrue(fieldBounds.left > listBounds.right)
        val draftQuery = "  FOLDED   STAGING  "
        query.performTextInput(draftQuery)
        waitAny(hasFindMatchCount(1))
        text(folded, substring = true).performClick()
        val hit = tag("conversation_find_hit")
        waitAny(hasTestTag("conversation_find_hit") and isFocused())
        hit.assertIsDisplayed().assertIsFocused().assertTextContains(folded)
        text("Earlier draft").assertExists()

        fun hitBackground(): Color {
            val pixels = hit.captureToImage().toPixelMap()
            return pixels[pixels.width / 2, 1]
        }
        val palette = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val highlighted = palette.secondaryContainer
        val normal = palette.background
        val hitBounds = hit.bounds()
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(highlighted, hitBackground())
        compose.mainClock.advanceTimeBy(1_048)
        assertEquals("The Find highlight should clear after two seconds", normal, hitBackground())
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
        val app = chatApp
        val prompt = "Add the launch checklist"
        val payload = """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$prompt"}]}}"""
        val queuedId = HISTORY_LAST_EVENT
        val deliveredId = "88888888-8888-4888-8888-888888888889"
        val queued =
            historyEventWire(queuedId, 37, CHAT_PERSONAL, "input.prompt", payload, run = null)
        val delivered =
            historyEventWire(
                deliveredId,
                38,
                CHAT_PERSONAL,
                "input.prompt",
                payload,
                revoke = queuedId,
            )
        val deliveryAvailable = AtomicBoolean(false)
        app.fixture.setEmptyCatchUp()
        app.fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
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
        text("Personal chat").performClick()
        val queue = hasTestTag("open_conversation_queue")
        waitOne(hasText(prompt))
        text(prompt).assertIsDisplayed()
        compose.onNode(queue).assertDoesNotExist()

        fun findChecklist() {
            openChatAction("Find messages")
            tag("conversation_find_query").performTextInput("launch checklist")
        }
        val oneMatch = hasFindMatchCount(1)
        findChecklist()
        waitOne(oneMatch)
        text(prompt).assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and inTag("conversation_find")).performClick()

        deliveryAvailable.set(true)
        val history = readySession().chats.history
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        waitOne(hasTestTag("message_$deliveredId"))
        compose.onNode(queue).assertDoesNotExist()
        findChecklist()
        waitOne(oneMatch)
        text(prompt).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingFindFromTheHitRestoresTheResultsAndClosingItReturnsToTheKeyboardTrigger() =
        withKeyboardMode {
            startList()
            text("Personal chat").performClick()
            waitOne(hasText("Native history reply"))

            val actions = desc("Chat actions")
            actions.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            openChatAction("Find messages")
            val query = tag("conversation_find_query")
            query.assertIsFocused().performTextInput("Native history")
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
        text("Personal chat").performClick()
        waitOne(hasText("Native history reply"))

        val workspaceSearch = tag("chat_search")
        val workspaceEntry = desc("Search workspace")
        val workspaceQuery = tag("chat_search_query")
        val query = tag("conversation_find_query")
        workspaceEntry.performClick()
        openChatAction("Find messages")
        query.assertIsFocused()
        compose.onNode(hasContentDescription("Back") and inTag("conversation_find")).performClick()
        query.assertDoesNotExist()
        workspaceSearch.assertIsDisplayed()
        workspaceQuery.performTouchInput { click() }.assertIsFocused()

        openChatAction("Find messages")
        query.performTextInput("Native history")
        waitOne(hasFindMatchCount(1))
        pressSystemBack()
        workspaceSearch.assertDoesNotExist()
        query.assertIsDisplayed().assertTextContains("Native history")

        text("Native history reply").performClick()
        waitOne(hasTestTag("conversation_find_hit"))
        workspaceEntry.performClick()
        val workspaceSearchAncestor = inTag("chat_search")
        val hitBack = compose.onNode(hasContentDescription("Back") and !workspaceSearchAncestor)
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
        waitOne(hasText(app.getString(UiR.string.history_missing)))
        query.assertDoesNotExist()
        workspaceQuery.assertIsFocused().assertTextContains("project")
        compose.onNode(hasContentDescription("Back") and workspaceSearchAncestor).performClick()
        workspaceSearch.assertDoesNotExist()
        text(app.getString(UiR.string.history_missing)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingTheCurrentChatFromWorkspaceSearchReturnsToTheConversation() {
        startList()
        text("Personal chat").performClick()
        waitOne(hasText("Native history reply"))
        openChatAction("Find messages")
        val find = tag("conversation_find")
        find.assertIsDisplayed()

        openWorkspaceSearch(query = "personal")
        compose.onNode(hasText("Personal chat") and inTag("chat_search_results")).performClick()

        tag("chat_search").assertDoesNotExist()
        find.assertDoesNotExist()
        text("Native history reply").assertIsDisplayed()
    }

    @Test
    fun findKeepsItsSnapshotDuringSyncAndClosesWhenTheConversationBecomesUnavailable() {
        val app = startList()
        val fixture = app.fixture
        scrollListTo(hasText("Personal chat"))
        text("Personal chat").performClick()
        val history = readySession().chats.history
        awaitHistoryPhase(HistoryPhase.Ready)

        openChatAction("Find messages")
        tag("conversation_find_query").performTextInput("Native history")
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
            waitFor { refreshStarted.count == 0L }
            tag("conversation_find_query").assertIsFocused()
            val _ = text("Native history reply").assertIsDisplayed()
        }
        waitFor {
            compose.runOnIdle {
                val current = history.uiState.value
                current.phase == HistoryPhase.Ready && current.confirmation != lastRead
            }
        }
        compose.onNode(hasFindMatchCount(1)).assertIsDisplayed()

        fixture.interceptThreadHistory { _, _ -> httpStatusResponse(403) }
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        val missing = app.getString(UiR.string.history_missing)
        waitOne(hasText(missing))
        tag("conversation_find").assertDoesNotExist()
        text("Native history reply").assertDoesNotExist()
        text(missing).assertIsDisplayed()
        tag("message_input").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun findKeepsTheMatchedTextVisibleWhenTheExcerptWraps() {
        val app = chatApp
        val term = "M".repeat(38)
        val reply = "W".repeat(26) + " " + term
        app.fixture.setEmptyCatchUp()
        app.fixture.historyRows = { request ->
            val after = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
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
        text("Personal chat").performClick()
        waitOne(hasText(reply))
        openChatAction("Find messages")
        tag("conversation_find_query").performTextInput(term)
        waitOne(hasFindMatchCount(1))

        val layout =
            compose
                .onNode(
                    hasText(term, substring = true) and !hasSetTextAction(),
                    useUnmergedTree = true,
                )
                .textLayoutResult()
        val match = layout.layoutInput.text.spanStyles.single()
        assertTrue(
            "The bold match must fit in the two-line result excerpt",
            layout.getLineEnd(layout.lineCount - 1, visibleEnd = true) >= match.end,
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class ChatListRowActionsRootTest : ChatListRootTestFixture() {
    @Test
    fun chatRowReadActionsReconcileAndSurfaceFailedWrites() {
        val app = chatApp
        val unread = AtomicBoolean(true)
        val rejectUnread = AtomicBoolean(true)
        app.fixture.indicators = {
            unreadIndicatorsResponse(if (unread.get()) CHAT_IN_PROJECT else null)
        }
        app.fixture.historyDetail = {
            if (unread.get()) jsonResponse("""{"lastReadAt":null}""")
            else jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_IN_PROJECT/mark-read", "POST") {
            if (it.bodySize != 0L) null
            else {
                unread.set(false)
                jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
            }
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_IN_PROJECT/mark-unread", "POST") {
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
        val available = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        fun awaitAction(status: SemanticsMatcher) = waitAny(target.and(status).and(available))
        fun choose(label: String) {
            compose.onNode(target).performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNode(target.and(inTag("workspace_popup"))).assertDoesNotExist()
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
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
                chatEventWire(
                    id = UUID.randomUUID().toString(),
                    seq = 18,
                    thread = CHAT_IN_PROJECT,
                    extra = ""","projectId":"$CHAT_PROJECT"""",
                    title = "Project chat",
                ),
                chatEventWire(
                    id = UUID.randomUUID().toString(),
                    seq = 19,
                    thread = CHAT_IN_PROJECT,
                    kind = "archived",
                ),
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
                    check(releaseWrite.await(10, TimeUnit.SECONDS))
                    completed.set(true)
                    httpStatusResponse(204)
                }
                else -> null
            }
        }
        startList()
        val unread = stateDesc("Unread")
        val active = stateDesc("Active")
        val filter = desc("Filter")
        waitOne(hasText("Personal chat").and(active))
        assertEquals(
            null,
            checkNotNull(indicatorRequest.get()).requestUrl?.queryParameter("includeActiveUnread"),
        )

        openFilter("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        waitOne(hasText("Research").and(projectUnreadCount))
        text("Personal chat").assertDoesNotExist()
        text("Project chat").assertDoesNotExist()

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
            val _ = compose.onNode(hasText("Unread").and(inTag("workspace_popup"))).performClick()
        }

        waitOne(hasText("Personal chat").and(unread))
        text("Research").assertDoesNotExist()
        assertEquals(1, writes.size)
    }

    @Test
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
                    check(releaseIndicators.await(10, TimeUnit.SECONDS))
                    httpStatusResponse(503)
                } finally {
                    indicatorsExited.set(true)
                }
            } else unreadIndicatorsResponse(if (unread.get()) CHAT_IN_PROJECT else null)
        }
        fixture.interceptCommand("/api/chat-threads/$CHAT_IN_PROJECT/mute", "POST") { request ->
            commands.add(request)
            events.add(
                24L to request.rowEvent(24, CHAT_IN_PROJECT, "sort_touched", ",\"muted\":true"),
            )
            httpStatusResponse(503)
        }
        fixture.interceptCommand("/api/chat-threads/$CHAT_IN_PROJECT/mark-read", "POST") { request
            ->
            commands.add(request)
            if (rejectRead.get()) httpStatusResponse(503)
            else {
                unread.set(false)
                jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
            }
        }
        fixture.interceptCommand("/api/chat-threads/$CHAT_IN_PROJECT/unmute", "POST") { request ->
            commands.add(request)
            events.add(
                25L to request.rowEvent(25, CHAT_IN_PROJECT, "sort_touched", ",\"muted\":false"),
            )
            httpStatusResponse(204)
        }
        startList()
        setResearchExpanded(true)
        val target = hasText("Project chat")
        val row = compose.onNode(target)
        scrollListTo(target)
        val unreadBadge = stateDesc("Unread")
        waitAny(target.and(unreadBadge))
        indicatorsUnavailable.set(true)
        val available = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        val muted = stateDesc("Muted")
        val unconfirmed = "Couldn’t confirm the chat change."
        val rejected = "Couldn’t complete “Unmute chat”."
        releaseLatches(releaseIndicators) {
            row.performMouseInput { click(button = MouseButton.Secondary) }
            text("Mute chat").performClick()
            waitFor { compose.runOnIdle { indicatorsEntered.count == 0L } }
            waitAny(target.and(muted).and(available))
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            assertFalse(indicatorsExited.get())
            text(unconfirmed).assertDoesNotExist()
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Mark as read").assertDoesNotExist()
            text("Mark as unread").assertDoesNotExist()
            assertFalse(indicatorsExited.get())
            text("Unmute chat").performClick()
            waitAnyText(rejected)
            row.assert(muted)
            text("Refresh chats").assertDoesNotExist()
            assertEquals(
                listOf("mute", "mark-read"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )

            rejectRead.set(false)
            awaitRowActionSettled(CHAT_IN_PROJECT)
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Unmute chat").performClick()
            waitAny(target.and(!muted).and(available))
            row.assert(!unreadBadge)
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Mark as unread").assertExists()
            text("Mute chat").assertExists()
            assertFalse(indicatorsExited.get())
            assertEquals(
                listOf("mute", "mark-read", "mark-read", "unmute"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )
            assertEquals(
                2,
                commands.mapNotNull { it.requestUrl?.queryParameter("eventId") }.distinct().size,
            )
        }
        indicatorsUnavailable.set(false)
        refreshWorkspaceChats()
        waitFor { currentList()?.indicatorsPhase == ChatReadPhase.Ready }
        scrollListTo(target)
        row.performSemanticsAction(SemanticsActions.OnLongClick)
        text("Mark as unread").assertExists()
        text("Mute chat").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun markingReadInUnreadCanBeUndoneThroughCanonicalReadActions() = withKeyboardMode { app ->
        val unread = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<String>()
        val releaseRead = CountDownLatch(1)
        val releaseUndo = CountDownLatch(1)
        app.fixture.indicators = {
            unreadIndicatorsResponse(if (unread.get()) CHAT_PERSONAL else null)
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/mark-read") {
            commands.add("read")
            check(releaseRead.await(10, TimeUnit.SECONDS))
            unread.set(false)
            jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/mark-unread") {
            commands.add("unread")
            check(releaseUndo.await(10, TimeUnit.SECONDS))
            unread.set(true)
            jsonResponse("""{"lastReadAt":null}""")
        }
        startList()
        openFilter("Unread")
        val rowTag = "chat_$CHAT_PERSONAL"
        val row = chatRow()
        scrollListTo(hasTestTag(rowTag))
        val undo = text("Undo")
        releaseLatches(releaseRead) {
            row.performTouchInput { swipe(center.copy(x = width * 0.2f), center) }
            waitFor { commands.size == 1 }
            row.assertDoesNotExist()
            undo.assertDoesNotExist()
        }
        waitOne(hasText("Chat marked as read"))
        row.assertDoesNotExist()
        releaseLatches(releaseUndo) {
            undo.performKeyInput { pressKey(Key.Tab) }
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 2 }
            waitOne(hasTestTag(rowTag) and isFocused(), 5_000)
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
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aCommittedArchiveSwipeOffersUndoAcrossFiltersAndRename() = withKeyboardMode { app ->
        val events = app.fixture.rowEventTail()
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val releaseRename = CountDownLatch(1)
        val releaseUndo = CountDownLatch(1)
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/archive") { request ->
            commands.add(request)
            events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
            httpStatusResponse(204)
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/unarchive") { request ->
            commands.add(request)
            releaseUndo.await()
            events.add(26L to request.rowEvent(26, CHAT_PERSONAL, "unarchived"))
            httpStatusResponse(204)
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename") { request ->
            commands.add(request)
            releaseRename.await()
            val body = request.jsonCommandBody()
            events.add(
                25L to
                    chatEventWire(
                        id = body.getValue("eventId").jsonPrimitive.content,
                        seq = 25,
                        kind = "renamed",
                        title = body.getValue("title").jsonPrimitive.content,
                    ),
            )
            httpStatusResponse(204)
        }
        startList()
        val row = chatRow()
        scrollListTo(hasTestTag("chat_$CHAT_PERSONAL"))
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

        row.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
        waitAnyText("Chat archived")
        row.assertDoesNotExist()
        openFilter("Archived")
        val undo = text("Undo").assertIsDisplayed()
        val dismiss = desc("Dismiss")
        val undoBounds = undo.bounds()
        val dismissBounds = dismiss.bounds()
        val messageBounds = text("Chat archived").bounds()
        assertEquals(
            (messageBounds.top + messageBounds.bottom).value / 2,
            (undoBounds.top + undoBounds.bottom).value / 2,
            1f,
        )
        assertEquals(4f, (dismissBounds.left - undoBounds.right).value, 1f)
        for (bounds in listOf(undoBounds, dismissBounds)) {
            assertTrue(bounds.right - bounds.left >= 48.dp && bounds.bottom - bounds.top >= 48.dp)
        }
        awaitRowActionSettled(CHAT_PERSONAL)
        releaseLatches(releaseRename) {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameThread(CHAT_PERSONAL, "Weekly brief") }
            waitFor { commands.size == 2 }
            val _ = undo.assertIsDisplayed().assertIsNotEnabled()
        }
        awaitRowActionSettled(CHAT_PERSONAL)
        assertEquals(2, commands.size)
        releaseLatches(releaseUndo) {
            undo.assertIsEnabled().performKeyInput { pressKey(Key.Tab) }
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 3 }
            waitOne(hasTestTag("chat_list") and isFocused(), 5_000)
            row.assertDoesNotExist()
            undo.assertDoesNotExist()
            val _ = tag("chat_filter_heading").assert(hasText("Archived"))
        }
        waitFor {
            currentList()?.threads?.any {
                it.id == CHAT_PERSONAL && !it.archived && it.title == "Weekly brief"
            } == true && commands.size == 3 && currentList()?.rowUndo == null
        }
        assertEquals(
            listOf("archive", "rename", "unarchive"),
            commands.map { it.requestUrl?.pathSegments?.last() },
        )
        undo.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun deletingTheSelectedChatRequiresConfirmationAndReturnsToTheListWhilePending() {
        val app = chatApp
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val requests = AtomicInteger()
        val events = app.fixture.rowEventTail()
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL", "DELETE") { request ->
            requests.incrementAndGet()
            started.countDown()
            release.await()
            events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "deleted"))
            httpStatusResponse(204)
        }
        releaseLatches(release) {
            startList()
            val row = chatRow()
            scrollListTo(hasTestTag("chat_$CHAT_PERSONAL"))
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
            text("Delete chat").performClick()
            waitFor { started.count == 0L }
            row.assertDoesNotExist()
            tag("conversation").assertDoesNotExist()
            tag("workspace_new_chat").assertExists()
            text("Undo").assertDoesNotExist()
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
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun deletingAnActiveConversationShowsTheRejectionInTheReturnedInbox() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.performClick()
            desc("Chat actions").performClick()
            confirmChatDelete()
            waitFor { deleteStarted.count == 0L }
            row.assertDoesNotExist()

            rejectDelete.countDown()
            val notice = hasText("Couldn’t delete the chat.") and inTag("chat_list_feedback")
            waitOne(notice)
            row.assertIsDisplayed()

            chatRow(CHAT_IN_PROJECT).performClick()
            clickBack()
            row.assertIsDisplayed()
            compose.onNode(notice).assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun inboxDeleteRejectionArrivingAfterAnExitAndReturnDoesNotReplay() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitFor { deleteStarted.count == 0L }
            chatRow(CHAT_IN_PROJECT).performClick()
            tag("chat_list").assertDoesNotExist()
            clickBack()
            tag("chat_list").assertIsDisplayed()

            rejectDelete.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assertIsDisplayed()
            text("Couldn’t delete the chat.").assertDoesNotExist()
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
            waitFor { deleteStarted.count == 0L }
            openWorkspaceSearch()
            tag("chat_search").assertIsDisplayed()
            conversation.assertIsDisplayed()

            rejectDelete.countDown()
            waitFor {
                currentList()?.let { list ->
                    CHAT_PERSONAL !in list.pendingRowActions &&
                        list.threads.any { it.id == CHAT_PERSONAL && it.hidden != true }
                } == true
            }
            val failure = text("Couldn’t delete the chat.")
            failure.assertDoesNotExist()
            compose.onNode(hasContentDescription("Back") and inTag("chat_search")).performClick()
            row.assertIsDisplayed()
            conversation.assertIsDisplayed()
            failure.assertDoesNotExist()
        }

    private fun confirmChatDelete() {
        text("Delete chat").performClick()
        text("Delete chat?").assertIsDisplayed()
        text("Delete chat").performClick()
    }

    private fun withPendingRejectedDelete(exercise: (CountDownLatch, CountDownLatch) -> Unit) {
        val deleteStarted = CountDownLatch(1)
        val rejectDelete = CountDownLatch(1)
        chatApp.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL", "DELETE") {
            deleteStarted.countDown()
            check(rejectDelete.await(10, TimeUnit.SECONDS))
            httpStatusResponse(400)
        }
        startList()
        releaseLatches(rejectDelete) { exercise(deleteStarted, rejectDelete) }
    }

    @Test
    fun aRejectedArchiveSwipeRestoresTheRowDuringRefreshAndCanBeRetried() {
        val app = chatApp
        val requests = AtomicInteger()
        val holdRead = AtomicBoolean(false)
        val reading = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val writing = CountDownLatch(1)
        val rejectWrite = CountDownLatch(1)
        val events = app.fixture.rowEventTail()
        val eventResponse = app.fixture.events
        app.fixture.events = { request ->
            if (holdRead.get() && request.requestUrl?.queryParameter("sinceSeqId") != null) {
                reading.countDown()
                releaseRead.await()
            }
            eventResponse(request)
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/archive") { request ->
            if (requests.incrementAndGet() == 1) {
                writing.countDown()
                rejectWrite.await()
                httpStatusResponse(400)
            } else {
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                httpStatusResponse(204)
            }
        }
        releaseLatches(rejectWrite, releaseRead) {
            startList()
            val row = chatRow()
            scrollListTo(hasTestTag("chat_$CHAT_PERSONAL"))
            holdRead.set(true)
            refreshWorkspaceChats()
            waitFor { compose.runOnIdle { reading.count == 0L } }
            row.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
            waitFor { compose.runOnIdle { writing.count == 0L } }
            row.assertDoesNotExist()
            rejectWrite.countDown()
            waitAnyText("Couldn’t complete “Archive chat”.")
            row.assertIsDisplayed()
            text("Refresh chats").assertDoesNotExist()
            text("Undo").assertDoesNotExist()
            awaitRowActionSettled(CHAT_PERSONAL)

            releaseRead.countDown()
            row.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
            waitAnyText("Chat archived")
            row.assertDoesNotExist()
            assertEquals(2, requests.get())
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun compactConversationKeepsArchiveUndoBetweenJumpAndComposer() {
        val fixture = chatApp.fixture
        fixture.historyReply = List(32) { "Reply paragraph ${it + 1}." }.joinToString("\n\n")
        fixture.installArchiveCommands()
        startList()
        chatRow().performClick()
        waitOne(hasText("Reply paragraph 32."))
        tag("conversation").performScrollToNode(hasText("Hello history"))
        val jump = hasTestTag("conversation_jump")
        waitOne(jump)
        val composer = tag("chat_composer").assertIsDisplayed()
        val bottom = composer.bounds().bottom
        openChatAction("Archive chat")
        waitAny(hasText("Undo") and isEnabled())
        val feedback = tag("conversation_feedback").assertIsDisplayed()
        val feedbackBounds = feedback.bounds()
        val jumpBounds = compose.onNode(jump).assertIsDisplayed().bounds()
        assertEquals(
            "Gap below the reading jump",
            8f,
            (feedbackBounds.top - jumpBounds.bottom).value,
            1f,
        )
        val composerTop = composer.bounds().top
        assertEquals(8f, (composerTop - feedbackBounds.bottom).value, 1f)
        val undoBounds = text("Undo").bounds()
        assertTrue(undoBounds.right - undoBounds.left >= 48.dp)
        assertTrue(undoBounds.bottom - undoBounds.top >= 48.dp)
        text("Undo").assertIsDisplayed().performClick()
        tag("conversation").assertIsDisplayed()
        assertEquals(bottom, composer.assertIsDisplayed().bounds().bottom)
        clickBack()
        waitAny(hasTestTag("chat_$CHAT_PERSONAL"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun splitConversationKeepsArchiveFeedbackWithTheInitiatingConversation() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val accept = AtomicBoolean(false)
        fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/archive") { request ->
            if (!accept.get()) httpStatusResponse(400)
            else {
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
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
            compose.activityRule.scenario.recreate()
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
        chatApp.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/archive") {
            httpStatusResponse(400)
        }
        startList()
        chatRow().performClick()
        releaseLatches(releaseDelete) {
            confirmProjectDelete(viaSecondaryClick = true)
            waitFor { deleteStarted.count == 0L }
            text("Delete Project?").assertDoesNotExist()
        }
        val listNotice = "Couldn’t delete the Project."
        val inList = inTag("chat_list_feedback")
        val inConversation = inTag("conversation_feedback")
        waitOne(hasText(listNotice) and inList)

        openChatAction("Archive chat")
        val conversationNotice = hasText("Couldn’t complete “Archive chat”.")
        waitOne(conversationNotice and inConversation)
        compose.onNode(hasText(listNotice) and inList).assertIsDisplayed()
        compose.onNode(hasText("Try again") and inList).assertDoesNotExist()
        compose.onNode(hasContentDescription("Dismiss") and inList).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun allRejectedBatchReadsTemporarilyReplaceTheListUndo() {
        chatApp.fixture.installArchiveCommands { request ->
            if (request.requestUrl?.pathSegments?.lastOrNull() == "mark-read")
                httpStatusResponse(409)
            else null
        }
        startList()
        chooseRowAction("Archive chat")
        val undo = hasText("Undo")
        waitOne(undo)

        openFilter("Mark all as read")
        val failure = hasText("Couldn’t mark chats as read.")
        waitOne(failure)
        compose.onNode(undo).assertDoesNotExist()
        text("Research").assert(stateDesc("Unread 1"))

        compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
        compose.onNode(failure).assertDoesNotExist()
        compose.onNode(undo).performClick()
        waitOne(hasTestTag("chat_$CHAT_PERSONAL"))
    }

    @Test
    fun archiveUndoExpiresAfterFiveSecondsAndKeepsTheArchive() {
        archivePersonalChatForUndo()
        val undo = text("Undo")
        compose.mainClock.advanceTimeBy(4_500)
        undo.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(800)
        undo.assertDoesNotExist()
        chatRow().assertDoesNotExist()
        openFilter("Archived")
        waitOne(hasTestTag("chat_$CHAT_PERSONAL"))
    }

    @Test
    fun archiveUndoRetainsTheAccessibilityTimeoutAcrossActivityRecreation() {
        val accessibility =
            checkNotNull(compose.activity.getSystemService(AccessibilityManager::class.java))
        shadowOf(accessibility).setInteractiveUiTimeout(8_000)
        try {
            archivePersonalChatForUndo()
            val undo = text("Undo")
            advanceUndoTimeBy(5_500)
            undo.assertIsDisplayed()
            compose.activityRule.scenario.recreate()
            undo.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(1_500)
            undo.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(1_400)
            undo.assertDoesNotExist()
        } finally {
            shadowOf(accessibility).setInteractiveUiTimeout(0)
        }
    }

    @Test
    fun replacementUndoStartsWithTheFullTimeout() {
        archivePersonalChatForUndo()
        advanceUndoTimeBy(2_000)
        openFilter("Archived")
        val row = hasTestTag("chat_$CHAT_PERSONAL")
        waitOne(row)
        chooseRowAction("Unarchive chat")
        val notice = hasText("Chat unarchived")
        waitOne(notice)
        compose.mainClock.advanceTimeBy(3_600)
        compose.onNode(notice).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_800)
        compose.onNode(notice).assertDoesNotExist()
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
        compose.mainClock.advanceTimeBy(millis)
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
        val listHost = inTag("chat_list_feedback")
        val conversationHost = inTag("conversation_feedback")
        val undo = hasText("Undo")
        waitOne(undo and conversationHost)

        setResearchExpanded(true)
        chooseRowAction("Archive chat", CHAT_IN_PROJECT)
        waitOne(undo and listHost)
        compose.onNode(undo and conversationHost).assertIsDisplayed()
        advanceUndoTimeBy(2_000)

        openFilter("Archived")
        chooseRowAction("Unarchive chat", CHAT_IN_PROJECT)
        val firstError = hasText("Couldn’t complete “Unarchive chat”.") and listHost
        waitOne(firstError)

        openFilter("Mark all as read")
        waitFor { currentList()?.markAllReadFailures?.isNotEmpty() == true }
        val secondError = hasText("Couldn’t mark chats as read.") and listHost
        compose.onNode(firstError).assertIsDisplayed()
        compose.onNode(secondError).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
        compose.onNode(secondError).assertIsDisplayed()
        compose.onNode(undo and conversationHost).assertDoesNotExist()
        compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
        compose.onNode(undo and listHost).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(1_250)
        compose.onNode(undo and listHost).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(2_750)
        compose.onNode(undo and listHost).assertDoesNotExist()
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
        fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/archive", "POST") { request ->
            commands.add(request)
            events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
            httpStatusResponse(204)
        }
        fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/unarchive", "POST") { request ->
            commands.add(request)
            check(releaseUnarchive.await(10, TimeUnit.SECONDS))
            events.add(25L to request.rowEvent(25, CHAT_PERSONAL, "unarchived"))
            httpStatusResponse(204)
        }
        releaseLatches(release, releaseUnarchive) {
            startList()
            val target = hasTestTag("chat_$CHAT_PERSONAL")
            val row = compose.onNode(target)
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
            waitFor { compose.runOnIdle { readback.count == 0L } }
            row.assertDoesNotExist()
            tag("conversation").assertExists()
            release.countDown()
            waitFor { compose.onAllNodes(target).fetchSemanticsNodes().isEmpty() }
            openFilter("Archived")
            val filterLabel = "Archived"
            val filterLayout = tag("chat_filter_heading", useUnmergedTree = true).textLayoutResult()
            assertEquals(filterLabel.length, filterLayout.getLineEnd(0, visibleEnd = true))
            scrollListTo(target)
            awaitRowActionSettled(CHAT_PERSONAL)
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Unarchive chat").performClick()
            waitFor { commands.size == 2 }
            row.assertDoesNotExist()
            text("Chat unarchived").assertDoesNotExist()
            releaseUnarchive.countDown()
            waitOne(hasText("Chat unarchived"))
            text("Undo").assertIsDisplayed()
            openFilter("Inbox")
            scrollListTo(target)
            row.assertExists()
            tag("conversation").assertExists()
            awaitRowActionSettled(CHAT_PERSONAL)
            assertEquals(
                listOf("archive", "unarchive"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )
            assertEquals(
                2,
                commands.mapNotNull { it.requestUrl?.queryParameter("eventId") }.distinct().size,
            )
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
        fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/rename", "POST") { request ->
            commands.add(request)
            val body = request.jsonCommandBody()
            renameEvent.set(
                chatEventWire(
                    id = body.getValue("eventId").jsonPrimitive.content,
                    seq = 24,
                    kind = "renamed",
                    title = body.getValue("title").jsonPrimitive.content,
                ),
            )
            renameResponse.await()
            httpStatusResponse(503)
        }
        fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/pin", "POST") { request ->
            commands.add(request)
            pinResponse.await()
            val rank = request.requestUrl?.queryParameter("pinOrder")
            events.add(
                25L to request.rowEvent(25, CHAT_PERSONAL, "pinned", ",\"pinOrder\":\"$rank\""),
            )
            httpStatusResponse(204)
        }
        fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/unpin", "POST") { request ->
            commands.add(request)
            events.add(26L to request.rowEvent(26, CHAT_PERSONAL, "unpinned"))
            httpStatusResponse(204)
        }
        releaseLatches(renameResponse, release, pinResponse) {
            startList()
            waitAnyText("Personal chat")
            val row = chatRow()
            fun choose(label: String) {
                row.performSemanticsAction(SemanticsActions.OnLongClick)
                text(label).performClick()
            }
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
            waitFor { compose.runOnIdle { renameEvent.get() != null } }
            row.assert(hasText("Personal chat"))
            renameResponse.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assert(hasText("Personal chat"))
            assertEquals(1, commands.size)
            events.add(24L to checkNotNull(renameEvent.get()))
            refreshWorkspaceChats()
            // Drain Android Main so the list worker can finish a prior read and start this one.
            waitFor { compose.runOnIdle { readback.count == 0L } }
            row.assert(hasText("Personal chat"))
            release.countDown()
            waitAnyText("Weekly brief")

            val pinned = stateDesc("Active, Pinned")
            val personal = hasTestTag("chat_$CHAT_PERSONAL")
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Rename chat").assertExists()
            text("Pin chat").performClick()
            waitAny(personal.and(stateDesc("Active, Pinned, Updating chat…")))
            pinResponse.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal.and(pinned))
            choose("Unpin chat")
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal.and(!pinned))
            tag("conversation").assertDoesNotExist()
            assertEquals(
                listOf("rename", "pin", "unpin"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )
            assertEquals(
                "Weekly brief",
                commands[0].jsonCommandBody().getValue("title").jsonPrimitive.content,
            )
            assertEquals("a0", commands[1].requestUrl?.queryParameter("pinOrder"))
            val renameId = commands[0].commandEventId()
            assertEquals(renameId, UUID.fromString(renameId).toString())
            assertEquals(
                3,
                (listOf(renameId) +
                        commands.drop(1).mapNotNull { it.requestUrl?.queryParameter("eventId") })
                    .distinct()
                    .size,
            )
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class ChatListProjectsRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun emptyListActionsWaitForTheFirstConfirmedChatSnapshot() {
        val app = chatApp
        val releaseChats = CountDownLatch(1)
        app.fixture.events = { request ->
            val initialRead = request.requestUrl?.queryParameter("sinceSeqId") == null
            if (initialRead) releaseChats.await()
            val events = if (initialRead) chatEventWire() else ""
            jsonResponse("""{"events":[$events],"hasMore":false}""")
        }
        val project = text("Research")
        val action = text("New chat in this Project")
        val archiveEmpty = text("No archived chats")
        releaseLatches(releaseChats) {
            app.responseGate.countDown()
            waitOne(hasText("Research"))
            scrollListTo(hasText("Research"))
            project.performClick()
            project.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse))
            action.assertDoesNotExist()

            openFilter("Archived")
            tag("chat_filter_heading").assert(hasText("Archived"))
            archiveEmpty.assertDoesNotExist()
            text("Back to Inbox").assertIsDisplayed().performClick()
            val _ = project.assertIsDisplayed()
        }

        waitOne(hasText("New chat in this Project"))
        val actionBounds = action.assertIsEnabled().bounds()
        assertTrue(actionBounds.right - actionBounds.left >= 48.dp)
        assertTrue(actionBounds.bottom - actionBounds.top >= 48.dp)
        val actionStyle =
            text("New chat in this Project", useUnmergedTree = true)
                .textLayoutResult()
                .layoutInput
                .style
        assertEquals(16.sp, actionStyle.fontSize)
        assertEquals(24.sp, actionStyle.lineHeight)
        assertEquals(FontWeight.Normal, actionStyle.fontWeight)
        openFilter("Archived")
        waitOne(hasText("No archived chats"))
        val emptyBounds = archiveEmpty.assertIsDisplayed().bounds()
        val backToInbox = text("Back to Inbox")
        val art = tag("content-empty-illustration").assertIsDisplayed().bounds()
        assertEquals(130f, (art.bottom - art.top).value, 1f)
        assertEquals(16f, (emptyBounds.top - art.bottom).value, 1f)
        assertTrue(art.top > backToInbox.bounds().bottom)
        assertEquals((emptyBounds.left + emptyBounds.right).value, (art.left + art.right).value, 2f)
        backToInbox.performClick()
        waitOne(hasText("New chat in this Project"))
        action.performClick()
        compose.onNode(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        desc("Send to Research").assertIsDisplayed()
        tag("message_input").assertIsDisplayed()
    }

    @Test
    fun aPopulatedProjectStartsItsOwnChatFromTheRowMenu() {
        startList()
        scrollListTo(hasText("Research"))
        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNode(hasText("Research").and(inTag("workspace_popup"))).assertDoesNotExist()
        text("New chat in this Project").performClick()
        compose.onNode(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        desc("Send to Research").assertIsDisplayed()
        tag("message_input").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun successfulProjectRenameClosesWithTheNameReturnedByTheServer() {
        val app = chatApp
        val writeSent = AtomicBoolean()
        val readbackStarted = CountDownLatch(1)
        val releaseReadback = CountDownLatch(1)
        val readEvents = app.fixture.projectEvents
        app.fixture.projectEvents = { request ->
            if (writeSent.get()) {
                readbackStarted.countDown()
                releaseReadback.await()
            }
            readEvents(request)
        }
        app.fixture.interceptCommand("/api/projects/$CHAT_PROJECT", "PATCH") {
            writeSent.set(true)
            jsonResponse(
                """{"id":"$CHAT_PROJECT","name":"Newer name","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}""",
            )
        }
        startList()

        releaseLatches(releaseReadback) {
            text("Research").longPress()
            text("Rename").performClick()
            val editor = desc("Project name")
            editor.performTextReplacement("Submitted name")
            editor.assertTextContains("Submitted name")
            text("Save").assertIsEnabled().performClick()
            waitOne(hasText("Newer name"))

            editor.assertDoesNotExist()
            text("Newer name").assertIsDisplayed()
            text("Project name saved").assertDoesNotExist()
            waitFor { readbackStarted.count == 0L }
            text("Newer name").longPress()
            text("Rename").assertIsEnabled().performClick()
            editor.assertTextContains("Newer name")
            val _ = text("Save").assertIsNotEnabled()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w450dp-h850dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun ambiguousProjectRenameReportsFailureForANewerDraftAndAppliesTheLateEventSilently() {
        val app = chatApp
        val pending = CountDownLatch(1)
        val writes = CopyOnWriteArrayList<String>()
        val reads = AtomicInteger()
        val committed = AtomicReference<String?>()
        app.fixture.interceptCommand("/api/projects/$CHAT_PROJECT", "PATCH") { request ->
            val body = request.jsonCommandBody()
            check(body.getValue("name").jsonPrimitive.content == "Field notes")
            writes.add(body.getValue("eventId").jsonPrimitive.content)
            pending.await()
            httpStatusResponse(503)
        }
        app.fixture.projectEvents = { request ->
            reads.incrementAndGet()
            val event =
                committed.get()?.takeIf { request.requestUrl?.queryParameter("sinceSeqId") == "0" }
            val rows =
                if (event == null) ""
                else
                    """{"id":"$event","seqId":1,"projectId":"$CHAT_PROJECT","kind":"renamed","name":"Field notes","createdAt":"$CHAT_DATE"}"""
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
            val nameTooLong = app.getString(R.string.chat_project_name_too_long, 120)
            val lengthError = text(nameTooLong, useUnmergedTree = true)
            lengthError.assertDoesNotExist()
            val fieldBounds = editor.bounds()
            val saveBounds = save.bounds()
            save.performClick()
            lengthError.assertIsDisplayed()
            editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, nameTooLong))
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
            val saving = text(app.getString(UiR.string.settings_saving))
            assertEquals(saveBounds, saving.assertIsNotEnabled().bounds())
            text("Cancel").assertIsNotEnabled()
            assertEquals("Research", currentList()?.projects?.single()?.name)
            editor.performTextReplacement("New project draft")
            editor.performTextInputSelection(TextRange(2, 6))
        }
        val failure = "Couldn’t save. Your changes are kept."
        waitOne(hasText(failure))
        editor.assertTextContains("New project draft").assertIsFocused()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, failure))
        assertEquals(TextRange(2, 6), editor.selectionRange())
        save.assertIsEnabled()
        assertEquals(beforeSaveReads, reads.get())
        assertEquals("Research", currentList()?.projects?.single()?.name)
        committed.set(writes.single())
        refreshWorkspaceChats()
        waitFor { currentList()?.projects?.singleOrNull()?.name == "Field notes" }
        editor.assertTextContains("New project draft")
        save.assertIsEnabled()
        text(failure).assertDoesNotExist()
        text("Project name saved").assertDoesNotExist()
        editor.performTextReplacement("  Field notes  ")
        save.assertIsNotEnabled()
        assertEquals(1, writes.size)
        text("Cancel").performClick()
        editor.assertDoesNotExist()
        text("Field notes").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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

                scrollListTo(hasTestTag("chat_$CHAT_PERSONAL"))
                chat.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
                waitAnyText("Chat archived")
                projectChild.assertIsDisplayed().bounds().top
            }
        waitFor { currentList()?.projectRenameRejection?.projectId == CHAT_PROJECT }
        text("Research").assertIsDisplayed()
        assertEquals(positionBeforeRejection, projectChild.bounds().top)
        val undo = text("Undo").assertIsDisplayed().assertIsEnabled()

        undo.performClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        chat.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun keyboardMoveFocusesTheCollapsedDestinationWithoutOpeningIt() = withKeyboardProjectMove {
        chatRow().focusAndPress(Key.Menu)
        text("Move chat").focusAndPress(Key.Enter)
        chooseResearchByKeyboard()

        assertCollapsedProjectMove()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMoveFocusesTheVisibleProjectWhenTheFilterExcludesTheChat() =
        withKeyboardProjectMove {
            openPersonalConversation()
            openFilter("Unread")

            val filterHeading = tag("chat_filter_heading")
            filterHeading.assert(hasText("Unread"))
            chatRow().assertDoesNotExist()
            text("Research").assertIsDisplayed()

            chooseConversationMove()

            assertCollapsedProjectMove()
            filterHeading.assert(hasText("Unread"))
            text("Hello history").assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMovePickerFocusesTheCollapsedDestinationInTheVisibleList() =
        withKeyboardProjectMove(includeSecondProject = true) {
            openPersonalConversation()
            openConversationMovePicker()
            val picker = hasAnyAncestor(isDialog())
            val create = compose.onNode(hasText("New Project") and picker).bounds()
            val research = compose.onNode(hasText("Research") and picker).bounds()
            assertTrue(create.top < research.top)
            compose.onNode(hasText("Archived destination") and picker).assertDoesNotExist()
            chooseResearchByKeyboard()

            assertCollapsedProjectMove()
            text("Personal chat").assertIsDisplayed()
            text("Hello history").assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun compactConversationMoveKeepsTheOriginFocusedAndSettlesSilently() = withKeyboardProjectMove {
        openPersonalConversation()
        chooseConversationMove()

        assertMoveSettledSilently()
        tag("chat_list").assertDoesNotExist()
        desc("Chat actions").assertIsFocused()
        text("Hello history").assertIsDisplayed()

        clickBack()
        tag("chat_list").assertIsDisplayed()
        chatRow().assertDoesNotExist()
        tag("chat_list_feedback").assertDoesNotExist()
    }

    private fun withKeyboardProjectMove(
        includeSecondProject: Boolean = false,
        block: () -> Unit,
    ) = withKeyboardMode { app ->
        if (includeSecondProject) {
            app.fixture.projects = {
                jsonResponse(
                    """{"projects":[
                      {"id":"$CHAT_PROJECT","name":"Research","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},
                      {"id":"77777777-7777-4777-8777-777777777777","name":"Delivery","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"},
                      {"id":"88888888-8888-4888-8888-888888888888","name":"Archived destination","archived":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}
                    ],"latestEventId":null,"latestSeqId":0}""",
                )
            }
        }
        val events = app.fixture.rowEventTail()
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/project", "PUT") { request ->
            val body = request.jsonCommandBody()
            val eventId = body.getValue("eventId").jsonPrimitive.content
            assertEquals(CHAT_PROJECT, body.getValue("projectId").jsonPrimitive.content)
            events +=
                24L to
                    chatEventWire(
                        id = eventId,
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
        waitOne(hasText("Hello history"))
    }

    private fun chooseConversationMove() {
        openConversationMovePicker()
        chooseResearchByKeyboard()
    }

    private fun openConversationMovePicker() {
        desc("Chat actions").focusAndPress(Key.Enter)
        text("Move chat").focusAndPress(Key.Enter)
    }

    private fun chooseResearchByKeyboard() {
        compose.onNode(hasText("Research") and hasAnyAncestor(isDialog())).focusAndPress(Key.Enter)
    }

    private fun assertCollapsedProjectMove() {
        assertMoveSettledSilently()
        compose
            .onNode(hasText("Research") and inTag("chat_list"))
            .assertIsFocused()
            .assert(SemanticsMatcher.keyIsDefined(SemanticsActions.Expand))
        chatRow().assertDoesNotExist()
        text("Project chat").assertDoesNotExist()
    }

    private fun assertMoveSettledSilently() {
        waitFor {
            val list = currentList() ?: return@waitFor false
            CHAT_PERSONAL !in list.pendingRowActions &&
                list.confirmedThreads.any { it.id == CHAT_PERSONAL && it.projectId == CHAT_PROJECT }
        }
        tag("chat_list_feedback").assertDoesNotExist()
        tag("conversation_feedback").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun optimisticProjectDeletionClosesDialogImmediatelyAndRollsBackWithSnackbar() =
        withKeyboardMode { app ->
            val deleteIds = CopyOnWriteArrayList<String>()
            val initialEvents = app.fixture.events
            app.fixture.events = { request ->
                if (request.requestUrl?.queryParameter("sinceSeqId") != null) initialEvents(request)
                else
                    jsonResponse(
                        """{"events":[${chatEventWire()},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, extra = ",\"projectId\":\"$CHAT_PROJECT\"", title = "Project chat")},${chatEventWire(id = "00000024-0000-4000-8000-000000000000", seq = 24, kind = "pinned", extra = ",\"pinOrder\":\"a0\"")},${chatEventWire(id = "00000025-0000-4000-8000-000000000000", seq = 25, thread = CHAT_IN_PROJECT, kind = "pinned", extra = ",\"pinOrder\":\"a2\"")}],"hasMore":false}""",
                    )
            }
            val (_, releaseDelete) =
                app.fixture.holdProjectDelete(503, retryAfter = "0") {
                    deleteIds += it.commandEventId()
                }
            startList()
            val projectRow = text("Research")
            projectRow.focusAndPress(Key.Menu)
            text("Delete Project").performClick()
            text("Delete Project?").assertIsDisplayed()
            compose
                .onNode(hasText("Research", substring = true).and(hasAnyAncestor(isDialog())))
                .assertIsDisplayed()
            assertEquals(0, deleteIds.size)
            text("Cancel").performClick()
            text("Delete Project?").assertDoesNotExist()
            projectRow.assertIsFocused()

            projectRow.performKeyInput { pressKey(Key.Menu) }
            text("Delete Project").performClick()
            text("Delete Project?").assertIsDisplayed()
            releaseLatches(releaseDelete) {
                text("Delete Project").assertIsEnabled().performClick()
                text("Delete Project?").assertDoesNotExist()
                text("Research").assertDoesNotExist()
                chatRow().assertIsDisplayed()
                chatRow(CHAT_IN_PROJECT).assertIsDisplayed()
                assertTrue(
                    chatRow().fetchSemanticsNode().boundsInRoot.top <
                        chatRow(CHAT_IN_PROJECT).fetchSemanticsNode().boundsInRoot.top,
                )
                waitFor { deleteIds.size == 1 }
            }
            val inListFeedback = inTag("chat_list_feedback")
            val failure = hasText("Couldn’t delete the Project.") and inListFeedback
            waitOne(failure)
            text("Delete Project?").assertDoesNotExist()
            text("Research").assertIsDisplayed()
            compose.onNode(failure).assertIsDisplayed()
            compose.onNode(hasText("Try again") and inListFeedback).assertDoesNotExist()
            assertEquals(3, deleteIds.size)
            assertEquals(1, deleteIds.distinct().size)
            assertEquals(
                CHAT_PROJECT,
                currentList()?.threads?.single { it.id == CHAT_IN_PROJECT }?.projectId,
            )
        }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun unknownProjectDeletionDoesNotReplayFeedbackAfterLeavingTheList() {
        val (deleteStarted, releaseDelete) =
            chatApp.fixture.holdProjectDelete(503, retryAfter = "0")
        startList()
        releaseLatches(releaseDelete) {
            confirmProjectDelete()
            waitFor { deleteStarted.count == 0L }
            text("Delete Project?").assertDoesNotExist()
            chatRow().performClick()
            tag("chat_list").assertDoesNotExist()

            releaseDelete.countDown()
            waitFor { currentList()?.let { it.projectList.pendingDeletes.isEmpty() } == true }
            val failure = "Couldn’t delete the Project."
            text(failure).assertDoesNotExist()

            clickBack()
            text("Research").assertIsDisplayed()
            text(failure).assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun movingAChatPreservesAQueuedProjectDeletionError() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        val (deleteStarted, releaseDelete) = app.fixture.holdProjectDelete(409)
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/archive") {
            httpStatusResponse(400)
        }
        app.fixture.interceptCommand("/api/chat-threads/$CHAT_PERSONAL/project") { request ->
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
        val inListFeedback = inTag("chat_list_feedback")
        val archiveError = hasText("Couldn’t complete “Archive chat”.") and inListFeedback
        val projectError = hasText("Couldn’t delete the Project.") and inListFeedback
        releaseLatches(releaseDelete) {
            confirmProjectDelete()
            waitFor { deleteStarted.count == 0L }
            text("Delete Project?").assertDoesNotExist()

            chooseRowAction("Archive chat")
            waitOne(archiveError)

            releaseDelete.countDown()
            waitFor {
                val list = currentList() ?: return@waitFor false
                list.projectList.pendingDeletes.isEmpty() &&
                    list.projectList.deleteFeedback.singleOrNull()?.projectId == CHAT_PROJECT
            }
            compose.onNode(archiveError).assertIsDisplayed()
            compose.onNode(projectError).assertDoesNotExist()
            chooseRowAction("Move chat")
            compose.onNode(hasText("Research") and hasAnyAncestor(isDialog())).performClick()
            waitFor {
                currentList()?.threads?.singleOrNull { it.id == CHAT_PERSONAL }?.projectId ==
                    CHAT_PROJECT
            }

            compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
            val _ = compose.onNode(projectError).assertIsDisplayed()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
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
            val since = request.requestUrl?.queryParameter("sinceSeqId")?.toLong() ?: 0
            val id = deletionId.get()
            val tail =
                if (id == null || since >= 1) ""
                else
                    """{"id":"$id","seqId":1,"projectId":"$CHAT_PROJECT","kind":"deleted","name":null,"createdAt":"$CHAT_DATE"}"""
            jsonResponse("""{"events":[$tail],"hasMore":false}""")
        }
        fixture.interceptCommand("/api/projects/$CHAT_PROJECT", "DELETE") { request ->
            events +=
                24L to
                    chatEventWire(
                        id = "00000024-0000-4000-8000-000000000000",
                        seq = 24,
                        thread = CHAT_IN_PROJECT,
                        kind = "project_updated",
                        extra = ",\"projectId\":null",
                    )
            deletionId.set(request.commandEventId())
            httpStatusResponse(204)
        }
        startList()
        confirmProjectDelete()

        text("Delete Project?").assertDoesNotExist()
        text("Research").assertDoesNotExist()
        waitFor {
            val state = currentList() ?: return@waitFor false
            state.projects.isEmpty() && state.projectList.pendingDeletes.isEmpty()
        }
        val deletionMessage = "Project deleted and its chats moved outside Projects."
        assertNull(currentList()?.threads?.single { it.id == CHAT_IN_PROJECT }?.projectId)
        assertEquals(
            CHAT_PROJECT,
            currentList()?.confirmedThreads?.single { it.id == CHAT_IN_PROJECT }?.projectId,
        )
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
        val initial =
            seed(17, CHAT_PERSONAL, "First Project pin", "a0", true) +
                seed(19, neighbor, "Neighbor pin", "a1", true) +
                seed(21, CHAT_IN_PROJECT, "Tied Project pin", "a1", true) +
                seed(23, outside, "Outside pin", "a1", false)
        fixture.events = {
            jsonResponse("""{"events":[${initial.joinToString(",")}],"hasMore":false}""")
        }
        val events = fixture.rowEventTail()
        val rejectMoved = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        fixture.commandResponse = { request ->
            val url = request.requestUrl
            if (request.method != "POST" || url?.pathSegments?.lastOrNull() != "pin-order") null
            else {
                val id = url.pathSegments[2]
                commands.add(request)
                if (id == CHAT_PERSONAL && rejectMoved.get()) httpStatusResponse(503)
                else {
                    val seq = 24L + commands.size
                    val body = request.jsonCommandBody()
                    events.add(
                        seq to
                            chatEventWire(
                                id = body.getValue("eventId").jsonPrimitive.content,
                                seq = seq,
                                thread = id,
                                kind = "sort_touched",
                                extra = ",\"pinOrder\":${body.getValue("pinOrder")}",
                            ),
                    )
                    httpStatusResponse(204)
                }
            }
        }
        startList()
        setResearchExpanded(true)
        val first = chatRow()
        val target = chatRow(neighbor)
        fun moveDown() {
            first.performSemanticsAction(SemanticsActions.OnLongClick)
            text("Move up").assertDoesNotExist()
            text("Move down").performClick()
        }
        val failedMove = "Couldn’t complete “Move down”."
        moveDown()
        waitAnyText(failedMove)
        text("Refresh chats").assertDoesNotExist()
        assertTrue(
            first.fetchSemanticsNode().boundsInRoot.top <
                target.fetchSemanticsNode().boundsInRoot.top,
        )
        assertEquals(2, commands.size)
        val lost = commands.last().jsonCommandBody()
        events.add(
            26L to
                chatEventWire(
                    id = lost.getValue("eventId").jsonPrimitive.content,
                    seq = 26,
                    kind = "sort_touched",
                    extra = ",\"pinOrder\":${lost.getValue("pinOrder")}",
                ),
        )
        refreshWorkspaceChats()
        waitFor {
            currentList()?.confirmedThreads?.single { it.id == CHAT_PERSONAL }?.pinOrder == "a2"
        }
        compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
        text(failedMove).assertDoesNotExist()
        rejectMoved.set(false)
        first.performSemanticsAction(SemanticsActions.OnLongClick)
        text("Move up").performClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        waitFor {
            first.fetchSemanticsNode().boundsInRoot.top <
                target.fetchSemanticsNode().boundsInRoot.top
        }
        val tied = chatRow(CHAT_IN_PROJECT)
        assertTrue(
            first.fetchSemanticsNode().boundsInRoot.top <
                tied.fetchSemanticsNode().boundsInRoot.top,
        )
        assertEquals(
            listOf(CHAT_IN_PROJECT to "a3", CHAT_PERSONAL to "a2", CHAT_PERSONAL to "a0"),
            commands.map { command ->
                command.requestUrl?.pathSegments?.get(2) to
                    command.jsonCommandBody().getValue("pinOrder").jsonPrimitive.content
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
            confirmProjectDelete(compose.onNode(hasText("Research") and inTag("chat_list")))
            waitFor { deleteStarted.count == 0L }
            text("Delete Project?").assertDoesNotExist()
            text("Research").assertDoesNotExist()
            assertNull(currentList()?.threads?.single { it.id == CHAT_IN_PROJECT }?.projectId)
        }
        waitOne(hasText("Couldn’t delete the Project.") and inTag("chat_list_feedback"))
        waitFor { compose.onAllNodesWithText("Research").fetchSemanticsNodes().size == 2 }
        assertEquals(
            CHAT_PROJECT,
            currentList()?.threads?.single { it.id == CHAT_IN_PROJECT }?.projectId,
        )
    }
}
