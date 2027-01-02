package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.test.assertIsDisplayed
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

private val rendering =
    ReplyRendering(
        context = ConversationActionContext(CHAT_PERSONAL, chatFormsEnabled = true),
        interactiveLinks = false,
        showCode = false,
        artifactCards = false,
        inlineImages = false,
        timeFormat = null,
        parser = null,
        actions = null,
    )

private fun parsed(message: HistoryMessage) =
    ReplyMarkdown(
        message.blocks,
        interactiveLinks = false,
        actionContext = rendering.context,
        artifactCards = false,
        inlineImages = false,
        messageId = message.id,
    )

internal class ReplyMarkdownLoadTest {
    private val answer = testReply(PlanOptionsFence)
    private val answerKey = rendering.key(ConversationMessage(answer))

    private fun CoroutineScope.startReaders(
        cache: ReplyMarkdownCache,
        afterFirstLoad: () -> Unit = {},
    ): Pair<Deferred<ReplyMarkdown>, Deferred<ReplyMarkdown>> {
        // Enter both loads on the test dispatcher before the worker can finish.
        val release = CountDownLatch(1)
        try {
            val first =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache
                        .load(answerKey) {
                            check(release.await(5, TimeUnit.SECONDS))
                            parsed(answer)
                        }
                        .also { afterFirstLoad() }
                }
            val second =
                async(start = CoroutineStart.UNDISPATCHED) {
                    cache.load(answerKey) { parsed(answer) }
                }
            return first to second
        } finally {
            release.countDown()
        }
    }

    @Test
    fun concurrentReadersShareAnAnswerThatExceedsTheCacheBudget() = runTest {
        val cache = ReplyMarkdownCache(maxSourceChars = PlanOptionsFence.length - 1)
        val (first, second) = startReaders(cache)
        val layout = second.await()
        assertSame(first.await(), layout)
        assertTrue(layout.hasOptionsCard())
        assertNull(cache.get(answerKey))
    }

    @Test
    fun aWaitingReaderKeepsTheAnswerWhenAnotherRowDisplacesIt() = runTest {
        val cache = ReplyMarkdownCache(maxEntries = 1)
        val row = testReply("Earlier step", id = "step")
        val step = rendering.key(ConversationMessage(row))
        val (first, second) = startReaders(cache) { cache.put(step, parsed(row)) }
        assertSame(first.await(), second.await())
        assertNull(cache.get(answerKey))
        assertNotNull(cache.get(step))
    }

    @Test
    fun aWaitingReaderTakesOverWhenTheFirstReaderLeaves() = runTest {
        val cache = ReplyMarkdownCache()
        val (first, second) = startReaders(cache)
        first.cancel()
        val layout = second.await()
        assertTrue(layout.hasOptionsCard())
        assertSame(layout, cache.get(answerKey))
    }

    @Test
    fun aWaitingReaderCannotRepopulateAnEvictedChat() = runTest {
        val cache = ReplyMarkdownCache()
        val (first, second) = startReaders(cache)
        cache.evictThreads(setOf(CHAT_PERSONAL))
        joinAll(first, second)
        assertTrue(second.isCancelled)
        assertNull(cache.get(answerKey))
    }
}

