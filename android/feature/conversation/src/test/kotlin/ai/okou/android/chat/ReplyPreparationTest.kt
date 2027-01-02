package ai.okou.android.chat

import ai.okou.android.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.test.assertIsDisplayed
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test

internal class ReplyPreparationTest : LongReplyFixture() {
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

    @Test
    fun restoredReplyOpensAtTheSameOffsetOnAMissAndAHit() {
        val cache = ReplyMarkdownCache()
        val entry = ConversationMessage(testReply(mixedReply(14)))
        var visit by mutableIntStateOf(1)
        val waiting = mutableListOf<Int>()
        compose.setOkouContent {
            CompositionLocalProvider(LocalReplyMarkdownCache provides cache) {
                key(visit) {
                    if (preparingOpeningReply(entry, rendering.copy(context = null))) {
                        SideEffect { waiting += visit }
                    } else {
                        Timeline(entry, remember { LazyListState(1, 8) })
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
                        replies = listOf(testReply(earlier, id = "work"), latest),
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
        onIdle { assertEquals(false, answer) }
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
        val source = "[Report](/artifacts/report)\n\n" + "Earlier work. ".repeat(320)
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
                    if (!preparingOpeningReply(row, config)) {
                        ConversationMessageRow(row, actionContext = config.context)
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
            assertNull(cache.get(first.key(previous.message, previous.work)))
        }
        text("New chat").assertIsDisplayed()
        text("Private reply").assertDoesNotExist()
    }
}
