package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.targetUnavailable
import ai.okou.android.chat.BrowserUserActionState as ActionState
import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

enum class BrowserActionOperation {
    Reading,
    Preflight,
    PickingFiles,
    Uploading,
    Applying,
    Cancelling,
    FollowingUp,
}

enum class BrowserActionProblem {
    ReadFailed,
    WriteFailed,
    Expired,
    Unavailable,
}

enum class BrowserEditorProblem {
    CheckFailed,
    InvalidValue,
    FileFailed,
}

private enum class BrowserActionWrite(val settled: ActionState) {
    Apply(ActionState.SUCCEEDED),
    Cancel(ActionState.CANCELLED),
}

data class BrowserActionEditor(
    val form: BrowserInputForm? = null,
    val problem: BrowserEditorProblem? = null,
    val textInputs: Map<String, BrowserTextEditor> = form?.buildTextEditors().orEmpty(),
    val invalidFields: Set<String> = emptySet(),
    val validationAttempt: Int = 0,
) {
    fun clearTextInputs() {
        textInputs.values.forEach(BrowserTextEditor::clear)
    }

    override fun toString() = "BrowserActionEditor"
}

private data class Callback(val clientEventId: String, val sortEventId: String)

private fun BrowserUserAction.callback(): Callback? =
    when (state) {
        ActionState.SUCCEEDED ->
            callbackIds.success.let {
                Callback(it.clientEventId, it.chatThreadSortEventId)
            }
        ActionState.CANCELLED ->
            callbackIds.cancellation.let {
                Callback(it.clientEventId, it.chatThreadSortEventId)
            }
        else -> null
    }

data class BrowserActionEntry(
    val request: BrowserUserActionRequest,
    val action: BrowserUserAction? = null,
    val editor: BrowserActionEditor? = null,
    val operation: BrowserActionOperation? = null,
    val problem: BrowserActionProblem? = null,
    val followup: FollowupState = FollowupState.Idle,
) {
    val followupEventId: String?
        get() = action?.callback()?.clientEventId

    val pending: Boolean
        get() = action?.state == ActionState.PENDING

    val terminalProblem: Boolean
        get() =
            problem == BrowserActionProblem.Expired || problem == BrowserActionProblem.Unavailable

    val isSettled: Boolean
        get() =
            terminalProblem ||
                action?.state == ActionState.STALE ||
                action?.state == ActionState.UNCERTAIN ||
                ((action?.state == ActionState.SUCCEEDED ||
                    action?.state == ActionState.CANCELLED) && followup.isReceipt)

    val canStart: Boolean
        get() = pending && operation == null && !terminalProblem && editor == null

    val showsCheck: Boolean
        get() = action?.state == ActionState.APPLYING

    val canContinue: Boolean
        get() =
            !terminalProblem &&
                followup.canSend &&
                (action?.state == ActionState.SUCCEEDED || action?.state == ActionState.CANCELLED)

    override fun toString() = "BrowserActionEntry"
}

