package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.generated.ChatActionDecision
import ai.okou.android.api.generated.ChatActionDecisionVariant1
import ai.okou.android.api.generated.ChatActionDecisionVariant1Choice
import ai.okou.android.api.generated.ChatActionDecisionVariant1Duration
import ai.okou.android.api.generated.ChatActionDecisionVariant2
import ai.okou.android.api.generated.ChatActionDecisionVariant2Choice
import ai.okou.android.api.generated.ChatActionView
import ai.okou.android.api.generated.ChatActionViewStatus
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

private val ChatActionView.requiresVerification
    get() =
        request.actionType in setOf("remote.access", "connector.account", "connector.permission")

private val ChatActionView.approveAction
    get() = dialog.actions.find { it.id == "approve" }

private class ReviewRetired : CancellationException()

internal sealed interface ApprovalResponse {
    class Received(val view: ChatActionView) : ApprovalResponse

    enum class Loss : ApprovalResponse {
        Missing,
        Forbidden,
        Gone,
        Mismatched,
        Session,
    }
}

private fun ApiFailure.Http.approvalLoss() =
    when (status) {
        403 -> ApprovalResponse.Loss.Forbidden
        404 -> ApprovalResponse.Loss.Missing
        410 -> ApprovalResponse.Loss.Gone
        else -> null
    }

class ApprovalService(private val transport: ApiTransport, private val verify: suspend () -> Unit) {
    private val api = transport.createService<CanonicalApi>()

    internal suspend fun verifyIdentity(): Boolean =
        try {
            verify()
            true
        } catch (failure: Exception) {
            if (failure is CancellationException || failure.isAuthorizationLostFailure())
                throw failure
            false
        }

    internal suspend fun read(id: String): ChatActionView =
        transport.read(api) { getChatAction(it, id, "grouped") }

    internal suspend fun decide(
        view: ChatActionView,
        allow: Boolean,
        duration: String?,
        beforeWrite: suspend () -> Unit,
    ): ApprovalResponse {
        val decision: ChatActionDecision =
            if (allow) {
                ChatActionDecisionVariant1(
                    ChatActionDecisionVariant1Choice.APPROVE,
                    duration?.let {
                        OkouJson.decodeFromJsonElement<ChatActionDecisionVariant1Duration>(
                            JsonPrimitive(it),
                        )
                    },
                    reviewedPolicy =
                        if (view.request.actionType == "remote.access")
                            view.approveAction?.durations?.joinToString(",")
                        else null,
                )
            } else ChatActionDecisionVariant2(ChatActionDecisionVariant2Choice.DENY)
        val owner = currentCoroutineContext().minusKey(Job)
        var dispatched = false
        val response =
            try {
                transport.write(api) {
                    // Token lookup suspends on IO. Commit once on the owner, even on token renewal.
                    if (!dispatched) {
                        withContext(owner) { beforeWrite() }
                        dispatched = true
                    }
                    decideChatAction(it, view.actionId, decision)
                }
            } catch (failure: ApiFailure.Http) {
                // A verification challenge can leave the underlying request readable.
                if (!dispatched || failure.code == "REVERIFICATION_REQUIRED") throw failure
                return failure.approvalLoss() ?: throw failure
            }
        return ApprovalResponse.Received(OkouJson.decodeFromJsonElement<ChatActionView>(response))
    }
}

enum class ApprovalError {
    LoadFailed,
    RefreshFailed,
    Expired,
    Unavailable,
    StatusUnknown,
    Changed,
    VerificationFailed,
    NotSent,
    Unconfirmed,
}

/**
 * A review can change while a decision is being prepared. Neither the new review nor a cancelled
 * attempt can settle an earlier write. Only a receipt does that.
 */
