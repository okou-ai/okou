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
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.targetUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

private val ChatActionView.approveAction
    get() = dialog.actions.find { it.id == "approve" }

class ApprovalService(private val transport: ApiTransport, private val verify: suspend () -> Unit) {
    private val api = transport.createService<CanonicalApi>()

    internal suspend fun read(id: String): ChatActionView =
        transport.read(api) { getChatAction(it, id, "grouped") }

    /** Returns null when the decision endpoint confirms the action is no longer accessible. */
    internal suspend fun decide(
        view: ChatActionView,
        allow: Boolean,
        duration: String?,
    ): ChatActionView? {
        val decision: ChatActionDecision =
            if (allow) {
                if (
                    view.request.actionType in
                        setOf("remote.access", "connector.account", "connector.permission")
                )
                    verify()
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
        val response =
            try {
                transport.write(api) { decideChatAction(it, view.actionId, decision) }
            } catch (failure: ApiFailure.Http) {
                // A verification challenge can leave the underlying request readable.
                if (failure.targetUnavailable() && failure.code != "REVERIFICATION_REQUIRED")
                    return null
                throw failure
            }
        return OkouJson.decodeFromJsonElement<ChatActionView>(response)
    }
}

enum class ApprovalError {
    LoadFailed,
    RefreshFailed,
    Unavailable,
    StatusUnknown,
    Changed,
    Failed,
}

/**
 * Each pending snapshot represents a particular review, even if a later GET returns equal facts.
 */
class ApprovalState
internal constructor(
    val view: ChatActionView? = null,
    val busy: Boolean = false,
    internal val selected: String? = null,
    internal val unconfirmed: ChatActionView? = null,
    internal val reviewError: ApprovalError? = null,
    val error: ApprovalError? = reviewError,
) {
    // The last pending response can inform a status check without authorizing a new decision.
    internal val snapshot = view ?: unconfirmed
    val pending = view?.takeIf { it.status == ChatActionViewStatus.PENDING }
    private val approve = pending?.approveAction
    val canApprove = approve != null
    val canDeny = canApprove && pending?.dialog?.actions?.any { it.id == "deny" } == true
    val durations = approve?.durations.orEmpty()
    val duration = selected?.takeIf { it in durations } ?: durations.firstOrNull()

    internal fun withSelection(duration: String?) =
        ApprovalState(view, busy, duration, unconfirmed, reviewError, error)

    internal fun statusUnknown(reason: ApprovalError) =
        ApprovalState(
            selected = selected,
            unconfirmed = snapshot,
            reviewError = reason,
            error = ApprovalError.StatusUnknown,
        )

    internal fun detached(): ApprovalState? {
        if (error == ApprovalError.Unavailable) return this
        return unconfirmed?.let {
            ApprovalState(unconfirmed = it, reviewError = reviewError, error = null)
        }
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
    private val loading = ApprovalState()

    /** A departing chat can remain composed during navigation, even after a sheet closes. */
    fun discardSelections() {
        states.value =
            states.value.mapValues { (_, state) ->
                if (state.busy || state.selected == null) state else state.withSelection(null)
            }
    }

    /** A row can stop accepting input while another copy still displays the same request. */
    inner class Card(actionId: String, threadId: String?) {
        private val key = Key(actionId, threadId)
        private var active = false

        val current: ApprovalState
            get() = states.value[key] ?: loading

        val state = states.map { it[key] ?: loading }.distinctUntilChanged()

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
            if (key !in resumed && !current.busy) reads[key]?.pause()
        }

        fun refresh() {
            if (active) reader(key).join()
        }

        fun isCurrent(reviewed: ApprovalState): Boolean =
            active &&
                scope.isActive &&
                current === reviewed &&
                !reviewed.busy &&
                (reviewed.error == ApprovalError.StatusUnknown ||
                    reviewed.view?.let { allowNativeApproval(it.request.actionType) } == true)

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

            reads[key]?.cancel()
            val submitting = ApprovalState(pending, busy = true, selected = reviewed.selected)
            publish(key, submitting)
            return scope
                .async {
                    try {
                        submit(key, pending, allow, reviewed.duration)
                    } finally {
                        if (current === submitting && scope.isActive)
                            publish(key, submitting.statusUnknown(ApprovalError.Failed))
                        prune(key)
                    }
                }
                .await()
        }
    }

    private fun reader(key: Key) = reads.getOrPut(key) { createRead(key) }

    fun onChatChanges(changes: ChatChanges) {
        for (key in resumed.keys) {
            val read = reader(key)
            val view = states.value[key]?.snapshot
            // The first response identifies which targeted updates apply to this action.
            if (view == null && read.running) {
                changesDuringLoad[key] = changesDuringLoad[key]?.plus(changes) ?: changes
            } else if (changes.affect(key, view)) read.refresh()
        }
    }

    private fun ChatChanges.affect(key: Key, view: ChatActionView?): Boolean {
        if (resync) return true
        if (view?.status == ChatActionViewStatus.COMPLETED) return wallet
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
        val state = states.value[key] ?: return true
        if (state.busy) return false
        val view = state.view ?: return true
        if (!allowNativeApproval(view.request.actionType)) return false
        // A Link payment can settle after the purchase decision is already final.
        return state.pending != null ||
            (view.status == ChatActionViewStatus.COMPLETED &&
                view.request.actionType == "wallet.approval")
    }

