package ai.okou.android

import ai.okou.android.api.generated.UserPreferencesColorTheme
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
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
    fun rejectedChatRenameKeepsEditingStateFromTheListAndConversation() {
        val app = enableKeyboardMode()
        val requests = AtomicInteger()
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                requests.incrementAndGet()
                statusResponse(400)
            } else null
        }
        startList()
        val editor = compose.onNode(hasSetTextAction() and hasContentDescription("New name"))
        val failure = "Couldn’t save. Your changes are kept."

        fun rejectRename(proposed: String) {
            compose.onNodeWithText("Rename chat").performClick()
            val save = compose.onNodeWithText("Save")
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
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText(failure).assertDoesNotExist()
        }

        val personal = chatRow()
        personal.focusAndPress(Key.Menu)
        rejectRename("Draft list title")
        personal.assertIsFocused()
        personal.performClick()
        val actions = compose.onNodeWithContentDescription("Chat actions")
        actions.focusAndPress(Key.Enter)
        rejectRename("Draft conversation title")
        actions.assertIsFocused()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        assertEquals(2, requests.get())
    }

    @Test
    fun cancellingProjectRenameRestoresTheKeyboardOriginAfterRecreation() {
        enableKeyboardMode()
        startList()
        val project = compose.onNodeWithText("Research")
        val editor = compose.onNodeWithContentDescription("Project name")
        project.focusAndPress(Key.Menu)
        compose.onNodeWithText("Rename").performClick()
        compose.onNodeWithText("Cancel").performClick()
        project.assertIsFocused()

        project.performKeyInput { pressKey(Key.Menu) }
        compose.onNodeWithText("Rename").performClick()
        editor.assertIsFocused()

        compose.activityRule.scenario.recreate()
        editor.assertIsFocused()
        compose.onNodeWithText("Cancel").performClick()

        editor.assertDoesNotExist()
        project.assertIsFocused()
    }

    @Test
    fun chatRenameUsesTheLatestConfirmedNameWhileKeepingEditsAndSelection() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        startList()
        chatRow().longPress()
        compose.onNodeWithText("Rename chat").performClick()
        val editor = compose.onNodeWithContentDescription("New name")
        val save = compose.onNodeWithText("Save")
        val saveBounds = save.getUnclippedBoundsInRoot()
        compose.onNodeWithText("Leading and trailing spaces are removed.").assertDoesNotExist()
        editor.performTextReplacement("")
        val required = app.getString(R.string.chat_rename_required)
        compose.onNodeWithText(required, useUnmergedTree = true).assertIsDisplayed()
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, required))
        save.assertIsNotEnabled()
        assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
        editor.performTextReplacement("Personal chat")

        fun publishTitle(sequence: Long, eventId: String, title: String) {
            events.add(
                sequence to chatEventWire(eventId, sequence, kind = "renamed", title = title),
            )
            refreshWorkspaceChats()
            waitFor {
                currentList()?.confirmedThreads?.any {
                    it.id == CHAT_PERSONAL && it.title == title
                } == true
            }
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
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename")
                statusResponse(400)
            else null
        }
        startList()
        val row = chatRow()
        row.longPress()
        compose.onNodeWithText("Rename chat").performClick()
        val editor = compose.onNodeWithContentDescription("New name")
        editor.performTextReplacement("First title")
        compose.onNodeWithText("Save").performClick()
        waitOne(hasText("Couldn’t save. Your changes are kept."))

        editor.performTextReplacement("New draft")
        editor.performTextInputSelection(TextRange(0, 3))
        events.add(
            24L to chatEventWire(HISTORY_LAST_EVENT, 24, kind = "renamed", title = "First title"),
        )
        refreshWorkspaceChats()
        waitFor {
            currentList()?.confirmedThreads?.any {
                it.id == CHAT_PERSONAL && it.title == "First title"
            } == true
        }

        editor.assertTextContains("New draft").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        compose.onNodeWithText("Save").assertIsEnabled()
    }

    @Test
    fun renamingFromTheConversationShowsTheConfirmedTitleWithoutASnackbar() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                val body = request.jsonCommandBody()
                val id = body.getValue("eventId").jsonPrimitive.content
                val title = body.getValue("title").jsonPrimitive.content
                events += 24L to chatEventWire(id, 24, CHAT_PERSONAL, "renamed", title = title)
                statusResponse(204)
            } else null
        }
        startList()
        chatRow().performClick()
        openChatAction("Rename chat")
        val editor = compose.onNodeWithContentDescription("New name")
        editor.performTextReplacement("Renamed conversation")
        compose.onNodeWithText("Save").performClick()

        waitOne(hasText("Renamed conversation") and !hasSetTextAction())
        editor.assertDoesNotExist()
        compose.onNodeWithText("Renamed conversation").assertIsDisplayed()
        compose.onNodeWithText("Chat title saved").assertDoesNotExist()
    }

    @Test
    fun chatRenameClosesWhenItsEventArrivesWithALaterTitle() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        val submittedId = AtomicReference<String>()
        val releaseWrite = CountDownLatch(1)
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                submittedId.set(request.commandEventId())
                releaseWrite.await()
                statusResponse(204)
            } else null
        }
        startList()

        try {
            val row = chatRow()
            row.longPress()
            compose.onNodeWithText("Rename chat").performClick()
            val editor = compose.onNodeWithContentDescription("New name")
            editor.performTextReplacement("Submitted title")
            compose.onNodeWithText("Save").performClick()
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
            waitFor {
                currentList()?.confirmedThreads?.any {
                    it.id == CHAT_PERSONAL && it.title == "Newer title"
                } == true
            }

            editor.assertDoesNotExist()
            row.assert(hasText("Newer title"))
            compose.onNodeWithText("Chat title saved").assertDoesNotExist()
            row.longPress()
            compose.onNodeWithText("Rename chat").performClick()
            editor.assertTextContains("Newer title")
            compose.onNodeWithText("Save").assertIsNotEnabled()
        } finally {
            releaseWrite.countDown()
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
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                val body = request.jsonCommandBody()
                val name = body.getValue("title").jsonPrimitive.content
                val id = body.getValue("eventId").jsonPrimitive.content
                if (requests.incrementAndGet() == 1) {
                    check(name == "Design notes")
                    firstEvent.set(id)
                    releaseFirstWrite.await()
                    statusResponse(503)
                } else {
                    check(name == "New draft")
                    check(id != firstEvent.get())
                    events.add(26L to chatEventWire(id, 26, CHAT_PERSONAL, "renamed", title = name))
                    statusResponse(204)
                }
            } else null
        }
        startList()
        chatRow().longPress()
        compose.onNodeWithText("Rename chat").performClick()
        val editor = compose.onNodeWithContentDescription("New name")
        editor.assertWidthIsEqualTo(608.dp)
        val bounds = editor.getUnclippedBoundsInRoot()
        assertTrue(bounds.bottom - bounds.top >= 56.dp)
        editor.performTextReplacement("   Design notes  ")
        val selection = TextRange(3, 9)
        editor.performTextInputSelection(selection)
        val save = compose.onNodeWithText("Save")
        val saveBounds = save.getUnclippedBoundsInRoot()
        val beforeSave = reads.get()
        try {
            save.performClick()
            waitFor { firstEvent.get() != null }
            compose.onNodeWithText("Saving…").assertIsNotEnabled()
            editor.performTextReplacement("New draft")
            editor.performTextInputSelection(selection)
        } finally {
            releaseFirstWrite.countDown()
        }
        val failure = "Couldn’t save. Your changes are kept."
        waitOne(hasText(failure, substring = false))
        editor.assertTextContains("New draft")
        editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, failure))
        assertEquals(selection, editor.selectionRange())
        assertEquals(saveBounds, save.assertIsEnabled().getUnclippedBoundsInRoot())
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
        waitFor {
            currentList()?.confirmedThreads?.any {
                it.id == CHAT_PERSONAL && it.title == "Remote title"
            } == true
        }
        editor.assertTextContains("New draft")
        compose.onNodeWithText(failure).assertDoesNotExist()
        compose.onNodeWithText("Chat title saved").assertDoesNotExist()
        save.assertIsEnabled().performClick()
        waitOne(hasTestTag("chat_$CHAT_PERSONAL") and hasText("New draft"))
        editor.assertDoesNotExist()
        compose.onNodeWithText("New draft").assertIsDisplayed()
        compose.onNodeWithText("Chat title saved").assertDoesNotExist()
        assertEquals(2, requests.get())
    }

    @Test
    fun renameReceiptKeepsTheOldTitleWhenReenteredWhileSaving() {
        val app = chatApp
        val events = app.fixture.rowEventTail()
        val releaseWrite = CountDownLatch(1)
        val started = CountDownLatch(1)
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/rename") {
                val id = request.commandEventId()
                started.countDown()
                releaseWrite.await()
                events.add(
                    24L to
                        chatEventWire(id, 24, CHAT_PERSONAL, "renamed", title = "Submitted title"),
                )
                statusResponse(204)
            } else null
        }
        startList()
        chatRow().longPress()
        compose.onNodeWithText("Rename chat").performClick()
        val editor = compose.onNodeWithContentDescription("New name")
        val save = compose.onNodeWithText("Save")
        editor.performTextReplacement("Submitted title")
        try {
            save.performClick()
            waitFor { started.count == 0L }
            compose.onNodeWithText("Saving…").assertIsNotEnabled()
            editor.performTextReplacement("Personal chat")
            editor.performTextInputSelection(TextRange(0, 3))
            editor.assertTextContains("Personal chat").assertIsFocused()
        } finally {
            releaseWrite.countDown()
        }
        waitOne(hasText("Save") and isEnabled())
        editor.assertTextContains("Personal chat").assertIsFocused()
        assertEquals(TextRange(0, 3), editor.selectionRange())
        editor.performTextReplacement("Submitted title")
        save.assertIsNotEnabled()
        editor.assertIsDisplayed()
        compose.onNodeWithText("Chat title saved").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w760dp-h400dp")
    fun chatRenameKeepsTheEditorAndActionsReachableInAShortWindow() {
        startList()
        chatRow().longPress()
        compose.onNodeWithText("Rename chat").performClick()
        compose.onNodeWithContentDescription("New name").assertIsDisplayed()
        compose.onNodeWithText("Save").assertIsDisplayed()
        compose.onNodeWithText("Cancel").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").assertIsDisplayed().performClick()
        compose.onNodeWithContentDescription("New name").assertDoesNotExist()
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

    protected val chatApp: ChatListApplication
        get() = compose.activity.application as ChatListApplication

    private fun sessionReady() =
        checkNotNull(
            ViewModelProvider(compose.activity)[SessionModel::class.java].uiState.value.ready,
        )

    protected fun readySession() = compose.runOnIdle { sessionReady() }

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

    protected fun currentList() = compose.runOnIdle {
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

private fun statusResponse(code: Int) = MockResponse().setResponseCode(code)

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

private fun SemanticsNodeInteraction.textLayout(): TextLayoutResult {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    return layouts.single()
}

private fun SemanticsNodeInteraction.selectionRange(): TextRange =
    fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange]

private fun RecordedRequest.commandEventId() =
    Json.parseToJsonElement(body.clone().readUtf8())
        .jsonObject
        .getValue("eventId")
        .jsonPrimitive
        .content

private fun ChatListRootTestFixture.enableKeyboardMode(): ChatListApplication {
    InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
    compose.activityRule.scenario.recreate()
    return compose.activity.application as ChatListApplication
}

private fun ChatListRootTestFixture.withKeyboardMode(
    recreate: Boolean = true,
    block: () -> Unit,
) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    try {
        if (recreate) compose.activityRule.scenario.recreate()
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}

private fun ChatListRootTestFixture.withManualClock(block: () -> Unit) {
    compose.mainClock.autoAdvance = false
    try {
        block()
    } finally {
        compose.mainClock.autoAdvance = true
    }
}

private fun ChatListRootTestFixture.pressSystemBack() {
    compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
}

private fun ChatListRootTestFixture.openFilter(label: String) {
    compose.onNodeWithContentDescription("Filter").performClick()
    compose.onNodeWithText(label).performClick()
}

private fun ChatListRootTestFixture.openChatAction(label: String) {
    compose.onNodeWithContentDescription("Chat actions").performClick()
    compose.onNodeWithText(label).performClick()
}

private fun ChatListRootTestFixture.openWorkspaceSearch(
    type: String? = null,
    query: String? = null,
) {
    compose.onNodeWithContentDescription("Search workspace").performClick()
    if (type != null) compose.onNodeWithTag("search_type_$type").performClick()
    if (query != null) compose.onNodeWithTag("chat_search_query").performTextInput(query)
}

private fun ChatListRootTestFixture.chatRow(id: String = CHAT_PERSONAL) =
    compose.onNodeWithTag("chat_$id")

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

private fun ChatListApiFixture.installArchiveCommands(
    threadId: String = CHAT_PERSONAL,
    extra: MutableList<Pair<Long, String>>.(RecordedRequest) -> MockResponse? = { null },
): MutableList<Pair<Long, String>> {
    val events = rowEventTail()
    commandResponse = { request ->
        when (request.requestUrl?.encodedPath) {
            "/api/chat-threads/$threadId/archive" -> {
                events.add(24L to request.rowEvent(24, threadId, "archived"))
                statusResponse(204)
            }
            "/api/chat-threads/$threadId/unarchive" -> {
                events.add(25L to request.rowEvent(25, threadId, "unarchived"))
                statusResponse(204)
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
        val composer = compose.onNodeWithTag("chat_input_card", useUnmergedTree = true)
        val editor = hasTestTag("message_input") and hasSetTextAction()
        fun assertAligned() {
            waitOne(editor)
            val action = newChat.assertIsDisplayed().getUnclippedBoundsInRoot()
            val card = composer.assertIsDisplayed().getUnclippedBoundsInRoot()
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
        try {
            startList()
            glyph.assertDoesNotExist()
            val before = title.getUnclippedBoundsInRoot()
            val rowBounds = row.getUnclippedBoundsInRoot()
            assertEquals(16.dp, before.left - rowBounds.left)
            assertEquals(56.dp, rowBounds.bottom - rowBounds.top)
            val activity = row.fetchSemanticsNode().config[SemanticsProperties.StateDescription]

            releaseIndex.countDown()
            waitFor { currentList()?.draftThreadIds == setOf(CHAT_PERSONAL) }
            row.performClick().assertIsSelected()
            val icon = glyph.getUnclippedBoundsInRoot()
            val marked = title.getUnclippedBoundsInRoot()
            assertEquals(18.dp, icon.right - icon.left)
            assertEquals(8.dp, marked.left - icon.right)
            assertEquals(26.dp, marked.left - before.left)
            assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
            assertEquals(
                "$activity, Has draft",
                row.fetchSemanticsNode().config[SemanticsProperties.StateDescription],
            )

            val editor = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
            waitOne(hasTestTag("message_input") and hasSetTextAction())
            editor.performTextInput("A local draft")
            editor.performTextReplacement("")
            glyph.assertDoesNotExist()
            assertEquals(before.left, title.getUnclippedBoundsInRoot().left)
            assertEquals(
                activity,
                row.fetchSemanticsNode().config[SemanticsProperties.StateDescription],
            )
            editor.performTextInput("A local draft")
            glyph.assertExists()
        } finally {
            releaseIndex.countDown()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = ChatListApplication::class)
internal class ChatListRootTest : ChatListRootTestFixture() {
    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun inPlaceRowMenuActionReturnsFocusToItsKeyboardTrigger() {
        enableKeyboardMode()
        startList()
        val target = hasTestTag("chat_$CHAT_PERSONAL")
        compose.onNodeWithTag("chat_list").performScrollToNode(target)
        val row = compose.onNode(target)
        row.focusAndPress(Key.Menu)
        compose.onNodeWithText("Pin chat").performClick()
        row.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun projectKeepsItsTitleBoundsAndKeyboardFocusWhenItsStatusRefreshes() {
        val app = enableKeyboardMode()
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
            else jsonResponse("""{"threads":{},"unreadAt":{}}""")
        }
        startList()
        val project = compose.onNodeWithText(name)
        val title = compose.onNodeWithText(name, useUnmergedTree = true)
        project.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val before = title.getUnclippedBoundsInRoot()
        val header = project.getUnclippedBoundsInRoot()
        assertEquals(56f, (header.bottom - header.top).value, 1f)

        running.set(true)
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(indicators = true))
        waitOne(hasText(name) and stateDesc("Active 1"))
        project.assertIsFocused()
        assertEquals(before, title.getUnclippedBoundsInRoot())
        assertEquals(header, project.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun projectToggleReflowsFollowingRowsWhileKeepingItsKeyboardFocus() {
        enableKeyboardMode()
        startList()
        val expansion = readySession().projectExpansion
        waitFor { expansion.state.value.expandedIds != null }
        val heading = hasText("Research")
        val project = compose.onNode(heading)
        val followingChat = chatRow()
        project.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val header = project.getUnclippedBoundsInRoot()
        val collapsedTop = followingChat.getUnclippedBoundsInRoot().top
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
                assertEquals(header, project.getUnclippedBoundsInRoot())
            }

            toggle(Key.Enter, SemanticsActions.Collapse)
            val openingTop = followingChat.getUnclippedBoundsInRoot().top
            compose.mainClock.advanceTimeBy(250)
            val expandedTop = followingChat.getUnclippedBoundsInRoot().top
            assertTrue(
                "Opening row is in motion: $collapsedTop, $openingTop, $expandedTop",
                openingTop > collapsedTop && openingTop < expandedTop,
            )

            val child = chatRow(CHAT_IN_PROJECT).getUnclippedBoundsInRoot()
            assertEquals(header.bottom, child.top)
            assertEquals(child.bottom, expandedTop)
            assertEquals(24f, (child.left - header.left).value, 1f)
            assertEquals(56f, (child.bottom - child.top).value, 1f)

            toggle(Key.Spacebar, SemanticsActions.Expand)
            val closingTop = followingChat.getUnclippedBoundsInRoot().top
            assertTrue(
                "Closing row is in motion: $collapsedTop, $closingTop, $expandedTop",
                closingTop > collapsedTop && closingTop < expandedTop,
            )
            compose.mainClock.advanceTimeBy(250)
            assertEquals(collapsedTop, followingChat.getUnclippedBoundsInRoot().top)
            chatRow(CHAT_IN_PROJECT).assertDoesNotExist()

            compose.runOnIdle { animationScale.floatValue = 0f }
            toggle(Key.Enter, SemanticsActions.Collapse)
            assertEquals(expandedTop, followingChat.getUnclippedBoundsInRoot().top)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun workspaceSearchPillOpensUnifiedHubCategoriesOnNarrowScreen() {
        startList()
        val search = compose.onNodeWithContentDescription("Search workspace")
        search.assertIsDisplayed().assertIsEnabled().assertHasClickAction().performClick()
        for (tag in
            listOf(
                "search_type_All",
                "search_type_Chats",
                "search_type_Messages",
                "search_type_Artifacts",
                "search_type_Workflows",
                "search_type_Connectors",
            )) {
            compose.onNodeWithTag(tag).performScrollTo().assertIsDisplayed()
        }
        compose.onNodeWithContentDescription("Back").performClick()
        search.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w280dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun connectorChipLabelFitsOnTheNarrowHub() {
        startList()
        openWorkspaceSearch()
        compose.onNodeWithTag("search_type_Connectors").performScrollTo().assertIsDisplayed()
        val connectorLabel = "Connectors"
        val connectorLayout =
            compose.onNodeWithText(connectorLabel, useUnmergedTree = true).textLayout()
        assertEquals(1, connectorLayout.lineCount)
        assertEquals(connectorLabel.length, connectorLayout.getLineEnd(0, visibleEnd = true))
        assertTrue(connectorLayout.size.width >= connectorLayout.multiParagraph.maxIntrinsicWidth)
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
            statusResponse(503)
        }
        try {
            startList()
            waitFor { compose.runOnIdle { entered.count == 0L } }
            compose.onNodeWithContentDescription("Chats").assertExists()
            assertEquals(0, app.fixture.readRequests.get())
            val chats = readySession().chats
            compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Personal chat"))
            compose.onNodeWithText("Personal chat").performClick()
            waitFor {
                compose.runOnIdle { chats.history.uiState.value.phase == HistoryPhase.Ready }
            }
            compose
                .onNodeWithTag("conversation")
                .performScrollToNode(hasText("Native history", substring = true))
            compose.onNodeWithText("Native history", substring = true).assertExists()
            compose.openChatListSettings()
            compose.onNodeWithText("Display mode").assertExists()
            release.countDown()
            waitFor {
                compose.runOnIdle { chats.warming.state.value.phase == ChatReadPhase.Failed }
            }
            compose.onNodeWithText("Display mode").assertExists()
            compose.onNodeWithContentDescription("Back").performClick()
            compose
                .onNodeWithTag("conversation")
                .performScrollToNode(hasText("Native history", substring = true))
            compose.onNodeWithText("Native history", substring = true).assertExists()
        } finally {
            release.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun compactBackShowsTheOptimisticFilterAndFailureRestoresTheRow() {
        val app = chatApp
        val failed = CountDownLatch(1)
        app.fixture.historyMarkRead = {
            failed.await()
            statusResponse(503)
        }
        startList()
        try {
            openFilter("Unread")
            setResearchExpanded(true)
            val row = chatRow(CHAT_IN_PROJECT)
            row.performClick()
            waitOne(hasText("Native history", substring = true), 5_000)
            waitFor(5_000) { compose.runOnIdle { app.fixture.readRequests.get() == 1 } }
            compose.onNodeWithTag("chat_list").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("No unread chats").assertIsDisplayed()
            row.assertDoesNotExist()

            failed.countDown()
            waitOne(hasTestTag("chat_$CHAT_IN_PROJECT"), 5_000)
            row.assertIsDisplayed().assert(stateDesc("Unread"))
            assertTrue(checkNotNull(currentList()).rowActionFailures.isEmpty())
        } finally {
            failed.countDown()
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
            if (pendingRead.get()) {
                jsonResponse(
                    """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
            } else jsonResponse("""{"threads":{},"unreadAt":{}}""")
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
            compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Project chat"))
            compose.onNodeWithText("Project chat").performClick()
            waitFor { compose.runOnIdle { historyRequested.count == 0L } }
            compose.onNodeWithTag("conversation").assertExists()
            val loadingLabel = app.getString(R.string.history_loading)
            compose.mainClock.advanceTimeBy(160)
            waitOne(hasContentDescription(loadingLabel), 5_000)
            compose.openChatListSettings()
            compose.onNodeWithText("Display mode").assertExists()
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
            compose.onNodeWithContentDescription("Back").performClick()
            compose
                .onNodeWithTag("conversation")
                .performScrollToNode(hasText("Native history", substring = true))
            compose.onNodeWithText("Native history", substring = true).assertExists()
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
            waitFor { compose.runOnIdle { model.uiState.value.phase == HistoryPhase.Ready } }
            compose.onNodeWithTag("conversation").performScrollToIndex(1)
            val message = compose.onNodeWithText("Hello history")
            val input = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
            val messageBounds = message.getUnclippedBoundsInRoot()
            val inputBounds = input.getUnclippedBoundsInRoot()
            val refreshRequested = CountDownLatch(1)
            fixture.historyRows = { request ->
                refreshRequested.countDown()
                refreshGate.await()
                rowsResponse(request)
            }
            compose.runOnIdle { model.refresh() }
            waitFor { refreshRequested.count == 0L }
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithContentDescription(loadingLabel).assertDoesNotExist()
            assertEquals(messageBounds, message.getUnclippedBoundsInRoot())
            assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
            refreshGate.countDown()
            waitFor { compose.runOnIdle { model.uiState.value.phase != HistoryPhase.Loading } }
            assertEquals(
                model.uiState.value.toString(),
                HistoryPhase.Ready,
                model.uiState.value.phase,
            )
            assertEquals(messageBounds, message.getUnclippedBoundsInRoot())
            assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("conversation").assertExists()
            compose.onNodeWithTag("chat_list").assertExists()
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
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Personal chat"))
        compose.onNodeWithText("Personal chat").assertExists()
        compose.openChatListSettings()
        compose.onNodeWithText("Display mode").assertExists()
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
        try {
            app.responseGate.countDown()
            waitFor {
                projectRequested.count == 0L && currentList()?.source == ChatListSource.Network
            }
            val list = compose.onNodeWithTag("chat_list")
            val projectChat = compose.onNodeWithText("Startup chat 160")
            projectChat.assertIsDisplayed()
            val projectInset = projectChat.fetchSemanticsNode().boundsInRoot.left
            compose.onNodeWithText("Research").assertDoesNotExist()

            // The header will replace 160 rows, taking the anchor outside Compose's key window.
            list.performScrollToIndex(165)
            list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 12f)) }
            val anchor = compose.onNodeWithText("Startup chat 185")
            anchor.assertIsDisplayed()
            val anchorBounds = anchor.getUnclippedBoundsInRoot()
            assertTrue(projectInset > anchor.fetchSemanticsNode().boundsInRoot.left)
            projectGate.countDown()
            awaitListAndNames()
            assertEquals(anchorBounds, anchor.getUnclippedBoundsInRoot())

            list.performScrollToIndex(0)
            compose.onNodeWithText("Research").assertIsDisplayed()
            projectChat.assertDoesNotExist()
            setResearchExpanded(true)
            projectChat.assertIsDisplayed()
            assertEquals(projectInset, projectChat.fetchSemanticsNode().boundsInRoot.left)
        } finally {
            projectGate.countDown()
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
            if (archives.incrementAndGet() == 1) statusResponse(403)
            else {
                finishArchive.await()
                jsonResponse("""{"chatThreads":[]}""")
            }
        }
        try {
            openWorkspaceSearch()
            app.responseGate.countDown()
            waitFor { currentList()?.listReadFailure == ChatListReadFailure.Retrying }
            compose.mainClock.advanceTimeBy(280)
            compose
                .onNodeWithContentDescription(app.getString(R.string.chat_loading))
                .assertIsDisplayed()
            compose
                .onNodeWithText(app.getString(UiR.string.chat_list_first_load_failed))
                .assertDoesNotExist()
            compose.onNodeWithTag("chat_search").assertExists()
            shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
            waitFor { archives.get() >= 2 }
        } finally {
            finishArchive.countDown()
        }
        waitAnyText("Project chat")
        assertTrue(descriptors.get() >= 2)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.openChatListSettings()
        compose.onNodeWithText("Display mode").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1280dp-h800dp")
    fun wideConversationSyncProgressSpansThePaneAndPreservesContentBounds() {
        val app = startList()
        compose.onNodeWithText("Personal chat").performClick()
        waitOne(hasText("Hello history"))
        val history = readySession().chats.history
        waitFor(5_000) { compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Ready } }
        val timeline = compose.onNodeWithTag("conversation")
        val composer = compose.onNodeWithTag("chat_composer")
        val reply = compose.onNodeWithText("Hello history")
        val timelineBounds = timeline.getUnclippedBoundsInRoot()
        val composerBounds = composer.getUnclippedBoundsInRoot()
        val replyBounds = reply.getUnclippedBoundsInRoot()
        val sync = hasContentDescription(compose.activity.getString(R.string.history_syncing))
        val successfulRows = app.fixture.historyRows
        app.fixture.historyRows = { statusResponse(503) }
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
            val bar = compose.onNodeWithTag("history_sync_progress").getUnclippedBoundsInRoot()
            val list = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot()
            assertEquals(list.right + 1.dp, bar.left)
            assertEquals(compose.onRoot().getUnclippedBoundsInRoot().right, bar.right)
            assertEquals(timelineBounds.top, bar.top)
            assertEquals(4.dp, bar.bottom - bar.top)
            assertEquals(768.dp, timelineBounds.right - timelineBounds.left)
            assertEquals(timelineBounds, timeline.getUnclippedBoundsInRoot())
            assertEquals(composerBounds, composer.getUnclippedBoundsInRoot())
            assertEquals(replyBounds, reply.getUnclippedBoundsInRoot())
        } finally {
            app.fixture.historyRows = successfulRows
        }
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        compose.waitUntilDoesNotExist(sync, 5_000)
        assertEquals(replyBounds, reply.getUnclippedBoundsInRoot())
        assertEquals(composerBounds, composer.getUnclippedBoundsInRoot())
    }

    @Test
    fun heldTransportKeepsNavigationAndRestoresTheListWithProjectStatus() {
        compose.onNodeWithContentDescription("Chats").assertExists()
        val skeleton = compose.onNodeWithContentDescription("Loading chats…")
        waitOne(hasContentDescription("Loading chats…"), 5_000)
        skeleton.assertExists()
        compose.onNodeWithContentDescription("Switch workspace", substring = true).performClick()
        compose.onNodeWithText("Workspace B").assertExists()
        compose.onNode(hasText("Workspace A") and isSelectable()).assertIsSelected().performClick()
        compose.openChatListSettings()
        compose.onNodeWithText("Display mode").assertExists()
        chatApp.responseGate.countDown()
        compose.onNodeWithContentDescription("Back").performClick()
        awaitListAndNames()
        val unread = stateDesc("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        fun assertProjectWeight(expected: FontWeight) {
            assertEquals(
                expected,
                compose
                    .onNodeWithText("Research", useUnmergedTree = true)
                    .textLayout()
                    .layoutInput
                    .style
                    .fontWeight,
            )
        }
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Research"))
        compose.onNodeWithText("Research").assert(projectUnreadCount)
        assertProjectWeight(FontWeight.SemiBold)
        compose.onNodeWithText("Project chat").assertDoesNotExist()
        setResearchExpanded(true)
        assertProjectWeight(FontWeight.Normal)
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Project chat"))
        waitAny(hasText("Project chat").and(unread))
        compose.onNodeWithText("Project chat").assert(unread)
        setResearchExpanded(false)
        compose.onNodeWithText("Research").assert(projectUnreadCount)
        assertProjectWeight(FontWeight.SemiBold)
        compose.onNodeWithText("Project chat").assertDoesNotExist()
        compose.onNodeWithTag("chat_list").performScrollToIndex(0)
        openFilter("Archived")
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("No archived chats"))
        compose.onNodeWithText("No archived chats").assertExists()
        compose.activityRule.scenario.recreate()
        awaitListAndNames()
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("No archived chats"))
        compose.onNodeWithText("No archived chats").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aTerminalRefreshNotifiesOnceAndKeepsAnEmptyFilterVisible() {
        val app = startList()
        openFilter("Archived")
        val empty = compose.onNodeWithText("No archived chats")
        val emptyBounds = empty.getUnclippedBoundsInRoot()
        val notice = compose.activity.getString(R.string.chat_list_sync_failed)
        val normalEvents = app.fixture.events

        app.fixture.events = { statusResponse(503) }
        refreshWorkspaceChats()

        waitFor { currentList()?.listPhase == ChatReadPhase.Failed }
        compose.onNodeWithTag("chat_filter_heading").assert(hasText("Archived"))
        empty.assertExists()
        compose.onNodeWithText(notice).assertDoesNotExist()
        compose.onNodeWithContentDescription("Syncing chats…").assertDoesNotExist()

        app.fixture.events = { statusResponse(400) }
        shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        waitOne(hasText(notice))
        assertEquals(emptyBounds, empty.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("chat_list_first_read_status").assertDoesNotExist()

        app.fixture.events = normalEvents
        refreshWorkspaceChats()
        compose.waitUntilDoesNotExist(hasText(notice), 10_000)
        assertEquals(emptyBounds, empty.getUnclippedBoundsInRoot())

        app.fixture.events = { statusResponse(400) }
        refreshWorkspaceChats()
        waitOne(hasText(notice))
        compose.onNodeWithText("Back to Inbox").performClick()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        compose.onNodeWithText(notice).assertDoesNotExist()
        openFilter("Archived")
        empty.assertIsDisplayed()
        compose.onNodeWithText(notice).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h560dp")
    fun returningToInboxRestoresItsScrollPositionAndFocus() = withKeyboardMode {
        val app = chatApp
        app.fixture.setInitialEvents(numberedChatEvents(1..24, "Inbox chat"))
        startList()
        val list = compose.onNodeWithTag("chat_list")
        val chat = "Inbox chat 12"
        list.performScrollToNode(hasText(chat))
        val row = compose.onNodeWithText(chat).assertIsDisplayed()
        val top = row.fetchSemanticsNode().boundsInRoot.top
        openFilter("Archived")
        compose.onNodeWithTag("chat_filter_heading").assert(hasText("Archived"))
        compose.onNodeWithText("No archived chats").assertIsDisplayed()
        compose.onNodeWithText("Back to Inbox").focusAndPress(Key.Enter)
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
            if (attempt <= 3) statusResponse(503) else indicators()
        }
        val filter = compose.onNodeWithContentDescription("Filter")
        try {
            app.responseGate.countDown()
            waitFor { currentList()?.confirmedAt != null }
            compose.onNodeWithText("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = compose.activity.getString(R.string.chat_loading)
            waitOne(hasContentDescription(loading))
            val skeleton = compose.onNodeWithContentDescription(loading)
            val loadingBounds = skeleton.getUnclippedBoundsInRoot()
            val toolbarBounds = filter.getUnclippedBoundsInRoot()

            firstRead.countDown()
            awaitIndicatorRetryProgress()
            assertEquals(3, attempts.get())
            assertEquals(loadingBounds, skeleton.getUnclippedBoundsInRoot())
            compose
                .onNodeWithContentDescription(compose.activity.getString(R.string.chat_syncing))
                .assertDoesNotExist()
            compose.onNodeWithTag("chat_list_first_read_status").assertDoesNotExist()
            compose.onNodeWithText("No unread chats").assertDoesNotExist()
            assertEquals(toolbarBounds, filter.getUnclippedBoundsInRoot())

            shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
            awaitListAndNames()
            assertEquals(4, attempts.get())
            skeleton.assertDoesNotExist()
            setResearchExpanded(true)
            compose.onNodeWithText("Project chat").assertIsDisplayed()
        } finally {
            firstRead.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun indicatorRetriesStayQuietAndTerminalFailureKeepsTheConfirmedFilter() {
        val app = startList()
        app.fixture.indicators = { statusResponse(503) }
        (app.realtimeService as TestRealtimeService).invalidate(ChatChanges(indicators = true))
        awaitIndicatorRetryProgress()

        val refreshFailure =
            compose.onNodeWithText(compose.activity.getString(R.string.chat_refresh_failed))
        val syncBar =
            compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_syncing))
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        refreshFailure.assertDoesNotExist()
        syncBar.assertDoesNotExist()

        openFilter("Archived")
        val empty = compose.onNodeWithText("No archived chats")
        empty.assertIsDisplayed()
        val before = empty.getUnclippedBoundsInRoot()
        refreshFailure.assertDoesNotExist()
        syncBar.assertDoesNotExist()

        app.fixture.indicators = { statusResponse(400) }
        shadowOf(Looper.getMainLooper()).idleFor(6, TimeUnit.SECONDS)
        val message = compose.activity.getString(R.string.chat_refresh_failed)
        waitOne(hasText(message))
        assertEquals(before, empty.getUnclippedBoundsInRoot())
        val feedback = compose.onNodeWithTag("chat_list_feedback").getUnclippedBoundsInRoot()
        assertTrue(
            refreshFailure.getUnclippedBoundsInRoot().top > empty.getUnclippedBoundsInRoot().bottom,
        )
        assertTrue(feedback.top > empty.getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithText("Back to Inbox").performClick()
        compose.waitUntilDoesNotExist(hasText(message), 10_000)
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun definitiveInitialUnreadFailureReplacesTheSkeletonInPlace() {
        val app = chatApp
        val firstRead = CountDownLatch(1)
        app.fixture.indicators = {
            firstRead.await()
            statusResponse(400)
        }
        val loadFailure = "Couldn’t load"
        val filter = compose.onNodeWithContentDescription("Filter")
        try {
            app.responseGate.countDown()
            waitFor { currentList()?.confirmedAt != null }
            compose.onNodeWithText("Personal chat").assertIsDisplayed()
            openFilter("Unread")
            val loading = compose.activity.getString(R.string.chat_loading)
            waitOne(hasContentDescription(loading))
            compose.onNodeWithText(loadFailure).assertDoesNotExist()
            val toolbarBounds = filter.getUnclippedBoundsInRoot()
            val heading = compose.onNodeWithTag("chat_filter_heading").getUnclippedBoundsInRoot()

            firstRead.countDown()
            awaitListAndNames()
            val status = compose.onNodeWithText(loadFailure)
            val illustration = compose.onNodeWithTag("content-read-failure-illustration")
            status.assertIsDisplayed()
            illustration.assertIsDisplayed().assertWidthIsEqualTo(160.dp)
            compose.onNodeWithContentDescription(loading).assertDoesNotExist()
            compose.onNodeWithText("No unread chats").assertDoesNotExist()
            compose.onNodeWithText("Try again").assertDoesNotExist()
            compose.onNodeWithText(app.getString(R.string.chat_refresh_failed)).assertDoesNotExist()
            val statusBounds = status.getUnclippedBoundsInRoot()
            val illustrationBounds = illustration.getUnclippedBoundsInRoot()
            assertTrue(illustrationBounds.top > heading.bottom)
            assertEquals(16.dp, statusBounds.top - illustrationBounds.bottom)
            val listBounds = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot()
            val listCenter = (listBounds.left + listBounds.right) / 2
            val statusCenter = (statusBounds.left + statusBounds.right) / 2
            assertTrue(abs((listCenter - statusCenter).value) <= 1f)
            assertEquals(
                LiveRegionMode.Polite,
                status.fetchSemanticsNode().config[SemanticsProperties.LiveRegion],
            )
            val style = status.textLayout().layoutInput.style
            assertEquals(16.sp, style.fontSize)
            assertEquals(24.sp, style.lineHeight)
            assertEquals(FontWeight.Medium, style.fontWeight)
            assertEquals(toolbarBounds, filter.getUnclippedBoundsInRoot())
        } finally {
            firstRead.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aProjectRefreshFailureOverlaysTheListWithoutMovingItsScrollAnchor() {
        val app = chatApp
        app.fixture.setInitialEvents(numberedChatEvents(1..22, "Inbox row", "67000000", "68000000"))
        startList()
        val list = compose.onNodeWithTag("chat_list")
        list.performScrollToNode(hasText("Inbox row 12"))
        val row = compose.onNodeWithText("Inbox row 12")
        val before = row.getUnclippedBoundsInRoot()
        val healthyProjects = app.fixture.projectEvents
        app.fixture.projectEvents = { statusResponse(400) }
        refreshWorkspaceChats()
        val message = "Project information is temporarily unavailable."
        waitOne(hasText(message))
        compose.onNodeWithText(message).assertIsDisplayed()
        assertEquals(before, row.getUnclippedBoundsInRoot())
        compose.onNodeWithTag("chat_list_feedback").assertIsDisplayed()

        app.fixture.projectEvents = healthyProjects
        refreshWorkspaceChats()
        compose.waitUntilDoesNotExist(hasText(message), 10_000)
        assertEquals(before, row.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun aShortPaneScrollsNewChatWithTheRows() {
        chatApp.fixture.setInitialEvents(numberedChatEvents(1..14, "Short pane chat"))
        startList()
        compose.onNodeWithText("New chat").assertIsDisplayed()
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Short pane chat 1"))
        compose.onNodeWithText("Short pane chat 1").assertIsDisplayed()
        compose.onNodeWithText("New chat").assertDoesNotExist()
        compose.onNodeWithTag("chat_list").performScrollToIndex(0)
        compose.onNodeWithText("New chat").assertIsDisplayed()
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

        compose.onNodeWithText("Unavailable conversation", substring = true).performFirstLinkClick()
        val unavailable = hasText("This conversation link is unavailable.") and feedback
        waitOne(unavailable)
        compose.onNode(unavailable).assertIsDisplayed()
        compose.onNode(undo).assertDoesNotExist()
        withKeyboardMode(recreate = false) {
            val timeline = compose.onNodeWithTag("conversation")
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
    fun messageLinkOpensTheNativeReadingTargetAndReturnsToTheSourceDraft() {
        val app = enableKeyboardMode()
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
        val historyRows = app.fixture.historyRows
        app.fixture.historyRows = { request ->
            if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_IN_PROJECT) {
                destinationRequested.countDown()
                destinationResponse.await()
            }
            historyRows(request)
        }
        try {
            startList()
            compose.onNodeWithText("Personal chat").performClick()
            val source = compose.onNodeWithText("Read ", substring = true)
            val link = awaitInlineLink(title)
            val layout = source.textLayout()
            val annotated = layout.layoutInput.text
            val range = annotated.getLinkAnnotations(0, annotated.length).single()
            assertTrue(
                layout.getLineForOffset(range.start) < layout.getLineForOffset(range.end - 1),
            )
            val linkStyle = checkNotNull(range.item.styles?.style)
            val onSurface =
                resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false).onSurface
            assertEquals(onSurface, linkStyle.color)
            assertEquals(TextDecoration.Underline, linkStyle.textDecoration)
            val editor = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
            editor.performTextInput("Source draft")
            val sourceBounds = source.getUnclippedBoundsInRoot()
            link.focusAndPress(Key.Enter)
            val destination = hasText("Project chat") and !inTag("chat_list")
            waitOne(destination)
            waitFor { destinationRequested.count == 0L }
            compose.onNodeWithTag("conversation_find_hit").assertDoesNotExist()

            compose.activityRule.scenario.recreate()
            waitOne(destination)
            destinationResponse.countDown()
            waitOne(hasTestTag("conversation_find_hit"))
            compose.onNodeWithTag("chat_list").assertIsDisplayed()
            editor.assert(hasText("Source draft").not())

            compose.onNodeWithContentDescription("Back").performClick()
            waitAnyText("Source draft")
            source.assertIsDisplayed()
            assertEquals(sourceBounds, source.getUnclippedBoundsInRoot())
            link.assertIsFocused()
            awaitInlineLink("Unavailable conversation")
            compose
                .onNodeWithText("Unavailable conversation", substring = true)
                .performFirstLinkClick()
            compose.onNodeWithText("This conversation link is unavailable.").assertIsDisplayed()
            editor.assertTextContains("Source draft")
        } finally {
            destinationResponse.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun triggerSourceOpensTheExactRunAndReturnsToItsOriginalRow() = withKeyboardMode {
        val app = chatApp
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
        compose.onNodeWithText("Personal chat").performClick()
        val tag = "trigger_source_$first"
        waitOne(hasTestTag(tag))
        val source = compose.onNodeWithTag(tag)
        val sourceBounds = source.getUnclippedBoundsInRoot()
        source.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        source.performClick()
        waitOne(hasTestTag("conversation_find_hit"))
        compose.onNodeWithText("Target run input").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        waitOne(hasTestTag(tag) and isFocused())
        assertEquals(sourceBounds, source.getUnclippedBoundsInRoot())

        val missingTag = "trigger_source_$second"
        compose.onNodeWithTag("conversation").performScrollToKey(second)
        compose.onNodeWithTag(missingTag).performClick()
        waitOne(hasText("This conversation link is unavailable."))
        compose.onNode(hasTestTag(missingTag) and hasClickAction()).assertDoesNotExist()
        compose.onNodeWithTag(missingTag).assertIsDisplayed()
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
        compose.onNodeWithText("Personal chat").performClick()
        val source = hasTestTag("trigger_source_$first") and hasClickAction()
        waitOne(source)
        val unavailable = hasTestTag("trigger_source_$missing")
        compose.onNode(unavailable).assertIsDisplayed()
        compose.onNode(unavailable and hasClickAction()).assertDoesNotExist()
        compose.onNode(source).performClick()
        waitOne(hasTestTag("conversation_find_hit"))
        compose.onNodeWithText("Selected answer").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        waitOne(source)
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun linkedConversationReturnsToSourceWhenTheDestinationIsDeletedElsewhere() {
        val app = chatApp
        app.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        val remoteEvents = app.fixture.rowEventTail()
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        awaitInlineLink("Project update")
        val editor = compose.onNode(hasTestTag("message_input") and hasSetTextAction())
        editor.performTextInput("Source draft")
        compose.onNodeWithText("Project update", substring = true).performFirstLinkClick()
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
        val historyRows = app.fixture.historyRows
        val historyUnavailable = AtomicBoolean(false)
        app.fixture.historyRows = { request ->
            if (
                historyUnavailable.get() &&
                    request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_IN_PROJECT
            )
                MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            else historyRows(request)
        }
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        awaitInlineLink("Project update")
        val link = compose.onNodeWithText("Project update", substring = true)
        val hit = hasTestTag("conversation_find_hit")
        val unavailable = hasText("This conversation link is unavailable.")

        link.performFirstLinkClick()
        waitOne(hit)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        awaitInlineLink("Project update")

        historyUnavailable.set(true)
        link.performFirstLinkClick()
        waitOne(hit)
        compose.onNodeWithText("Project chat").assertIsDisplayed()
        compose.onNode(unavailable).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun returningThroughAnInlineLinkPreservesTheWorkspaceSearch() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startList()
        openWorkspaceSearch(query = "personal")
        val query = compose.onNodeWithTag("chat_search_query")
        waitOne(hasText("Personal chat"))
        compose.onNodeWithText("Personal chat").performClick()
        val link = hasText("Project update", substring = true)
        awaitInlineLink("Project update")
        compose.onNode(link).performFirstLinkClick()
        waitOne(hasText("Project chat"))

        pressSystemBack()
        waitOne(link)
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        pressSystemBack()
        query.assertIsDisplayed().assertTextContains("personal")
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun systemBackRespectsTheOrderOfWideSearchAndConversationLinks() {
        chatApp.fixture.historyReply = "[Project update](/chats/$CHAT_IN_PROJECT)"
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        awaitInlineLink("Project update")
        openWorkspaceSearch(query = "personal")
        val query = compose.onNodeWithTag("chat_search_query")
        val detail = !hasAnyAncestor(hasTestTag("chat_list") or hasTestTag("chat_search"))
        val source = compose.onNode(hasText("Personal chat") and detail)
        val destination = compose.onNode(hasText("Project chat") and detail)
        source.assertIsDisplayed()
        val link = compose.onNodeWithText("Project update", substring = true)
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
        compose.onNodeWithText("Personal chat").performClick()
        awaitInlineLink("Release notes")
        val text = compose.onNodeWithText("Release notes", substring = true)
        val layout = text.textLayout().layoutInput
        assertEquals(16.sp, layout.style.fontSize)
        assertEquals(24.sp, layout.style.lineHeight)
        val linkStyle =
            checkNotNull(
                layout.text.getLinkAnnotations(0, layout.text.length).single().item.styles?.style,
            )
        assertEquals(FontWeight.SemiBold, linkStyle.fontWeight)
        assertEquals(TextDecoration.Underline, linkStyle.textDecoration)
        text.performFirstLinkClick()
        val intent = shadowOf(compose.activity).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://example.org/releases?version=2", intent.dataString)
        text.assertIsDisplayed()

        awaitInlineLink("Build details")
        val quoted = compose.onNodeWithText("Build details", substring = true)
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
        val rename = compose.onNodeWithText("Rename chat")
        withManualClock {
            row.performTouchInput { down(center) }
            // Activate the controls without releasing the finger on the row.
            compose
                .onNodeWithTag("workspace_search_entry")
                .performSemanticsAction(SemanticsActions.OnClick)
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.onNodeWithTag("chat_search_query").assertIsDisplayed()
            row.assertDoesNotExist()
            compose
                .onNodeWithContentDescription("Back")
                .performSemanticsAction(SemanticsActions.OnClick)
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
        verifyTransition { compose.onNodeWithContentDescription("Back").performClick() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideSearchExpandsInTheListPaneAndContractsOnSystemBack() {
        verifyTransition { pressSystemBack() }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun closingHidesSearchImmediatelyWhileContractingAndReopenStartsFresh() {
        verifySearchExit { compose.onNodeWithContentDescription("Back").performClick() }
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
        val entry = compose.onNodeWithTag("workspace_search_entry")
        val closed = entry.getUnclippedBoundsInRoot()
        val query = compose.onNodeWithTag("chat_search_query")
        val chats = compose.onNodeWithTag("search_type_Chats")
        entry.performClick()
        chats.performClick()
        query.performTextInput("project")
        chats.assertIsSelected()
        withManualClock {
            closeSearch()
            compose.mainClock.advanceTimeBy(48)
            query.assertDoesNotExist()
            chats.assertDoesNotExist()
            compose.onNodeWithTag("chat_search").assertDoesNotExist()
            compose
                .onNodeWithTag("chat_search_query", useUnmergedTree = true)
                .assertTextContains("project")
            compose.onNodeWithTag("search_type_Chats", useUnmergedTree = true).assertIsSelected()
            assertTrue(
                "Expected search entry to still be contracting at 48ms",
                entry.getUnclippedBoundsInRoot().right > closed.right,
            )

            entry.performClick()
            compose.mainClock.advanceTimeBy(48)
            query.assertIsFocused().performTextInput("new visit")
            compose.mainClock.advanceTimeBy(400)
            query.assertTextContains("new visit")
            compose.onNodeWithTag("search_type_All").assertIsSelected()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun backDuringOpeningReversesTheFieldFromItsCurrentWidth() {
        startList()
        val entry = compose.onNodeWithTag("workspace_search_entry")
        val field = compose.onNodeWithTag("chat_search_bar")
        val closed = entry.getUnclippedBoundsInRoot()
        withManualClock {
            entry.performClick()
            compose.mainClock.advanceTimeBy(96)
            val midway = field.getUnclippedBoundsInRoot()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.mainClock.advanceTimeByFrame()
            val reversal = entry.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected a continuous reversal from $midway, saw $reversal",
                reversal.right > closed.right &&
                    reversal.right in (midway.right - 24.dp)..(midway.right + 24.dp),
            )
            compose.mainClock.advanceTimeBy(64)
            assertTrue(entry.getUnclippedBoundsInRoot().right < reversal.right)
            compose.mainClock.advanceTimeBy(400)
            assertEquals(closed, entry.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("chat_list").assertIsDisplayed()
            compose.onNodeWithTag("chat_search_query").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun returningFromASearchResultStartsWithTheExpandedToolbar() {
        startList()
        compose.onNodeWithTag("workspace_search_entry").performClick()
        val field = compose.onNodeWithTag("chat_search_bar")
        val expanded = field.getUnclippedBoundsInRoot()
        compose.onNode(hasText("Personal chat") and inTag("chat_search_results")).performClick()
        val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
        val conversationLeft = conversation.getUnclippedBoundsInRoot().left
        withManualClock {
            compose.onNodeWithContentDescription("Back").performClick()
            compose.mainClock.advanceTimeBy(32)
            val returning = field.getUnclippedBoundsInRoot()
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
            val laterReturning = field.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected returning underlay to move right toward $expanded from $returning, " +
                    "saw $laterReturning",
                laterReturning.left > returning.left && laterReturning.left < expanded.left,
            )
            val exitingConversation =
                compose
                    .onNodeWithTag("conversation", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            assertTrue(
                "Expected exiting conversation to slide right of $conversationLeft, " +
                    "saw $exitingConversation",
                exitingConversation.left > conversationLeft,
            )
            compose.mainClock.advanceTimeBy(250)
            assertEquals(expanded, field.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("chat_list", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    private fun verifyTransition(closeSearch: () -> Unit) {
        startList()
        val entry = compose.onNodeWithTag("workspace_search_entry")
        val field = compose.onNodeWithTag("chat_search_bar")
        val closed = entry.getUnclippedBoundsInRoot()
        withManualClock {
            entry.performClick()
            compose.mainClock.advanceTimeBy(96)
            val opening = field.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(250)
            val open = field.getUnclippedBoundsInRoot()

            closeSearch()
            compose.mainClock.advanceTimeBy(96)
            val closing = entry.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(250)
            assertEquals(closed, entry.getUnclippedBoundsInRoot())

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
            assertEquals(open, field.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("chat_search_query").assertIsFocused()
            compose.onNodeWithTag("chat_list").assertDoesNotExist()
            closeSearch()
            compose.mainClock.advanceTimeBy(48)
            assertEquals(closed, entry.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("chat_list").assertIsDisplayed()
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
        val rowsResponse = fixture.historyRows
        fixture.historyRows = { request ->
            if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_PERSONAL) {
                historyRequested.countDown()
                release.await()
            }
            rowsResponse(request)
        }
        try {
            startList()
            compose.onNodeWithText("Personal chat").performClick()
            waitFor { compose.runOnIdle { historyRequested.count == 0L } }
            openChatAction("Find messages")
            compose.onNodeWithTag("conversation_find_query").performTextInput("Native history")
            val loading =
                hasContentDescription(app.getString(R.string.history_loading)) and
                    inTag("conversation_find")
            compose.mainClock.advanceTimeBy(ContentReadFeedbackDelayMillis)
            waitOne(loading, 5_000)
            compose.onNodeWithText("No matching messages").assertDoesNotExist()
            release.countDown()
            waitOne(hasFindMatchCount(1))
            compose.onNodeWithText("Native history reply").assertIsDisplayed()
        } finally {
            release.countDown()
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
        val entry = compose.onNodeWithTag("workspace_search_entry")
        val logo = compose.onNodeWithTag("workspace_search_leading")
        val initialBounds = entry.getUnclippedBoundsInRoot()
        assertEquals(8.dp, initialBounds.left - logo.getUnclippedBoundsInRoot().right)
        val filter = compose.onNodeWithContentDescription("Filter")
        assertEquals(8.dp, filter.getUnclippedBoundsInRoot().left - initialBounds.right)
        entry.performClick()
        val barBounds = compose.onNodeWithTag("chat_search_bar").getUnclippedBoundsInRoot()
        val query = compose.onNodeWithTag("chat_search_query")
        query.assert(hasContentDescription("Search workspace"))
        val inputBounds = query.getUnclippedBoundsInRoot()
        val allResultsTouchTop =
            with(compose.density) {
                compose
                    .onNodeWithTag("search_type_All")
                    .fetchSemanticsNode()
                    .touchBoundsInRoot
                    .top
                    .toDp()
            }
        assertEquals(initialBounds.left, barBounds.left)
        assertEquals(initialBounds.top, barBounds.top)
        assertEquals(initialBounds.bottom, barBounds.bottom)
        assertEquals(barBounds, inputBounds)
        assertEquals(8.dp, allResultsTouchTop - barBounds.bottom)
        compose.onNodeWithText("Recent chats").assertExists()
        query.performTextInput("project")
        query.performTextInputSelection(TextRange(3))
        compose.onNodeWithText("Personal chat").assertDoesNotExist()
        compose.onNodeWithText("Research · Archived").assertExists()
        withManualClock {
            compose.onNodeWithText("Project chat").performClick()
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithContentDescription("Back").assertExists()
            compose.activityRule.scenario.recreate()
        }
        compose.onNodeWithTag("conversation").assertExists()
        pressSystemBack()

        query.assert(hasText("project"))
        assertEquals(TextRange(3), query.selectionRange())
        compose.onNodeWithText("Project chat").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("chat_list").assertExists()
        entry.assertIsFocused()
        compose.onNodeWithText("Project chat").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h460dp")
    fun returningToRecentSearchFocusesTheOpenedChatAfterItMovesUp() {
        val app = chatApp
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
        compose.onNodeWithTag("chat_search_results").performScrollToNode(hasText("Visit 0"))
        compose.onNodeWithText("Visit 0").performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        waitFor(5_000) {
            compose.runOnIdle { ready.search.recentlyOpened.value.firstOrNull() == threads.first() }
        }
        pressSystemBack()

        waitOne(hasText("Visit 0") and isFocused(), 5_000)
        compose.onNodeWithText("Visit 0").assertIsDisplayed().assertIsFocused()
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
        compose.onNodeWithTag("chat_search_query").assert(hasText(title))
        compose.onNodeWithTag("chat_search_results").performScrollToNode(hasText(title))
        compose.onNodeWithText(other).assertDoesNotExist()
        compose.onNode(hasText(title) and inTag("chat_search_results")).performClick()
        compose.onNodeWithTag("conversation").assertExists()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("chat_search_query").assert(hasText(title))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun titleSearchKeepsTheResultAndOverlaysARefreshFailureUntilRecovery() {
        val app = startList()
        val realtime = app.realtimeService as TestRealtimeService
        openWorkspaceSearch(type = "Chats")
        val input = compose.onNodeWithTag("chat_search_query")
        input.performClick()
        input.performTextInput("personal")
        val result = compose.onNodeWithText("Personal chat")
        val resultBounds = result.getUnclippedBoundsInRoot()
        val events = app.fixture.events
        app.fixture.events = { statusResponse(400) }
        realtime.invalidate(ChatChanges(list = true))

        val notice = hasText(app.getString(R.string.chat_search_saved_chats))
        waitOne(notice, 5_000)
        result.assertIsDisplayed()
        assertTrue(compose.onNode(notice).getUnclippedBoundsInRoot().top >= resultBounds.bottom)
        assertEquals(resultBounds, result.getUnclippedBoundsInRoot())
        compose.onNodeWithText(app.getString(R.string.retry)).assertDoesNotExist()
        input.assertIsFocused().assert(hasText("personal"))
        app.fixture.events = events
        realtime.invalidate(ChatChanges(list = true))
        compose.waitUntilDoesNotExist(notice, 5_000)
        assertEquals(resultBounds, result.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun wideTitleSearchReturnsTheListAndOpensTheResultInDetail() {
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        openWorkspaceSearch()
        compose.onNodeWithTag("conversation").assertExists()
        compose.onNodeWithText("Chats").performClick()
        compose.onNodeWithTag("chat_search_query").performTextInput("missing")
        compose.onNodeWithText("No matching chats").assertExists()
        compose.onNodeWithText("Search all types").performClick()
        compose.onNodeWithText("All").assertIsSelected()
        compose.onNodeWithTag("chat_search_query").assert(hasText("missing"))
        compose.onNodeWithContentDescription("Clear search").performClick()
        compose.onNodeWithTag("chat_search_query").assertIsFocused().performTextInput("CHAT")
        val results = inTag("chat_search_results")
        val project = compose.onNode(hasText("Project chat") and results)
        val personal = compose.onNode(hasText("Personal chat") and results)
        assertTrue(
            project.fetchSemanticsNode().boundsInRoot.top <
                personal.fetchSemanticsNode().boundsInRoot.top,
        )
        project.performClick()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        compose.onNodeWithTag("chat_list").assertExists()
        compose.onNodeWithTag("conversation").assertExists()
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
        compose.onNodeWithText("Messages").performClick()
        val field = compose.onNodeWithTag("chat_search_query")
        field.performTextInput("history")
        val match = hasText("Native history reply") and inTag("chat_search_results")
        waitOne(match, 5_000)
        compose.onNode(match).performClick()
        waitOne(hasTestTag("message_output"), 5_000)
        compose.onNodeWithTag("message_output").assertIsDisplayed()
        waitOne(hasTestTag("conversation_find_hit"), 5_000)
        compose
            .onNodeWithTag("conversation_find_hit")
            .assertIsFocused()
            .assertTextEquals("Native history reply")
        openChatAction("Find messages")
        compose.onNodeWithTag("conversation_find").assertIsDisplayed()
        pressSystemBack()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        compose.onNodeWithTag("conversation_find_hit").assertDoesNotExist()
        pressSystemBack()
        field.assert(hasText("history"))
        compose.onNode(hasText("Messages") and isSelectable()).assertIsSelected()
        compose.onNode(match).assertIsDisplayed()
        compose.onNodeWithContentDescription("Clear search").performClick()
        field.assertIsFocused()
        compose.onNode(hasText("Messages") and isSelectable()).assertIsSelected()
        compose.onNodeWithText("Enter a keyword to search").assertIsDisplayed()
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
    fun workspaceMessageSearchRevealsOnlyTheMatchedFoldedTurnInTheDetailPane() {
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
        compose.onNodeWithText(fixture.leadingParagraph).assertIsDisplayed()
        compose.onNode(matchedSummary, useUnmergedTree = true).assert(expanded)
        compose.onNode(otherSummary, useUnmergedTree = true).assert(collapsed)
        compose.onNodeWithText(fixture.otherEarlierReply).assertDoesNotExist()
        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        val list = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot()
        assertTrue(compose.onNode(focused).getUnclippedBoundsInRoot().left > list.right)
        chatRow().assertIsSelected()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun workspaceMessageSearchRevealsTheMatchedCellOutsideTheHorizontalViewport() {
        val app = chatApp
        val query = "approval"
        val text = "Launch approval"
        val body =
            "| Phase | Build | Tests | Assets | Docs | Region | Owner |\n" +
                "| --- | --- | --- | --- | --- | --- | --- |\n" +
                "| Release | Ready | Passed | Ready | Sent | EU | $text |"
        val start = body.indexOf(query)
        app.fixture.historyReply = body
        app.fixture.searchMessages = { request ->
            assertEquals(query, request.requestUrl?.queryParameter("keyword"))
            searchMessageResponse(body, listOf(start to start + query.length), agentName = null)
        }
        startList()
        openWorkspaceSearch("Messages", query)
        val result = hasText(text, substring = true) and inTag("chat_search_results")
        waitOne(result, 5_000)
        compose.onNode(result).performClick()

        val focused = hasTestTag("conversation_find_hit") and isFocused() and hasText(text)
        waitOne(focused, 5_000)
        val cell = compose.onNode(focused).assertIsDisplayed().assertTextEquals(text)
        val bounds = cell.getUnclippedBoundsInRoot()
        val conversation = compose.onNodeWithTag("conversation").getUnclippedBoundsInRoot()
        val horizontal = SemanticsProperties.HorizontalScrollAxisRange
        val grid =
            compose.onNode(SemanticsMatcher.keyIsDefined(horizontal) and hasAnyDescendant(focused))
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
        fixture.events = { statusResponse(400) }
        fixture.searchMessages = { searchMessageResponse("Native history reply", listOf(7 to 14)) }
        app.responseGate.countDown()
        openWorkspaceSearch("Messages", "history")

        val results = inTag("chat_search_results")
        val unavailable = hasText(app.getString(UiR.string.chat_list_first_load_failed)) and results
        waitOne(unavailable, 5_000)
        compose.onNodeWithText("No matching messages").assertDoesNotExist()

        val retry = hasText(app.getString(R.string.retry)) and results
        compose.onNode(retry).assertDoesNotExist()
        val readStarted = CountDownLatch(1)
        val finishRead = CountDownLatch(1)
        fixture.events = { request ->
            readStarted.countDown()
            finishRead.await()
            chatEvents(request)
        }
        try {
            refreshWorkspaceChats()
            waitFor(5_000) { readStarted.count == 0L }
            compose.onNode(retry).assertDoesNotExist()
        } finally {
            finishRead.countDown()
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
        val text = "New search message"
        val eventId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        fixture.searchMessages = { searchMessageResponse(text, listOf(4 to 10), seqId = 41) }
        startList()
        val history = readySession().chats.history
        chatRow().performClick()
        waitFor { compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Ready } }

        val staleRead = CountDownLatch(1)
        val release = CountDownLatch(1)
        val oldRows = fixture.historyRows
        val nextReadIsStale = AtomicBoolean(true)
        val allowCatchUp = AtomicBoolean()
        fixture.historyRows = { request ->
            val url = checkNotNull(request.requestUrl)
            if (url.pathSegments[2] != CHAT_PERSONAL || url.queryParameter("sinceSeqId") != "37") {
                oldRows(request)
            } else if (nextReadIsStale.getAndSet(false)) {
                staleRead.countDown()
                release.await()
                oldRows(request)
            } else if (!allowCatchUp.get()) {
                statusResponse(400)
            } else {
                val event =
                    historyEventWire(id = eventId, seq = 41, payload = """{"content":"$text"}""")
                jsonResponse(
                    """{"rows":[$event],"cursor":{"lastEventId":"$eventId","lastSeqId":41},"hasMore":false}""",
                )
            }
        }
        try {
            compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
            waitFor { staleRead.count == 0L }
            openWorkspaceSearch("Messages", "search")
            val hit = hasText(text) and inTag("chat_search_results")
            waitOne(hit, 5_000)
            compose.onNode(hit).performClick()
            compose.onNodeWithTag("chat_search").assertDoesNotExist()
            release.countDown()

            waitFor { compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Failed } }
            compose.onNodeWithTag("conversation").performScrollToKey("input")
            compose.onNodeWithContentDescription("Back to latest").assertIsDisplayed()
            allowCatchUp.set(true)
            compose.runOnIdle { history.refresh() }
            waitOne(hasTestTag("conversation_find_hit"))
            compose.onNodeWithTag("conversation_find_hit").assertIsFocused()
            compose.onNodeWithText(text).assertIsDisplayed()
            chatRow().assertIsSelected()
        } finally {
            release.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun findInConversationRestoresQueryAndFocusAfterOpeningAFoldedReply() {
        val app = chatApp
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
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":false}""",
            )
        }
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        waitAnyText("Native history", substring = true)
        compose.onNodeWithText(folded).assertDoesNotExist()

        openChatAction("Find messages")
        val query = compose.onNodeWithTag("conversation_find_query")
        query.assertIsFocused()
        val fieldBounds = query.getUnclippedBoundsInRoot()
        val listBounds = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot()
        assertTrue(fieldBounds.bottom - fieldBounds.top >= 48.dp)
        assertTrue(fieldBounds.left > listBounds.right)
        val draftQuery = "  FOLDED   STAGING  "
        query.performTextInput(draftQuery)
        waitAny(hasFindMatchCount(1))
        compose.onNodeWithText(folded, substring = true).performClick()
        val hit = compose.onNodeWithTag("conversation_find_hit")
        waitAny(hasTestTag("conversation_find_hit") and isFocused())
        hit.assertIsDisplayed().assertIsFocused().assertTextContains(folded)
        compose.onNodeWithText("Earlier draft").assertExists()

        fun hitBackground(): Color {
            val pixels = hit.captureToImage().toPixelMap()
            return pixels[pixels.width / 2, 1]
        }
        val palette = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
        val highlighted = palette.secondaryContainer
        val normal = palette.background
        val hitBounds = hit.getUnclippedBoundsInRoot()
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(highlighted, hitBackground())
        compose.mainClock.advanceTimeBy(1_048)
        assertEquals("The Find highlight should clear after two seconds", normal, hitBackground())
        hit.assertIsDisplayed().assertIsFocused()
        assertEquals(hitBounds, hit.getUnclippedBoundsInRoot())

        compose.onNodeWithContentDescription("Back").performClick()
        query.assertTextContains(draftQuery)
        waitAnyText(folded, substring = true)
        compose.onNodeWithText(folded, substring = true).assertIsFocused()
        compose.onNodeWithContentDescription("Clear search").performClick()
        query.assertIsFocused()
        waitAnyText("Hello history")
        compose.onNodeWithText("Hello history").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        hit.assertDoesNotExist()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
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
            val cursor = if (hasDelivery) deliveredId else queuedId
            val seq = if (hasDelivery) 38 else 37
            jsonResponse(
                """{"rows":[${rows.joinToString(",")}],"cursor":{"lastEventId":"$cursor","lastSeqId":$seq},"hasMore":false}""",
            )
        }
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        val queue = hasTestTag("open_conversation_queue")
        waitOne(hasText(prompt))
        compose.onNodeWithText(prompt).assertIsDisplayed()
        compose.onNode(queue).assertDoesNotExist()

        fun findChecklist() {
            openChatAction("Find messages")
            compose.onNodeWithTag("conversation_find_query").performTextInput("launch checklist")
        }
        val oneMatch = hasFindMatchCount(1)
        findChecklist()
        waitOne(oneMatch)
        compose.onNodeWithText(prompt).assertIsDisplayed()
        compose.onNode(hasContentDescription("Back") and inTag("conversation_find")).performClick()

        deliveryAvailable.set(true)
        val history = readySession().chats.history
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        waitOne(hasTestTag("message_$deliveredId"))
        compose.onNode(queue).assertDoesNotExist()
        findChecklist()
        waitOne(oneMatch)
        compose.onNodeWithText(prompt).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingFindFromTheHitRestoresTheResultsAndClosingItReturnsToTheKeyboardTrigger() {
        enableKeyboardMode()
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        waitOne(hasText("Native history reply"))

        val actions = compose.onNodeWithContentDescription("Chat actions")
        actions.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        openChatAction("Find messages")
        val query = compose.onNodeWithTag("conversation_find_query")
        query.assertIsFocused().performTextInput("Native history")
        waitOne(hasFindMatchCount(1))
        val result = compose.onNodeWithText("Native history reply")
        result.performClick()
        waitOne(hasTestTag("conversation_find_hit"))

        openChatAction("Find messages")
        query.assertTextContains("Native history")
        waitOne(hasFindMatchCount(1))
        result.assertIsFocused()

        compose.onNodeWithContentDescription("Back").performClick()
        actions.assertIsFocused()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun findAndWorkspaceSearchKeepTheirOwnBackAndFocus() {
        val app = startList()
        compose.onNodeWithText("Personal chat").performClick()
        waitOne(hasText("Native history reply"))

        val workspaceSearch = compose.onNodeWithTag("chat_search")
        val workspaceEntry = compose.onNodeWithContentDescription("Search workspace")
        val workspaceQuery = compose.onNodeWithTag("chat_search_query")
        val query = compose.onNodeWithTag("conversation_find_query")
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

        compose.onNodeWithText("Native history reply").performClick()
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
        val rows = app.fixture.historyRows
        app.fixture.historyRows = { request ->
            if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_PERSONAL) statusResponse(403)
            else rows(request)
        }
        val history = readySession().chats.history
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        waitOne(hasText(app.getString(UiR.string.history_missing)))
        query.assertDoesNotExist()
        workspaceQuery.assertIsFocused().assertTextContains("project")
        compose.onNode(hasContentDescription("Back") and workspaceSearchAncestor).performClick()
        workspaceSearch.assertDoesNotExist()
        compose.onNodeWithText(app.getString(UiR.string.history_missing)).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w960dp-h800dp")
    fun openingTheCurrentChatFromWorkspaceSearchReturnsToTheConversation() {
        startList()
        compose.onNodeWithText("Personal chat").performClick()
        waitOne(hasText("Native history reply"))
        openChatAction("Find messages")
        val find = compose.onNodeWithTag("conversation_find")
        find.assertIsDisplayed()

        openWorkspaceSearch(query = "personal")
        compose.onNode(hasText("Personal chat") and inTag("chat_search_results")).performClick()

        compose.onNodeWithTag("chat_search").assertDoesNotExist()
        find.assertDoesNotExist()
        compose.onNodeWithText("Native history reply").assertIsDisplayed()
    }

    @Test
    fun findKeepsItsSnapshotDuringSyncAndClosesWhenTheConversationBecomesUnavailable() {
        val app = startList()
        val fixture = app.fixture
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Personal chat"))
        compose.onNodeWithText("Personal chat").performClick()
        val history = readySession().chats.history
        waitFor { compose.runOnIdle { history.uiState.value.phase == HistoryPhase.Ready } }

        openChatAction("Find messages")
        compose.onNodeWithTag("conversation_find_query").performTextInput("Native history")
        waitOne(hasFindMatchCount(1))
        val rows = fixture.historyRows
        val lastRead = compose.runOnIdle { history.uiState.value.confirmation }
        val refreshStarted = CountDownLatch(1)
        val finishRefresh = CountDownLatch(1)
        fixture.historyRows = { request ->
            if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_PERSONAL) {
                refreshStarted.countDown()
                finishRefresh.await()
            }
            rows(request)
        }
        try {
            compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
            waitFor { refreshStarted.count == 0L }
            compose.onNodeWithTag("conversation_find_query").assertIsFocused()
            compose.onNodeWithText("Native history reply").assertIsDisplayed()
        } finally {
            finishRefresh.countDown()
        }
        waitFor {
            compose.runOnIdle {
                val current = history.uiState.value
                current.phase == HistoryPhase.Ready && current.confirmation != lastRead
            }
        }
        compose.onNode(hasFindMatchCount(1)).assertIsDisplayed()

        fixture.historyRows = { request ->
            if (request.requestUrl?.pathSegments?.getOrNull(2) == CHAT_PERSONAL) statusResponse(403)
            else rows(request)
        }
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        val missing = app.getString(UiR.string.history_missing)
        waitOne(hasText(missing))
        compose.onNodeWithTag("conversation_find").assertDoesNotExist()
        compose.onNodeWithText("Native history reply").assertDoesNotExist()
        compose.onNodeWithText(missing).assertIsDisplayed()
        compose.onNodeWithTag("message_input").assertDoesNotExist()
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
            jsonResponse(
                """{"rows":[$rows],"cursor":{"lastEventId":"$HISTORY_LAST_EVENT","lastSeqId":37},"hasMore":false}""",
            )
        }
        startList()
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Personal chat"))
        compose.onNodeWithText("Personal chat").performClick()
        waitOne(hasText(reply))
        openChatAction("Find messages")
        compose.onNodeWithTag("conversation_find_query").performTextInput(term)
        waitOne(hasFindMatchCount(1))

        val layout =
            compose
                .onNode(
                    hasText(term, substring = true) and !hasSetTextAction(),
                    useUnmergedTree = true,
                )
                .textLayout()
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
            if (unread.get()) {
                jsonResponse(
                    """{"threads":{"$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
            } else {
                jsonResponse("""{"threads":{},"unreadAt":{}}""")
            }
        }
        app.fixture.historyDetail = {
            if (unread.get()) jsonResponse("""{"lastReadAt":null}""")
            else jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
        }
        app.fixture.commandResponse = { request ->
            if (request.method != "POST" || request.bodySize != 0L) null
            else
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_IN_PROJECT/mark-read" -> {
                        unread.set(false)
                        jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
                    }
                    "/api/chat-threads/$CHAT_IN_PROJECT/mark-unread" ->
                        if (rejectUnread.get()) statusResponse(409)
                        else {
                            unread.set(true)
                            jsonResponse("""{"lastReadAt":null}""")
                        }
                    else -> null
                }
        }
        startList()
        setResearchExpanded(true)
        val target = hasText("Project chat")
        compose.onNodeWithTag("chat_list").performScrollToNode(target)
        val unreadStatus = stateDesc("Unread")
        val available = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        fun awaitAction(status: SemanticsMatcher) = waitAny(target.and(status).and(available))
        fun choose(label: String) {
            compose.onNode(target).performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNode(target.and(inTag("workspace_popup"))).assertDoesNotExist()
            compose.onNodeWithText(label).performClick()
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
        compose.onNodeWithTag("conversation").assertDoesNotExist()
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
            if (completed.get()) {
                jsonResponse(
                    """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$newer"}}""",
                )
            } else {
                jsonResponse(
                    """{"threads":{"$CHAT_PERSONAL":"active","$CHAT_IN_PROJECT":"unread"},"unreadAt":{"$CHAT_IN_PROJECT":"$CHAT_DATE"}}""",
                )
            }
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
                    statusResponse(204)
                }
                else -> null
            }
        }
        startList()
        val unread = stateDesc("Unread")
        val active = stateDesc("Active")
        val filter = compose.onNodeWithContentDescription("Filter")
        waitOne(hasText("Personal chat").and(active))
        assertEquals(
            null,
            checkNotNull(indicatorRequest.get()).requestUrl?.queryParameter("includeActiveUnread"),
        )

        openFilter("Unread")
        val projectUnreadCount = stateDesc("Unread 1")
        waitOne(hasText("Research").and(projectUnreadCount))
        compose.onNodeWithText("Personal chat").assertDoesNotExist()
        compose.onNodeWithText("Project chat").assertDoesNotExist()

        filter.performClick()
        try {
            compose.onNodeWithText("Mark all as read").assertIsEnabled().performClick()
            waitFor { writes.isNotEmpty() }
            val request = writes.single()
            assertEquals("/api/chat-thread-unreads/mark-read", request.requestUrl?.encodedPath)
            assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
            assertEquals("{}", request.body.readUtf8())

            compose.onNodeWithText("Research").assert(projectUnreadCount)
            filter.performClick()
            compose.onNodeWithText("Mark all as read").assertIsNotEnabled()
            compose.onNode(hasText("Unread").and(inTag("workspace_popup"))).performClick()
        } finally {
            releaseWrite.countDown()
        }

        waitOne(hasText("Personal chat").and(unread))
        compose.onNodeWithText("Research").assertDoesNotExist()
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
                    statusResponse(503)
                } finally {
                    indicatorsExited.set(true)
                }
            } else {
                val value = if (unread.get()) "\"$CHAT_IN_PROJECT\":\"$CHAT_DATE\"" else ""
                val status = if (unread.get()) "\"$CHAT_IN_PROJECT\":\"unread\"" else ""
                jsonResponse("""{"threads":{$status},"unreadAt":{$value}}""")
            }
        }
        fixture.commandResponse = { request ->
            if (request.method != "POST") null
            else
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_IN_PROJECT/mute" -> {
                        commands.add(request)
                        events.add(
                            24L to
                                request.rowEvent(
                                    24,
                                    CHAT_IN_PROJECT,
                                    "sort_touched",
                                    ",\"muted\":true",
                                ),
                        )
                        statusResponse(503)
                    }
                    "/api/chat-threads/$CHAT_IN_PROJECT/mark-read" -> {
                        commands.add(request)
                        if (rejectRead.get()) statusResponse(503)
                        else {
                            unread.set(false)
                            jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
                        }
                    }
                    "/api/chat-threads/$CHAT_IN_PROJECT/unmute" -> {
                        commands.add(request)
                        events.add(
                            25L to
                                request.rowEvent(
                                    25,
                                    CHAT_IN_PROJECT,
                                    "sort_touched",
                                    ",\"muted\":false",
                                ),
                        )
                        statusResponse(204)
                    }
                    else -> null
                }
        }
        startList()
        setResearchExpanded(true)
        val target = hasText("Project chat")
        val row = compose.onNode(target)
        compose.onNodeWithTag("chat_list").performScrollToNode(target)
        val unreadBadge = stateDesc("Unread")
        waitAny(target.and(unreadBadge))
        indicatorsUnavailable.set(true)
        val available = SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick)
        val muted = stateDesc("Muted")
        val unconfirmed = "Couldn’t confirm the chat change."
        val rejected = "Couldn’t complete “Unmute chat”."
        try {
            row.performMouseInput { click(button = MouseButton.Secondary) }
            compose.onNodeWithText("Mute chat").performClick()
            waitFor { compose.runOnIdle { indicatorsEntered.count == 0L } }
            waitAny(target.and(muted).and(available))
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            assertFalse(indicatorsExited.get())
            compose.onNodeWithText(unconfirmed).assertDoesNotExist()
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Mark as read").assertDoesNotExist()
            compose.onNodeWithText("Mark as unread").assertDoesNotExist()
            assertFalse(indicatorsExited.get())
            compose.onNodeWithText("Unmute chat").performClick()
            waitAnyText(rejected)
            row.assert(muted)
            compose.onNodeWithText("Refresh chats").assertDoesNotExist()
            assertEquals(
                listOf("mute", "mark-read"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )

            rejectRead.set(false)
            awaitRowActionSettled(CHAT_IN_PROJECT)
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Unmute chat").performClick()
            waitAny(target.and(!muted).and(available))
            row.assert(!unreadBadge)
            assertEquals(ChatReadPhase.Loading, currentList()?.indicatorsPhase)
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Mark as unread").assertExists()
            compose.onNodeWithText("Mute chat").assertExists()
            assertFalse(indicatorsExited.get())
            assertEquals(
                listOf("mute", "mark-read", "mark-read", "unmute"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )
            assertEquals(
                2,
                commands.mapNotNull { it.requestUrl?.queryParameter("eventId") }.distinct().size,
            )
        } finally {
            releaseIndicators.countDown()
        }
        indicatorsUnavailable.set(false)
        refreshWorkspaceChats()
        waitFor { currentList()?.indicatorsPhase == ChatReadPhase.Ready }
        compose.onNodeWithTag("chat_list").performScrollToNode(target)
        row.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Mark as unread").assertExists()
        compose.onNodeWithText("Mute chat").assertExists()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun markingReadInUnreadCanBeUndoneThroughCanonicalReadActions() {
        val app = enableKeyboardMode()
        val unread = AtomicBoolean(true)
        val commands = CopyOnWriteArrayList<String>()
        val releaseRead = CountDownLatch(1)
        val releaseUndo = CountDownLatch(1)
        app.fixture.indicators = {
            if (unread.get())
                jsonResponse(
                    """{"threads":{"$CHAT_PERSONAL":"unread"},"unreadAt":{"$CHAT_PERSONAL":"$CHAT_DATE"}}""",
                )
            else jsonResponse("""{"threads":{},"unreadAt":{}}""")
        }
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/mark-read" -> {
                    commands.add("read")
                    check(releaseRead.await(10, TimeUnit.SECONDS))
                    unread.set(false)
                    jsonResponse("""{"lastReadAt":"$CHAT_DATE"}""")
                }
                "/api/chat-threads/$CHAT_PERSONAL/mark-unread" -> {
                    commands.add("unread")
                    check(releaseUndo.await(10, TimeUnit.SECONDS))
                    unread.set(true)
                    jsonResponse("""{"lastReadAt":null}""")
                }
                else -> null
            }
        }
        startList()
        openFilter("Unread")
        val rowTag = "chat_$CHAT_PERSONAL"
        val row = chatRow()
        compose.onNodeWithTag("chat_list").performScrollToNode(hasTestTag(rowTag))
        val undo = compose.onNodeWithText("Undo")
        try {
            row.performTouchInput { swipe(center.copy(x = width * 0.2f), center) }
            waitFor { commands.size == 1 }
            row.assertDoesNotExist()
            undo.assertDoesNotExist()
        } finally {
            releaseRead.countDown()
        }
        waitOne(hasText("Chat marked as read"))
        row.assertDoesNotExist()
        try {
            undo.performKeyInput { pressKey(Key.Tab) }
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 2 }
            waitOne(hasTestTag(rowTag) and isFocused(), 5_000)
            row.assertIsDisplayed()
            undo.assertDoesNotExist()
            assertFalse(unread.get())
        } finally {
            releaseUndo.countDown()
        }
        waitFor { unread.get() && commands.size == 2 && currentList()?.rowUndo == null }
        row.assertExists()
        assertEquals(listOf("read", "unread"), commands.toList())
        undo.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aCommittedArchiveSwipeOffersUndoAcrossFiltersAndRename() {
        val app = enableKeyboardMode()
        val events = app.fixture.rowEventTail()
        val commands = CopyOnWriteArrayList<RecordedRequest>()
        val releaseRename = CountDownLatch(1)
        val releaseUndo = CountDownLatch(1)
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                    commands.add(request)
                    events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                    statusResponse(204)
                }
                "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> {
                    commands.add(request)
                    releaseUndo.await()
                    events.add(26L to request.rowEvent(26, CHAT_PERSONAL, "unarchived"))
                    statusResponse(204)
                }
                "/api/chat-threads/$CHAT_PERSONAL/rename" -> {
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
                    statusResponse(204)
                }
                else -> null
            }
        }
        startList()
        val row = chatRow()
        compose.onNodeWithTag("chat_list").performScrollToNode(hasTestTag("chat_$CHAT_PERSONAL"))
        val left = row.getUnclippedBoundsInRoot().left
        row.performTouchInput { swipe(center, center.copy(x = centerX - 44.dp.toPx())) }
        row.assertIsDisplayed()
        assertEquals(left, row.getUnclippedBoundsInRoot().left)
        row.performTouchInput {
            swipe(center, center.copy(x = centerX - 90.dp.toPx(), y = centerY - 120.dp.toPx()))
        }
        assertEquals(left, row.getUnclippedBoundsInRoot().left)
        row.performTouchInput {
            down(center)
            moveTo(center + Offset(-104.dp.toPx(), 0f))
            moveTo(center + Offset(-96.dp.toPx(), 72.dp.toPx()))
            up()
        }
        row.assertIsDisplayed()
        assertEquals(left, row.getUnclippedBoundsInRoot().left)
        assertTrue(commands.isEmpty())

        row.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
        waitAnyText("Chat archived")
        row.assertDoesNotExist()
        openFilter("Archived")
        val undo = compose.onNodeWithText("Undo").assertIsDisplayed()
        val dismiss = compose.onNodeWithContentDescription("Dismiss")
        val undoBounds = undo.getUnclippedBoundsInRoot()
        val dismissBounds = dismiss.getUnclippedBoundsInRoot()
        val messageBounds = compose.onNodeWithText("Chat archived").getUnclippedBoundsInRoot()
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
        try {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameThread(CHAT_PERSONAL, "Weekly brief") }
            waitFor { commands.size == 2 }
            undo.assertIsDisplayed().assertIsNotEnabled()
        } finally {
            releaseRename.countDown()
        }
        awaitRowActionSettled(CHAT_PERSONAL)
        assertEquals(2, commands.size)
        try {
            undo.assertIsEnabled().performKeyInput { pressKey(Key.Tab) }
            undo.focusAndPress(Key.Enter)
            waitFor(5_000) { commands.size == 3 }
            waitOne(hasTestTag("chat_list") and isFocused(), 5_000)
            row.assertDoesNotExist()
            undo.assertDoesNotExist()
            compose.onNodeWithTag("chat_filter_heading").assert(hasText("Archived"))
        } finally {
            releaseUndo.countDown()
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
        app.fixture.commandResponse = { request ->
            if (
                request.method != "DELETE" ||
                    request.requestUrl?.encodedPath != "/api/chat-threads/$CHAT_PERSONAL"
            )
                null
            else {
                requests.incrementAndGet()
                started.countDown()
                release.await()
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "deleted"))
                statusResponse(204)
            }
        }
        try {
            startList()
            val row = chatRow()
            compose
                .onNodeWithTag("chat_list")
                .performScrollToNode(hasTestTag("chat_$CHAT_PERSONAL"))
            row.performClick()
            compose.onNodeWithTag("conversation").assertExists()
            fun openConfirmation() {
                row.longPress()
                compose.onNodeWithText("Delete chat").performClick()
                compose.onNodeWithText("Delete chat?").assertIsDisplayed()
            }
            openConfirmation()
            compose.onNodeWithText("Cancel").performClick()
            row.assertIsDisplayed().assertIsSelected()
            assertEquals(0, requests.get())

            openConfirmation()
            compose.onNodeWithText("Delete chat").performClick()
            waitFor { started.count == 0L }
            row.assertDoesNotExist()
            compose.onNodeWithTag("conversation").assertDoesNotExist()
            compose.onNodeWithTag("workspace_new_chat").assertExists()
            compose.onNodeWithText("Undo").assertDoesNotExist()
            release.countDown()
            waitFor {
                currentList()?.let { list ->
                    CHAT_PERSONAL !in list.pendingRowActions &&
                        list.threads.none { it.id == CHAT_PERSONAL }
                } == true
            }
            row.assertDoesNotExist()
            assertEquals(1, requests.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun deletingAnActiveConversationShowsTheRejectionInTheReturnedInbox() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            val row = chatRow()
            row.performClick()
            compose.onNodeWithContentDescription("Chat actions").performClick()
            confirmChatDelete()
            waitFor { deleteStarted.count == 0L }
            row.assertDoesNotExist()

            rejectDelete.countDown()
            val notice = hasText("Couldn’t delete the chat.") and inTag("chat_list_feedback")
            waitOne(notice)
            row.assertIsDisplayed()

            chatRow(CHAT_IN_PROJECT).performClick()
            compose.onNodeWithContentDescription("Back").performClick()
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
            compose.onNodeWithTag("chat_list").assertDoesNotExist()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("chat_list").assertIsDisplayed()

            rejectDelete.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            row.assertIsDisplayed()
            compose.onNodeWithText("Couldn’t delete the chat.").assertDoesNotExist()
        }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun twoPaneSearchRetiresLateInboxDeleteFeedbackAndKeepsConversationVisible() =
        withPendingRejectedDelete { deleteStarted, rejectDelete ->
            setResearchExpanded(true)
            chatRow(CHAT_IN_PROJECT).performClick()
            val conversation = compose.onNodeWithTag("conversation").assertIsDisplayed()
            val row = chatRow()
            row.longPress()
            confirmChatDelete()
            waitFor { deleteStarted.count == 0L }
            openWorkspaceSearch()
            compose.onNodeWithTag("chat_search").assertIsDisplayed()
            conversation.assertIsDisplayed()

            rejectDelete.countDown()
            waitFor {
                currentList()?.let { list ->
                    CHAT_PERSONAL !in list.pendingRowActions &&
                        list.threads.any { it.id == CHAT_PERSONAL && it.hidden != true }
                } == true
            }
            val failure = compose.onNodeWithText("Couldn’t delete the chat.")
            failure.assertDoesNotExist()
            compose.onNode(hasContentDescription("Back") and inTag("chat_search")).performClick()
            row.assertIsDisplayed()
            conversation.assertIsDisplayed()
            failure.assertDoesNotExist()
        }

    private fun confirmChatDelete() {
        compose.onNodeWithText("Delete chat").performClick()
        compose.onNodeWithText("Delete chat?").assertIsDisplayed()
        compose.onNodeWithText("Delete chat").performClick()
    }

    private fun withPendingRejectedDelete(exercise: (CountDownLatch, CountDownLatch) -> Unit) {
        val deleteStarted = CountDownLatch(1)
        val rejectDelete = CountDownLatch(1)
        chatApp.fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL"
            ) {
                deleteStarted.countDown()
                check(rejectDelete.await(10, TimeUnit.SECONDS))
                statusResponse(400)
            } else null
        }
        startList()
        try {
            exercise(deleteStarted, rejectDelete)
        } finally {
            rejectDelete.countDown()
        }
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
        app.fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath != "/api/chat-threads/$CHAT_PERSONAL/archive") null
            else if (requests.incrementAndGet() == 1) {
                writing.countDown()
                rejectWrite.await()
                statusResponse(400)
            } else {
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                statusResponse(204)
            }
        }
        try {
            startList()
            val row = chatRow()
            compose
                .onNodeWithTag("chat_list")
                .performScrollToNode(hasTestTag("chat_$CHAT_PERSONAL"))
            holdRead.set(true)
            refreshWorkspaceChats()
            waitFor { compose.runOnIdle { reading.count == 0L } }
            row.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
            waitFor { compose.runOnIdle { writing.count == 0L } }
            row.assertDoesNotExist()
            rejectWrite.countDown()
            waitAnyText("Couldn’t complete “Archive chat”.")
            row.assertIsDisplayed()
            compose.onNodeWithText("Refresh chats").assertDoesNotExist()
            compose.onNodeWithText("Undo").assertDoesNotExist()
            awaitRowActionSettled(CHAT_PERSONAL)

            releaseRead.countDown()
            row.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
            waitAnyText("Chat archived")
            row.assertDoesNotExist()
            assertEquals(2, requests.get())
        } finally {
            rejectWrite.countDown()
            releaseRead.countDown()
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
        compose.onNodeWithTag("conversation").performScrollToNode(hasText("Hello history"))
        val jump = hasTestTag("conversation_jump")
        waitOne(jump)
        val composer = compose.onNodeWithTag("chat_composer").assertIsDisplayed()
        val bottom = composer.getUnclippedBoundsInRoot().bottom
        openChatAction("Archive chat")
        waitAny(hasText("Undo") and isEnabled())
        val feedback = compose.onNodeWithTag("conversation_feedback").assertIsDisplayed()
        val feedbackBounds = feedback.getUnclippedBoundsInRoot()
        val jumpBounds = compose.onNode(jump).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(
            "Gap below the reading jump",
            8f,
            (feedbackBounds.top - jumpBounds.bottom).value,
            1f,
        )
        val composerTop = composer.getUnclippedBoundsInRoot().top
        assertEquals(8f, (composerTop - feedbackBounds.bottom).value, 1f)
        val undoBounds = compose.onNodeWithText("Undo").getUnclippedBoundsInRoot()
        assertTrue(undoBounds.right - undoBounds.left >= 48.dp)
        assertTrue(undoBounds.bottom - undoBounds.top >= 48.dp)
        compose.onNodeWithText("Undo").assertIsDisplayed().performClick()
        compose.onNodeWithTag("conversation").assertIsDisplayed()
        assertEquals(bottom, composer.assertIsDisplayed().getUnclippedBoundsInRoot().bottom)
        compose.onNodeWithContentDescription("Back").performClick()
        waitAny(hasTestTag("chat_$CHAT_PERSONAL"))
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun splitConversationKeepsArchiveFeedbackWithTheInitiatingConversation() {
        val fixture = chatApp.fixture
        val events = fixture.rowEventTail()
        val accept = AtomicBoolean(false)
        fixture.commandResponse = { request ->
            if (request.requestUrl?.encodedPath != "/api/chat-threads/$CHAT_PERSONAL/archive") null
            else if (!accept.get()) statusResponse(400)
            else {
                events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                statusResponse(204)
            }
        }
        startList()
        val row = chatRow()
        row.performClick()

        fun assertConversationFeedback(message: String) {
            waitAnyText(message)
            compose.onNodeWithTag("conversation_feedback").assertIsDisplayed()
            compose.onNodeWithTag("chat_list_feedback").assertDoesNotExist()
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
            compose.onNodeWithTag("chat_list").assertDoesNotExist()
            assertConversationFeedback("Undo")

            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("chat_list").assertIsDisplayed()
            compose.onNodeWithText("Undo").assertDoesNotExist()
        } finally {
            RuntimeEnvironment.setQualifiers(originalQualifiers)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aConversationFailureAndListFeedbackAreVisibleAtTheSameTime() {
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        chatApp.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/projects/$CHAT_PROJECT" ->
                    if (request.method == "DELETE") {
                        deleteStarted.countDown()
                        releaseDelete.await()
                        statusResponse(503).setHeader("Retry-After", "0")
                    } else null
                "/api/chat-threads/$CHAT_PERSONAL/archive" -> statusResponse(400)
                else -> null
            }
        }
        startList()
        chatRow().performClick()
        compose.onNodeWithText("Research").performMouseInput {
            click(button = MouseButton.Secondary)
        }
        compose.onNodeWithText("Delete Project").performClick()
        try {
            compose.onNodeWithText("Delete Project").performClick()
            waitFor { deleteStarted.count == 0L }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
        } finally {
            releaseDelete.countDown()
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
            if (request.requestUrl?.pathSegments?.lastOrNull() == "mark-read") statusResponse(409)
            else null
        }
        startList()
        chatRow().longPress()
        compose.onNodeWithText("Archive chat").performClick()
        val undo = hasText("Undo")
        waitOne(undo)

        openFilter("Mark all as read")
        val failure = hasText("Couldn’t mark chats as read.")
        waitOne(failure)
        compose.onNode(undo).assertDoesNotExist()
        compose.onNodeWithText("Research").assert(stateDesc("Unread 1"))

        compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
        compose.onNode(failure).assertDoesNotExist()
        compose.onNode(undo).performClick()
        waitOne(hasTestTag("chat_$CHAT_PERSONAL"))
    }

    @Test
    fun archiveUndoExpiresAfterFiveSecondsAndKeepsTheArchive() {
        archivePersonalChatForUndo()
        val undo = compose.onNodeWithText("Undo")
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
            val undo = compose.onNodeWithText("Undo")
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
        compose.onNode(row).longPress()
        compose.onNodeWithText("Unarchive chat").performClick()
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
        chatRow().longPress()
        compose.onNodeWithText("Archive chat").performClick()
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
                    statusResponse(204)
                }
                "/api/chat-threads/$CHAT_IN_PROJECT/unarchive" -> statusResponse(400)
                "/api/chat-thread-unreads/mark-read" -> statusResponse(409)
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
        chatRow(CHAT_IN_PROJECT).longPress()
        compose.onNodeWithText("Archive chat").performClick()
        waitOne(undo and listHost)
        compose.onNode(undo and conversationHost).assertIsDisplayed()
        advanceUndoTimeBy(2_000)

        openFilter("Archived")
        chatRow(CHAT_IN_PROJECT).longPress()
        compose.onNodeWithText("Unarchive chat").performClick()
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
        fixture.commandResponse = { request ->
            if (request.method != "POST") null
            else
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_PERSONAL/archive" -> {
                        commands.add(request)
                        events.add(24L to request.rowEvent(24, CHAT_PERSONAL, "archived"))
                        statusResponse(204)
                    }
                    "/api/chat-threads/$CHAT_PERSONAL/unarchive" -> {
                        commands.add(request)
                        check(releaseUnarchive.await(10, TimeUnit.SECONDS))
                        events.add(25L to request.rowEvent(25, CHAT_PERSONAL, "unarchived"))
                        statusResponse(204)
                    }
                    else -> null
                }
        }
        try {
            startList()
            val target = hasTestTag("chat_$CHAT_PERSONAL")
            val row = compose.onNode(target)
            compose.onNodeWithTag("chat_list").performScrollToNode(target)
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
            row.longPress()
            compose.onNodeWithText("Archive chat").performClick()
            waitFor { compose.runOnIdle { readback.count == 0L } }
            row.assertDoesNotExist()
            compose.onNodeWithTag("conversation").assertExists()
            release.countDown()
            waitFor { compose.onAllNodes(target).fetchSemanticsNodes().isEmpty() }
            openFilter("Archived")
            val filterLabel = "Archived"
            val filterLayout =
                compose.onNodeWithTag("chat_filter_heading", useUnmergedTree = true).textLayout()
            assertEquals(filterLabel.length, filterLayout.getLineEnd(0, visibleEnd = true))
            compose.onNodeWithTag("chat_list").performScrollToNode(target)
            awaitRowActionSettled(CHAT_PERSONAL)
            row.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Unarchive chat").performClick()
            waitFor { commands.size == 2 }
            row.assertDoesNotExist()
            compose.onNodeWithText("Chat unarchived").assertDoesNotExist()
            releaseUnarchive.countDown()
            waitOne(hasText("Chat unarchived"))
            compose.onNodeWithText("Undo").assertIsDisplayed()
            openFilter("Inbox")
            compose.onNodeWithTag("chat_list").performScrollToNode(target)
            row.assertExists()
            compose.onNodeWithTag("conversation").assertExists()
            awaitRowActionSettled(CHAT_PERSONAL)
            assertEquals(
                listOf("archive", "unarchive"),
                commands.map { it.requestUrl?.pathSegments?.last() },
            )
            assertEquals(
                2,
                commands.mapNotNull { it.requestUrl?.queryParameter("eventId") }.distinct().size,
            )
        } finally {
            release.countDown()
            releaseUnarchive.countDown()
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
        fixture.commandResponse = { request ->
            if (request.method != "POST") null
            else
                when (request.requestUrl?.encodedPath) {
                    "/api/chat-threads/$CHAT_PERSONAL/rename" -> {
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
                        statusResponse(503)
                    }
                    "/api/chat-threads/$CHAT_PERSONAL/pin" -> {
                        commands.add(request)
                        pinResponse.await()
                        val rank = request.requestUrl?.queryParameter("pinOrder")
                        events.add(
                            25L to
                                request.rowEvent(
                                    25,
                                    CHAT_PERSONAL,
                                    "pinned",
                                    ",\"pinOrder\":\"$rank\"",
                                ),
                        )
                        statusResponse(204)
                    }
                    "/api/chat-threads/$CHAT_PERSONAL/unpin" -> {
                        commands.add(request)
                        events.add(26L to request.rowEvent(26, CHAT_PERSONAL, "unpinned"))
                        statusResponse(204)
                    }
                    else -> null
                }
        }
        try {
            startList()
            waitAnyText("Personal chat")
            val row = chatRow()
            fun choose(label: String) {
                row.performSemanticsAction(SemanticsActions.OnLongClick)
                compose.onNodeWithText(label).performClick()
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
            compose.onNodeWithText("Rename chat").assertExists()
            compose.onNodeWithText("Pin chat").performClick()
            waitAny(personal.and(stateDesc("Active, Pinned, Updating chat…")))
            pinResponse.countDown()
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal.and(pinned))
            choose("Unpin chat")
            awaitRowActionSettled(CHAT_PERSONAL)
            waitAny(personal.and(!pinned))
            compose.onNodeWithTag("conversation").assertDoesNotExist()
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
        } finally {
            renameResponse.countDown()
            release.countDown()
            pinResponse.countDown()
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
        val project = compose.onNodeWithText("Research")
        val action = compose.onNodeWithText("New chat in this Project")
        val archiveEmpty = compose.onNodeWithText("No archived chats")
        try {
            app.responseGate.countDown()
            waitOne(hasText("Research"))
            compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Research"))
            project.performClick()
            project.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse))
            action.assertDoesNotExist()

            openFilter("Archived")
            compose.onNodeWithTag("chat_filter_heading").assert(hasText("Archived"))
            archiveEmpty.assertDoesNotExist()
            compose.onNodeWithText("Back to Inbox").assertIsDisplayed().performClick()
            project.assertIsDisplayed()
        } finally {
            releaseChats.countDown()
        }

        waitOne(hasText("New chat in this Project"))
        val actionBounds = action.assertIsEnabled().getUnclippedBoundsInRoot()
        assertTrue(actionBounds.right - actionBounds.left >= 48.dp)
        assertTrue(actionBounds.bottom - actionBounds.top >= 48.dp)
        val actionStyle =
            compose
                .onNodeWithText("New chat in this Project", useUnmergedTree = true)
                .textLayout()
                .layoutInput
                .style
        assertEquals(16.sp, actionStyle.fontSize)
        assertEquals(24.sp, actionStyle.lineHeight)
        assertEquals(FontWeight.Normal, actionStyle.fontWeight)
        openFilter("Archived")
        waitOne(hasText("No archived chats"))
        val emptyBounds = archiveEmpty.assertIsDisplayed().getUnclippedBoundsInRoot()
        val backToInbox = compose.onNodeWithText("Back to Inbox")
        val art =
            compose
                .onNodeWithTag("content-empty-illustration")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(130f, (art.bottom - art.top).value, 1f)
        assertEquals(16f, (emptyBounds.top - art.bottom).value, 1f)
        assertTrue(art.top > backToInbox.getUnclippedBoundsInRoot().bottom)
        assertEquals((emptyBounds.left + emptyBounds.right).value, (art.left + art.right).value, 2f)
        backToInbox.performClick()
        waitOne(hasText("New chat in this Project"))
        action.performClick()
        compose.onNode(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        compose.onNodeWithContentDescription("Send to Research").assertIsDisplayed()
        compose.onNodeWithTag("message_input").assertIsDisplayed()
    }

    @Test
    fun aPopulatedProjectStartsItsOwnChatFromTheRowMenu() {
        startList()
        compose.onNodeWithTag("chat_list").performScrollToNode(hasText("Research"))
        compose.onNodeWithText("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNode(hasText("Research").and(inTag("workspace_popup"))).assertDoesNotExist()
        compose.onNodeWithText("New chat in this Project").performClick()
        compose.onNode(hasText("Research") and !hasTestTag("composer_destination")).assertExists()
        compose.onNodeWithContentDescription("Send to Research").assertIsDisplayed()
        compose.onNodeWithTag("message_input").assertExists()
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
        app.fixture.commandResponse = { request ->
            if (
                request.method == "PATCH" &&
                    request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT"
            ) {
                writeSent.set(true)
                jsonResponse(
                    """{"id":"$CHAT_PROJECT","name":"Newer name","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE"}""",
                )
            } else null
        }
        startList()

        try {
            compose.onNodeWithText("Research").longPress()
            compose.onNodeWithText("Rename").performClick()
            val editor = compose.onNodeWithContentDescription("Project name")
            editor.performTextReplacement("Submitted name")
            editor.assertTextContains("Submitted name")
            compose.onNodeWithText("Save").assertIsEnabled().performClick()
            waitOne(hasText("Newer name"))

            editor.assertDoesNotExist()
            compose.onNodeWithText("Newer name").assertIsDisplayed()
            compose.onNodeWithText("Project name saved").assertDoesNotExist()
            waitFor { readbackStarted.count == 0L }
            compose.onNodeWithText("Newer name").longPress()
            compose.onNodeWithText("Rename").assertIsEnabled().performClick()
            editor.assertTextContains("Newer name")
            compose.onNodeWithText("Save").assertIsNotEnabled()
        } finally {
            releaseReadback.countDown()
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
        app.fixture.commandResponse = { request ->
            if (
                request.method != "PATCH" ||
                    request.requestUrl?.encodedPath != "/api/projects/$CHAT_PROJECT"
            ) {
                null
            } else {
                val body = request.jsonCommandBody()
                check(body.getValue("name").jsonPrimitive.content == "Field notes")
                writes.add(body.getValue("eventId").jsonPrimitive.content)
                pending.await()
                statusResponse(503)
            }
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
        val editor = compose.onNodeWithContentDescription("Project name")
        val save = compose.onNodeWithText("Save")
        var beforeSaveReads = 0
        try {
            compose.onNodeWithText("Research").longPress()
            compose.onNodeWithText("Rename").performClick()
            editor.performTextReplacement("a".repeat(121))
            val nameTooLong = app.getString(R.string.chat_project_name_too_long, 120)
            val lengthError = compose.onNodeWithText(nameTooLong, useUnmergedTree = true)
            lengthError.assertDoesNotExist()
            val fieldBounds = editor.getUnclippedBoundsInRoot()
            val saveBounds = save.getUnclippedBoundsInRoot()
            save.performClick()
            lengthError.assertIsDisplayed()
            editor.assert(SemanticsMatcher.expectValue(SemanticsProperties.Error, nameTooLong))
            assertEquals(fieldBounds, editor.getUnclippedBoundsInRoot())
            assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
            assertTrue(writes.isEmpty())
            editor.performTextReplacement("  Field notes  ")
            lengthError.assertDoesNotExist()
            assertEquals(saveBounds, save.getUnclippedBoundsInRoot())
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
            val saving = compose.onNodeWithText(app.getString(UiR.string.settings_saving))
            assertEquals(saveBounds, saving.assertIsNotEnabled().getUnclippedBoundsInRoot())
            compose.onNodeWithText("Cancel").assertIsNotEnabled()
            assertEquals("Research", currentList()?.projects?.single()?.name)
            editor.performTextReplacement("New project draft")
            editor.performTextInputSelection(TextRange(2, 6))
        } finally {
            pending.countDown()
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
        compose.onNodeWithText(failure).assertDoesNotExist()
        compose.onNodeWithText("Project name saved").assertDoesNotExist()
        editor.performTextReplacement("  Field notes  ")
        save.assertIsNotEnabled()
        assertEquals(1, writes.size)
        compose.onNodeWithText("Cancel").performClick()
        editor.assertDoesNotExist()
        compose.onNodeWithText("Field notes").assertIsDisplayed()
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
                statusResponse(409)
            } else null
        }
        startList()
        val chat = chatRow()
        compose.onNodeWithText("Research").performClick()
        val projectChild = chatRow(CHAT_IN_PROJECT)
        val positionBeforeRejection: Dp
        try {
            val chats = readySession().chats
            compose.runOnIdle { chats.renameProject(CHAT_PROJECT, "Field notes") }
            waitFor { renameStarted.get() }
            compose.onNodeWithText("Research").assertIsDisplayed()

            compose
                .onNodeWithTag("chat_list")
                .performScrollToNode(hasTestTag("chat_$CHAT_PERSONAL"))
            chat.performTouchInput { swipe(center.copy(x = width * 0.8f), center) }
            waitAnyText("Chat archived")
            positionBeforeRejection =
                projectChild.assertIsDisplayed().getUnclippedBoundsInRoot().top
        } finally {
            releaseRename.countDown()
        }
        waitFor { currentList()?.projectRenameRejection?.projectId == CHAT_PROJECT }
        compose.onNodeWithText("Research").assertIsDisplayed()
        assertEquals(positionBeforeRejection, projectChild.getUnclippedBoundsInRoot().top)
        val undo = compose.onNodeWithText("Undo").assertIsDisplayed().assertIsEnabled()

        undo.performClick()
        awaitRowActionSettled(CHAT_PERSONAL)
        chat.assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun keyboardMoveFocusesTheCollapsedDestinationWithoutOpeningIt() {
        prepareKeyboardProjectMove()

        chatRow().focusAndPress(Key.Menu)
        compose.onNodeWithText("Move chat").focusAndPress(Key.Enter)
        chooseResearchByKeyboard()

        assertCollapsedProjectMove()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMoveFocusesTheCollapsedDestinationInTheVisibleList() {
        prepareKeyboardProjectMove()
        openPersonalConversation()
        chooseConversationMove()

        assertCollapsedProjectMove()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        compose.onNodeWithText("Hello history").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMoveFocusesTheVisibleProjectWhenTheFilterExcludesTheChat() {
        prepareKeyboardProjectMove()
        openPersonalConversation()
        openFilter("Unread")

        val filterHeading = compose.onNodeWithTag("chat_filter_heading")
        filterHeading.assert(hasText("Unread"))
        chatRow().assertDoesNotExist()
        compose.onNodeWithText("Research").assertIsDisplayed()

        chooseConversationMove()

        assertCollapsedProjectMove()
        filterHeading.assert(hasText("Unread"))
        compose.onNodeWithText("Hello history").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp")
    fun keyboardConversationMovePickerFocusesTheCollapsedDestinationInTheVisibleList() {
        prepareKeyboardProjectMove(includeSecondProject = true)
        openPersonalConversation()
        openConversationMovePicker()
        val picker = hasAnyAncestor(isDialog())
        val create = compose.onNode(hasText("New Project") and picker).getUnclippedBoundsInRoot()
        val research = compose.onNode(hasText("Research") and picker).getUnclippedBoundsInRoot()
        assertTrue(create.top < research.top)
        compose.onNode(hasText("Archived destination") and picker).assertDoesNotExist()
        chooseResearchByKeyboard()

        assertCollapsedProjectMove()
        compose.onNodeWithText("Personal chat").assertIsDisplayed()
        compose.onNodeWithText("Hello history").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun compactConversationMoveKeepsTheOriginFocusedAndSettlesSilently() {
        prepareKeyboardProjectMove()
        openPersonalConversation()
        chooseConversationMove()

        assertMoveSettledSilently()
        compose.onNodeWithTag("chat_list").assertDoesNotExist()
        compose.onNodeWithContentDescription("Chat actions").assertIsFocused()
        compose.onNodeWithText("Hello history").assertIsDisplayed()

        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithTag("chat_list").assertIsDisplayed()
        chatRow().assertDoesNotExist()
        compose.onNodeWithTag("chat_list_feedback").assertDoesNotExist()
    }

    private fun prepareKeyboardProjectMove(includeSecondProject: Boolean = false) {
        val app = enableKeyboardMode()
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
        app.fixture.commandResponse = { request ->
            if (
                request.method == "PUT" &&
                    request.requestUrl?.encodedPath == "/api/chat-threads/$CHAT_PERSONAL/project"
            ) {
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
            } else null
        }
        startList()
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
        compose.onNodeWithContentDescription("Chat actions").focusAndPress(Key.Enter)
        compose.onNodeWithText("Move chat").focusAndPress(Key.Enter)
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
        compose.onNodeWithText("Project chat").assertDoesNotExist()
    }

    private fun assertMoveSettledSilently() {
        waitFor {
            val list = currentList() ?: return@waitFor false
            CHAT_PERSONAL !in list.pendingRowActions &&
                list.confirmedThreads.any { it.id == CHAT_PERSONAL && it.projectId == CHAT_PROJECT }
        }
        compose.onNodeWithTag("chat_list_feedback").assertDoesNotExist()
        compose.onNodeWithTag("conversation_feedback").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun optimisticProjectDeletionClosesDialogImmediatelyAndRollsBackWithSnackbar() {
        val app = enableKeyboardMode()
        val deleteIds = CopyOnWriteArrayList<String>()
        val releaseDelete = CountDownLatch(1)
        val initialEvents = app.fixture.events
        app.fixture.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") != null) initialEvents(request)
            else
                jsonResponse(
                    """{"events":[${chatEventWire()},${chatEventWire(id = "77777777-7777-4777-8777-777777777777", seq = 23, thread = CHAT_IN_PROJECT, extra = ",\"projectId\":\"$CHAT_PROJECT\"", title = "Project chat")},${chatEventWire(id = "00000024-0000-4000-8000-000000000000", seq = 24, kind = "pinned", extra = ",\"pinOrder\":\"a0\"")},${chatEventWire(id = "00000025-0000-4000-8000-000000000000", seq = 25, thread = CHAT_IN_PROJECT, kind = "pinned", extra = ",\"pinOrder\":\"a2\"")}],"hasMore":false}""",
                )
        }
        app.fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT"
            ) {
                deleteIds += request.commandEventId()
                releaseDelete.await()
                statusResponse(503).setHeader("Retry-After", "0")
            } else null
        }
        startList()
        val projectRow = compose.onNodeWithText("Research")
        projectRow.focusAndPress(Key.Menu)
        compose.onNodeWithText("Delete Project").performClick()
        compose.onNodeWithText("Delete Project?").assertIsDisplayed()
        compose
            .onNode(hasText("Research", substring = true).and(hasAnyAncestor(isDialog())))
            .assertIsDisplayed()
        assertEquals(0, deleteIds.size)
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Delete Project?").assertDoesNotExist()
        projectRow.assertIsFocused()

        projectRow.performKeyInput { pressKey(Key.Menu) }
        compose.onNodeWithText("Delete Project").performClick()
        compose.onNodeWithText("Delete Project?").assertIsDisplayed()
        try {
            compose.onNodeWithText("Delete Project").assertIsEnabled().performClick()
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            compose.onNodeWithText("Research").assertDoesNotExist()
            chatRow().assertIsDisplayed()
            chatRow(CHAT_IN_PROJECT).assertIsDisplayed()
            assertTrue(
                chatRow().fetchSemanticsNode().boundsInRoot.top <
                    chatRow(CHAT_IN_PROJECT).fetchSemanticsNode().boundsInRoot.top,
            )
            waitFor { deleteIds.size == 1 }
        } finally {
            releaseDelete.countDown()
        }
        val inListFeedback = inTag("chat_list_feedback")
        val failure = hasText("Couldn’t delete the Project.") and inListFeedback
        waitOne(failure)
        compose.onNodeWithText("Delete Project?").assertDoesNotExist()
        compose.onNodeWithText("Research").assertIsDisplayed()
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
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        chatApp.fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT"
            ) {
                deleteStarted.countDown()
                releaseDelete.await()
                statusResponse(503).setHeader("Retry-After", "0")
            } else null
        }
        startList()
        try {
            compose.onNodeWithText("Research").longPress()
            compose.onNodeWithText("Delete Project").performClick()
            compose.onNodeWithText("Delete Project").performClick()
            waitFor { deleteStarted.count == 0L }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            chatRow().performClick()
            compose.onNodeWithTag("chat_list").assertDoesNotExist()

            releaseDelete.countDown()
            waitFor { currentList()?.let { it.projectList.pendingDeletes.isEmpty() } == true }
            val failure = "Couldn’t delete the Project."
            compose.onNodeWithText(failure).assertDoesNotExist()

            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Research").assertIsDisplayed()
            compose.onNodeWithText(failure).assertDoesNotExist()
        } finally {
            releaseDelete.countDown()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun movingAChatPreservesAQueuedProjectDeletionError() {
        val app = chatApp
        val releaseDelete = CountDownLatch(1)
        val deleteStarted = CountDownLatch(1)
        val events = app.fixture.rowEventTail()
        app.fixture.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/projects/$CHAT_PROJECT" -> {
                    deleteStarted.countDown()
                    releaseDelete.await()
                    statusResponse(409)
                }
                "/api/chat-threads/$CHAT_PERSONAL/archive" -> statusResponse(400)
                "/api/chat-threads/$CHAT_PERSONAL/project" -> {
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
                else -> null
            }
        }
        startList()
        val inListFeedback = inTag("chat_list_feedback")
        val archiveError = hasText("Couldn’t complete “Archive chat”.") and inListFeedback
        val projectError = hasText("Couldn’t delete the Project.") and inListFeedback
        val personal = chatRow()
        try {
            compose.onNodeWithText("Research").longPress()
            compose.onNodeWithText("Delete Project").performClick()
            compose.onNodeWithText("Delete Project").performClick()
            waitFor { deleteStarted.count == 0L }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()

            personal.longPress()
            compose.onNodeWithText("Archive chat").performClick()
            waitOne(archiveError)

            releaseDelete.countDown()
            waitFor {
                val list = currentList() ?: return@waitFor false
                list.projectList.pendingDeletes.isEmpty() &&
                    list.projectList.deleteFeedback.singleOrNull()?.projectId == CHAT_PROJECT
            }
            compose.onNode(archiveError).assertIsDisplayed()
            compose.onNode(projectError).assertDoesNotExist()
            personal.longPress()
            compose.onNodeWithText("Move chat").performClick()
            compose.onNode(hasText("Research") and hasAnyAncestor(isDialog())).performClick()
            waitFor {
                currentList()?.threads?.singleOrNull { it.id == CHAT_PERSONAL }?.projectId ==
                    CHAT_PROJECT
            }

            compose.mainClock.advanceTimeBy(FEEDBACK_TIMEOUT_MILLIS)
            compose.onNode(projectError).assertIsDisplayed()
        } finally {
            releaseDelete.countDown()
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
            if (deletionId.get() != null && !chatReadAvailable.get()) statusResponse(503)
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
        fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT"
            ) {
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
                statusResponse(204)
            } else null
        }
        startList()
        compose.onNodeWithText("Research").longPress()
        compose.onNodeWithText("Delete Project").performClick()
        compose.onNodeWithText("Delete Project?").assertIsDisplayed()
        compose.onNodeWithText("Delete Project").performClick()

        compose.onNodeWithText("Delete Project?").assertDoesNotExist()
        compose.onNodeWithText("Research").assertDoesNotExist()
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
        compose.onNodeWithText("Project chat").assertIsDisplayed()
        compose.onNodeWithText(deletionMessage).assertDoesNotExist()

        chatReadAvailable.set(true)
        refreshWorkspaceChats()
        waitFor {
            val state = currentList() ?: return@waitFor false
            val confirmed = state.confirmedThreads.singleOrNull { it.id == CHAT_IN_PROJECT }
            confirmed != null &&
                confirmed.projectId == null &&
                !state.projectList.isDeleting(CHAT_PROJECT)
        }
        compose.onNodeWithText("Project chat").assertIsDisplayed()
        compose.onNodeWithText(deletionMessage).assertDoesNotExist()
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
                if (id == CHAT_PERSONAL && rejectMoved.get()) statusResponse(503)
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
                    statusResponse(204)
                }
            }
        }
        startList()
        setResearchExpanded(true)
        val first = chatRow()
        val target = chatRow(neighbor)
        fun moveDown() {
            first.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.onNodeWithText("Move up").assertDoesNotExist()
            compose.onNodeWithText("Move down").performClick()
        }
        val failedMove = "Couldn’t complete “Move down”."
        moveDown()
        waitAnyText(failedMove)
        compose.onNodeWithText("Refresh chats").assertDoesNotExist()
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
        compose.onNodeWithText(failedMove).assertDoesNotExist()
        rejectMoved.set(false)
        first.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Move up").performClick()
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
        val deleteStarted = CountDownLatch(1)
        val releaseDelete = CountDownLatch(1)
        chatApp.fixture.commandResponse = { request ->
            if (
                request.method == "DELETE" &&
                    request.requestUrl?.encodedPath == "/api/projects/$CHAT_PROJECT"
            ) {
                deleteStarted.countDown()
                releaseDelete.await()
                statusResponse(409)
            } else null
        }
        startList()
        compose.onNodeWithText("Research").performClick()
        chatRow(CHAT_IN_PROJECT).performClick()
        waitFor { compose.onAllNodesWithText("Research").fetchSemanticsNodes().size == 2 }
        try {
            compose.onNode(hasText("Research") and inTag("chat_list")).longPress()
            compose.onNodeWithText("Delete Project").performClick()
            compose.onNodeWithText("Delete Project").performClick()
            waitFor { deleteStarted.count == 0L }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            compose.onNodeWithText("Research").assertDoesNotExist()
            assertNull(currentList()?.threads?.single { it.id == CHAT_IN_PROJECT }?.projectId)
        } finally {
            releaseDelete.countDown()
        }
        waitOne(hasText("Couldn’t delete the Project.") and inTag("chat_list_feedback"))
        waitFor { compose.onAllNodesWithText("Research").fetchSemanticsNodes().size == 2 }
        assertEquals(
            CHAT_PROJECT,
            currentList()?.threads?.single { it.id == CHAT_IN_PROJECT }?.projectId,
        )
    }
}
