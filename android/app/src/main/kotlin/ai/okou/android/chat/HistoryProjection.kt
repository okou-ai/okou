package ai.okou.android.chat

import ai.okou.android.api.generated.KnownRunFailureReason
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

enum class HistoryRole {
    User,
    Assistant,
    System,
}

enum class HistoryBlockKind {
    Text,
    Reference,
    Attachment,
    Unsupported,
    Error,
}

enum class HistoryExecution {
    Idle,
    Queued,
    Running,
    Completed,
    Failed,
    Cancelled,
}

data class HistoryBlock(
    val kind: HistoryBlockKind,
    val text: String,
    val title: String? = null,
    val attachment: ChatAttachmentReference? = null,
)

internal fun ChatAttachmentReference.historyBlock() =
    HistoryBlock(HistoryBlockKind.Attachment, "", filename, this)

data class HistoryMessage(
    val id: String,
    val runId: String?,
    val role: HistoryRole,
    val blocks: List<HistoryBlock>,
    val queued: Boolean = false,
    val rejected: Boolean = false,
    val status: String? = null,
    val failureReason: String? = null,
    val queueSequence: Long? = null,
    val queuedWorkflow: QueuedWorkflow? = null,
    val sourceSeqId: Long? = null,
    val occurredAtMillis: Long? = null,
    val trigger: HistoryTrigger? = null,
    val runModel: HistoryModelSelection? = null,
    val modelChange: HistoryModelChange? = null,
)

data class QueuedWorkflow(val name: String?, val triggerBrief: String?)

internal fun HistoryMessage.isDeliveredInput() =
    role == HistoryRole.User && runId != null && !rejected

internal fun HistoryMessage.continuesDisplayTurn(previousRunId: String?) =
    runId != null && runId == previousRunId && !isDeliveredInput()

internal fun HistoryMessage.hasReplyBody() =
    role == HistoryRole.Assistant &&
        blocks.any { it.kind != HistoryBlockKind.Text || it.text.isNotBlank() }

internal fun HistoryMessage.visibleInConversation() =
    when (status) {
        null,
        "run.completed" ->
            queued ||
                rejected ||
                trigger != null ||
                if (role == HistoryRole.Assistant) hasReplyBody() else blocks.isNotEmpty()
        else -> true
    }

@ConsistentCopyVisibility
data class HistoryTranscript
internal constructor(
    val messages: List<HistoryMessage>,
    val execution: HistoryExecution,
    val workSteps: Int,
    val activeRunId: String? = null,
    val persistedIds: Set<String> = emptySet(),
    val liveRunIds: List<String> = listOfNotNull(activeRunId),
    val terminatedRunIds: Set<String> = emptySet(),
    val pendingInputIds: Set<String> = emptySet(),
    val revocableInputIds: Set<String> = emptySet(),
    internal val resources: ChatResourceReferences? = null,
    internal val readBoundary: HistoryReadBoundary? = null,
    /** The latest completed user input, which keys the thread's recommended follow-up. */
    internal val followupKey: String? = null,
) {
    internal fun searchMessage(sequence: Long): HistoryMessage? = messages.firstOrNull {
        it.sourceSeqId == sequence && it.visibleInConversation() && it.id !in pendingInputIds
    }
}

internal fun HistoryTranscript.hasSettledInput(eventId: String) =
    eventId in persistedIds && eventId !in pendingInputIds

internal fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

internal data class HistoryControlFacts(
    val rows: List<HistoryEvent>,
    val liveRunIds: List<String>,
    val terminatedRunIds: Set<String>,
    val pendingInputIds: Set<String>,
    val revocableInputIds: Set<String>,
)

/** Control readback uses event identities without re-decoding user documents on Main. */
internal fun historyControlFacts(checkpoint: HistoryCheckpoint): HistoryControlFacts {
    val revoked = checkpoint.rows.mapNotNullTo(hashSetOf()) { it.revokesId }
    val rows = checkpoint.rows.filter { it.id !in revoked }
    val pending = rows.filter {
        it.runId == null && (it.type == "input.prompt" || it.type == "input.automation")
    }
    // The recall endpoint requires an original queue entry.
    val revocable = pending.filter { it.revokesId == null }
    val ended =
        checkpoint.rows
            .filter { it.terminal || it.type == "control.interrupt" }
            .mapNotNullTo(hashSetOf()) { it.runId }
    return HistoryControlFacts(
        rows,
        rows
            .asSequence()
            .filterNot { it.type == "usage.recorded" || it.type == "control.interrupt" }
            .mapNotNull { it.runId }
            .filterNot { it in ended }
            .distinct()
            .toList(),
        ended,
        pending.mapTo(mutableSetOf()) { it.id },
        revocable.mapTo(mutableSetOf()) { it.id },
    )
}

