package ai.okou.android.chat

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

fun conversationShareUrl(
    id: String,
    webOrigin: String = TrustedPlatformUrls.defaultWebOrigin,
) = webOrigin.toHttpUrl().threadShareUrl(id)

enum class ConversationShareProgress {
    Preparing,
    Creating,
    Checking,
    Saving,
}

enum class ConversationShareProblem {
    ChangedSelection,
    TooLarge,
    CreateFailed,
    Unconfirmed,
    Unavailable,
    AccessChanged,
    AccessCheckFailed,
    AccessRejected,
    AccessUnconfirmed,
}

enum class ConversationSharePanel {
    Review,
    Link,
    Access,
}

data class ConversationShareLink(
    val id: String,
    val audience: ConversationShareVisibilityAudience,
    val accessConfirmed: Boolean = true,
)

data class ConversationShareState(
    val rows: List<ConversationMessage> = emptyList(),
    val selected: Set<String> = emptySet(),
    val panel: ConversationSharePanel? = null,
    val audience: ConversationShareVisibilityAudience = ConversationShareVisibilityAudience.PUBLIC,
    val progress: ConversationShareProgress? = ConversationShareProgress.Preparing,
    val problem: ConversationShareProblem? = null,
    val link: ConversationShareLink? = null,
) {
    internal fun statusIsError(actionFailed: Boolean = false): Boolean =
        when (problem) {
            ConversationShareProblem.CreateFailed,
            ConversationShareProblem.AccessRejected,
            ConversationShareProblem.TooLarge -> true
            ConversationShareProblem.ChangedSelection,
            ConversationShareProblem.Unconfirmed,
            ConversationShareProblem.Unavailable,
            ConversationShareProblem.AccessCheckFailed,
            ConversationShareProblem.AccessUnconfirmed,
            ConversationShareProblem.AccessChanged -> false
            null -> actionFailed
        }

    val outcomeUnconfirmed: Boolean
        get() = problem == ConversationShareProblem.Unconfirmed

    val canSelectAudience: Boolean
        get() =
            when (panel) {
                null -> true
                // A single reply that is gone cannot be shared again from its panel.
                ConversationSharePanel.Review -> selected.isNotEmpty()
                ConversationSharePanel.Link -> false
                ConversationSharePanel.Access -> link != null
            } && progress == null && !outcomeUnconfirmed

    val canChoose: Boolean
        get() = panel == null && progress == null && !outcomeUnconfirmed

    val canSaveAccess: Boolean
        get() =
            panel == ConversationSharePanel.Access &&
                progress == null &&
                link != null &&
                (!link.accessConfirmed || audience != link.audience)

    val canCreate: Boolean
        get() =
            (panel == null || panel == ConversationSharePanel.Review) &&
                progress == null &&
                selected.isNotEmpty() &&
                problem != ConversationShareProblem.TooLarge
}

fun HistoryBlock.sharedFilename(names: Map<String, String> = emptyMap()): String? =
    attachment?.id?.let { names[it] } ?: title

// The server reuses the first selected copy of each file in event order, even across turns.
fun List<ConversationMessage>.sharedAttachmentNames(): Map<String, String> {
    val first = mutableMapOf<String, Long>()
    val names = mutableMapOf<String, String>()
    for (row in this) {
        val message = row.message
        val seq = message.sourceSeqId ?: continue
        for (block in message.blocks) {
            val id = block.attachment?.id ?: continue
            val previous = first[id]
            if (previous != null && previous <= seq) continue
            names[id] = block.sharedFilename() ?: continue
            first[id] = seq
        }
    }
    return names
}

