package ai.okou.android

import ai.okou.android.ChatListApiFixture as ChatApi
import ai.okou.android.chat.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.lifecycle.viewModelScope
import java.util.concurrent.*
import java.util.concurrent.atomic.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.assertEquals
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

open class ChatListApplication : TestOkouApplication() {
    lateinit var fixture: ChatApi
    lateinit var cacheSnapshot: ChatCacheSnapshot
    val responseGate = CountDownLatch(1)

    override fun onCreate() {
        fixture = ChatApi()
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
        composerService = fixture.service.composer
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = ChatListApplication::class)
internal abstract class ChatListRootTestFixture : MainActivityFixture() {
    protected val motion = TestMotionDurationScale()
    override val composeEffectContext = motion
    private var chatJob: Job? = null
    private var historyJob: Job? = null
    internal val chatApp: ChatListApplication
        get() = compose.activity.application as ChatListApplication

    protected inline fun withGate(block: (LatchGate) -> Unit) =
        LatchGate().run { releaseLatches(release) { block(this) } }

    protected inline fun withGates(block: (LatchGate, LatchGate) -> Unit) {
        val first = LatchGate()
        val second = LatchGate()
        releaseLatches(first.release, second.release) { block(first, second) }
    }

    protected inline fun withGates(block: (LatchGate, LatchGate, LatchGate) -> Unit) {
        val first = LatchGate()
        val second = LatchGate()
        val third = LatchGate()
        releaseLatches(first.release, second.release, third.release) { block(first, second, third) }
    }

    protected fun sessionReady() = checkNotNull(compose.activity.sessionModel().uiState.value.ready)

    internal fun readySession() = compose.runOnIdle { sessionReady() }

    protected fun startList(): ChatListApplication = chatApp.also {
        it.responseGate.signalAndAwait { awaitListAndNames() }
    }

    protected fun startPersonalChat() = startList().also { openPersonalChat() }

    protected fun startChatFromRow() = startList().also { chatRow().performClick() }

    protected fun awaitInlineLink(label: String): SemanticsNodeInteraction {
        val link =
            keyDefined(SemanticsProperties.LinkTestMarker) and
                hasAnyAncestor(hasText(label, substring = true))
        return awaitMatch(link, useUnmergedTree = true)
    }

    @Before
    fun retainActualOwnerForTeardown() {
        desc("Chats").assertExists()
        compose.runOnIdle {
            val ready = sessionReady()
            chatJob = ready.chats.viewModelScope.coroutineContext[Job]
            historyJob = ready.history.viewModelScope.coroutineContext[Job]
        }
    }

