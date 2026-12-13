package ai.okou.android.chat

import ai.okou.android.api.generated.ComposerWorkflowsItem
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.ui.text.TextRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComposerWorkflowMatchingTest {
    @Test
    fun acceptedCommandsUseTheSameUnicodeWhitespaceAsTheEditor() {
        assertEquals(
            setOf("release-check", "review-changes"),
            sentWorkflowNames("run\u00a0/release-check\n/review-changes\t/release-check /"),
        )
        assertEquals(emptySet<String>(), sentWorkflowNames("https://example.com/ordinary"))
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
        assertEquals(
            WorkflowToken(TextRange(0, 6), "draft"),
            TextFieldState("/draft", TextRange(6)).activeWorkflowToken(),
        )
        assertNull(activeWorkflowToken("/usr/bin", TextRange(2)))
    }

    @Test
    fun insertsTheWholeCommandAndKeepsTheTailAndWhitespace() {
        val draftText = "run /drftp now"
        val draftSelection = TextRange(7)
        val replacement =
            insertWorkflow(
                draftText,
                draftSelection,
                "draft",
                activeWorkflowToken(draftText, draftSelection),
            )
        assertEquals("run /draft now", replacement.text)
        assertEquals(TextRange(11), replacement.selection)
        val newlineText = "/dr\nnext"
        val newlineSelection = TextRange(3)
        assertEquals(
            ComposerDraftText("/draft\nnext", TextRange(6)),
            insertWorkflow(
                newlineText,
                newlineSelection,
                "draft",
                activeWorkflowToken(newlineText, newlineSelection),
            ),
        )
        assertEquals(
            ComposerDraftText("run /draft ", TextRange(11)),
            insertWorkflow("run ", TextRange(3), "draft", null),
        )
    }

    @Test
    fun groupsRecentsAndRanksExactPrefixSubstringAndFuzzyMatches() {
        val items =
            listOf(
                item("release"),
                item("release-check"),
                item("pre-release"),
                item("r-e-l-e-a-s-e"),
                item("v1-x23"),
                item("v123"),
                item("other", "Release documentation"),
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

    private fun item(name: String, description: String? = null) =
        ComposerWorkflowsItem(id = name, name = name, displayName = null, description = description)
}
