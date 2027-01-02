package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.R
import ai.okou.android.artifacts.*
import ai.okou.android.artifacts.ArtifactPreviewVisit as Visit
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import java.util.Locale
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h1000dp")
internal class ReplyPreviewTest : ActivityComposeFixture() {
    private var opened: Pair<Visit, String>? = null
    private var replies by mutableStateOf(emptyList<HistoryMessage>())
    private var restoreKey by mutableStateOf<String?>(null)
    private var clock by mutableStateOf(MarkdownTimeFormat(Locale.US, "UTC", "h:mm a"))
    private var linkRestoreKey by mutableStateOf<String?>(null)

    @Test
    fun uniqueFooterFollowsBodyWhileExpandedEarlierReplyKeepsItsOwnTable() {
        val earlierClip = "/artifacts/hidden0001.mp4"
        val footer = "/artifacts/detail0001.pdf"
        val chart = "/artifacts/frames0001.png"
        val earlier = "| Result |\n| --- |\n| [Clip]($earlierClip) |\n\n[Details]($footer)"
        withReply(earlier, "[Frames]($chart)") {
            text("Details").clickAndExpect { awaitVisit(listOf(chart, footer), 1) }
            tag("conversation_reply_summary").performClick()
            text("Clip").performFirstLinkClick()
            awaitVisit(listOf(earlierClip, footer), 0)
        }
    }

    /** The result card named [name]; a picture or video tile carries its name unseen. */
    private fun card(name: String) =
        node((hasText(name) or hasContentDescription("Preview $name")) and hasClickAction())

    private fun tapClipAndAppend(next: HistoryMessage) {
        val opener = card("Clip").fetchSemanticsNode()
        val tap = checkNotNull(opener.config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            assertTrue(tap())
            replies += next
        }
    }

    @Test
    fun tapsOnTheClipSurviveBothTheWorkflowSaveAndItsConfirmation() {
        val chart = "/artifacts/frames0001.png"
        val clip = "/artifacts/recording1.mp3"
        val saved = projectEvents(recapEvent(3, run = "run")).messages.single()
        withReply("Preparing", "[Frames]($chart) [Clip]($clip)") {
            tapClipAndAppend(saved)
            assertDisplayed("Morning digest")
            val (_, bodyKey) = awaitVisit(listOf(chart, clip), 1)
            assertEquals("latest", imageFocusReply(bodyKey))
            tapClipAndAppend(reply("final", "Saved"))
            assertDisplayed("Saved")
            val (_, footerKey) = awaitVisit(listOf(chart, clip), 1)
            assertEquals("earlier", artifactCardFocusTurn(footerKey))
        }
    }

    @Test
    @KeyboardInput
    fun returningAfterANewerReplyFocusesTheFirstOccurrenceInTheFooter() {
        val pdf = "/artifacts/aaaaaaaaaa.pdf"
        withReply("[First page]($pdf#page=1)", "[Appendix]($pdf#page=2)") {
            card("Appendix").focus().assertIsFocused().press(Key.Enter)
            val (_, key) = awaitVisit(listOf("$pdf#page=2"), 0)
            compose.runOnIdle { replies += reply("final", "Saved") }
            assertDisplayed("Saved", "First page")
            compose.runOnIdle { restoreKey = key }
            card("First page").assertIsFocused()
            assertNull(restoreKey)
        }
    }

    @Test
    fun repeatedTextLinkOpensItsOwnFragmentAtTheFirstCardPosition() {
        val pdf = "/artifacts/aaaaaaaaaa.pdf"
        val notes = "/artifacts/bbbbbbbbbb.md"
        withReply("Preparing", "[Start]($pdf#page=1) [Notes]($notes) [Appendix]($pdf#page=3)") {
            partialText("Appendix").performFirstLinkClick()
            val (visit, key) = awaitVisit(listOf("$pdf#page=3", notes), 0)
            assertEquals("Appendix", visit.entries.first().description)
            assertEquals(ArtifactKind.Pdf, visit.entries.first().item?.kind)
            assertTrue(key.startsWith("link/latest/"))
        }
    }

    @Test
    fun escapedDestinationsKeepDistinctInlineLinkLabels() {
        val clip = "&#47;artifacts/recording1.mp4"
        val chart = "&#47;artifacts/frames0001.png"
        withReply("Preparing", "[Clip]($clip) [Replay]($clip) [Frames]($chart) [Again]($clip)") {
            val paragraph = partialText("Again")
            val text = paragraph.textLayoutResult().layoutInput.text.text
            paragraph.performFirstLinkClick { text.substring(it.start, it.end) == "Again" }
            val (visit, _) =
                awaitVisit(listOf("/artifacts/recording1.mp4", "/artifacts/frames0001.png"), 0)
            assertEquals("Again", visit.entries.first().description)
        }
    }

    private fun withReply(
        earlier: String,
        latest: String,
        block: () -> Unit,
    ): Unit =
        ChatListApiFixture().use { api ->
            showReply(api, earlier, latest)
            block()
        }

    private fun reply(id: String, body: String) = testReply(body, id = id, runId = "run")

    private fun showReply(
        api: ChatListApiFixture,
        earlier: String,
        latest: String,
        streaming: Boolean = false,
    ) {
        replies =
            listOf(reply("earlier", earlier), reply("latest", latest).copy(streaming = streaming))
        compose.setContent {
            val scope = rememberCoroutineScope()
            val images = remember {
                InlineArtifactImages(api.service.artifacts, scope) { ArtifactProblem.Temporary }
            }
            CompositionLocalProvider(LocalMarkdownTimeFormat provides clock) {
                OkouTheme {
                    ConversationMessageRow(
                        conversationTurns(replies, emptySet()).messages.single(),
                        artifacts =
                            ChatArtifactActions(
                                    open = { _, _ -> error("Expected a reply preview") },
                                    restoreKey = restoreKey,
                                    restored = { restoreKey = null },
                                    threadId = "thread",
                                    images = images,
                                    openPreview = { visit, key -> opened = visit to key },
                                )
                                .toConversationPresentation(),
                        links =
                            ConversationLinkActions(
                                open = { _, _ -> error("Artifact left the reply") },
                                restoreKey = linkRestoreKey,
                                restored = { linkRestoreKey = null },
                            ),
                    )
                }
            }
        }
    }

    private fun awaitVisit(sources: List<String>, selected: Int): Pair<Visit, String> {
        waitIdle(5_000) { opened != null }
        val result = compose.runOnIdle { checkNotNull(opened).also { opened = null } }
        val visit = result.first
        assertEquals(sources, visit.entries.map { it.source })
        assertEquals(selected, visit.selectedIndex)
        assertEquals(R.string.artifact_scope_reply_content, visit.scopeTitleRes)
        return result
    }
}
