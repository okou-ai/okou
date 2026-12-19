package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import ai.okou.android.releaseLatches
import ai.okou.android.releaseLatchesResult
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.model.MultipleFailureException
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal abstract class ConversationRouteTestFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    protected val owners = ViewModelStore()
    protected val fixture = ChatListApiFixture()
    protected var cache: ChatCacheStore? = null
    private val trackedJobs = mutableListOf<Job>()

    protected fun scrollEventId(sequence: Long) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

    protected fun scrollEventId(sequence: Int) = scrollEventId(sequence.toLong())

    protected fun createListModel(
        wallMillis: () -> Long = System::currentTimeMillis,
        realtime: RealtimeService? = null,
    ): ChatListModel = compose.runOnUiThread {
        val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
        cache = storage
        ViewModelProvider(
                owners,
                viewModelFactory {
                    initializer {
                        ChatListModel(
                            fixture.service,
                            storage,
                            fixture.identity,
                            { true },
                            {},
                            realtime = realtime,
                            wallMillis = wallMillis,
                        )
                    }
                },
            )[ChatListModel::class.java]
            .also {
                it.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add)
                it.refresh()
            }
    }

    protected fun createRunControlsModel(history: ConversationHistoryModel): RunControlsModel =
        compose.runOnUiThread {
            ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            RunControlsModel(
                                fixture.service,
                                RunControlOwners(),
                                fixture.identity,
                                history,
                                { true },
                                {},
                            )
                        }
                    },
                )[RunControlsModel::class.java]
                .also { it.viewModelScope.coroutineContext[Job]?.let(trackedJobs::add) }
        }

    protected fun openRoute(
        threadId: String = CHAT_PERSONAL,
        waitForIdle: Boolean = false,
        wallMillis: () -> Long = System::currentTimeMillis,
        realtime: RealtimeService? = null,
        timeoutMs: Long = 10_000,
        content: @Composable (ChatListModel, State<ChatListUiState>) -> Unit,
    ): ChatListModel {
        val model = createListModel(wallMillis = wallMillis, realtime = realtime)
        compose.setContent {
            val list = model.uiState.collectAsStateWithLifecycle()
            content(model, list)
        }
        awaitOpen(model, threadId, timeoutMs)
        if (waitForIdle) compose.waitForIdle()
        return model
    }

    protected fun awaitOpen(
        model: ChatListModel,
        threadId: String = CHAT_PERSONAL,
        timeoutMs: Long = 10_000,
    ) {
        compose.waitUntil(timeoutMs) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == threadId })
        }
        compose.waitUntil(timeoutMs) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
    }

    protected open fun beforeClose() = Unit

    protected open fun awaitCleared(): Boolean = trackedJobs.all(Job::isCompleted)

    @After
    fun close() {
        val failures = mutableListOf<Throwable>()
        val steps =
            listOf(
                { beforeClose() },
                { compose.runOnUiThread { owners.clear() } },
                {
                    if (!awaitCleared()) {
                        compose.waitUntil(10_000) {
                            shadowOf(Looper.getMainLooper()).idle()
                            awaitCleared()
                        }
                    }
                },
                {
                    val storage = cache
                    if (storage != null) runBlocking { storage.close() }
                },
                { fixture.close() },
            )
        for (step in steps) {
            try {
                step()
            } catch (error: Throwable) {
                failures += error
            }
        }
        MultipleFailureException.assertEmpty(failures)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
internal class ConversationFollowupRouteTest : ConversationRouteTestFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h500dp")
    fun completionAfterAFrameKeepsTheCurrentLongReplyInPlaceWhileReading() {
        val body =
            (1..30).joinToString("\n\n") { "Reading line $it" } +
                "\n\n| State |\n| --- |\n| Ready |"
        val events = completedTurn(1, "Prepare the release.", body)
        fixture.setHistoryEvents(CHAT_PERSONAL, events.dropLast(1))
        val model = openConversation()
        compose.waitUntilExactlyOneExists(hasText("Ready"), 10_000)
        val conversation = compose.onNodeWithTag("conversation")
        conversation.performScrollToIndex(2)
        val reading = compose.onNodeWithText("Reading line 24").assertIsDisplayed()
        conversation.performTouchInput {
            down(center)
            moveBy(Offset(x = 0f, y = 22.dp.toPx()))
        }
        val duringDrag =
            try {
                val bounds = reading.getUnclippedBoundsInRoot()
                fixture.setHistoryEvents(CHAT_PERSONAL, events)
                compose.runOnIdle { model.history.refresh() }
                compose.waitUntil(5_000) {
                    compose.runOnIdle {
                        model.history.uiState.value.transcript?.execution ==
                            HistoryExecution.Completed
                    }
                }
                assertEquals(bounds, reading.getUnclippedBoundsInRoot())
                bounds
            } finally {
                conversation.performTouchInput { cancel() }
            }
        assertEquals(duringDrag, reading.getUnclippedBoundsInRoot())
        conversation.performScrollToIndex(0)
        compose.onNodeWithTag("conversation_finish_mark").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun aDelayedFollowupStaysVisibleAtTheEndOfTheConversation() {
        val inputId = eventId(1)
        val prompt = "Review the checklist"
        val longReply =
            "The release is ready." + "\n\nPrepare each release checklist entry.".repeat(12)
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            completedTurn(1, "Prepare the release.", longReply),
        )
        val response = CountDownLatch(1)
        fixture.followup = {
            check(response.await(5, TimeUnit.SECONDS)) { "The finish row was not displayed" }
            jsonResponse(
                """{"userEventId":"$inputId","followup":{"prompt":"$prompt","kind":"talk"},"status":"available"}""",
            )
        }
        val conversation = compose.onNodeWithTag("conversation")
        releaseLatches(response) {
            val _ = openConversation {}
            val finishGroup = compose.onNodeWithTag("conversation_finish_row").assertIsDisplayed()
            val viewport = conversation.getUnclippedBoundsInRoot()
            assertEquals(20f, (viewport.bottom - finishGroup.getBoundsInRoot().bottom).value, 1f)
            compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
        }

        val action = hasText(prompt) and hasClickAction()
        compose.waitUntilExactlyOneExists(action, 5_000)
        val suggestion = compose.onNode(action).assertIsDisplayed()
        val viewport = conversation.getUnclippedBoundsInRoot()
        assertEquals(20f, (viewport.bottom - suggestion.getBoundsInRoot().bottom).value, 1f)
        val bounds = suggestion.getUnclippedBoundsInRoot()
        val finishRow = compose.onNodeWithTag("conversation_finish_row").getUnclippedBoundsInRoot()
        assertTrue(
            "Expected follow-up $bounds below the finish row $finishRow",
            bounds.top >= finishRow.bottom,
        )
        assertTrue(
            "Expected follow-up $bounds inside the conversation viewport $viewport",
            bounds.top >= viewport.top && bounds.bottom <= viewport.bottom,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun reentryLaysOutTheCachedFollowupBeforeTheReadVisitAttaches() {
        val prompt = "Review the checklist"
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            completedTurn(1, "Prepare the release.", "Prepare the checklist.\n\n".repeat(12)),
        )
        val requests = AtomicInteger()
        fixture.followup = {
            requests.incrementAndGet()
            jsonResponse(
                """{"userEventId":"${eventId(1)}","followup":{"prompt":"$prompt","kind":"talk"},"status":"available"}""",
            )
        }
        val showing = mutableStateOf(true)
        val visit = mutableStateOf<ConversationReadSession?>(null)
        val model = openConversation(readVisit = visit, showing = showing) {}
        fun attachVisit() = compose.runOnIdle {
            visit.value =
                checkNotNull(
                    model.history.beginVisit(CHAT_PERSONAL, model.history.uiState.value.generation),
                )
        }
        attachVisit()
        val action = hasText(prompt) and hasClickAction()
        compose.waitUntilExactlyOneExists(action, 5_000)
        compose.runOnIdle {
            model.history.endVisit(checkNotNull(visit.value))
            visit.value = null
            showing.value = false
        }
        compose.onNodeWithTag("conversation").assertDoesNotExist()

        compose.runOnIdle { showing.value = true }
        val finish = compose.onNodeWithTag("conversation_finish_row")
        compose.onNode(action).assertIsDisplayed()
        val firstLayout = finish.getUnclippedBoundsInRoot()
        attachVisit()

        assertEquals(firstLayout, finish.getUnclippedBoundsInRoot())
        assertEquals(1, requests.get())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp")
    fun aDelayedFollowupPreservesThePositionAboveTheEnd() {
        val earlierReply =
            "The release is ready." + "\n\nPrepare each release checklist entry.".repeat(32)
        val firstTurn = completedTurn(1, "Prepare the release.", earlierReply)
        val secondTurn =
            completedTurn(
                4,
                "Announce it.",
                "The announcement is drafted.",
                "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
            )
        fixture.setHistoryEvents(CHAT_PERSONAL, firstTurn)
        val requested = CopyOnWriteArrayList<String>()
        val secondResponse = CountDownLatch(1)
        fixture.followup = { request ->
            val key =
                Json.parseToJsonElement(request.body.clone().readUtf8())
                    .jsonObject
                    .getValue("userEventId")
                    .jsonPrimitive
                    .content
            requested += key
            val prompt =
                if (key == eventId(1)) "Draft the announcement"
                else {
                    check(secondResponse.await(5, TimeUnit.SECONDS)) {
                        "The older reading position was not established"
                    }
                    "Schedule the launch"
                }
            jsonResponse(
                """{"userEventId":"$key","followup":{"prompt":"$prompt","kind":"email"},"status":"available"}""",
            )
        }
        var inserted: String? = null
        val reply = compose.onNodeWithText("The announcement is drafted.")
        val conversation = compose.onNodeWithTag("conversation")
        val beforeSuggestion =
            releaseLatchesResult(secondResponse) {
                val model = openConversation { inserted = it }
                val first = hasText("Draft the announcement") and hasClickAction()
                compose.waitUntilExactlyOneExists(first, 5_000)
                conversation.performScrollToIndex(0)
                compose.onNode(first).assertIsDisplayed().performClick()
                compose.runOnIdle { assertEquals("Draft the announcement", inserted) }

                compose.runOnIdle {
                    fixture.setHistoryEvents(CHAT_PERSONAL, firstTurn + secondTurn)
                    model.history.refresh()
                }
                compose.waitUntilExactlyOneExists(hasText("The announcement is drafted."), 5_000)
                compose.waitUntil("the new key is requested", 5_000) { requested.size == 2 }
                compose.onNodeWithTag("conversation_finish_mark").assertExists()
                compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
                // The previous key's suggestion never stands in while the current key is pending.
                compose.onNodeWithText("Draft the announcement").assertDoesNotExist()
                conversation.performScrollToIndex(0)
                val atEnd = reply.getUnclippedBoundsInRoot()
                val density = compose.activity.resources.displayMetrics.density
                conversation.performSemanticsAction(SemanticsActions.ScrollBy) {
                    assertTrue(it(0f, 8f * density))
                }
                reply.getUnclippedBoundsInRoot().also {
                    assertEquals(8f, (it.bottom - atEnd.bottom).value, 1f)
                }
            }
        val second = hasText("Schedule the launch") and hasClickAction()
        compose.waitUntilExactlyOneExists(second, 5_000)
        compose.onNodeWithTag("conversation_finish_mark").assertExists()
        assertEquals(beforeSuggestion, reply.getUnclippedBoundsInRoot())
        conversation.performScrollToIndex(0)
        compose.onNode(second).assertIsDisplayed()
        assertEquals(listOf(eventId(1), eventId(4)), requested.toList())
    }

    private fun eventId(sequence: Int) = scrollEventId(sequence.toLong())

    private fun completedTurn(first: Int, input: String, reply: String, run: String = HISTORY_RUN) =
        listOf(
            historyEventWire(
                eventId(first),
                first.toLong(),
                type = "input.prompt",
                payload =
                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":${JsonPrimitive(input)}}]}}""",
                run = run,
            ),
            historyEventWire(
                eventId(first + 1),
                first + 1L,
                payload = """{"content":${JsonPrimitive(reply)}}""",
                run = run,
            ),
            historyEventWire(
                eventId(first + 2),
                first + 2L,
                type = "run.completed",
                payload = "null",
                run = run,
            ),
        )

    private fun openConversation(
        readVisit: State<ConversationReadSession?>? = null,
        showing: State<Boolean>? = null,
        onFollowup: ((String) -> Unit)? = null,
    ): ChatListModel = openRoute { model, list ->
        OkouTheme {
            if (showing?.value != false) {
                ConversationRoute(
                    model.history,
                    CHAT_PERSONAL,
                    list,
                    readVisit = readVisit,
                    onFollowup = onFollowup,
                )
            }
        }
    }
}
