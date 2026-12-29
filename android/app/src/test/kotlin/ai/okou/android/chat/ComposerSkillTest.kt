package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.chat.ComposerMentionTarget as MentionTarget
import ai.okou.android.chat.EditableComposerDraft as Draft
import androidx.compose.ui.text.TextRange
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerSkillTest {
    private val workspace =
        MentionTarget.WorkspaceSkill(CHAT_PROJECT, "review", "团队/review/SKILL.md", "workspace")
    private val personal = workspace.copy(scope = "personal", path = "~/review/SKILL.md")

    @Test
    fun remoteRebindingOfTheSameLabelReplacesTheExactTargetBeforeSend() {
        fun remote(skill: MentionTarget.WorkspaceSkill) =
            plainDraftDocument("/review", mentions = listOf(ComposerInlineMention(0, 7, skill)))
        val session = DraftSyncSession()
        val first = checkNotNull(session.read(Draft(), remote(personal), null))
        val current = checkNotNull(session.read(first, remote(workspace), null))
        assertEquals(first.text, current.text)
        assertEquals(listOf(workspace.messagePart()), current.sendMessageParts())
        assertNull(current.inlineContent.atSelection(TextRange(7)).workflowToken())
        assertTrue(sentWorkflowNames(wireMessage(current.sendMessageParts())).isEmpty())
    }
}