    private fun createRead(key: Key) =
        CoalescedRead(
            scope = scope,
            canRead = { canRead(key) },
            read = {
                changesDuringLoad.remove(key)
                service.read(key.actionId)
            },
            onStart = {
                if (states.value[key]?.error == ApprovalError.LoadFailed) publish(key, loading)
            },
            onSuccess = { next ->
                val changes = changesDuringLoad.remove(key)
                accept(key, next)
                if (changes != null && key.matches(next) && changes.affect(key, next))
                    reads[key]?.refresh()
            },
            onFailure = { failure, _ -> readFailed(key, failure) },
            onFinish = { changesDuringLoad.remove(key) },
            rerunPendingOnFailure = { false },
        )

    private suspend fun submit(
        key: Key,
        pending: ChatActionView,
        allow: Boolean,
        duration: String?,
    ): Boolean {
        val pendingError =
            try {
                val next = service.decide(pending, allow, duration)
                currentCoroutineContext().ensureActive()
                if (next == null) {
                    publish(key, ApprovalState(error = ApprovalError.Unavailable))
                    return false
                }
                if (key.matches(next)) {
                    accept(key, next)
                    return true
                }
                ApprovalError.Failed
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                if (failure.isWorkspaceSessionFailure()) {
                    readFailed(key, failure)
                    return false
                }
                if ((failure as? ApiFailure.Http)?.status == 409) ApprovalError.Changed
                else ApprovalError.Failed
            }

        checkDecision(key, pendingError)
        return false
    }

    // The submitted decision owns this check even if its initiating row has left.
    private suspend fun checkDecision(key: Key, pendingError: ApprovalError) = coroutineScope {
        val check =
            CoalescedRead(
                scope = this,
                canRead = { states.value[key]?.busy == true },
                read = { service.read(key.actionId) },
                onSuccess = { next -> accept(key, next, pendingError) },
                onFailure = { failure, _ -> readFailed(key, failure, pendingError) },
                onFinish = { reads.remove(key) },
                rerunPendingOnFailure = { false },
            )
        reads[key] = check
        check.join()
    }

    private fun Key.matches(next: ChatActionView): Boolean =
        next.actionId == actionId &&
            (threadId == null || next.threadId == null || next.threadId == threadId)

    private fun accept(
        key: Key,
        next: ChatActionView,
        pendingError: ApprovalError? = null,
    ) {
        val prior = states.value[key]
        if (!key.matches(next)) {
            reads[key]?.takePending()
            publish(key, ApprovalState(error = ApprovalError.Unavailable))
            return
        }
        // Both the initial readback and later status checks must wait for a newer
        // queued GET before a pending result can enable another decision.
        val unconfirmed = pendingError != null || prior?.unconfirmed != null
        if (
            unconfirmed &&
                (prior?.view == null || prior.busy) &&
                next.status == ChatActionViewStatus.PENDING &&
                mounted.isVisible(key) &&
                reads.getValue(key).pending
        )
            return
        if (
            prior?.view?.status == ChatActionViewStatus.COMPLETED &&
                (next.status != prior.view.status || next.request != prior.view.request)
        )
            return
        // A successful GET can clear a read error, but cannot confirm a pending decision.
        val reviewError =
            when {
                next.status != ChatActionViewStatus.PENDING -> null
                prior?.snapshot != null && prior.snapshot != next -> ApprovalError.Changed
                else -> pendingError ?: prior?.reviewError
            }
        val options = next.approveAction?.durations.orEmpty()
        publish(
            key,
            ApprovalState(
                view = next,
                unconfirmed =
                    next.takeIf { unconfirmed && it.status == ChatActionViewStatus.PENDING },
                selected = prior?.selected?.takeIf { it in options },
                reviewError = reviewError,
            ),
        )
    }

    private fun readFailed(key: Key, failure: Exception, pendingError: ApprovalError? = null) {
        val prior = states.value[key]
        val state =
            when {
                failure is ApiFailure &&
                    (failure.isWorkspaceSessionFailure() || failure.targetUnavailable()) ->
                    ApprovalState(error = ApprovalError.Unavailable)
                prior?.error == ApprovalError.Unavailable ||
                    prior?.error == ApprovalError.StatusUnknown -> prior
                prior != null && pendingError != null -> prior.statusUnknown(pendingError)
                prior?.view != null ->
                    ApprovalState(
                        prior.view,
                        error = ApprovalError.RefreshFailed,
                        selected = prior.selected,
                        unconfirmed = prior.unconfirmed,
                        reviewError = prior.reviewError,
                    )
                prior?.reviewError != null -> prior.statusUnknown(prior.reviewError)
                else -> ApprovalState(error = ApprovalError.LoadFailed)
            }
        publish(key, state)
        if (failure is ApiFailure && failure.isWorkspaceSessionFailure()) onSessionFailure(failure)
    }

    private fun publish(key: Key, state: ApprovalState) {
        states.value = states.value + (key to state)
    }

    private fun prune(key: Key) {
        val state = states.value[key]
        if (scope.isActive && (mounted.isVisible(key) || state?.busy == true)) return
        reads.remove(key)?.cancel()

        // Only a successful read can restore access or show a pending decision again.
        val retained = if (scope.isActive) state?.detached() else null
        if (retained != null && retained !== state) publish(key, retained)
        val evicted = mounted.keyToEvict(key, retain = retained != null) ?: return
        states.value = states.value - evicted
    }
}
