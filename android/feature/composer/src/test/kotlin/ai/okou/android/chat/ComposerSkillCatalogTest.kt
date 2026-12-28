package ai.okou.android.chat

import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import kotlin.time.Duration.Companion.minutes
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
    fun confirmedEmptyIsWarmOnlyForTheSameFolderUntilTenMinutesAfterReading() = runTest {
        val catalog = catalog { result.copy(skills = emptyList()) }
        val empty = ComposerSkills.Loaded(emptyList())
        assertEquals(empty, catalog.observe(project).first { it is ComposerSkills.Loaded })
        clock += 9.minutes
        assertEquals(empty, catalog.initial(project))
        assertEquals(ComposerSkills.Loading, catalog.initial(project.copy(id = "other")))
        val actual = catalog.initial(project.copy(connectionId = "different"))
        assertEquals(ComposerSkills.Loading, actual)
        assertEquals(ComposerSkills.Loading, catalog.initial(project.copy(path = "/other")))
        clock += 1.minutes
        assertEquals(ComposerSkills.Loading, catalog.initial(project))
    }

    @Test
    fun activeReadersShareOneReadAndOnlyTheLastDepartureStopsIt() = runTest {
        val gate = CompletableDeferred<ProjectSkills>()
        var reads = 0
        val catalog = catalog {
            reads++
            gate.await()
        }
        val first = backgroundScope.launch { catalog.observe(project).collect {} }
        val second = backgroundScope.launch { catalog.observe(project).collect {} }
        testScheduler.runCurrent()
        first.cancelAndJoin()
        gate.complete(result)
        testScheduler.runCurrent()
        assertEquals(1, reads)
        assertTrue(catalog.contains(project, target))
        clock += 10.minutes
        assertTrue(catalog.contains(project, target))
        second.cancelAndJoin()
        assertFalse(catalog.contains(project, target))
        assertEquals(ComposerSkills.Loading, catalog.initial(project))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun skillChangesDuringServerBackoffAreCoveredByTheRetry() = runTest {
        val attempts = mutableListOf<Long>()
        val catalog = catalog {
            attempts += currentTime
            if (attempts.size == 1) throw ApiFailure.Http(429, null, null, 7)
            result
        }
        val visit = backgroundScope.launch { catalog.observe(project).collect {} }
        runCurrent()
        advanceTimeBy(1_000)
        changes.emit(ChatChanges(workspaceSkills = true))
        changes.emit(ChatChanges(resync = true))
        advanceTimeBy(6_000)
        assertEquals(listOf(0L), attempts)
        runCurrent()
        assertEquals(listOf(0L, 7_000L), attempts)
        assertTrue(catalog.contains(project, target))
        visit.cancelAndJoin()
    }

    @Test
    fun invalidationSupersedesLateReadsAndDoesNotFetchForClosedProjects() = runTest {
        val stale = CompletableDeferred<ProjectSkills>()
        var reads = 0
        val catalog = catalog {
            if (++reads == 1) withContext(NonCancellable) { stale.await() }
            else result.copy(skills = listOf(item.copy(path = "moved")))
        }
        val visit = backgroundScope.launch { catalog.observe(project).collect {} }
        testScheduler.runCurrent()
        changes.emit(ChatChanges(workspaceSkills = true))
        testScheduler.runCurrent()
        stale.complete(result)
        testScheduler.runCurrent()
        assertFalse(catalog.contains(project, target))
        assertTrue(catalog.contains(project, target.copy(path = "moved")))
        visit.cancelAndJoin()
        changes.emit(ChatChanges(workspaceSkills = true))
        testScheduler.runCurrent()
        assertEquals(2, reads)
        assertEquals(ComposerSkills.Loading, catalog.initial(project))
    }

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
    fun aRecoveredSkillFollowsTheRemainingWorkflowEvenIfSkillsOriginallyArrivedFirst() {
        val skills = ComposerSkills.Loaded(listOf(ComposerSkill(target)))
        for (skillsFirst in listOf(false, true)) {
            val picker = WorkflowSuggestionPresentation("review")
            if (skillsFirst) {
                picker.commit(picker.display(ComposerWorkflowState(), skills), visible = true)
                picker.commit(picker.display(directory, skills), visible = true)
            }
            val failed = picker.display(directory, ComposerSkills.Failed)
            picker.commit(failed, visible = true)
            assertEquals("workflow", failed.candidates.rows.single().id)
            val recovered = picker.display(directory, skills)
            assertEquals(listOf("review-pr", "review"), recovered.candidates.rows.map { it.name })
        }
        val next = WorkflowSuggestionPresentation("review").display(directory, skills)
        assertEquals(listOf("review", "review-pr"), next.candidates.rows.map { it.name })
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
    fun lateWorkflowsCannotAlphabetizeSkillsAlreadyRankedByMatch() {
        val partial = ComposerSkill(target.copy(name = "a-review"))
        val exact = ComposerSkill(target)
        val skills = ComposerSkills.Loaded(listOf(partial, exact))
        val picker = WorkflowSuggestionPresentation("review")
        val first = picker.display(ComposerWorkflowState(), skills)
        assertEquals(listOf("review", "a-review"), first.candidates.rows.map { it.name })
        picker.commit(first, visible = true)
        val workflows = listOf(ComposerWorkflowChoice("workflow", "review"))
        val directory =
            ComposerWorkflowState(
                ComposerWorkflowCatalogSnapshot(workflows, emptyList()),
            )
        val loaded = picker.display(directory, skills)
        assertEquals(first.candidates.rows, loaded.candidates.rows.take(2))
        assertEquals("workflow", loaded.candidates.rows.last().id)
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

    @Test
    fun mixedSourceFuzzyMatchingPreservesDigitRunsRangesAndOrderAcrossRefreshes() {
        val composerWorkflowChoices =
            listOf(
                ComposerWorkflowChoice("wf-exact", "v123"),
                ComposerWorkflowChoice("wf-fuzzy", "v-123-run"),
                ComposerWorkflowChoice("wf-split", "v1-23-run"),
                ComposerWorkflowChoice("wf-desc", "audit", description = "Use v123 mode"),
            )
        val workflows = ComposerWorkflowCatalogSnapshot(composerWorkflowChoices)
        val composerSkills =
            listOf(
                ComposerSkill(target.copy(name = "v123-check", path = "a/SKILL.md")),
                ComposerSkill(target.copy(name = "v-123-skill", path = "b/SKILL.md")),
                ComposerSkill(target.copy(name = "v1-2-3", path = "c/SKILL.md")),
                ComposerSkill(target.copy(name = "helper", path = "d/SKILL.md"), "Supports v123"),
            )
        val skills = ComposerSkills.Loaded(composerSkills)

        assertEquals(
            listOf(
                Triple("v123", 0, listOf(0..3)),
                Triple("v123-check", 1, listOf(0..3)),
                Triple("audit", 3, emptyList()),
                Triple("v-123-run", 3, listOf(0..0, 2..4)),
                Triple("helper", 3, emptyList()),
                Triple("v-123-skill", 3, listOf(0..0, 2..4)),
            ),
            workflows.slashCandidates("v123", skills, SlashOrder.Ranked).rows.map {
                Triple(it.name, it.rank, it.ranges)
            },
        )
        assertEquals(
            listOf("v123", "audit", "v-123-run", "v123-check", "helper", "v-123-skill"),
            workflows.slashCandidates("v123", skills, SlashOrder.WorkflowsFirst).rows.map {
                it.name
            },
        )
        assertEquals(
            listOf("v123-check", "helper", "v-123-skill", "v123", "audit", "v-123-run"),
            workflows.slashCandidates("v123", skills, SlashOrder.SkillsFirst).rows.map { it.name },
        )

        val picker = WorkflowSuggestionPresentation("v123")
        val initial = picker.display(ComposerWorkflowState(workflows), ComposerSkills.Loading)
        picker.commit(initial, visible = true)
        assertEquals(listOf("v123", "audit", "v-123-run"), initial.candidates.rows.map { it.name })

        val combined = picker.display(ComposerWorkflowState(workflows), skills)
        picker.commit(combined, visible = true)
        assertEquals(
            listOf(
                Triple("v123", 0, listOf(0..3)),
                Triple("audit", 3, emptyList()),
                Triple("v-123-run", 3, listOf(0..0, 2..4)),
                Triple("v123-check", 1, listOf(0..3)),
                Triple("helper", 3, emptyList()),
                Triple("v-123-skill", 3, listOf(0..0, 2..4)),
            ),
            combined.candidates.rows.map { Triple(it.name, it.rank, it.ranges) },
        )

        val narrowed =
            ComposerWorkflowCatalogSnapshot(
                workflows.workflows.filterNot { it.id == "wf-exact" } +
                    ComposerWorkflowChoice("wf-added", "v123-new"),
            )
        val refreshed = picker.display(ComposerWorkflowState(narrowed), skills)
        val expected = listOf("audit", "v-123-run", "v123-check", "helper", "v-123-skill")
        assertEquals(expected, refreshed.candidates.rows.map { it.name })
    }
}
