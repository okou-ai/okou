package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.HistorySnapshot
import ai.okou.android.api.generated.ReadState
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.api.generated.ThreadDetail
import ai.okou.android.api.httpError
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.conversation.R
import android.os.Looper
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.AnnotatedString
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

internal class ConversationOpeningTest : IsolatedConversationFixture() {
    @Test
    fun firstFrameShowsLoadingOnAColdOpenAndTheReplyAvatarOnARetainedOpen() {
        val gate = CompletableDeferred<Unit>()
        val reply = testHistoryEvent(eventId(1), 1, payload = """{"content":"Saved reply"}""")
        val completed = testHistoryEvent(eventId(2), 2, type = "run.completed", payload = "null")
        val read = CompletableDeferred<HistoryConfirmation>()
        val model =
            createIsolatedModel(
                IsolatedConversationService(listOf(reply, completed), gate),
                markRead = { _, confirmation -> read.complete(confirmation) },
            )
        var mounted by mutableStateOf(true)
        val loading = desc(str(R.string.history_loading))
        val avatar = unmergedTag("conversation_reply_avatar")
        try {
            compose.runWithManualClock {
                compose.runOnUiThread { model.open(testConfirmedChat()) }
                compose.setOkouContent {
                    if (mounted)
                        ConversationRoute(model, CHAT_PERSONAL, EmptyConversationThreadState)
                }
                loading.assertIsDisplayed()
                avatar.assertDoesNotExist()
                assertFalse(read.isCompleted)
            }
        } finally {
            gate.complete(Unit)
        }
        awaitLabel("Saved reply").assertIsDisplayed()
        avatar.assertIsDisplayed()
        waitIdle("visible reply acknowledged", 5_000) { read.isCompleted }
        onIdle { mounted = false }
        compose.waitForIdle()
        compose.runWithManualClock {
            onIdle { Snapshot.withMutableSnapshot { mounted = true } }
            compose.mainClock.advanceTimeByFrame()
            avatar.assertIsDisplayed()
            loading.assertDoesNotExist()
        }
    }

    @Test
    fun historyWaitsForTheSavedPositionBeforeRevealingTheConversation() =
        openAtSavedMessage(historyFirst = true)

    @Test
    fun aReadyPositionOpensTheFirstHistoryAtTheSavedMessage() =
        openAtSavedMessage(historyFirst = false)