class ApprovalState
private constructor(
    private val review: Review?,
    private val read: Read,
    private val unconfirmed: Boolean = false,
    private val operation: Operation? = null,
    private val notice: ApprovalError? = null,
) {
    private data class Review(
        val response: ChatActionView,
        val selected: String? = null,
        val changed: Boolean = false,
    )

    private sealed interface Read {
        data object Loading : Read

        data object Ready : Read

        data object Failed : Read

        data object RefreshFailed : Read

        class Lost(val reason: ApprovalResponse.Loss) : Read
    }

    // Each tap consumes a distinct idle snapshot. An identical refresh may keep the same review.
    private sealed class Operation(val source: ApprovalState) {
        class Preparing(source: ApprovalState) : Operation(source)

        class Submitting(source: ApprovalState) : Operation(source)
    }

    internal val snapshot
        get() = review?.response

    internal val needsRefresh = read == Read.RefreshFailed
    internal val preparing = operation is Operation.Preparing
    internal val submitting = operation is Operation.Submitting
    val view = snapshot.takeIf { read == Read.Ready || needsRefresh }
    val busy = operation != null
    val canCheckStatus = read == Read.Failed && unconfirmed
    val canInteract = !busy && (view != null || canCheckStatus)
    val error =
        notice
            ?: when (read) {
                Read.Loading -> null
                Read.Failed ->
                    if (canCheckStatus) ApprovalError.StatusUnknown else ApprovalError.LoadFailed
                Read.RefreshFailed -> ApprovalError.RefreshFailed
                is Read.Lost ->
                    if (read.reason == ApprovalResponse.Loss.Missing) ApprovalError.Expired
                    else ApprovalError.Unavailable
                Read.Ready ->
                    when {
                        review?.changed == true -> ApprovalError.Changed
                        unconfirmed -> ApprovalError.Unconfirmed
                        else -> null
                    }
            }
    val pending = view?.takeIf { it.status == ChatActionViewStatus.PENDING }
    private val approve = pending?.approveAction
    val canApprove = approve != null
    val canDeny = canApprove && pending?.dialog?.actions?.any { it.id == "deny" } == true
    val showInlineApproval =
        pending != null &&
            canApprove &&
            !pending.dialog.reviewRequired &&
            pending.dialog.groups.isNullOrEmpty() &&
            error == null
    val durations = approve?.durations.orEmpty()
    val duration = review?.selected?.takeIf { it in durations } ?: durations.firstOrNull()

    internal fun withSelection(duration: String) =
        ApprovalState(checkNotNull(review).copy(selected = duration), read, unconfirmed)

    internal fun discardSelection() =
        if (submitting || (!preparing && review?.selected == null)) this
        else ApprovalState(review?.copy(selected = null), read, unconfirmed)

    internal fun beginPreparation() =
        ApprovalState(review, read, unconfirmed, Operation.Preparing(this))

    internal fun owns(source: ApprovalState) = operation?.source === source

    internal fun canSubmit(source: ApprovalState, allow: Boolean) =
        preparing && owns(source) && review === source.review && (!allow || read == Read.Ready)

    internal fun endPreparation(failure: ApprovalError?) =
        ApprovalState(
            review,
            read,
            unconfirmed,
            notice = failure?.takeIf { review === operation?.source?.review },
        )

    internal fun beginSubmission() =
        ApprovalState(
            checkNotNull(review).copy(changed = false),
            Read.Ready,
            operation = Operation.Submitting(this),
        )

    internal fun received(next: ChatActionView, conflict: Boolean = false): ApprovalState {
        if (next.status != ChatActionViewStatus.PENDING)
            return ApprovalState(Review(next), Read.Ready)

        // Keep the reviewed identity through a successful, unchanged policy check.
        if (!submitting && next == snapshot)
            return ApprovalState(review, Read.Ready, unconfirmed, operation, notice)

        val changed = conflict || (review != null && (review.changed || review.response != next))
        val selected = review?.selected?.takeIf { it in next.approveAction?.durations.orEmpty() }
        // A pending response never confirms a decision, including the one just dispatched.
        return ApprovalState(
            Review(next, selected, changed),
            Read.Ready,
            unconfirmed = unconfirmed || submitting,
            operation = operation.takeIf { preparing },
        )
    }

    internal fun markUnconfirmed(conflict: Boolean) =
        ApprovalState(
            checkNotNull(review).copy(changed = conflict),
            Read.Failed,
            unconfirmed = true,
        )

    internal fun readFailed(conflict: Boolean = false): ApprovalState =
        when {
            read is Read.Lost -> this
            submitting -> markUnconfirmed(conflict)
            view != null -> ApprovalState(review, Read.RefreshFailed, unconfirmed, operation)
            else -> ApprovalState(review, Read.Failed, unconfirmed)
        }

    internal fun detached(): ApprovalState? =
        when {
            read is Read.Lost -> this
            unconfirmed ->
                ApprovalState(review?.copy(selected = null), Read.Loading, unconfirmed = true)
            else -> null
        }

    internal companion object {
        val Loading = ApprovalState(null, Read.Loading)

        fun lost(reason: ApprovalResponse.Loss) = ApprovalState(null, Read.Lost(reason))
    }
}

