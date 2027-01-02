package ai.okou.android.chat

import ai.okou.android.CHAT_PROJECT
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.*
import ai.okou.android.api.httpError
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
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

    private fun TestScope.throttledCatalog(
        times: MutableList<Long>,
        authorized: () -> Boolean = { true },
    ) =
        ComposerSkillCatalog(
            this,
            {
                times += currentTime
                throw httpError(429, retryAfter = 9)
            },
            emptyFlow(),
            authorized,
            { throw it },
            clock,
        )

    @Test
    fun resumeAndResyncCannotExtendAnExhaustedProjectRead() = runTest {
        val times = mutableListOf<Long>()
        val last = CompletableDeferred<Unit>()
        val catalog = catalog {
            times += currentTime
            if (times.size == 3) last.await()
            if (times.size <= 3) throw httpError(429, retryAfter = 9)
            result
        }
        val visit = catalog.Visit(project)
        fun observe() = backgroundScope.launch { visit.results.collect {} }
        val first = observe()
        advanceTimeBy(1_000)
        first.cancelAndJoin()
        advanceTimeBy(10_000)
        val resumed = observe()
        advanceTimeBy(9_000)
        runCurrent()
        changes.emit(ChatChanges(resync = true))
        runCurrent()
        last.complete(Unit)
        runCurrent()
        assertEquals(listOf(0L, 11_000L, 20_000L), times)
        assertEquals(ComposerSkills.Failed, catalog.initial(project))

        changes.emit(ChatChanges(workspaceSkills = true))
        runCurrent()
        assertTrue(catalog.contains(project, target))
        resumed.cancelAndJoin()
        assertFalse(catalog.contains(project, target))
        assertTrue(catalog.initial(project) is ComposerSkills.Loaded)
        changes.emit(ChatChanges(workspaceSkills = true))
        runCurrent()
        assertEquals(ComposerSkills.Loading, catalog.initial(project))
        assertEquals(4, times.size)
        visit.close()
    }

    @Test
    fun onlyTheLastVisitReleasesTheProjectRetry() = runTest {
        val times = mutableListOf<Long>()
        val catalog = throttledCatalog(times)
        val first = catalog.Visit(project)
        val second = catalog.Visit(project)
        val one = backgroundScope.launch { first.results.collect {} }
        val two = backgroundScope.launch { second.results.collect {} }
        advanceTimeBy(1_000)
        one.cancelAndJoin()
        first.close()
        advanceTimeBy(9_000)
        assertEquals(listOf(0L, 9_000L), times)
        two.cancelAndJoin()
        advanceTimeBy(10_000)
        assertEquals(listOf(0L, 9_000L), times)
        second.close()

        val next = catalog.Visit(project)
        val reader = launch { next.results.collect() }
        advanceUntilIdle()
        assertEquals(listOf(0L, 9_000L, 20_000L, 29_000L, 38_000L), times)
        assertEquals(ComposerSkills.Failed, catalog.initial(project))
        reader.cancelAndJoin()
        next.close()
    }

    @Test
    fun losingAccessWhenTheReaderLeavesRetiresTheRetry() = runTest {
        var authorized = true
        val times = mutableListOf<Long>()
        val catalog = throttledCatalog(times) { authorized }
        val visit = catalog.Visit(project)
        val reader = launch { visit.results.collect() }
        advanceTimeBy(1_000)
        authorized = false
        reader.cancelAndJoin()
        assertNull(catalog.initial(project))
        assertFalse(catalog.contains(project, target))

        authorized = true
        val resumed = launch { visit.results.collect() }
        advanceUntilIdle()
        assertEquals(listOf(0L, 1_000L, 10_000L, 19_000L), times)
        assertEquals(ComposerSkills.Failed, catalog.initial(project))
        resumed.cancelAndJoin()
        visit.close()
    }

    @Test
    fun refreshFailureKeepsTheOldTargetUntilAccessIsWithdrawn() = runTest {
        var status = 200
        val catalog = catalog {
            if (status != 200) throw ApiFailure.Http(status, null, null, null)
            result
        }
        val visit = catalog.Visit(project)
        val reader = backgroundScope.launch { visit.results.collect {} }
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
        reader.cancelAndJoin()
        visit.close()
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
