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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

private val ChatActionView.approveAction
    get() = dialog.actions.find { it.id == "approve" }

class ApprovalService(private val transport: ApiTransport, private val verify: suspend () -> Unit) {
    private val api = transport.createService<CanonicalApi>()

    internal suspend fun read(id: String): ChatActionView =
        transport.read(api) { getChatAction(it, id, "grouped") }

    internal suspend fun decide(
        view: ChatActionView,
        allow: Boolean,
        duration: String?,
    ): ChatActionView {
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
        return OkouJson.decodeFromJsonElement(
            transport.write(api) { decideChatAction(it, view.actionId, decision) },
        )
    }
}

enum class ApprovalError {
    Unavailable,
    Changed,
    Failed,
}

data class ApprovalState(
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

/** One mounted action. The card's main-thread scope owns reads and explicit decisions. */
class ApprovalModel(
    private val service: ApprovalService,
    private val actionId: String,
    private val threadId: String?,
) {
    private val mutable = MutableStateFlow(ApprovalState())
    val state = mutable.asStateFlow()
    private var readVersion = 0L

    suspend fun refresh() {
        val current = mutable.value
        if (current.busy || (current.view != null && current.pending == null)) return
        mutable.value = current.copy(error = null)
        read()
    }

    fun selectDuration(duration: String) {
        val current = mutable.value
        if (!current.busy && duration in current.durations)
            mutable.value = current.copy(selected = duration)
    }

    /** Only a matching decision response closes the review. Readback may still find a receipt. */
    suspend fun decide(reviewed: ApprovalState, allow: Boolean): Boolean {
        val pending = reviewed.pending ?: return false
        if (
            reviewed != mutable.value ||
                reviewed.busy ||
                !reviewed.canApprove ||
                (!allow && !reviewed.canDeny)
        )
            return false

        // A pre-decision read is stale even when reconciliation leaves the action pending.
        readVersion++
        mutable.value = reviewed.copy(busy = true, error = null)
        try {
            accept(service.decide(pending, allow, reviewed.duration))
            return true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            read(
                if ((failure as? ApiFailure.Http)?.status == 409) ApprovalError.Changed
                else ApprovalError.Failed,
            )
            return false
        } finally {
            mutable.value = mutable.value.copy(busy = false)
        }
    }

    private suspend fun read(pendingError: ApprovalError? = null) {
        val version = ++readVersion
        try {
            val next = service.read(actionId)
            if (version == readVersion) accept(next, pendingError)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (version == readVersion)
                mutable.value = mutable.value.copy(view = null, error = ApprovalError.Unavailable)
        }
    }

    private fun accept(next: ChatActionView, pendingError: ApprovalError? = null) {
        check(
            next.actionId == actionId &&
                (threadId == null || next.threadId == null || next.threadId == threadId),
        )
        val options = next.approveAction?.durations.orEmpty()
        mutable.value =
            ApprovalState(
                view = next,
                selected = mutable.value.selected?.takeIf { it in options },
                error = pendingError?.takeIf { next.status == ChatActionViewStatus.PENDING },
            )
    }
}