internal class ReplyPreparationTest : LongReplyFixture() {
    @Test
    fun restoredReplyOpensAtTheSameOffsetOnAMissAndAHit() {
        val cache = ReplyMarkdownCache()
        val entry = ConversationMessage(testReply(mixedReply(48)))
        var visit by mutableIntStateOf(1)
        val waiting = mutableListOf<Int>()
        compose.setOkouContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                key(visit) {
                    val opening = rememberOpeningReply(entry, rendering.copy(context = null))
                    if (opening == null) {
                        SideEffect { waiting += visit }
                    } else {
                        CompositionLocalProvider(LocalOpeningReply provides opening) {
                            Timeline(entry, remember { LazyListState(1, 8) })
                        }
                    }
                }
            }
        }
        val end = awaitLabel("End of reply")
        val first = end.assertIsDisplayed().bounds()
        onIdle { visit++ }
        assertEquals(first, end.assertIsDisplayed().bounds())
        assertEquals(listOf(1), waiting.distinct())
    }

    @Test
    fun aFoldedJumpKeepsTheAnswerAndOnlyPreparesTheRequestedStepThatFits() {
        val source = "Earlier work. ".repeat(1200)
        val other = testReply(source, id = "other")
        val step = testReply(source, id = "step")
        val entry = ConversationMessage(listOf(testReply("Done.")), listOf(other, step))
        val config = rendering.copy(artifactCards = true)
        // The answer includes both steps for artifact discovery. The jump needs one more body.
        val needed = 3 * source.length + "Done.".length
        val tight = ReplyMarkdownCache(maxSourceChars = needed - 1)
        val exact = ReplyMarkdownCache(maxSourceChars = needed)
        val stepOnly = ReplyMarkdownCache(maxEntries = 1, maxSourceChars = source.length)
        var active by mutableStateOf(tight)
        var ready: ReplyMarkdownCache? = null
        compose.setContent {
            val cache = active
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                if (rememberOpeningReply(entry, config, step) != null) {
                    SideEffect { ready = cache }
                }
            }
        }
        val answer = config.key(entry)
        val target = config.key(entry, step)
        waitIdle("the answer is ready within the smaller budget") { ready === tight }
        onIdle {
            assertNotNull(tight.get(answer))
            assertNull(tight.get(target))
            active = exact
        }
        waitIdle("the answer and linked step are both ready") { ready === exact }
        onIdle {
            assertNotNull(exact.get(answer))
            assertNotNull(exact.get(target))
            assertNull(exact.get(config.key(entry, other)))
            active = stepOnly
        }
        waitIdle("the step fits even though the answer alone exceeds the budget") {
            ready === stepOnly
        }
        onIdle {
            assertNull(stepOnly.get(answer))
            assertNotNull(stepOnly.get(target))
        }
    }

    @Test
    fun abandoningAJumpReleasesACompletedStepOutsideTheLru() =
        reopenStepAfterInvalidation(revoke = false)

    @Test
    fun losingAndRegainingAccessCannotRestoreAnUnmountedStep() =
        reopenStepAfterInvalidation(revoke = true)

    private fun reopenStepAfterInvalidation(revoke: Boolean) {
        val cache = ReplyMarkdownCache(maxEntries = 1)
        val step = testReply(PlanOptionsFence, id = "step")
        val entry = ConversationMessage(listOf(testReply("Done.")), listOf(step))
        val stepKey = rendering.key(entry, step)
        val ready = parsed(step)
        cache.put(stepKey, ready)
        var target by mutableStateOf<HistoryMessage?>(step)
        var expanded by mutableStateOf(false)
        var shown: ReplyMarkdown? = null
        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                val opening = checkNotNull(rememberOpeningReply(entry, rendering, target))
                if (expanded) {
                    CompositionLocalProvider(LocalOpeningReply provides opening) {
                        val (layout, _) =
                            rememberReplyMarkdown(
                                step.id,
                                step.blocks,
                                emptyList(),
                                artifacts = null,
                                interactiveLinks = false,
                                showCode = false,
                                requireUrlTerminator = false,
                                actionContext = rendering.context,
                                beforeParsedLayout = null,
                            )
                        SideEffect { shown = layout }
                    }
                }
            }
        }
        onIdle {
            cache.put(rendering.key(entry), parsed(entry.message))
            assertNull(cache.get(stepKey))
            if (revoke) cache.evictThreads(setOf(CHAT_PERSONAL)) else target = null
        }
        onIdle {
            target = step
            expanded = true
        }
        onIdle {
            assertNotSame(ready, shown)
            assertTrue(checkNotNull(shown).hasOptionsCard())
            assertSame(shown, cache.get(stepKey))
        }
    }

    @Test
    fun aPreparedAnswerCannotRestoreOptionsAfterFormsChangeOrSurviveItsFirstMount() {
        val cache = ReplyMarkdownCache(maxEntries = 1)
        val entry = ConversationMessage(testReply(PlanOptionsFence))
        val ready = parsed(entry.message)
        cache.put(rendering.key(entry), ready)
        var forms by mutableStateOf(false)
        var shown: ReplyMarkdown? = null
        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                val opening = checkNotNull(rememberOpeningReply(entry, rendering))
                CompositionLocalProvider(LocalOpeningReply provides opening) {
                    key(forms) {
                        val (layout, _) =
                            rememberReplyMarkdown(
                                entry.message.id,
                                entry.message.blocks,
                                emptyList(),
                                artifacts = null,
                                interactiveLinks = false,
                                showCode = false,
                                requireUrlTerminator = false,
                                actionContext =
                                    ConversationActionContext(
                                        CHAT_PERSONAL,
                                        chatFormsEnabled = forms,
                                    ),
                                beforeParsedLayout = null,
                            )
                        SideEffect { shown = layout }
                    }
                }
            }
        }
        onIdle {
            assertTrue(ready.hasOptionsCard())
            assertFalse(checkNotNull(shown).hasOptionsCard())
            // The disabled version now occupies the only cache slot.
            assertNull(cache.get(rendering.key(entry)))
            forms = true
        }
        onIdle {
            assertTrue(checkNotNull(shown).hasOptionsCard())
            assertNotSame(ready, shown)
        }
    }

    @Test
    fun finishingAStreamReusesTheReadyBodyAndItsOptionsTogether() {
        val cache = ReplyMarkdownCache()
        val original = testReply("A **reply**", streaming = true)
        val final =
            original.copy(
                blocks = original.blocks + textBlocks(PlanOptionsFence),
                streaming = false,
            )
        val ready = parsed(final)
        cache.put(rendering.key(ConversationMessage(final)), ready)
        var message by mutableStateOf(original)
        var shown: ReplyMarkdown? = null
        val before = mutableListOf<List<HistoryBlock>>()
        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                val (layout, current) =
                    rememberReplyMarkdown(
                        message.id,
                        message.blocks,
                        emptyList(),
                        artifacts = null,
                        interactiveLinks = false,
                        showCode = false,
                        requireUrlTerminator = message.streaming,
                        actionContext = rendering.context,
                        beforeParsedLayout = { before += checkNotNull(shown).blocks },
                    )
                SideEffect {
                    shown = layout
                    if (current) assertEquals(!message.streaming, layout.hasOptionsCard())
                }
            }
        }
        onIdle {
            assertEquals(original.blocks, shown?.blocks)
            assertNull(cache.get(rendering.key(ConversationMessage(original))))
            message = final
        }
        waitIdle("the completed revision is displayed") { shown === ready }
        assertEquals(listOf(original.blocks), before)
    }

    @Test
    fun aVisibleOptionsAnswerSettlesTheCheckBeforeLoadingFoldedWork() =
        checkReadyCardAcrossVisits(folded = false)

    @Test
    fun aReadyFoldedCardSettlesTheCheckEvenWhenTheAnswerIsMissing() =
        checkReadyCardAcrossVisits(folded = true)

    private fun checkReadyCardAcrossVisits(folded: Boolean) {
        // Loading the other candidate would evict the layout supplied by the mounted row.
        val cache = ReplyMarkdownCache(maxEntries = 1)
        val card = testReply(PlanOptionsFence, id = "card")
        val link = testReply("[Guide](https://example.org/options)", id = "guide")
        val entry =
            if (folded) ConversationMessage(listOf(link), listOf(card))
            else ConversationMessage(listOf(card), listOf(link))
        val completion = ConversationCompletion(entry.key, null, reply = entry)
        val decisions = mutableListOf<Boolean?>()
        var visit by mutableIntStateOf(0)
        var shown: ReplyMarkdown? = null
        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                key(visit) {
                    val hasOptions = rememberHasOptions(completion, rendering)
                    val (layout, _) =
                        rememberReplyMarkdown(
                            card.id,
                            card.blocks,
                            entry.earlierFor(card),
                            artifacts = null,
                            interactiveLinks = false,
                            showCode = false,
                            requireUrlTerminator = false,
                            actionContext = rendering.context,
                            beforeParsedLayout = null,
                        )
                    SideEffect {
                        decisions += hasOptions
                        shown = layout
                    }
                }
            }
        }
        waitIdle("the mounted card settles the Options check") { decisions.lastOrNull() == true }
        val first = checkNotNull(shown)
        onIdle {
            assertTrue(first.hasOptionsCard())
            assertSame(first, cache.get(rendering.key(entry, card)))
            decisions.clear()
            visit++
        }
        onIdle {
            assertEquals(true, decisions.first())
            assertSame(first, shown)
        }
    }

    @Test
    fun onlyRenderedOptionsSuppressSuggestionsIncludingInFoldedWork() {
        val cache = ReplyMarkdownCache()
        var earlier by mutableStateOf("There are several options.")
        val latest = testReply("Done.")
        var answer: Boolean? = null
        compose.setContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                val completion =
                    ConversationCompletion(
                        latest.id,
                        null,
                        reply =
                            ConversationMessage(
                                listOf(latest),
                                listOf(testReply(earlier, id = "work")),
                            ),
                    )
                val hasOptions = rememberHasOptions(completion, rendering)
                SideEffect { answer = hasOptions }
            }
        }
        onIdle {
            assertEquals(false, answer)
            earlier =
                "Intro.\n\n".repeat(550) +
                    PlanOptionsFence.replace("okou-options", "okou-&#111;ptions")
        }
        waitIdle("the folded Options fence is resolved") { answer == true }
        onIdle { earlier = PlanOptionsFence.prependIndent("> ") }
        waitIdle("the quoted example is code") { answer == false }
    }

    @Test
    fun retiringTheChatWhileParsingCannotReplaceAnotherChatOrRepopulateItsCache() {
        val entered = CompletableDeferred<Unit>()
        val main = compose.runOnUiThread { Thread.currentThread() }
        val released = CountDownLatch(1)
        val finished = CompletableDeferred<Unit>()
        val parser =
            object : ConversationArtifactParser {
                override fun parseArtifact(
                    destination: String,
                ): MarkdownArtifactMatch<ReplyArtifact>? {
                    check(Thread.currentThread() !== main)
                    entered.complete(Unit)
                    try {
                        check(released.await(5, TimeUnit.SECONDS))
                    } finally {
                        finished.complete(Unit)
                    }
                    return null
                }
            }
        val source = "[Report](/artifacts/report)\n\n" + "Earlier work. ".repeat(1280)
        val previous =
            ConversationMessage(
                listOf(testReply("Private reply")),
                listOf(testReply(source, id = "work")),
            )
        val first = rendering.copy(artifactCards = true, parser = parser)
        val second = rendering.copy(context = ConversationActionContext(CHAT_IN_PROJECT))
        var switched by mutableStateOf(false)
        var denied = false
        val cache = ReplyMarkdownCache(isThreadUnavailable = { denied && it == CHAT_PERSONAL })
        val current = ConversationMessage(testReply("New chat"))
        try {
            compose.setOkouContent {
                CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                    val row = if (switched) current else previous
                    val config = if (switched) second else first
                    val opening = rememberOpeningReply(row, config)
                    if (opening != null) {
                        CompositionLocalProvider(LocalOpeningReply provides opening) {
                            ConversationMessageRow(row, actionContext = config.context)
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { entered.isCompleted }
            text("Private reply").assertDoesNotExist()
            onIdle {
                switched = true
                denied = true
                cache.evictThreads(setOf(CHAT_PERSONAL))
            }
            text("New chat").assertIsDisplayed()
            onIdle { denied = false }
        } finally {
            released.countDown()
        }
        compose.waitUntil(5_000) { finished.isCompleted }
        onIdle {
            assertNull(cache.get(first.key(previous)))
        }
        text("New chat").assertIsDisplayed()
        text("Private reply").assertDoesNotExist()
    }
}
