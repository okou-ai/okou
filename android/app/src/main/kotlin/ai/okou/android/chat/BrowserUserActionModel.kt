package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant7Operation
import ai.okou.android.api.generated.BrowserUserActionResponse
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind
import ai.okou.android.api.generated.BrowserUserActionResponseState as ActionState
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal enum class BrowserActionOperation {
    Reading,
    Preflight,
    PickingFiles,
    Uploading,
    Applying,
    Cancelling,
    FollowingUp,
}

internal enum class BrowserActionProblem {
    ReadFailed,
    WriteFailed,
    Expired,
    Unavailable,
}

internal enum class BrowserEditorProblem {
    CheckFailed,
    InvalidValue,
    FileFailed,
}

internal enum class BrowserActionWrite(val settled: ActionState) {
    Apply(ActionState.SUCCEEDED),
    Cancel(ActionState.CANCELLED),
}

internal data class BrowserActionRecovery(
    val write: BrowserActionWrite? = null,
    val followupUnconfirmed: Boolean = false,
)

internal data class BrowserActionEditor(
    val source: String,
    val form: BrowserInputForm? = null,
    val problem: BrowserEditorProblem? = null,
)

private data class Callback(val clientEventId: String, val sortEventId: String)

private fun BrowserUserActionResponse.callback(): Callback? =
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

internal data class BrowserActionEntry(
    val request: BrowserUserActionRequest,
    val action: BrowserUserActionResponse? = null,
    val editor: BrowserActionEditor? = null,
    val operation: BrowserActionOperation? = null,
    val problem: BrowserActionProblem? = null,
    val pendingWrite: BrowserActionWrite? = null,
    val followup: FollowupState = FollowupState.Ready,
) {
    val followupEventId: String?
        get() = action?.callback()?.clientEventId

    val pending: Boolean
        get() = action?.state == ActionState.PENDING

    internal val terminalProblem: Boolean
        get() =
            problem == BrowserActionProblem.Expired || problem == BrowserActionProblem.Unavailable

    val canStart: Boolean
        get() =
            pending &&
                operation == null &&
                pendingWrite == null &&
                !terminalProblem &&
                editor == null

    val showsCheck: Boolean
        get() =
            pendingWrite != null ||
                followup == FollowupState.Unconfirmed ||
                action?.state == ActionState.APPLYING

    val canContinue: Boolean
        get() =
            !terminalProblem &&
                pendingWrite == null &&
                followup == FollowupState.Ready &&
                (action?.state == ActionState.SUCCEEDED || action?.state == ActionState.CANCELLED)

    override fun toString() = "BrowserActionEntry"
}

