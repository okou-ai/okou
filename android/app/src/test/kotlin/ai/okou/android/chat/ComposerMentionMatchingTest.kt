package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.testConfirmedChat
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerMentionMatchingTest {
    private val chat = ComposerMentionTarget.Chat(CHAT_PERSONAL, "Personal chat")
    private val project = ComposerMentionTarget.Project(CHAT_PROJECT, "Research")

    @Test
    fun queryEndsAtCaretAndTheReplacementIncludesItsSuffix() {
        assertEquals(
            MentionToken(TextRange(5, 14), "res"),
            activeMentionToken("Read @research next", TextRange(9), emptyList()),
        )
        assertEquals(
            MentionToken(TextRange(0, 1), ""),
            activeMentionToken("@", TextRange(1), emptyList()),
        )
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
        val span = ComposerInlineMention(3, 5, ComposerMentionTarget.Chat(CHAT_PERSONAL, "b"))
        assertEquals(
            MentionToken(TextRange(0, 2), "a"),
            activeMentionToken(text, TextRange(2), listOf(span)),
        )
        assertNull(activeMentionToken(text, TextRange(4), listOf(span)))
        assertNull(activeMentionToken(text, TextRange(5), listOf(span)))
    }

    @Test
    fun prefixMatchesRankAcrossBothSourcesAndTiesKeepSourceOrder() {
        val source =
            ComposerMentionSource(
                projects =
                    listOf("A Research", "RESEARCH notes", "Research archive", "Fourth research")
                        .map { project.copy(nameSnapshot = it) },
                chats =
                    listOf(
                            "Prior research",
                            "Research chat",
                            "research notes",
                            "Research follow-up",
                            "Research 4",
                        )
                        .map { chat.copy(titleSnapshot = it) },
            )
        val matches = source.candidates("research")
        assertEquals(
            listOf(
                "RESEARCH notes",
                "Research archive",
                "Research chat",
                "research notes",
                "Research follow-up",
                "A Research",
            ),
            matches.map { it.target.title },
        )
        assertEquals(2..9, matches.last().match)
        assertEquals(0..7, matches.first().match)
    }

    @Test
    fun chatMatchesFillAllSixSlotsWhenProjectsDoNotMatch() {
        val source =
            ComposerMentionSource(
                projects = listOf(project.copy(nameSnapshot = "Planning")),
                chats =
                    (1..7).map { chat.copy(titleSnapshot = "Prior research $it") } +
                        chat.copy(titleSnapshot = "Research summary"),
            )

        assertEquals(
            listOf("Research summary") + (1..5).map { "Prior research $it" },
            source.candidates("research").map { it.target.title },
        )
    }

    @Test
    fun emptyQuerySharesSixSlotsAndFillsAnyUnusedSlotsInEitherDirection() {
        val projects = (1..7).map { project.copy(nameSnapshot = "Project $it") }
        val chats = (1..7).map { chat.copy(titleSnapshot = "Chat $it") }

        for (fewerMatches in 0..3) {
            val sparseProjects = ComposerMentionSource(projects.take(fewerMatches), chats)
            assertEquals(
                "$fewerMatches available Projects",
                projects.take(fewerMatches) + chats.take(6 - fewerMatches),
                sparseProjects.candidates("").map { it.target },
            )
            val sparseChats = ComposerMentionSource(projects, chats.take(fewerMatches))
            assertEquals(
                "$fewerMatches available Chats",
                projects.take(6 - fewerMatches) + chats.take(fewerMatches),
                sparseChats.candidates("").map { it.target },
            )
        }
    }

    @Test
    fun emptyQueryListsLoadedProjectsAndVisibleTitledChats() {
        val confirmed = testConfirmedChat(id = CHAT_PERSONAL, title = chat.title)
        val source =
            composerMentionSource(
                listOf(ConfirmedProject(CHAT_PROJECT, project.title, CHAT_DATE, CHAT_DATE)),
                listOf(
                    confirmed.copy(id = CHAT_IN_PROJECT, hidden = true),
                    confirmed.copy(title = null),
                    confirmed.copy(title = ""),
                    confirmed,
                ),
            )
        assertEquals(listOf(project, chat), source.candidates("").map { it.target })
    }

    @Test
    fun insertionKeepsTextAndStepsPastAnExistingSpace() {
        val text = "Read @resXX next"
        val result =
            ComposerInlineContent(text)
                .insertMention(
                    checkNotNull(activeMentionToken(text, TextRange(9), emptyList())),
                    project,
                )
        assertEquals("Read @Research next", result.content.text)
        assertEquals(TextRange(15), result.selection)
        assertEquals(listOf(ComposerInlineMention(5, 14, project)), result.content.mentions)
    }

    @Test
    fun insertionPreservesNewlineAndShiftsLaterMention() {
        val text = "@re\n@Personal chat"
        val original = listOf(ComposerInlineMention(4, text.length, chat))
        val result =
            ComposerInlineContent(text, original)
                .insertMention(
                    checkNotNull(activeMentionToken(text, TextRange(3), original)),
                    project,
                )
        assertEquals("@Research\n@Personal chat", result.content.text)
        assertEquals(TextRange(9), result.selection)
        assertEquals(
            listOf(ComposerInlineMention(0, 9, project), original.single().shiftedBy(6)),
            result.content.mentions,
        )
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
    fun onlyAnEditableSlashTokenOffersCompletion() {
        assertEquals(
            WorkflowToken(TextRange(5, 8), "发"),
            activeWorkflowToken("请执行  /发布 后续", TextRange(7)),
        )
        for (text in
            listOf("https://", "/a/sub", "docs/path", "请执行/发布", "／发布", "/foo.md", "/foo\n")) {
            assertNull(activeWorkflowToken(text, TextRange(text.length)))
        }
        assertNull(activeWorkflowToken("/draft", TextRange(1, 4)))
        val field = TextFieldState("/draft", TextRange(6))
        assertEquals(
            WorkflowToken(TextRange(0, 6), "draft"),
            field.activeWorkflowToken(emptyList()),
        )
        val skill =
            ComposerMentionTarget.WorkspaceSkill(
                CHAT_PROJECT,
                "draft",
                "draft/SKILL.md",
                "workspace",
            )
        assertNull(field.activeWorkflowToken(listOf(ComposerInlineMention(0, 6, skill))))
        assertNull(activeWorkflowToken("/usr/bin", TextRange(2)))
    }

    @Test
    fun aWorkflowQueryStopsAtTheNextReferenceEvenWhenItLooksLikePartOfTheCommandOrPath() {
        for (title in listOf("Report", "报告", ".txt", "/review")) {
            val text = "/draft$title"
            val artifact = ComposerMentionTarget.Artifact(CHAT_PROJECT, title)
            val span = ComposerInlineMention(6, text.length, artifact)
            val field = TextFieldState(text, TextRange(3))
            val token = checkNotNull(field.activeWorkflowToken(listOf(span)))
            assertEquals(WorkflowToken(TextRange(0, 6), "dr"), token)
            val edit =
                ComposerInlineContent(text, listOf(span))
                    .atSelection(field.selection)
                    .insertWorkflow("run", token)
            assertEquals("/run $title", edit.content.text)
            assertEquals(TextRange(5), edit.selection)
            assertEquals(listOf(span.shiftedBy(-1)), edit.content.mentions)
        }
    }

    @Test
    fun completingAMentionKeepsTheCaretOutsideWhitespaceInAnArtifactTitle() {
        val artifact = ComposerMentionTarget.Artifact(CHAT_PROJECT, " Budget")
        val text = "@re Budget"
        val span = ComposerInlineMention(3, text.length, artifact)
        val content = ComposerInlineContent(text, listOf(span))
        val token = checkNotNull(activeMentionToken(text, TextRange(3), content.mentions))
        val edit = content.insertMention(token, project)
        assertEquals("@Research  Budget", edit.content.text)
        assertEquals(TextRange(10), edit.selection)
        assertEquals(
            listOf(project.messagePart(), textDraftPart(" "), artifact.messagePart()),
            edit.content.parts(),
        )
    }

    @Test
    fun choosingAWorkflowBeforeTheCaretSnapsKeepsTheRefreshedSkill() {
        val skill =
            ComposerMentionTarget.WorkspaceSkill(CHAT_PROJECT, "plan", "plan/SKILL.md", "personal")
        val content = ComposerInlineContent("/plan", listOf(ComposerInlineMention(0, 5, skill)))

        val before = content.atSelection(TextRange(1)).insertWorkflow("run", null)
        assertEquals(listOf(textDraftPart("/run "), skill.messagePart()), before.content.parts())
        assertEquals(TextRange(5), before.selection)

        val after = content.atSelection(TextRange(2, 0)).insertWorkflow("run", null)
        assertEquals(listOf(skill.messagePart(), textDraftPart(" /run ")), after.content.parts())
        assertEquals(TextRange(11), after.selection)
    }

    @Test
    fun choosingAWorkflowBetweenTwoReferencesAddsItsOwnSpaces() {
        val left = ComposerMentionTarget.Artifact(CHAT_PERSONAL, "Left ")
        val right = ComposerMentionTarget.Artifact(CHAT_PROJECT, " Right")
        val content =
            ComposerInlineContent(
                "Left  Right",
                listOf(ComposerInlineMention(0, 5, left), ComposerInlineMention(5, 11, right)),
            )
        val edit = content.atSelection(TextRange(5)).insertWorkflow("run", null)
        assertEquals(TextRange(11), edit.selection)
        assertEquals(
            listOf(left.messagePart(), textDraftPart(" /run "), right.messagePart()),
            edit.content.parts(),
        )
    }

    @Test
    fun insertsTheWholeCommandAndKeepsTheTailAndWhitespace() {
        val draftText = "run /drftp now"
        val draftSelection = TextRange(7)
        val replacement =
            ComposerInlineContent(draftText)
                .atSelection(draftSelection)
                .insertWorkflow(
                    "draft",
                    activeWorkflowToken(draftText, draftSelection),
                )
        assertEquals("run /draft now", replacement.content.text)
        assertEquals(TextRange(11), replacement.selection)
        val newlineText = "/dr\nnext"
        val newlineSelection = TextRange(3)
        assertEquals(
            ComposerTextEdit(ComposerInlineContent("/draft\nnext"), TextRange(6)),
            ComposerInlineContent(newlineText)
                .atSelection(newlineSelection)
                .insertWorkflow(
                    "draft",
                    activeWorkflowToken(newlineText, newlineSelection),
                ),
        )
        assertEquals(
            ComposerTextEdit(ComposerInlineContent("run /draft "), TextRange(11)),
            ComposerInlineContent("run ").atSelection(TextRange(3)).insertWorkflow("draft", null),
        )
    }

    @Test
    fun groupsRecentsAndRanksExactPrefixSubstringAndFuzzyMatches() {
        val items =
            listOf(
                workflowItem("release"),
                workflowItem("release-check"),
                workflowItem("pre-release"),
                workflowItem("r-e-l-e-a-s-e"),
                workflowItem("v1-x23"),
                workflowItem("v123"),
                workflowItem("other", "Release documentation"),
            )
        val snapshot =
            ComposerWorkflowSnapshot(
                items,
                listOf("gone", "v1-x23", "pre-release", "other", "release"),
            )
        val unfiltered = snapshot.candidates("")
        assertEquals(
            listOf("v1-x23", "pre-release", "other"),
            unfiltered.recent.map { it.workflow.id },
        )
        assertEquals(
            listOf("r-e-l-e-a-s-e", "release", "release-check", "v123"),
            unfiltered.all.map { it.workflow.id },
        )
        assertEquals(
            listOf("release", "release-check", "pre-release", "other", "r-e-l-e-a-s-e"),
            snapshot.candidates("RELEASE").rows.map { it.workflow.id },
        )
        assertEquals(listOf("v123"), snapshot.candidates("123").rows.map { it.workflow.id })
        assertEquals(
            listOf(0..0, 2..2, 4..4),
            snapshot.candidates("rel").rows.first { it.workflow.name == "r-e-l-e-a-s-e" }.ranges,
        )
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

    private fun workflowItem(name: String, description: String? = null) =
        ComposerWorkflow(id = name, name = name, displayName = null, description = description)
}
