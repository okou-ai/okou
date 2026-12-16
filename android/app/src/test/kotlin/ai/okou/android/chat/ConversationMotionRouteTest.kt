package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.historyEventWire
import android.graphics.drawable.AnimatedVectorDrawable
import android.os.Looper
import android.view.ViewGroup
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToIndex
import androidx.core.view.descendants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConversationMotionRouteTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor
                get() = scale.floatValue
        }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    @get:Rule val temporary = TemporaryFolder()

    private val service = HistoryService()
    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
    private val controlsStore = ViewModelStore()
    private val heldControls = mutableStateOf<ConversationRunControls?>(null)
    private var latestControls: ConversationRunControls? = null
    private lateinit var model: ConversationHistoryModel
    private lateinit var cache: ChatCacheStore
    private lateinit var lease: ChatCacheStore.Lease

    @Test
    fun shortTranscriptLiftsOnlyLiveRowsAndUpdatesDirectlyAtZeroScale() {
        open(initialRows = 1)
        val first = row(1).getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        try {
            // History can advance before the displayed projection.
            compose.runOnIdle { heldControls.value = checkNotNull(latestControls) }
            publish(2)
            compose.mainClock.advanceTimeByFrame()
            row(2).assertDoesNotExist()
            compose.runOnIdle { heldControls.value = null }
            val entering = appear(2)
            val before = entering.getUnclippedBoundsInRoot().top
            compose.mainClock.advanceTimeBy(224)
            val after = entering.getUnclippedBoundsInRoot().top
            assertTrue("Expected the live reply to lift from $before to $after", before > after)
            assertEquals(first, row(1).getUnclippedBoundsInRoot())

            publish(3, realtime = false)
            val catchup = appear(3)
            val caughtUp = catchup.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(224)
            assertEquals(caughtUp, catchup.getUnclippedBoundsInRoot())

            compose.runOnIdle { scale.floatValue = 0f }
            compose.mainClock.advanceTimeByFrame()
            publish(4)
            val reduced = appear(4)
            val immediate = reduced.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(224)
            assertEquals(immediate, reduced.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun followingRowsGlideButAnOlderReadingPositionKeepsItsOffset() {
        open(initialRows = 10)
        val newest = row(10)
        val previousTop = newest.getUnclippedBoundsInRoot().top
        compose.mainClock.autoAdvance = false
        try {
            publish(11)
            appear(11)
            val enteringTop = newest.getUnclippedBoundsInRoot().top
            compose.mainClock.advanceTimeBy(224)
            val settledTop = newest.getUnclippedBoundsInRoot().top
            assertTrue(
                "Expected $enteringTop to glide from $previousTop toward $settledTop",
                enteringTop > settledTop,
            )
        } finally {
            compose.mainClock.autoAdvance = true
        }

        compose.onNodeWithTag("conversation").performScrollToIndex(4)
        val anchor = row(8).assertIsDisplayed()
        val oldPosition = anchor.getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        try {
            publish(12)
            val jump =
                hasTestTag("conversation_jump") and
                    hasContentDescription(
                        compose.activity.getString(R.string.conversation_new_reply),
                    )
            compose.mainClock.advanceTimeUntil(500) {
                compose.onAllNodes(jump).fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(oldPosition, anchor.getUnclippedBoundsInRoot())
            compose.mainClock.advanceTimeBy(224)
            assertEquals(oldPosition, anchor.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun workingHeaderStaysWithItsDisplayedPromptUntilTheTerminalReplyIsPresented() {
        open(initialRows = 1, running = true)
        val working =
            compose.onNodeWithText(compose.activity.getString(R.string.conversation_processing))
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        working.assertIsDisplayed()
        val bounds = avatar.assertIsDisplayed().getUnclippedBoundsInRoot()
        val animation = playingAvatar()
        compose.runOnIdle { heldControls.value = checkNotNull(latestControls) }
        publish(2)
        row(2).assertDoesNotExist()
        working.assertIsDisplayed()
        assertEquals(bounds, avatar.assertIsDisplayed().getUnclippedBoundsInRoot())

        compose.runOnIdle { heldControls.value = null }
        compose.waitUntilExactlyOneExists(hasTestTag("message_${eventId(2)}"), 5_000)
        working.assertDoesNotExist()
        assertEquals(bounds, avatar.assertIsDisplayed().getUnclippedBoundsInRoot())
        assertTrue(animatedAvatars().isEmpty())
        assertFalse(shadowOf(animation).isStartInitiated)
    }

    private fun animatedAvatars() = compose.runOnIdle {
        (compose.activity.window.decorView as ViewGroup)
            .descendants
            .filterIsInstance<ImageView>()
            .map { it.drawable }
            .filterIsInstance<AnimatedVectorDrawable>()
            .toList()
    }

    // The ImageView can stay mounted while playback is stopped.
    private fun playingAvatar() =
        animatedAvatars().single().also { assertTrue(shadowOf(it).isStartInitiated) }

    @Test
    fun activeAvatarResumesWithTheActivityAndStopsWhenMotionIsDisabled() {
        open(initialRows = 1, running = true)
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        val bounds = avatar.assertIsDisplayed().getUnclippedBoundsInRoot()
        val animation = playingAvatar()
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.CREATED)
        try {
            compose.mainClock.advanceTimeByFrame()
            assertFalse(shadowOf(animation).isStartInitiated)
        } finally {
            scenario.moveToState(Lifecycle.State.RESUMED)
        }
        val resumed = playingAvatar()
        compose.runOnIdle { scale.floatValue = 0f }
        assertEquals(bounds, avatar.assertIsDisplayed().getUnclippedBoundsInRoot())
        assertTrue(animatedAvatars().isEmpty())
        assertFalse(shadowOf(resumed).isStartInitiated)
    }

    @Test
    fun growingFirstReplyKeepsItsTopAndPlacesTheStatusOnTheSameFrame() {
        open(initialRows = 1, running = true)
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        val before = avatar.assertIsDisplayed().getUnclippedBoundsInRoot()
        val animation = playingAvatar()
        val footer =
            compose.onNodeWithText(compose.activity.getString(R.string.conversation_replying))
        val opening = "Opening paragraph"
        compose.mainClock.autoAdvance = false
        try {
            streamChunk(0, opening)
            assertEquals(before, avatar.assertIsDisplayed().getUnclippedBoundsInRoot())
            assertSame(animation, playingAvatar())
            val body = compose.onNodeWithText(opening)
            val enteringTop = body.getUnclippedBoundsInRoot().top
            val firstStatus = footer.getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(224)
            assertTrue(enteringTop > body.getUnclippedBoundsInRoot().top)
            assertEquals(firstStatus, footer.getUnclippedBoundsInRoot())
            assertSame(animation, playingAvatar())

            val reply = row(2)
            val steadyTop = reply.getUnclippedBoundsInRoot().top
            for (index in 1L..2L) {
                val oldStatusTop = footer.getUnclippedBoundsInRoot().top
                val paragraph = "Next paragraph $index"
                streamChunk(index, "\n\n$paragraph", visibleText = paragraph)
                assertEquals(steadyTop, reply.getUnclippedBoundsInRoot().top)
                val grownStatus = footer.getUnclippedBoundsInRoot()
                assertTrue(grownStatus.top > oldStatusTop)
                compose.mainClock.advanceTimeByFrame()
                assertEquals(steadyTop, reply.getUnclippedBoundsInRoot().top)
                assertEquals(grownStatus, footer.getUnclippedBoundsInRoot())
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun replyAvatarStopsOutsideTheViewportAndRestartsOnReturn() {
        open(initialRows = 1, running = true)
        streamChunk(0, "Opening paragraph")
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        avatar.assertIsDisplayed()
        val animation = playingAvatar()

        // Keep the reply itself on screen while its header leaves the viewport.
        val paragraphs = (1..12).joinToString("") { "\n\nParagraph $it" }
        streamChunk(1, paragraphs, visibleText = "Paragraph 12")
        compose.onNodeWithText("Paragraph 12").assertIsDisplayed()
        avatar.assertExists().assertIsNotDisplayed()
        assertSame(animation, animatedAvatars().single())
        assertFalse(shadowOf(animation).isStartInitiated)

        // The reversed list starts with the end spacer, activity, reply and prompt.
        compose.onNodeWithTag("conversation").performScrollToIndex(3)
        row(1).assertIsDisplayed()
        avatar.assertIsDisplayed()
        assertSame(animation, playingAvatar())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun streamGrowthFollowsTheEndAndPreservesAnOlderReadingPosition() {
        open(initialRows = 10, running = true)
        val footer =
            compose.onNodeWithText(compose.activity.getString(R.string.conversation_replying))
        compose.mainClock.autoAdvance = false
        try {
            streamChunk(0, "Opening paragraph")
            compose.mainClock.advanceTimeBy(224)
            val atEnd = footer.getUnclippedBoundsInRoot()
            streamChunk(1, "\n\nMore output", visibleText = "More output")
            compose.onNodeWithText("More output").assertIsDisplayed()
            assertEquals(atEnd, footer.getUnclippedBoundsInRoot())
        } finally {
            compose.mainClock.autoAdvance = true
        }

        compose.onNodeWithTag("conversation").performScrollToIndex(6)
        val anchor = row(7).assertIsDisplayed()
        val oldPosition = anchor.getUnclippedBoundsInRoot()
        streamChunk(2, "\n\nOutput below the viewport", visibleText = null)
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                latestControls
                    ?.output
                    ?.messages
                    ?.singleOrNull()
                    ?.blocks
                    ?.singleOrNull()
                    ?.text
                    ?.endsWith("Output below the viewport") == true
            }
        }
        assertEquals(oldPosition, anchor.getUnclippedBoundsInRoot())
    }

    private fun streamChunk(index: Long, text: String, visibleText: String? = text) {
        compose.runOnIdle {
            val output = model.output
            output.receive(
                checkNotNull(output.target.value),
                RunOutputSignal.Delta(
                    SessionOutputDelta(
                        CHAT_PERSONAL,
                        HISTORY_RUN,
                        eventId(service.promptSequence + 1),
                        "stream-event",
                        CHAT_DATE,
                        index,
                        text,
                    ),
                ),
            )
        }
        if (visibleText != null) {
            compose.waitUntil(5_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodes(hasText(visibleText)).fetchSemanticsNodes().isNotEmpty()
            }
        }
    }

    private fun open(initialRows: Int, running: Boolean = false) {
        service.count = initialRows
        if (running) service.promptSequence = initialRows
        cache = ChatCacheStore(compose.activity.application, temporary.newFolder())
        val identity = WorkspaceIdentity("https://fixture.example", "user", "session", "workspace")
        lease = cache.open(identity) { true }
        model = compose.runOnUiThread {
            ConversationHistoryModel(service, lease, scope, { true }, {}, {}).also {
                it.open(
                    ConfirmedChat(
                        id = CHAT_PERSONAL,
                        title = "Conversation",
                        sortAt = CHAT_DATE,
                        createdAt = CHAT_DATE,
                        updatedAt = CHAT_DATE,
                        pinnedAt = null,
                        archived = false,
                        renamedAt = null,
                    ),
                )
            }
        }
        val controlsModel = compose.runOnUiThread {
            ViewModelProvider(
                controlsStore,
                viewModelFactory {
                    initializer {
                        RunControlsModel(service, RunControlOwners(), identity, model, { true }, {})
                    }
                },
            )[RunControlsModel::class.java]
        }
        compose.setContent {
            val controls =
                conversationRunControls(controlsModel, model, CHAT_PERSONAL, composer = null)
            SideEffect { latestControls = controls }
            OkouTheme {
                ConversationRoute(
                    model,
                    CHAT_PERSONAL,
                    remember { mutableStateOf(ChatListUiState()) },
                    controls = heldControls.value ?: controls,
                )
            }
        }
        compose.waitUntilExactlyOneExists(hasTestTag("message_${eventId(initialRows)}"), 5_000)
        row(initialRows).assertIsDisplayed()
        compose.waitUntil(5_000) {
            compose.runOnIdle {
                model.uiState.value.phase == HistoryPhase.Ready &&
                    model.readSessionFor(CHAT_PERSONAL) != null
            }
        }
    }

    private fun publish(count: Int, realtime: Boolean = true) {
        compose.runOnIdle {
            service.count = count
            if (realtime) model.invalidateLive(CHAT_PERSONAL) else model.invalidate()
        }
        compose.waitUntil(5_000) {
            compose.runOnIdle { model.uiState.value.confirmation?.cursor?.seqId == count.toLong() }
        }
    }

    private fun appear(sequence: Int) =
        row(sequence).also {
            compose.mainClock.advanceTimeUntil(500) {
                compose
                    .onAllNodes(hasTestTag("message_${eventId(sequence)}"))
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
        }

    private fun row(sequence: Int) = compose.onNodeWithTag("message_${eventId(sequence)}")

    @After
    fun close() {
        try {
            compose.runOnIdle {
                controlsStore.clear()
                if (::model.isInitialized) model.close()
                ownerJob.cancel()
                if (::lease.isInitialized) lease.close()
            }
            compose.waitUntil("conversation history owner to finish", 5_000) {
                // Cancelled cache work can resume on Android main after Compose's idle pass.
                shadowOf(Looper.getMainLooper()).idle()
                ownerJob.isCompleted
            }
        } finally {
            if (::cache.isInitialized) runBlocking { cache.close() }
        }
    }

    private class HistoryService : RunControlService {
        @Volatile var count = 0
        var promptSequence = 0

        override suspend fun sendControl(request: SendRequest): AcceptedInput =
            error("No control write expected")

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            val rows =
                ((cursor.seqId.toInt() + 1)..count).map { sequence ->
                    val prompt = sequence == promptSequence
                    val completed = promptSequence > 0 && sequence == promptSequence + 1
                    HistoryEvent.decode(
                        historyEventWire(
                            id = eventId(sequence),
                            seq = sequence.toLong(),
                            thread = threadId,
                            type =
                                when {
                                    prompt -> "input.prompt"
                                    completed -> "run.completed"
                                    else -> "output.message"
                                },
                            payload =
                                if (prompt)
                                    """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input"}]}}"""
                                else """{"content":"Reply number $sequence"}""",
                            run = HISTORY_RUN.takeIf { prompt || completed },
                        ),
                    )
                }
            val last = rows.lastOrNull()
            return HistoryPage(rows, last?.let { HistoryCursor(it.id, it.seqId) } ?: cursor, false)
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            ReadState(CHAT_DATE)
    }

    companion object {
        private fun eventId(sequence: Int) =
            "aaaaaaaa-aaaa-4aaa-8aaa-${sequence.toString().padStart(12, '0')}"
    }
}
