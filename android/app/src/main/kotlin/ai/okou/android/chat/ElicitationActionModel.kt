package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

internal data class ElicitationReceiptKey(val threadId: String, val requestId: String)

internal val ElicitationActionRequest.receiptKey: ElicitationReceiptKey
    get() = ElicitationReceiptKey(threadId, requestId)

internal const val ElicitationRadioLimit = 4

internal val McpElicitationSchema.inlineChoice: Map.Entry<String, McpElicitationField>?
    get() =
        fields.entries.singleOrNull()?.takeIf { (key, field) ->
            key in required &&
                field.kind is ElicitationFieldKind.SingleChoice &&
                field.kind.options.size <= ElicitationRadioLimit
        }

internal enum class ElicitationReceipt {
    Loading,
    Pending,
    Unconfirmed,
    Answered,
    Unavailable,
}

internal enum class ElicitationOperation {
    Reading,
    Responding,
}

internal enum class ElicitationProblem {
    ReadFailed,
    WriteFailed,
}

internal data class ElicitationEntry(
    val receipt: ElicitationReceipt = ElicitationReceipt.Loading,
    val operation: ElicitationOperation? = null,
    val problem: ElicitationProblem? = null,
) {
    val canRespond: Boolean
        get() = receipt == ElicitationReceipt.Pending && operation == null
}

internal data class ElicitationEditor(
    val request: ElicitationActionRequest,
    val source: String,
    val draft: Map<String, JsonElement>,
    val showValidation: Boolean = false,
) {
    override fun toString() = "ElicitationEditor"
}

internal data class ElicitationCardState(
    val entry: ElicitationEntry,
    val editor: ElicitationEditor?,
)