    private fun openAtSavedMessage(historyFirst: Boolean) {
        val history = CompletableDeferred<Unit>()
        val position = CompletableDeferred<Unit>()
        val cache =
            object : ConversationHistoryCache by FakeConversationHistoryCache() {
                override suspend fun loadReadingAnchor(threadId: String): ConversationAnchor {
                    position.await()
                    return ConversationAnchor(eventId(8), 16f)
                }
            }
        val messages =
            (1..32).map { n ->
                testHistoryEvent(
                    eventId(n),
                    n.toLong(),
                    type = "input.prompt",
                    payload = promptPayload("Question $n"),
                    run = eventId(100 + n),
                    createdAt = "2026-01-${(n / 2 + 1).toString().padStart(2, '0')}T10:00:00Z",
                )
            }
        val model =
            createIsolatedModel(IsolatedConversationService(messages, history), cache = cache)
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.setOkouContent {
                ConversationRoute(model, CHAT_PERSONAL, EmptyConversationThreadState)
            }
            if (historyFirst) {
                history.complete(Unit)
                waitIdle { model.uiState.value.phase == HistoryPhase.Ready }
            } else {
                position.complete(Unit)
                waitIdle { model.cachedReadingPosition(CHAT_PERSONAL) != null }
            }
            desc(str(R.string.history_loading)).assertIsDisplayed()
            text("Question 32").assertDoesNotExist()
        } finally {
            history.complete(Unit)
            position.complete(Unit)
        }
        awaitLabel("Question 8").assertIsDisplayed()
        text("Question 32").assertDoesNotExist()
    }

    @Test
    fun aShortOpeningReplyReusesTheOptionsCheckStartedBeforeItsPositionArrives() =
        openShortReplyWhileCheckingOptions(OpeningCheck.AnswerInFlight)

    @Test
    fun aLinkedStepReusesAnOptionsCheckStartedAfterTheAnswerAppears() =
        openShortReplyWhileCheckingOptions(OpeningCheck.StepInFlight)

    @Test
    fun aNewLinkIntoTheVisibleChatJoinsTheRunningCheckWithoutHidingTheAnswer() =
        openShortReplyWhileCheckingOptions(OpeningCheck.LateLink)

    @Test
    fun aLinkedStepKeepsItsResultWhenOptionsEvictsItBeforePositionRestoration() =
        openShortReplyWhileCheckingOptions(OpeningCheck.StepEvicted)

    private enum class OpeningCheck {
        AnswerInFlight,
        StepInFlight,
        LateLink,
        StepEvicted,
    }

    private fun openShortReplyWhileCheckingOptions(check: OpeningCheck) {
        val position = CompletableDeferred<ConversationAnchor?>()
        val cache =
            object : ConversationHistoryCache by FakeConversationHistoryCache() {
                override suspend fun loadReadingAnchor(threadId: String) = position.await()
            }
        val folded = check != OpeningCheck.AnswerInFlight
        val target = if (folded) ConversationFindTarget(eventId(2), "0") else null
        val destination = target?.let { ConversationLinkPosition(destination = it) }
        val lateLink = check == OpeningCheck.LateLink
        if (lateLink) position.complete(null)
        var link by mutableStateOf(if (lateLink) null else destination)
        val other = "Compare options / details."
        val answer = if (check == OpeningCheck.StepEvicted) 4 else 3
        val finish = if (folded) answer + 1 else answer
        val events =
            listOfNotNull(
                testHistoryEvent(
                    eventId(1),
                    1,
                    type = "input.prompt",
                    payload = promptPayload("Question"),
                ),
                testHistoryEvent(
                    eventId(2),
                    2,
                    payload = """{"content":"[Guide](https://example.org/options)\n\nDone."}""",
                ),
                if (check == OpeningCheck.StepEvicted)
                    testHistoryEvent(eventId(3), 3, payload = """{"content":"$other"}""")
                else null,
                if (folded)
                    testHistoryEvent(
                        eventId(answer),
                        answer.toLong(),
                        payload = """{"content":"Short answer"}""",
                    )
                else null,
                testHistoryEvent(
                    eventId(finish),
                    finish.toLong(),
                    type = "run.completed",
                    payload = "null",
                ),
            )
        val suggestion = ConversationFollowup("Read more", ConversationFollowupKind.Talk)
        val model =
            createIsolatedModel(
                IsolatedConversationService(events, suggestedFollowup = suggestion),
                cache = cache,
            )
        val bridge = ConversationRunControlBridge()
        val actions = HeldReplyLinks(compose.runOnUiThread { Thread.currentThread() })
        val layouts =
            if (check == OpeningCheck.StepEvicted) ReplyMarkdownCache(maxEntries = 1) else null
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalReplyMarkdownCache provides (layouts ?: rememberReplyMarkdownCache(model)),
                ) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        runControlHost = bridge,
                        linkPosition = link,
                        onLink = { _, _ -> },
                        onFollowup = {},
                        externalActions = actions,
                    )
                }
            }
            waitIdle("Options check to start", 5_000) { actions.entered.isCompleted }
            if (folded) awaitLabel("Short answer").assertIsDisplayed()
            onIdle { assertNull(bridge.followup) }
            if (layouts != null) {
                actions.release.countDown()
                waitIdle { bridge.followup == suggestion.prompt }
                // The second folded candidate now occupies the only slot, before either mounts.
                val otherKey =
                    linkRendering(actions)
                        .key(ConversationMessage(testReply(other, id = eventId(3))))
                onIdle { assertNotNull(layouts.get(otherKey)) }
            } else {
                onIdle {
                    if (lateLink) link = destination else position.complete(null)
                }
                waitIdle { model.cachedReadingPosition(CHAT_PERSONAL) != null }
                if (target == null) desc(str(R.string.history_loading)).assertIsDisplayed()
                else text("Short answer").assertIsDisplayed()
                onIdle { assertNull(bridge.followup) }
            }
            if (target != null) onIdle { assertFalse(target.positioned) }
            text("Done.").assertDoesNotExist()
        } finally {
            position.complete(null)
            actions.release.countDown()
        }
        awaitLabel("Done.").assertIsDisplayed()
        if (target != null) waitIdle { target.positioned }
        assertEquals(1, actions.classifications.get())
        waitIdle { bridge.followup == suggestion.prompt }
    }

    @Test
    fun aFoldedJumpUsesThePreparedReplyEvenWhenAnEarlierStepEvictsIt() =
        openFoldedStep(streamingAnswer = false)

    @Test
    fun aLinkIntoFoldedWorkPreparesTheSavedStepWhileTheAnswerStreams() =
        openFoldedStep(streamingAnswer = true)

    private fun openFoldedStep(streamingAnswer: Boolean) {
        val body =
            "Linked step\\n\\n" +
                "Earlier work. ".repeat(1200) +
                "\\n\\n[Guide](https://example.org/step)"
        val first = testHistoryEvent(eventId(1), 1, payload = """{"content":"First step"}""")
        val step = testHistoryEvent(eventId(2), 2, payload = """{"content":"$body"}""")
        val answer = testHistoryEvent(eventId(3), 3, payload = """{"content":"Short answer"}""")
        val history = if (streamingAnswer) listOf(first, step) else listOf(first, step, answer)
        // Room for the target and any cacheable answer. Unfolding composes the first step
        // before the target, displacing its prepared layout from the LRU.
        val cache = ReplyMarkdownCache(maxEntries = if (streamingAnswer) 1 else 2)
        val model = createIsolatedModel(IsolatedConversationService(history))
        val target = ConversationFindTarget(step.id, "0")
        val link = ConversationLinkPosition(destination = target)
        val actions = HeldReplyLinks(compose.runOnUiThread { Thread.currentThread() })
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            if (streamingAnswer) {
                // Reopen a chat that retained an unsaved output block from its previous visit.
                val visit = compose.runOnUiThread { model.beginCurrentVisit() }
                compose.waitUntil("live run to accept output", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    model.output.target.value != null
                }
                compose.runOnUiThread {
                    val delta =
                        SessionOutputDelta(
                            CHAT_PERSONAL,
                            HISTORY_RUN,
                            answer.id,
                            "part",
                            CHAT_DATE,
                            0,
                            "Short answer",
                        )
                    model.output.receive(
                        checkNotNull(model.output.target.value),
                        RunOutputSignal.Delta(delta),
                    )
                    model.endVisit(visit)
                    assertTrue(model.output.state.value.messages.single().streaming)
                }
            }
            compose.setOkouContent {
                CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        linkPosition = link,
                        onLink = { _, _ -> },
                        externalActions = actions,
                    )
                }
            }
            waitIdle("linked step to start formatting", 5_000) {
                actions.entered.isCompleted
            }
            desc(str(R.string.history_loading)).assertIsDisplayed()
            text("Short answer").assertDoesNotExist()
            onIdle { assertFalse(target.positioned) }
        } finally {
            actions.release.countDown()
        }
        waitIdle { target.positioned }
        text("Linked step").assertIsDisplayed()
        text("First step").assertExists()
        assertEquals(1, actions.classifications.get())
    }

    @Test
    fun aFoldedJumpJoinsTheOptionsCheckThatStartedWhilePreparingTheAnswer() =
        openFoldedStepWithOptionsCheck(stepFinishesFirst = false)

    @Test
    fun aFoldedJumpSharesTheRunningOptionsCheckWhenOnlyOneLayoutFits() =
        openFoldedStepWithOptionsCheck(
            stepFinishesFirst = false,
            cache = ReplyMarkdownCache(maxEntries = 1),
        )

    @Test
    fun aFoldedJumpKeepsTheShortStepWhenOptionsFinishesBeforeTheAnswer() =
        openFoldedStepWithOptionsCheck(stepFinishesFirst = true)

    private fun openFoldedStepWithOptionsCheck(
        stepFinishesFirst: Boolean,
        cache: ReplyMarkdownCache = ReplyMarkdownCache(maxEntries = 2),
    ) {
        val guide = "[Guide](https://example.org/options)"
        val step =
            testHistoryEvent(eventId(3), 3, payload = """{"content":"Linked step\n\n$guide"}""")
        val answerUrl = "https://example.org/answer"
        val body = "[Answer]($answerUrl) " + "Long answer. ".repeat(1300) + "Done."
        val answer = testHistoryEvent(eventId(4), 4, payload = """{"content":"$body"}""")
        val events =
            listOf(
                testHistoryEvent(
                    eventId(1),
                    1,
                    type = "input.prompt",
                    payload = promptPayload("Question"),
                ),
                testHistoryEvent(eventId(2), 2, payload = """{"content":"First step"}"""),
                step,
                answer,
                testHistoryEvent(eventId(5), 5, type = "run.completed", payload = "null"),
            )
        val model = createIsolatedModel(IsolatedConversationService(events))
        val target = ConversationFindTarget(step.id, "0")
        val link = ConversationLinkPosition(destination = target)
        val main = compose.runOnUiThread { Thread.currentThread() }
        val stepLinks = HeldReplyLinks(main)
        val answerLinks = HeldReplyLinks(main)
        val actions =
            object : ConversationExternalActions by stepLinks {
                override fun classifyUrl(
                    destination: PlatformUrlCandidate,
                    context: ConversationActionContext,
                ): ConversationActionBlock? {
                    val links = if (destination.value == answerUrl) answerLinks else stepLinks
                    return links.classifyUrl(destination, context)
                }
            }
        val rendering = linkRendering(actions)
        val answerKey = rendering.key(ConversationMessage(testReply(body, id = answer.id)))
        val stepKey =
            rendering.key(ConversationMessage(testReply("Linked step\n\n$guide", id = step.id)))
        if (stepFinishesFirst) stepLinks.release.countDown()
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.setOkouContent {
                CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        linkPosition = link,
                        onLink = { _, _ -> },
                        onFollowup = {},
                        externalActions = actions,
                    )
                }
            }
            waitIdle("both reply bodies to start formatting", 5_000) {
                answerLinks.entered.isCompleted && stepLinks.entered.isCompleted
            }
            if (stepFinishesFirst) {
                waitIdle("the short step is ready") { cache.get(stepKey) != null }
            } else {
                answerLinks.release.countDown()
                waitIdle("the long answer is ready") { cache.get(answerKey) != null }
            }
            desc(str(R.string.history_loading)).assertIsDisplayed()
            onIdle { assertFalse(target.positioned) }
        } finally {
            answerLinks.release.countDown()
            stepLinks.release.countDown()
        }
        waitIdle { target.positioned }
        text("Linked step").assertIsDisplayed()
        text("First step").assertExists()
        assertEquals(1, answerLinks.classifications.get())
        assertEquals(1, stepLinks.classifications.get())
    }

    @Test
    fun aLinkedLongReplyPreparesBeforeTheSavedPositionArrives() {
        val position = CompletableDeferred<ConversationAnchor?>()
        val cache =
            object : ConversationHistoryCache by FakeConversationHistoryCache() {
                override suspend fun loadReadingAnchor(threadId: String) = position.await()
            }
        val body = ("Earlier work. ".repeat(20) + "\\n\\n").repeat(60) + "Linked reply"
        val reply = testHistoryEvent(eventId(1), 1, payload = """{"content":"$body"}""")
        val model = createIsolatedModel(IsolatedConversationService(listOf(reply)), cache = cache)
        val target = ConversationFindTarget(reply.id, null)
        val link = ConversationLinkPosition(destination = target)
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.waitUntil("history to arrive before the reading position", 5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                model.uiState.value.phase == HistoryPhase.Ready
            }
            compose.runWithManualClock {
                compose.setOkouContent {
                    CompositionLocalProvider(
                        LocalReplyMarkdownCache provides rememberReplyMarkdownCache(model),
                    ) {
                        ConversationRoute(
                            model,
                            CHAT_PERSONAL,
                            EmptyConversationThreadState,
                            linkPosition = link,
                        )
                    }
                }
                desc(str(R.string.history_loading)).assertIsDisplayed()
                text("Linked reply").assertDoesNotExist()
            }
            awaitLabel("Linked reply").assertIsDisplayed()
            onIdle { assertFalse(target.positioned) }
        } finally {
            position.complete(null)
        }
        waitIdle { target.positioned }
    }

    @Test
    fun aNewlyLoadedLinkTargetWaitsForFormattingBeforeTheListMeasuresIt() =
        openReplyAfterPreview(linked = true)

    @Test
    fun aSavedReplyArrivingAfterTheLocalPreviewIsPreparedBeforeRestoringItsOffset() =
        openReplyAfterPreview(linked = false)

    private fun openReplyAfterPreview(linked: Boolean) {
        val history = CompletableDeferred<Unit>()
        val body = "[Guide](https://example.org/guide) " + "Long reply. ".repeat(1600)
        val reply = testHistoryEvent(eventId(1), 1, payload = """{"content":"$body"}""")
        val target = if (linked) ConversationFindTarget(reply.id, null) else null
        val link = target?.let { ConversationLinkPosition(destination = it) }
        val cache =
            object : ConversationHistoryCache by FakeConversationHistoryCache() {
                override suspend fun loadReadingAnchor(threadId: String) =
                    if (linked) null else ConversationAnchor(reply.id, 16f)
            }
        val model =
            createIsolatedModel(IsolatedConversationService(listOf(reply), history), cache = cache)
        val preview =
            ConversationLocalMessage(
                eventId(2),
                "Pending message",
                ConversationLocalMessageDisposition.Pending,
            )
        val actions = HeldReplyLinks(compose.runOnUiThread { Thread.currentThread() })
        val row = "message_${reply.id}"
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalReplyMarkdownCache provides rememberReplyMarkdownCache(model),
                ) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        localMessages = listOf(preview),
                        linkPosition = link,
                        onLink = { _, _ -> },
                        externalActions = actions,
                    )
                }
            }
            awaitLabel(preview.text).assertIsDisplayed()
            history.complete(Unit)
            waitIdle("off-main reply formatting to start", 5_000) {
                actions.entered.isCompleted
            }
            text(preview.text).assertIsDisplayed()
            desc(str(R.string.history_loading)).assertDoesNotExist()
            unmergedTag(row).assertDoesNotExist()
            if (target != null) onIdle { assertFalse(target.positioned) }
        } finally {
            history.complete(Unit)
            actions.release.countDown()
        }
        if (target != null) waitIdle { target.positioned }
        awaitMatch(hasTestTag(row), useUnmergedTree = true).assertIsDisplayed()
        assertEquals(1, actions.classifications.get())
    }

    @Test
    fun aNewAnswerInTheSameTurnKeepsTheVisibleBodyUntilTheNewOneIsReady() {
        val first = testHistoryEvent(eventId(1), 1, payload = """{"content":"First reply"}""")
        val body = "[Guide](https://example.org/guide) " + "Long reply. ".repeat(1600)
        val answer = testHistoryEvent(eventId(2), 2, payload = """{"content":"$body"}""")
        val service = IsolatedConversationService(listOf(first))
        val model = createIsolatedModel(service)
        val target = ConversationFindTarget(answer.id, null)
        var link by mutableStateOf<ConversationLinkPosition?>(null)
        val actions = HeldReplyLinks(compose.runOnUiThread { Thread.currentThread() })
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.setOkouContent {
                CompositionLocalProvider(
                    LocalReplyMarkdownCache provides rememberReplyMarkdownCache(model),
                ) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        linkPosition = link,
                        onLink = { _, _ -> },
                        externalActions = actions,
                    )
                }
            }
            awaitLabel("First reply").assertIsDisplayed()
            onIdle {
                service.events += answer
                model.open(testConfirmedChat(), refreshIfSame = true)
                link = ConversationLinkPosition(destination = target)
            }
            waitIdle("off-main reply formatting to start", 5_000) {
                actions.entered.isCompleted
            }
            text("First reply").assertIsDisplayed()
            unmergedTag("message_${answer.id}").assertDoesNotExist()
            onIdle { assertFalse(target.positioned) }
        } finally {
            actions.release.countDown()
        }
        waitIdle { target.positioned }
        unmergedTag("message_${answer.id}").assertIsDisplayed()
        assertEquals(1, actions.classifications.get())
    }
}

