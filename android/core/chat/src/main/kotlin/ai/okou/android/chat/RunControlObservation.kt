package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.SendRequestVariant2
import ai.okou.android.api.generated.SendRequestVariant3

enum class RunControlKind {
    Interrupt,
    Revoke,
}

/** Frozen user intent for submission and canonical outcome checks. */
data class RunControlIntent(
    val id: String,
    val threadId: String,
    val kind: RunControlKind,
    val targetId: String,
) {
    fun request(): SendRequest =
        when (kind) {
            RunControlKind.Interrupt ->
                SendRequestVariant3(
                    threadId = threadId,
                    interruptsRunId = targetId,
                    clientEventId = id,
                )
            RunControlKind.Revoke ->
                SendRequestVariant2(
                    threadId = threadId,
                    revokesEventId = targetId,
                    clientEventId = id,
                )
        }
}

enum class RunControlEvidence {
    Recorded,
    TargetSettled,
    Eligible,
    Unknown,
    Invalid,
}

/** Check all pending commands against one checkpoint without constructing a transcript. */
class RunControlObservation(private val checkpoint: HistoryCheckpoint) {
    private val facts = HistoryControlFacts(checkpoint)
    private val byId = checkpoint.rows.associateBy { it.id }

    /** Absence alone cannot confirm a write. Match the original command and target. */
    fun evidence(intent: RunControlIntent): RunControlEvidence {
        if (checkpoint.threadId != intent.threadId) return RunControlEvidence.Invalid
        val own = byId[intent.id]
        if (own != null) {
            val matches =
                when (intent.kind) {
                    RunControlKind.Interrupt ->
                        own.type == "control.interrupt" && own.runId == intent.targetId
                    RunControlKind.Revoke ->
                        own.type == "control.revoke" && own.revokesId == intent.targetId
                }
            return if (matches) RunControlEvidence.Recorded else RunControlEvidence.Invalid
        }
        return when (intent.kind) {
            RunControlKind.Interrupt ->
                when {
                    intent.targetId in facts.terminatedRunIds -> RunControlEvidence.TargetSettled
                    intent.targetId in facts.liveRunIds -> RunControlEvidence.Eligible
                    else -> RunControlEvidence.Unknown
                }
            RunControlKind.Revoke ->
                when {
                    intent.targetId in facts.replacedIds -> RunControlEvidence.TargetSettled
                    byId[intent.targetId]?.runId != null -> RunControlEvidence.TargetSettled
                    intent.targetId in facts.skippableAutomationIds -> RunControlEvidence.Eligible
                    else -> RunControlEvidence.Unknown
                }
        }
    }
}

/** Control readback uses event identities without re-decoding user documents on Main. */
internal class HistoryControlFacts(checkpoint: HistoryCheckpoint) {
    init {
        checkpoint.validate()
    }

    val replacedIds: Set<String> = checkpoint.rows.mapNotNullTo(hashSetOf()) { it.revokesId }
    val rows = checkpoint.rows.filter { it.id !in replacedIds }
    val terminatedRunIds: Set<String> =
        checkpoint.rows
            .asSequence()
            .filter { it.terminal || it.type == "control.interrupt" }
            .mapNotNullTo(hashSetOf()) { it.runId }
    val liveRunIds =
        rows
            .asSequence()
            .filterNot { it.type == "usage.recorded" || it.type == "control.interrupt" }
            .mapNotNull { it.runId }
            .filterNot { it in terminatedRunIds }
            .distinct()
            .toList()
    val pendingInputIds: Set<String>
    val skippableAutomationIds: Set<String>

    init {
        val pending = rows.filter {
            it.runId == null && (it.type == "input.prompt" || it.type == "input.automation")
        }
        pendingInputIds = pending.mapTo(mutableSetOf()) { it.id }
        // Replacements remain queued, but only the original trigger can be skipped.
        skippableAutomationIds =
            pending
                .filter { it.type == "input.automation" && it.revokesId == null }
                .mapTo(mutableSetOf()) { it.id }
    }
}
