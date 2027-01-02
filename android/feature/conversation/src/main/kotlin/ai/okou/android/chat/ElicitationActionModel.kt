package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.FeatureSwitchSnapshot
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

data class ElicitationReceiptKey(
    val threadId: String,
    val requestId: String,
)

internal val ElicitationActionRequest.receiptKey: ElicitationReceiptKey
    get() =
        ElicitationReceiptKey(
            threadId,
            requestId,
        )

internal const val ElicitationRadioLimit = 4

internal val McpElicitationPayload.isOptionalChatForm: Boolean
    get() = schema.required.isEmpty() && isChatQuestion

val McpElicitationSchema.inlineChoice: Map.Entry<String, McpElicitationField>?
    get() =
        fields.entries.singleOrNull()?.takeIf { (key, field) ->
            key in required &&
                field.kind is ElicitationFieldKind.SingleChoice &&
                field.kind.options.size <= ElicitationRadioLimit
        }

/** Model-owned text input state so volatile edits survive recomposition and rotation. */
class ElicitationTextEditor(val initial: String, present: Boolean) {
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

data class ElicitationEditor(
    val request: ElicitationActionRequest,
    val payload: McpElicitationPayload = request.payload,
    val draft: Map<String, JsonElement> = initialElicitationDraft(payload.schema),
    val showValidation: Boolean = false,
    val validationAttempt: Int = 0,
    val textInputs: Map<String, ElicitationTextEditor> =
        elicitationTextEditors(payload.schema, draft),
    val writeIns: Map<String, TextFieldState> =
        if (payload.isChatQuestion)
            payload.schema.fields
                .filterValues { it.kind.choiceOptions != null }
                .mapValues { TextFieldState() }
        else emptyMap(),
) {
    fun withSwitches(switches: FeatureSwitchSnapshot): ElicitationEditor =
        if (writeIns.isEmpty() || switches["chatForms"] == true) this
        else copy(writeIns = emptyMap())

    fun withValue(name: String, value: JsonElement?): ElicitationEditor {
        val next = if (value == null) draft - name else draft + (name to value)
        // A preset also replaces text that was hidden by a live switch change.
        return if (
            value != null &&
                name in writeIns &&
                payload.schema.fields[name]?.kind is ElicitationFieldKind.SingleChoice
        )
            copy(draft = next, writeIns = writeIns + (name to TextFieldState()))
        else copy(draft = next)
    }

    fun validate(values: Map<String, JsonElement> = currentDraft()): ElicitationValidation =
        validateElicitationDraft(
            payload.schema,
            values,
            writeIns.mapValues { it.value.text.toString() },
        )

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
        writeIns.values.forEach { it.clearText() }
    }

    override fun toString() = "ElicitationEditor"
}

enum class ElicitationPendingAction {
    Submit,
    Decline,
    Cancel,
}

enum class ElicitationReadStatus {
    Loading,
    Pending,
    Unavailable,
    LoadFailed,
}

data class ElicitationCardState(
    val entry: FollowupState,
    val editor: ElicitationEditor?,
    val inlineDraft: Map<String, JsonElement> = emptyMap(),
    val inlineWriteIn: TextFieldState? = null,
    val pendingAction: ElicitationPendingAction? = null,
    val readStatus: ElicitationReadStatus? = null,
) {
    val isUnavailable: Boolean
        get() = !entry.isReceipt && readStatus == ElicitationReadStatus.Unavailable

    val isCheckingStatus: Boolean
        get() = !entry.isReceipt && readStatus == ElicitationReadStatus.Loading
}

