package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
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
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.api.targetUnavailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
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
    AccessLost,
    Unavailable,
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
    val error: ApprovalError? = null,
    internal val selected: String? = null,
) {
    val pending = view?.takeIf { it.status == ChatActionViewStatus.PENDING }
    private val approve = pending?.approveAction
    val canApprove = approve != null
    val canDeny = canApprove && pending?.dialog?.actions?.any { it.id == "deny" } == true
    val durations = approve?.durations.orEmpty()
    val duration = selected?.takeIf { it in durations } ?: durations.firstOrNull()
}

/** One authorized workspace. Card events and request transitions run on its main scope. */
class ApprovalModel(private val service: ApprovalService, private val scope: CoroutineScope) {
    private data class Key(val actionId: String, val threadId: String?)

    private val mounted = VisibleConversationCards<Key>()
    private val reads = ConversationCardTracker<Key>(scope)
    private val states = MutableStateFlow<Map<Key, ApprovalState>>(emptyMap())
    private val loading = ApprovalState()

    /** A departing chat can remain composed during navigation, even after a sheet closes. */
    fun discardSelections() {
        states.value =
            states.value.mapValues { (_, state) ->
                if (state.busy || state.selected == null) state
                else ApprovalState(state.view, error = state.error)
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
            mounted.enter(key)
        }

        fun unmount() {
            pause()
            mounted.leave(key)
            prune(key)
        }

        fun resume() {
            active = true
            if (reads.activate(key)) refresh()
        }

        fun pause() {
            if (!active) return
            active = false
            if (reads.deactivate(key)) reads.cancel(key)
        }

        fun refresh() {
            val prior = current
            if (!active || prior.busy || (prior.view != null && prior.pending == null)) return
            reads.launchExclusive(key) {
                if (prior.error == ApprovalError.Unavailable)
                    publish(key, ApprovalState(selected = prior.selected))
                read(key)
            }
        }

        fun isCurrent(reviewed: ApprovalState): Boolean =
            active && scope.isActive && current === reviewed && !reviewed.busy

        fun selectDuration(reviewed: ApprovalState, duration: String) {
            if (isCurrent(reviewed) && duration in reviewed.durations)
                publish(
                    key,
                    ApprovalState(reviewed.view, error = reviewed.error, selected = duration),
                )
        }

        /**
         * The row awaits its own sheet result. Only the workspace can cancel a submitted decision.
         */
        suspend fun decide(reviewed: ApprovalState, allow: Boolean): Boolean {
            val pending = reviewed.pending ?: return false
            if (!isCurrent(reviewed) || !reviewed.canApprove || (!allow && !reviewed.canDeny))
                return false

            reads.cancel(key)
            val submitting = ApprovalState(pending, busy = true, selected = reviewed.selected)
            publish(key, submitting)
            return scope
                .async {
                    try {
                        submit(key, pending, allow, reviewed.duration)
                    } finally {
                        if (current === submitting && scope.isActive) unavailable(key)
                        prune(key)
                    }
                }
                .await()
        }
    }

    private suspend fun submit(
        key: Key,
        pending: ChatActionView,
        allow: Boolean,
        duration: String?,
    ): Boolean {
        try {
            val next = service.decide(pending, allow, duration)
            if (next == null) {
                currentCoroutineContext().ensureActive()
                publish(key, ApprovalState(error = ApprovalError.AccessLost))
                return false
            }
            accept(key, next)
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            read(
                key,
                if ((failure as? ApiFailure.Http)?.status == 409) ApprovalError.Changed
                else ApprovalError.Failed,
            )
            return false
        }
    }

    private suspend fun read(key: Key, pendingError: ApprovalError? = null) {
        try {
            accept(key, service.read(key.actionId), pendingError)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure.isAuthorizationLostOrNotFound())
                publish(key, ApprovalState(error = ApprovalError.AccessLost))
            else if (states.value[key]?.error != ApprovalError.AccessLost) unavailable(key)
        }
    }

    private suspend fun accept(
        key: Key,
        next: ChatActionView,
        pendingError: ApprovalError? = null,
    ) {
        currentCoroutineContext().ensureActive()
        check(
            next.actionId == key.actionId &&
                (key.threadId == null || next.threadId == null || next.threadId == key.threadId),
        )
        val options = next.approveAction?.durations.orEmpty()
        publish(
            key,
            ApprovalState(
                view = next,
                selected = states.value[key]?.selected?.takeIf { it in options },
                error = pendingError?.takeIf { next.status == ChatActionViewStatus.PENDING },
            ),
        )
    }

    private fun unavailable(key: Key) {
        publish(
            key,
            ApprovalState(
                error = ApprovalError.Unavailable,
                selected = states.value[key]?.selected,
            ),
        )
    }

    private fun publish(key: Key, state: ApprovalState) {
        states.value = states.value + (key to state)
    }

    private fun prune(key: Key) {
        if (!scope.isActive || (key !in mounted && states.value[key]?.busy != true))
            states.value = states.value - key
    }
}
