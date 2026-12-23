package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ConversationShareCreated
import ai.okou.android.api.generated.ConversationShareVisibility
import ai.okou.android.api.generated.ConversationShareVisibilityAudience
import ai.okou.android.api.generated.CreateConversationShareRequest
import ai.okou.android.api.generated.CreateConversationShareRequestAudience
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequest
import ai.okou.android.api.generated.UpdateConversationShareVisibilityRequestAudience
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryUnexecutedWrite
import ai.okou.android.api.writeDidNotExecute
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl

interface ConversationShareService {
    suspend fun createConversationShare(
        threadId: String,
        request: CreateConversationShareRequest,
    ): ConversationShareCreated

    suspend fun conversationShareVisibility(id: String): ConversationShareVisibility

    suspend fun updateConversationShareVisibility(
        id: String,
        request: UpdateConversationShareVisibilityRequest,
    ): ConversationShareVisibility
}

internal fun conversationShareUrl(id: String) =
    BuildConfig.WEB_ORIGIN.toHttpUrl().threadShareUrl(id)

internal enum class ConversationShareProgress {
    Preparing,
    Creating,
    Checking,
    Saving,
}

internal enum class ConversationShareProblem {
    ChangedSelection,
    TooLarge,
    CreateFailed,
    Unconfirmed,
    Unavailable,
    AccessChanged,
    AccessFailed,
}

internal enum class ConversationSharePanel {
    Review,
    Link,
    Access,
}

internal data class ConversationShareLink(
    val id: String,
    val audience: ConversationShareVisibilityAudience,
    val accessConfirmed: Boolean = true,
)

internal data class ConversationShareState(
    val rows: List<ConversationMessage> = emptyList(),
    val inlineOptionsIds: Set<String> = emptySet(),
    val selected: Set<String> = emptySet(),
    val panel: ConversationSharePanel? = null,
    val audience: ConversationShareVisibilityAudience = ConversationShareVisibilityAudience.PRIVATE,
    val progress: ConversationShareProgress? = ConversationShareProgress.Preparing,
    val problem: ConversationShareProblem? = null,
    val link: ConversationShareLink? = null,
) {
    fun hasIncompletePreview(chatFormsEnabled: Boolean): Boolean = rows.any { row ->
        val message = row.message
        message.id in selected &&
            (message.hasIncompleteSharePreview() ||
                (chatFormsEnabled && message.id in inlineOptionsIds))
    }

    val outcomeUnconfirmed: Boolean
        get() = problem == ConversationShareProblem.Unconfirmed

    val canSelectAudience: Boolean
        get() =
            (panel == ConversationSharePanel.Review && selected.isNotEmpty() ||
                panel == ConversationSharePanel.Access && link != null) &&
                progress == null &&
                !outcomeUnconfirmed

    val canSaveAccess: Boolean
        get() =
            panel == ConversationSharePanel.Access &&
                progress == null &&
                link != null &&
                (!link.accessConfirmed || audience != link.audience)

    val canCreate: Boolean
        get() =
            panel == ConversationSharePanel.Review &&
                progress == null &&
                selected.isNotEmpty() &&
                problem != ConversationShareProblem.TooLarge
}

private val HistoryBlock.sharedFileId: String?
    get() = annotatedFileId ?: attachment?.id

internal fun HistoryBlock.sharedFilename(names: Map<String, String> = emptyMap()): String? {
    val id = sharedFileId
    if (id != null)
        names[id]?.let {
            return it
        }
    val name = title ?: return null
    if (annotatedFileId == null) return name
    // Match annotatedImageFilename, including extensionless files and leading dots.
    val stem = name.substringBeforeLast('.').ifEmpty { name }
    return "$stem.annotated.png"
}

