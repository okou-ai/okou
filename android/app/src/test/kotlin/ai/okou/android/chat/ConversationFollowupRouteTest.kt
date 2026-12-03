package ai.okou.android.chat

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.currentWindowSizeDp
import ai.okou.android.historyEventWire
import ai.okou.android.jsonResponse
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.time.Duration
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
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowSystemClock

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class ConversationFollowupRouteTest {
    private val motionScale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = motionScale.floatValue
        }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    @get:Rule val temporary = TemporaryFolder()
    private val owners = ViewModelStore()
    private val fixture = ChatListApiFixture()
    private var cache: ChatCacheStore? = null
    private var ownerJob: Job? = null
    private val inChat = mutableStateOf(true)
    private val feedbackMessage = mutableStateOf<String?>(null)
    private val placement = ConversationStopPlacement()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun aDelayedFollowupMovesTheLongTranscriptEndThroughIntermediateFrames() {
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
        val finish = compose.onNodeWithTag("conversation_finish_row")
        val input = compose.onNodeWithTag("test_composer")
        val action = hasText(prompt) and hasClickAction()
        val frames = mutableListOf<Float>()
        val initialBottom: Float
        val inputBounds: DpRect
        try {
            openConversation {}
            initialBottom = finish.assertIsDisplayed().getUnclippedBoundsInRoot().bottom.value
            inputBounds = input.getUnclippedBoundsInRoot()
            compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
            compose.mainClock.autoAdvance = false
            response.countDown()
            compose.waitUntil("the transcript end finishes moving", 5_000) {
                compose.mainClock.advanceTimeByFrame()
                assertEquals(inputBounds, input.getUnclippedBoundsInRoot())
                frames += finish.getUnclippedBoundsInRoot().bottom.value
                frames.size >= 6 &&
                    frames.last() < initialBottom &&
                    frames.takeLast(6).distinct().size == 1
            }
        } finally {
            response.countDown()
            compose.mainClock.autoAdvance = true
        }
        val chip = compose.onNode(action).assertIsDisplayed().getUnclippedBoundsInRoot()
        val finalBottom = finish.getUnclippedBoundsInRoot().bottom.value
        val distinct = (listOf(initialBottom) + frames + finalBottom).distinct()
        assertTrue("Expected an animated path to the end: $distinct", distinct.size >= 5)
        assertEquals(finalBottom, frames.last(), 0.5f)
        assertTrue(distinct.zipWithNext().all { (start, next) -> start - next < 16f })
        assertTrue(finalBottom.dp < chip.top)
        assertEquals(inputBounds.left, chip.left)
        val pane = compose.onNodeWithTag("followup_pane")
        val bounds = pane.getUnclippedBoundsInRoot()
        val pixels = pane.captureToImage().toPixelMap()
        with(compose.density) {
            val x = ((chip.left + chip.right) / 2 - bounds.left).roundToPx()
            val inputY = (inputBounds.top - bounds.top).roundToPx()
            val background = pixels[x, inputY - 1]
            val borderY =
                (inputY - 1 downTo (chip.top - bounds.top).roundToPx()).first {
                    pixels[x, it] != background
                }
            assertEquals(6f, (inputY - borderY - 1).toDp().value, 1f)
        }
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
            try {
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
            } finally {
                secondResponse.countDown()
            }
        val second = hasText("Schedule the launch") and hasClickAction()
        compose.waitUntilExactlyOneExists(second, 5_000)
        compose.onNodeWithTag("conversation_finish_mark").assertExists()
        assertEquals(beforeSuggestion, reply.getUnclippedBoundsInRoot())
        conversation.performScrollToIndex(0)
        compose.onNode(second).assertIsDisplayed()
        assertEquals(listOf(eventId(1), eventId(4)), requested.toList())
    }

    @Test
    fun aFadeReversesInPlaceAndALaterDragTakesOverTheReverseList() {
        val prompt = "Review the release"
        val reply = "The release is ready.\n\n" + "Prepare a checklist entry.\n\n".repeat(42)
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "Draft a release", reply))
        fixture.followup = { followupResponse(eventId(1), prompt) }
        openConversation {}
        compose.waitUntilExactlyOneExists(hasText(prompt) and hasClickAction(), 5_000)
        val conversation = compose.onNodeWithTag("conversation")
        val finish = compose.onNodeWithTag("conversation_finish_row")
        val open = finish.getUnclippedBoundsInRoot().bottom.value
        val unpadded = (conversation.getUnclippedBoundsInRoot().bottom - 16.dp).value
        compose.mainClock.autoAdvance = false
        try {
            // A slash popup temporarily takes precedence over the same eligible result.
            compose.runOnIdle { placement.reportWorkflowBounds(Rect.Zero) }
            compose.waitUntil("clearance starts shrinking", 5_000) {
                compose.mainClock.advanceTimeByFrame()
                finish.getUnclippedBoundsInRoot().bottom.value > open + 4f
            }
            val interrupt = finish.getUnclippedBoundsInRoot().bottom.value
            compose.runOnIdle { placement.reportWorkflowBounds(null) }
            compose.mainClock.advanceTimeByFrame()
            val firstFrame = finish.getUnclippedBoundsInRoot().bottom.value
            assertTrue(
                "Reversal snapped to an endpoint: $firstFrame",
                firstFrame > open && firstFrame < unpadded,
            )
            compose.waitUntil("clearance grows again", 5_000) {
                compose.mainClock.advanceTimeByFrame()
                finish.getUnclippedBoundsInRoot().bottom.value < interrupt
            }
            conversation.performTouchInput {
                down(center)
                moveBy(Offset(0f, 140.dp.toPx()))
            }
            compose.mainClock.advanceTimeBy(400)
            conversation.performTouchInput { up() }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithTag("conversation_jump").assertIsDisplayed()
        compose.onNodeWithTag("conversation_jump").performClick()
        assertEquals(open, finish.getUnclippedBoundsInRoot().bottom.value, 1f)
    }

    @Test
    @Config(qualifiers = "en-rUS-w350dp-h360dp")
    fun aLargeTextChipSkipsIntermediateSpacingWithReducedMotionAndLeavesRoomForFeedback() {
        motionScale.floatValue = 0f
        val response = CountDownLatch(1)
        val prompt = "Review the checklist and include each launch date. ".repeat(6)
        fixture.setHistoryEvents(
            CHAT_PERSONAL,
            completedTurn(1, "Draft a release", "The release is ready.\n\n".repeat(12)),
        )
        fixture.followup = {
            check(response.await(5, TimeUnit.SECONDS))
            followupResponse(eventId(1), prompt)
        }
        val finish = compose.onNodeWithTag("conversation_finish_row")
        val frames = mutableListOf<Float>()
        try {
            openConversation(fontScale = 2f) {}
            val before = finish.getUnclippedBoundsInRoot().bottom.value
            compose.mainClock.autoAdvance = false
            response.countDown()
            compose.waitUntil("the chip's measured space is applied", 5_000) {
                compose.mainClock.advanceTimeByFrame()
                frames += finish.getUnclippedBoundsInRoot().bottom.value
                frames.last() < before
            }
            compose.mainClock.advanceTimeBy(200)
            assertEquals(finish.getUnclippedBoundsInRoot().bottom.value, frames.last(), 0.5f)
        } finally {
            response.countDown()
            compose.mainClock.autoAdvance = true
        }
        val chip = compose.onNodeWithTag("conversation_followup")
        chip.assertIsDisplayed()
        val message = "Feedback over the chip"
        compose.runOnIdle { feedbackMessage.value = message }
        compose.waitUntilExactlyOneExists(hasText(message), 5_000)
        val snackbar = compose.onNodeWithTag("conversation_feedback").getUnclippedBoundsInRoot()
        assertTrue(snackbar.bottom <= chip.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun aSuccessfulSuggestionSurvivesReentryBeyondTenMinutesAndMissesCanRetry() {
        val requests = AtomicInteger()
        val prompt = "Review the release"
        fixture.setHistoryEvents(CHAT_PERSONAL, completedTurn(1, "Draft a release", "Drafted."))
        fixture.followup = {
            when (requests.incrementAndGet()) {
                1 ->
                    jsonResponse(
                        """{"userEventId":"${eventId(1)}","followup":null,"status":"unavailable"}""",
                    )
                2 ->
                    jsonResponse("""{"error":{"code":"UNAVAILABLE","message":"Try again"}}""")
                        .setResponseCode(503)
                else -> followupResponse(eventId(1), prompt)
            }
        }
        openConversation {}
        for (attempt in 1..2) {
            compose.waitUntil("follow-up HTTP request $attempt", 5_000) {
                compose.onAllNodes(hasTestTag("conversation")).fetchSemanticsNodes()
                requests.get() >= attempt
            }
            assertEquals(attempt, requests.get())
            compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
            leaveConversation()
            compose.runOnIdle { inChat.value = true }
        }
        val action = hasText(prompt) and hasClickAction()
        compose.waitUntilExactlyOneExists(action, 5_000)
        assertEquals(3, requests.get())
        leaveConversation()
        compose.runOnIdle {
            ShadowSystemClock.advanceBy(Duration.ofMinutes(11))
            inChat.value = true
        }
        compose.waitUntilExactlyOneExists(action, 5_000)
        assertEquals(3, requests.get())
    }

    private fun leaveConversation() {
        compose.runOnIdle { inChat.value = false }
        compose.waitUntilDoesNotExist(hasTestTag("conversation"), 5_000)
    }

    private fun followupResponse(key: String, prompt: String) =
        jsonResponse(
            """{"userEventId":"$key","followup":{"prompt":${JsonPrimitive(prompt)},"kind":"talk"},"status":"available"}""",
        )

    private fun eventId(sequence: Int) =
        "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"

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
        fontScale: Float = 1f,
        onFollowup: (String) -> Unit,
    ): ChatListModel {
        val model = compose.runOnIdle {
            val storage = ChatCacheStore(compose.activity.application, temporary.newFolder())
            cache = storage
            ViewModelProvider(
                    owners,
                    viewModelFactory {
                        initializer {
                            ChatListModel(fixture.service, storage, fixture.identity, { true }, {})
                        }
                    },
                )[ChatListModel::class.java]
                .also {
                    ownerJob = it.viewModelScope.coroutineContext[Job]
                    it.refresh()
                }
        }
        compose.setContent {
            val list by model.uiState.collectAsStateWithLifecycle()
            if (inChat.value) {
                OkouTheme {
                    val feedback = remember { SnackbarHostState() }
                    LaunchedEffect(feedbackMessage.value) {
                        feedbackMessage.value?.let {
                            feedback.showSnackbar(it, duration = SnackbarDuration.Indefinite)
                        }
                    }
                    CompositionLocalProvider(
                        LocalDensity provides Density(LocalDensity.current.density, fontScale),
                    ) {
                        Column(
                            Modifier.fillMaxSize()
                                .background(MaterialTheme.colorScheme.background)
                                .testTag("followup_pane"),
                        ) {
                            ConversationRoute(
                                model.history,
                                CHAT_PERSONAL,
                                list,
                                Modifier.weight(1f),
                                feedback = feedback,
                                stopPlacement = placement,
                                onFollowup = onFollowup,
                            )
                            Box(
                                Modifier.fillMaxWidth()
                                    .padding(
                                        horizontal = composerHorizontalInset(currentWindowSizeDp()),
                                    )
                                    .padding(top = ChatComposerTopInset),
                            ) {
                                Box(
                                    Modifier.fillMaxWidth().height(56.dp).testTag("test_composer"),
                                )
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.uiState.value.listPhase == ChatReadPhase.Ready }
        }
        compose.runOnIdle {
            model.history.open(model.uiState.value.threads.single { it.id == CHAT_PERSONAL })
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.history.uiState.value.phase == HistoryPhase.Ready }
        }
        return model
    }

    @After
    fun close() {
        try {
            compose.runOnIdle { owners.clear() }
            compose.waitUntil(10_000) { compose.runOnIdle { ownerJob?.isCompleted != false } }
        } finally {
            try {
                runBlocking { cache?.close() }
            } finally {
                fixture.close()
            }
        }
    }
}