/** Project confirmed event facts, without reinterpreting unknown JSON as a text-only bubble. */
fun projectHistory(checkpoint: HistoryCheckpoint): HistoryTranscript {
    checkpoint.validate()
    val controls = historyControlFacts(checkpoint)
    val automationInputs =
        checkpoint.rows.filter { it.type == "input.automation" }.mapTo(hashSetOf()) { it.id }
    val rows = controls.rows
    val terminals = rows.filter { it.terminal }.mapNotNullTo(hashSetOf()) { it.runId }
    val interrupted =
        rows.filter { it.type == "control.interrupt" }.mapNotNullTo(hashSetOf()) { it.runId }
    val pending = controls.pendingInputIds
    // Manual prompts remain in the transcript; only automation occupies Web's queued groups.
    val queued = pending.intersect(automationInputs)
    // Match Web's transcript visibility without discarding the underlying confirmed rows.
    val visible = rows.filterNot {
        it.type == "control.revoke" ||
            it.type == "input.budget" ||
            it.type == "usage.recorded" ||
            (it.type == "run.cancelled" && it.runId in interrupted) ||
            (it.type == "input.rejected" && it.revokesId in automationInputs)
    }
    // Like Web, place an older run's late event with its run; queued inputs come last.
    val turns = linkedMapOf<String, MutableList<HistoryEvent>>()
    for (row in visible) turns
        .getOrPut(
            if (row.id in queued) "queued:${row.id}"
            else row.runId?.let { "run:$it" } ?: "event:${row.id}",
        ) {
            mutableListOf()
        }
        .add(row)
    val ordered =
        turns.values.filter { it.none { row -> row.id in queued } }.flatten() +
            visible.filter { it.id in queued }
    var previousModelRun: String? = null
    var previousModel: HistoryModelSelection? = null
    val messages = ordered.mapNotNull { row ->
        val blocks = mutableListOf<HistoryBlock>()
        var trigger: HistoryTrigger? = null
        var runModel: HistoryModelSelection? = null
        var modelChange: HistoryModelChange? = null
        var queuedWorkflow: QueuedWorkflow? = null
        val legacyReason =
            if (row.type == "output.error") row.outputError?.let(::legacyFailureReason) else null
        val role =
            when (row.type) {
                "input.prompt",
                "input.rejected",
                "input.automation" -> {
                    val document = row.userMessage
                    val parts = document.messageParts()
                    if (row.runId != null && row.type != "input.rejected") {
                        runModel = historyModelSelection(parts)
                        if (row.runId != previousModelRun) {
                            modelChange = historyModelChange(previousModel, runModel)
                            previousModelRun = row.runId
                            previousModel = runModel
                        }
                    }
                    val automation = row.type == "input.automation"
                    if (
                        automation &&
                            (document == null || document === JsonNull) &&
                            row.id !in queued
                    )
                        return@mapNotNull null
                    val workflow = parts?.firstNotNullOfOrNull { value ->
                        (value as? JsonObject)?.takeIf { it.text("type") == "automation" }
                    }
                    if (!automation || (document != null && document !== JsonNull))
                        blocks.addAll(userBlocks(document, parts))
                    if (row.id in queued)
                        queuedWorkflow =
                            QueuedWorkflow(
                                workflow?.text("workflowName"),
                                workflow?.text("automationBrief"),
                            )
                    if (row.runId != null && row.type != "input.rejected")
                        trigger = historyTrigger(parts, workflow, automation, blocks)
                    row.inputError?.let { blocks.add(HistoryBlock(HistoryBlockKind.Error, it)) }
                    HistoryRole.User
                }
                "output.message" -> {
                    row.content?.let { blocks.add(HistoryBlock(HistoryBlockKind.Text, it)) }
                        ?: blocks.add(
                            HistoryBlock(HistoryBlockKind.Unsupported, row.archiveJson()),
                        )
                    HistoryRole.Assistant
                }
                "run.failed" -> HistoryRole.System
                "output.error" -> {
                    if (legacyReason != KnownRunFailureReason.SAFETY_POLICY_REFUSAL) {
                        row.content
                            ?.takeIf { it.isNotBlank() }
                            ?.let {
                                blocks.add(HistoryBlock(HistoryBlockKind.Text, it))
                            }
                    }
                    if (legacyReason == null)
                        row.outputError?.let {
                            blocks.add(HistoryBlock(HistoryBlockKind.Error, it))
                        }
                    HistoryRole.System
                }
                "run.cancelled",
                "control.interrupt" -> {
                    if (row.type == "control.interrupt" && row.runId == null) return@mapNotNull null
                    HistoryRole.Assistant
                }
                "run.completed" -> {
                    row.content?.let { blocks.add(HistoryBlock(HistoryBlockKind.Text, it)) }
                    HistoryRole.Assistant
                }
                // Retained history only. Recommendations come from the follow-up endpoint.
                "output.followups" -> {
                    if (row.content == null) return@mapNotNull null
                    HistoryRole.System
                }
                else -> return@mapNotNull null
            }
        HistoryMessage(
            row.id,
            row.runId,
            role,
            blocks,
            row.id in queued,
            row.type == "input.rejected",
            if (row.type == "control.interrupt") "run.cancelled"
            else row.type.takeIf { row.terminal || it == "output.error" },
            if (row.type == "run.failed") row.failureReason else legacyReason?.wireValue,
            queueSequence = row.seqId.takeIf { row.id in pending },
            queuedWorkflow = queuedWorkflow,
            sourceSeqId = row.seqId,
            occurredAtMillis =
                if (
                    role == HistoryRole.User && row.runId != null ||
                        row.terminal ||
                        row.type == "control.interrupt"
                )
                    row.timeMillis()
                else null,
            trigger = trigger,
            runModel = runModel,
            modelChange = modelChange,
        )
    }
    val endedRuns = terminals + interrupted
    val running = historyIsRunning(rows, endedRuns)
    // Web selects the last distinct live run, independently of the overall run indicator.
    val liveRunIds = controls.liveRunIds
    val execution =
        when {
            running -> HistoryExecution.Running
            pending.isNotEmpty() -> HistoryExecution.Queued
            else ->
                // A late event from an older run stays with that turn, including in this summary.
                when (
                    messages
                        .lastOrNull {
                            it.status == "run.completed" ||
                                it.status == "run.failed" ||
                                it.status == "run.cancelled"
                        }
                        ?.status
                ) {
                    "run.completed" -> HistoryExecution.Completed
                    "run.failed" -> HistoryExecution.Failed
                    "run.cancelled" -> HistoryExecution.Cancelled
                    else -> HistoryExecution.Idle
                }
        }
    return HistoryTranscript(
        messages,
        execution,
        rows.count { it.type == "output.message" },
        liveRunIds.lastOrNull(),
        checkpoint.rows.flatMapTo(hashSetOf()) { listOfNotNull(it.id, it.revokesId) },
        liveRunIds,
        controls.terminatedRunIds,
        pending,
        controls.revocableInputIds,
        chatResourceReferences(checkpoint.rows),
        historyReadBoundary(checkpoint.rows),
        latestCompletedInputId(visible.filter { it.id !in queued }, rows),
    )
}