internal class ConversationDisclosureTest : IsolatedConversationFixture() {
    @Test
    fun openingTheSummarySharesTheOptionsParseOfAFoldedReply() =
        expandWithAnotherStep(linked = false, check = StepCheck.InFlight)

    @Test
    fun aJumpToOneStepSharesTheOptionsParseOfAnotherStep() =
        expandWithAnotherStep(linked = true, check = StepCheck.InFlight)

    @Test
    fun openingTheSummaryKeepsACachedStepWhenTheFirstStepMisses() =
        expandWithAnotherStep(linked = false, check = StepCheck.SecondCached)

    @Test
    fun jumpingToTheFirstStepReusesTheCachedSecondStep() =
        expandWithAnotherStep(linked = true, check = StepCheck.SecondCached)

    @Test
    fun openingTheSummaryKeepsTheCachedFirstStepWhileWaitingForTheSecond() =
        expandWithAnotherStep(linked = false, check = StepCheck.FirstCached)

    @Test
    fun jumpingToThePendingSecondStepKeepsTheVisibleAnswerAndCachedFirstStep() =
        expandWithAnotherStep(linked = true, check = StepCheck.FirstCached)

    private enum class StepCheck {
        InFlight,
        SecondCached,
        FirstCached,
    }

    private fun expandWithAnotherStep(linked: Boolean, check: StepCheck) {
        val jumpToSecond = linked && check == StepCheck.FirstCached
        val firstText =
            if (check == StepCheck.FirstCached)
                "First step\n\n[First](https://example.org/options/first)"
            else "First step"
        val first =
            testHistoryEvent(eventId(2), 2, payload = """{"content":${JsonPrimitive(firstText)}}""")
        val guideUrl = "https://example.org/options"
        val body = "[Guide]($guideUrl) " + "Earlier work. ".repeat(1200)
        // Check the long answer first. Caching the first step then evicts the visible answer.
        val answer =
            if (jumpToSecond)
                "[Answer](https://example.org/options/answer) " +
                    "Long answer. ".repeat(1300) +
                    "\n\nEnd of answer"
            else "Short answer"
        val events =
            listOf(
                testHistoryEvent(
                    eventId(1),
                    1,
                    type = "input.prompt",
                    payload = promptPayload("Question"),
                ),
                first,
                testHistoryEvent(eventId(3), 3, payload = """{"content":"$body"}"""),
                testHistoryEvent(
                    eventId(4),
                    4,
                    payload = """{"content":${JsonPrimitive(answer)}}""",
                ),
                testHistoryEvent(eventId(5), 5, type = "run.completed", payload = "null"),
            )
        val model = createIsolatedModel(IsolatedConversationService(events))
        // Only one layout fits. Finishing the worker evicts any cached first step.
        val cache = ReplyMarkdownCache(maxEntries = 1)
        val actions = HeldReplyLinks(compose.runOnUiThread { Thread.currentThread() }, guideUrl)
        val firstKey =
            linkRendering(actions).key(ConversationMessage(testReply(firstText, id = first.id)))
        val target = ConversationFindTarget(if (jumpToSecond) eventId(3) else first.id, "0")
        val visibleAnswer = if (jumpToSecond) "End of answer" else "Short answer"
        var link by mutableStateOf<ConversationLinkPosition?>(null)
        try {
            compose.runOnUiThread { model.open(testConfirmedChat()) }
            compose.setOkouContent {
                CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                    ConversationRoute(
                        model,
                        CHAT_PERSONAL,
                        EmptyConversationThreadState,
                        linkPosition = link,
                        onLink = { _, _ -> },
                        onFollowup = {},
                        externalActions = actions,
                    )
                }
            }
            waitIdle("Options to start checking the second step", 5_000) {
                actions.entered.isCompleted
            }
            awaitLabel(visibleAnswer).assertIsDisplayed()
            if (check == StepCheck.FirstCached) onIdle { assertNotNull(cache.get(firstKey)) }
            if (check == StepCheck.SecondCached) {
                val step = testReply(body, id = eventId(3))
                val input = linkRendering(actions).key(ConversationMessage(step))
                actions.release.countDown()
                waitIdle("Options to cache the second step") { cache.get(input) != null }
            }
            if (linked) onIdle { link = ConversationLinkPosition(destination = target) }
            else tag("conversation_reply_summary").performClick()
            if (check != StepCheck.SecondCached) {
                text(visibleAnswer).assertIsDisplayed()
                text("First step").assertDoesNotExist()
                if (linked) onIdle { assertFalse(target.positioned) }
            }
        } finally {
            actions.release.countDown()
        }
        if (linked) waitIdle { target.positioned }
        val second = unmergedTag("message_${eventId(3)}")
        if (jumpToSecond) {
            second.assertIsDisplayed()
            text("First step").assertExists()
        } else {
            awaitLabel("First step").assertIsDisplayed()
            second.assertExists()
        }
        if (check == StepCheck.FirstCached) {
            // The mounted step no longer holds the evicted layout for another opening.
            onIdle { assertNull(cache.firstLayout(firstKey, CHAT_PERSONAL)) }
        }
        val expectedLinks = listOf(firstText, body, answer).count { "https://" in it }
        assertEquals(expectedLinks, actions.classifications.get())
    }
}

