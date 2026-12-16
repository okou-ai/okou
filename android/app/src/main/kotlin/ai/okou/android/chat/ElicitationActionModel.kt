package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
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

internal data class ElicitationEditor(
    val request: ElicitationActionRequest,
    val draft: Map<String, JsonElement>,
    val showValidation: Boolean = false,
) {
    override fun toString() = "ElicitationEditor"
}

internal data class ElicitationCardState(
    val entry: FollowupState,
    val editor: ElicitationEditor?,
)

class ElicitationActionModel
internal constructor(
    composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
) {
    private data class State(
        val entries: Map<ElicitationReceiptKey, FollowupState> = emptyMap(),
        val editor: ElicitationEditor? = null,
    )

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow(State())
    private val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ElicitationReceiptKey>(scope)
    private var retired = false

    internal fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in cards.visibleKeys) reconcileRecorded(key)
    }

    private fun reconcileRecorded(key: ElicitationReceiptKey): Boolean {
        val entry = effectiveEntry(key)
        if (entry.isReceipt && entry != state.value.entries[key]) setEntry(key, entry)
        return entry.isReceipt
    }

    private fun project(
        request: ElicitationActionRequest,
        state: State,
        recorded: FollowupDelivery?,
    ): ElicitationCardState {
        val entry = effectiveEntry(request.receiptKey, state, recorded)
        return ElicitationCardState(
            entry,
            if (entry.isReceipt) null
            else state.editor?.takeIf { it.request.resourceKey == request.resourceKey },
        )
    }

    private fun effectiveEntry(
        key: ElicitationReceiptKey,
        current: State = state.value,
        recorded: FollowupDelivery? = continuation.recorded(key.threadId, key.requestId),
    ): FollowupState = (current.entries[key] ?: FollowupState.Idle).reconcile(recorded)

    private fun activeEditor(current: State = state.value): ElicitationEditor? =
        current.editor?.takeUnless { effectiveEntry(it.request.receiptKey, current).isReceipt }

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
        if (cards.activate(key)) reconcileRecorded(key)
    }

    internal fun deactivate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (cards.deactivate(key)) prune(key)
    }

    internal fun open(request: ElicitationActionRequest): Boolean {
        if (retired || activeEditor() != null || !effectiveEntry(request.receiptKey).canSend) {
            return false
        }
        val schema = request.payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) return false
        mutable.update {
            it.copy(editor = ElicitationEditor(request, initialElicitationDraft(schema)))
        }
        return true
    }

    internal fun dismiss(request: ElicitationActionRequest): Boolean {
        if (effectiveEntry(request.receiptKey) == FollowupState.Sending) return false
        closeEditor(request)
        return true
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
        if (!effectiveEntry(key).canSend) return
        val schema = request.payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) {
            submitDraft(request, currentValues)
            return
        }
        var submittedDraft: Map<String, JsonElement>? = null
        mutable.update { current ->
            val editor = activeEditor(current)
            val currentEntry = effectiveEntry(key, current)
            if (!currentEntry.canSend || editor?.request?.resourceKey != request.resourceKey) {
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
            if (editor?.request?.resourceKey != request.resourceKey || !currentEntry.canSend) {
                current
            } else {
                current.copy(editor = editor.copy(draft = transform(editor.draft)))
            }
        }
    }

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
        val staleEditor = state.value.editor?.request?.receiptKey == key
        if (!staleEditor && key !in state.value.entries) return
        val evicted = cards.keyToEvict(key, retain = key in state.value.entries)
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

    private fun setEntry(key: ElicitationReceiptKey, entry: FollowupState) {
        mutable.update {
            it.copy(
                entries = it.entries + (key to entry),
                editor =
                    it.editor?.takeUnless { editor ->
                        entry.isReceipt && editor.request.receiptKey == key
                    },
            )
        }
    }

    private fun respond(request: ElicitationActionRequest, response: ElicitationResponse) {
        val key = request.receiptKey
        if (retired || !effectiveEntry(key).canSend) return
        cards.launchExclusive(
            key = key,
            onStarted = { setEntry(key, FollowupState.Sending) },
            onFinally = {
                if (!retired) {
                    if (state.value.entries[key] == FollowupState.Sending) {
                        setEntry(key, FollowupState.Idle)
                    }
                    prune(key)
                }
            },
        ) {
            if (reconcileRecorded(key)) return@launchExclusive
            val prompt = formatElicitationIntentMessage(request, response)
            try {
                val delivery = continuation.send(key.threadId, key.requestId, prompt)
                setEntry(key, delivery.toFollowupState())
                if (delivery == FollowupDelivery.Sent) onAccepted(key.threadId)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (!reconcileRecorded(key) && !error.isWorkspaceSessionFailure()) {
                    setEntry(key, FollowupState.Failed)
                }
                if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
            }
        }
    }

    internal fun clear() {
        retired = true
        mutable.update { State() }
        cards.clear()
    }
}