// The server reuses the first selected copy of each file in event order, even across turns.
internal fun List<ConversationMessage>.sharedAttachmentNames(): Map<String, String> {
    val first = mutableMapOf<String, Long>()
    val names = mutableMapOf<String, String>()
    for (row in this) {
        val message = row.message
        val seq = message.sourceSeqId ?: continue
        for (block in message.blocks) {
            val id = block.sharedFileId ?: continue
            val previous = first[id]
            if (previous != null && previous <= seq) continue
            names[id] = block.sharedFilename() ?: continue
            first[id] = seq
        }
    }
    return names
}

internal fun HistoryMessage.hasIncompleteSharePreview(): Boolean = blocks.needsPreviewWarning()

// Preview shows a single choice, but a link can include the entire original message.
private fun HistoryMessage.hasInlineOptions(): Boolean =
    role == HistoryRole.Assistant &&
        blocks.any { block ->
            block.kind == HistoryBlockKind.Text &&
                hasOptionsFence(block.text) { parseOptionsFencePayload(it) != null }
        }

private fun List<HistoryBlock>.needsPreviewWarning(): Boolean = indices.any { index ->
    val block = this[index]
    when (block.kind) {
        HistoryBlockKind.Voice,
        HistoryBlockKind.Unsupported -> true
        HistoryBlockKind.Attachment -> block.title.isNullOrBlank()
        HistoryBlockKind.Feedback -> block.feedback?.note?.needsPreviewWarning() == true
        HistoryBlockKind.Reference -> {
            val title = block.title ?: return@any true
            // The publisher skips workspace labels and brackets each other title separately.
            when (block.inlineReference) {
                null -> true
                HistoryInlineReference.Workspace -> false
                HistoryInlineReference.Title -> hasSnapshotLinkInTitle(index, title)
            }
        }
        else -> false
    }
}

internal fun HistoryMessage.eligibleForConversationShare(history: HistoryTranscript): Boolean =
    sourceSeqId != null &&
        !streaming &&
        !queued &&
        !rejected &&
        status == null &&
        id !in history.pendingInputIds &&
        when (role) {
            HistoryRole.User ->
                blocks.any {
                    when (it.kind) {
                        HistoryBlockKind.Attachment,
                        HistoryBlockKind.Reference,
                        HistoryBlockKind.Feedback -> true
                        HistoryBlockKind.Text,
                        HistoryBlockKind.QuestionAnswer -> it.text.isNotBlank()
                        else -> false
                    }
                }
            HistoryRole.Assistant -> hasCopyableReplyText()
            HistoryRole.System -> false
        }

internal fun conversationShareRows(
    history: HistoryTranscript,
    replyId: String? = null,
): List<ConversationMessage> {
    val messages = conversationTurns(history.messages, history.liveRunIds.toSet()).messages
    val target =
        if (replyId == null) null
        else
            messages.firstNotNullOfOrNull {
                it.turnActions?.reply?.takeIf { target -> target.message.id == replyId }
            } ?: return emptyList()
    // A single reply includes all its visible results. The picker can select them individually.
    val eligible = buildList {
        for (row in messages) {
            if (target != null && row.message.id != replyId && row.message.id != target.promptId)
                continue
            if (row.summary?.phase == ReplyPhase.Replying) continue
            for (result in row.results) {
                if (result.eligibleForConversationShare(history))
                    add(if (row.results.size == 1) row else ConversationMessage(result))
            }
        }
    }
    if (replyId != null && eligible.none { it.message.id == replyId }) return emptyList()
    return eligible
}