/** One authorized workspace. Card events and request transitions run on its main scope. */
class ApprovalModel(
    private val service: ApprovalService,
    private val scope: CoroutineScope,
    private val allowNativeApproval: (String) -> Boolean,
    private val onSessionFailure: (ApiFailure) -> Unit,
) {
    private data class Key(val actionId: String, val threadId: String?)

    private val mounted = ConversationCardTracker<Key>(scope)
    private val resumed = VisibleConversationCards<Key>()
    private val reads = mutableMapOf<Key, CoalescedRead<ChatActionView>>()
    private val changesDuringLoad = mutableMapOf<Key, ChatChanges>()
    private val states = MutableStateFlow<Map<Key, ApprovalState>>(emptyMap())

    private fun stateFor(key: Key) = states.value[key] ?: ApprovalState.Loading

    /** A departing chat can remain composed during navigation, even after a sheet closes. */
    fun discardSelections() {
        states.value = states.value.mapValues { (_, state) -> state.discardSelection() }
    }

    /** A row can stop accepting input while another copy still displays the same request. */
    inner class Card(actionId: String, threadId: String?) {
        private val key = Key(actionId, threadId)
        private var active = false

        val current: ApprovalState
            get() = stateFor(key)

        val state = states.map { it[key] ?: ApprovalState.Loading }.distinctUntilChanged()

        fun mount() {
            mounted.activate(key)
        }

        fun unmount() {
            pause()
            mounted.deactivate(key)
            prune(key)
        }

        fun resume() {
            active = true
            if (resumed.enter(key)) reader(key).refresh()
        }

        fun pause() {
            if (!active) return
            active = false
            resumed.leave(key)
            if (key !in resumed && !current.submitting) reads[key]?.pause()
        }

        fun refresh() {
            if (active && !current.preparing) reader(key).join()
        }

        fun isCurrent(reviewed: ApprovalState): Boolean =
            active &&
                scope.isActive &&
                current === reviewed &&
                reviewed.canInteract &&
                (reviewed.view == null || allowNativeApproval(reviewed.view.request.actionType))

        fun selectDuration(reviewed: ApprovalState, duration: String) {
            if (isCurrent(reviewed) && duration in reviewed.durations)
                publish(key, reviewed.withSelection(duration))
        }

        /**
         * The row awaits its own sheet result. Only the workspace can cancel a submitted decision.
         */
        suspend fun decide(reviewed: ApprovalState, allow: Boolean): Boolean {
            val pending = reviewed.pending ?: return false
            if (!isCurrent(reviewed) || !reviewed.canApprove || (!allow && !reviewed.canDeny))
                return false

            return scope
                .async(start = CoroutineStart.UNDISPATCHED) {
                    submit(key, pending, allow, reviewed)
                }
                .await()
        }
    }

    private fun reader(key: Key) = reads.getOrPut(key) { createRead(key) }

    fun onChatChanges(changes: ChatChanges) {
        for (key in resumed.keys) {
            val read = reader(key)
            val view = stateFor(key).snapshot
            // The first response identifies which targeted updates apply to this action.
            if (view == null && read.running) {
                changesDuringLoad[key] = changesDuringLoad[key]?.plus(changes) ?: changes
            } else if (changes.affect(key, view)) read.refresh()
        }
    }

    private fun ChatChanges.affect(key: Key, view: ChatActionView?): Boolean {
        if (resync) return true
        if (view?.status == ChatActionViewStatus.COMPLETED) return wallet
        if (key.actionId in resolvedActionIds) return true
        val thread = key.threadId ?: view?.threadId
        if (organization || thread in messageThreads || thread in detailThreads) return true
        if (view == null) return false
        return when (view.request.actionType) {
            "wallet.approval",
            "wallet.connect" -> wallet
            "remote.access" -> remoteDevices
            "connector.account" -> connectorAccountAccess || connectorSlugs.isNotEmpty()
            "connector.permission" ->
                connectorPermissions ||
                    view.request.arguments?.items.orEmpty().any {
                        it.connectorSlug in connectorSlugs
                    }
            "connector.connect",
            "connector.authorize" -> connectorSlugs.isNotEmpty()
            "gmail.trigger",
            "gmail.attachment" ->
                connectorAccountAccess ||
                    "gmail" in connectorSlugs ||
                    "google-gmail-mcp" in connectorSlugs
            // Workspace and Drive confirmations share this public action type.
            "mcp.elicitation" ->
                connectorAccountAccess || connectorPermissions || connectorSlugs.isNotEmpty()
            "email.review" -> view.request.arguments?.draftId in mailDraftIds
            "browser.authorize" -> view.threadId in browserSessionThreads
            "subscription.reset" -> runModels
            else -> false
        }
    }

    private fun canRead(key: Key): Boolean {
        if (key !in resumed) return false
        val state = stateFor(key)
        return !state.submitting && (state.view == null || state.view.canRefresh())
    }

    // A Link payment can settle after the purchase decision is already final.
    private fun ChatActionView.canRefresh() =
        allowNativeApproval(request.actionType) &&
            (status == ChatActionViewStatus.PENDING ||
                (status == ChatActionViewStatus.COMPLETED &&
                    request.actionType == "wallet.approval"))

    private fun createRead(key: Key) =
        CoalescedRead(
            scope = scope,
            canRead = { canRead(key) },
            read = {
                changesDuringLoad.remove(key)
                service.read(key.actionId)
            },
            onStart = {
                if (stateFor(key).error == ApprovalError.LoadFailed)
                    publish(key, ApprovalState.Loading)
            },
            onSuccess = { next -> acceptRead(key, next) },
            onFailure = { failure, _ -> readFailed(key, failure) },
            onFinish = { changesDuringLoad.remove(key) },
            rerunPendingOnFailure = { false },
        )

    // A grant can overlap a policy read during the challenge or while fetching the write token.
    private suspend fun requireReview(key: Key, reviewed: ApprovalState, allow: Boolean) {
        currentCoroutineContext().ensureActive()
        if (allow && stateFor(key).owns(reviewed) && canRead(key)) reads[key]?.awaitIdle()
        if (!canRead(key) || !stateFor(key).canSubmit(reviewed, allow)) throw ReviewRetired()
    }

    private suspend fun submit(
        key: Key,
        pending: ChatActionView,
        allow: Boolean,
        reviewed: ApprovalState,
    ): Boolean {
        publish(key, reviewed.beginPreparation())
        var notice: ApprovalError? = null
        try {
            if (allow && reviewed.needsRefresh) {
                reader(key).join()
                requireReview(key, reviewed, allow)
            }
            if (allow && pending.requiresVerification) {
                if (!service.verifyIdentity()) {
                    notice = ApprovalError.VerificationFailed
                    return false
                }
                requireReview(key, reviewed, allow)
            }
            val result =
                service.decide(pending, allow, reviewed.duration) {
                    requireReview(key, reviewed, allow)
                    reads[key]?.cancel()
                    publish(key, reviewed.beginSubmission())
                }
            currentCoroutineContext().ensureActive()
            return acceptDecision(key, result)
        } catch (_: ReviewRetired) {
            return false
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            val current = stateFor(key)
            when {
                !current.owns(reviewed) -> {
                    // A retired review cannot hide a failure of the live workspace session.
                    if (failure is ApiFailure && failure.isWorkspaceSessionFailure())
                        onSessionFailure(failure)
                }
                current.submitting && !failure.isWorkspaceSessionFailure() ->
                    checkDecision(key, conflict = (failure as? ApiFailure.Http)?.status == 409)
                failure.isAuthorizationLostFailure() -> {
                    reads[key]?.cancel()
                    readFailed(key, failure)
                }
                else -> notice = ApprovalError.NotSent
            }
            return false
        } finally {
            val current = stateFor(key)
            if (scope.isActive && current.owns(reviewed)) {
                publish(
                    key,
                    if (current.submitting) current.readFailed()
                    else current.endPreparation(notice),
                )
            }
            prune(key)
        }
    }

    private fun acceptDecision(key: Key, result: ApprovalResponse): Boolean {
        val next =
            when (result) {
                is ApprovalResponse.Loss -> ApprovalState.lost(result)
                is ApprovalResponse.Received ->
                    if (key.matches(result.view)) stateFor(key).received(result.view)
                    else ApprovalState.lost(ApprovalResponse.Loss.Mismatched)
            }
        publish(key, next)
        return next.view != null
    }

    // The submitted decision owns this check even if its initiating row has left.
    private suspend fun checkDecision(key: Key, conflict: Boolean) = coroutineScope {
        val check =
            CoalescedRead(
                scope = this,
                canRead = { stateFor(key).submitting },
                read = { service.read(key.actionId) },
                onSuccess = { next -> acceptRead(key, next, conflict) },
                onFailure = { failure, _ -> readFailed(key, failure, conflict) },
                onFinish = { reads.remove(key) },
                rerunPendingOnFailure = { false },
            )
        reads[key] = check
        check.join()
    }

    private fun Key.matches(next: ChatActionView): Boolean =
        next.actionId == actionId &&
            (threadId == null || next.threadId == null || next.threadId == threadId)

    private fun acceptRead(key: Key, next: ChatActionView, conflict: Boolean = false) {
        val read = reads.getValue(key)
        if (!key.matches(next)) {
            read.takePending()
            publish(key, ApprovalState.lost(ApprovalResponse.Loss.Mismatched))
            return
        }

        // Only now can we match targeted updates that arrived during the first GET.
        val changes = changesDuringLoad.remove(key)
        if (changes != null && changes.affect(key, next) && next.canRefresh()) read.refresh()
        val prior = stateFor(key)
        if (read.pending && next.status == ChatActionViewStatus.PENDING) {
            // Keep the last review until the newer GET. If the last row left during
            // readback, defer that GET to remount without replacing the submitted facts.
            if (prior.submitting && !mounted.isVisible(key))
                publish(key, prior.markUnconfirmed(conflict))
            return
        }
        if (
            prior.view?.status == ChatActionViewStatus.COMPLETED &&
                (next.status != prior.view.status || next.request != prior.view.request)
        )
            return
        publish(key, prior.received(next, conflict))
    }

    private fun readFailed(key: Key, failure: Exception, conflict: Boolean = false) {
        if (failure is ApiFailure && failure.isWorkspaceSessionFailure()) {
            publish(key, ApprovalState.lost(ApprovalResponse.Loss.Session))
            onSessionFailure(failure)
            return
        }
        val loss = (failure as? ApiFailure.Http)?.approvalLoss()
        publish(
            key,
            if (loss != null) ApprovalState.lost(loss) else stateFor(key).readFailed(conflict),
        )
    }

    private fun publish(key: Key, state: ApprovalState) {
        states.value = states.value + (key to state)
    }

    private fun prune(key: Key) {
        val state = states.value[key]
        if (scope.isActive && (mounted.isVisible(key) || state?.submitting == true)) return
        reads.remove(key)?.cancel()

        // Only a successful read can restore access or show a pending decision again.
        val retained = if (scope.isActive) state?.detached() else null
        if (retained != null && retained !== state) publish(key, retained)
        val evicted = mounted.keyToEvict(key, retain = retained != null) ?: return
        states.value = states.value - evicted
    }
}
