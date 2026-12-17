package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.getAndUpdate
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

/** Model-owned text input state so volatile edits survive recomposition and rotation. */
internal class ElicitationTextEditor(val initial: String, present: Boolean) {
    val state = TextFieldState(initial)
    private val hadValue = present

    fun edit(): JsonPrimitive? {
        val current = state.text.toString()
        return if (hadValue || current != initial) JsonPrimitive(current) else null
    }

    fun sync(value: String) {
        if (state.text.toString() != value) state.setTextAndPlaceCursorAtEnd(value)
    }

    fun clear() {
        state.clearText()
    }
}

private fun elicitationTextEditors(
    schema: McpElicitationSchema,
    draft: Map<String, JsonElement>,
): Map<String, ElicitationTextEditor> = buildMap {
    for ((name, field) in schema.fields) {
        if (field.kind is ElicitationFieldKind.Number || field.kind is ElicitationFieldKind.Text) {
            val value = draft[name] as? JsonPrimitive
            put(name, ElicitationTextEditor(value?.content.orEmpty(), value != null))
        }
    }
}

internal data class ElicitationEditor(
    val request: ElicitationActionRequest,
    val draft: Map<String, JsonElement>,
    val showValidation: Boolean = false,
    val validationAttempt: Int = 0,
    val textInputs: Map<String, ElicitationTextEditor> =
        elicitationTextEditors(request.payload.schema, draft),
) {
    fun currentDraft(): Map<String, JsonElement> =
        draft +
            buildMap {
                for ((name, input) in textInputs) {
                    val value = input.edit()
                    if (value != null || name in draft) {
                        put(name, value ?: JsonPrimitive(input.state.text.toString()))
                    }
                }
            }

    fun clearTextInputs() {
        textInputs.values.forEach(ElicitationTextEditor::clear)
    }

    override fun toString() = "ElicitationEditor"
}

internal enum class ElicitationPendingAction {
    Submit,
    Decline,
    Cancel,
}

