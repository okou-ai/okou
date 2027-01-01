package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.CreateProjectRequest
import ai.okou.android.api.generated.ReorderProjectRequest
import ai.okou.android.api.generated.ReorderProjectRequestSide
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.markContentReadStart
import ai.okou.android.nextPaneFeedbackOrder
import android.util.Log
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ProjectCreatePhase {
    Creating,
    Checking,
    Rejected,
    Unconfirmed,
    Confirmed;

    val inProgress: Boolean
        get() = this == Creating || this == Checking
}

internal data class ProjectCreation(
    private val request: CreateProjectRequest,
    val phase: ProjectCreatePhase,
) {
    val id
        get() = request.id

    val fromThreadId
        get() = request.fromThreadId

    val pendingRequest
        get() = request.takeIf { phase.inProgress || phase == ProjectCreatePhase.Unconfirmed }

    fun matches(name: String, fromThreadId: String?, folder: ProjectFolder?): Boolean =
        request.name == name &&
            request.fromThreadId == fromThreadId &&
            folder.matchesBinding(request.deviceId, request.path)
}

internal data class ProjectRenameRejection(val projectId: String, val eventId: String)

internal class ProjectDeleteFeedback(val projectId: String, val eventId: String) {
    val feedbackOrder = nextPaneFeedbackOrder()
}

@ConsistentCopyVisibility
data class ProjectListUiState
internal constructor(
    val rows: List<ConfirmedProject> = emptyList(),
    val phase: ChatReadPhase = ChatReadPhase.Idle,
    internal val skeletonStartedAt: TimeMark? = null,
    val source: ChatListSource? = null,
    internal val refreshFailureOrder: Long? = null,
    internal val renamingId: String? = null,
    internal val pendingDeletes: Map<String, String> = emptyMap(),
    internal val confirmedDeleteIds: Set<String> = emptySet(),
    internal val confirmedRenameIds: Map<String, String> = emptyMap(),
    internal val renameRejection: ProjectRenameRejection? = null,
    internal val deleteFeedback: List<ProjectDeleteFeedback> = emptyList(),
    internal val creation: ProjectCreation? = null,
    internal val hasArchiveMetadata: Boolean = false,
    internal val organizingProjectIds: Set<String> = emptySet(),
    internal val archivingProjectId: String? = null,
    internal val organizationFailure: Long? = null,
) {
    constructor(
        rows: List<ConfirmedProject> = emptyList(),
        phase: ChatReadPhase = ChatReadPhase.Idle,
        source: ChatListSource? = null,
    ) : this(
        rows = rows,
        phase = phase,
        skeletonStartedAt = null,
        source = source,
        hasArchiveMetadata = source == ChatListSource.Network,
    )

    val hasCreation: Boolean
        get() = creation != null

    val hasConfirmedCreation: Boolean
        get() = creation?.phase == ProjectCreatePhase.Confirmed

    fun isDeletedForDraft(id: String): Boolean {
        if (isDeleting(id)) return true
        if (source != ChatListSource.Network || phase != ChatReadPhase.Ready) return false
        if (creation?.pendingRequest?.id == id) return false
        return rows.none { it.id == id }
    }

    fun canRename(id: String): Boolean =
        source != null && renamingId == null && !isDeleting(id) && id !in organizingProjectIds

    fun canDelete(id: String): Boolean =
        source != null && renamingId != id && !isDeleting(id) && id !in organizingProjectIds

    fun canOrganize(id: String): Boolean =
        source != null && hasArchiveMetadata && !organizing && renamingId != id && !isDeleting(id)

    val organizing: Boolean
        get() = organizingProjectIds.isNotEmpty()

    internal val deletingProjectIds: Set<String>
        get() =
            when {
                pendingDeletes.isEmpty() -> confirmedDeleteIds
                confirmedDeleteIds.isEmpty() -> pendingDeletes.keys
                else -> confirmedDeleteIds + pendingDeletes.keys
            }

    // Pending and acknowledged deletes stay hidden until both Project and chat feeds catch up.
    fun isDeleting(id: String): Boolean = id in pendingDeletes || id in confirmedDeleteIds
}

