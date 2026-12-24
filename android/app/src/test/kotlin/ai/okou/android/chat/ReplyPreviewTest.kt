package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.artifacts.ArtifactPreviewVisit
import ai.okou.android.artifacts.ArtifactProblem
import ai.okou.android.artifacts.InlineArtifactImages
import ai.okou.android.artifacts.ViewerCountMode
import ai.okou.android.artifacts.externalMediaPreviewId
import ai.okou.android.withKeyboardInput
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotSelected
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h1000dp")
internal class ReplyPreviewTest : ActivityComposeFixture() {
    private var opened: Pair<ArtifactPreviewVisit, String>? = null
    private var replies by mutableStateOf(emptyList<HistoryMessage>())
    private var restoreKey by mutableStateOf<String?>(null)
    private var clock by mutableStateOf(MarkdownTimeFormat(Locale.US, "UTC", "h:mm a"))
    private var linkRestoreKey by mutableStateOf<String?>(null)

    @Test
    fun inlineReferencesOpenTheTappedPageWithItsOriginalDestination() {
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            val image = "/artifacts/${fixture.readyReference}#detail"
            val clip = "https://a.okou.io/abc1234567.mp4"
            showReply(
                api,
                "Preparing",
                "| Earlier |\n| --- |\n| [Original]($clip) |\n\n[Chart]($image) · [Replay]($clip)",
                mediaGalleryEnabled = true,
            )
            text("Chart · Replay").performFirstLinkClick()
            val pages = listOf(clip, image)
            assertEquals(ViewerCountMode.Visible, awaitVisit(pages, 1).first.countMode)
            text("Original").performFirstLinkClick()
            assertEquals(ViewerCountMode.Visible, awaitVisit(pages, 0).first.countMode)
        }
    }

    @Test
    fun galleryRestoresTheSelectedExplicitPreviewAfterTheViewerCloses() {
        ChatListApiFixture().use { api ->
            val fixture = InlineImageFixture(api).apply { install(earlier = false) }
            val image = "/artifacts/${fixture.readyReference}"
            val clip = "https://a.okou.io/abc1234567.mp4"
            showReply(
                api,
                "Preparing",
                "| Earlier |\n| --- |\n| [Original]($clip) |\n\n![Chart]($image)\n\n![Replay]($clip)",
                mediaGalleryEnabled = true,
            )
            val preview =
                SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected) and hasClickAction()
            awaitMatch(hasContentDescription("Chart") and preview).performClick()
            val pages = listOf(clip, image)
            assertEquals(ViewerCountMode.AccessibilityOnly, awaitVisit(pages, 1).first.countMode)

            node(hasContentDescription("Replay") and isNotSelected()).performClick()
            awaitMatch(hasContentDescription("Replay") and preview).performClick()
            // The explicit preview uses the external media ID. The table link retains its URL.
            val (visit, key) = awaitVisit(listOf(externalMediaPreviewId(clip), image), 0)
            assertEquals(ViewerCountMode.AccessibilityOnly, visit.countMode)
            assertEquals("Replay", visit.entries.first().description)
            assertTrue(visit.consumeInitialAutoPlay(0))
            node(hasContentDescription("Chart") and isNotSelected()).performClick()
            waitDesc("Media thumbnails, 1 of 2")
            compose.runOnIdle { restoreKey = key }
            waitDesc("Media thumbnails, 2 of 2")
            text("Original").performFirstLinkClick()
            assertEquals(ViewerCountMode.Visible, awaitVisit(pages, 0).first.countMode)
        }
    }

    @Test
    fun tableVideosBodyAndRepeatedFooterCardsOpenTheSameEightPagesAtTheTappedItem() {
        val clips = (1..6).map { "/artifacts/clip00000$it.mp4" }
        val chart = "/artifacts/frames0001.png"
        val archive = "/artifacts/bundle0001.zip"
        val earlier = "[Original](${clips[4]}) and [Fast](${clips[5]})"
        val latest =
            """
            | Recording | Playback |
            | --- | --- |
            | [A](${clips[0]}) | [B](${clips[1]}) |
            | [C](${clips[2]}) | [D](${clips[3]}) |
            | [E](${clips[4]}) | [F](${clips[5]}) |

            [Frames]($chart) · [Download]($archive) · [Run](https://example.org/run)
            """
                .trimIndent()
        val expected = clips + chart + archive
        ChatListApiFixture().use { api ->
            showReply(api, earlier, latest)
            card("Frames").performClick()
            val (images, imageKey) = awaitVisit(expected, 6)
            assertTrue(images.entries.take(6).all { it.isVideo })
            assertTrue(images.entries[6].isImage)
            assertEquals("latest", imageFocusReply(imageKey))
            text("F").performFirstLinkClick()
            val (table, linkKey) = awaitVisit(expected, 5)
            assertEquals("F", table.entries[5].description)
            assertFalse(table.consumeInitialAutoPlay(5))
            assertTrue(linkKey.startsWith("link/latest/"))
            card("Fast").performClick()
            val (footer, footerKey) = awaitVisit(expected, 5)
            assertEquals("Fast", footer.entries[5].description)
            assertEquals("earlier", artifactCardFocusTurn(footerKey))
        }
    }

    @Test
    fun repeatedTableLinksUseTheTappedDescriptionAndShareOnePage() {
        val clip = "/artifacts/recording1.mp4"
        val chart = "/artifacts/frames0001.png"
        val latest =
            """
            | Original | Alternate |
            | --- | --- |
            | [Original clip]($clip) | [Info](https://example.org) · [Replay]($clip) |

            At <time datetime="2026-02-02T18:30:00Z">start</time> [Frames]($chart) [Clip]($clip) [Again]($clip)
            """
                .trimIndent()
        withReply("Checking playback", latest) {
            text("Info · Replay").performFirstLinkClick { it.start > 0 }
            val (replay, replayKey) = awaitVisit(listOf(clip, chart), 0)
            assertEquals("Replay", replay.entries.first().description)
            text("Original clip").performFirstLinkClick()
            val (original, originalKey) = awaitVisit(listOf(clip, chart), 0)
            assertEquals("Original clip", original.entries.first().description)
            assertTrue(originalKey != replayKey)

            partialText("Again").performFirstLinkClick()
            val (afterCard, _) = awaitVisit(listOf(clip, chart), 0)
            assertEquals("Again", afterCard.entries.first().description)
        }
    }

    @Test
    fun uniqueFooterFollowsBodyWhileExpandedEarlierReplyKeepsItsOwnTable() {
        val earlierClip = "/artifacts/hidden0001.mp4"
        val footer = "/artifacts/detail0001.pdf"
        val chart = "/artifacts/frames0001.png"
        val earlier = "| Result |\n| --- |\n| [Clip]($earlierClip) |\n\n[Details]($footer)"
        withReply(earlier, "[Frames]($chart)") {
            text("Details").performClick()
            awaitVisit(listOf(chart, footer), 1)
            tag("conversation_reply_summary").performClick()
            text("Clip").performFirstLinkClick()
            awaitVisit(listOf(earlierClip, footer), 0)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun returningAfterANewReplyFocusesTheSameLinkWhenTextAroundACardRejoins() {
        val clip = "/artifacts/recording1.mp4"
        compose.withKeyboardInput(recreate = true) {
            withReply(
                "Preparing",
                "[Info](https://example.org) [Clip]($clip) [Replay]($clip)",
            ) {
                partialText("Replay").performFirstLinkClick()
                val (visit, key) = awaitVisit(listOf(clip), 0)
                assertEquals("Replay", visit.entries.single().description)
                compose.runOnIdle {
                    replies += reply("final", "Ready")
                    linkRestoreKey = key.removePrefix("link/")
                }
                assertRestoredLinkFocused(hasText("Info Clip Replay"), index = 1)
            }
        }
    }

    @Test
    fun newReplyRefocusesMovedCardWithoutExpandingEarlierMessages() = compose.withKeyboardInput {
        val clip = "/artifacts/recording1.mp4"
        val chart = "/artifacts/frames0001.png"
        ChatListApiFixture().use { api ->
            showReply(api, "Preparing", "[Frames]($chart) [Clip]($clip)")
            card("Clip").performClick()
            val (_, key) = awaitVisit(listOf(chart, clip), 1)
            compose.runOnIdle {
                replies += reply("final", "Ready")
                restoreKey = key
            }
            text("Ready").assertExists()
            card("Clip").assertIsFocused()
            tag("message_latest").assertDoesNotExist()
        }
    }

    @Test
    fun movedCardUsesTheArtifactEvenIfTheFooterKeptAnEarlierLink() = compose.withKeyboardInput {
        val clip = "/artifacts/recording1.mp4"
        val excerpt = "$clip#t=30"
        ChatListApiFixture().use { api ->
            showReply(api, "[Full recording]($clip)", "[Excerpt]($excerpt)")
            card("Excerpt").performClick()
            val (_, key) = awaitVisit(listOf(excerpt), 0)
            compose.runOnIdle {
                replies += reply("final", "Ready")
                restoreKey = key
            }
            card("Full recording").assertIsFocused()
            tag("message_latest").assertDoesNotExist()
            card("Full recording").performClick()
            awaitVisit(listOf(clip), 0)
        }
    }

    @Test
    fun siblingCardsWithTheSameStringHashReturnToTheirOwnControl() = compose.withKeyboardInput {
        val first = "/artifacts/recordinan.mp4"
        val second = "/artifacts/recordinc0.mp4"
        ChatListApiFixture().use { api ->
            showReply(api, "Preparing", "[First]($first) [Second]($second)")
            val clips = listOf(first, second)
            card("First").performClick()
            val (_, firstKey) = awaitVisit(clips, 0)
            card("Second").performClick()
            val (_, secondKey) = awaitVisit(clips, 1)
            assertTrue(firstKey != secondKey)
            compose.runOnIdle { restoreKey = firstKey }
            card("First").assertIsFocused()
            compose.runOnIdle { restoreKey = secondKey }
            card("Second").assertIsFocused()
        }
    }

    /** The result card named [name]; a picture or video tile carries its name unseen. */
    private fun card(name: String) =
        compose.onNode(
            (hasText(name) or hasContentDescription("Preview $name")) and hasClickAction(),
        )

    private fun tapClipAndAppend(next: HistoryMessage) {
        val opener = card("Clip").fetchSemanticsNode()
        val tap = checkNotNull(opener.config[SemanticsActions.OnClick].action)
        compose.runOnIdle {
            assertTrue(tap())
            replies += next
        }
    }

    @Test
    fun tappingJustAsTheNextReplyArrivesKeepsTheOriginalPagesAndOpener() {
        val chart = "/artifacts/frames0001.png"
        val clip = "/artifacts/recording1.mp4"
        val archive = "/artifacts/bundle0001.zip"
        ChatListApiFixture().use { api ->
            showReply(api, "Preparing", "[Frames]($chart) [Clip]($clip)")
            tapClipAndAppend(reply("final", "[Download]($archive)"))
            val (_, key) = awaitVisit(listOf(chart, clip), 1)
            assertEquals("latest", imageFocusReply(key))
            text("Download").assertIsDisplayed()
            card("Clip").performClick()
            awaitVisit(listOf(archive, chart, clip), 2)
        }
    }

    @Test
    fun tapsOnTheClipSurviveBothTheWorkflowSaveAndItsConfirmation() {
        val chart = "/artifacts/frames0001.png"
        val clip = "/artifacts/recording1.mp4"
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
    fun escapedDestinationsKeepDistinctLinkLabelsAcrossCards() {
        val clip = "&#47;artifacts/recording1.mp4"
        val chart = "&#47;artifacts/frames0001.png"
        withReply(
            "Preparing",
            "[Clip]($clip) [Replay]($clip) [Frames]($chart) [Again]($clip)",
        ) {
            partialText("Again").performFirstLinkClick()
            val (visit, _) =
                awaitVisit(listOf("/artifacts/recording1.mp4", "/artifacts/frames0001.png"), 0)
            assertEquals("Again", visit.entries.first().description)
        }
    }

    @Test
    fun tappingWhileAStreamTurnsACardIntoATableUsesTheDisplayedReply() {
        val clip = "/artifacts/recording1.mp4"
        val chart = "/artifacts/frames0001.png"
        val row = "| [Clip]($clip) |"
        ChatListApiFixture().use { api ->
            showReply(api, "Preparing", row, streaming = true)
            val opener = card("Clip").fetchSemanticsNode()
            val tap = checkNotNull(opener.config[SemanticsActions.OnClick].action)
            // The next chunk and the tap arrive before the next composition.
            compose.runOnIdle {
                replies =
                    replies.dropLast(1) + reply("latest", "$row\n| --- |\n| [Frames]($chart) |")
                assertTrue(tap())
            }
            awaitVisit(listOf(clip), 0)
            compose.waitUntilExactlyOneExists(
                hasText("Frames") or hasContentDescription("Preview Frames"),
                5_000,
            )
            text("Clip").performFirstLinkClick()
            awaitVisit(listOf(clip, chart), 0)
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun changingClockFormatWhilePreviewIsOpenKeepsFocusOnTheOriginalVideo() {
        val clip = "/artifacts/clip000001.mp4"
        val other = "/artifacts/clip000002.mp4"
        val time = """<time datetime="2026-02-02T18:30:00Z">start</time>"""
        compose.withKeyboardInput(recreate = true) {
            withReply("Preparing", "| Clips |\n| --- |\n| $time [A]($clip) [B]($other) |") {
                text("6:30 PM A B").performFirstLinkClick()
                val (_, key) = awaitVisit(listOf(clip, other), 0)
                compose.runOnIdle { clock = clock.copy(pattern = "HH:mm") }
                // B now occupies A's old position in the displayed text.
                val cell = hasText("18:30 A B")
                waitExists(cell, 5_000)
                compose.runOnIdle { linkRestoreKey = key.removePrefix("link/") }
                assertRestoredLinkFocused(cell, index = 0)
            }
        }
    }

    private fun withReply(
        earlier: String,
        latest: String,
        streaming: Boolean = false,
        block: () -> Unit,
    ): Unit =
        ChatListApiFixture().use { api ->
            showReply(api, earlier, latest, streaming = streaming)
            block()
        }

    private fun assertRestoredLinkFocused(ancestor: SemanticsMatcher, index: Int) {
        val links =
            SemanticsMatcher.keyIsDefined(SemanticsProperties.LinkTestMarker) and
                hasAnyAncestor(ancestor)
        compose
            .onAllNodes(links, useUnmergedTree = true)[index]
            .assertIsDisplayed()
            .assertIsFocused()
    }

    private fun reply(id: String, body: String) = testReply(body, id = id, runId = "run")

    private fun showReply(
        api: ChatListApiFixture,
        earlier: String,
        latest: String,
        streaming: Boolean = false,
        mediaGalleryEnabled: Boolean = false,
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
                        artifactActions =
                            ChatArtifactActions(
                                open = { _, _ -> error("Expected a reply preview") },
                                restoreKey = restoreKey,
                                restored = { restoreKey = null },
                                threadId = "thread",
                                images = images,
                                openPreview = { visit, key -> opened = visit to key },
                                mediaGalleryEnabled = mediaGalleryEnabled,
                            ),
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

    private fun awaitVisit(
        sources: List<String>,
        selected: Int,
    ): Pair<ArtifactPreviewVisit, String> {
        waitIdle(5_000) { opened != null }
        val result = compose.runOnIdle { checkNotNull(opened).also { opened = null } }
        val visit = result.first
        assertEquals(sources, visit.entries.map { it.source })
        assertEquals(selected, visit.selectedIndex)
        assertEquals(R.string.artifact_scope_reply_content, visit.scopeTitleRes)
        return result
    }
}