private fun linkRendering(actions: ConversationExternalActions) =
    ReplyRendering(
        context = ConversationActionContext(CHAT_PERSONAL),
        interactiveLinks = true,
        showCode = false,
        artifactCards = false,
        inlineImages = false,
        timeFormat = null,
        parser = null,
        actions = actions,
    )

private class HeldReplyLinks(private val main: Thread, private val holdUrl: String? = null) :
    ConversationExternalActions {
    val classifications = AtomicInteger()
    val entered = CompletableDeferred<Unit>()
    val release = CountDownLatch(1)
    override val cacheKey: Any
        get() = this

    override fun classifyUrl(
        destination: PlatformUrlCandidate,
        context: ConversationActionContext,
    ): ConversationActionBlock? {
        check(Thread.currentThread() !== main) {
            "Opening the reply parsed the link again on Main"
        }
        classifications.incrementAndGet()
        if (holdUrl == null || destination.value == holdUrl) {
            entered.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
        }
        return null
    }

    @Composable
    override fun Card(
        action: ConversationActionBlock.External,
        messageBlock: String,
        focusPrefix: String,
        links: ConversationLinkActions?,
        modifier: Modifier,
        inlineText: @Composable () -> Unit,
    ) = inlineText()
}

internal class ConversationBoundaryIsolationTest : IsolatedConversationFixture() {
    @Test
    fun retryLoadsMissingHistoryWithoutHidingThePendingMessage() {
        val service = TestHistoryService(rowsRead = { _, _ -> throw httpError(400) })
        // The retry can fail again before Compose draws a loading frame.
        val model = createIsolatedModel(service, dispatcher = Dispatchers.Main.immediate)
        val feedback = SnackbarHostState()
        val pending =
            ConversationLocalMessage(
                eventId(2),
                "Pending message",
                ConversationLocalMessageDisposition.Pending,
            )
        compose.setOkouContent {
            ConversationRoute(
                model,
                CHAT_PERSONAL,
                EmptyConversationThreadState,
                localMessages = listOf(pending),
                feedback = feedback,
            )
        }
        compose.runOnUiThread { model.open(testConfirmedChat()) }
        awaitLabel(str(R.string.history_failed)).assertIsDisplayed()
        text(pending.text).assertIsDisplayed()

        text(str(UiR.string.recovery_retry)).performClick()
        text(str(R.string.history_failed)).assertIsDisplayed()
        text(pending.text).assertIsDisplayed()

        onIdle {
            service.rowsRead = singlePageRowsRead {
                testHistoryEvent(eventId(1), 1, payload = """{"content":"Saved reply"}""")
            }
        }
        text(str(UiR.string.recovery_retry)).performClick()
        awaitLabel("Saved reply").assertIsDisplayed()
        text(pending.text).assertIsDisplayed()
        text(str(R.string.history_failed)).assertDoesNotExist()
    }

