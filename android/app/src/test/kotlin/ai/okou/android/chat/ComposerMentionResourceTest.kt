package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.CHAT_PROJECT
import ai.okou.android.MentionArtifactId
import ai.okou.android.MentionDeviceId
import ai.okou.android.testConfirmedChat
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

internal class ComposerMentionResourceTest {
    private val computer = ComposerMentionTarget.Computer(MentionDeviceId, "Weekly")
    private val artifact = ComposerMentionTarget.Artifact(MentionArtifactId, "Weekly")

    @Test
    fun aProjectNeedsVisibleConfirmedMembershipAndAnExistingChatUsesItself() {
        val thread = testConfirmedChat(CHAT_IN_PROJECT, title = null, projectId = CHAT_PROJECT)
        val other = thread.copy(id = CHAT_PERSONAL)
        val project = ConfirmedProject(CHAT_PROJECT, "Research", CHAT_DATE, CHAT_DATE)
        val chats =
            ChatListUiState(
                projectList = ProjectListUiState(rows = listOf(project)),
                confirmedThreads = listOf(other, thread),
            )
        val new = MentionDestination(null, DraftSendDestination(CHAT_PROJECT), false)
        val existing = new.copy(threadId = CHAT_IN_PROJECT, destination = DraftSendDestination())
        assertEquals(CHAT_IN_PROJECT, chats.mentionProject(existing)?.anchor)
        assertEquals(CHAT_PERSONAL, chats.mentionProject(new)?.anchor)
        assertNull(chats.mentionProject(new.copy(unavailable = true)))
        assertNull(
            chats.mentionProject(
                new.copy(destination = DraftSendDestination(projectName = "Research")),
            ),
        )
        assertNull(chats.copy(projectList = ProjectListUiState()).mentionProject(existing))
        val hidden = thread.copy(hidden = true)
        assertNull(chats.copy(confirmedThreads = listOf(other, hidden)).mentionProject(existing))
        assertNull(chats.copy(confirmedThreads = listOf(hidden)).mentionProject(new))
    }

    @Test
    fun sameNameResourcesKeepBothIdsAndDoNotDisplaceLocalMatches() {
        val source =
            ComposerMentionSource(
                projects =
                    (1..6).map { ComposerMentionTarget.Project(CHAT_PROJECT, "My weekly $it") },
                chats = (1..6).map { ComposerMentionTarget.Chat(CHAT_IN_PROJECT, "Weekly $it") },
            )
        val second = artifact.copy(artifactId = CHAT_PERSONAL)
        val combined =
            source.copy(
                computers = listOf(computer),
                artifacts = listOf(artifact, second),
                sourceChats = mapOf(MentionArtifactId to "First", CHAT_PERSONAL to "Second"),
            )
        val matches = combined.candidates("WEEK")
        assertEquals(
            source.candidates("WEEK"),
            matches.filter {
                it.target is ComposerMentionTarget.Project ||
                    it.target is ComposerMentionTarget.Chat
            },
        )
        assertEquals(listOf(computer, artifact, second), matches.drop(3).take(3).map { it.target })
        assertEquals(listOf("First", "Second"), matches.mapNotNull { it.sourceChat })
        assertEquals(emptyList<MentionCandidate>(), combined.candidates("unrelated"))

        val paths =
            listOf("week.pdf", "docs/weekly.md").map {
                val file = ComposerMentionTarget.WorkspaceFile(CHAT_PROJECT, it, "file")
                MentionCandidate(file, it.indexOf("week"), null)
            }
        val connected = combined.copy(workspace = WorkspaceMentions(candidates = paths))
        assertEquals(matches + paths, connected.candidates("WEEK"))
    }

    @Test
    fun insertingAmongVoiceFilesAndAnExcerptPreservesTheDistinctWireParts() {
        val original =
            Json.parseToJsonElement(
                    """{
            "draftUserMessage":{"version":1,"parts":[
                {"type":"voice","clips":[{"fileId":"$CHAT_PERSONAL"}]},
                {"type":"text","text":"@Weekly @we"},
                {"type":"feedback","quote":"Weekly","note":[{"type":"text","text":"@we"}],
                 "source":{"type":"artifact","fileId":"$CHAT_IN_PROJECT","filenameSnapshot":"Weekly"}},
                {"type":"file","fileId":"file-1","filenameSnapshot":"Weekly","contentType":"text/plain"}
            ]},
            "draftAttachments":[{"id":"file-1","filename":"Weekly","contentType":"text/plain","size":8,"url":"/artifacts/note"}]
        }""",
                )
                .jsonObject
        val content = checkNotNull(original.editableContent())
        val gap = content.textGaps.first()
        val quote = content.feedbackBlocks.single()
        fun ComposerInlineContent.choose(target: ComposerMentionTarget): ComposerInlineContent {
            val token = checkNotNull(atSelection(TextRange(text.length)).mentionToken())
            return insertMention(token, target).content
        }
        val draft =
            EditableComposerDraft(
                textGaps = content.textGaps,
                feedbackBlocks = content.feedbackBlocks,
                attachments = content.restoreAttachments(emptyList()),
            )
        val updatedGap =
            checkNotNull(draft.withEditedBlock(gap.id, gap.inlineContent.choose(artifact)))
        val updated =
            checkNotNull(updatedGap.withEditedBlock(quote.id, quote.note.choose(computer)))
        val saved = checkNotNull(updated.draftDocument().editableContent())
        assertEquals(artifact, saved.textGaps.first().mentions.single().target)
        assertEquals(computer, saved.feedbackBlocks.single().noteMentions.single().target)
        val expected =
            Json.parseToJsonElement(
                """{"version":1,"parts":[
            {"type":"voice","clips":[{"fileId":"$CHAT_PERSONAL"}]},
            {"type":"text","text":"@Weekly "},
            {"type":"artifact","artifactId":"$MentionArtifactId","titleSnapshot":"Weekly"},
            {"type":"feedback","quote":"Weekly","note":[
                {"type":"remote_device","deviceId":"$MentionDeviceId","nameSnapshot":"Weekly"}
            ],"source":{"type":"artifact","fileId":"$CHAT_IN_PROJECT","filenameSnapshot":"Weekly"}},
            {"type":"file","fileId":"file-1","filenameSnapshot":"Weekly","contentType":"text/plain"}
        ]}""",
            )
        assertEquals(expected, Json.encodeToJsonElement(wireMessage(updated.sendMessageParts())))
    }
}
