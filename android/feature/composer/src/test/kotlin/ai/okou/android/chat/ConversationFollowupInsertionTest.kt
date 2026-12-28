package ai.okou.android.chat

import ai.okou.android.CHAT_EVENT
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationFollowupInsertionTest {
    @Test
    fun aFollowupSkipsAnIdenticalArtifactTitleAndSelectsOnlyThePlainLine() {
        val prompt = "Make a checklist"
        val artifact = ComposerMentionTarget.Artifact(CHAT_EVENT, prompt)
        val spans = listOf(ComposerInlineMention(0, prompt.length, artifact))
        val first = ComposerInlineContent(prompt, spans).insertConversationFollowup(prompt)
        assertEquals("$prompt\n$prompt", first.content.text)
        val repeated = first.content.insertConversationFollowup(prompt)
        assertEquals(spans, repeated.content.mentions)
        assertEquals(first.content, repeated.content)
        assertEquals(TextRange(prompt.length + 1, first.content.text.length), repeated.selection)
    }

    @Test
    fun aSuggestionAppendsToTheDraftAndARepeatedTapSelectsAnExactLine() {
        val first =
            ComposerInlineContent("Make a checklist with timings")
                .insertConversationFollowup("Make a checklist")
        assertEquals("Make a checklist with timings\nMake a checklist", first.content.text)
        assertEquals(TextRange(first.content.text.length), first.selection)
        val second = first.content.insertConversationFollowup("Make a checklist")
        assertEquals(first.content, second.content)
        val expected = TextRange(first.content.text.indexOf('\n') + 1, first.content.text.length)
        assertEquals(expected, second.selection)
    }

    @Test
    fun aRepeatedMultilineSuggestionSelectsTheWholeDraftRange() {
        val prompt = "Make a checklist.\nInclude the deadlines."
        val existing = "Existing notes"
        val first = ComposerInlineContent(existing).insertConversationFollowup(prompt)
        assertEquals("$existing\n$prompt", first.content.text)
        val draft = "${first.content.text}\nKeep this too."
        val repeated = ComposerInlineContent(draft).insertConversationFollowup(prompt)
        assertEquals(draft, repeated.content.text)
        assertEquals(TextRange(existing.length + 1, first.content.text.length), repeated.selection)
    }
}
