package ai.okou.android.chat

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ProjectSkills
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.targetUnavailable
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch

/** Owned by one authorized workspace composer. Only open projects keep a live read. */
internal class ComposerSkillCatalog(
    private val scope: CoroutineScope,
    private val read: suspend (String) -> ProjectSkills,
    changes: Flow<ChatChanges>,
    private val authorized: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    clock: TimeSource = MemorySnapshotClock,
) {
    private class Entry(initial: ComposerSkills?) {
        val state = MutableStateFlow(initial)
        var readers = 0
        var request: Job? = null
    }

    private val cache = TimedLruSnapshots<SkillProject, ComposerSkills.Loaded>(8, clock)
    private val active = mutableMapOf<SkillProject, Entry>()

    init {
        scope.launch {
            changes.collect { change ->
                // Personal skills can affect several projects. Like Web, refresh mounted readers.
                if (change.workspaceSkills) cache.clear()
                if (change.workspaceSkills || change.resync) {
                    active.forEach { (project, entry) -> refresh(project, entry) }
                }
            }
        }
    }

    fun initial(project: SkillProject): ComposerSkills? {
        if (!authorized()) return null
        active[project]?.let {
            return it.state.value
        }
        return cache.getFresh(project)
            ?: if (project.connectionId != null && project.path != null) ComposerSkills.Loading
            else ComposerSkills.Checking
    }

    fun observe(project: SkillProject): Flow<ComposerSkills?> = flow {
        if (!authorized()) return@flow
        val entry = active.getOrPut(project) { Entry(initial(project)) }
        try {
            if (entry.readers++ == 0) refresh(project, entry)
            emitAll(entry.state)
        } finally {
            if (--entry.readers == 0) {
                active.remove(project)
                entry.request?.cancel()
            }
        }
    }

    fun contains(project: SkillProject, target: ComposerMentionTarget.WorkspaceSkill): Boolean {
        val latest = active[project]?.state?.value as? ComposerSkills.Loaded ?: return false
        return authorized() && latest.skills.any { it.target == target }
    }

    private fun refresh(project: SkillProject, entry: Entry) {
        entry.request?.cancel()
        entry.request = scope.launch {
            val result =
                try {
                    readWithBoundedRetry(authorized) { read(project.id) }.toSuggestions(project.id)
                } catch (failure: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    if (!authorized()) return@launch
                    val previous = entry.state.value as? ComposerSkills.Loaded
                    if (failure.isWorkspaceSessionFailure() || failure.targetUnavailable()) {
                        cache.remove(project)
                        entry.state.value =
                            if (failure is ApiFailure.Http && failure.status == 404) null
                            else ComposerSkills.Failed
                        if (failure.isWorkspaceSessionFailure()) onFailure(failure)
                    } else {
                        entry.state.value =
                            previous?.copy(refreshFailed = true) ?: ComposerSkills.Failed
                    }
                    return@launch
                }
            currentCoroutineContext().ensureActive()
            if (!authorized()) return@launch
            cache.put(project, result)
            entry.state.value = result
        }
    }
}

private fun ProjectSkills.toSuggestions(expectedId: String): ComposerSkills.Loaded {
    if (projectId != expectedId) throw ApiFailure.IncompatibleResponse()
    val suggestions = skills.map {
        val target =
            ComposerMentionTarget.WorkspaceSkill(
                projectId,
                it.name,
                it.path,
                it.scope.name.lowercase(),
            )
        if (!target.isValidMention()) throw ApiFailure.IncompatibleResponse()
        ComposerSkill(
            target,
            it.description?.takeIf(String::isNotBlank),
            it.argumentHint?.takeIf(String::isNotBlank),
        )
    }
    return ComposerSkills.Loaded(suggestions)
}