fun HistoryMessage.eligibleForConversationShare(history: HistoryTranscript): Boolean =
    sourceSeqId != null &&
        !streaming &&
        !queued &&
        !rejected &&
        status == null &&
        id !in history.pendingInputIds &&
        when (role) {
            HistoryRole.User ->
                // A share selects an entire event, including all of its files.
                blocks.none { it.isFilenameOnly } &&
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

fun conversationShareRows(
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
class ConversationSharingModel(
    private val service: ConversationShareService?,
    private val history: StateFlow<ConversationUiState>,
    private val authorized: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    private val onCreated: (String) -> Unit,
) : ViewModel() {
    private val mutableVisit = MutableStateFlow<ConversationShareVisit?>(null)
    val visit = mutableVisit.asStateFlow()
    private var selectionJob: Job? = null

    val available: Boolean
        get() = service != null && authorized()

    private fun ConversationUiState.matches(threadId: String) =
        thread?.id == threadId && phase != HistoryPhase.Missing

    fun canShare(threadId: String): Boolean {
        if (!available) return false
        val transcript = history.value.takeIf { it.matches(threadId) }?.transcript ?: return false
        return transcript.messages.asReversed().any { it.eligibleForConversationShare(transcript) }
    }

    fun open(threadId: String, replyId: String? = null): Boolean {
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

    fun close(visit: ConversationShareVisit): Boolean {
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
class ConversationShareVisit(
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
            val rows =
                withContext(Dispatchers.Default) {
                    current?.let { conversationShareRows(it, replyId) }.orEmpty()
                }
            if (!active()) return@launch
            mutable.value =
                if (replyId == null) mutable.value.copy(rows = rows)
                else
                    mutable.value.copy(
                        rows = rows,
                        selected = rows.mapTo(linkedSetOf()) { it.message.id },
                        panel = ConversationSharePanel.Review,
                        problem =
                            ConversationShareProblem.ChangedSelection.takeIf { rows.isEmpty() },
                    )
        }
    }

    fun toggle(id: String) {
        val current = mutable.value
        if (!current.canChoose) return
        val selected = if (id in current.selected) current.selected - id else current.selected + id
        mutable.value = current.copy(selected = selected, problem = null)
    }

    fun toggleAll() {
        val current = mutable.value
        if (!current.canChoose) return
        val selected =
            if (current.rows.size == current.selected.size) emptySet()
            else current.rows.mapTo(linkedSetOf()) { it.message.id }
        mutable.value = current.copy(selected = selected, problem = null)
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

    fun create(reviewed: ConversationShareState) {
        val current = mutable.value
        if (!current.canCreate) return
        if (current.selected != reviewed.selected || current.audience != reviewed.audience) return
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

    fun saveAccess(reviewed: ConversationShareState) {
        val current = mutable.value
        val link = current.link ?: return
        if (!current.canSaveAccess) return
        if (link != reviewed.link || current.audience != reviewed.audience) return
        launch(ConversationShareProgress.Checking) {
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
            setProgress(ConversationShareProgress.Saving)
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
                    ConversationShareProblem.AccessRejected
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

    private fun failAccessWrite(error: Exception) {
        val current = mutable.value
        // A write starts only after a fresh read confirms this link and audience. A rejection
        // leaves that read authoritative even if the previous save lost its receipt.
        val rejected = error.writeDidNotExecute()
        mutable.value =
            current.copy(
                link = current.link?.copy(accessConfirmed = rejected),
                problem =
                    if (rejected) ConversationShareProblem.AccessRejected
                    else ConversationShareProblem.AccessUnconfirmed,
            )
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
                val current = mutable.value
                val editingAccess = current.panel == ConversationSharePanel.Access
                when {
                    status == 404 || status == 410 || status == 403 && editingAccess ->
                        unavailable(editingAccess)
                    current.progress == ConversationShareProgress.Saving -> failAccessWrite(error)
                    editingAccess -> fail(ConversationShareProblem.AccessCheckFailed)
                    status == 413 -> fail(ConversationShareProblem.TooLarge)
                    current.progress == ConversationShareProgress.Checking ->
                        fail(ConversationShareProblem.Unconfirmed)
                    else -> fail(ConversationShareProblem.CreateFailed)
                }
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
