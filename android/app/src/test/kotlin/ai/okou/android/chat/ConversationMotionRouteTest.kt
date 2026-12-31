package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.artifacts.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.feature.conversation.R as ConversationR
import android.content.Intent
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.*
import java.util.TimeZone
import java.util.concurrent.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationMotionRouteTest : ComposeRuleFixture {
    private val scale = mutableFloatStateOf(1f)

    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(TestMotionDurationScale(scale)),
        )
    @get:Rule val temporary = TemporaryFolder()

    private val service = HistoryService()
    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
    private val controlsStore = ViewModelStore()
    private val heldControls = mutableStateOf<ConversationRunControls?>(null)
    private var visible by mutableStateOf(true)
    private var chatFormsEnabled by mutableStateOf(false)
    private var latestControls: ConversationRunControls? = null
    private lateinit var model: ConversationHistoryModel
    private lateinit var cache: ChatCacheStore
    private lateinit var lease: ChatCacheStore.Lease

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
            advance(224)
            val settledTop = newest.bounds().top
            val diagnostic = "Expected $enteringTop to glide from $previousTop toward $settledTop"
            assertTrue(diagnostic, enteringTop > settledTop)
        }

        scrollTo(4)
        val anchor = row(8).assertIsDisplayed()
        val oldPosition = anchor.bounds()
        compose.runWithManualClock {
            publish(12)
            val matcher =
                hasTestTag("conversation_jump") and
                    hasContentDescription(
                        compose.activity.getString(ConversationR.string.conversation_new_reply),
                    )
            awaitNode(matcher)
            assertEquals(oldPosition, anchor.bounds())
            advanceAndExpect(224) { assertEquals(oldPosition, anchor.bounds()) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun farJumpUsesTheNewDayDividerEvenWhenTheLastReplyWasOffscreen() {
        val previousZone = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            // Only the last reply falls on the next calendar day in Los Angeles.
            service.createdAt = { if (it == 18) "2020-02-02T18:00:00Z" else "2020-02-02T04:00:00Z" }
            open(18)
            tag("conversation_day").assertDoesNotExist()
            scrollTo(10)
            onIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                compose.activity.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }

            val first = jumpStart()
            assertTrue(first > 0f)
            row(18).assertIsDisplayed()
            tag("conversation_day").assertIsDisplayed()
            // The second jump has already measured the divider. Both should start in the same
            // place.
            scrollTo(10)
            assertEquals(jumpStart(), first, 0.01f)
            row(18).assertIsDisplayed()
        } finally {
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h480dp")
    fun farJumpRemeasuresWorkThatLeftTheScreenWhileExpanding() {
        service.groupedReplies = 17..18
        open(18)
        val collapsed = row(18).bounds().height
        val expanding = compose.runWithManualClockResult {
            tag("conversation_reply_summary").performClick()
            advance(96)
            val height = row(18).bounds().height
            scrollTo(10)
            height
        }
        row(18).assertDoesNotExist()
        val first = jumpStart()
        row(17).assertIsDisplayed()
        val expanded = row(18).bounds().height
        assertTrue(
            "Reply heights: $collapsed, $expanding, $expanded",
            collapsed < expanding && expanding < expanded,
        )

        // The next jump has already measured the fully expanded reply.
        scrollTo(10)
        assertEquals(jumpStart(), first, 0.01f)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun farJumpRemeasuresAnOffscreenRecapWhenConnectorNamesWrap() {
        val recap = recapEvent(31, run = null)
        service.event = recap
        var names by mutableStateOf(emptyMap<String, String>())
        open(32, connectorNames = WorkflowRecapConnectorNames { names })
        val card = tag("message_${recap.id}")
        val original = card.bounds().height
        scrollTo(20)
        card.assertDoesNotExist()
        onIdle { names = mapOf("github" to "GitHub Enterprise Cloud for large organizations") }

        val first = jumpStart()
        assertTrue(card.bounds().height > original)
        checkMeasuredReturn(first)
    }

    @Test
    fun farJumpRemeasuresRecoveryDetailsLoadedOffscreen() {
        service.event =
            HistoryEvent.decode(failedEventWire("usage_limit", seq = 32, id = eventId(32)))
        var ready by mutableStateOf(false)
        open(32) { failure ->
            ConversationFailureCard(failure) {
                if (ready) ConversationActionNote("Usage resets tomorrow")
            }
        }
        val original = row(32).bounds().height
        scrollTo(20)
        row(32).assertDoesNotExist()
        onIdle { ready = true }

        val first = jumpStart()
        assertTrue(row(32).bounds().height > original)
        checkMeasuredReturn(first)
    }

    @Test
    fun farJumpRemeasuresCodeThatBecameAnOptionsCardOffscreen() {
        service.event =
            HistoryEvent.decode(replyEventWire(eventId(32), 32, PlanOptionsFence, run = null))
        open(32)
        val unavailableCard = tag("conversation_unavailable_action_card")
        unavailableCard.assertDoesNotExist()
        val original = row(32).bounds().height
        scrollTo(20)
        row(32).assertDoesNotExist()
        onIdle { chatFormsEnabled = true }

        val first = jumpStart()
        unavailableCard.assertIsDisplayed()
        assertNotEquals(original, row(32).bounds().height)
        checkMeasuredReturn(first)
    }

    @Test
    fun farJumpRemeasuresMathWhenTheDrawingEntersOrLeavesTheCacheOffscreen() {
        var drawing: MathRenderOutput? = null
        val renderer =
            object : ConversationMathRenderer {
                override fun cached(request: MathRenderRequest) = drawing

                override suspend fun render(request: MathRenderRequest): MathRenderOutput =
                    awaitCancellation()
            }
        service.event =
            HistoryEvent.decode(replyEventWire(eventId(32), 32, "\\[x^2\\]", run = null))
        open(32, mathRenderer = renderer)
        unmergedTag("conversation_math_fallback").assertIsDisplayed()
        val original = row(32).bounds().height
        scrollTo(20)
        row(32).assertDoesNotExist()
        onIdle {
            drawing = MathRenderOutput.Ready(MathDisplayMetrics(1.2f, 4f, 1f)) { _ -> { _ -> } }
        }

        val cached = jumpStart()
        unmergedTag("conversation_math_block").assertIsDisplayed()
        assertTrue(row(32).bounds().height > original)
        checkMeasuredReturn(cached)

        scrollTo(20)
        row(32).assertDoesNotExist()
        onIdle { drawing = null }
        val evicted = jumpStart()
        unmergedTag("conversation_math_fallback").assertIsDisplayed()
        assertEquals(original, row(32).bounds().height)
        checkMeasuredReturn(evicted)
    }

    private fun checkMeasuredReturn(first: Float) {
        // With the new height already measured, the same jump should start in the same place.
        scrollTo(20)
        assertEquals(jumpStart(), first, 0.01f)
        row(32).assertIsDisplayed()
    }

    private fun jumpStart(): Float {
        val axis =
            tag("conversation")
                .fetchSemanticsNode()
                .config[SemanticsProperties.VerticalScrollAxisRange]
        val before = axis.value()
        return compose.runWithManualClockResult {
            tag("conversation_jump").performClick()
            compose.mainClock.advanceTimeUntil(500) { axis.value() < before }
            axis.value()
        }
    }

    @Test
    fun workingHeaderStaysWithItsDisplayedPromptUntilTheTerminalReplyIsPresented() =
        compose.runWithManualClock {
            open(1, running = true)
            val working = label(ConversationR.string.conversation_processing).assertIsDisplayed()
            val bounds = avatar().displayedBounds()
            val rest = avatarPixels()
            assertAvatarAnimates()
            holdControls(true)
            publish(2)
            advanceFrame()
            assertMissingThenDisplayed(row(2), working)
            assertEquals(bounds, avatar().displayedBounds())

            holdControls(false)
            appear(2)
            nextFrameAndSettle()
            working.assertDoesNotExist()
            // The newest avatar keeps moving after its run ends without restarting to rest.
            assertEquals(bounds, avatar().displayedBounds())
            val diagnostic = "Expected continuous handoff instead of resetting to the initial frame"
            assertFalse(diagnostic, rest.contentEquals(avatarPixels()))
            assertAvatarAnimates()
        }

    @Test
    fun coveredConversationHoldsTheReplyAvatarPoseAndResumesFromIt() = compose.runWithManualClock {
        open(1, running = true)
        val rest = avatarPixels()
        assertAvatarAnimates()

        updateAndSettle { visible = false }
        nextFrameAndSettle()
        val paused = checkAvatarMotion(avatar(), moving = false)
        assertFalse("Expected a held pose", rest.contentEquals(paused))

        updateAndSettle { visible = true }
        nextFrameAndSettle()
        assertTrue("Expected the held pose on return", paused.contentEquals(avatarPixels()))
        assertAvatarAnimates()
    }

    private fun avatar() = tag("conversation_reply_avatar")

    private fun label(@StringRes id: Int) = text(compose.activity.getString(id))

    private fun holdControls(hold: Boolean) = onIdle {
        heldControls.value = if (hold) checkNotNull(latestControls) else null
    }

    private fun scrollTo(index: Int) {
        val _ = tag("conversation").performScrollToIndex(index)
    }

    private fun awaitNode(matcher: Matcher) =
        compose.mainClock.advanceTimeUntil(500) { hasAny(matcher) }

    private fun avatarPixels(node: SemanticsNodeInteraction = avatar()): IntArray =
        node.pixels().buffer.copyOf()

    private fun assertAvatarAnimates(node: SemanticsNodeInteraction = avatar()) =
        checkAvatarMotion(node, moving = true)

    private fun checkAvatarMotion(node: SemanticsNodeInteraction, moving: Boolean): IntArray {
        val before = avatarPixels(node)
        val stepMillis = 2_000L
        advanceAndSettle(stepMillis)
        val after = avatarPixels(node)
        val change = if (moving) "change" else "remain static"
        val message = "Expected avatar pixels to $change after ${stepMillis}ms"
        assertEquals(message, moving, !before.contentEquals(after))
        return after
    }

    private fun open(
        initialRows: Int,
        running: Boolean = false,
        connectorNames: WorkflowRecapConnectorNames? = null,
        mathRenderer: ConversationMathRenderer? = null,
        recovery: @Composable (HistoryMessage) -> Unit = { ConversationFailureCard(it) },
    ) {
        service.count = initialRows
        if (running) service.promptSequence = initialRows
        cache = testChatCacheStore(temporary.newFolder())
        val identity = WorkspaceIdentity("https://fixture.example", "user", "session", "workspace")
        lease = cache.open(identity) { true }
        val chat = testConfirmedChat(title = "Conversation")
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
                conversationRunControls(
                    controlsModel,
                    model,
                    CHAT_PERSONAL,
                    emptyList(),
                    recoveryInProgress = false,
                )
            SideEffect { latestControls = controls }
            OkouTheme {
                CompositionLocalProvider(
                    LocalWorkflowRecapConnectorNames provides connectorNames,
                    LocalConversationMathRenderer provides mathRenderer,
                ) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        visible = visible,
                        controls = heldControls.value ?: controls,
                        chatFormsEnabled = chatFormsEnabled,
                        recovery = recovery,
                    )
                }
            }
        }
        if (compose.mainClock.autoAdvance) {
            waitTag("message_${eventId(initialRows)}", 5_000)
            row(initialRows).assertIsDisplayed()
            waitIdle(5_000) {
                model.uiState.value.phase == HistoryPhase.Ready &&
                    model.readSessionFor(CHAT_PERSONAL) != null
            }
        } else {
            compose.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                advanceFrame()
                hasAny(hasTestTag("message_${eventId(initialRows)}")) &&
                    compose.runOnIdle {
                        model.uiState.value.phase == HistoryPhase.Ready &&
                            model.readSessionFor(CHAT_PERSONAL) != null
                    }
            }
            nextFrameAndSettle()
            nextFrameAndSettle()
            row(initialRows).assertIsDisplayed()
        }
    }

    private fun publish(count: Int, realtime: Boolean = true) {
        compose.runOnIdle {
            service.count = count
            if (realtime) model.invalidateLive(CHAT_PERSONAL) else model.invalidate()
        }
        waitIdle(5_000) { model.uiState.value.confirmation?.cursor?.seqId == count.toLong() }
    }

    private fun appear(sequence: Int): SemanticsNodeInteraction {
        awaitNode(hasTestTag("message_${eventId(sequence)}"))
        return row(sequence)
    }

    private fun row(sequence: Int) = tag("message_${eventId(sequence)}")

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
        var groupedReplies = IntRange.EMPTY
        var event: HistoryEvent? = null
        var createdAt: (Int) -> String = { CHAT_DATE }

        override suspend fun sendControl(request: SendRequest): AcceptedInput =
            error("No control write expected")

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            val rows =
                ((cursor.seqId.toInt() + 1)..count).map { seq ->
                    val replacement = event
                    if (replacement != null && replacement.seqId == seq.toLong())
                        return@map replacement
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
                    val run = HISTORY_RUN.takeIf { prompt || completed || seq in groupedReplies }
                    testHistoryEvent(
                        eventId(seq),
                        seq.toLong(),
                        threadId,
                        type,
                        payload,
                        run,
                        createdAt = createdAt(seq),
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