/** One workspace owner serializes commands for each request and only retains volatile edits. */
class BrowserUserActionModel
internal constructor(
    private val service: BrowserUserActionService,
    composer: ChatComposerService,
    changes: Flow<ChatChanges>,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    recovered: Map<String, BrowserActionRecovery> = emptyMap(),
    private val history: StateFlow<ConversationUiState>? = null,
) : ViewModel() {
    private val continuation = ChatActionContinuation(composer, history)
    private val mounted = VisibleConversationCards<BrowserUserActionRequest>()
    private val visible = VisibleConversationCards<BrowserUserActionRequest>()
    private val entries = MutableStateFlow<Map<String, BrowserActionEntry>>(emptyMap())
    private val jobs = mutableMapOf<String, Job>()
    private val invalidated = mutableMapOf<String, Boolean>()
    private val returnedFiles = mutableMapOf<String, Pair<String, List<Uri>>>()
    private val recovery = recovered.toMutableMap()
    private var retired = false

    init {
        viewModelScope.launch {
            changes.collect { change ->
                for (request in visible.keys) {
                    if (change.resync || request.threadId in change.browserUserActionThreads)
                        refresh(request)
                }
            }
        }
    }

    internal fun currentEntry(request: BrowserUserActionRequest): BrowserActionEntry? =
        reconcile(
            rawEntry(entries.value, request),
            history?.value?.takeIf { it.thread?.id == request.threadId }?.transcript?.inputReceipts,
        )

    internal fun observe(request: BrowserUserActionRequest): Flow<BrowserActionEntry?> {
        val base = entries.map { rawEntry(it, request) }.distinctUntilChanged()
        val receipts =
            history
                ?.map {
                    it.takeIf { ui -> ui.thread?.id == request.threadId }?.transcript?.inputReceipts
                }
                ?.distinctUntilChanged()
        return receipts?.let { combine(base, it, ::reconcile).distinctUntilChanged() } ?: base
    }

    private fun rawEntry(
        current: Map<String, BrowserActionEntry>,
        request: BrowserUserActionRequest,
    ): BrowserActionEntry? =
        current[request.token]?.let {
            if (it.request == request) it
            else BrowserActionEntry(request, problem = BrowserActionProblem.Unavailable)
        }

    private fun reconcile(
        entry: BrowserActionEntry?,
        receipts: Map<String, FollowupDelivery>?,
    ): BrowserActionEntry? {
        if (entry == null || entry.terminalProblem) return entry
        val eventId = entry.followupEventId ?: return entry
        val recorded = entry.followup.reconcile(receipts?.get(eventId))
        if (recorded == entry.followup) return entry
        return entry.copy(
            followup = recorded,
            problem = entry.problem?.takeUnless { it == BrowserActionProblem.ReadFailed },
        )
    }

    internal fun mount(request: BrowserUserActionRequest) {
        mounted.enter(request)
    }

    internal fun unmount(request: BrowserUserActionRequest, source: String, recreating: Boolean) {
        mounted.leave(request)
        if (!recreating && current(request)?.editor?.source == source) {
            closeEditor(request)
        } else {
            prune(request)
        }
    }

    internal fun resume(request: BrowserUserActionRequest) {
        if (visible.enter(request)) refresh(request)
    }

    internal fun pause(request: BrowserUserActionRequest) {
        visible.leave(request)
        if (
            request !in visible.keys &&
                current(request)?.operation == BrowserActionOperation.Reading
        ) {
            jobs.remove(request.token)?.cancel()
            invalidated.remove(request.token)
            update(request) { it.copy(operation = null) }
            prune(request)
        }
    }

    internal fun check(request: BrowserUserActionRequest) {
        refresh(request, explicit = true)
    }

    internal fun open(request: BrowserUserActionRequest, source: String) {
        if (current(request)?.canStart != true) return
        if (
            entries.value.values.any {
                it.editor != null &&
                    (it.operation == BrowserActionOperation.Uploading ||
                        it.operation == BrowserActionOperation.Applying)
            }
        )
            return
        // A URL can appear twice; only the card which opened the editor presents it.
        for (entry in entries.value.values) {
            if (entry.editor != null) dismiss(entry.request)
        }
        update(request) { it.copy(editor = BrowserActionEditor(source), problem = null) }
        preflight(request)
    }

    internal fun dismiss(request: BrowserUserActionRequest) {
        val operation = current(request)?.operation
        if (
            operation == BrowserActionOperation.Uploading ||
                operation == BrowserActionOperation.Applying
        )
            return
        closeEditor(request)
    }

    internal fun dismissEditorForNavigation() {
        val active = entries.value.values.firstOrNull { it.editor != null } ?: return
        closeEditor(active.request)
    }

    private fun closeEditor(request: BrowserUserActionRequest) {
        returnedFiles.remove(request.token)
        val cancelled = cancelEditorJob(request)
        update(request) {
            it.copy(editor = null, operation = if (cancelled) null else it.operation)
        }
        prune(request)
        if (cancelled) drainInvalidation(request)
    }

    internal fun preflight(request: BrowserUserActionRequest) {
        if (current(request)?.editor == null) return
        run(request, BrowserActionOperation.Preflight) {
            updateEditor(request) { it.copy(problem = null) }
            try {
                val checked = service.preflight(request)
                currentCoroutineContext().ensureActive()
                if (checked.state == ActionState.PENDING) {
                    update(request) { it.copy(action = checked, problem = null) }
                    updateEditor(request) {
                        it.copy(form = it.form?.reconcile(checked) ?: BrowserInputForm(checked))
                    }
                } else {
                    publishAction(request, checked)
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (surfaceAccessFailure(request, error)) return@run
                updateEditor(request) { it.copy(problem = BrowserEditorProblem.CheckFailed) }
                if (error is ApiFailure.Http && error.status == 409) markInvalidated(request.token)
            } catch (_: BrowserActionMismatch) {
                currentCoroutineContext().ensureActive()
                unavailable(request)
            }
        }
    }

    internal fun edit(request: BrowserUserActionRequest, key: String, value: BrowserFieldEdit) {
        val entry = current(request) ?: return
        val form = entry.editor?.form ?: return
        if (entry.operation != null && entry.operation != BrowserActionOperation.Reading) return
        if (form.action.fields.none { it.key == key }) return
        updateEditor(request) {
            it.copy(
                form = form.copy(edits = form.edits + (key to value)),
                problem =
                    it.problem.takeUnless { problem -> problem == BrowserEditorProblem.FileFailed },
            )
        }
    }

    internal fun pickerUnavailable(request: BrowserUserActionRequest) {
        updateEditor(request) { it.copy(problem = BrowserEditorProblem.FileFailed) }
    }

    internal fun pickFiles(request: BrowserUserActionRequest, key: String, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val entry = current(request) ?: return
        val field =
            entry.editor?.form?.action?.fields?.singleOrNull {
                it.key == key && it.fieldKind == BrowserUserActionResponseFieldsItemFieldKind.FILE
            } ?: return
        if (entry.operation == BrowserActionOperation.Reading) {
            // The system picker can return just after the foreground read starts.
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
                                                    BrowserUserActionApplyRequestValuesItemVariant7Operation
                                                        .REPLACE,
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

    internal fun submit(request: BrowserUserActionRequest) {
        val entry = current(request) ?: return
        val editor = entry.editor ?: return
        val form = editor.form ?: return
        if (
            !entry.pending ||
                entry.operation != null ||
                entry.pendingWrite != null ||
                entry.terminalProblem ||
                editor.problem == BrowserEditorProblem.InvalidValue ||
                editor.problem == BrowserEditorProblem.CheckFailed
        )
            return
        val submission = form.submission()
        if (submission.invalid.isNotEmpty()) return
        val replacement =
            form.edits.entries.singleOrNull {
                val edit = it.value as? BrowserFieldEdit.File
                edit?.operation == BrowserUserActionApplyRequestValuesItemVariant7Operation.REPLACE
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
                        if (error is ApiFailure.Http && error.status == 409)
                            markInvalidated(request.token)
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

    internal fun cancel(request: BrowserUserActionRequest) {
        if (current(request)?.canStart != true) return
        run(request, BrowserActionOperation.Cancelling) {
            write(request, BrowserActionWrite.Cancel) { service.cancel(request) }
        }
    }

    internal fun continueRequest(request: BrowserUserActionRequest) {
        val entry = currentEntry(request) ?: return
        val action = entry.action ?: return
        if (!entry.canContinue) return
        run(request, BrowserActionOperation.FollowingUp) { deliver(request, action) }
    }

    internal fun recoverEntries(): Map<String, BrowserActionRecovery> = recovery.toMap()

    private fun current(request: BrowserUserActionRequest): BrowserActionEntry? =
        entries.value[request.token]?.takeIf { it.request == request }

    private fun update(
        request: BrowserUserActionRequest,
        change: (BrowserActionEntry) -> BrowserActionEntry,
    ) {
        val previous = current(request) ?: return
        val next = change(previous)
        if (next != previous) entries.value = entries.value + (request.token to next)
        val state =
            BrowserActionRecovery(next.pendingWrite, next.followup == FollowupState.Unconfirmed)
        if (state.write != null || state.followupUnconfirmed) recovery[request.token] = state
        else recovery.remove(request.token)
    }

    private fun updateEditor(
        request: BrowserUserActionRequest,
        change: (BrowserActionEditor) -> BrowserActionEditor,
    ) = update(request) { entry -> entry.copy(editor = entry.editor?.let(change)) }

    private fun prune(request: BrowserUserActionRequest) {
        if (
            request !in mounted.keys &&
                request.token !in jobs &&
                current(request)?.editor == null &&
                current(request) != null
        ) {
            entries.value = entries.value - request.token
        }
    }

    private fun markInvalidated(token: String, explicit: Boolean = false) {
        invalidated[token] = (invalidated[token] == true) || explicit
    }

    private fun cancelEditorJob(request: BrowserUserActionRequest): Boolean {
        val operation = current(request)?.operation
        if (
            operation != BrowserActionOperation.Preflight &&
                operation != BrowserActionOperation.PickingFiles
        )
            return false
        jobs.remove(request.token)?.cancel()
        return true
    }

    private fun drainInvalidation(request: BrowserUserActionRequest) {
        val explicit = invalidated.remove(request.token) ?: return
        if (request in visible.keys) refresh(request, explicit = explicit)
    }

    private fun run(
        request: BrowserUserActionRequest,
        operation: BrowserActionOperation,
        action: suspend () -> Unit,
    ) {
        if (retired || current(request) == null || request.token in jobs) return
        update(request) { it.copy(operation = operation) }
        lateinit var job: Job
        job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    action()
                } finally {
                    if (jobs[request.token] === job) {
                        jobs.remove(request.token)
                        update(request) { it.copy(operation = null) }
                        returnedFiles.remove(request.token)?.let { (key, uris) ->
                            pickFiles(request, key, uris)
                        }
                        prune(request)
                        drainInvalidation(request)
                    }
                }
            }
        jobs[request.token] = job
        job.start()
    }

    private fun refresh(request: BrowserUserActionRequest, explicit: Boolean = false) {
        if (retired || request !in visible.keys) return
        val current = entries.value[request.token]
        if (current == null) {
            val saved = recovery[request.token]
            entries.value =
                entries.value +
                    (request.token to
                        BrowserActionEntry(
                            request,
                            pendingWrite = saved?.write,
                            followup =
                                if (saved?.followupUnconfirmed == true) FollowupState.Unconfirmed
                                else FollowupState.Ready,
                        ))
        } else if (current.request != request) {
            return
        }
        if (request.token in jobs) {
            markInvalidated(request.token, explicit)
            return
        }
        run(request, BrowserActionOperation.Reading) {
            update(request) {
                if (it.problem == BrowserActionProblem.ReadFailed) it.copy(problem = null) else it
            }
            try {
                val action =
                    readWithBoundedRetry({ request in visible.keys }) { service.read(request) }
                currentCoroutineContext().ensureActive()
                val write = publishAction(request, action, settlePending = explicit)
                val proofNeeded = current(request)?.followup == FollowupState.Unconfirmed
                if (write?.settled == action.state && !proofNeeded) deliver(request, action)
                else if (proofNeeded && action.callbackDelivered != true)
                    checkFollowup(request, action, explicit)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                if (!surfaceAccessFailure(request, error))
                    update(request) { it.copy(problem = BrowserActionProblem.ReadFailed) }
            } catch (_: BrowserActionMismatch) {
                currentCoroutineContext().ensureActive()
                unavailable(request)
            }
        }
    }

    private suspend fun publishAction(
        request: BrowserUserActionRequest,
        action: BrowserUserActionResponse,
        settlePending: Boolean = false,
    ): BrowserActionWrite? {
        val previous = current(request)
        val write = previous?.pendingWrite
        val callback = action.callback()
        // The delivery flag only proves an input exists. A queued input can still change,
        // but rechecking a final receipt would turn it back into an uncertain send.
        val finalReceipt =
            callback != null &&
                previous?.followupEventId == callback.clientEventId &&
                previous.followup.isFinalReceipt
        val checkDelivery = callback != null && action.callbackDelivered == true && !finalReceipt
        update(request) {
            it.copy(
                action = action,
                problem = null,
                editor = it.editor.takeIf { action.state == ActionState.PENDING },
                pendingWrite =
                    it.pendingWrite.takeIf {
                        action.state == ActionState.APPLYING ||
                            action.state == ActionState.PENDING && !settlePending
                    },
                followup =
                    when {
                        callback == null -> FollowupState.Ready
                        checkDelivery -> FollowupState.Unconfirmed
                        else -> it.followup
                    },
            )
        }
        if (checkDelivery) {
            checkFollowup(
                request,
                action,
                explicit = false,
                notify = write != null || previous?.followup == FollowupState.Unconfirmed,
            )
        }
        return write
    }

    private suspend fun write(
        request: BrowserUserActionRequest,
        kind: BrowserActionWrite,
        send: suspend () -> BrowserUserActionResponse,
    ) {
        update(request) {
            it.copy(
                pendingWrite = kind,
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
                            pendingWrite = null,
                            editor = it.editor?.copy(problem = BrowserEditorProblem.InvalidValue),
                        )
                    }
                } else {
                    val conflict = error is ApiFailure.Http && error.status == 409
                    val rejected =
                        conflict ||
                            error.definitivelyRejectedWrite() ||
                            error.canRetryUnexecutedWrite()
                    update(request) {
                        it.copy(
                            editor = null,
                            pendingWrite = it.pendingWrite.takeUnless { rejected },
                            problem = if (rejected) BrowserActionProblem.WriteFailed else null,
                        )
                    }
                    if (!surfaceAccessFailure(request, error) && conflict)
                        markInvalidated(request.token)
                }
                return
            } catch (_: BrowserActionMismatch) {
                unavailable(request)
                return
            }
        // Both responses and loss of their delivery retire the original draft.
        update(request) { it.copy(editor = null) }
        publishAction(request, action)
        if (action.state == kind.settled) deliver(request, action)
    }

    private suspend fun checkFollowup(
        request: BrowserUserActionRequest,
        action: BrowserUserActionResponse,
        explicit: Boolean,
        notify: Boolean = true,
    ) {
        val callback = action.callback() ?: return
        try {
            val receipt = continuation.receipt(request.threadId, callback.clientEventId)
            when {
                receipt != null -> settleFollowup(request, receipt, notify)
                action.callbackDelivered == true ->
                    settleFollowup(request, FollowupDelivery.Sent, notify)
                explicit -> update(request) { it.copy(followup = FollowupState.Ready) }
            }
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
            else update(request) { it.copy(problem = BrowserActionProblem.ReadFailed) }
        }
    }

    private suspend fun deliver(
        request: BrowserUserActionRequest,
        action: BrowserUserActionResponse,
    ) {
        val callback = action.callback() ?: return
        if (current(request)?.followup != FollowupState.Ready) return
        update(request) {
            it.copy(operation = BrowserActionOperation.FollowingUp, problem = null)
        }
        try {
            val result =
                continuation.sendIfAllowed(
                    threadId = request.threadId,
                    actionId = callback.clientEventId,
                    prompt =
                        if (action.state == ActionState.SUCCEEDED) request.callbackPrompt
                        else "The user cancelled the browser input request.",
                    sortEventId = callback.sortEventId,
                    stillAllowed = {
                        // A retry after a confirmed rejection starts with fresh verification.
                        if (current(request)?.followup == FollowupState.Unconfirmed)
                            update(request) { it.copy(followup = FollowupState.Ready) }
                        val allowed = verifyCallback(request, action, callback)
                        if (allowed)
                            update(request) { it.copy(followup = FollowupState.Unconfirmed) }
                        allowed
                    },
                )
            currentCoroutineContext().ensureActive()
            // The prerequisite read can itself observe a receipt, or change the callback.
            val checked = current(request) ?: return
            if (checked.followupEventId != callback.clientEventId) return
            if (result == FollowupDelivery.PrerequisiteLost) {
                if (checked.followup == FollowupState.Sent) onAccepted(request.threadId)
            } else settleFollowup(request, result, notify = true)
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
            else if (current(request)?.followup == FollowupState.Ready)
                update(request) { it.copy(problem = BrowserActionProblem.ReadFailed) }
        }
    }

    private suspend fun verifyCallback(
        request: BrowserUserActionRequest,
        action: BrowserUserActionResponse,
        original: Callback,
    ): Boolean =
        try {
            val checked = service.read(request)
            currentCoroutineContext().ensureActive()
            publishAction(request, checked)
            checked.state == action.state &&
                checked.callback() == original &&
                checked.callbackDelivered != true
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (!surfaceAccessFailure(request, error))
                update(request) { it.copy(problem = BrowserActionProblem.ReadFailed) }
            false
        } catch (_: BrowserActionMismatch) {
            currentCoroutineContext().ensureActive()
            unavailable(request)
            false
        }

    private fun settleFollowup(
        request: BrowserUserActionRequest,
        result: FollowupDelivery,
        notify: Boolean,
    ) {
        if (result == FollowupDelivery.PrerequisiteLost) return
        val previous = current(request)?.followup ?: return
        val settled =
            previous.reconcileFollowup(
                result.toFollowupState(),
                FollowupState.Rejected,
                FollowupState.Revoked,
            )
        update(request) { it.copy(followup = settled) }
        if (notify && settled == FollowupState.Sent) onAccepted(request.threadId)
    }

    private fun surfaceAccessFailure(
        request: BrowserUserActionRequest,
        error: ApiFailure,
    ): Boolean {
        if (error.isWorkspaceSessionFailure()) {
            onSessionFailure(error)
            return true
        }
        if (error !is ApiFailure.Http) return false
        return when {
            error.status == 410 -> {
                update(request) {
                    it.copy(
                        editor = null,
                        pendingWrite = null,
                        followup = FollowupState.Ready,
                        problem = BrowserActionProblem.Expired,
                    )
                }
                true
            }
            error.status == 403 ||
                error.status == 404 ||
                error.code == "BROWSER_USER_ACTION_UNAVAILABLE" -> {
                unavailable(request)
                true
            }
            else -> false
        }
    }

    private fun unavailable(request: BrowserUserActionRequest) {
        update(request) {
            BrowserActionEntry(
                request,
                operation = it.operation,
                problem = BrowserActionProblem.Unavailable,
            )
        }
    }

    override fun onCleared() {
        retired = true
        entries.value = emptyMap()
        recovery.clear()
        invalidated.clear()
        returnedFiles.clear()
    }
}
