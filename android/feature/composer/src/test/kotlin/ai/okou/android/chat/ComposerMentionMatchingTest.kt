package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.chat.ComposerInlineMention as Mention
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextRange
import org.junit.Assert.*
import org.junit.Test

internal class ComposerMentionMatchingTest {
    private val chat = MentionTarget.Chat(CHAT_PERSONAL, "Personal chat")

    @Test
    fun queryEndsAtCaretAndTheReplacementIncludesItsSuffix() {
        val expected = MentionToken(TextRange(5, 14), "res")
        assertEquals(expected, activeMentionToken("Read @research next", TextRange(9), emptyList()))
        val expectedMentionToken = MentionToken(TextRange(0, 1), "")
        assertEquals(expectedMentionToken, activeMentionToken("@", TextRange(1), emptyList()))
    }

    @Test
    fun embeddedAtSignsFullWidthAtSignsAndSelectedTextDoNotTrigger() {
        for (text in listOf("person@example.org", "Talk ＠name", "text@name", "x @name ")) {
            assertNull(activeMentionToken(text, TextRange(text.length), emptyList()))
        }
        assertNull(activeMentionToken("@chat", TextRange(1, 5), emptyList()))
    }

    @Test
    fun scanDoesNotCrossAnExistingMention() {
        val text = "@a @b"
        val span = Mention(3, 5, MentionTarget.Chat(CHAT_PERSONAL, "b"))
        val expected = MentionToken(TextRange(0, 2), "a")
        assertEquals(expected, activeMentionToken(text, TextRange(2), listOf(span)))
        assertNull(activeMentionToken(text, TextRange(4), listOf(span)))
        assertNull(activeMentionToken(text, TextRange(5), listOf(span)))
    }

    @Test
    fun emptyQueryFillsUnusedArtifactSlotsWithChats() {
        val artifacts = (1..3).map { MentionTarget.Artifact(CHAT_PROJECT, "Report $it") }
        val chats = (1..7).map { chat.copy(titleSnapshot = "Chat $it") }
        for (count in 0..3) {
            val source = ComposerMentionSource(artifacts.take(count), chats)
            assertEquals(
                chats.take(6 - count) + artifacts.take(count),
                source.candidates("").map { it.target },
            )
        }
    }

    @Test
    fun latePrefixesWinBeforeSourceLimitsAndPathsStayInServerOrder() {
        val chats = (1..7).map { chat.copy(titleSnapshot = "Chat plan $it") }
        val first = chat.copy(titleSnapshot = "Plan ahead")
        val computers = (1..4).map { MentionTarget.Computer("device-$it", "My plan $it") }
        val artifacts = (1..4).map { MentionTarget.Artifact("file-$it", "Plan $it") }
        val paths =
            listOf("docs/plan", "plan").map {
                MentionCandidate(
                    MentionTarget.WorkspaceFile(CHAT_PROJECT, it, "file"),
                    it.indexOf("plan"),
                    null,
                )
            }
        val source =
            ComposerMentionSource(artifacts, chats + first)
                .copy(
                    computers = computers,
                    sourceChats = mapOf("file-1" to "Research"),
                    workspace = WorkspaceMentions(paths),
                )
        val matches = source.candidates("PLAN")
        assertEquals(
            listOf(first) +
                artifacts.take(3) +
                chats.take(2) +
                computers.take(3) +
                paths.map { it.target },
            matches.map { it.target },
        )
        assertEquals("Research", matches[1].sourceChat)
        assertEquals(5..8, matches[4].match)
    }

    @Test
    fun acceptedCommandsUseTheSameUnicodeWhitespaceAsTheEditor() {
        assertEquals(
            setOf("release-check", "review-changes"),
            sentWorkflowNames("run\u00a0/release-check\n/review-changes\t/release-check /"),
        )
        assertEquals(emptySet<String>(), sentWorkflowNames("https://example.com/ordinary"))
    }

    @Test
    fun acceptedCommandsIgnorePathsAndSearchTermsThatCannotBeWorkflowNames() {
        val longest = "a".repeat(64)
        assertEquals(
            setOf("a1", "release-check", longest),
            sentWorkflowNames(
                "/a1 /tmp/build.log /release-check /foo.md /发布 /A1 /a /-ab /ab- /$longest /${longest}b",
            ),
        )
    }

    @Test
    fun choosingAWorkflowBetweenTwoReferencesAddsItsOwnSpaces() {
        val left = MentionTarget.Artifact(CHAT_PERSONAL, "Left ")
        val right = MentionTarget.Artifact(CHAT_PROJECT, " Right")
        val content =
            ComposerInlineContent("Left  Right", listOf(Mention(0, 5, left), Mention(5, 11, right)))
        val edit = content.atSelection(TextRange(5)).insertWorkflow("run", null)
        assertEquals(TextRange(11), edit.selection)
        val expected = listOf(left.messagePart(), textDraftPart(" /run "), right.messagePart())
        assertEquals(expected, edit.content.parts())
    }

    @Test
    fun workflowOverlayStaysOpenWhenItsComposerResizesOrAnOlderComposerDisposes() {
        val overlay = ComposerWorkflowOverlay()
        val first = Any()
        val second = Any()
        val bounds = Rect(20f, 200f, 380f, 260f)

        assertFalse(overlay.open)
        overlay.register(first, bounds) {}
        assertTrue(overlay.open)
        overlay.register(second, bounds) {}
        overlay.updateComposerBounds(second, Rect(20f, 180f, 380f, 260f))
        overlay.unregister(first)
        assertTrue(overlay.open)
        overlay.unregister(second)
        assertFalse(overlay.open)
    }
}