internal data class ElicitationCardState(
    val entry: FollowupState,
    val editor: ElicitationEditor?,
    val inlineDraft: Map<String, JsonElement> = emptyMap(),
    val pendingAction: ElicitationPendingAction? = null,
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
        val inlineChoices: Map<ElicitationReceiptKey, Map<String, JsonElement>> = emptyMap(),
        val pendingActions: Map<ElicitationReceiptKey, ElicitationPendingAction> = emptyMap(),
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
        val inlineDraft =
            if (entry.isReceipt || request.payload.schema.inlineChoice == null) emptyMap()
            else
                state.inlineChoices[request.receiptKey]
                    ?: initialElicitationDraft(request.payload.schema)
        return ElicitationCardState(
            entry,
            if (entry.isReceipt) null
            else state.editor?.takeIf { it.request.resourceKey == request.resourceKey },
            inlineDraft,
            pendingAction =
                if (entry == FollowupState.Sending) state.pendingActions[request.receiptKey]
                else null,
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

    internal fun selectInlineChoice(request: ElicitationActionRequest, value: JsonElement?) {
        if (retired) return
        val choice = request.payload.schema.inlineChoice ?: return
        val key = request.receiptKey
        mutable.update { current ->
            if (!effectiveEntry(key, current).canSend) return@update current
            val next = if (value == null) emptyMap() else mapOf(choice.key to value)
            current.copy(inlineChoices = current.inlineChoices + (key to next))
        }
    }

    internal fun edit(
        request: ElicitationActionRequest,
        field: String,
        value: JsonElement?,
    ) {
        if (retired || field !in request.payload.schema.fields) return
        var textInput: ElicitationTextEditor? = null
        updateEditorDraft(request) { editor ->
            textInput = editor.textInputs[field]
            if (value == null) editor.draft - field else editor.draft + (field to value)
        }
        textInput?.let { input ->
            when (value) {
                null -> input.clear()
                is JsonPrimitive -> input.sync(value.content)
                else -> Unit
            }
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
        updateEditorDraft(request) { editor ->
            val draft = editor.draft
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
        if (schema.fields.isEmpty()) {
            submitDraft(request, currentValues)
            return
        }
        if (schema.inlineChoice != null) {
            val selected =
                if (currentValues.isNotEmpty()) currentValues
                else state.value.inlineChoices[key] ?: initialElicitationDraft(schema)
            submitDraft(request, selected)
            return
        }
        var validSubmission: ElicitationValidation? = null
        mutable.update { current ->
            val editor = activeEditor(current)
            val currentEntry = effectiveEntry(key, current)
            if (!currentEntry.canSend || editor?.request?.resourceKey != request.resourceKey) {
                validSubmission = null
                current
            } else {
                val draft = editor.currentDraft() + currentValues.filterKeys { it in schema.fields }
                val valid = validateElicitationDraft(schema, draft)
                validSubmission = valid.takeIf { it.issues.isEmpty() }
                current.copy(
                    editor =
                        editor.copy(
                            draft = draft,
                            showValidation = true,
                            validationAttempt =
                                if (valid.issues.isNotEmpty()) editor.validationAttempt + 1
                                else editor.validationAttempt,
                        ),
                )
            }
        }
        validSubmission?.let { respond(request, ElicitationResponse.Accept(it.content)) }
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
        transform: (ElicitationEditor) -> Map<String, JsonElement>,
    ) {
        mutable.update { current ->
            val currentEntry = effectiveEntry(request.receiptKey, current)
            val editor = activeEditor(current)
            if (editor?.request?.resourceKey != request.resourceKey || !currentEntry.canSend) {
                current
            } else {
                current.copy(editor = editor.copy(draft = transform(editor)))
            }
        }
    }

    internal fun closeEditor(request: ElicitationActionRequest) {
        if (retired || state.value.editor?.request?.resourceKey != request.resourceKey) return
        var closed: ElicitationEditor? = null
        mutable.update { current ->
            val existing = current.editor?.takeIf { it.request.resourceKey == request.resourceKey }
            closed = existing
            if (existing == null) current else current.copy(editor = null)
        }
        closed?.clearTextInputs()
        prune(request.receiptKey)
    }

    private fun prune(key: ElicitationReceiptKey) {
        if (
            cards.isVisible(key) || cards.hasJob(key) || activeEditor()?.request?.receiptKey == key
        ) {
            return
        }
        val staleEditor = state.value.editor?.request?.receiptKey == key
        val hasRetained =
            key in state.value.entries ||
                key in state.value.inlineChoices ||
                key in state.value.pendingActions
        if (!staleEditor && !hasRetained) return
        val evicted = cards.keyToEvict(key, retain = hasRetained)
        if (evicted == null && !staleEditor) return
        var removedEditor: ElicitationEditor? = null
        mutable.update { current ->
            val dropEditor = staleEditor && current.editor?.request?.receiptKey == key
            removedEditor = if (dropEditor) current.editor else null
            current.copy(
                entries = if (evicted != null) current.entries - evicted else current.entries,
                inlineChoices =
                    if (evicted != null) current.inlineChoices - evicted else current.inlineChoices,
                pendingActions =
                    if (evicted != null) current.pendingActions - evicted
                    else current.pendingActions,
                editor = if (dropEditor) null else current.editor,
            )
        }
        removedEditor?.clearTextInputs()
    }

    private fun setEntry(
        key: ElicitationReceiptKey,
        entry: FollowupState,
        pendingAction: ElicitationPendingAction? = null,
    ) {
        var removedEditor: ElicitationEditor? = null
        mutable.update { current ->
            val dropEditor = entry.isReceipt && current.editor?.request?.receiptKey == key
            removedEditor = if (dropEditor) current.editor else null
            current.copy(
                entries = current.entries + (key to entry),
                inlineChoices =
                    if (entry.isReceipt) current.inlineChoices - key else current.inlineChoices,
                pendingActions =
                    if (entry == FollowupState.Sending && pendingAction != null) {
                        current.pendingActions + (key to pendingAction)
                    } else {
                        current.pendingActions - key
                    },
                editor = if (dropEditor) null else current.editor,
            )
        }
        removedEditor?.clearTextInputs()
    }

    private fun respond(request: ElicitationActionRequest, response: ElicitationResponse) {
        val key = request.receiptKey
        if (retired || !effectiveEntry(key).canSend) return
        val pendingAction =
            when (response) {
                is ElicitationResponse.Accept -> ElicitationPendingAction.Submit
                ElicitationResponse.Decline -> ElicitationPendingAction.Decline
                ElicitationResponse.Cancel -> ElicitationPendingAction.Cancel
            }
        cards.launchExclusive(
            key = key,
            onStarted = { setEntry(key, FollowupState.Sending, pendingAction) },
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
        val previous = mutable.getAndUpdate { State() }
        previous.editor?.clearTextInputs()
        cards.clear()
    }
}