/** One workspace owner serializes commands for each request and only retains volatile edits. */
class BrowserUserActionModel(
    private val service: BrowserUserActionService,
    private val continuation: ConversationActionContinuation,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
) {
    private val entries = MutableStateFlow<Map<String, BrowserActionEntry>>(emptyMap())
    private val jobs = ConversationCardTracker<BrowserUserActionRequest>(scope)
    private val resumed = VisibleConversationCards<BrowserUserActionRequest>()
    private val pausedReceipts = ConversationCardTracker<BrowserUserActionRequest>(scope)
    private val reads = mutableMapOf<BrowserUserActionRequest, CoalescedRead<BrowserUserAction>>()
    private val returnedFiles = mutableMapOf<String, Pair<String, List<Uri>>>()
    private var retired = false

    fun onChatChanges(changes: ChatChanges) {
        if (retired || (!changes.resync && changes.browserUserActionThreads.isEmpty())) return
        for (request in resumed.keys) {
            if (changes.resync || request.threadId in changes.browserUserActionThreads) {
                refresh(request)
            }
        }
    }

    fun currentEntry(request: BrowserUserActionRequest): BrowserActionEntry? =
        reconcile(rawEntry(entries.value, request))

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observe(request: BrowserUserActionRequest): Flow<BrowserActionEntry?> {
        val base = entries.map { rawEntry(it, request) }.distinctUntilChanged()
        val observedEventId =
            base
                .map { entry -> entry?.takeUnless { it.terminalProblem }?.followupEventId }
                .distinctUntilChanged()
        return observedEventId
            .flatMapLatest { eventId ->
                val receipts = eventId?.let { continuation.observeRecorded(request.threadId, it) }
                if (receipts != null) {
                    combine(base, receipts) { entry, recorded ->
                        if (
                            entry != null &&
                                !entry.terminalProblem &&
                                entry.followupEventId == eventId
                        ) {
                            reconcile(entry, recorded)
                        } else {
                            reconcile(entry)
                        }
                    }
                } else {
                    base.map(::reconcile)
                }
            }
            .distinctUntilChanged()
    }

    private fun rawEntry(
        current: Map<String, BrowserActionEntry>,
        request: BrowserUserActionRequest,
    ): BrowserActionEntry? =
        current[request.token]?.let {
            if (it.request == request) it
            else BrowserActionEntry(request, problem = BrowserActionProblem.Unavailable)
        }

    private fun reconcile(entry: BrowserActionEntry?): BrowserActionEntry? {
        if (entry == null || entry.terminalProblem) return entry
        val eventId = entry.followupEventId ?: return entry
        return reconcile(entry, continuation.recorded(entry.request.threadId, eventId))
    }

    private fun reconcile(
        entry: BrowserActionEntry,
        recorded: FollowupDelivery?,
    ): BrowserActionEntry {
        val next = entry.followup.reconcile(recorded)
        if (next == entry.followup) return entry
        return entry.copy(
            followup = next,
            problem = entry.problem?.takeUnless { it == BrowserActionProblem.ReadFailed },
        )
    }

    internal fun mount(request: BrowserUserActionRequest) {
        jobs.activate(request)
    }

    internal fun unmount(request: BrowserUserActionRequest) {
        if (!jobs.deactivate(request)) return
        reads[request]?.cancel()
        prune(request)
    }

    fun activate(request: BrowserUserActionRequest) {
        if (!resumed.enter(request)) return
        pausedReceipts.cancel(request)
        if (request in reads && currentEntry(request)?.isSettled == true) {
            reads[request]?.cancel()
            return
        }
        refresh(request)
    }

    fun deactivate(request: BrowserUserActionRequest) {
        resumed.leave(request)
        if (request in resumed) return
        val read = reads[request] ?: return
        read.pause()
        if (!read.running) return

        // A parked retry cannot reach the dispatch-time receipt check until the card returns.
        val eventId = current(request)?.followupEventId ?: return
        val receipts = continuation.observeRecorded(request.threadId, eventId) ?: return
        pausedReceipts.launchExclusive(request) {
            receipts.first { it != null }
            read.cancel()
        }
    }

    fun check(request: BrowserUserActionRequest) {
        refresh(request)
    }

    fun open(request: BrowserUserActionRequest): Boolean {
        if (current(request)?.canStart != true || reads[request]?.running == true) return false
        update(request) { it.copy(editor = BrowserActionEditor(), problem = null) }
        preflight(request)
        return true
    }

    fun dismiss(request: BrowserUserActionRequest): Boolean {
        val operation = current(request)?.operation
        if (
            operation == BrowserActionOperation.Uploading ||
                operation == BrowserActionOperation.Applying
        ) {
            return false
        }
        closeEditor(request)
        return true
    }

    fun closeEditor(request: BrowserUserActionRequest) {
        returnedFiles.remove(request.token)
        val cancelled = cancelEditorJob(request)
        update(request) {
            it.copy(editor = null, operation = if (cancelled) null else it.operation)
        }
        prune(request)
        if (cancelled) drainInvalidation(request)
    }

    fun preflight(request: BrowserUserActionRequest) {
        if (current(request)?.editor == null) return
        run(request, BrowserActionOperation.Preflight) {
            updateEditor(request) { it.copy(problem = null, invalidFields = emptySet()) }
            try {
                val checked = service.preflight(request)
                currentCoroutineContext().ensureActive()
                if (checked.state == ActionState.PENDING) {
                    update(request) { it.copy(action = checked, problem = null) }
                    updateEditor(request) { editor ->
                        val previousForm = editor.form?.withTextEdits(editor.textInputs)
                        val nextForm = previousForm?.reconcile(checked) ?: BrowserInputForm(checked)
                        val fieldsChanged = previousForm?.action?.fields != nextForm.action.fields
                        editor.copy(
                            form = nextForm,
                            textInputs =
                                nextForm.reconcileTextEditors(previousForm, editor.textInputs),
                            invalidFields = emptySet(),
                            validationAttempt = if (fieldsChanged) 0 else editor.validationAttempt,
                        )
                    }
                } else {
                    publishAction(request, checked)
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (surfaceAccessFailure(request, error)) return@run
                updateEditor(request) { it.copy(problem = BrowserEditorProblem.CheckFailed) }
                if (error is ApiFailure.Http && error.status == 409) jobs.requestPending(request)
            } catch (_: BrowserActionMismatch) {
                currentCoroutineContext().ensureActive()
                unavailable(request)
            }
        }
    }

    fun edit(request: BrowserUserActionRequest, key: String, value: BrowserFieldEdit) {
        val entry = current(request) ?: return
        val editor = entry.editor ?: return
        val form = editor.form ?: return
        if (entry.operation != null && entry.operation != BrowserActionOperation.Reading) return
        if (form.action.fields.none { it.key == key }) return
        if (returnedFiles[request.token]?.first == key) returnedFiles.remove(request.token)
        if (value is BrowserFieldEdit.Text) editor.textInputs[key]?.sync(value.value)
        updateEditor(request) {
            val currentForm = it.form ?: return@updateEditor it
            it.copy(
                form = currentForm.copy(edits = currentForm.edits + (key to value)),
                problem =
                    it.problem.takeUnless { problem -> problem == BrowserEditorProblem.FileFailed },
            )
        }
    }

    fun pickerUnavailable(request: BrowserUserActionRequest) {
        updateEditor(request) { it.copy(problem = BrowserEditorProblem.FileFailed) }
    }

    fun pickFiles(request: BrowserUserActionRequest, key: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val entry = current(request) ?: return
        val field =
            entry.editor?.form?.action?.fields?.singleOrNull {
                it.key == key && it.fieldKind == BrowserUserActionFieldKind.FILE
            } ?: return
        if (reads[request]?.running == true) {
            // The picker can return before resume while a scheduled retry still owns the read.
            returnedFiles[request.token] = key to uris
            return
        }
        run(request, BrowserActionOperation.PickingFiles) {
            try {
                val files = service.inspectFiles(uris, field.control.multiple == true)
                currentCoroutineContext().ensureActive()
                updateEditor(request) { editor ->
                    editor.copy(
                        form =
                            editor.form?.let {
                                it.copy(
                                    edits =
                                        it.edits +
                                            (key to
                                                BrowserFieldEdit.File(
                                                    BrowserUserActionFileOperation.REPLACE,
                                                    files,
                                                )),
                                )
                            },
                        problem =
                            editor.problem.takeUnless { it == BrowserEditorProblem.FileFailed },
                    )
                }
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                pickerUnavailable(request)
            }
        }
    }

    fun submit(request: BrowserUserActionRequest) {
        val entry = current(request) ?: return
        val editor = entry.editor ?: return
        val form = editor.form ?: return
        if (
            !entry.pending ||
                entry.operation != null ||
                reads[request]?.running == true ||
                entry.terminalProblem ||
                editor.problem == BrowserEditorProblem.InvalidValue ||
                editor.problem == BrowserEditorProblem.CheckFailed
        ) {
            return
        }
        val effectiveForm = form.withTextEdits(editor.textInputs)
        val submission = effectiveForm.submission()
        if (submission.invalid.isNotEmpty()) {
            updateEditor(request) {
                it.copy(
                    form = effectiveForm,
                    invalidFields = submission.invalid,
                    validationAttempt = it.validationAttempt + 1,
                )
            }
            return
        }
        if (effectiveForm != form || editor.invalidFields.isNotEmpty()) {
            updateEditor(request) { it.copy(form = effectiveForm, invalidFields = emptySet()) }
        }
        val replacement =
            effectiveForm.edits.entries.singleOrNull {
                val edit = it.value as? BrowserFieldEdit.File
                edit?.operation == BrowserUserActionFileOperation.REPLACE
            }
        val phase =
            if (replacement == null) BrowserActionOperation.Applying
            else BrowserActionOperation.Uploading
        run(request, phase) {
            update(request) { it.copy(problem = null, editor = it.editor?.copy(problem = null)) }
            if (replacement != null) {
                val selection = replacement.value as BrowserFieldEdit.File
                try {
                    service.uploadFiles(request, replacement.key, selection.files)
                } catch (error: ApiFailure) {
                    if (!surfaceAccessFailure(request, error)) {
                        pickerUnavailable(request)
                        if (error is ApiFailure.Http && error.status == 409) {
                            jobs.requestPending(request)
                        }
                    }
                    return@run
                } catch (_: IOException) {
                    currentCoroutineContext().ensureActive()
                    pickerUnavailable(request)
                    return@run
                }
            }
            write(request, BrowserActionWrite.Apply) { service.apply(request, submission.body) }
        }
    }

    fun cancel(request: BrowserUserActionRequest) {
        val entry = current(request) ?: return
        if (retired || !entry.pending || entry.terminalProblem || reads[request]?.running == true) {
            return
        }
        if (entry.operation != null && !entry.operation.isEditorJob()) return
        returnedFiles.remove(request.token)
        jobs.cancel(request)
        run(request, BrowserActionOperation.Cancelling, clearEditor = true) {
            write(request, BrowserActionWrite.Cancel) { service.cancel(request) }
        }
    }

    fun continueRequest(request: BrowserUserActionRequest) {
        val entry = currentEntry(request) ?: return
        val action = entry.action ?: return
        if (!entry.canContinue) return
        run(request, BrowserActionOperation.FollowingUp) { deliver(request, action) }
    }

    private fun current(request: BrowserUserActionRequest): BrowserActionEntry? =
        entries.value[request.token]?.takeIf { it.request == request }

    private fun update(
        request: BrowserUserActionRequest,
        change: (BrowserActionEntry) -> BrowserActionEntry,
    ) {
        var previousEditor: BrowserActionEditor? = null
        var nextEditor: BrowserActionEditor? = null
        entries.update { current ->
            val previous =
                current[request.token]?.takeIf { it.request == request }
                    ?: run {
                        previousEditor = null
                        nextEditor = null
                        return@update current
                    }
            val next = change(previous)
            previousEditor = previous.editor
            nextEditor = next.editor
            if (next == previous) current else current + (request.token to next)
        }
        clearDroppedTextInputs(previousEditor, nextEditor)
    }

    private fun clearDroppedTextInputs(
        previous: BrowserActionEditor?,
        next: BrowserActionEditor?,
    ) {
        if (previous == null || previous === next) return
        val retained = next?.textInputs?.values?.toSet().orEmpty()
        for (editor in previous.textInputs.values) {
            if (editor !in retained) editor.clear()
        }
    }

    private fun updateEditor(
        request: BrowserUserActionRequest,
        change: (BrowserActionEditor) -> BrowserActionEditor,
    ) = update(request) { entry -> entry.copy(editor = entry.editor?.let(change)) }

    private fun BrowserActionEntry.inUse() =
        jobs.isVisible(request) || jobs.hasJob(request) || editor != null

    private fun prune(request: BrowserUserActionRequest) {
        val entry = current(request) ?: return
        if (entry.inUse()) return
        val evicted =
            jobs.keyToEvict(request, retain = entry.action != null || entry.terminalProblem)
                ?: return
        entries.update { it - evicted.token }
    }

    private fun BrowserActionOperation?.isEditorJob(): Boolean =
        this == BrowserActionOperation.Preflight || this == BrowserActionOperation.PickingFiles

    private fun cancelEditorJob(request: BrowserUserActionRequest): Boolean {
        if (!current(request)?.operation.isEditorJob()) return false
        jobs.cancel(request, clearPending = false)
        return true
    }

    private fun drainInvalidation(request: BrowserUserActionRequest) {
        if (jobs.takePending(request) && request in resumed) refresh(request)
    }

    private fun run(
        request: BrowserUserActionRequest,
        operation: BrowserActionOperation,
        clearEditor: Boolean = false,
        action: suspend CoroutineScope.() -> Unit,
    ) {
        if (retired || current(request) == null || reads[request]?.running == true) return
        jobs.launchExclusive(
            key = request,
            onStarted = {
                update(request) {
                    it.copy(editor = if (clearEditor) null else it.editor, operation = operation)
                }
            },
            onFinally = {
                if (!retired) {
                    update(request) { it.copy(operation = null) }
                    prune(request)
                    drainInvalidation(request)
                }
            },
            work = action,
        )
    }

    private fun refresh(request: BrowserUserActionRequest) {
        if (retired || !scope.isActive || request !in resumed) return
        val current = entries.value[request.token]
        if (current?.request != request) {
            if (current != null) {
                // A cached prompt must not pin the token once the last presentation closes.
                if (current.inUse() || current.followup != FollowupState.Idle) return
                jobs.clearPending(current.request)
                jobs.keyToEvict(current.request, retain = false)
            }
            entries.update { it + (request.token to BrowserActionEntry(request)) }
        } else if (reconcile(current)?.isSettled == true) {
            return
        }
        if (jobs.hasJob(request)) {
            jobs.requestPending(request)
            return
        }
        val read = reads.getOrPut(request) { createRead(request) }
        if (current(request)?.operation != BrowserActionOperation.Reading) {
            update(request) {
                it.copy(
                    operation = BrowserActionOperation.Reading,
                    problem =
                        it.problem.takeUnless { problem ->
                            problem == BrowserActionProblem.ReadFailed
                        },
                )
            }
        }
        read.refresh()
    }

    private fun createRead(request: BrowserUserActionRequest) =
        CoalescedRead(
            scope = scope,
            canRead = {
                !retired && request in resumed && current(request)?.isSettled == false
            },
            read = {
                // History can settle during backoff. In-flight responses still report session loss.
                if (currentEntry(request)?.isSettled == false) service.read(request) else null
            },
            onSuccess = { publishAction(request, it) },
            onFailure = { error, _ ->
                when (error) {
                    is BrowserActionMismatch -> unavailable(request)
                    is ApiFailure ->
                        if (
                            !surfaceAccessFailure(request, error) &&
                                currentEntry(request)?.isSettled != true
                        ) {
                            update(request) { it.copy(problem = BrowserActionProblem.ReadFailed) }
                        }
                    else -> throw error
                }
            },
            isAccessDenied = Exception::isBrowserActionUnavailable,
            onFinish = {
                pausedReceipts.cancel(request)
                if (!retired) {
                    reads.remove(request)
                    update(request) { it.copy(operation = null) }
                    if (request in resumed) {
                        returnedFiles.remove(request.token)?.let { (key, uris) ->
                            pickFiles(request, key, uris)
                        }
                    }
                }
            },
        )

    private fun publishAction(request: BrowserUserActionRequest, action: BrowserUserAction) {
        val callback = action.callback()
        val recorded =
            callback?.let { continuation.recorded(request.threadId, it.clientEventId) }
                ?: if (callback != null && action.callbackDelivered == true) FollowupDelivery.Sent
                else null
        update(request) {
            it.copy(
                action = action,
                problem = null,
                editor = it.editor.takeIf { action.state == ActionState.PENDING },
                followup =
                    if (callback == null) FollowupState.Idle else it.followup.reconcile(recorded),
            )
        }
    }

    private suspend fun write(
        request: BrowserUserActionRequest,
        kind: BrowserActionWrite,
        send: suspend () -> BrowserUserAction,
    ) {
        update(request) {
            it.copy(
                problem = null,
                operation =
                    if (kind == BrowserActionWrite.Apply) BrowserActionOperation.Applying
                    else BrowserActionOperation.Cancelling,
            )
        }
        val action =
            try {
                send()
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (
                    kind == BrowserActionWrite.Apply &&
                        error is ApiFailure.Http &&
                        error.status == 409 &&
                        error.code == "BROWSER_USER_ACTION_INVALID_VALUE"
                ) {
                    update(request) {
                        it.copy(
                            editor = it.editor?.copy(problem = BrowserEditorProblem.InvalidValue),
                        )
                    }
                    return
                }
                if (surfaceAccessFailure(request, error)) return
                val conflict = error is ApiFailure.Http && error.status == 409
                update(request) {
                    it.copy(
                        editor =
                            if (kind == BrowserActionWrite.Apply && !conflict) it.editor else null,
                        problem = BrowserActionProblem.WriteFailed,
                    )
                }
                if (conflict) jobs.requestPending(request)
                return
            } catch (_: BrowserActionMismatch) {
                unavailable(request)
                return
            }
        update(request) { it.copy(editor = null) }
        publishAction(request, action)
        if (action.state == kind.settled) deliver(request, action)
    }

    private suspend fun deliver(request: BrowserUserActionRequest, action: BrowserUserAction) {
        val callback = action.callback() ?: return
        val current = current(request) ?: return
        if (!current.followup.canSend) return
        update(request) {
            it.copy(
                operation = BrowserActionOperation.FollowingUp,
                problem = null,
                followup = FollowupState.Sending,
            )
        }
        try {
            val delivery =
                continuation.send(
                    threadId = request.threadId,
                    actionId = callback.clientEventId,
                    prompt =
                        if (action.state == ActionState.SUCCEEDED) request.callbackPrompt
                        else "The user cancelled the browser input request.",
                    sortEventId = callback.sortEventId,
                )
            currentCoroutineContext().ensureActive()
            val settled = delivery.toFollowupState()
            update(request) { it.copy(followup = settled) }
            if (settled == FollowupState.Sent) onAccepted(request.threadId)
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (surfaceSessionFailure(request, error)) return
            val settled =
                continuation.recorded(request.threadId, callback.clientEventId)?.toFollowupState()
                    ?: FollowupState.Failed
            update(request) { it.copy(followup = settled) }
        }
    }

    private fun surfaceSessionFailure(
        request: BrowserUserActionRequest,
        error: ApiFailure,
    ): Boolean {
        if (!error.isWorkspaceSessionFailure()) return false
        unavailable(request)
        onSessionFailure(error)
        return true
    }

    private fun surfaceAccessFailure(
        request: BrowserUserActionRequest,
        error: ApiFailure,
    ): Boolean {
        if (surfaceSessionFailure(request, error)) return true
        if (!error.isBrowserActionUnavailable()) return false
        unavailable(request, expired = error is ApiFailure.Http && error.status == 410)
        return true
    }

    private fun unavailable(request: BrowserUserActionRequest, expired: Boolean = false) {
        jobs.clearPending(request)
        returnedFiles.remove(request.token)
        update(request) {
            BrowserActionEntry(
                request,
                problem =
                    if (expired) BrowserActionProblem.Expired else BrowserActionProblem.Unavailable,
            )
        }
    }

    fun clear() {
        retired = true
        reads.values.forEach { it.cancel() }
        reads.clear()
        jobs.clear()
        val previous = entries.getAndUpdate { emptyMap() }
        previous.values.forEach { it.editor?.clearTextInputs() }
        returnedFiles.clear()
    }
}

private fun Exception.isBrowserActionUnavailable(): Boolean =
    this is BrowserActionMismatch ||
        this is ApiFailure.Http &&
            (targetUnavailable() || code == "BROWSER_USER_ACTION_UNAVAILABLE")
