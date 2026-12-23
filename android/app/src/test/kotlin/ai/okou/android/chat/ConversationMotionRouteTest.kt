package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.designsystem.foundations.OkouMotion
import android.graphics.drawable.AnimatedVectorDrawable
import android.os.Looper
import android.view.ViewGroup
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.DpRect
import androidx.core.view.descendants
import androidx.lifecycle.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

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
        open(1)
        val first = row(1).bounds()
        compose.runWithManualClock {
            // History can advance before the displayed projection.
            holdControls(true)
            publish(2)
            compose.mainClock.advanceTimeByFrame()
            row(2).assertDoesNotExist()
            holdControls(false)
            val entering = appear(2)
            val before = entering.bounds().top
            compose.mainClock.advanceTimeBy(224)
            val after = entering.bounds().top
            assertTrue("Expected the live reply to lift from $before to $after", before > after)
            assertEquals(first, row(1).bounds())

            assertAppearsFixed(3, realtime = false)
            compose.runOnIdle { scale.floatValue = 0f }
            compose.mainClock.advanceTimeByFrame()
            assertAppearsFixed(4)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun followingRowsGlideButAnOlderReadingPositionKeepsItsOffset() {
        open(10)
        val newest = row(10)
        val previousTop = newest.bounds().top
        compose.runWithManualClock {
            publish(11)
            appear(11)
            val enteringTop = newest.bounds().top
            compose.mainClock.advanceTimeBy(224)
            val settledTop = newest.bounds().top
            assertTrue(
                "Expected $enteringTop to glide from $previousTop toward $settledTop",
                enteringTop > settledTop,
            )
        }

        scrollTo(4)
        val anchor = row(8).assertIsDisplayed()
        val oldPosition = anchor.bounds()
        compose.runWithManualClock {
            publish(12)
            awaitNode(
                hasTestTag("conversation_jump") and
                    hasContentDescription(
                        compose.activity.getString(R.string.conversation_new_reply),
                    ),
            )
            assertEquals(oldPosition, anchor.bounds())
            compose.mainClock.advanceTimeBy(224)
            assertEquals(oldPosition, anchor.bounds())
        }
    }

    @Test
    fun workingHeaderStaysWithItsDisplayedPromptUntilTheTerminalReplyIsPresented() {
        open(1, running = true)
        val working = text(R.string.conversation_processing).assertIsDisplayed()
        val (bounds, animation) = activeAvatar()
        holdControls(true)
        publish(2)
        row(2).assertDoesNotExist()
        working.assertIsDisplayed()
        assertEquals(bounds, avatar().assertIsDisplayed().bounds())

        holdControls(false)
        compose.waitUntilExactlyOneExists(hasTestTag("message_${eventId(2)}"), 5_000)
        working.assertDoesNotExist()
        // The newest avatar keeps moving after its run ends, without a restart.
        assertEquals(bounds, avatar().assertIsDisplayed().bounds())
        assertSame(animation, playingAvatar())
    }

    @Test
    fun activeAvatarResumesWithTheActivityAndStopsWhenMotionIsDisabled() {
        open(1, running = true)
        val (bounds, animation) = activeAvatar()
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
        assertAvatarStopped(bounds, resumed)
    }

    @Test
    fun growingFirstReplyKeepsItsTopAndPlacesTheStatusOnTheSameFrame() {
        open(1, running = true)
        val (before, animation) = activeAvatar()
        val footer = text(R.string.conversation_processing)
        val opening = "Opening paragraph"
        compose.runWithManualClock {
            streamChunk(0, opening)
            assertEquals(before, avatar().assertIsDisplayed().bounds())
            assertSame(animation, playingAvatar())
            val body = compose.onNodeWithText(opening)
            val enteringTop = body.bounds().top
            val firstStatus = footer.bounds()
            compose.mainClock.advanceTimeBy(224)
            assertTrue(enteringTop > body.bounds().top)
            assertEquals(firstStatus, footer.bounds())
            assertSame(animation, playingAvatar())

            val reply = row(2)
            val steadyTop = reply.bounds().top
            for (index in 1L..2L) {
                val oldStatusTop = footer.bounds().top
                val paragraph = "Next paragraph $index"
                streamChunk(index, "\n\n$paragraph", visibleText = paragraph)
                assertEquals("chunk $index top", steadyTop, reply.bounds().top)
                val grownStatus = footer.bounds()
                assertTrue("chunk $index status grew", grownStatus.top > oldStatusTop)
                compose.mainClock.advanceTimeByFrame()
                assertEquals("chunk $index frame top", steadyTop, reply.bounds().top)
                assertEquals("chunk $index frame status", grownStatus, footer.bounds())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun replyAvatarStopsOutsideTheViewportAndRestartsOnReturn() {
        open(1, running = true)
        streamChunk(0, "Opening paragraph")
        val animation = activeAvatar().second

        // Keep the reply itself on screen while its header leaves the viewport.
        streamChunk(
            1,
            (1..12).joinToString("") { "\n\nParagraph $it" },
            visibleText = "Paragraph 12",
        )
        compose.onNodeWithText("Paragraph 12").assertIsDisplayed()
        avatar().assertExists().assertIsNotDisplayed()
        assertSame(animation, animatedAvatars().single())
        assertFalse(shadowOf(animation).isStartInitiated)

        // The reversed list starts with the end spacer, activity, reply and prompt.
        scrollTo(3)
        row(1).assertIsDisplayed()
        avatar().assertIsDisplayed()
        assertSame(animation, playingAvatar())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun streamGrowthFollowsTheEndAndPreservesAnOlderReadingPosition() {
        open(10, running = true)
        val footer = text(R.string.conversation_processing)
        compose.runWithManualClock {
            streamChunk(0, "Opening paragraph")
            compose.mainClock.advanceTimeBy(224)
            val atEnd = footer.bounds()
            streamChunk(1, "\n\nMore output", visibleText = "More output")
            compose.onNodeWithText("More output").assertIsDisplayed()
            assertEquals(atEnd, footer.bounds())
        }

        scrollTo(6)
        val anchor = row(7).assertIsDisplayed()
        val oldPosition = anchor.bounds()
        streamChunk(2, "\n\nOutput below the viewport", visibleText = null)
        waitIdle {
            val block = latestControls?.output?.messages?.singleOrNull()?.blocks?.singleOrNull()
            block?.text?.endsWith("Output below the viewport") == true
        }
        assertEquals(oldPosition, anchor.bounds())
    }

    private fun avatar() = compose.onNodeWithTag("conversation_reply_avatar")

    private fun text(@StringRes id: Int) = compose.onNodeWithText(compose.activity.getString(id))

    private fun holdControls(hold: Boolean) = compose.runOnIdle {
        heldControls.value = if (hold) checkNotNull(latestControls) else null
    }

    private fun scrollTo(index: Int) {
        val _ = compose.onNodeWithTag("conversation").performScrollToIndex(index)
    }

    private fun awaitNode(matcher: SemanticsMatcher) =
        compose.mainClock.advanceTimeUntil(500) {
            compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        }

    private fun waitIdle(pred: () -> Boolean) = compose.waitUntil(5_000) { compose.runOnIdle(pred) }

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun assertAppearsFixed(sequence: Int, realtime: Boolean = true) {
        publish(sequence, realtime = realtime)
        val node = appear(sequence)
        val initial = node.bounds()
        compose.mainClock.advanceTimeBy(224)
        assertEquals(initial, node.bounds())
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

    private fun activeAvatar() = avatar().assertIsDisplayed().bounds() to playingAvatar()

    private fun assertAvatarStopped(bounds: DpRect, animation: AnimatedVectorDrawable) {
        assertEquals(bounds, avatar().assertIsDisplayed().bounds())
        assertTrue(animatedAvatars().isEmpty())
        assertFalse(shadowOf(animation).isStartInitiated)
    }

    private fun streamChunk(index: Long, text: String, visibleText: String? = text) {
        compose.runOnIdle {
            val delta =
                SessionOutputDelta(
                    CHAT_PERSONAL,
                    HISTORY_RUN,
                    eventId(service.promptSequence + 1),
                    "stream-event",
                    CHAT_DATE,
                    index,
                    text,
                )
            model.output.receive(
                checkNotNull(model.output.target.value),
                RunOutputSignal.Delta(delta),
            )
        }
        shadowOf(Looper.getMainLooper())
            .idleFor(OkouMotion.streamFlushMillis.toLong(), TimeUnit.MILLISECONDS)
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
        val chat =
            ConfirmedChat(
                id = CHAT_PERSONAL,
                title = "Conversation",
                sortAt = CHAT_DATE,
                createdAt = CHAT_DATE,
                updatedAt = CHAT_DATE,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
            )
        model = compose.runOnUiThread {
            ConversationHistoryModel(service, lease, scope, { true }, {}, {}).also { it.open(chat) }
        }
        val controlsModel = compose.runOnUiThread {
            RunControlsModel(service, RunControlOwners(), identity, model, { true }, {}).also {
                controlsStore.put("controls", it)
            }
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
        waitIdle {
            model.uiState.value.phase == HistoryPhase.Ready &&
                model.readSessionFor(CHAT_PERSONAL) != null
        }
    }

    private fun publish(count: Int, realtime: Boolean = true) {
        compose.runOnIdle {
            service.count = count
            if (realtime) model.invalidateLive(CHAT_PERSONAL) else model.invalidate()
        }
        waitIdle { model.uiState.value.confirmation?.cursor?.seqId == count.toLong() }
    }

    private fun appear(sequence: Int): SemanticsNodeInteraction {
        awaitNode(hasTestTag("message_${eventId(sequence)}"))
        return row(sequence)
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
                ((cursor.seqId.toInt() + 1)..count).map { seq ->
                    val prompt = seq == promptSequence
                    val completed = promptSequence > 0 && seq == promptSequence + 1
                    val type =
                        when {
                            prompt -> "input.prompt"
                            completed -> "run.completed"
                            else -> "output.message"
                        }
                    val payload =
                        if (prompt)
                            """{"userMessage":{"version":1,"parts":[{"type":"text","text":"Input"}]}}"""
                        else """{"content":"Reply number $seq"}"""
                    val run = HISTORY_RUN.takeIf { prompt || completed }
                    HistoryEvent.decode(
                        historyEventWire(eventId(seq), seq.toLong(), threadId, type, payload, run),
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
