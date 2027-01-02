package ai.okou.android.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

internal class ComposerWorkflowRankingTest {
    private fun command(name: String, description: String? = null) =
        ComposerWorkflowChoice("command-$name", name, description = description)

    private fun skill(name: String) =
        ComposerSkill(
            ComposerMentionTarget.WorkspaceSkill("project", name, "$name/SKILL.md", "workspace"),
        )

    private fun ranked(
        query: String,
        commands: ComposerWorkflowCatalogSnapshot,
        skills: ComposerSkills.Loaded,
    ) =
        WorkflowSuggestionPresentation(query)
            .display(ComposerWorkflowState(commands), skills)
            .candidates

    @Test
    fun bareSlashGroupsThreeAvailableRecentsAndSearchUsesAllRecentTies() {
        val entries =
            listOf("review-d", "review-a", "review-c", "review-e", "review-b").map { command(it) }
        val catalog =
            ComposerWorkflowCatalogSnapshot(entries, listOf("missing") + entries.map { it.id })
        val skills =
            ComposerSkills.Loaded(listOf(skill("review-z"), skill("rev"), skill("review-b")))
        val bare = ranked("/", catalog, skills)
        assertEquals(entries.take(3), bare.recent.map { it.workflow })
        assertEquals(
            listOf("review-b", "review-e", "rev", "review-b", "review-z"),
            bare.all.map { it.name },
        )
        val prefix = ranked("REV", catalog, skills)
        assertTrue(prefix.recent.isEmpty())
        assertEquals(
            listOf("rev") + entries.map { it.name } + listOf("review-b", "review-z"),
            prefix.rows.map { it.name },
        )
        assertEquals(entries[4], (prefix.rows[5] as WorkflowMatch).workflow)
        assertEquals(skills.skills.last(), (prefix.rows[6] as SkillMatch).skill)
        assertEquals(bare, ranked("", catalog, skills))
    }

    @Test
    fun nameHitsHighlightOnlyTheMatchedPartsAndKeepAdjacentDigitsTogether() {
        val catalog =
            ComposerWorkflowCatalogSnapshot(
                listOf(
                    command("roll-2-6"),
                    command("rollback-26"),
                    command("build", "Check R26"),
                    command("go-r26"),
                    command("r26"),
                    command("r26-beta"),
                ),
            )
        val skills = ComposerSkills.Loaded(listOf(skill("İstanbul"), skill("r26")))
        val matches = ranked("r26", catalog, skills).rows
        assertEquals(
            listOf("r26", "r26", "r26-beta", "go-r26", "build", "rollback-26"),
            matches.map { it.name },
        )
        assertEquals(listOf(0..2), matches[2].ranges)
        assertEquals(listOf(3..5), matches[3].ranges)
        assertTrue(matches[4].ranges.isEmpty())
        assertEquals(listOf(0..0, 9..10), matches.last().ranges)
        val expanded = ranked("stan", catalog, skills).rows.single()
        assertEquals("İstanbul", expanded.name)
        assertTrue(expanded.ranges.isEmpty())
        assertTrue(ranked("r99", catalog, skills).rows.isEmpty())
    }

    @Test
    fun metadataMatchesCasePairsOutsideAsciiWithoutHighlightingTheName() {
        val catalog =
            ComposerWorkflowCatalogSnapshot(
                listOf(
                    command("ship", "Start ſyncing"),
                    command("build").copy(displayName = "Deploy nightly"),
                ),
            )
        val skills = ComposerSkills.Loaded(listOf(skill("quick").copy(description = "Use SYNC")))
        val sync = ranked("sync", catalog, skills).rows
        assertEquals(listOf("ship", "quick"), sync.map { it.name })
        assertTrue(sync.all { it.ranges.isEmpty() })
        assertEquals("build", ranked("deploy", catalog, skills).rows.single().name)
        assertEquals(
            "quick",
            ranked("ſync", ComposerWorkflowCatalogSnapshot(emptyList()), skills).rows.single().name,
        )
    }

    @Test
    fun lateSkillsStayBelowExistingCommandsAndNeitherSourceCanRetargetAHeldChoice() {
        val original = command("review")
        val catalog = ComposerWorkflowCatalogSnapshot(listOf(original))
        val first = skill("rev")
        val shown = WorkflowSuggestionPresentation("rev")
        fun publish(
            commands: ComposerWorkflowCatalogSnapshot,
            skills: ComposerSkills,
        ): WorkflowCandidates {
            val result = shown.display(ComposerWorkflowState(commands), skills)
            shown.commit(result, visible = true)
            return result.candidates
        }
        val before = publish(catalog, ComposerSkills.Loading)
        val ready = publish(catalog, ComposerSkills.Loaded(listOf(first)))
        assertEquals(before.rows.single(), ready.rows.first())
        assertEquals(first, (ready.rows.last() as SkillMatch).skill)
        val renamed = original.copy(name = "preview")
        val rebound = first.copy(target = first.target.copy(path = "new/SKILL.md"))
        val changed =
            publish(
                ComposerWorkflowCatalogSnapshot(listOf(renamed)),
                ComposerSkills.Loaded(listOf(rebound)),
            )
        assertEquals(renamed, (changed.rows.single() as WorkflowMatch).workflow)
        assertEquals(listOf(1..3), changed.rows.single().ranges)
    }
}
