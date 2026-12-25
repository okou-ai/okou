package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.targetUnavailable
import ai.okou.android.auth.FeatureSwitchSnapshot
import ai.okou.android.connectors.MemberConfirmationCallback
import ai.okou.android.connectors.MemberConfirmationForm
import ai.okou.android.connectors.MemberConfirmationSource
import ai.okou.android.connectors.MemberToolGrant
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

internal data class ElicitationReceiptKey(
    val threadId: String,
    val requestId: String,
    val member: Boolean,
    val grant: MemberToolGrant?,
)

internal val ElicitationActionRequest.receiptKey: ElicitationReceiptKey
    get() =
        ElicitationReceiptKey(
            threadId,
            requestId,
            payload.requiresMemberConfirmation,
            payload.grant,
        )

internal const val ElicitationRadioLimit = 4

internal val McpElicitationPayload.isOptionalChatForm: Boolean
    get() = schema.required.isEmpty() && isChatQuestion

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

internal enum class ElicitationPendingAction {
    Submit,
    Decline,
    Cancel,
    Notify,
}

internal enum class ElicitationReadStatus {
    Loading,
    Pending,
    Unavailable,
    LoadFailed,
}

internal enum class MemberAnswerStatus {
    Ready,
    Unconfirmed,
    Rejected,
}

internal sealed interface MemberConfirmationState {
    data object Unloaded : MemberConfirmationState

    data object Loading : MemberConfirmationState

    data object LoadFailed : MemberConfirmationState

    data object Unavailable : MemberConfirmationState

    data class Pending(
        val payload: McpElicitationPayload,
        val token: String,
        val source: MemberConfirmationSource,
        val answerStatus: MemberAnswerStatus = MemberAnswerStatus.Ready,
    ) : MemberConfirmationState {
        override fun toString() =
            "MemberConfirmationState.Pending(source=$source, answerStatus=$answerStatus)"
    }

    data class Answered(
        val payload: McpElicitationPayload,
        val callback: MemberConfirmationCallback,
    ) : MemberConfirmationState {
        override fun toString() = "MemberConfirmationState.Answered(refused=${callback.refused})"
    }
}

internal data class ElicitationCardState(
    val entry: FollowupState,
    val editor: ElicitationEditor?,
    val inlineDraft: Map<String, JsonElement> = emptyMap(),
    val inlineWriteIn: TextFieldState? = null,
    val pendingAction: ElicitationPendingAction? = null,
    val memberConfirmation: MemberConfirmationState? = null,
    val workspaceApproval: WorkspaceApproval? = null,
    val readStatus: ElicitationReadStatus? = null,
) {
    val isUnavailable: Boolean
        get() =
            !entry.isReceipt &&
                (readStatus == ElicitationReadStatus.Unavailable ||
                    memberConfirmation == MemberConfirmationState.Unavailable)

    val isCheckingStatus: Boolean
        get() = !entry.isReceipt && readStatus == ElicitationReadStatus.Loading
}