    @Test
    fun retryOpensASearchResultBeyondTheVisibleHistory() {
        val prompt =
            testHistoryEvent(
                eventId(1),
                1,
                type = "input.prompt",
                payload = promptPayload("Earlier message"),
            )
        val service = TestHistoryService(rowsRead = singlePageRowsRead { prompt })
        val model = createIsolatedModel(service, dispatcher = Dispatchers.Main.immediate)
        val feedback = SnackbarHostState()
        var anchor by mutableStateOf<SearchMessageAnchor?>(null)
        var found = false
        compose.setOkouContent {
            ConversationRoute(
                model,
                CHAT_PERSONAL,
                EmptyConversationThreadState,
                feedback = feedback,
                searchMessageAnchor = anchor,
                onSearchMessageResolved = { _, resolved ->
                    found = resolved
                    anchor = null
                },
            )
        }
        onIdle { model.open(testConfirmedChat()) }
        awaitLabel("Earlier message").assertIsDisplayed()

        onIdle {
            service.rowsRead = { _, _ -> throw httpError(400) }
            anchor = SearchMessageAnchor(2, null)
        }
        awaitLabel(str(R.string.history_failed)).assertIsDisplayed()
        text(str(R.string.conversation_find_unavailable)).assertDoesNotExist()
        text("Earlier message").assertIsDisplayed()

        val reply = testHistoryEvent(eventId(2), 2, payload = """{"content":"Matched reply"}""")
        onIdle {
            service.rowsRead = { _, cursor ->
                if (cursor.seqId == 1L) historyPage(reply) else emptyHistoryPage(cursor)
            }
        }
        text(str(UiR.string.recovery_retry)).performClick()
        waitIdle { found }
        text("Matched reply").assertIsDisplayed()
        text(str(R.string.history_failed)).assertDoesNotExist()
        text(str(R.string.conversation_find_unavailable)).assertDoesNotExist()
    }

