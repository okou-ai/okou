package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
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
    private var retired = false

    internal fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in cards.visibleKeys) refresh(key)
    }

    private fun ElicitationEntry.reconciled(recorded: Boolean): ElicitationEntry =
        if (
            recorded &&
                receipt != ElicitationReceipt.Unavailable &&
                !(receipt == ElicitationReceipt.Loading &&
                    operation == ElicitationOperation.Reading)
        ) {
            copy(receipt = ElicitationReceipt.Answered, problem = null)
        } else {
            this
        }

    private fun project(
        request: ElicitationActionRequest,
        state: State,
        recorded: FollowupDelivery?,
    ): ElicitationCardState {
        val rawEntry = state.entries[request.receiptKey] ?: ElicitationEntry()
        val entry = rawEntry.reconciled(recorded != null)
        return ElicitationCardState(
            entry,
            if (entry.receipt == ElicitationReceipt.Answered) null
            else state.editor?.takeIf { it.request.resourceKey == request.resourceKey },
        )
    }

    private fun isRecorded(key: ElicitationReceiptKey): Boolean =
        continuation.recorded(key.threadId, key.requestId) != null

    private fun effectiveEntry(
        key: ElicitationReceiptKey,
        current: State = state.value,
    ): ElicitationEntry = (current.entries[key] ?: ElicitationEntry()).reconciled(isRecorded(key))

    private fun activeEditor(current: State = state.value): ElicitationEditor? =
        current.editor?.takeUnless { isRecorded(it.request.receiptKey) }

    internal fun currentCard(request: ElicitationActionRequest): ElicitationCardState =
        project(request, state.value, continuation.recorded(request.threadId, request.requestId))

    internal fun observe(request: ElicitationActionRequest): Flow<ElicitationCardState> {
        val recorded =
            history
                .map { continuation.recorded(request.threadId, request.requestId, it) }
                .distinctUntilChanged()
        return combine(state, recorded) { current, receipt -> project(request, current, receipt) }
            .distinctUntilChanged()
    }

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
            update(key) { it.copy(operation = null) }
        }
        prune(key)
    }

    internal fun open(request: ElicitationActionRequest): Boolean {
        if (retired || activeEditor() != null || !effectiveEntry(request.receiptKey).canRespond) {
            return false
        }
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
        if (!effectiveEntry(key).canRespond) return
        val schema = request.payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) {
            submitDraft(request, currentValues)
            return
        }
        var submittedDraft: Map<String, JsonElement>? = null
        mutable.update { current ->
            val editor = activeEditor(current)
            val currentEntry = effectiveEntry(key, current)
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

    private fun updateEditorDraft(
        request: ElicitationActionRequest,
        transform: (Map<String, JsonElement>) -> Map<String, JsonElement>,
    ) {
        mutable.update { current ->
            val currentEntry = effectiveEntry(request.receiptKey, current)
            val editor = activeEditor(current)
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
            cards.isVisible(key) || cards.hasJob(key) || activeEditor()?.request?.receiptKey == key
        ) {
            return
        }
        val staleEditor = state.value.editor?.request?.receiptKey == key && isRecorded(key)
        val evicted =
            cards.keyToEvict(
                key,
                retain = effectiveEntry(key).receipt != ElicitationReceipt.Loading,
            )
        if (evicted == null && !staleEditor) return
        mutable.update { current ->
            current.copy(
                entries = if (evicted != null) current.entries - evicted else current.entries,
                editor =
                    if (staleEditor && current.editor?.request?.receiptKey == key) null
                    else current.editor,
            )
        }
    }

    private fun update(key: ElicitationReceiptKey, change: (ElicitationEntry) -> ElicitationEntry) {
        mutable.update {
            it.copy(entries = it.entries + (key to change(it.entries[key] ?: ElicitationEntry())))
        }
    }

    private fun settle(key: ElicitationReceiptKey, receipt: ElicitationReceipt) {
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
                    if (cards.takePending(key) && cards.isVisible(key)) refresh(key)
                }
            },
            work = work,
        )
    }

    private suspend fun isEnabled(): Boolean = "mcpFormElicitation" in featureSwitches.read()

    private fun refresh(key: ElicitationReceiptKey) {
        if (cards.hasJob(key)) {
            cards.requestPending(key)
            return
        }
        launchOperation(key, ElicitationOperation.Reading) {
            try {
                val enabled = readWithBoundedRetry({ cards.isVisible(key) }) { isEnabled() }
                currentCoroutineContext().ensureActive()
                if (!enabled) {
                    settle(key, ElicitationReceipt.Unavailable)
                } else if (entry(key).receipt == ElicitationReceipt.Answered || isRecorded(key)) {
                    settle(key, ElicitationReceipt.Answered)
                } else {
                    update(key) { it.copy(receipt = ElicitationReceipt.Pending) }
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                readFailed(key, error)
            }
        }
    }

    private fun respond(request: ElicitationActionRequest, response: ElicitationResponse) {
        val key = request.receiptKey
        if (retired || !effectiveEntry(key).canRespond) return
        launchOperation(key, ElicitationOperation.Responding) {
            try {
                if (!isEnabled()) {
                    settle(key, ElicitationReceipt.Unavailable)
                    return@launchOperation
                }
                if (entry(key).receipt == ElicitationReceipt.Answered || isRecorded(key)) {
                    settle(key, ElicitationReceipt.Answered)
                    return@launchOperation
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                readFailed(key, error)
                return@launchOperation
            }
            if (entry(key).receipt != ElicitationReceipt.Pending) return@launchOperation
            currentCoroutineContext().ensureActive()
            val prompt = formatElicitationIntentMessage(request, response)
            try {
                continuation.sendOnce(key.threadId, key.requestId, prompt)
                settle(key, ElicitationReceipt.Answered)
                onAccepted(key.threadId)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (effectiveEntry(key).receipt == ElicitationReceipt.Answered)
                    return@launchOperation
                if (error.isWorkspaceSessionFailure()) {
                    onSessionFailure(error)
                } else {
                    update(key) { it.copy(problem = ElicitationProblem.WriteFailed) }
                }
            }
        }
    }

    private fun readFailed(key: ElicitationReceiptKey, error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) {
            onSessionFailure(error)
        } else if (effectiveEntry(key).receipt != ElicitationReceipt.Answered) {
            if (error is ApiFailure.Http && error.status in setOf(400, 403, 404)) {
                settle(key, ElicitationReceipt.Unavailable)
            } else {
                update(key) { it.copy(problem = ElicitationProblem.ReadFailed) }
            }
        }
    }

    internal fun clear() {
        retired = true
        mutable.value = State()
        cards.clear()
    }
}