/** One share visit for the selected conversation in a verified workspace. */
class ConversationSharingModel
internal constructor(
    private val service: ConversationShareService?,
    private val history: StateFlow<ConversationUiState>,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val onCreated: (String) -> Unit,
) : ViewModel() {
    private val mutableVisit = MutableStateFlow<ConversationShareVisit?>(null)
    internal val visit = mutableVisit.asStateFlow()
    private var selectionJob: Job? = null

    internal val available: Boolean
        get() = service != null && authorized()

    private fun ConversationUiState.matches(threadId: String) =
        thread?.id == threadId && phase != HistoryPhase.Missing

    internal fun canShare(threadId: String): Boolean {
        if (!available) return false
        val transcript = history.value.takeIf { it.matches(threadId) }?.transcript ?: return false
        return transcript.messages.asReversed().any { it.eligibleForConversationShare(transcript) }
    }

    internal fun open(threadId: String, replyId: String? = null): Boolean {
        val service = service ?: return false
        if (mutableVisit.value != null || !canShare(threadId)) return false
        val generation = history.value.generation
        fun current(state: ConversationUiState) =
            state.generation == generation && state.matches(threadId)

        val visit =
            ConversationShareVisit(
                threadId,
                service,
                viewModelScope,
                history = { history.value.takeIf(::current)?.transcript },
                authorized = { authorized() && current(history.value) },
                onSessionFailure = onSessionFailure,
                onCreated = { onCreated(threadId) },
                replyId = replyId,
            )
        mutableVisit.value = visit
        selectionJob = viewModelScope.launch {
            history.first { !current(it) }
            close(visit)
        }
        visit.prepare()
        return true
    }

    internal fun close(visit: ConversationShareVisit): Boolean {
        if (mutableVisit.value !== visit) return false
        selectionJob?.cancel()
        visit.close()
        mutableVisit.value = null
        return true
    }

    override fun onCleared() {
        mutableVisit.value?.let(::close)
    }
}

