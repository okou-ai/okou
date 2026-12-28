package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.conversation.R
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Verifies conversation-owned route, toolbar, local preview, and run-control behaviors using only
 * conversation boundary types (zero chat-list or composer models, UI state, resources, or sibling
 * test fixtures).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationBoundaryIsolationTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private val ownerJob = SupervisorJob()
    private val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
    private val controlsStore = ViewModelStore()
    private var historyModel: ConversationHistoryModel? = null

    @After
    fun close() {
        val jobs = controlsStore.viewModelScopeJobs() + ownerJob
        runAllCleanups(
            {
                compose.runOnUiThread {
                    controlsStore.clear()
                    historyModel?.close()
                    ownerJob.cancel()
                }
            },
            {
                compose.waitUntil("isolated conversation owners to finish", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    jobs.all(Job::isCompleted)
                }
            },
        )
    }

    @Test
    fun cachedReadEligibilityRespectsManualMarkUnreadAndLiveReadConfirmation() {
        val cachedPrompt = promptEvent(1, "Cached prompt")
        val cachedReply = replyEvent(2, "Cached reply")
        val cachedDone = completedEvent(3)
        val liveRun = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val liveAt = "2026-04-06T12:05:00.000Z"
        val livePrompt = promptEvent(4, "Live prompt", run = liveRun, createdAt = liveAt)
        val liveReply = replyEvent(5, "Live reply", run = liveRun, createdAt = liveAt)
        val liveDone = completedEvent(6, run = liveRun, createdAt = liveAt)
        val liveGate = CompletableDeferred<Unit>()
        val service =
            IsolatedConversationService(
                initialEvents =
                    listOf(cachedPrompt, cachedReply, cachedDone, livePrompt, liveReply, liveDone),
                liveGate = liveGate,
            )
        val markReads = CopyOnWriteArrayList<String>()
        val allowCachedRead = mutableStateOf(false)
        val threadState =
            StaticConversationThreadState(unread = true) { boundary ->
                boundary != null && allowCachedRead.value
            }
        val (model, activeLease) =
            createIsolatedModel(
                service = service,
                markRead = { _, confirmation ->
                    markReads += checkNotNull(confirmation.readBoundary).eventId
                    true
                },
                canConfirmCachedRead = { _, confirmation ->
                    threadState.canConfirmCachedRead(confirmation.readBoundary)
                },
            )
        runBlocking {
            activeLease.saveHistory(
                HistoryCheckpoint(
                    CHAT_PERSONAL,
                    listOf(cachedPrompt, cachedReply, cachedDone),
                    HistoryCursor(cachedDone.id, 3L),
                ),
                confirmedAt = 1L,
                baseline = null,
            )
        }
        compose.setOkouContent { ConversationRoute(model, CHAT_PERSONAL, threadState) }
        compose.runOnUiThread { model.open(testConfirmedChat(CHAT_PERSONAL, "Isolated chat")) }
        awaitLabel("Cached reply").assertIsDisplayed()
        compose.runOnIdle { assertTrue(markReads.isEmpty()) }

        compose.runOnIdle { allowCachedRead.value = true }
        waitIdle("cached read boundary confirmed", 5_000) {
            markReads.toList() == listOf(cachedDone.id)
        }

        compose.runOnIdle { liveGate.complete(Unit) }
        awaitLabel("Live reply").assertIsDisplayed()
        waitIdle("live read boundary confirmed", 5_000) { markReads.lastOrNull() == liveDone.id }
    }

    @Test
    fun toolbarActionsReflectManageEligibilityPendingStateAndKeyboardFocusReturn() {
        val actionState =
            mutableStateOf(ConversationToolbarActionState(canManage = true, busy = false))
        val restoreKey = mutableStateOf<Any?>(null)
        val dismissToken = mutableIntStateOf(0)
        var showDestinations by mutableStateOf(true)
        var manageCalls = 0
        var resourcesCalls = 0
        var automationsCalls = 0
        var restoreCalls = 0
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
            ) {
                ConversationToolbarActions(
                    threadId = CHAT_PERSONAL,
                    actionState = actionState,
                    onManage = { manageCalls++ },
                    restoreManageFocusKey = restoreKey.value,
                    onManageFocusRestored = {
                        restoreCalls++
                        restoreKey.value = null
                    },
                    openResources =
                        if (showDestinations) {
                            ConversationToolbarDestination("Host resources") { resourcesCalls++ }
                        } else null,
                    openAutomations =
                        if (showDestinations) {
                            ConversationToolbarDestination("Host automations") {
                                automationsCalls++
                            }
                        } else null,
                    dismissToken = dismissToken.intValue,
                )
            }
        }
        val overflow = desc(str(UiR.string.chat_actions))
        overflow.assertIsDisplayed().performClick()
        text(str(UiR.string.chat_manage)).assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(1, manageCalls) }

        overflow.performClick()
        text("Host resources").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, resourcesCalls) }

        overflow.performClick()
        text("Host automations").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, automationsCalls) }

        compose.runOnIdle {
            actionState.value = ConversationToolbarActionState(canManage = true, busy = true)
        }
        overflow.performClick()
        text(str(UiR.string.chat_manage)).assertIsDisplayed().assertIsNotEnabled()
        compose.runOnIdle { dismissToken.intValue++ }
        text(str(UiR.string.chat_manage)).assertDoesNotExist()

        compose.runOnIdle { restoreKey.value = Any() }
        waitIdle("toolbar focus restored", 5_000) { restoreCalls == 1 }
        overflow.assertIsFocused()

        compose.runOnIdle {
            actionState.value = ConversationToolbarActionState(canManage = false, busy = false)
            showDestinations = false
        }
        overflow.assertDoesNotExist()
    }

    @Test
    fun pendingAndRejectedLocalMessagesDeduplicateByEventIdAndRetryOnlyWhenInteractive() {
        val localId = eventId(10)
        val service = IsolatedConversationService(initialEvents = emptyList())
        val (model, _) = createIsolatedModel(service)
        val localMessages =
            mutableStateOf(
                listOf(
                    ConversationLocalMessage(
                        eventId = localId,
                        text = "Pending isolated send",
                        disposition = ConversationLocalMessageDisposition.Pending,
                        sending = true,
                    ),
                ),
            )
        val retried = CopyOnWriteArrayList<String>()
        var isCurrentDestination by mutableStateOf(true)
        compose.setOkouContent {
            val routeInteraction =
                rememberConversationInteraction(
                    CHAT_PERSONAL,
                    0,
                    null,
                    isCurrentDestination = { isCurrentDestination },
                )
            ConversationRoute(
                model = model,
                threadId = CHAT_PERSONAL,
                threadState = EmptyConversationThreadState,
                localMessages = localMessages.value,
                onRetryRejectedSend = { retried += it },
                interaction = routeInteraction,
            )
        }
        compose.runOnUiThread { model.open(testConfirmedChat(CHAT_PERSONAL, "Isolated chat")) }
        awaitLabel("Pending isolated send").assertIsDisplayed()
        text(str(R.string.conversation_delivery_retry)).assertDoesNotExist()

        compose.runOnIdle {
            localMessages.value =
                listOf(
                    ConversationLocalMessage(
                        eventId = localId,
                        text = "Pending isolated send",
                        disposition = ConversationLocalMessageDisposition.Rejected,
                        canRetry = true,
                    ),
                )
        }
        val retry = awaitLabel(str(R.string.conversation_delivery_retry))
        retry.assertIsDisplayed()

        compose.runOnIdle { isCurrentDestination = false }
        retry.performClick()
        compose.runOnIdle { assertTrue(retried.isEmpty()) }

        compose.runOnIdle { isCurrentDestination = true }
        retry.performClick()
        compose.runOnIdle { assertEquals(listOf(localId), retried.toList()) }

        compose.runOnIdle {
            service.events =
                listOf(
                    testHistoryEvent(
                        id = localId,
                        seq = 1L,
                        type = "input.prompt",
                        payload = promptPayload("Pending isolated send"),
                        run = HISTORY_RUN,
                    ),
                )
            model.invalidate()
        }
        waitIdle("confirmed history replaces local preview", 5_000) {
            model.uiState.value.confirmation?.cursor?.seqId == 1L
        }
        text(str(R.string.conversation_delivery_retry)).assertDoesNotExist()
        compose.onAllNodes(hasText("Pending isolated send")).assertCountEquals(1)
    }

    @Test
    fun forkFollowupAndAttachmentActionsAreBlockedWhenAnOverlayIsOpen() {
        val reply = replyEvent(2, "Completed isolated reply")
        val failed =
            testHistoryEvent(
                id = eventId(3),
                seq = 3L,
                type = "run.failed",
                payload = """{"reason":"usage_limit"}""",
                run = HISTORY_RUN,
            )
        val service =
            IsolatedConversationService(
                initialEvents = listOf(promptEvent(1, "Start"), reply, failed),
            )
        val (model, _) = createIsolatedModel(service)
        val forked = CopyOnWriteArrayList<String>()
        val followups = CopyOnWriteArrayList<String>()
        var attachmentPicks = 0
        var capturedFollowup: ((String) -> Unit)? = null
        var capturedPick: (() -> Unit)? = null
        lateinit var interaction: ConversationInteraction
        compose.setOkouContent {
            val routeInteraction = rememberConversationInteraction(CHAT_PERSONAL, 0, null)
            SideEffect { interaction = routeInteraction }
            ConversationRoute(
                model = model,
                threadId = CHAT_PERSONAL,
                threadState = EmptyConversationThreadState,
                onForkReply = { message, _ ->
                    forked += message.id
                    true
                },
                onFollowup = { followups += it },
                onPickAttachment = { attachmentPicks++ },
                interaction = routeInteraction,
            ) { failure ->
                val followupAction = LocalConversationFollowup.current
                val pickAction = LocalConversationAttachmentPicker.current
                SideEffect {
                    capturedFollowup = followupAction
                    capturedPick = pickAction
                }
                ConversationFailureCard(failure)
            }
        }
        compose.runOnUiThread { model.open(testConfirmedChat(CHAT_PERSONAL, "Isolated chat")) }
        awaitLabel("Completed isolated reply").assertIsDisplayed()
        waitIdle("recovery slot captured conversation actions", 5_000) {
            capturedFollowup != null && capturedPick != null
        }

        compose.runOnIdle {
            checkNotNull(capturedFollowup).invoke("First follow-up")
            checkNotNull(capturedPick).invoke()
        }
        assertEquals(listOf("First follow-up"), followups.toList())
        assertEquals(1, attachmentPicks)

        clickThrough(desc("More reply actions"), text("Fork from here"))
        assertEquals(listOf(reply.id), forked.toList())

        compose.runOnIdle {
            interaction.usageRunId = HISTORY_RUN
            checkNotNull(capturedFollowup).invoke("Blocked follow-up")
            checkNotNull(capturedPick).invoke()
        }
        assertEquals(listOf("First follow-up"), followups.toList())
        assertEquals(1, attachmentPicks)
    }

    @Test
    fun runControlBridgePublishesStopFollowupAndPreservesStreamingRecompositionGranularity() {
        val prompt = promptEvent(1, "Stream an answer")
        val service =
            IsolatedConversationService(
                initialEvents = listOf(prompt),
                suggestedFollowup =
                    ConversationFollowup("Ask follow-up", ConversationFollowupKind.Talk),
            )
        val (model, _) = createIsolatedModel(service)
        val controlsModel = compose.runOnUiThread {
            val identity =
                WorkspaceIdentity("https://isolated.example", "user", "session", "workspace")
            controlsStore.testModel {
                RunControlsModel(service, RunControlOwners(), identity, model, { true }, {})
            }
        }
        val bridge = ConversationRunControlBridge()
        val readerCompositions = AtomicInteger()
        var mounted by mutableStateOf(true)
        compose.setOkouContent {
            Column {
                BridgeStateReader(bridge, readerCompositions)
                if (mounted) {
                    IsolatedStreamingRouteHost(controlsModel, model, bridge)
                }
            }
        }
        compose.runOnUiThread { model.open(testConfirmedChat(CHAT_PERSONAL, "Isolated chat")) }
        waitIdle("active run published to bridge", 5_000) {
            bridge.canStop && !bridge.stopping && model.output.target.value?.runId == HISTORY_RUN
        }
        val compositionsBeforeStreaming = compose.runOnIdle { readerCompositions.get() }

        val outputEventId = eventId(2)
        listOf("Hello ", "streamed ", "world!").forEachIndexed { index, delta ->
            compose.runOnUiThread {
                model.output.receive(
                    checkNotNull(model.output.target.value),
                    RunOutputSignal.Delta(
                        SessionOutputDelta(
                            threadId = CHAT_PERSONAL,
                            runId = HISTORY_RUN,
                            eventId = outputEventId,
                            runEventId = "run-event-$index",
                            createdAt = CHAT_DATE,
                            chunkIndex = index.toLong(),
                            delta = delta,
                        ),
                    ),
                )
            }
        }
        awaitLabel("Hello streamed world!").assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(compositionsBeforeStreaming, readerCompositions.get())
            assertTrue(bridge.canStop)
            assertFalse(bridge.stopping)
            bridge.stop()
        }
        waitIdle("stop request observed by bridge", 5_000) {
            service.controlRequests.size == 1 && bridge.stopping
        }

        compose.runOnIdle {
            service.events =
                listOf(prompt, replyEvent(2, "Hello streamed world!"), completedEvent(3))
            model.invalidate()
        }
        waitIdle("completed turn publishes follow-up and clears Stop", 5_000) {
            !bridge.canStop && !bridge.stopping && bridge.followup == "Ask follow-up"
        }

        compose.runOnIdle { mounted = false }
        waitIdle("unmounting clears published controls", 5_000) {
            !bridge.canStop && !bridge.stopping && bridge.followup == null
        }
    }

    @Test
    fun historyModelAllowCreditAdviceSuppressesServerCreditCopyInConversationRoute() {
        val advice = "Upgrade to Pro for more credits"
        val secondRun = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val creditError =
            testHistoryEvent(
                id = eventId(2),
                seq = 2L,
                type = "output.error",
                payload = """{"content":"$advice","error":"insufficient_credits"}""",
                run = HISTORY_RUN,
            )
        val otherError =
            testHistoryEvent(
                id = eventId(4),
                seq = 4L,
                type = "output.error",
                payload = """{"content":"Try again later","error":"other"}""",
                run = secondRun,
            )
        val service =
            IsolatedConversationService(
                initialEvents =
                    listOf(
                        promptEvent(1, "First run"),
                        creditError,
                        promptEvent(3, "Second run", run = secondRun),
                        otherError,
                    ),
            )
        val (model, _) = createIsolatedModel(service, allowCreditAdvice = false)
        compose.setOkouContent {
            CompositionLocalProvider(LocalConversationFinancialAdvice provides false) {
                ConversationRoute(model, CHAT_PERSONAL, EmptyConversationThreadState)
            }
        }
        compose.runOnUiThread { model.open(testConfirmedChat(CHAT_PERSONAL, "Isolated chat")) }
        awaitLabel("Try again later").assertIsDisplayed()
        text(str(R.string.run_failure_insufficient_credits_title)).assertIsDisplayed()
        text(advice).assertDoesNotExist()
        text(str(R.string.run_failure_insufficient_credits_description)).assertDoesNotExist()
    }

    @Composable
    private fun IsolatedStreamingRouteHost(
        controlsModel: RunControlsModel,
        model: ConversationHistoryModel,
        bridge: ConversationRunControlBridge,
    ) {
        val controls =
            conversationRunControls(
                controlsModel,
                model,
                CHAT_PERSONAL,
                emptyList(),
                recoveryInProgress = false,
            )
        ConversationRoute(
            model = model,
            threadId = CHAT_PERSONAL,
            threadState = EmptyConversationThreadState,
            controls = controls,
            runControlHost = bridge,
            onFollowup = {},
        )
    }

    @Composable
    private fun BridgeStateReader(
        bridge: ConversationRunControlBridge,
        compositions: AtomicInteger,
    ) {
        val status = "${bridge.canStop}:${bridge.stopping}:${bridge.followup.orEmpty()}"
        Text(status)
        SideEffect { compositions.incrementAndGet() }
    }

    private fun createIsolatedModel(
        service: IsolatedConversationService,
        markRead: suspend (String, HistoryConfirmation) -> Boolean = { _, _ -> true },
        canConfirmCachedRead: (String, HistoryConfirmation) -> Boolean = { _, _ -> false },
        allowCreditAdvice: Boolean = true,
    ): Pair<ConversationHistoryModel, FakeConversationHistoryCache> {
        val cache = FakeConversationHistoryCache()
        val model = compose.runOnUiThread {
            ConversationHistoryModel(
                service = service,
                cache = cache,
                parentScope = scope,
                authorized = { true },
                onFailure = { throw AssertionError(it) },
                onRead = {},
                markRead = markRead,
                canConfirmCachedRead = canConfirmCachedRead,
                allowCreditAdvice = allowCreditAdvice,
            )
        }
        historyModel = model
        return model to cache
    }

    private fun str(id: Int): String = compose.activity.getString(id)

    private fun eventId(sequence: Int) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    private fun promptPayload(text: String) =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}"""

    private fun promptEvent(
        seq: Int,
        text: String,
        run: String = HISTORY_RUN,
        createdAt: String = CHAT_DATE,
    ) =
        testHistoryEvent(
            id = eventId(seq),
            seq = seq.toLong(),
            type = "input.prompt",
            payload = promptPayload(text),
            run = run,
            createdAt = createdAt,
        )

    private fun replyEvent(
        seq: Int,
        text: String,
        run: String = HISTORY_RUN,
        createdAt: String = CHAT_DATE,
    ) =
        testHistoryEvent(
            id = eventId(seq),
            seq = seq.toLong(),
            type = "output.message",
            payload = """{"content":"$text"}""",
            run = run,
            createdAt = createdAt,
        )

    private fun completedEvent(
        seq: Int,
        run: String = HISTORY_RUN,
        createdAt: String = CHAT_DATE,
    ) =
        testHistoryEvent(
            id = eventId(seq),
            seq = seq.toLong(),
            type = "run.completed",
            payload = "null",
            run = run,
            createdAt = createdAt,
        )

    private class IsolatedConversationService(
        initialEvents: List<HistoryEvent>,
        private val liveGate: CompletableDeferred<Unit>? = null,
        private val suggestedFollowup: ConversationFollowup? = null,
    ) : RunControlService {
        @Volatile var events: List<HistoryEvent> = initialEvents
        val controlRequests = CopyOnWriteArrayList<SendRequest>()

        override suspend fun sendControl(request: SendRequest): AcceptedInput {
            controlRequests += request
            return AcceptedInput(CHAT_PERSONAL, CHAT_DATE)
        }

        override suspend fun historySnapshot(threadId: String): HistorySnapshot =
            throw ApiFailure.Http(404, "CHAT_EVENT_SNAPSHOT_NOT_FOUND", null, null)

        override suspend fun historyArchive(url: String): List<HistoryEvent> = error("No archive")

        override suspend fun historyRows(threadId: String, cursor: HistoryCursor): HistoryPage {
            liveGate?.await()
            val newer = events.filter { it.seqId > cursor.seqId }
            val last = newer.lastOrNull()
            return HistoryPage(newer, last?.let { HistoryCursor(it.id, it.seqId) } ?: cursor, false)
        }

        override suspend fun threadDetail(threadId: String) = ThreadDetail(null)

        override suspend fun markRead(threadId: String, throughEventId: String?) =
            ReadState(CHAT_DATE)

        override suspend fun suggestFollowup(
            threadId: String,
            userEventId: String,
        ): ConversationFollowup? = suggestedFollowup
    }
}

internal class ConversationSelectionQuoteTest {
    @Test
    fun selectionQuoteNormalizationPairsUniqueRangeAndOmitsAmbiguousRange() {
        val unique =
            normalizeConversationSelectionQuote(
                selectedTexts = listOf(AnnotatedString("\u00A0Alpha\u2060 beta ")),
                selectableTexts = listOf(AnnotatedString("Intro Alpha beta outro")),
                eventId = CHAT_EVENT,
            )
        assertEquals(
            ConversationSelectionQuote(
                quote = "Alpha beta",
                eventId = CHAT_EVENT,
                range = ConversationSelectionRange(6, 16),
            ),
            unique,
        )

        val ambiguous =
            normalizeConversationSelectionQuote(
                selectedTexts = listOf(AnnotatedString("repeat")),
                selectableTexts = listOf(AnnotatedString("repeat and repeat")),
                eventId = CHAT_EVENT,
            )
        assertEquals(
            ConversationSelectionQuote(quote = "repeat", eventId = null, range = null),
            ambiguous,
        )

        assertNull(
            normalizeConversationSelectionQuote(
                selectedTexts = listOf(AnnotatedString(" \u00A0\u2060 ")),
                selectableTexts = listOf(AnnotatedString("Some text")),
                eventId = CHAT_EVENT,
            ),
        )
    }
}