class ElicitationActionModel(
    private val continuation: ConversationDocumentContinuation,
    private val history: StateFlow<ConversationUiState>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
    private val featureSwitches: StateFlow<FeatureSwitchSnapshot> =
        MutableStateFlow(FeatureSwitchSnapshot()),
) {
    private data class State(
        val entries: Map<ElicitationReceiptKey, FollowupState> = emptyMap(),
        val readStatuses: Map<ElicitationReceiptKey, ElicitationReadStatus> = emptyMap(),
        val editor: ElicitationEditor? = null,
        val inlineChoices: Map<ElicitationReceiptKey, ElicitationEditor> = emptyMap(),
        val pendingActions: Map<ElicitationReceiptKey, ElicitationPendingAction> = emptyMap(),
    ) {
        fun inlineEditor(request: ElicitationActionRequest): ElicitationEditor? =
            inlineChoices[request.receiptKey]?.takeIf {
                it.request.resourceKey == request.resourceKey
            }
    }

    private val mutable = MutableStateFlow(State())
    private val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ElicitationReceiptKey>(scope)
    private val resumed = VisibleConversationCards<ElicitationReceiptKey>()
    private var retired = false
    private val statusReads =
        InputStatusReads<ElicitationReceiptKey, ConversationInputObservation>(
            scope = scope,
            history = history,
            isVisible = resumed::contains,
            isEligible = ::canReadStatus,
            read = { key -> continuation.observeInput(key.threadId, key.requestId) },
            onSuccess = { key, observed ->
                setEntry(
                    key,
                    observed.disposition ?: effectiveEntry(key),
                    readStatus = ElicitationReadStatus.Pending,
                )
            },
            onFailure = { key, unavailable ->
                if (unavailable) {
                    setEntry(
                        key,
                        FollowupState.Idle,
                        readStatus = ElicitationReadStatus.Unavailable,
                    )
                } else if (state.value.readStatuses[key] != ElicitationReadStatus.Unavailable) {
                    setEntry(
                        key,
                        effectiveEntry(key),
                        readStatus = ElicitationReadStatus.LoadFailed,
                    )
                }
            },
            onSessionFailure = onSessionFailure,
            onFinish = { key -> if (!retired) prune(key) },
        )

    fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in resumed.keys) statusReads.refresh(key)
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
        switches: FeatureSwitchSnapshot,
    ): ElicitationCardState {
        val key = request.receiptKey
        val entry = effectiveEntry(key, state, recorded)
        val readStatus = effectiveReadStatus(request, state, entry)
        val payload = request.payload
        val readBlocked =
            !entry.isReceipt &&
                (readStatus == ElicitationReadStatus.Loading ||
                    readStatus == ElicitationReadStatus.Unavailable)
        val inline = state.inlineEditor(request)?.withSwitches(switches)
        val inlineDraft =
            if (entry.isReceipt || readBlocked || payload.schema.inlineChoice == null) {
                emptyMap()
            } else {
                inline?.draft ?: initialElicitationDraft(payload.schema)
            }
        return ElicitationCardState(
            entry = entry,
            editor =
                if (entry.isReceipt || readBlocked) null
                else
                    state.editor
                        ?.takeIf { it.request.resourceKey == request.resourceKey }
                        ?.withSwitches(switches),
            inlineDraft = inlineDraft,
            inlineWriteIn =
                if (entry.isReceipt || readBlocked) null
                else inline?.writeIns?.values?.singleOrNull(),
            pendingAction = if (entry == FollowupState.Sending) state.pendingActions[key] else null,
            readStatus = readStatus,
        )
    }

    private fun effectiveReadStatus(
        request: ElicitationActionRequest,
        current: State,
        entry: FollowupState,
    ): ElicitationReadStatus? =
        when {
            entry.isReceipt -> ElicitationReadStatus.Pending
            else -> current.readStatuses[request.receiptKey] ?: ElicitationReadStatus.Loading
        }

    private fun isReadBlocked(
        request: ElicitationActionRequest,
        current: State = state.value,
        recorded: FollowupDelivery? = continuation.recorded(request.threadId, request.requestId),
    ): Boolean {
        val entry = effectiveEntry(request.receiptKey, current, recorded)
        if (entry.isReceipt) return false
        val status = effectiveReadStatus(request, current, entry)
        return status == ElicitationReadStatus.Loading ||
            status == ElicitationReadStatus.Unavailable
    }

    private fun effectiveEntry(
        key: ElicitationReceiptKey,
        current: State = state.value,
        recorded: FollowupDelivery? = continuation.recorded(key.threadId, key.requestId),
    ): FollowupState = (current.entries[key] ?: FollowupState.Idle).reconcile(recorded)

    private fun activeEditor(current: State = state.value): ElicitationEditor? =
        current.editor?.takeUnless {
            effectiveEntry(it.request.receiptKey, current).isReceipt ||
                isReadBlocked(it.request, current)
        }

    fun currentCard(request: ElicitationActionRequest): ElicitationCardState =
        project(
            request,
            state.value,
            continuation.recorded(request.threadId, request.requestId),
            featureSwitches.value,
        )

    fun observe(request: ElicitationActionRequest): Flow<ElicitationCardState> {
        val recorded =
            history
                .map { it.recordedInput(request.threadId, request.requestId) }
                .distinctUntilChanged()
        return combine(state, recorded, featureSwitches) { current, receipt, switches ->
                project(request, current, receipt, switches)
            }
            .distinctUntilChanged()
    }

    internal fun mount(request: ElicitationActionRequest) {
        cards.activate(request.receiptKey)
    }

    internal fun unmount(request: ElicitationActionRequest) {
        val key = request.receiptKey
        if (cards.deactivate(key)) {
            statusReads.cancel(key)
            prune(key)
        }
    }

    fun activate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (resumed.enter(key)) {
            if (reconcileRecorded(key) || effectiveEntry(key) == FollowupState.Sending) {
                statusReads.cancel(key)
                return
            }
            if (request.payload.isChatQuestion && request.payload.schema.inlineChoice != null) {
                mutable.update { current ->
                    if (current.inlineEditor(request) != null) return@update current
                    current.copy(
                        inlineChoices = current.inlineChoices + (key to ElicitationEditor(request)),
                    )
                }
            }
            statusReads.refresh(key)
        }
    }

    fun deactivate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        resumed.leave(key)
        if (key !in resumed) statusReads.pause(key)
    }

    private fun canReadStatus(key: ElicitationReceiptKey): Boolean =
        !retired && !reconcileRecorded(key) && effectiveEntry(key) != FollowupState.Sending

    fun open(request: ElicitationActionRequest): Boolean {
        if (
            retired ||
                activeEditor() != null ||
                !effectiveEntry(request.receiptKey).canSend ||
                isReadBlocked(request)
        ) {
            return false
        }
        val payload = request.payload
        val schema = payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) return false
        mutable.update { it.copy(editor = ElicitationEditor(request, payload)) }
        return true
    }

    fun dismiss(request: ElicitationActionRequest): Boolean {
        if (effectiveEntry(request.receiptKey) == FollowupState.Sending) return false
        closeEditor(request)
        return true
    }

    fun selectInlineChoice(request: ElicitationActionRequest, value: JsonElement?) {
        if (retired) return
        val key = request.receiptKey
        mutable.update { current ->
            if (!effectiveEntry(key, current).canSend || isReadBlocked(request, current)) {
                return@update current
            }
            val field = request.payload.schema.inlineChoice?.key ?: return@update current
            val editor = current.inlineEditor(request) ?: ElicitationEditor(request)
            current.copy(
                inlineChoices = current.inlineChoices + (key to editor.withValue(field, value)),
            )
        }
    }

    fun edit(
        request: ElicitationActionRequest,
        field: String,
        value: JsonElement?,
    ) {
        if (retired) return
        var textInput: ElicitationTextEditor? = null
        updateEditor(request) { editor ->
            if (field !in editor.payload.schema.fields) return@updateEditor editor
            textInput = editor.textInputs[field]
            editor.withValue(field, value)
        }
        textInput?.let { input ->
            when (value) {
                null -> input.clear()
                is JsonPrimitive -> input.sync(value.content)
                else -> Unit
            }
        }
    }

    fun toggleOption(
        request: ElicitationActionRequest,
        field: String,
        optionValue: String,
        checked: Boolean,
    ) {
        if (retired) return
        val target = JsonPrimitive(optionValue)
        updateEditor(request) { editor ->
            if (editor.payload.schema.fields[field]?.kind !is ElicitationFieldKind.MultipleChoice) {
                return@updateEditor editor
            }
            val draft = editor.draft
            val existing = (draft[field] as? JsonArray).orEmpty()
            val next =
                if (checked) {
                    if (target in existing) existing else existing + target
                } else {
                    existing.filterNot { it == target }
                }
            editor.withValue(field, JsonArray(next))
        }
    }

    fun submit(
        request: ElicitationActionRequest,
        currentValues: Map<String, JsonElement> = emptyMap(),
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
        skipAll: Boolean = false,
    ) {
        if (retired) return
        val key = request.receiptKey
        if (!effectiveEntry(key).canSend || isReadBlocked(request)) return
        val payload = request.payload
        if (skipAll && !payload.isOptionalChatForm) return
        val schema = payload.schema
        if (schema.fields.isEmpty()) {
            submitDraft(request, schema, currentValues, labels)
            return
        }
        if (schema.inlineChoice != null) {
            val inline = state.value.inlineEditor(request)
            val selected =
                if (currentValues.isNotEmpty()) currentValues
                else inline?.draft ?: initialElicitationDraft(schema)
            val writeIn = inline?.withSwitches(featureSwitches.value)?.writeIns.orEmpty()
            submitDraft(request, schema, selected, labels, writeIn)
            return
        }
        var validSubmission: ElicitationValidation? = null
        mutable.update { current ->
            val editor = activeEditor(current)
            val currentEntry = effectiveEntry(key, current)
            if (
                !currentEntry.canSend ||
                    isReadBlocked(request, current) ||
                    editor?.request?.resourceKey != request.resourceKey
            ) {
                validSubmission = null
                current
            } else {
                val editorSchema = editor.payload.schema
                val draft =
                    editor.currentDraft() + currentValues.filterKeys { it in editorSchema.fields }
                val valid = editor.withSwitches(featureSwitches.value).validate(draft)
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
        val content = validSubmission?.content ?: return
        // A text edit can change the intended action before the footer recomposes.
        if (skipAll != (payload.isOptionalChatForm && content.isEmpty())) return
        val response =
            if (skipAll) ElicitationResponse.Decline else ElicitationResponse.Accept(content)
        // Skip all submits the sheet, even though the wire decision is decline.
        respond(request, response, ElicitationPendingAction.Submit, labels)
    }

    private fun submitDraft(
        request: ElicitationActionRequest,
        schema: McpElicitationSchema,
        draft: Map<String, JsonElement>,
        labels: ChatQuestionAnswerLabels,
        writeIns: Map<String, TextFieldState> = emptyMap(),
    ) {
        val valid =
            validateElicitationDraft(schema, draft, writeIns.mapValues { it.value.text.toString() })
        if (valid.issues.isEmpty()) {
            respond(
                request,
                ElicitationResponse.Accept(valid.content),
                ElicitationPendingAction.Submit,
                labels,
            )
        }
    }

    fun decline(
        request: ElicitationActionRequest,
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
    ) {
        respond(request, ElicitationResponse.Decline, ElicitationPendingAction.Decline, labels)
    }

    fun cancelRequest(
        request: ElicitationActionRequest,
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
    ) {
        respond(request, ElicitationResponse.Cancel, ElicitationPendingAction.Cancel, labels)
    }

    private fun updateEditor(
        request: ElicitationActionRequest,
        transform: (ElicitationEditor) -> ElicitationEditor,
    ) {
        mutable.update { current ->
            val currentEntry = effectiveEntry(request.receiptKey, current)
            val editor = activeEditor(current)
            if (editor?.request?.resourceKey != request.resourceKey || !currentEntry.canSend) {
                current
            } else {
                current.copy(editor = transform(editor))
            }
        }
    }

    fun closeEditor(request: ElicitationActionRequest) {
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
            cards.isVisible(key) ||
                cards.hasJob(key) ||
                statusReads.isRunning(key) ||
                activeEditor()?.request?.receiptKey == key
        ) {
            return
        }
        val staleEditor = state.value.editor?.request?.receiptKey == key
        val hasRetained =
            key in state.value.entries ||
                key in state.value.readStatuses ||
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
                readStatuses =
                    if (evicted != null) current.readStatuses - evicted else current.readStatuses,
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
        closeEditor: Boolean = false,
        readStatus: ElicitationReadStatus? = null,
    ) {
        val discardInput = entry.isReceipt || readStatus == ElicitationReadStatus.Unavailable
        fun shouldClose(editor: ElicitationEditor) =
            (discardInput || closeEditor) && editor.request.receiptKey == key

        val previous = mutable.getAndUpdate { current ->
            val inline = current.inlineChoices[key]
            current.copy(
                entries = current.entries + (key to entry),
                readStatuses =
                    if (readStatus != null) current.readStatuses + (key to readStatus)
                    else current.readStatuses,
                inlineChoices =
                    when {
                        !discardInput || inline == null -> current.inlineChoices
                        entry.isReceipt -> current.inlineChoices - key
                        // A visible card can regain access on resync without another activate().
                        else -> current.inlineChoices + (key to ElicitationEditor(inline.request))
                    },
                pendingActions =
                    if (entry == FollowupState.Sending && pendingAction != null) {
                        current.pendingActions + (key to pendingAction)
                    } else {
                        current.pendingActions - key
                    },
                editor = current.editor?.takeUnless(::shouldClose),
            )
        }
        if (discardInput) previous.inlineChoices[key]?.clearTextInputs()
        previous.editor?.takeIf(::shouldClose)?.clearTextInputs()
    }

    private fun respond(
        request: ElicitationActionRequest,
        response: ElicitationResponse,
        pendingAction: ElicitationPendingAction,
        labels: ChatQuestionAnswerLabels,
    ) {
        val key = request.receiptKey
        if (retired || !effectiveEntry(key).canSend || isReadBlocked(request)) return
        // A pending status read must not block or race with an explicit submission write.
        statusReads.cancel(key)
        cards.launchExclusive(
            key = key,
            onStarted = { setEntry(key, FollowupState.Sending, pendingAction) },
            onFinally = { finishSending(key) },
        ) {
            if (reconcileRecorded(key)) return@launchExclusive
            val prompt = formatElicitationIntentMessage(request, response)
            val questionDocument = buildChatQuestionAnswerDocument(request, response, labels)
            try {
                val delivery =
                    if (questionDocument != null) {
                        continuation.sendDocument(
                            key.threadId,
                            key.requestId,
                            prompt,
                            questionDocument,
                        )
                    } else {
                        continuation.send(key.threadId, key.requestId, prompt)
                    }
                setEntry(
                    key,
                    delivery.toFollowupState(),
                    readStatus = ElicitationReadStatus.Pending,
                )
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

    private fun finishSending(key: ElicitationReceiptKey) {
        if (!retired) {
            if (state.value.entries[key] == FollowupState.Sending) {
                if (!reconcileRecorded(key)) setEntry(key, FollowupState.Idle)
            }
            prune(key)
        }
    }

    fun clear() {
        retired = true
        val previous = mutable.getAndUpdate { State() }
        previous.editor?.clearTextInputs()
        previous.inlineChoices.values.forEach(ElicitationEditor::clearTextInputs)
        statusReads.clear()
        cards.clear()
    }
}
