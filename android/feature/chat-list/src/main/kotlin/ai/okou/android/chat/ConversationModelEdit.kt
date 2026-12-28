package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.SetThreadModelRequest
import ai.okou.android.api.generated.SetThreadModelRequestCodexServiceTier as Tier
import ai.okou.android.api.generated.SetThreadModelRequestReasoningEffort as Effort
import java.util.UUID

@ConsistentCopyVisibility
data class ConversationModelEdits
internal constructor(
    internal val pending: List<ConversationModelEdit> = emptyList(),
    internal val failures: List<FeedbackReceipt<Int>> = emptyList(),
    internal val inFlight: ModelSubmission? = null,
    internal val deferredEfforts: Map<String, Effort> = emptyMap(),
) {
    internal val sending
        get() = inFlight as? ModelSubmission.Sending

    val hasPendingModelSwitch: Boolean
        get() = sending?.edit?.isModelSwitch == true || pending.any { it.isModelSwitch }

    val hasFailures: Boolean
        get() = failures.isNotEmpty()

    internal fun enqueue(
        edit: ConversationModelEdit,
        supportedEfforts: List<Effort>,
    ): ConversationModelEdits {
        if (inFlight == null) return copy(inFlight = ModelSubmission.Sending(edit))
        if (!edit.isModelSwitch) return copy(pending = pending.mergeSetting(edit))

        // Only the last switch survives. Keep displaced efforts for this chat until it settles.
        val efforts = deferredEfforts.toMutableMap()
        for (queued in pending) {
            val effort = queued.effort ?: continue
            efforts[checkNotNull(queued.model)] = effort
        }
        // Once superseded or no longer offered, the older effort cannot return on a 429.
        val active = sending
        val flight =
            if (
                active?.retryEffort != null &&
                    (active.edit.model in efforts ||
                        (active.edit.model == edit.model &&
                            active.retryEffort !in supportedEfforts))
            )
                active.copy(retryEffort = null)
            else inFlight
        val restored = efforts.remove(edit.model)?.takeIf { it in supportedEfforts }
        return copy(
            inFlight = flight,
            pending = listOf(edit.copy(effort = restored)),
            deferredEfforts = efforts,
        )
    }

    /** Only a superseded attempt known not to have run may return to the unsent choices. */
    internal fun recoverUnsent(): ConversationModelEdits {
        val flight = sending ?: return this
        val previous = flight.edit
        val replacement = pending.firstOrNull { it.replacesEffortOf(previous) }
        val switch = pending.firstOrNull()?.takeIf { it.isModelSwitch }
        if (switch != null) {
            val retry = flight.retryEffort ?: return this
            if (replacement != null) return this
            val model = checkNotNull(previous.model)
            return if (switch.model == model)
                copy(pending = listOf(switch.copy(effort = retry)) + pending.drop(1))
            else copy(deferredEfforts = deferredEfforts + (model to retry))
        }
        if (replacement == null) return this
        // A return must select the model before a dependent speed change. For an ordinary
        // effort edit a newer explicit speed already superseded the earlier speed.
        if (!previous.isModelSwitch && pending.any { it.setsSpeedFor(previous.model) }) return this
        return copy(
            pending = listOf(previous.withEffortFrom(replacement)) + (pending - replacement),
        )
    }

    internal fun settle(
        remaining: List<ConversationModelEdit>,
        waitingForHttp: Boolean,
        failures: List<FeedbackReceipt<Int>> = this.failures,
    ): ConversationModelEdits {
        val next = remaining.firstOrNull()
        return ConversationModelEdits(
            inFlight =
                if (waitingForHttp) ModelSubmission.AwaitingResponse
                else next?.let { ModelSubmission.Sending(it) },
            pending = if (waitingForHttp) remaining else remaining.drop(1),
            deferredEfforts = if (next?.isModelSwitch == true) deferredEfforts else emptyMap(),
            failures = failures,
        )
    }
}

internal sealed interface ModelSubmission {
    data class Sending(
        val edit: ConversationModelEdit,
        val request: SetThreadModelRequest =
            edit.patch.copy(
                eventId = UUID.randomUUID().toString(),
                serviceTierEventId = UUID.randomUUID().toString(),
            ),
        val retryEffort: Effort? = edit.effort,
    ) : ModelSubmission

    /** Replay confirmed or displaced the edit. Only the HTTP call still owns the slot. */
    data object AwaitingResponse : ModelSubmission
}

/** A user choice. An omitted speed preserves the tier, including an existing Ultrafast. */
internal data class ConversationModelEdit(
    val model: String?,
    val expectedModel: String?,
    val effort: Effort? = null,
    val fast: Boolean? = null,
) {
    val isModelSwitch: Boolean
        get() = expectedModel == null

    fun appliesTo(selectedModel: String?): Boolean =
        isModelSwitch || selectedModel == expectedModel || selectedModel == model

    fun applyTo(chat: ConfirmedChat): ConfirmedChat =
        if (appliesTo(chat.selectedModel)) chat.withModelEdit(patch) else chat

    val patch =
        SetThreadModelRequest(
            model = model,
            reasoningEffort = effort,
            codexServiceTier =
                if (fast == null) CanonicalOptional.Absent
                else CanonicalOptional.Present(Tier.FAST.takeIf { fast }),
        )

    fun replacesEffortOf(queued: ConversationModelEdit): Boolean =
        !isModelSwitch &&
            effort != null &&
            queued.effort != null &&
            sameConversationModel(model, queued.model)

    fun setsSpeedFor(target: String?): Boolean =
        fast != null && sameConversationModel(model, target)

    fun replacesSpeedOf(queued: ConversationModelEdit): Boolean =
        !queued.isModelSwitch && queued.effort == null && setsSpeedFor(queued.model)

    fun withEffortFrom(next: ConversationModelEdit) =
        copy(effort = next.effort, fast = next.fast ?: fast)

    fun isSupersededBy(later: List<ConversationModelEdit>): Boolean = later.any {
        it.isModelSwitch || it.replacesEffortOf(this) || it.replacesSpeedOf(this)
    }
}

private fun List<ConversationModelEdit>.mergeSetting(
    edit: ConversationModelEdit,
): List<ConversationModelEdit> {
    val previous = firstOrNull { edit.replacesEffortOf(it) }
    return buildList {
        for (queued in this@mergeSetting) {
            if (edit.replacesSpeedOf(queued)) continue
            add(if (queued === previous) queued.withEffortFrom(edit) else queued)
        }
        if (previous == null) add(edit)
    }
}

fun ConfirmedChat.withModelEdits(edits: ConversationModelEdits?): ConfirmedChat {
    if (edits == null) return this
    val active = edits.sending?.edit?.applyTo(this) ?: this
    return edits.pending.fold(active) { chat, edit -> edit.applyTo(chat) }
}

internal fun List<ConversationModelEdit>.rebaseOn(
    selectedModel: String?,
): List<ConversationModelEdit> {
    if (isEmpty()) return this
    var model = selectedModel
    return filter { edit ->
        val applies = edit.appliesTo(model)
        if (applies) model = edit.model
        applies
    }
}