/** The event fixes the server's sequence prefix. The watermark covers that same prefix locally. */
internal data class HistoryReadBoundary(val eventId: String, val seqId: Long, val watermark: String)

private fun historyReadBoundary(rows: List<HistoryEvent>): HistoryReadBoundary? {
    var terminal: HistoryEvent? = null
    var watermark: String? = null
    for (row in rows) {
        if (!row.terminal) continue
        // The history and indicator endpoints use the same fixed-width UTC timestamps.
        val at = row.terminalReadAt ?: return null
        terminal = row
        if (watermark == null || at > watermark) watermark = at
    }
    return if (terminal != null && watermark != null)
        HistoryReadBoundary(terminal.id, terminal.seqId, watermark)
    else null
}

/**
 * The follow-up key shared with Web and the server: the latest visible user input, once its run
 * completed. Queued automation has not started a turn, so it does not replace that input. A newer
 * rejected or run-less input means the latest input has no completed turn.
 */
private fun latestCompletedInputId(visible: List<HistoryEvent>, rows: List<HistoryEvent>): String? {
    val input =
        visible.lastOrNull {
            it.type == "input.prompt" ||
                it.type == "input.automation" ||
                it.type == "input.rejected"
        } ?: return null
    val runId = input.runId?.takeIf { input.type != "input.rejected" } ?: return null
    return input.id.takeIf { rows.any { it.type == "run.completed" && it.runId == runId } }
}

