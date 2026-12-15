package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceFeatureSwitches
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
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
    scope: CoroutineScope,
) {
    private data class State(
        val entries: Map<ElicitationReceiptKey, ElicitationEntry> = emptyMap(),
        val editor: ElicitationEditor? = null,
    )

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow(State())
    private val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ElicitationReceiptKey>(scope)
    private val queuedReads = mutableMapOf<ElicitationReceiptKey, Boolean>()
    private val potentiallySent = mutableSetOf<ElicitationReceiptKey>()
    private var retired = false

    init {
        scope.launch {
            history
                .distinctUntilChanged { previous, next ->
                    previous.thread?.id == next.thread?.id &&
                        previous.transcript?.inputReceipts == next.transcript?.inputReceipts
                }
                .collect { ui ->
                    if (retired || ui.transcript?.inputReceipts.isNullOrEmpty()) return@collect
                    for ((key, entry) in state.value.entries) {
                        if (continuation.recorded(key.threadId, key.requestId, ui) != null) {
                            when (entry.receipt) {
                                ElicitationReceipt.Pending,
                                ElicitationReceipt.Unconfirmed ->
                                    settle(key, ElicitationReceipt.Answered)
                                ElicitationReceipt.Loading ->
                                    if (entry.operation == null && cards.isVisible(key)) {
                                        refresh(key)
                                    }
                                else -> Unit
                            }
                        }
                    }
                }
        }
    }

    internal fun onChatChanges(changes: ChatChanges) {
        if (retired || (!changes.resync && changes.messageThreads.isEmpty())) return
        for (key in cards.visibleKeys) {
            val messageUpdate =
                key in potentiallySent &&
                    changes.messageThreads.any { it.equals(key.threadId, ignoreCase = true) }
            if (changes.resync || messageUpdate) {
                refresh(key, forceIfAnswered = changes.resync)
            }
        }
    }

    private fun State.card(request: ElicitationActionRequest) =
        ElicitationCardState(
            entries[request.receiptKey] ?: ElicitationEntry(),
            editor?.takeIf { it.request.resourceKey == request.resourceKey },
        )

    internal fun currentCard(request: ElicitationActionRequest) = state.value.card(request)

    internal fun observe(request: ElicitationActionRequest): Flow<ElicitationCardState> =
        state.map { it.card(request) }.distinctUntilChanged()

    internal fun activate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (cards.activate(key)) refresh(key)
    }

    internal fun deactivate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (!cards.deactivate(key)) return
        if (entry(key).operation == ElicitationOperation.Reading) {
            cards.cancel(key)
            queuedReads.remove(key)
            update(key) { it.copy(operation = null) }
        }
        prune(key)
    }

    internal fun open(request: ElicitationActionRequest): Boolean {
        if (retired || state.value.editor != null || !entry(request.receiptKey).canRespond)
            return false
        val schema = request.payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) return false
        mutable.update {
            it.copy(editor = ElicitationEditor(request, initialElicitationDraft(schema)))
        }
        return true
    }

    internal fun dismiss(request: ElicitationActionRequest) {
        if (entry(request.receiptKey).operation != ElicitationOperation.Responding) {
            closeEditor(request)
        }
    }

    internal fun edit(
        request: ElicitationActionRequest,
        field: String,
        value: JsonElement?,
    ) {
        if (retired || field !in request.payload.schema.fields) return
        updateEditorDraft(request) { draft ->
            if (value == null) draft - field else draft + (field to value)
        }
    }

    internal fun toggleOption(
        request: ElicitationActionRequest,
        field: String,
        optionValue: String,
        checked: Boolean,
    ) {
        if (retired) return
        val schemaField = request.payload.schema.fields[field] ?: return
        if (schemaField.kind !is ElicitationFieldKind.MultipleChoice) return
        val target = JsonPrimitive(optionValue)
        updateEditorDraft(request) { draft ->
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
            if (!currentEntry.canRespond || editor?.request?.resourceKey != request.resourceKey) {
                submittedDraft = null
                current
            } else {
                val draft = editor.draft + currentValues.filterKeys { it in schema.fields }
                submittedDraft = draft
                current.copy(editor = editor.copy(draft = draft, showValidation = true))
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

    private fun updateEditorDraft(
        request: ElicitationActionRequest,
        transform: (Map<String, JsonElement>) -> Map<String, JsonElement>,
    ) {
        mutable.update { current ->
            val currentEntry = current.entries[request.receiptKey] ?: ElicitationEntry()
            val editor = current.editor
            if (
                editor?.request?.resourceKey != request.resourceKey ||
                    currentEntry.receipt != ElicitationReceipt.Pending ||
                    currentEntry.operation == ElicitationOperation.Responding
            ) {
                current
            } else {
                current.copy(editor = editor.copy(draft = transform(editor.draft)))
            }
        }
    }

    private fun entry(key: ElicitationReceiptKey) = state.value.entries[key] ?: ElicitationEntry()

    internal fun closeEditor(request: ElicitationActionRequest) {
        if (retired || state.value.editor?.request?.resourceKey != request.resourceKey) return
        mutable.update { it.copy(editor = null) }
        prune(request.receiptKey)
    }

    private fun prune(key: ElicitationReceiptKey) {
        if (
            cards.isVisible(key) ||
                cards.hasJob(key) ||
                state.value.editor?.request?.receiptKey == key
        )
            return
        val evicted =
            cards.keyToEvict(key, retain = entry(key).receipt == ElicitationReceipt.Answered)
                ?: return
        mutable.update { it.copy(entries = it.entries - evicted) }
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
        work: suspend CoroutineScope.() -> Unit,
    ) {
        if (retired) return
        cards.launchExclusive(
            key = key,
            onStarted = { update(key) { it.copy(operation = operation, problem = null) } },
            onFinally = {
                if (!retired) {
                    update(key) { it.copy(operation = null) }
                    prune(key)
                    val forceIfAnswered = queuedReads.remove(key)
                    if (
                        forceIfAnswered != null &&
                            cards.isVisible(key) &&
                            (forceIfAnswered || entry(key).receipt != ElicitationReceipt.Answered)
                    ) {
                        refresh(key)
                    }
                }
            },
            work = work,
        )
    }

    private suspend fun isEnabled(): Boolean = "mcpFormElicitation" in featureSwitches.read()

    private fun refresh(
        key: ElicitationReceiptKey,
        explicit: Boolean = false,
        forceIfAnswered: Boolean = true,
    ) {
        if (cards.hasJob(key)) {
            queuedReads[key] = (queuedReads[key] == true) || forceIfAnswered
            return
        }
        launchOperation(key, ElicitationOperation.Reading) {
            try {
                val enabled = readWithBoundedRetry({ cards.isVisible(key) }) { isEnabled() }
                currentCoroutineContext().ensureActive()
                if (!enabled) {
                    settle(key, ElicitationReceipt.Unavailable, forgetWrite = false)
                } else if (
                    entry(key).receipt == ElicitationReceipt.Answered ||
                        continuation.recorded(key.threadId, key.requestId) != null ||
                        readWithBoundedRetry({ cards.isVisible(key) }) {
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
                        continuation.recorded(key.threadId, key.requestId) != null ||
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

    internal fun clear() {
        retired = true
        mutable.value = State()
        cards.clear()
        queuedReads.clear()
        potentiallySent.clear()
    }
}