/** Selection and write identity belong to one authorized conversation visit. */
internal class ConversationShareVisit(
    val threadId: String,
    private val service: ConversationShareService,
    private val scope: CoroutineScope,
    private val history: () -> HistoryTranscript?,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val onCreated: () -> Unit,
    val replyId: String? = null,
) {
    private val mutable = MutableStateFlow(ConversationShareState())
    val state = mutable.asStateFlow()
    private var attempt: CreateConversationShareRequest? = null
    private var job: Job? = null
    private var closed = false

    fun prepare() {
        val current = history()
        launch(ConversationShareProgress.Preparing) {
            val (rows, inlineOptionsIds) =
                withContext(Dispatchers.Default) {
                    val rows = current?.let { conversationShareRows(it, replyId) }.orEmpty()
                    rows to
                        rows.mapNotNullTo(mutableSetOf()) { row ->
                            row.message.id.takeIf { row.message.hasInlineOptions() }
                        }
                }
            if (!active()) return@launch
            val prepared = mutable.value.copy(rows = rows, inlineOptionsIds = inlineOptionsIds)
            mutable.value =
                if (replyId == null) prepared
                else
                    prepared.copy(
                        selected = rows.mapTo(linkedSetOf()) { it.message.id },
                        panel = ConversationSharePanel.Review,
                        problem =
                            ConversationShareProblem.ChangedSelection.takeIf { rows.isEmpty() },
                    )
        }
    }

    fun toggle(id: String) {
        val current = mutable.value
        if (current.progress != null || current.panel != null) return
        val selected = if (id in current.selected) current.selected - id else current.selected + id
        mutable.value = current.copy(selected = selected, problem = null)
    }

    fun toggleAll() {
        val current = mutable.value
        if (current.progress != null || current.panel != null) return
        val selected =
            if (current.rows.size == current.selected.size) emptySet()
            else current.rows.mapTo(linkedSetOf()) { it.message.id }
        mutable.value = current.copy(selected = selected, problem = null)
    }

    fun review() {
        val current = mutable.value
        if (current.selected.isEmpty() || current.progress != null || current.panel != null) return
        mutable.value = current.copy(panel = ConversationSharePanel.Review, problem = null)
    }

    fun selectAudience(audience: ConversationShareVisibilityAudience) {
        val current = mutable.value
        if (!current.canSelectAudience) return
        mutable.value =
            current.copy(
                audience = audience,
                problem = current.problem.takeIf { it == ConversationShareProblem.TooLarge },
            )
    }

    fun backFromPanel() {
        val current = mutable.value
        if (current.progress != null || current.outcomeUnconfirmed) return
        mutable.value =
            current.copy(
                panel =
                    if (current.panel == ConversationSharePanel.Access) ConversationSharePanel.Link
                    else null,
                problem = null,
            )
    }

    fun create() {
        val current = mutable.value
        if (!current.canCreate) return
        launch(ConversationShareProgress.Creating) {
            val previous = attempt
            if (previous != null) {
                setProgress(ConversationShareProgress.Checking)
                val stored = readAfterCreate(previous)
                if (stored != null) {
                    created(ConversationShareLink(stored.id, stored.audience))
                    return@launch
                }
            }
            val latest = history()
            if (latest == null) {
                if (previous == null) unavailable(editingAccess = false)
                else fail(ConversationShareProblem.Unconfirmed)
                return@launch
            }
            val stillAvailable =
                withContext(Dispatchers.Default) {
                    if (replyId != null) {
                        conversationShareRows(latest, replyId).mapTo(hashSetOf()) { it.message.id }
                    } else {
                        latest.messages
                            .filter {
                                it.id in current.selected && it.eligibleForConversationShare(latest)
                            }
                            .mapTo(hashSetOf()) { it.id }
                    }
                }
            if (stillAvailable != current.selected) {
                if (previous != null) {
                    fail(ConversationShareProblem.Unconfirmed)
                    return@launch
                }
                mutable.value =
                    mutable.value.copy(
                        selected = if (replyId == null) stillAvailable else emptySet(),
                        rows =
                            current.rows.filterNot {
                                it.message.id in current.selected &&
                                    it.message.id !in stillAvailable
                            },
                        panel = ConversationSharePanel.Review.takeIf { replyId != null },
                        problem = ConversationShareProblem.ChangedSelection,
                    )
                return@launch
            }
            val request =
                previous
                    ?: CreateConversationShareRequest(
                        withContext(Dispatchers.Default) {
                            current.rows
                                .asSequence()
                                .map { it.message }
                                .filter { it.id in current.selected }
                                .sortedBy { it.sourceSeqId }
                                .map { it.id }
                                .toList()
                        },
                        UUID.randomUUID().toString(),
                        CreateConversationShareRequestAudience.valueOf(current.audience.name),
                    )
            if (!active()) return@launch
            attempt = request
            setProgress(ConversationShareProgress.Creating)
            try {
                val id = service.createConversationShare(threadId, request).id
                if (id != request.id) throw ApiFailure.IncompatibleResponse()
                created(ConversationShareLink(id, current.audience))
            } catch (error: ApiFailure) {
                if (!error.shareOutcomeUncertain()) {
                    attempt = null
                    throw error
                }
                setProgress(ConversationShareProgress.Checking)
                val stored = readAfterCreate(request)
                if (stored == null) fail(ConversationShareProblem.Unconfirmed)
                else created(ConversationShareLink(stored.id, stored.audience))
            }
        }
    }

    private suspend fun readAfterCreate(request: CreateConversationShareRequest) =
        try {
            readLink(checkNotNull(request.id))
        } catch (error: ApiFailure.Http) {
            if (error.status == 404) null else throw error
        }

    fun manageAccess() {
        val current = mutable.value
        val link = current.link ?: return
        mutable.value =
            current.copy(
                panel = ConversationSharePanel.Access,
                audience = if (link.accessConfirmed) link.audience else current.audience,
                problem = null,
            )
    }

    fun saveAccess() {
        val current = mutable.value
        val link = current.link ?: return
        if (!current.canSaveAccess) return
        launch(ConversationShareProgress.Saving) {
            val before = readLink(link.id)
            if (before.audience != link.audience || before.audience == current.audience) {
                adoptAccess(before, current.audience)
                return@launch
            }
            val request =
                UpdateConversationShareVisibilityRequest(
                    UpdateConversationShareVisibilityRequestAudience.valueOf(current.audience.name),
                    before.revision,
                )
            val updated =
                retryUnexecutedWrite(canWrite = ::active) {
                    service.updateConversationShareVisibility(link.id, request)
                }
            if (updated.id != link.id) throw ApiFailure.IncompatibleResponse()
            adoptAccess(updated, current.audience)
        }
    }

    private suspend fun readLink(id: String): ConversationShareVisibility {
        val link = readWithBoundedRetry(::active) { service.conversationShareVisibility(id) }
        if (link.id != id) throw ApiFailure.IncompatibleResponse()
        return link
    }

    private fun created(link: ConversationShareLink) {
        if (!active()) return
        attempt = null
        onCreated()
        mutable.value = mutable.value.copy(panel = ConversationSharePanel.Link, link = link)
    }

    private fun adoptAccess(
        confirmed: ConversationShareVisibility,
        intended: ConversationShareVisibilityAudience,
    ) {
        if (!active()) return
        val saved = confirmed.audience == intended
        val problem =
            when {
                saved -> null
                confirmed.audience == mutable.value.link?.audience ->
                    ConversationShareProblem.AccessFailed
                else -> ConversationShareProblem.AccessChanged
            }
        mutable.value =
            mutable.value.copy(
                link = ConversationShareLink(confirmed.id, confirmed.audience),
                audience = intended,
                panel = if (saved) ConversationSharePanel.Link else ConversationSharePanel.Access,
                problem = problem,
            )
    }

    private fun setProgress(progress: ConversationShareProgress) {
        mutable.value = mutable.value.copy(progress = progress, problem = null)
    }

    private fun fail(problem: ConversationShareProblem) {
        mutable.value = mutable.value.copy(problem = problem)
    }

    private fun unavailable(editingAccess: Boolean) {
        mutable.value =
            mutable.value.copy(
                link = null,
                selected = emptySet(),
                rows = emptyList(),
                panel =
                    when {
                        editingAccess -> ConversationSharePanel.Link
                        replyId != null -> ConversationSharePanel.Review
                        else -> null
                    },
                problem = ConversationShareProblem.Unavailable,
            )
    }

    private fun launch(progress: ConversationShareProgress, work: suspend () -> Unit) {
        if (!active() || job?.isActive == true) return
        setProgress(progress)
        job = scope.launch operation@{
            try {
                work()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (!active()) return@operation
                val status = (error as? ApiFailure.Http)?.status
                if (error.isWorkspaceSessionFailure()) {
                    onSessionFailure(error)
                    if (!active()) return@operation
                }
                val checking = mutable.value.progress == ConversationShareProgress.Checking
                val editingAccess = mutable.value.panel == ConversationSharePanel.Access
                val problem =
                    when {
                        status == 404 || status == 410 || status == 403 && editingAccess ->
                            ConversationShareProblem.Unavailable
                        status == 413 -> ConversationShareProblem.TooLarge
                        editingAccess -> ConversationShareProblem.AccessFailed
                        checking -> ConversationShareProblem.Unconfirmed
                        else -> ConversationShareProblem.CreateFailed
                    }
                if (problem == ConversationShareProblem.Unavailable) unavailable(editingAccess)
                else if (editingAccess && !error.writeDidNotExecute()) {
                    val state = mutable.value
                    mutable.value =
                        state.copy(
                            link = state.link?.copy(accessConfirmed = false),
                            problem = problem,
                        )
                } else fail(problem)
            } finally {
                if (active()) mutable.value = mutable.value.copy(progress = null)
            }
        }
    }

    private fun active() = !closed && authorized()

    fun close() {
        closed = true
        job?.cancel()
    }
}

private fun ApiFailure.shareOutcomeUncertain(): Boolean =
    this is ApiFailure.Network ||
        this is ApiFailure.IncompatibleResponse ||
        this is ApiFailure.Http && (status == 408 || status == 409 || status >= 500)
