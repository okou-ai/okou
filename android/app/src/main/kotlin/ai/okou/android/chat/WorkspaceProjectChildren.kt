package ai.okou.android.chat

import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal fun deleteWorkspaceProject(
    chats: ChatListModel,
    composer: ChatComposerModel?,
    projectId: String,
    activeDraft: ComposerTarget?,
    onRecovered: (ComposerTarget) -> Unit,
) {
    chats.deleteProject(projectId) {
        // Migrate before the list publishes optimistic removal.
        if (
            activeDraft != null &&
                composer?.recoverDeletedProjectDraft(activeDraft) { it == projectId } == true
        )
            onRecovered(activeDraft)
    }
}

internal fun ProjectListUiState.isDeletedForDraft(id: String): Boolean {
    if (isDeleting(id)) return true
    if (source != ChatListSource.Network || phase != ChatReadPhase.Ready) return false
    if (
        creation?.id == id &&
            (creation.phase.inProgress || creation.phase == ProjectCreatePhase.Unconfirmed)
    )
        return false
    return rows.none { it.id == id }
}

internal fun ChatComposerModel.observeProjectDraftRecovery(
    target: ComposerTarget,
    chats: ChatListModel,
    active: () -> Boolean,
    onRecovered: () -> Unit,
) = viewModelScope.launch {
    val projects = chats.uiState.map { it.projectList }.distinctUntilChanged()
    combine(uiState, projects) { _, list -> list }
        .collect { list ->
            if (active() && recoverDeletedProjectDraft(target, list::isDeletedForDraft))
                onRecovered()
        }
}

internal enum class ProjectChildStatus {
    Expand,
    Retire,
    Missing,
    Waiting,
}

internal fun ChatListUiState.projectChildStatus(
    projectId: String,
    child: NewProjectChild,
): ProjectChildStatus {
    val confirmed = confirmedThreads.firstOrNull { it.id == child.threadId }
    return when {
        confirmed == null ->
            if (listPhase == ChatReadPhase.Ready) ProjectChildStatus.Missing
            else ProjectChildStatus.Waiting
        confirmed.hidden == true || confirmed.projectId != projectId -> ProjectChildStatus.Retire
        projects.any { it.id == projectId } -> ProjectChildStatus.Expand
        else -> ProjectChildStatus.Waiting
    }
}

private data class ProjectChildSettlement(
    val settled: Map<String, NewProjectChild>,
    val missing: Map<String, NewProjectChild>,
    val confirmedAt: Long?,
)

internal fun CoroutineScope.reconcileWorkspaceProjectChildren(
    composer: ChatComposerModel,
    chats: ChatListModel,
    expansion: ProjectExpansionModel,
    current: () -> Boolean,
) = launch {
    val intents =
        composer.uiState
            .map { it.journal?.awaitingProjectChildren.orEmpty() }
            .distinctUntilChanged()
    combine(intents, chats.uiState) { awaiting, list ->
            if (awaiting.isEmpty()) return@combine null
            val status = awaiting.mapValues { (id, child) -> list.projectChildStatus(id, child) }
            val settled = awaiting.filterKeys {
                status[it] == ProjectChildStatus.Expand || status[it] == ProjectChildStatus.Retire
            }
            val missing = awaiting.filterKeys { status[it] == ProjectChildStatus.Missing }
            ProjectChildSettlement(
                settled,
                missing,
                list.confirmedAt.takeIf { missing.isNotEmpty() },
            )
        }
        .distinctUntilChanged()
        .collectLatest { settlement ->
            if (settlement == null || !current()) return@collectLatest
            if (settlement.settled.isNotEmpty()) {
                val intentsNow = composer.uiState.value.journal?.awaitingProjectChildren.orEmpty()
                val list = chats.uiState.value
                val settled = buildMap {
                    for ((id, child) in settlement.settled) {
                        if (intentsNow[id] != child) continue
                        when (list.projectChildStatus(id, child)) {
                            ProjectChildStatus.Expand -> {
                                expansion.setExpanded(id, true)
                                put(id, child)
                            }
                            ProjectChildStatus.Retire -> put(id, child)
                            else -> Unit
                        }
                    }
                }
                composer.acknowledgeProjectChildren(settled)
                return@collectLatest
            }
            for ((id, child) in settlement.missing) {
                if (
                    chats.acceptedChatIsMissing(child.threadId) == true &&
                        chats.uiState.value.projectChildStatus(id, child) ==
                            ProjectChildStatus.Missing
                ) {
                    composer.acknowledgeProjectChildren(mapOf(id to child))
                    return@collectLatest
                }
            }
        }
}
