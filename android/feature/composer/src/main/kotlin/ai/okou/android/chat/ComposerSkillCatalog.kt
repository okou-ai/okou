package ai.okou.android.chat

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.generated.ProjectSkills
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.rerunWhileRetriesRemain
import ai.okou.android.api.targetUnavailable
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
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
    private inner class Entry(project: SkillProject) {
        val state = MutableStateFlow<ComposerSkills?>(null)
        var visits = 0
        var readers = 0
        val request: CoalescedRead<ComposerSkills.Loaded> =
            CoalescedRead(
                scope = scope,
                canRead = { readers > 0 && authorized() },
                read = { read(project.id).toSuggestions(project.id) },
                onSuccess = { result ->
                    if (!request.pending) {
                        cache.put(project, result)
                        state.value = result
                    }
                },
                isAccessDenied = { it is ApiFailure && it.targetUnavailable() },
                onFailure = { failure, denied ->
                    val previous = state.value as? ComposerSkills.Loaded
                    if (failure.isWorkspaceSessionFailure() || denied) {
                        cache.remove(project)
                        state.value =
                            if (failure is ApiFailure.Http && failure.status == 404) null
                            else ComposerSkills.Failed
                    } else {
                        state.value = previous?.copy(refreshFailed = true) ?: ComposerSkills.Failed
                    }
                },
                onSessionFailure = onFailure,
                rerunPendingOnFailure = ::rerunWhileRetriesRemain,
            )
    }

    private val cache = TimedLruSnapshots<SkillProject, ComposerSkills.Loaded>(8, clock)
    private val active = mutableMapOf<SkillProject, Entry>()

    init {
        scope.launch {
            changes.collect { change ->
                // Personal skills can affect several projects. Like Web, refresh mounted readers.
                if (change.workspaceSkills) cache.clear()
                if (change.workspaceSkills || change.resync) {
                    active.values.forEach { it.request.refresh() }
                }
            }
        }
    }

    fun initial(project: SkillProject): ComposerSkills? {
        if (!authorized()) return null
        val entry = active[project]
        if (entry != null && entry.readers > 0) return entry.state.value
        return cache.getFresh(project)
            ?: if (project.connectionId != null && project.path != null) ComposerSkills.Loading
            else ComposerSkills.Checking
    }

    // A slash token outlives its foreground collector. Several tokens can share one project.
    inner class Visit(private val project: SkillProject) {
        private var entry: Entry? = null

        val results: Flow<ComposerSkills?> = flow {
            if (!authorized()) return@flow
            val current = active.getOrPut(project) { Entry(project) }
            if (entry == null) {
                entry = current
                current.visits++
            }
            if (current.readers == 0) current.state.value = initial(project)
            try {
                if (current.readers++ == 0) current.request.join()
                emitAll(current.state)
            } finally {
                if (--current.readers == 0) {
                    current.request.cancel(keepScheduledRetry = authorized())
                }
            }
        }

        fun close() {
            val current = entry ?: return
            entry = null
            if (--current.visits == 0) {
                active.remove(project)
                current.request.cancel()
            }
        }
    }

    fun contains(project: SkillProject, target: ComposerMentionTarget.WorkspaceSkill): Boolean {
        val entry = active[project]?.takeIf { it.readers > 0 } ?: return false
        val latest = entry.state.value as? ComposerSkills.Loaded ?: return false
        return authorized() && latest.skills.any { it.target == target }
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
