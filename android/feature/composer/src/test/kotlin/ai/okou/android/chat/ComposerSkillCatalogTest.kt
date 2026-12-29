package ai.okou.android.chat

import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

internal class ComposerSkillCatalogTest {
    private val project = SkillProject(CHAT_PROJECT, "host", "/repo")
    private val changes = MutableSharedFlow<ChatChanges>()
    private val clock = TestTimeSource()
    private val item =
        ProjectSkillsSkillsItem(
            "review",
            "Original",
            null,
            "review/SKILL.md",
            ProjectSkillsSkillsItemScope.WORKSPACE,
        )
    private val result = ProjectSkills(CHAT_PROJECT, "1:0", listOf(item))
    private val target =
        ComposerMentionTarget.WorkspaceSkill(CHAT_PROJECT, item.name, item.path, "workspace")
    private val directory =
        ComposerWorkflowState(
            ComposerWorkflowCatalogSnapshot(
                listOf(ComposerWorkflowChoice("workflow", "review-pr")),
                emptyList(),
            ),
        )

    private fun TestScope.catalog(read: suspend (String) -> ProjectSkills) =
        ComposerSkillCatalog(backgroundScope, read, changes, { true }, { throw it }, clock)

    @Test
    fun refreshFailureKeepsTheOldTargetUntilAccessIsWithdrawn() = runTest {
        var status = 200
        val catalog = catalog {
            if (status != 200) throw ApiFailure.Http(status, null, null, null)
            result
        }
        val visit = backgroundScope.launch { catalog.observe(project).collect {} }
        testScheduler.runCurrent()
        status = 400
        changes.emit(ChatChanges(resync = true))
        testScheduler.runCurrent()
        assertTrue((catalog.initial(project) as ComposerSkills.Loaded).refreshFailed)
        assertTrue(catalog.contains(project, target))
        status = 404
        changes.emit(ChatChanges(workspaceSkills = true))
        testScheduler.runCurrent()
        assertNull(catalog.initial(project))
        assertFalse(catalog.contains(project, target))
        visit.cancelAndJoin()
        assertEquals(ComposerSkills.Loading, catalog.initial(project))
    }

    @Test
    fun pendingInputDefersNewHitsAndRefreshOnlyWithdrawsMissingIdentities() {
        val original = ComposerSkill(target, "Original")
        val skills = ComposerSkills.Loaded(listOf(original))
        val picker = WorkflowSuggestionPresentation("review")
        fun display(state: ComposerSkills, pending: Boolean = false): List<SlashMatch> {
            val shown = picker.display(directory, state, pending)
            picker.commit(shown, visible = true)
            return shown.candidates.rows
        }
        val first = display(ComposerSkills.Loading)
        assertEquals(listOf("workflow"), first.map { it.id })
        assertEquals(first, display(skills, pending = true))
        val ready = display(skills)
        assertEquals(listOf("review-pr", "review"), ready.map { it.name })
        val added = ComposerSkill(target.copy(name = "review-app"))
        val changed = ComposerSkills.Loaded(listOf(added, original.copy(description = "Updated")))
        assertEquals(ready, display(changed))
        val reopened =
            WorkflowSuggestionPresentation("review").display(directory, changed).candidates
        assertEquals("Updated", (reopened.rows.first() as SkillMatch).skill.description)
        assertEquals(3, reopened.rows.size)
        val rebound = ComposerSkill(target.copy(scope = "personal", path = "~/mine"))
        assertEquals(first, display(ComposerSkills.Loaded(listOf(rebound)), pending = true))
    }

    @Test
    fun recoveredWorkflowsFollowSkillsThatSurvivedLossOfWorkflowAccess() {
        val picker = WorkflowSuggestionPresentation("review")
        val skills = ComposerSkills.Loaded(listOf(ComposerSkill(target.copy(name = "a-review"))))
        picker.commit(picker.display(directory, ComposerSkills.Loading), visible = true)
        picker.commit(picker.display(directory, skills), visible = true)
        val denied =
            picker.display(ComposerWorkflowState(failed = true, accessGeneration = 1), skills)
        picker.commit(denied, visible = true)
        assertEquals("a-review", denied.candidates.rows.single().name)
        val recovered = picker.display(directory.copy(accessGeneration = 1), skills)
        assertEquals(listOf("a-review", "review-pr"), recovered.candidates.rows.map { it.name })
    }

    @Test
    fun anUnavailableSkillSourceStaysOutOfTheOrdinaryPickerUntilTheNextQuery() {
        val picker = WorkflowSuggestionPresentation("rev")
        val ordinary = picker.display(directory, null)
        picker.commit(ordinary, visible = true)
        val skills = ComposerSkills.Loaded(listOf(ComposerSkill(target)))
        assertEquals(ordinary, picker.display(directory, skills))
        val next = WorkflowSuggestionPresentation("review").display(directory, skills)
        assertEquals(target, (next.candidates.rows.first() as SkillMatch).target)
    }

    @Test
    fun confirmedEmptySkillsDoNotPopulateUntilTheNextQuery() {
        val picker = WorkflowSuggestionPresentation("rev")
        val directory = ComposerWorkflowState()
        picker.commit(picker.display(directory, ComposerSkills.Loaded(emptyList())), visible = true)
        val updated = ComposerSkills.Loaded(listOf(ComposerSkill(target)))
        assertTrue(picker.display(directory, updated).candidates.rows.isEmpty())
        val next = WorkflowSuggestionPresentation("re").display(directory, updated)
        assertEquals(target, (next.candidates.rows.single() as SkillMatch).target)
    }
}