class ElicitationActionModel
internal constructor(
    composer: ChatComposerService,
    private val featureSwitches: WorkspaceFeatureSwitches,
    private val history: StateFlow<ConversationUiState>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    changes: Flow<ChatChanges> = emptyFlow(),
    recovered: Set<ElicitationReceiptKey> = emptySet(),
) : ViewModel() {
    private data class State(
        val entries: Map<ElicitationReceiptKey, ElicitationEntry> = emptyMap(),
        val editor: ElicitationEditor? = null,
    )

    private val continuation = ChatActionContinuation(composer)
    private val mutable = MutableStateFlow(State())
    private val state = mutable.asStateFlow()
    private val mounted = VisibleConversationCards<ElicitationReceiptKey>()
    private val visible = VisibleConversationCards<ElicitationReceiptKey>()
    private val jobs = mutableMapOf<ElicitationReceiptKey, Job>()
    private val queuedReads = mutableMapOf<ElicitationReceiptKey, Boolean>()
    private val potentiallySent = recovered.toMutableSet()
    private var retired = false

    init {
        viewModelScope.launch {
            history
                .map { it.thread?.id to it.transcript?.answeredInputIds }
                .distinctUntilChanged()
                .collect { (threadId, answers) ->
                    if (retired || answers.isNullOrEmpty()) return@collect
                    for ((key, entry) in state.value.entries) {
                        if (
                            key.threadId.equals(threadId, ignoreCase = true) &&
                                key.requestId in answers
                        ) {
                            when (entry.receipt) {
                                ElicitationReceipt.Pending,
                                ElicitationReceipt.Unconfirmed ->
                                    settle(key, ElicitationReceipt.Answered)
                                ElicitationReceipt.Loading ->
                                    if (entry.operation == null && key in visible.keys) {
                                        refresh(key)
                                    }
                                else -> Unit
                            }
                        }
                    }
                }
        }
        viewModelScope.launch {
            changes.collect { change ->
                if (retired) return@collect
                for (key in visible.keys) {
                    val messageUpdate =
                        key in potentiallySent &&
                            change.messageThreads.any {
                                it.equals(key.threadId, ignoreCase = true)
                            }
                    if (change.resync || messageUpdate) {
                        refresh(key, forceIfAnswered = change.resync)
                    }
                }
            }
        }
    }

    internal fun recoverRequests(): Set<ElicitationReceiptKey> = potentiallySent.toSet()

    internal fun observe(request: ElicitationActionRequest): Flow<ElicitationCardState> =
        state
            .map {
                ElicitationCardState(
                    it.entries[request.receiptKey] ?: ElicitationEntry(),
                    it.editor?.takeIf { editor ->
                        editor.request.resourceKey == request.resourceKey
                    },
                )
            }
            .distinctUntilChanged()

    internal fun mount(request: ElicitationActionRequest) {
        if (retired) return
        mounted.enter(request.receiptKey)
    }

    internal fun unmount(request: ElicitationActionRequest, source: String, recreating: Boolean) {
        if (retired) return
        val key = request.receiptKey
        mounted.leave(key)
        val editor = state.value.editor
        if (!recreating && editor?.request?.receiptKey == key && editor.source == source) {
            closeEditor(key)
        }
        prune(key)
    }

    internal fun resume(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (visible.enter(key)) refresh(key)
    }

    internal fun pause(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        visible.leave(key)
        if (key !in visible.keys && entry(key).operation == ElicitationOperation.Reading) {
            val read = jobs.remove(key)
            queuedReads.remove(key)
            update(key) { it.copy(operation = null) }
            read?.cancel()
            prune(key)
        }
    }

    internal fun open(request: ElicitationActionRequest, source: String): Boolean {
        if (retired) return false
        val key = request.receiptKey
        if (!entry(key).canRespond || request.payload.schema.fields.isEmpty()) return false
        val editor = state.value.editor
        if (editor != null && entry(editor.request.receiptKey).operation != null) return false
        mutable.update {
            it.copy(
                editor =
                    ElicitationEditor(
                        request,
                        source,
                        initialElicitationDraft(request.payload.schema),
                    ),
            )
        }
        return true
    }

    internal fun dismiss(request: ElicitationActionRequest, source: String) {
        if (retired) return
        if (
            state.value.editor.ownedBy(request, source) &&
                entry(request.receiptKey).operation != ElicitationOperation.Responding
        ) {
            closeEditor(request.receiptKey)
        }
    }

    internal fun dismissEditorForNavigation() {
        val editor = state.value.editor ?: return
        closeEditor(editor.request.receiptKey)
    }

    internal fun edit(
        request: ElicitationActionRequest,
        source: String,
        field: String,
        value: JsonElement?,
    ) {
        if (retired || field !in request.payload.schema.fields) return
        updateEditorDraft(request, source) { draft ->
            if (value == null) draft - field else draft + (field to value)
        }
    }

    internal fun toggleOption(
        request: ElicitationActionRequest,
        source: String,
        field: String,
        optionValue: String,
        checked: Boolean,
    ) {
        if (retired) return
        val schemaField = request.payload.schema.fields[field] ?: return
        if (schemaField.kind !is ElicitationFieldKind.MultipleChoice) return
        val target = JsonPrimitive(optionValue)
        updateEditorDraft(request, source) { draft ->
            val existing = (draft[field] as? JsonArray).orEmpty()
            val next =
                if (checked) {
                    if (target in existing) existing else existing + target
                } else {
                    existing.filterNot { it == target }
                }
            draft + (field to JsonArray(next))
        }
    }

    internal fun submit(
        request: ElicitationActionRequest,
        source: String,
        currentValues: Map<String, JsonElement> = emptyMap(),
    ) {
        if (retired) return
        val key = request.receiptKey
        if (!entry(key).canRespond) return
        val schema = request.payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) {
            submitDraft(request, currentValues)
            return
        }
        var submittedDraft: Map<String, JsonElement>? = null
        mutable.update { current ->
            val editor = current.editor
            val currentEntry = current.entries[key] ?: ElicitationEntry()
            if (!currentEntry.canRespond || !editor.ownedBy(request, source)) {
                submittedDraft = null
                current
            } else {
                val owned = checkNotNull(editor)
                val draft = owned.draft + currentValues.filterKeys { it in schema.fields }
                submittedDraft = draft
                current.copy(editor = owned.copy(draft = draft, showValidation = true))
            }
        }
        submitDraft(request, submittedDraft ?: return)
    }

    private fun submitDraft(request: ElicitationActionRequest, draft: Map<String, JsonElement>) {
        val valid = validateElicitationDraft(request.payload.schema, draft)
        if (valid.issues.isEmpty()) respond(request, ElicitationResponse.Accept(valid.content))
    }

    internal fun decline(request: ElicitationActionRequest) {
        respond(request, ElicitationResponse.Decline)
    }

    internal fun cancelRequest(request: ElicitationActionRequest) {
        respond(request, ElicitationResponse.Cancel)
    }

    internal fun check(request: ElicitationActionRequest) {
        if (retired) return
        val entry = entry(request.receiptKey)
        if (entry.receipt == ElicitationReceipt.Unconfirmed && entry.operation == null) {
            refresh(request.receiptKey, explicit = true)
        }
    }

    private fun ElicitationEditor?.ownedBy(
        request: ElicitationActionRequest,
        source: String,
    ): Boolean =
        this != null && this.source == source && this.request.resourceKey == request.resourceKey

    private fun updateEditorDraft(
        request: ElicitationActionRequest,
        source: String,
        transform: (Map<String, JsonElement>) -> Map<String, JsonElement>,
    ) {
        mutable.update { current ->
            val currentEntry = current.entries[request.receiptKey] ?: ElicitationEntry()
            val editor = current.editor
            if (
                !editor.ownedBy(request, source) ||
                    currentEntry.receipt != ElicitationReceipt.Pending ||
                    currentEntry.operation == ElicitationOperation.Responding
            ) {
                current
            } else {
                val owned = checkNotNull(editor)
                current.copy(editor = owned.copy(draft = transform(owned.draft)))
            }
        }
    }

    private fun entry(key: ElicitationReceiptKey) = state.value.entries[key] ?: ElicitationEntry()

    private fun closeEditor(key: ElicitationReceiptKey) {
        mutable.update {
            if (it.editor?.request?.receiptKey == key) it.copy(editor = null) else it
        }
    }

    private fun prune(key: ElicitationReceiptKey) {
        if (key in mounted.keys || key in jobs || state.value.editor?.request?.receiptKey == key)
            return
        mutable.update { it.copy(entries = it.entries - key) }
    }

    private fun update(key: ElicitationReceiptKey, change: (ElicitationEntry) -> ElicitationEntry) {
        mutable.update {
            it.copy(entries = it.entries + (key to change(it.entries[key] ?: ElicitationEntry())))
        }
    }

    private fun settle(
        key: ElicitationReceiptKey,
        receipt: ElicitationReceipt,
        forgetWrite: Boolean = true,
    ) {
        if (forgetWrite) potentiallySent.remove(key)
        mutable.update {
            val entry = it.entries[key] ?: ElicitationEntry()
            it.copy(
                entries = it.entries + (key to entry.copy(receipt = receipt, problem = null)),
                editor = it.editor?.takeUnless { editor -> editor.request.receiptKey == key },
            )
        }
    }

    private fun launchOperation(
        key: ElicitationReceiptKey,
        operation: ElicitationOperation,
        work: suspend () -> Unit,
    ) {
        if (retired || key in jobs) return
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val owner = currentCoroutineContext()[Job]
                try {
                    work()
                } finally {
                    if (!retired && jobs[key] === owner) {
                        jobs.remove(key)
                        update(key) { it.copy(operation = null) }
                        prune(key)
                        val forceIfAnswered = queuedReads.remove(key)
                        if (
                            forceIfAnswered != null &&
                                key in visible.keys &&
                                (forceIfAnswered ||
                                    entry(key).receipt != ElicitationReceipt.Answered)
                        ) {
                            refresh(key)
                        }
                    }
                }
            }
        jobs[key] = job
        update(key) { it.copy(operation = operation, problem = null) }
        job.start()
    }

    private fun recordedInTranscript(key: ElicitationReceiptKey): Boolean {
        val current = history.value
        return key.threadId.equals(current.thread?.id, ignoreCase = true) &&
            key.requestId in current.transcript?.answeredInputIds.orEmpty()
    }

    private suspend fun isEnabled(): Boolean = "mcpFormElicitation" in featureSwitches.read()

    private fun refresh(
        key: ElicitationReceiptKey,
        explicit: Boolean = false,
        forceIfAnswered: Boolean = true,
    ) {
        if (key in jobs) {
            queuedReads[key] = (queuedReads[key] == true) || forceIfAnswered
            return
        }
        launchOperation(key, ElicitationOperation.Reading) {
            try {
                val enabled = readWithBoundedRetry({ key in visible.keys }) { isEnabled() }
                currentCoroutineContext().ensureActive()
                if (!enabled) {
                    settle(key, ElicitationReceipt.Unavailable, forgetWrite = false)
                } else if (
                    entry(key).receipt == ElicitationReceipt.Answered ||
                        recordedInTranscript(key) ||
                        readWithBoundedRetry({ key in visible.keys }) {
                            continuation.receipt(key.threadId, key.requestId) != null
                        }
                ) {
                    currentCoroutineContext().ensureActive()
                    markAnswered(key, notify = key in potentiallySent)
                } else if (entry(key).receipt != ElicitationReceipt.Answered) {
                    currentCoroutineContext().ensureActive()
                    if (explicit) potentiallySent.remove(key)
                    val receipt =
                        if (key in potentiallySent) ElicitationReceipt.Unconfirmed
                        else ElicitationReceipt.Pending
                    update(key) { it.copy(receipt = receipt) }
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                readFailed(key, error)
            }
        }
    }

    private fun respond(request: ElicitationActionRequest, response: ElicitationResponse) {
        val key = request.receiptKey
        if (retired || !entry(key).canRespond) return
        launchOperation(key, ElicitationOperation.Responding) {
            try {
                if (!isEnabled()) {
                    settle(key, ElicitationReceipt.Unavailable, forgetWrite = false)
                    return@launchOperation
                }
                if (
                    entry(key).receipt == ElicitationReceipt.Answered ||
                        recordedInTranscript(key) ||
                        continuation.receipt(key.threadId, key.requestId) != null
                ) {
                    markAnswered(key, notify = false)
                    return@launchOperation
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                readFailed(key, error)
                return@launchOperation
            }
            // A realtime receipt can settle the request while the pre-send read is suspended.
            if (entry(key).receipt != ElicitationReceipt.Pending) return@launchOperation
            currentCoroutineContext().ensureActive()
            val prompt = formatElicitationIntentMessage(request, response)
            potentiallySent.add(key)
            try {
                continuation.sendOnce(key.threadId, key.requestId, prompt)
                markAnswered(key, notify = true)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (entry(key).receipt == ElicitationReceipt.Answered) return@launchOperation
                when {
                    error.isWorkspaceSessionFailure() -> {
                        potentiallySent.remove(key)
                        onSessionFailure(error)
                    }
                    error.definitivelyRejectedWrite() || error.canRetryUnexecutedWrite() -> {
                        potentiallySent.remove(key)
                        update(key) { it.copy(problem = ElicitationProblem.WriteFailed) }
                    }
                    else -> reconcileWrite(key)
                }
            }
        }
    }

    private suspend fun reconcileWrite(key: ElicitationReceiptKey) {
        update(key) { it.copy(receipt = ElicitationReceipt.Unconfirmed) }
        try {
            if (continuation.receipt(key.threadId, key.requestId) != null)
                markAnswered(key, notify = true)
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            readFailed(key, error)
        }
    }

    private fun markAnswered(key: ElicitationReceiptKey, notify: Boolean) {
        settle(key, ElicitationReceipt.Answered)
        if (notify) onAccepted(key.threadId)
    }

    private fun readFailed(key: ElicitationReceiptKey, error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) {
            onSessionFailure(error)
        } else if (entry(key).receipt != ElicitationReceipt.Answered) {
            if (error is ApiFailure.Http && error.status in setOf(400, 403, 404)) {
                settle(key, ElicitationReceipt.Unavailable)
            } else {
                update(key) {
                    it.copy(
                        receipt =
                            if (key in potentiallySent) ElicitationReceipt.Unconfirmed
                            else it.receipt,
                        problem = ElicitationProblem.ReadFailed,
                    )
                }
            }
        }
    }

    override fun onCleared() {
        retired = true
        mutable.value = State()
        jobs.clear()
        queuedReads.clear()
        potentiallySent.clear()
    }
}