    @Test
    fun retryPositionsANotificationRunBeyondTheVisibleHistory() =
        retryNotificationRun(duringShare = false)

    @Test
    fun aNotificationRunThatLoadsDuringShareSelectionJumpsAfterReturning() =
        retryNotificationRun(duringShare = true)

    private fun retryNotificationRun(duringShare: Boolean) {
        val earlier =
            testHistoryEvent(
                eventId(1),
                1,
                type = "input.prompt",
                payload = promptPayload("Earlier message"),
                run = eventId(50),
            )
        val service = TestHistoryService(rowsRead = singlePageRowsRead { earlier })
        val model = createIsolatedModel(service, dispatcher = Dispatchers.Main.immediate)
        val feedback = SnackbarHostState()
        val target = ConversationFindTarget(HISTORY_RUN, null, isRun = true)
        var position by mutableStateOf<ConversationLinkPosition?>(null)
        var share by mutableStateOf<ConversationShareVisit?>(null)
        var unavailable = false
        compose.setOkouContent {
            ConversationRoute(
                model,
                CHAT_PERSONAL,
                EmptyConversationThreadState,
                feedback = feedback,
                linkPosition = position,
                shareVisit = share,
                onNotificationRunUnavailable = { unavailable = true },
            )
        }
        onIdle { model.open(testConfirmedChat()) }
        awaitLabel("Earlier message").assertIsDisplayed()
        onIdle {
            service.rowsRead = { _, _ -> throw httpError(400) }
            model.open(testConfirmedChat(), refreshIfSame = true)
            position = ConversationLinkPosition(destination = target)
        }
        awaitLabel(str(R.string.history_failed)).assertIsDisplayed()
        text("Earlier message").assertIsDisplayed()
        assertFalse(target.positioned)
        assertFalse(unavailable)

        val reply = testHistoryEvent(eventId(2), 2, payload = """{"content":"Notified reply"}""")
        val release = CompletableDeferred<Unit>()
        onIdle {
            service.rowsRead = { _, cursor ->
                if (duringShare) release.await()
                if (cursor.seqId == 1L) historyPage(reply) else emptyHistoryPage(cursor)
            }
        }
        text(str(UiR.string.recovery_retry)).performClick()
        if (duringShare) {
            val visit =
                ConversationShareVisit(
                    CHAT_PERSONAL,
                    ConversationSharingTest.ShareService(),
                    scope,
                    history = { model.uiState.value.transcript },
                    authorized = { true },
                    onSessionFailure = { throw it },
                    onCreated = {},
                )
            onIdle {
                share = visit
                visit.prepare()
            }
            waitIdle { visit.state.value.canChoose }
            assertEquals(1, visit.state.value.rows.size)
            onIdle { release.complete(Unit) }
            waitIdle { model.uiState.value.phase == HistoryPhase.Ready }
            text("Notified reply").assertDoesNotExist()
            assertFalse(target.positioned)
            onIdle {
                visit.close()
                share = null
            }
        }
        waitIdle { target.positioned }
        text("Notified reply").assertIsDisplayed()
        onIdle {
            service.rowsRead = { _, _ -> throw httpError(400) }
            model.refresh()
        }
        waitIdle { model.uiState.value.phase == HistoryPhase.Failed }
        text("Notified reply").assertIsDisplayed()
        text(str(R.string.history_failed)).assertDoesNotExist()
        assertFalse(unavailable)
    }