class ElicitationActionModel
internal constructor(
    private val composer: ChatComposerService,
    private val history: StateFlow<ConversationUiState>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
    private val memberConfirmations: MemberConfirmationService? = null,
    private val featureSwitches: StateFlow<FeatureSwitchSnapshot> =
        MutableStateFlow(FeatureSwitchSnapshot()),
) {
    private data class State(
        val entries: Map<ElicitationReceiptKey, FollowupState> = emptyMap(),
        val readStatuses: Map<ElicitationReceiptKey, ElicitationReadStatus> = emptyMap(),
        val editor: ElicitationEditor? = null,
        val inlineChoices: Map<ElicitationReceiptKey, ElicitationEditor> = emptyMap(),
        val pendingActions: Map<ElicitationReceiptKey, ElicitationPendingAction> = emptyMap(),
        val memberConfirmations: Map<ElicitationReceiptKey, MemberConfirmationState> = emptyMap(),
    ) {
        fun inlineEditor(request: ElicitationActionRequest): ElicitationEditor? =
            inlineChoices[request.receiptKey]?.takeIf {
                it.request.resourceKey == request.resourceKey
            }
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val mutable = MutableStateFlow(State())
    private val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ElicitationReceiptKey>(scope)
    private var retired = false

    internal fun onChatChanges(changes: ChatChanges) {
        if (retired || !changes.resync) return
        for (key in cards.visibleKeys) {
            val settled = reconcileRecorded(key)
            if (!settled && effectiveEntry(key) != FollowupState.Sending) {
                if (key.member) loadMemberConfirmation(key) else refreshStatus(key)
            }
        }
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
        val memberConfirmation =
            if (request.payload.requiresMemberConfirmation) {
                state.memberConfirmations[key] ?: MemberConfirmationState.Unloaded
            } else {
                null
            }
        val payload =
            if (request.payload.requiresMemberConfirmation) {
                when (memberConfirmation) {
                    is MemberConfirmationState.Pending -> memberConfirmation.payload
                    is MemberConfirmationState.Answered -> memberConfirmation.payload
                    else -> null
                }
            } else {
                request.payload
            }
        val approval = payload?.workspaceApproval(switches)
        val readBlocked =
            !entry.isReceipt &&
                (readStatus == ElicitationReadStatus.Loading ||
                    readStatus == ElicitationReadStatus.Unavailable)
        val inline = state.inlineEditor(request)?.withSwitches(switches)
        val inlineDraft =
            if (key.grant != null && !entry.isReceipt) {
                inline?.draft ?: emptyMap()
            } else if (
                entry.isReceipt ||
                    readBlocked ||
                    payload == null ||
                    (payload.schema.inlineChoice == null && approval == null)
            ) {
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
            memberConfirmation = memberConfirmation,
            workspaceApproval = approval,
            readStatus = readStatus,
        )
    }

    private fun effectiveReadStatus(
        request: ElicitationActionRequest,
        current: State,
        entry: FollowupState,
    ): ElicitationReadStatus? =
        when {
            request.payload.requiresMemberConfirmation -> null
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

    private fun pendingMemberConfirmation(
        request: ElicitationActionRequest,
        current: State = state.value,
    ): MemberConfirmationState.Pending? =
        if (!request.payload.requiresMemberConfirmation) null
        else current.memberConfirmations[request.receiptKey] as? MemberConfirmationState.Pending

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

    internal fun currentCard(request: ElicitationActionRequest): ElicitationCardState =
        project(
            request,
            state.value,
            continuation.recorded(request.threadId, request.requestId),
            featureSwitches.value,
        )

    internal fun observe(request: ElicitationActionRequest): Flow<ElicitationCardState> {
        val recorded =
            history
                .map { continuation.recorded(request.threadId, request.requestId, it) }
                .distinctUntilChanged()
        return combine(state, recorded, featureSwitches) { current, receipt, switches ->
                project(request, current, receipt, switches)
            }
            .distinctUntilChanged()
    }

    internal fun activate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (cards.activate(key)) {
            if (reconcileRecorded(key) || effectiveEntry(key) == FollowupState.Sending) return
            if (request.payload.isChatQuestion && request.payload.schema.inlineChoice != null) {
                mutable.update { current ->
                    if (current.inlineEditor(request) != null) return@update current
                    current.copy(
                        inlineChoices = current.inlineChoices + (key to ElicitationEditor(request)),
                    )
                }
            }
            if (key.member) loadMemberConfirmation(key) else refreshStatus(key)
        }
    }

    internal fun deactivate(request: ElicitationActionRequest) {
        if (retired) return
        val key = request.receiptKey
        if (cards.deactivate(key)) {
            if ((state.value.entries[key] ?: FollowupState.Idle).canSend) {
                if (cards.cancel(key) && key.member) clearMemberLoading(key)
            }
            prune(key)
        }
    }

    private fun refreshStatus(key: ElicitationReceiptKey) {
        fun canRead() =
            !retired &&
                cards.isVisible(key) &&
                !reconcileRecorded(key) &&
                effectiveEntry(key) != FollowupState.Sending

        cards.launchCoalesced(
            key = key,
            shouldContinue = ::canRead,
            onFinally = { if (!retired) prune(key) },
        ) {
            try {
                val observed =
                    readWithBoundedRetry(::canRead) {
                        composer.observeInput(key.threadId, key.requestId)
                    }
                currentCoroutineContext().ensureActive()
                if (!canRead()) return@launchCoalesced
                setEntry(
                    key,
                    observed.disposition?.toFollowupState() ?: effectiveEntry(key),
                    readStatus = ElicitationReadStatus.Pending,
                )
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (!canRead()) return@launchCoalesced
                when {
                    error.isWorkspaceSessionFailure() -> onSessionFailure(error)
                    error.targetUnavailable() -> {
                        cards.clearPending(key)
                        setEntry(
                            key,
                            FollowupState.Idle,
                            readStatus = ElicitationReadStatus.Unavailable,
                        )
                    }
                    state.value.readStatuses[key] != ElicitationReadStatus.Unavailable ->
                        setEntry(
                            key,
                            effectiveEntry(key),
                            readStatus = ElicitationReadStatus.LoadFailed,
                        )
                }
            }
        }
    }

    private fun loadMemberConfirmation(key: ElicitationReceiptKey) {
        fun canReadState(current: MemberConfirmationState?) =
            current !is MemberConfirmationState.Answered &&
                current != MemberConfirmationState.Unavailable

        fun canRead() =
            !retired &&
                key.member &&
                cards.isVisible(key) &&
                !reconcileRecorded(key) &&
                effectiveEntry(key) != FollowupState.Sending &&
                canReadState(state.value.memberConfirmations[key])

        fun stopIfInvalid(): Boolean {
            if (canRead()) return false
            if (reconcileRecorded(key)) {
                cards.clearPending(key)
                clearMemberLoading(key)
            }
            return true
        }

        if (!canRead()) return
        val service = memberConfirmations
        if (service == null) {
            markMemberUnavailable(key)
            return
        }
        cards.launchCoalesced(
            key = key,
            shouldContinue = ::canRead,
            onFinally = {
                if (!retired) {
                    clearMemberLoading(key)
                    prune(key)
                }
            },
        ) {
            if (state.value.memberConfirmations[key] !is MemberConfirmationState.Pending) {
                setMemberConfirmation(key, MemberConfirmationState.Loading)
            }
            try {
                val form =
                    readWithBoundedRetry(::canRead) {
                        service.readForm(key.threadId, key.requestId)
                    }
                currentCoroutineContext().ensureActive()
                if (stopIfInvalid()) return@launchCoalesced
                val current =
                    state.value.memberConfirmations[key] as? MemberConfirmationState.Pending
                if (form.payload.grant != key.grant) {
                    markMemberUnavailable(key)
                } else {
                    when (form) {
                        is MemberConfirmationForm.Answered -> {
                            restoreMemberForm(key, form)
                            cards.clearPending(key)
                        }
                        is MemberConfirmationForm.Pending -> {
                            val loaded = form.toMemberConfirmationState()
                            if (current == null) {
                                setMemberConfirmation(key, loaded, entry = FollowupState.Idle)
                            } else if (
                                current.answerStatus == MemberAnswerStatus.Rejected ||
                                    current.copy(answerStatus = MemberAnswerStatus.Ready) != loaded
                            ) {
                                markMemberUnavailable(key)
                            }
                        }
                    }
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (stopIfInvalid()) return@launchCoalesced
                when {
                    error.isWorkspaceSessionFailure() -> {
                        cards.clearPending(key)
                        clearMemberLoading(key)
                        onSessionFailure(error)
                    }
                    error.targetUnavailable() -> markMemberUnavailable(key)
                    state.value.memberConfirmations[key] !is MemberConfirmationState.Pending ->
                        setMemberConfirmation(key, MemberConfirmationState.LoadFailed)
                }
            }
        }
    }

    private fun clearMemberLoading(key: ElicitationReceiptKey) {
        if (state.value.memberConfirmations[key] == MemberConfirmationState.Loading) {
            setMemberConfirmation(key, MemberConfirmationState.Unloaded)
        }
    }

    private fun markMemberUnavailable(key: ElicitationReceiptKey) {
        cards.clearPending(key)
        setMemberConfirmation(
            key,
            MemberConfirmationState.Unavailable,
            entry = FollowupState.Idle,
            closeEditor = true,
        )
    }

    // A saved decision may already have reached Chat from another device, outside loaded history.
    private suspend fun restoreMemberForm(
        key: ElicitationReceiptKey,
        form: MemberConfirmationForm.Answered<McpElicitationPayload>,
    ) {
        val receipt =
            readWithBoundedRetry({ !retired && !reconcileRecorded(key) }) {
                    composer.observeInput(key.threadId, key.requestId)
                }
                .disposition
                ?.toFollowupState()
        currentCoroutineContext().ensureActive()
        if (retired || reconcileRecorded(key)) return
        setMemberConfirmation(
            key,
            form.toMemberConfirmationState(),
            entry = receipt ?: FollowupState.Idle,
            closeEditor = true,
        )
    }

    internal fun notifySavedDecision(
        request: ElicitationActionRequest,
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
    ) {
        if (retired || !request.payload.requiresMemberConfirmation) return
        val key = request.receiptKey
        if (!effectiveEntry(key).canSend) return
        val answered =
            state.value.memberConfirmations[key] as? MemberConfirmationState.Answered ?: return
        cards.cancel(key)
        cards.launchExclusive(
            key = key,
            onStarted = { setEntry(key, FollowupState.Sending, ElicitationPendingAction.Notify) },
            onFinally = { finishSending(key) },
        ) {
            if (reconcileRecorded(key)) return@launchExclusive
            deliverMemberConfirmationCallback(key, answered.callback, labels)
        }
    }

    internal fun open(request: ElicitationActionRequest): Boolean {
        if (
            retired ||
                activeEditor() != null ||
                !effectiveEntry(request.receiptKey).canSend ||
                isReadBlocked(request)
        ) {
            return false
        }
        val payload =
            if (request.payload.requiresMemberConfirmation) {
                pendingMemberConfirmation(request)?.payload ?: return false
            } else {
                request.payload
            }
        val schema = payload.schema
        if (schema.fields.isEmpty() || schema.inlineChoice != null) return false
        mutable.update { it.copy(editor = ElicitationEditor(request, payload)) }
        return true
    }

    internal fun dismiss(request: ElicitationActionRequest): Boolean {
        if (effectiveEntry(request.receiptKey) == FollowupState.Sending) return false
        closeEditor(request)
        return true
    }

    internal fun selectInlineChoice(request: ElicitationActionRequest, value: JsonElement?) {
        if (retired) return
        val key = request.receiptKey
        mutable.update { current ->
            if (!effectiveEntry(key, current).canSend || isReadBlocked(request, current)) {
                return@update current
            }
            val field =
                when {
                    key.grant != null -> "duration"
                    key.member ->
                        pendingMemberConfirmation(request, current)
                            ?.payload
                            ?.schema
                            ?.inlineChoice
                            ?.key
                    else -> request.payload.schema.inlineChoice?.key
                } ?: return@update current
            val editor = current.inlineEditor(request) ?: ElicitationEditor(request)
            current.copy(
                inlineChoices = current.inlineChoices + (key to editor.withValue(field, value)),
            )
        }
    }

    internal fun edit(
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

    internal fun toggleOption(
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

    internal fun chooseApproval(
        request: ElicitationActionRequest,
        option: McpElicitationOption,
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
    ) {
        val key = request.receiptKey
        if (retired || !effectiveEntry(key).canSend || activeEditor(state.value) != null) return
        val pending = pendingMemberConfirmation(request) ?: return
        val approval = pending.payload.workspaceApproval(featureSwitches.value) ?: return
        if (option !in approval.choices) return
        val selection = mapOf("approval_choice" to JsonPrimitive(option.value))
        mutable.update {
            it.copy(
                inlineChoices =
                    it.inlineChoices + (key to ElicitationEditor(request, draft = selection)),
            )
        }
        submitDraft(request, pending.payload.schema, selection, labels)
    }

    internal fun submit(
        request: ElicitationActionRequest,
        currentValues: Map<String, JsonElement> = emptyMap(),
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
        skipAll: Boolean = false,
    ) {
        if (retired) return
        val key = request.receiptKey
        if (!effectiveEntry(key).canSend || isReadBlocked(request)) return
        val payload =
            if (request.payload.requiresMemberConfirmation) {
                pendingMemberConfirmation(request)?.payload ?: return
            } else {
                request.payload
            }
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
                    editor?.request?.resourceKey != request.resourceKey ||
                    (request.payload.requiresMemberConfirmation &&
                        pendingMemberConfirmation(request, current) == null)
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

    internal fun decline(
        request: ElicitationActionRequest,
        labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
    ) {
        respond(request, ElicitationResponse.Decline, ElicitationPendingAction.Decline, labels)
    }

    internal fun cancelRequest(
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
                key in state.value.readStatuses ||
                key in state.value.inlineChoices ||
                key in state.value.pendingActions ||
                key in state.value.memberConfirmations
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
                memberConfirmations =
                    if (evicted != null) current.memberConfirmations - evicted
                    else current.memberConfirmations,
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

    private fun setMemberConfirmation(
        key: ElicitationReceiptKey,
        member: MemberConfirmationState,
        entry: FollowupState? = null,
        closeEditor: Boolean = false,
    ) {
        var removedEditor: ElicitationEditor? = null
        mutable.update { current ->
            val resolvedEntry =
                if (entry == null) {
                    null
                } else {
                    effectiveEntry(key, current).takeIf(FollowupState::isReceipt) ?: entry
                }
            val dropEditor =
                (closeEditor || resolvedEntry?.isReceipt == true) &&
                    current.editor?.request?.receiptKey == key
            removedEditor = if (dropEditor) current.editor else null
            val nextMembers =
                if (member == MemberConfirmationState.Unloaded) {
                    current.memberConfirmations - key
                } else {
                    current.memberConfirmations + (key to member)
                }
            current.copy(
                entries =
                    if (resolvedEntry != null) current.entries + (key to resolvedEntry)
                    else current.entries,
                inlineChoices =
                    if (
                        resolvedEntry?.isReceipt == true ||
                            member == MemberConfirmationState.Unavailable
                    )
                        current.inlineChoices - key
                    else current.inlineChoices,
                pendingActions =
                    if (resolvedEntry != null && resolvedEntry != FollowupState.Sending) {
                        current.pendingActions - key
                    } else {
                        current.pendingActions
                    },
                memberConfirmations = nextMembers,
                editor = if (dropEditor) null else current.editor,
            )
        }
        removedEditor?.clearTextInputs()
    }

    private fun respond(
        request: ElicitationActionRequest,
        response: ElicitationResponse,
        pendingAction: ElicitationPendingAction,
        labels: ChatQuestionAnswerLabels,
    ) {
        val key = request.receiptKey
        if (retired || !effectiveEntry(key).canSend || isReadBlocked(request)) return
        if (request.payload.requiresMemberConfirmation) {
            if (pendingMemberConfirmation(request) == null) return
            respondMemberConfirmation(request, response, pendingAction, labels)
            return
        }
        // A pending status read must not block or race with an explicit submission write.
        cards.cancel(key)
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

    private fun respondMemberConfirmation(
        request: ElicitationActionRequest,
        response: ElicitationResponse,
        pendingAction: ElicitationPendingAction,
        labels: ChatQuestionAnswerLabels,
    ) {
        val key = request.receiptKey
        val service = memberConfirmations ?: return
        // A pending form refresh must not block or race with an explicit confirmation write.
        cards.cancel(key)
        cards.launchExclusive(
            key = key,
            onStarted = { setEntry(key, FollowupState.Sending, pendingAction) },
            onFinally = { finishSending(key) },
        ) {
            if (reconcileRecorded(key)) return@launchExclusive
            var pending = pendingMemberConfirmation(request) ?: return@launchExclusive
            if (pending.answerStatus != MemberAnswerStatus.Ready) {
                pending =
                    reconcileMemberConfirmation(key, service, pending) ?: return@launchExclusive
            }
            if (
                pending.source == MemberConfirmationSource.Okou &&
                    response is ElicitationResponse.Accept
            ) {
                try {
                    service.reverify()
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    if (!error.isWorkspaceSessionFailure() && error.isAccessDeniedFailure()) {
                        setMemberConfirmation(
                            key,
                            MemberConfirmationState.Unavailable,
                            entry = FollowupState.Idle,
                            closeEditor = true,
                        )
                    } else {
                        handleMemberWriteFailure(key, error, closeEditor = false)
                    }
                    return@launchExclusive
                }
                if (reconcileRecorded(key)) return@launchExclusive
            }
            setMemberConfirmation(key, pending.copy(answerStatus = MemberAnswerStatus.Unconfirmed))
            val callback =
                try {
                    service.answerForm(
                        key.threadId,
                        key.requestId,
                        pending.token,
                        response,
                        key.grant,
                    )
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    when {
                        !error.isWorkspaceSessionFailure() && error.isAccessDeniedFailure() ->
                            setMemberConfirmation(
                                key,
                                MemberConfirmationState.Unavailable,
                                entry = FollowupState.Idle,
                                closeEditor = true,
                            )
                        error is ApiFailure.Http &&
                            (error.status == 404 || error.status == 409) -> {
                            // Preserve the rejection even if reading the winning decision fails.
                            val rejected = pending.copy(answerStatus = MemberAnswerStatus.Rejected)
                            setMemberConfirmation(key, rejected)
                            reconcileMemberConfirmation(key, service, rejected)
                        }
                        else -> handleMemberWriteFailure(key, error, closeEditor = false)
                    }
                    return@launchExclusive
                }
            setMemberConfirmation(key, MemberConfirmationState.Answered(pending.payload, callback))
            deliverMemberConfirmationCallback(key, callback, labels)
        }
    }

    private suspend fun reconcileMemberConfirmation(
        key: ElicitationReceiptKey,
        service: MemberConfirmationService,
        previous: MemberConfirmationState.Pending,
    ): MemberConfirmationState.Pending? {
        if (reconcileRecorded(key)) return null
        return try {
            val form = service.readForm(key.threadId, key.requestId)
            if (form.payload.grant != key.grant) {
                setMemberConfirmation(key, MemberConfirmationState.Unavailable, closeEditor = true)
                return null
            }
            when (form) {
                is MemberConfirmationForm.Pending -> {
                    // Only an ambiguous write may be retried, and only against the same decision.
                    val refreshed = previous.copy(answerStatus = MemberAnswerStatus.Ready)
                    if (
                        previous.answerStatus != MemberAnswerStatus.Unconfirmed ||
                            refreshed != form.toMemberConfirmationState()
                    ) {
                        setMemberConfirmation(
                            key,
                            MemberConfirmationState.Unavailable,
                            closeEditor = true,
                        )
                        return null
                    }
                    setMemberConfirmation(key, refreshed)
                    if (reconcileRecorded(key)) null else refreshed
                }
                is MemberConfirmationForm.Answered -> {
                    restoreMemberForm(key, form)
                    null
                }
            }
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (error.targetUnavailable()) {
                setMemberConfirmation(
                    key,
                    MemberConfirmationState.Unavailable,
                    entry = FollowupState.Idle,
                    closeEditor = true,
                )
            } else {
                handleMemberWriteFailure(key, error, closeEditor = false)
            }
            null
        }
    }

    private suspend fun deliverMemberConfirmationCallback(
        key: ElicitationReceiptKey,
        callback: MemberConfirmationCallback,
        labels: ChatQuestionAnswerLabels,
    ) {
        try {
            val decision = if (callback.refused) labels.declined else labels.approved
            val delivery =
                continuation.sendDocument(
                    key.threadId,
                    key.requestId,
                    callback.message,
                    questionAnswerDocument(callback.message, decision),
                )
            setEntry(key, delivery.toFollowupState())
            if (delivery == FollowupDelivery.Sent) onAccepted(key.threadId)
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            handleMemberWriteFailure(key, error, closeEditor = true)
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

    private fun handleMemberWriteFailure(
        key: ElicitationReceiptKey,
        error: ApiFailure,
        closeEditor: Boolean,
    ) {
        if (!reconcileRecorded(key)) {
            val next =
                if (error.isWorkspaceSessionFailure()) FollowupState.Idle else FollowupState.Failed
            setEntry(key, next, closeEditor = closeEditor)
        }
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }

    internal fun clear() {
        retired = true
        val previous = mutable.getAndUpdate { State() }
        previous.editor?.clearTextInputs()
        previous.inlineChoices.values.forEach(ElicitationEditor::clearTextInputs)
        cards.clear()
    }
}

private fun MemberConfirmationForm<McpElicitationPayload>.toMemberConfirmationState():
    MemberConfirmationState =
    when (this) {
        is MemberConfirmationForm.Pending -> MemberConfirmationState.Pending(payload, token, source)
        is MemberConfirmationForm.Answered -> MemberConfirmationState.Answered(payload, callback)
    }
