package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_EVENT
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.ChatReplayFixture
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.api.generated.ProjectEventsEventsItemKind
import ai.okou.android.api.generated.ProjectRecord
import ai.okou.android.workflows.ComposerWorkflow
import ai.okou.android.workflows.ComposerWorkflowSnapshot
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerSkillTest {
    private val workspace =
        ComposerMentionTarget.WorkspaceSkill(
            CHAT_PROJECT,
            "review",
            "团队/review/SKILL.md",
            "workspace",
        )
    private val personal = workspace.copy(scope = "personal", path = "~/review/SKILL.md")

    @Test
    fun workflowAndTheSkillReturnedForItsNameRemainSeparateChoices() {
        val command = ComposerWorkflow(CHAT_EVENT, "review", null, null)
        val catalog = ComposerWorkflowSnapshot(listOf(command), listOf(command.id))
        for (skill in listOf(workspace, personal)) {
            val skills = ComposerSkills.Loaded(listOf(ComposerSkill(skill)))
            val choices = catalog.slashCandidates("REV", skills).rows
            assertEquals(2, choices.size)
            assertEquals(2, choices.map { it.id }.distinct().size)
            assertEquals(command, (choices.first() as WorkflowMatch).workflow)
            assertEquals(skill, (choices.last() as SkillMatch).target)
            assertTrue(catalog.slashCandidates("gone", skills).rows.isEmpty())
            assertEquals(
                skill,
                (null.slashCandidates("review", skills).rows.single() as SkillMatch).target,
            )
        }
        assertEquals(
            command.id,
            catalog.slashCandidates("review", ComposerSkills.Failed).rows.single().id,
        )
    }

    @Test
    fun descriptionMatchesFollowNameHitsAndHintsStayOutOfSearchAndBindings() {
        val described =
            ComposerSkill(personal.copy(name = "audit"), "Summarize changes", "[PR URL]")
        val named = ComposerSkill(workspace.copy(name = "summarize"))
        val skills = ComposerSkills.Loaded(listOf(described, named))
        val matches = null.slashCandidates("SUMMARIZE", skills).rows.filterIsInstance<SkillMatch>()
        assertEquals(listOf(named, described), matches.map { it.skill })
        assertTrue(matches.last().ranges.isEmpty())
        assertTrue(null.slashCandidates("url", skills).rows.isEmpty())
        val target = matches.last().target
        assertEquals(personal.copy(name = "audit"), target)
        assertEquals(
            setOf("type", "workspaceId", "name", "scope", "path"),
            target.messagePart().keys,
        )
    }

    @Test
    fun confirmedProjectFollowsMembershipAndDestinationEvenWithoutCachedFolderMetadata() {
        val project =
            ProjectRecord(
                CHAT_PROJECT,
                "Research",
                CHAT_DATE,
                CHAT_DATE,
                connectionId = CHAT_EVENT,
                path = "/src",
            )
        val row = project.asConfirmedProject(CHAT_PROJECT)
        val rename =
            ProjectEventsEventsItem(
                id = CHAT_EVENT,
                seqId = 1,
                projectId = CHAT_PROJECT,
                kind = ProjectEventsEventsItemKind.RENAMED,
                name = "Renamed",
                createdAt = CHAT_DATE,
            )
        val rows =
            replayProjects(
                ProjectCheckpoint(
                    ProjectArchive(projects = listOf(row), latestEventId = null, latestSeqId = 0),
                    listOf(rename),
                ),
            )
        assertEquals(row.copy(name = "Renamed"), rows.single())
        val state =
            ChatListUiState(
                projectList = ProjectListUiState(rows = rows),
                confirmedThreads =
                    listOf(
                        ChatReplayFixture.chatRow(
                            CHAT_IN_PROJECT,
                            "Chat",
                            projectId = CHAT_PROJECT,
                        ),
                    ),
            )
        val chat = ComposerTarget(CHAT_IN_PROJECT)
        val newChat = ComposerTarget(projectId = CHAT_PROJECT)
        assertEquals(CHAT_PROJECT, state.skillWorkspace(chat, ComposerEntry())?.id)
        assertEquals(CHAT_PROJECT, state.skillWorkspace(newChat, ComposerEntry())?.id)
        assertNull(
            state.skillWorkspace(newChat, ComposerEntry(sendDestination = DraftSendDestination())),
        )
        assertNull(
            state
                .copy(inFlightProjectMoves = mapOf(CHAT_IN_PROJECT to setOf(CHAT_PROJECT)))
                .skillWorkspace(chat, ComposerEntry()),
        )
        val cached = row.copy(connectionId = null, path = null)
        assertEquals(
            cached,
            state
                .copy(projectList = ProjectListUiState(rows = listOf(cached)))
                .skillWorkspace(chat, ComposerEntry()),
        )
        assertNull(
            state.copy(projectList = ProjectListUiState()).skillWorkspace(chat, ComposerEntry()),
        )
        val archived =
            state.copy(projectList = ProjectListUiState(rows = listOf(row.copy(archived = true))))
        assertEquals(CHAT_PROJECT, archived.skillWorkspace(chat, ComposerEntry())?.id)
        assertNull(archived.skillWorkspace(newChat, ComposerEntry()))
    }

    @Test
    fun choosingInsideAGapAndNotePreservesOtherBindingsAndTypedCommandsAcrossRestore() {
        val initial =
            EditableComposerDraft(
                feedbackBlocks = listOf(ComposerFeedbackBlock("note", "Quoted /ignore", "/re 后续")),
                textGaps =
                    listOf(
                        ComposerTextGap(
                            "before",
                            "/review /rev/review",
                            listOf(ComposerInlineMention(12, 19, workspace)),
                        ),
                        ComposerTextGap("after", "Done"),
                    ),
            )
        val gap = initial.textGaps.first().inlineContent
        val token = checkNotNull(gap.atSelection(TextRange(12)).workflowToken())
        val picked = gap.insertSkill(token, personal)
        assertEquals("/review /review /review", picked.content.text)
        assertEquals(TextRange(16), picked.selection)
        assertEquals(listOf(personal, workspace), picked.content.mentions.map { it.target })
        val edited = checkNotNull(initial.withEditedBlock("before", picked.content))
        val note = edited.feedbackBlocks.single().note
        val at = checkNotNull(note.atSelection(TextRange(3)).workflowToken())
        val result =
            checkNotNull(edited.withEditedBlock("note", note.insertSkill(at, workspace).content))
        val reopened =
            checkNotNull(
                DraftSyncSession().read(EditableComposerDraft(), result.draftDocument(), null),
            )
        assertEquals(result.draftDocument(), reopened.draftDocument())
        assertEquals("/review 后续", reopened.feedbackBlocks.single().noteText)
        assertEquals("Done", reopened.textGaps.last().text)
        val sent = wireMessage(reopened.sendMessageParts())
        assertEquals(setOf("review"), sentWorkflowNames(sent))
        val blocks = projectUserMessageBlocks(Json.encodeToJsonElement(sent))
        val expected = HistoryInlineReference.Skill(CHAT_PROJECT, workspace.path, "workspace")
        assertEquals(
            listOf(HistoryInlineReference.Skill(CHAT_PROJECT, personal.path, "personal"), expected),
            blocks.mapNotNull { it.inlineReference },
        )
        assertEquals(
            expected,
            blocks.mapNotNull { it.feedback }.single().note.first().inlineReference,
        )
    }

    @Test
    fun remoteRebindingOfTheSameLabelReplacesTheExactTargetBeforeSend() {
        fun remote(skill: ComposerMentionTarget.WorkspaceSkill) =
            plainDraftDocument("/review", mentions = listOf(ComposerInlineMention(0, 7, skill)))
        val session = DraftSyncSession()
        val first = checkNotNull(session.read(EditableComposerDraft(), remote(personal), null))
        val current = checkNotNull(session.read(first, remote(workspace), null))
        assertEquals(first.text, current.text)
        assertEquals(listOf(workspace.messagePart()), current.sendMessageParts())
        assertNull(current.inlineContent.atSelection(TextRange(7)).workflowToken())
        assertTrue(sentWorkflowNames(wireMessage(current.sendMessageParts())).isEmpty())
    }
}