    @Test
    fun missingSearchAndNotificationTargetsResolveOnlyAfterHistoryCatchesUp() {
        val earlier = testHistoryEvent(eventId(1), 1, payload = """{"content":"Earlier reply"}""")
        val service = TestHistoryService(rowsRead = singlePageRowsRead { earlier })
        val model = createIsolatedModel(service, dispatcher = Dispatchers.Main.immediate)
        val feedback = SnackbarHostState()
        var search by mutableStateOf<SearchMessageAnchor?>(null)
        var notification by mutableStateOf<ConversationLinkPosition?>(null)
        val results = mutableListOf<String>()
        compose.setOkouContent {
            ConversationRoute(
                model,
                CHAT_PERSONAL,
                EmptyConversationThreadState,
                feedback = feedback,
                searchMessageAnchor = search,
                onSearchMessageResolved = { _, found ->
                    results.add(if (found) "found" else "missing message")
                    search = null
                },
                linkPosition = notification,
                onNotificationRunUnavailable = {
                    results.add("missing run")
                    notification = null
                },
            )
        }
        onIdle { model.open(testConfirmedChat()) }
        awaitLabel("Earlier reply").assertIsDisplayed()
        onIdle {
            service.rowsRead = { _, _ -> throw httpError(400) }
            search = SearchMessageAnchor(2, null)
        }
        val retry = str(UiR.string.recovery_retry)
        awaitLabel(retry).assertIsDisplayed()
        assertTrue(results.isEmpty())
        onIdle { service.rowsRead = { _, cursor -> emptyHistoryPage(cursor) } }
        text(retry).performClick()
        waitIdle { results.isNotEmpty() }
        assertEquals(listOf("missing message"), results)

        onIdle {
            service.rowsRead = { _, _ -> throw httpError(400) }
            model.open(testConfirmedChat(), refreshIfSame = true)
            notification =
                ConversationLinkPosition(
                    destination = ConversationFindTarget(eventId(51), null, isRun = true),
                )
        }
        awaitLabel(retry).assertIsDisplayed()
        assertEquals(listOf("missing message"), results)
        onIdle { service.rowsRead = { _, cursor -> emptyHistoryPage(cursor) } }
        text(retry).performClick()
        waitIdle { results.size == 2 }
        text("Earlier reply").assertIsDisplayed()
        text(retry).assertDoesNotExist()
        assertEquals(listOf("missing message", "missing run"), results)
    }