/** Match Web's run indicator: old activity cannot revive a newer terminal's settled state. */
private fun historyIsRunning(rows: List<HistoryEvent>, endedRuns: Set<String>): Boolean {
    val starts = mutableMapOf<String, Int>()
    var newestLiveStart: Int? = null
    for ((index, row) in rows.withIndex()) {
        if (row.type != "input.prompt" && row.type != "input.rejected") continue
        val run = row.runId ?: continue
        val start = starts.getOrPut(run) { index }
        if (run !in endedRuns) newestLiveStart = maxOf(newestLiveStart ?: start, start)
    }
    for (row in rows.asReversed()) {
        // An interrupt's raw runId is its target, not ownership of new activity.
        if (row.type == "usage.recorded" || row.type == "control.interrupt") continue
        if (row.terminal) {
            val start = starts[row.runId] ?: return false
            return newestLiveStart?.let { it > start } == true
        }
        if (row.runId != null && row.runId !in endedRuns) return true
        if (row.runId == null && (row.type == "output.message" || row.type == "output.error"))
            return false
    }
    return false
}

internal fun JsonElement?.messageParts(): JsonArray? {
    val document = this as? JsonObject ?: return null
    return (document["parts"] as? JsonArray)?.takeIf {
        (document["version"] as? JsonPrimitive)?.intOrNull == 1
    }
}

private fun userBlocks(value: JsonElement?, parts: JsonArray?): List<HistoryBlock> {
    if (parts.isNullOrEmpty())
        return listOf(HistoryBlock(HistoryBlockKind.Unsupported, value.toString()))
    return parts.flatMap { part ->
        val objectPart = part as? JsonObject
        when (objectPart?.text("type")) {
            "text" ->
                objectPart.text("text")?.let { HistoryBlock(HistoryBlockKind.Text, it) }
                    ?: HistoryBlock(HistoryBlockKind.Unsupported, part.toString())
            "model",
            "additional_info",
            "source",
            "automation" -> null
            "chat_thread" ->
                objectPart.reference("titleSnapshot").takeUnless {
                    objectPart.chatResourceOrigin() is ChatResourceOrigin.Forwarded
                }
            "template" -> objectPart.reference("titleSnapshot")
            "artifact" -> objectPart.artifactReference()
            "project" -> objectPart.reference("nameSnapshot")
            "file" -> {
                val id = objectPart.text("fileId")
                val name = objectPart.text("filenameSnapshot")
                val type = objectPart.text("contentType")
                if (id.isNullOrBlank() || name.isNullOrBlank() || type.isNullOrBlank())
                    objectPart.reference("filenameSnapshot")
                else ChatAttachmentReference(id, name, type).historyBlock()
            }
            "feedback" -> objectPart.reference("quote")
            "attachment",
            "image",
            "annotation" -> objectPart.reference()
            else -> HistoryBlock(HistoryBlockKind.Unsupported, part.toString())
        }.let { block ->
            buildList {
                if (block != null) add(block)
                if (objectPart?.text("type") == "feedback") {
                    for (note in (objectPart["note"] as? JsonArray).orEmpty()) {
                        val fields = note as? JsonObject ?: continue
                        if (fields.stringField("type") == "artifact")
                            add(fields.artifactReference())
                    }
                }
            }
        }
    }
}

private val artifactCatalogId =
    Regex(
        "(?:[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}|" +
            "00000000-0000-0000-0000-000000000000|ffffffff-ffff-ffff-ffff-ffffffffffff)",
        RegexOption.IGNORE_CASE,
    )

private fun JsonObject.artifactReference(): HistoryBlock {
    val id = stringField("artifactId")
    val title = stringField("titleSnapshot")
    return if (
        keys == setOf("type", "artifactId", "titleSnapshot") &&
            id != null &&
            artifactCatalogId.matches(id) &&
            !title.isNullOrEmpty()
    )
        reference("titleSnapshot")
    else HistoryBlock(HistoryBlockKind.Unsupported, toString())
}

private fun JsonObject.reference(titleKey: String? = null) =
    HistoryBlock(HistoryBlockKind.Reference, toString(), titleKey?.let { text(it) })
