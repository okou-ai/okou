package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.HistoryMessage as Message
import android.content.ActivityNotFoundException
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.input.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h780dp")
internal class ConversationShareMessageTest : ContentComposeFixture() {
    @Test
    fun sharePreviewRendersOnlyAssistantVisualsAndRestoresSourceWhenUnavailable() {
        val html = "<p><strong>Roadmap</strong></p>"
        val example = "```html-preview\n<p>Example</p>\n```"
        val source =
            "Before\n\n```html-preview\n$html\n```\n\n[After](https://example.org)\n\n" +
                "```html\n<p>Code</p>\n```"
        val prompt = shareMessage("prompt", HistoryRole.User, textBlock(example), sourceSeqId = 1)
        val reply = testReply(source, runId = "run", sourceSeqId = 2)
        val history =
            HistoryTranscript(listOf(prompt, reply), HistoryExecution.Completed, workSteps = 0)
        var host by
            mutableStateOf<MarkdownHtmlPreviewHost?>(
                MarkdownHtmlPreviewHost { CompletableDeferred(true) },
            )
        ChatListApiFixture().use { api ->
            compose.setOkouContent {
                val scope = rememberCoroutineScope()
                val visit = remember {
                    ConversationShareVisit(
                        CHAT_PERSONAL,
                        api.service.conversationSharing,
                        scope,
                        { history },
                        { true },
                        { throw it },
                        {},
                        replyId = reply.id,
                    )
                }
                LaunchedEffect(visit) { visit.prepare() }
                CompositionLocalProvider(LocalMarkdownHtmlPreview provides host) {
                    ConversationShareSheet(visit, "Workspace", onDone = {})
                }
            }
            val list = "conversation_share_review_content"
            val preview = "conversation_html_preview"
            awaitTagNode(list).performScrollToKey(prompt.id)
            text(example).assertIsDisplayed()
            tag(list).performScrollToKey(reply.id)
            waitTag(preview)
            val visual = tag(preview).assertHasNoClickAction().bounds()
            assertTrue(text("Before").bounds().bottom <= visual.top)
            assertTrue(visual.bottom <= text("After").assertHasNoClickAction().bounds().top)
            assertDisplayedWithout(text("<p>Code</p>"), partialText(html))
            compose.runOnIdle { host = null }
            assertDisplayedWithout(text(html), tag(preview))
            compose.runOnIdle { host = MarkdownHtmlPreviewHost { CompletableDeferred(false) } }
            waitTag("conversation_code_card")
            assertDisplayedWithout(partialText(html), tag(preview))
        }
    }

    @Test
    fun liveNonLinkedMarkdownFallbackUnchangedWhenReadOnlyLabelsFalse() {
        val source =
            "Read [release notes](https://example.org/releases) and ![chart](https://example.org/chart.png)."
        val expected =
            "Read release notes (https://example.org/releases) and chart [https://example.org/chart.png]."
        compose.setOkouContent {
            HistoryMarkdown(
                source = source,
                style = MaterialTheme.typography.bodyLarge,
                artifacts = null,
                messageId = "live-non-linked",
                artifactTurnKey = "live-non-linked",
            )
        }
        text(expected).assertIsDisplayed()
    }

    @Test
    fun tappingDebugActionOpensCustomTabsAndReportsBrowserUnavailableOnFailure() {
        val browser = TestBrowser()
        var unavailableCount = 0
        compose.setContent {
            CompositionLocalProvider(
                LocalContext provides browser.launcher(),
                LocalConversationBrowserUnavailable provides { unavailableCount += 1 },
            ) {
                OkouTheme {
                    ConversationReplyActions(ResolvedTurnActions(debugRunId = SAMPLE_RUN_ID))
                }
            }
        }
        val button = node(hasContentDescription("More reply actions") and hasClickAction())
        button.assertDisplayedAndClick()
        text("View run logs").performClick()
        browser.assertCustomTab("https://debug.okou.ai/runs/$SAMPLE_RUN_ID")
        assertEquals(0, unavailableCount)
        compose.runOnIdle { browser.failure = ActivityNotFoundException("No browser") }
        clickThrough(button, text("View run logs"))
        assertEquals(1, unavailableCount)
    }

    private fun shareMessage(
        id: String,
        role: HistoryRole,
        vararg blocks: HistoryBlock,
        runId: String = "run",
        sourceSeqId: Long? = null,
        trigger: HistoryTrigger? = null,
    ) = Message(id, runId, role, blocks.toList(), sourceSeqId = sourceSeqId, trigger = trigger)

    private fun textBlock(text: String) = HistoryBlock(HistoryBlockKind.Text, text)

    private companion object {
        const val SAMPLE_RUN_ID = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
    }
}