    @Test
    fun pendingAndRejectedLocalMessagesDeduplicateByEventIdAndRetryOnlyWhenInteractive() {
        val localId = eventId(10)
        val service = IsolatedConversationService(initialEvents = emptyList())
        val model = createIsolatedModel(service)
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
    fun stoppedRunKeepsUnsavedOutputUntilTheTextIsConfirmed() {
        val prompt =
            testHistoryEvent(
                eventId(1),
                1,
                type = "input.prompt",
                payload = promptPayload("Start writing"),
            )
        val service = IsolatedConversationService(listOf(prompt))
        val model = createIsolatedModel(service)
        compose.setOkouContent {
            ConversationRoute(model, CHAT_PERSONAL, EmptyConversationThreadState)
        }
        onIdle { model.open(testConfirmedChat()) }
        waitIdle { model.output.target.value != null }
        onIdle {
            val target = checkNotNull(model.output.target.value)
            val delta =
                SessionOutputDelta(
                    CHAT_PERSONAL,
                    HISTORY_RUN,
                    eventId(2),
                    "part",
                    CHAT_DATE,
                    0,
                    "Partial reply",
                )
            model.output.receive(target, RunOutputSignal.Delta(delta))
            service.events +=
                testHistoryEvent(eventId(3), 3, type = "run.cancelled", payload = "null")
            model.invalidate()
        }
        waitIdle { model.uiState.value.transcript?.execution == HistoryExecution.Cancelled }
        awaitLabel("Partial reply").assertIsDisplayed()

        onIdle {
            service.events +=
                testHistoryEvent(eventId(2), 4, payload = """{"content":"Saved reply"}""")
            model.invalidate()
        }
        awaitLabel("Saved reply").assertIsDisplayed()
        text("Partial reply").assertDoesNotExist()
    }
}

/**
 * Verifies conversation-owned route, toolbar, local preview, and run-control behaviors using only
 * conversation boundary types (zero chat-list or composer models, UI state, resources, or sibling
 * test fixtures).
 */
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h892dp")
internal abstract class IsolatedConversationFixture : ActivityComposeFixture() {
    private val ownerJob = SupervisorJob()
    protected val scope = CoroutineScope(ownerJob + Dispatchers.Main.immediate)
    private var historyModel: ConversationHistoryModel? = null

    @After
    fun close() {
        runAllCleanups(
            {
                compose.runOnUiThread {
                    historyModel?.close()
                    ownerJob.cancel()
                }
            },
            {
                compose.waitUntil("isolated conversation owners to finish", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    ownerJob.isCompleted
                }
            },
        )
    }

    protected fun createIsolatedModel(
        service: ConversationHistoryService,
        dispatcher: CoroutineDispatcher = Dispatchers.Default,
        markRead: suspend (String, HistoryConfirmation) -> Boolean = { _, _ -> true },
        canConfirmCachedRead: (String, HistoryConfirmation) -> Boolean = { _, _ -> false },
        allowCreditAdvice: Boolean = true,
        cache: ConversationHistoryCache = FakeConversationHistoryCache(),
    ): ConversationHistoryModel {
        val model = compose.runOnUiThread {
            ConversationHistoryModel(
                service = service,
                cache = cache,
                parentScope = scope,
                dispatcher = dispatcher,
                authorized = { true },
                onFailure = { throw AssertionError(it) },
                onRead = {},
                markRead = markRead,
                canConfirmCachedRead = canConfirmCachedRead,
                allowCreditAdvice = allowCreditAdvice,
            )
        }
        historyModel = model
        return model
    }

    protected fun str(id: Int): String = compose.activity.getString(id)

    protected fun eventId(sequence: Int) =
        "bbbbbbbb-bbbb-4bbb-8bbb-${sequence.toString().padStart(12, '0')}"

    protected fun promptPayload(text: String) =
        """{"userMessage":{"version":1,"parts":[{"type":"text","text":"$text"}]}}"""

    protected class IsolatedConversationService(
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