/** Project synchronization and writes share the authorized workspace lifetime. */
internal class ProjectListOwner(
    private val service: ChatListService,
    private val cache: ProjectListCache,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val onFailure: (Exception) -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val wallMillis: () -> Long,
    private val syncChatsAfterDelete: suspend () -> Unit,
    private val onChatMembershipChanged: () -> Unit,
    private val hasConfirmedProjectChildren: (String) -> Boolean,
    private val isListPaneOpen: () -> Boolean,
    private val visibleListFeedbackScope: () -> Any?,
    private val readState: () -> ProjectListUiState,
    private val publish: (ProjectListUiState) -> Unit,
) {
    private val stateUpdates = MutableStateFlow(0L)

    // Write through to the list snapshot so all Project consumers observe the same transition.
    private var state: ProjectListUiState
        get() = readState()
        set(value) {
            publish(value)
            stateUpdates.value++
        }

    private var confirmedProjects: ConfirmedProjects? = null
    private var persistedCacheEpoch: Long? = null
    private val createRequest
        get() = state.creation?.pendingRequest

    private val createReceipts = mutableMapOf<String, ConfirmedProject>()
    private val renameReceipts = mutableMapOf<String, ProjectRenameReceipt>()
    private var projectRename: ProjectRename? = null
    private var organization: PendingOrganization? = null
    private var projectsRestoreJob: Job? = null
    private var projectsJob: Job? = null
    private val projectSync = ProjectSync(service, dispatcher)
    private val projectInvalidations = Channel<Unit>(Channel.CONFLATED)
    private var projectsInvalidated = false

    private sealed interface Organization {
        val id: String

        data class Archive(override val id: String, val archived: Boolean) : Organization

        data class Move(
            override val id: String,
            val target: String,
            val side: ReorderProjectRequestSide,
        ) : Organization
    }

    private data class PendingOrganization(val action: Organization, val eventId: String)

    private data class ConfirmedProjects(
        val checkpoint: ProjectCheckpoint,
        val rows: List<ConfirmedProject>,
        val hasArchiveMetadata: Boolean,
    )

    private data class ProjectRename(val id: String, val name: String, val eventId: String) {
        val submission: RenameSubmission
            get() = RenameSubmission(eventId, name)
    }

    private data class ProjectRenameReceipt(
        val eventId: String,
        val snapshotCursor: ChatCursor,
        val name: String,
        val laterNameUpdatedAt: ChatTimestamp?,
    )

    init {
        scope.launch {
            for (ignored in projectInvalidations) {
                while (projectsJob?.isCompleted == false) projectsJob?.join()
                if (current() && projectsInvalidated) {
                    refresh()
                    projectsJob?.join()
                }
            }
        }
    }

    fun invalidate() {
        projectsInvalidated = true
        projectInvalidations.trySend(Unit)
    }

    fun archive(id: String, archived: Boolean): Boolean {
        if (state.rows.none { it.id == id && (it.archived == true) != archived }) return false
        return organize(Organization.Archive(id, archived))
    }

    fun move(id: String, up: Boolean): Boolean {
        val visible = state.rows.filter { it.archived != true }
        val index = visible.indexOfFirst { it.id == id }
        if (index < 0) return false
        val target = visible.getOrNull(index + if (up) -1 else 1) ?: return false
        val side = if (up) ReorderProjectRequestSide.BEFORE else ReorderProjectRequestSide.AFTER
        return organize(Organization.Move(id, target.id, side))
    }

    private fun organize(action: Organization): Boolean {
        val snapshot = state
        val affectedIds =
            when (action) {
                is Organization.Archive -> setOf(action.id)
                is Organization.Move -> setOf(action.id, action.target)
            }
        if (!current() || affectedIds.any { !snapshot.canOrganize(it) }) return false
        val feedbackScope = visibleListFeedbackScope()
        val pending = PendingOrganization(action, newProjectOperationId(wallMillis()))
        organization = pending
        // Keep operands gated even if the feed settles the projection before this request finishes.
        publishProjects(
            snapshot.copy(organizingProjectIds = affectedIds, organizationFailure = null),
        )
        scope.launch {
            var failed = false
            try {
                val failure =
                    retryProjectOperation(
                        pending.eventId,
                        isConfirmedByFeed = {
                            organization !== pending || hasProjectReceipt(pending.eventId)
                        },
                    ) {
                        when (action) {
                            is Organization.Archive ->
                                service.setProjectArchived(
                                    action.id,
                                    action.archived,
                                    pending.eventId,
                                )
                            is Organization.Move ->
                                service.reorderProject(
                                    action.id,
                                    ReorderProjectRequest(
                                        pending.eventId,
                                        action.target,
                                        action.side,
                                    ),
                                )
                        }
                    }
                val acknowledged = failure == null
                if (failure != null) {
                    requireCurrent()
                    if (failure.isWorkspaceSessionFailure()) onFailure(failure)
                    requireCurrent()
                    if (organization !== pending) return@launch
                    if (failure.rejectsProjectMutation()) {
                        failed = true
                        return@launch
                    }
                }
                // Finish any older read before verifying the write against the canonical feed.
                projectsJob?.join()
                requireCurrent()
                if (organization === pending && !hasProjectReceipt(pending.eventId)) {
                    refresh(reportFailure = false)
                    projectsJob?.join()
                    requireCurrent()
                    failed =
                        organization === pending &&
                            !hasProjectReceipt(pending.eventId) &&
                            (state.phase != ChatReadPhase.Ready || !acknowledged)
                }
            } finally {
                if (organization === pending) organization = null
                if (current()) {
                    publishProjects(
                        state.copy(
                            organizingProjectIds = emptySet(),
                            organizationFailure =
                                if (
                                    failed &&
                                        feedbackScope != null &&
                                        feedbackScope === visibleListFeedbackScope()
                                )
                                    nextPaneFeedbackOrder()
                                else null,
                        ),
                    )
                }
            }
        }
        return true
    }

    private fun projectOrganization(rows: List<ConfirmedProject>): List<ConfirmedProject> =
        when (val action = organization?.action) {
            null -> rows
            is Organization.Archive ->
                rows.map { project ->
                    if (project.id != action.id) project
                    else project.copy(archived = action.archived)
                }
            is Organization.Move -> {
                val moved = rows.firstOrNull { it.id == action.id }
                val others = rows.filterNot { it.id == action.id }
                val target = others.indexOfFirst { it.id == action.target }
                if (moved == null || target == -1) rows
                else
                    others.toMutableList().apply {
                        add(
                            target + if (action.side == ReorderProjectRequestSide.AFTER) 1 else 0,
                            moved,
                        )
                    }
            }
        }

    fun restore(afterChatCache: Job) {
        projectsRestoreJob = scope.launch {
            try {
                // Both cache reads use the store mutex. Give first chat display priority.
                afterChatCache.join()
                requireCurrent()
                if (state.source == ChatListSource.Network) return@launch
                val cached = cache.loadProjects() ?: return@launch
                requireCurrent()
                if (state.source == ChatListSource.Network) return@launch
                val restored =
                    cached.rows?.let {
                        ConfirmedProjects(cached.checkpoint, it, cached.hasArchiveMetadata)
                    } ?: replayConfirmedProjects(cached.checkpoint, cached.hasArchiveMetadata)
                requireCurrent()
                if (state.source != ChatListSource.Network) {
                    confirmedProjects = restored
                    persistedCacheEpoch = cached.databaseEpoch
                    publishProjects(state.copy(source = ChatListSource.Cache))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (current()) {
                    if (state.source != ChatListSource.Network) persistedCacheEpoch = null
                    Log.w("ProjectListOwner", "Could not read the Project list cache")
                }
            }
        }
    }

    private suspend fun replayConfirmedProjects(
        checkpoint: ProjectCheckpoint,
        hasArchiveMetadata: Boolean = true,
    ): ConfirmedProjects =
        withContext(dispatcher) {
            ConfirmedProjects(checkpoint, replayProjects(checkpoint), hasArchiveMetadata)
        }

    private suspend fun persistProjects(candidate: ConfirmedProjects): ConfirmedProjects =
        try {
            val savedEpoch = cache.saveProjectsWithEpoch(candidate.checkpoint, wallMillis())
            if (savedEpoch != null) {
                requireCurrent()
                persistedCacheEpoch = savedEpoch
                candidate
            } else {
                val disk = cache.loadProjects()
                requireCurrent()
                val newer = disk?.takeIf {
                    it.checkpoint.cursor.seqId > candidate.checkpoint.cursor.seqId
                }
                val selected =
                    if (newer != null) {
                        newer.rows?.let {
                            ConfirmedProjects(newer.checkpoint, it, newer.hasArchiveMetadata)
                        } ?: replayConfirmedProjects(newer.checkpoint, newer.hasArchiveMetadata)
                    } else candidate
                requireCurrent()
                persistedCacheEpoch = newer?.databaseEpoch
                selected
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            requireCurrent()
            persistedCacheEpoch = null
            Log.w("ProjectListOwner", "Could not save the Project list cache")
            candidate
        }

    fun createProject(
        input: String,
        fromThreadId: String?,
        folder: ProjectFolder?,
        refreshComputers: (() -> Unit)?,
    ) {
        if (!current()) return
        val creation = state.creation
        val phase = creation?.phase
        val name = input.trimJsWhitespace()
        if (
            phase?.inProgress == true ||
                phase == ProjectCreatePhase.Confirmed ||
                name.isEmpty() ||
                !name.hasAtMostCodePoints(ProjectNameLimit)
        )
            return
        val retry =
            creation
                ?.takeIf {
                    it.phase == ProjectCreatePhase.Unconfirmed &&
                        it.matches(name, fromThreadId, folder)
                }
                ?.pendingRequest
        val request =
            retry
                ?: run {
                    val id = newProjectOperationId(wallMillis())
                    CreateProjectRequest(
                        id = id,
                        eventId = id,
                        name = name,
                        fromThreadId = fromThreadId,
                        deviceId = folder?.deviceId,
                        path = folder?.path,
                    )
                }
        submitCreation(request, retry != null, refreshComputers)
    }

    fun dismissProjectCreation() {
        if (!current() || state.creation?.phase?.inProgress == true) return
        state = state.copy(creation = null)
    }

    private fun submitCreation(
        request: CreateProjectRequest,
        checking: Boolean,
        refreshComputers: (() -> Unit)?,
    ) {
        val phase = if (checking) ProjectCreatePhase.Checking else ProjectCreatePhase.Creating
        state = state.copy(creation = ProjectCreation(request, phase))
        scope.launch {
            fun showPhase(phase: ProjectCreatePhase) {
                val creation = checkNotNull(state.creation)
                if (creation.phase != phase)
                    state = state.copy(creation = creation.copy(phase = phase))
            }
            var uncertain = checking
            var retries = 0
            while (true) {
                try {
                    val observed = if (uncertain) lookupCreatedProject(request.id) else null
                    requireCurrent()
                    if (createRequest !== request) return@launch
                    val project =
                        observed
                            ?: try {
                                showPhase(ProjectCreatePhase.Creating)
                                service.createProject(request)
                            } catch (error: Exception) {
                                if (error is CancellationException) throw error
                                if (
                                    !error.rejectsProjectMutation() &&
                                        !error.canRetryUnexecutedWrite()
                                )
                                    uncertain = true
                                throw error
                            }
                    requireCurrent()
                    if (createRequest !== request) return@launch
                    confirmCreation(project)
                    return@launch
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    requireCurrent()
                    if (createRequest !== request) return@launch
                    if (uncertain) showPhase(ProjectCreatePhase.Checking)
                    val retryDelay = dependencyRetryDelayMillis(error, retries)
                    if (retryDelay != null && retries < ChatDependencyRetryCount) {
                        retries++
                        delay(retryDelay)
                        requireCurrent()
                        if (createRequest !== request) return@launch
                        continue
                    }
                    if (error is ApiFailure.Http && error.status == 404) {
                        // A missing source chat and a revoked share both return 404.
                        if (request.deviceId != null) refreshComputers?.invoke()
                    } else if (error.isWorkspaceSessionFailure()) {
                        onFailure(error)
                    }
                    requireCurrent()
                    val observed = if (uncertain) observeCreationAfterFailure(request.id) else null
                    if (createRequest !== request) return@launch
                    if (observed != null) {
                        confirmCreation(observed)
                    } else {
                        val result =
                            if (uncertain) ProjectCreatePhase.Unconfirmed
                            else ProjectCreatePhase.Rejected
                        showPhase(result)
                    }
                    return@launch
                }
            }
        }
    }

    private suspend fun lookupCreatedProject(id: String): ConfirmedProject? {
        requireCurrent()
        confirmedRows()
            .firstOrNull { it.id == id }
            ?.let {
                return it
            }
        return try {
            service.projectDetail(id).also { requireCurrent() }
        } catch (error: ApiFailure.Http) {
            if (error.status != 404) throw error
            null
        }
    }

    private suspend fun observeCreationAfterFailure(id: String): ConfirmedProject? =
        try {
            lookupCreatedProject(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ApiFailure) {
            if (error.isWorkspaceSessionFailure()) onFailure(error)
            requireCurrent()
            null
        }

    private fun confirmCreation(project: ConfirmedProject) {
        // A feed event may have reached this owner before the write response.
        val id = project.id
        if (confirmedRows().none { it.id == id } && !hasProjectReceipt(id)) {
            createReceipts[id] = project
        }
        val creation = checkNotNull(state.creation)
        publishProjects(state.copy(creation = creation.copy(phase = ProjectCreatePhase.Confirmed)))
        invalidate()
    }

    internal fun renameProject(id: String, input: String): RenameSubmission? {
        val name = input.trimJsWhitespace()
        if (
            name.isEmpty() ||
                !name.hasAtMostCodePoints(ProjectNameLimit) ||
                state.rows.none { it.id == id && it.name.trimJsWhitespace() != name }
        )
            return null
        val rename = ProjectRename(id, name, newProjectOperationId(wallMillis()))
        return if (submitProjectRename(rename)) rename.submission else null
    }

    internal fun dismissProjectRenameRejection(rejection: ProjectRenameRejection) {
        if (current() && state.renameRejection == rejection) {
            state = state.copy(renameRejection = null)
        }
    }

    private suspend fun retryProjectOperation(
        eventId: String,
        isConfirmedByFeed: () -> Boolean,
        write: suspend () -> Unit,
    ): Exception? {
        var retries = 0
        var failure: Exception? = null
        while (true) {
            requireCurrent()
            if (isConfirmedByFeed()) return null
            if (retries > 0 && !isFreshProjectOperationId(eventId, wallMillis())) return failure
            try {
                write()
                return null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                requireCurrent()
                if (isConfirmedByFeed()) return null
                val now = wallMillis()
                val wait =
                    if (isFreshProjectOperationId(eventId, now))
                        error.boundedApiRetryDelayMillis(retries)
                    else null
                if (
                    wait != null &&
                        wait <= Long.MAX_VALUE - now &&
                        isFreshProjectOperationId(eventId, now + wait)
                ) {
                    failure = error
                    retries++
                    val confirmed =
                        withTimeoutOrNull(wait) { stateUpdates.first { isConfirmedByFeed() } }
                    if (confirmed != null) {
                        requireCurrent()
                        return null
                    }
                    continue
                }
                return error
            }
        }
    }

    private fun isDeletionConfirmedByFeed(id: String, eventId: String): Boolean =
        hasProjectReceipt(eventId) ||
            (state.source == ChatListSource.Network && confirmedRows().none { it.id == id })

    fun deleteProject(id: String, onDeleting: () -> Unit) {
        val snapshot = state
        if (!current() || !snapshot.canDelete(id) || snapshot.rows.none { it.id == id }) return
        val eventId = newProjectOperationId(wallMillis())
        onDeleting()
        publishProjects(
            snapshot.copy(
                pendingDeletes = snapshot.pendingDeletes + (id to eventId),
                deleteFeedback = snapshot.deleteFeedback.filterNot { it.projectId == id },
            ),
        )
        scope.launch {
            try {
                val failure =
                    retryProjectOperation(
                        eventId,
                        isConfirmedByFeed = { isDeletionConfirmedByFeed(id, eventId) },
                    ) {
                        service.deleteProject(id, eventId)
                    }
                requireCurrent()
                if (failure != null && failure.isWorkspaceSessionFailure()) {
                    onFailure(failure)
                    requireCurrent()
                }
                if (
                    failure is ApiFailure.Http &&
                        failure.status == 404 &&
                        !isDeletionConfirmedByFeed(id, eventId)
                ) {
                    // A concurrent deletion can remove the Project before the feed catches up.
                    projectsJob?.join()
                    requireCurrent()
                    if (!isDeletionConfirmedByFeed(id, eventId)) {
                        refresh(reportFailure = false)
                        projectsJob?.join()
                        requireCurrent()
                    }
                }
                val confirmed = failure == null || isDeletionConfirmedByFeed(id, eventId)
                val latest = state
                if (latest.pendingDeletes[id] != eventId) return@launch
                if (confirmed) {
                    createReceipts.remove(id)
                    renameReceipts.remove(id)
                    val needsOverlay =
                        latest.source != ChatListSource.Network ||
                            confirmedRows().any { it.id == id } ||
                            hasConfirmedProjectChildren(id)
                    publishProjects(
                        latest.copy(
                            pendingDeletes = latest.pendingDeletes - id,
                            confirmedDeleteIds =
                                if (needsOverlay) latest.confirmedDeleteIds + id
                                else latest.confirmedDeleteIds,
                            renameRejection =
                                latest.renameRejection?.takeUnless { it.projectId == id },
                        ),
                    )
                    // Catch up chats first, then use the normal retrying Project read.
                    syncChatsAfterDelete()
                    requireCurrent()
                    invalidate()
                } else {
                    publishProjects(
                        latest.copy(
                            pendingDeletes = latest.pendingDeletes - id,
                            deleteFeedback =
                                if (isListPaneOpen())
                                    latest.deleteFeedback + ProjectDeleteFeedback(id, eventId)
                                else latest.deleteFeedback,
                        ),
                    )
                }
            } finally {
                if (current() && state.pendingDeletes[id] == eventId) {
                    publishProjects(state.copy(pendingDeletes = state.pendingDeletes - id))
                }
            }
        }
    }

    fun dismissProjectDeleteFeedback(feedback: ProjectDeleteFeedback) {
        if (current() && feedback in state.deleteFeedback)
            state = state.copy(deleteFeedback = state.deleteFeedback - feedback)
    }

    fun authoritativeProjects(
        projectList: ProjectListUiState = state,
    ): List<ConfirmedProject> {
        val confirmed = confirmedRows(projectList.source)
        val confirmedDeletes = projectList.confirmedDeleteIds
        return if (confirmedDeletes.isEmpty()) confirmed
        else confirmed.filterNot { it.id in confirmedDeletes }
    }

    fun reconcileConfirmedDeletes() {
        val snapshot = state
        if (
            !current() ||
                snapshot.source != ChatListSource.Network ||
                snapshot.confirmedDeleteIds.isEmpty()
        )
            return
        val confirmed = confirmedRows(snapshot.source)
        val remaining =
            snapshot.confirmedDeleteIds.filterTo(mutableSetOf()) { id ->
                confirmed.any { it.id == id } || hasConfirmedProjectChildren(id)
            }
        if (remaining != snapshot.confirmedDeleteIds) {
            publishProjects(snapshot.copy(confirmedDeleteIds = remaining))
        }
    }

    private fun hasProjectReceipt(
        eventId: String,
        checkpoint: ProjectCheckpoint? = confirmedProjects?.checkpoint,
    ): Boolean =
        checkpoint != null &&
            (checkpoint.archive.latestEventId == eventId ||
                checkpoint.events.any { it.id == eventId })

    private fun confirmedRows(source: ChatListSource? = state.source): List<ConfirmedProject> {
        val rows = if (source == null) emptyList() else checkNotNull(confirmedProjects).rows
        if (createReceipts.isEmpty()) return rows
        val ids = rows.mapTo(hashSetOf()) { it.id }
        return (rows + createReceipts.values.filterNot { it.id in ids }).inProjectOrder()
    }

    private fun publishProjects(snapshot: ProjectListUiState) {
        val confirmed = projectOrganization(confirmedRows(snapshot.source))
        val confirmedDeletes =
            if (
                snapshot.source == ChatListSource.Network &&
                    snapshot.confirmedDeleteIds.isNotEmpty()
            )
                snapshot.confirmedDeleteIds.filterTo(mutableSetOf()) { id ->
                    confirmed.any { it.id == id } || hasConfirmedProjectChildren(id)
                }
            else snapshot.confirmedDeleteIds
        val rows =
            if (snapshot.pendingDeletes.isEmpty() && confirmedDeletes.isEmpty()) confirmed
            else
                confirmed.filterNot {
                    it.id in snapshot.pendingDeletes || it.id in confirmedDeletes
                }
        val pending = projectRename
        val creation = snapshot.creation
        // A create and subsequent delete can arrive in the same batch.
        val settledCreation =
            if (
                creation?.pendingRequest != null &&
                    (confirmed.any { it.id == creation.id } || hasProjectReceipt(creation.id))
            ) {
                creation.copy(phase = ProjectCreatePhase.Confirmed)
            } else creation
        val createdFromChat =
            settledCreation?.fromThreadId != null &&
                settledCreation.phase == ProjectCreatePhase.Confirmed &&
                state.creation?.phase != ProjectCreatePhase.Confirmed
        state =
            snapshot.copy(
                creation = settledCreation,
                confirmedDeleteIds = confirmedDeletes,
                rows =
                    if (renameReceipts.isEmpty()) rows
                    else
                        rows.map { row ->
                            val receipt = renameReceipts[row.id]
                            if (receipt == null) row else row.copy(name = receipt.name)
                        },
                hasArchiveMetadata = confirmedProjects?.hasArchiveMetadata == true,
                archivingProjectId =
                    (organization?.action as? Organization.Archive)?.takeIf { it.archived }?.id,
                renamingId = pending?.id,
            )
        if (createdFromChat) onChatMembershipChanged()
    }

    private fun submitProjectRename(rename: ProjectRename): Boolean {
        val snapshot = state
        if (!current() || !snapshot.canRename(rename.id)) return false
        val baseline = confirmedRows().firstOrNull { it.id == rename.id } ?: return false
        val snapshotCursor = checkNotNull(confirmedProjects).checkpoint.snapshotCursor
        projectRename = rename
        val previousRejection = snapshot.renameRejection
        publishProjects(
            if (previousRejection?.projectId == rename.id) snapshot.copy(renameRejection = null)
            else snapshot,
        )
        scope.launch {
            try {
                val receipt =
                    try {
                        service.renameProject(rename.id, rename.name, rename.eventId)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        requireCurrent()
                        if (error.isWorkspaceSessionFailure()) onFailure(error)
                        requireCurrent()
                        // A normal sync can settle the write while the response is pending.
                        if (projectRename === rename) {
                            projectRename = null
                            val snapshot = state
                            val rejection = ProjectRenameRejection(rename.id, rename.eventId)
                            publishProjects(
                                snapshot.copy(
                                    renameRejection =
                                        if (snapshot.rows.any { it.id == rename.id }) rejection
                                        else snapshot.renameRejection,
                                ),
                            )
                        }
                        return@launch
                    }
                requireCurrent()
                if (projectRename === rename) {
                    projectRename = null
                    publishRenameReceipt(rename, receipt, baseline, snapshotCursor)
                }
                invalidate()
            } finally {
                if (projectRename === rename) {
                    projectRename = null
                    if (current()) publishProjects(state)
                }
            }
        }
        return true
    }

    private fun publishRenameReceipt(
        rename: ProjectRename,
        receipt: ConfirmedProject,
        baseline: ConfirmedProject,
        snapshotCursor: ChatCursor,
    ) {
        val latest = confirmedRows().firstOrNull { it.id == rename.id }
        // The route reads the current Project after committing the original operation.
        val laterNameUpdatedAt =
            receipt.updatedAt.takeIf { receipt.name != rename.name }?.let(::chatTimestamp)
        val publishName =
            latest != null &&
                if (laterNameUpdatedAt == null) {
                    !hasProjectReceipt(rename.eventId) &&
                        (confirmedProjects?.checkpoint?.snapshotCursor == snapshotCursor ||
                            latest == baseline ||
                            chatTimestamp(latest.updatedAt) < chatTimestamp(receipt.updatedAt))
                } else {
                    val latestUpdatedAt = chatTimestamp(latest.updatedAt)
                    latest == baseline ||
                        latestUpdatedAt < laterNameUpdatedAt ||
                        (latestUpdatedAt == laterNameUpdatedAt && latest.name == rename.name)
                }
        if (publishName) {
            renameReceipts[rename.id] =
                ProjectRenameReceipt(
                    rename.eventId,
                    snapshotCursor,
                    receipt.name,
                    laterNameUpdatedAt,
                )
        } else {
            renameReceipts.remove(rename.id)
        }
        val snapshot = state
        publishProjects(
            snapshot.copy(
                confirmedRenameIds = snapshot.confirmedRenameIds + (rename.id to rename.eventId),
            ),
        )
    }

    fun refresh(reportFailure: Boolean = true) {
        if (current() && projectsJob?.isActive != true) {
            val feedbackScope = visibleListFeedbackScope().takeIf { reportFailure }
            state =
                state.copy(
                    phase = ChatReadPhase.Loading,
                    skeletonStartedAt = markContentReadStart(),
                )
            projectsJob = scope.launch {
                try {
                    projectsRestoreJob?.join()
                    requireCurrent()
                    val previous = confirmedProjects
                    // Older clients could cache the Project cursor after dropping archive fields.
                    val checkpoint = previous?.takeIf { it.hasArchiveMetadata }?.checkpoint
                    val acknowledgedRenames =
                        if (renameReceipts.isEmpty()) emptySet()
                        else renameReceipts.values.mapTo(hashSetOf()) { it.eventId }
                    var acknowledgedCreates = emptySet<String>()
                    suspend fun fetch(): ProjectSync.Result {
                        // A create can finish during retry backoff or while this read is in flight.
                        acknowledgedCreates = createReceipts.keys.toSet()
                        projectsInvalidated = false
                        return projectSync.synchronize(checkpoint)
                    }
                    val result = ChatDependencyRetry().read(isCurrent = current, fetch = ::fetch)
                    val candidate =
                        if (result.changed) replayConfirmedProjects(result.checkpoint)
                        else checkNotNull(previous)
                    requireCurrent()
                    val selected =
                        if (candidate === previous && persistedCacheEpoch == cache.databaseEpoch)
                            candidate
                        else persistProjects(candidate)
                    requireCurrent()
                    confirmedProjects = selected
                    fun observedProjectEvent(eventId: String): Boolean =
                        hasProjectReceipt(eventId) ||
                            (selected !== candidate &&
                                hasProjectReceipt(eventId, candidate.checkpoint))

                    // A nonzero snapshot can cover both creation and deletion without naming
                    // the Project. Only a catch-up started after acknowledgement proves absence.
                    if (selected.checkpoint.archive.latestSeqId > 0) {
                        createReceipts.keys.removeAll(acknowledgedCreates)
                    }
                    if (createReceipts.isNotEmpty()) {
                        val affected =
                            selected.checkpoint.events.mapTo(hashSetOf()) { it.projectId }
                        selected.rows.mapTo(affected) { it.id }
                        selected.checkpoint.archive.projects.mapTo(affected) { it.id }
                        createReceipts.keys.removeAll(affected)
                    }
                    if (renameReceipts.isNotEmpty()) {
                        val byId = selected.rows.associateBy { it.id }
                        renameReceipts.entries.removeAll { (id, receipt) ->
                            val row = byId[id]
                            val readAfterReceipt = receipt.eventId in acknowledgedRenames
                            (row == null && id !in createReceipts) ||
                                (observedProjectEvent(receipt.eventId) &&
                                    (receipt.laterNameUpdatedAt == null ||
                                        readAfterReceipt ||
                                        (row != null &&
                                            chatTimestamp(row.updatedAt) >
                                                receipt.laterNameUpdatedAt))) ||
                                // A read started before acknowledgement can still show an
                                // earlier name. The exact event or a later snapshot settles it.
                                (readAfterReceipt &&
                                    selected.checkpoint.snapshotCursor.seqId >
                                        receipt.snapshotCursor.seqId)
                        }
                    }
                    val snapshot = state
                    if (organization?.let { observedProjectEvent(it.eventId) } == true) {
                        organization = null
                    }
                    val confirmedRename = projectRename?.takeIf { observedProjectEvent(it.eventId) }
                    if (confirmedRename != null) {
                        projectRename = null
                        renameReceipts.remove(confirmedRename.id)
                    }
                    publishProjects(
                        snapshot.copy(
                            phase = ChatReadPhase.Ready,
                            skeletonStartedAt = null,
                            source = ChatListSource.Network,
                            refreshFailureOrder = null,
                            renameRejection =
                                snapshot.renameRejection?.takeUnless {
                                    observedProjectEvent(it.eventId)
                                },
                            confirmedRenameIds =
                                if (confirmedRename == null) snapshot.confirmedRenameIds
                                else
                                    snapshot.confirmedRenameIds +
                                        (confirmedRename.id to confirmedRename.eventId),
                        ),
                    )
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // A missing Projects collection does not revoke the workspace session.
                    val collectionMissing = error is ApiFailure.Http && error.status == 404
                    if (current()) {
                        if (error.isWorkspaceSessionFailure()) onFailure(error)
                        if (current()) {
                            val snapshot = state
                            val source = snapshot.source.takeUnless { collectionMissing }
                            val failed =
                                snapshot.copy(
                                    source = source,
                                    phase = ChatReadPhase.Failed,
                                    skeletonStartedAt = null,
                                    refreshFailureOrder =
                                        if (
                                            source == null &&
                                                feedbackScope != null &&
                                                feedbackScope === visibleListFeedbackScope()
                                        )
                                            nextPaneFeedbackOrder()
                                        else
                                            snapshot.refreshFailureOrder.takeUnless {
                                                collectionMissing
                                            },
                                )
                            if (collectionMissing) {
                                // Keep the confirmed checkpoint for catch-up and rename receipts.
                                publishProjects(failed)
                            } else {
                                state = failed
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun requireCurrent() {
        currentCoroutineContext().ensureActive()
        if (!current()) throw CancellationException("Project owner retired")
    }

    fun close() {
        projectInvalidations.close()
    }
}

private fun Exception.rejectsProjectMutation(): Boolean =
    definitivelyRejectedWrite() || this is ApiFailure.Http && status == 409