    @After
    fun close() {
        val app = chatApp
        app.responseGate.countDown()
        runAllCleanups(
            { compose.activityRule.scenario.close() },
            { waitMainIdle { chatJob?.isCompleted != false && historyJob?.isCompleted != false } },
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

    internal fun currentList() = onIdle {
        compose.activity.sessionModel().uiState.value.ready?.chats?.uiState?.value
    }

    protected fun refreshWorkspaceChats(): Unit = onIdle { sessionReady().chats.refresh() }

    protected fun invalidatePersonalHistory(): Unit = onIdle {
        sessionReady().history.invalidate(CHAT_PERSONAL)
    }
}

internal fun keyDefined(key: SemanticsPropertyKey<*>) = SemanticsMatcher.keyIsDefined(key)

internal fun hasChatRow(id: String = CHAT_PERSONAL) = hasTestTag("chat_$id")

internal fun SemanticsNodeInteraction.secondaryClick(): SemanticsNodeInteraction =
    performMouseInput {
        click(button = MouseButton.Secondary)
    }

internal fun SemanticsNodeInteraction.longPress(): SemanticsNodeInteraction = performTouchInput {
    longClick()
}

internal fun ChatApi.installProjectMoveCommand(
    events: MutableList<Pair<Long, String>> = rowEventTail(),
): Unit =
    interceptCommandPath("/api/chat-threads/$CHAT_PERSONAL/project", "PUT") { request ->
        val body = request.jsonBody()
        assertEquals(CHAT_PROJECT, body.str("projectId"))
        events +=
            24L to
                chatEventWire(
                    body.str("eventId"),
                    24,
                    kind = "project_updated",
                    extra = ",\"projectId\":\"$CHAT_PROJECT\"",
                )
        """{"threadId":"$CHAT_PERSONAL","projectId":"$CHAT_PROJECT"}""".toJsonResponse()
    }

internal fun RecordedRequest.queryParam(name: String) = requestUrl?.queryParameter(name)

internal inline fun ChatListRootTestFixture.withManualClock(block: () -> Unit) =
    compose.runWithManualClock(block)

internal fun ChatListRootTestFixture.waitList(predicate: (ChatListUiState) -> Boolean) {
    waitFor { currentList()?.let(predicate) == true }
    compose.waitForIdle()
}

internal fun ChatListRootTestFixture.openPersonalChat() {
    text("Personal chat").performClick()
}

internal fun ChatListRootTestFixture.messageInput() =
    node(hasTestTag("message_input") and hasSetTextAction())

internal fun ChatListRootTestFixture.scrollListTo(matcher: SemanticsMatcher) {
    tag("chat_list").performScrollToNode(matcher)
}

internal fun ChatListRootTestFixture.chooseRowAction(label: String, id: String = CHAT_PERSONAL) {
    chatRow(id).longPress()
    // The menu scrolls where the window is shorter than it.
    text(label).scrollAndClick()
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
    text("Delete project").clickAndExpect { assertDisplayed("Delete project?") }
    text("Delete project").performClick()
}

internal fun ChatListRootTestFixture.awaitConfirmedTitle(title: String) = waitList { state ->
    state.confirmedThreads.any { it.id == CHAT_PERSONAL && it.title == title }
}

internal fun ChatListRootTestFixture.awaitHistoryPhase(phase: HistoryPhase) {
    val history = readySession().history
    waitIdle { history.uiState.value.phase == phase }
}

internal fun ChatListRootTestFixture.pressSystemBack(): Unit = compose.pressSystemBack()

internal fun ChatListRootTestFixture.openFilter(label: String) =
    clickThrough(desc("Filter"), text(label))

internal fun ChatListRootTestFixture.openChatAction(label: String) =
    clickThrough(desc("Chat actions"), text(label))

internal fun ChatListRootTestFixture.chooseConversationManagement(label: String) {
    openChatAction("Manage chat")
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

internal fun ChatListRootTestFixture.waitAnyText(text: String, substring: Boolean = false) =
    waitAny(hasText(text, substring = substring))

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
    """{"projects":[${projects.joinToString(",")}],"latestEventId":null,"latestSeqId":0}"""
        .toJsonResponse()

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

internal fun ChatApi.projectEventTail(): MutableList<Pair<Long, String>> {
    val events = CopyOnWriteArrayList<Pair<Long, String>>()
    projectEvents = { request ->
        val since = request.queryParam("sinceSeqId")?.toLong() ?: 0L
        val tail = events.filter { it.first > since }.joinToString(",") { it.second }
        """{"events":[$tail],"hasMore":false}""".toJsonResponse()
    }
    return events
}

internal fun ChatApi.setInitialEvents(events: String) {
    this.events = { request ->
        val rows = if (request.queryParam("sinceSeqId") == null) events else ""
        """{"events":[$rows],"hasMore":false}""".toJsonResponse()
    }
}

internal fun ChatApi.setInitialEvents(events: List<String>) =
    setInitialEvents(events.joinToString(","))

internal fun ChatApi.setEmptyCatchUp() {
    historyCatchUp = { emptyCatchUpResponse() }
}

internal fun ChatApi.interceptThreadHistory(
    threadId: String = CHAT_PERSONAL,
    handler: (RecordedRequest, (RecordedRequest) -> MockResponse) -> MockResponse,
) {
    val previous = historyRows
    historyRows = { request ->
        if (request.requestUrl?.pathSegments?.getOrNull(2) == threadId) handler(request, previous)
        else previous(request)
    }
}

internal fun ChatApi.installArchiveCommands(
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
