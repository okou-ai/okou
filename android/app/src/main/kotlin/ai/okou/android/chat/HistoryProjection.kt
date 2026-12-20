package ai.okou.android.chat

import ai.okou.android.api.generated.KnownRunFailureReason
import java.util.Locale
import kotlinx.serialization.json.Json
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
    Feedback,
    QuestionAnswer,
    WorkflowRecap,
    Voice,
    Attachment,
    Unsupported,
    Error,
}

enum class HistoryInlineReference {
    Title,
    Workspace,
}

sealed interface HistoryFeedbackSource {
    data object Reply : HistoryFeedbackSource

    data class Suggestion(val suggestionId: String) : HistoryFeedbackSource

    data class Mail(val id: String, val status: MailStatus, val sentId: String? = null) :
        HistoryFeedbackSource {
        enum class MailStatus {
            Draft,
            Sent,
        }
    }

    data class Artifact(val fileId: String, val filename: String, val artifactId: String? = null) :
        HistoryFeedbackSource
}

data class HistoryFeedback(
    val quote: String,
    val source: HistoryFeedbackSource = HistoryFeedbackSource.Reply,
    val note: List<HistoryBlock> = emptyList(),
    val suggestionTitle: String? = null,
    val suggestionRationale: String? = null,
    val forwardedChatTitle: String? = null,
) {
    val displayQuote: String
        get() = if (source is HistoryFeedbackSource.Suggestion) sharedQuote else quote

    internal val sharedQuote: String
        get() =
            if (suggestionTitle != null) {
                val rationale = suggestionRationale?.takeIf { it.isNotBlank() }
                if (rationale != null) "$suggestionTitle\n$rationale" else suggestionTitle
            } else quote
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
    val inlineReference: HistoryInlineReference? = null,
    val feedback: HistoryFeedback? = null,
    val questionAnswer: HistoryQuestionAnswer? = null,
    internal val annotatedFileId: String? = null,
    internal val voiceClipIds: List<String> = emptyList(),
    val workflowRecap: HistoryWorkflowRecap? = null,
) {
    init {
        require(kind != HistoryBlockKind.Feedback || feedback != null) {
            "Feedback blocks require a HistoryFeedback payload"
        }
        require(kind != HistoryBlockKind.QuestionAnswer || questionAnswer != null) {
            "QuestionAnswer blocks require a HistoryQuestionAnswer payload"
        }
        require(kind != HistoryBlockKind.WorkflowRecap || workflowRecap != null)
    }
}

internal fun ChatAttachmentReference.historyBlock(annotatedFileId: String? = null) =
    HistoryBlock(HistoryBlockKind.Attachment, "", filename, this, annotatedFileId = annotatedFileId)

data class HistoryMessage(
    val id: String,
    val runId: String?,
    val role: HistoryRole,
    val blocks: List<HistoryBlock>,
    val queued: Boolean = false,
    val rejected: Boolean = false,
    val status: String? = null,
    val failureReason: String? = null,
    val queuedWorkflow: QueuedWorkflow? = null,
    val sourceSeqId: Long? = null,
    val occurredAtMillis: Long? = null,
    val trigger: HistoryTrigger? = null,
    val runModel: HistoryModelSelection? = null,
    val modelChange: HistoryModelChange? = null,
    internal val inputOriginId: String? = null,
    val streaming: Boolean = false,
    internal val replyAnchorId: String? = null,
)

data class QueuedWorkflow(val name: String?, val triggerBrief: String?)

internal fun HistoryMessage.isDeliveredInput() =
    role == HistoryRole.User && runId != null && !rejected

internal fun HistoryMessage.isUnclaimedPrompt() =
    role == HistoryRole.User && runId == null && !rejected && !queued

internal fun HistoryMessage.startsDisplayTurn() = isUnclaimedPrompt() || isDeliveredInput()

internal fun HistoryMessage.continuesDisplayTurn(previousRunId: String?) =
    runId != null && runId == previousRunId && !isDeliveredInput()

internal fun HistoryMessage.hasReplyBody() =
    role == HistoryRole.Assistant &&
        blocks.any { it.kind != HistoryBlockKind.Text || it.text.isNotBlank() }

internal val HistoryMessage.isWorkflowRecap: Boolean
    get() = blocks.singleOrNull()?.kind == HistoryBlockKind.WorkflowRecap

internal fun HistoryMessage.hasCopyableReplyText(): Boolean =
    isWorkflowRecap || blocks.any { it.kind == HistoryBlockKind.Text && it.text.isNotBlank() }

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
    // A replacement automation is visible in the queue even when it cannot be skipped.
    internal val queuedAutomationIds: Set<String> = emptySet(),
    val skippableAutomationIds: Set<String> = emptySet(),
    internal val resources: ChatResourceReferences? = null,
    internal val readBoundary: HistoryReadBoundary? = null,
    /** The latest completed user input, which keys the thread's recommended follow-up. */
    internal val followupKey: String? = null,
    internal val inputReceipts: Map<String, FollowupDelivery> = emptyMap(),
    internal val optionsSelections: Map<String, ChatOptionsSelection> = emptyMap(),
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
    val skippableAutomationIds: Set<String>,
)

/** Control readback uses event identities without re-decoding user documents on Main. */
internal fun historyControlFacts(checkpoint: HistoryCheckpoint): HistoryControlFacts {
    val revoked = checkpoint.rows.mapNotNullTo(hashSetOf()) { it.revokesId }
    val rows = checkpoint.rows.filter { it.id !in revoked }
    val pending = rows.filter {
        it.runId == null && (it.type == "input.prompt" || it.type == "input.automation")
    }
    // Skip applies to the original automation trigger in the server queue.
    val skippable = pending.filter { it.type == "input.automation" && it.revokesId == null }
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
        skippable.mapTo(mutableSetOf()) { it.id },
    )
}

/** Project confirmed event facts, without reinterpreting unknown JSON as a text-only bubble. */
fun projectHistory(checkpoint: HistoryCheckpoint): HistoryTranscript {
    checkpoint.validate()
    val controls = historyControlFacts(checkpoint)
    val automationInputs =
        checkpoint.rows.filter { it.type == "input.automation" }.mapTo(hashSetOf()) { it.id }
    // Capture the optimistic row's identity and timing before filtering replaced inputs.
    val promptOrigins = mutableMapOf<String, HistoryEvent>()
    val inputReceipts = mutableMapOf<String, FollowupDelivery>()
    val optionsSelections = mutableMapOf<String, ChatOptionsSelection>()
    for (row in checkpoint.rows) {
        if (row.type == "input.prompt" || row.type == "input.rejected") {
            promptOrigins[row.id] = row.revokesId?.let(promptOrigins::get) ?: row
        }
        if (row.type == "input.prompt") {
            inputReceipts[row.id.lowercase(Locale.ROOT)] = FollowupDelivery.Sent
            extractOptionsSelection(row, promptOrigins[row.id])?.let { selection ->
                optionsSelections[selection.requestId] = selection
            }
        }
        // Even when the original input is outside the page, its replacement
        // identifies the exact request that settled.
        val original = row.revokesId?.lowercase(Locale.ROOT) ?: continue
        inputReceipts[original] =
            when (row.type) {
                "input.prompt" -> FollowupDelivery.Sent
                "input.rejected" -> {
                    optionsSelections.remove(original)
                    FollowupDelivery.Rejected
                }
                "control.revoke" -> {
                    optionsSelections.remove(original)
                    FollowupDelivery.Revoked
                }
                else -> continue
            }
    }
    val rows = controls.rows
    val terminals = rows.filter { it.terminal }.mapNotNullTo(hashSetOf()) { it.runId }
    val interrupted =
        rows.filter { it.type == "control.interrupt" }.mapNotNullTo(hashSetOf()) { it.runId }
    val pending = controls.pendingInputIds
    // Manual prompts remain in the transcript; only automation occupies Web's queued groups.
    val queued = pending.intersect(automationInputs).ifEmpty { emptySet() }
    // A steer starts another display turn but does not start another run.
    val latestRecaps = mutableMapOf<Pair<String, String>, String>()
    val visible = rows.filter { row ->
        val workflowId = row.workflowRecap?.workflowId
        if (workflowId != null) row.runId?.let { latestRecaps[it to workflowId] = row.id }
        when (row.type) {
            "control.revoke",
            "input.budget",
            "usage.recorded" -> false
            "run.cancelled" -> row.runId !in interrupted
            "input.rejected" -> row.revokesId !in automationInputs
            else -> true
        }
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
    var runStartedAt: Long? = null
    var skippedSave: HistoryEvent? = null
    val messages = ordered.mapNotNull { row ->
        val blocks = mutableListOf<HistoryBlock>()
        var trigger: HistoryTrigger? = null
        var runModel: HistoryModelSelection? = null
        var modelChange: HistoryModelChange? = null
        var queuedWorkflow: QueuedWorkflow? = null
        val origin = promptOrigins[row.id]?.takeUnless { it === row }
        var occurredAtMillis: Long? = null
        val legacyReason =
            if (row.type == "output.error") row.outputError?.let(::legacyFailureReason) else null
        val role =
            when (row.type) {
                "input.prompt",
                "input.rejected",
                "input.automation" -> {
                    val document = row.userMessage
                    val parts = document.messageParts()
                    if (row.type == "input.prompt" || row.runId != null)
                        occurredAtMillis = row.timeMillis()
                    if (row.runId != null && row.type != "input.rejected") {
                        runModel = historyModelSelection(parts)
                        if (row.runId != previousModelRun) {
                            modelChange = historyModelChange(previousModel, runModel)
                            previousModelRun = row.runId
                            previousModel = runModel
                            runStartedAt = occurredAtMillis
                        } else if (row.type == "input.prompt" && origin != null) {
                            // A steer splits work at submission time, within its Run.
                            val runStart = runStartedAt
                            val submittedAt = origin.timeMillis()
                            if (runStart != null && submittedAt != null)
                                occurredAtMillis = maxOf(runStart, submittedAt)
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
                    HistoryRole.User
                }
                "output.message" -> {
                    val recap = row.workflowRecap
                    val runId = row.runId
                    if (recap != null) {
                        if (
                            runId != null &&
                                recap.workflowId != null &&
                                latestRecaps[runId to recap.workflowId] != row.id
                        ) {
                            if (skippedSave?.runId != runId) skippedSave = row
                            return@mapNotNull null
                        }
                        blocks.add(
                            HistoryBlock(
                                HistoryBlockKind.WorkflowRecap,
                                recap.plainText(),
                                workflowRecap = recap,
                            ),
                        )
                    } else if (row.content != null) {
                        blocks.add(HistoryBlock(HistoryBlockKind.Text, row.content))
                    } else blocks.add(HistoryBlock(HistoryBlockKind.Unsupported, row.archiveJson()))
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
                else -> return@mapNotNull null
            }
        val message =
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
                queuedWorkflow = queuedWorkflow,
                sourceSeqId = row.seqId,
                occurredAtMillis =
                    if (row.terminal || row.type == "control.interrupt") row.timeMillis()
                    else occurredAtMillis,
                trigger = trigger,
                runModel = runModel,
                modelChange = modelChange,
                inputOriginId = origin?.id,
            )
        // Keep the original list anchor when the first save disappears, only within its turn.
        val skipped = skippedSave ?: return@mapNotNull message
        if (!message.continuesDisplayTurn(skipped.runId)) skippedSave = null
        else if (message.hasReplyBody()) {
            skippedSave = null
            return@mapNotNull message.copy(replyAnchorId = skipped.id)
        }
        message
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
        pendingInputIds = pending,
        queuedAutomationIds = queued,
        skippableAutomationIds = controls.skippableAutomationIds,
        chatResourceReferences(checkpoint.rows),
        historyReadBoundary(checkpoint.rows),
        latestCompletedInputId(visible.filter { it.id !in queued }, rows),
        inputReceipts,
        optionsSelections,
    )
}

private fun extractOptionsSelection(
    row: HistoryEvent,
    origin: HistoryEvent?,
): ChatOptionsSelection? {
    val text =
        row.userMessage
            .messageParts()
            ?.mapNotNull { part ->
                val obj = part as? JsonObject ?: return@mapNotNull null
                if (obj.stringField("type") == "text") obj.stringField("text") else null
            }
            ?.joinToString("\n")
            ?.takeIf { it.isNotEmpty() } ?: return null
    if ("```json\n" !in text || "\"optionId\"" !in text) return null
    val candidates = listOfNotNull(row.id, row.revokesId, origin?.id)
    return candidates.firstNotNullOfOrNull { candidate ->
        parseChatOptionsSelectionMessage(text, candidate)
    }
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

internal fun projectUserMessageBlocks(
    document: JsonElement?,
    attachments: List<ChatAttachmentReference> = emptyList(),
): List<HistoryBlock> {
    val projected = userBlocks(document, document.messageParts())
    if (attachments.isEmpty()) return projected
    val existingIds = projected.mapNotNullTo(hashSetOf()) { it.attachment?.id }
    val missing = attachments.filter { it.id !in existingIds }
    return if (missing.isEmpty()) projected else projected + missing.map { it.historyBlock() }
}

internal fun HistoryBlock.isInlineUserContent(): Boolean =
    kind == HistoryBlockKind.Text || kind == HistoryBlockKind.Reference && inlineReference != null

internal fun HistoryBlock.isAttachmentBlock(): Boolean {
    if (kind == HistoryBlockKind.Attachment) return true
    if (kind != HistoryBlockKind.Reference) return false
    val part = Json.parseToJsonElement(text) as? JsonObject
    return when (part?.text("type")) {
        "attachment",
        "file",
        "image" -> true
        else -> false
    }
}

internal fun List<HistoryBlock>.userSummaryText(): String {
    val segments = mutableListOf<String>()
    val attachmentTitles = mutableListOf<String>()
    val inline = StringBuilder()

    fun flushInline() {
        if (inline.isNotEmpty()) {
            val text = inline.toString()
            if (text.isNotBlank()) segments += text
            inline.clear()
        }
    }

    for (block in this) {
        when {
            block.kind == HistoryBlockKind.Attachment ->
                block.title?.takeIf { it.isNotBlank() }?.let { attachmentTitles += it }
            block.isInlineUserContent() ->
                inline.append(
                    if (block.kind == HistoryBlockKind.Text) block.text else block.title.orEmpty(),
                )
            block.kind == HistoryBlockKind.Feedback -> {
                flushInline()
                val feedback = checkNotNull(block.feedback)
                if (feedback.displayQuote.isNotBlank()) segments += feedback.displayQuote
                val noteText = feedback.note.userSummaryText()
                if (noteText.isNotBlank()) segments += noteText
            }
            block.kind == HistoryBlockKind.QuestionAnswer -> {
                flushInline()
                if (block.text.isNotBlank()) segments += block.text
            }
            block.kind == HistoryBlockKind.Reference -> {
                flushInline()
                block.title?.takeIf { it.isNotBlank() }?.let { segments += it }
            }
            else -> flushInline()
        }
    }
    flushInline()
    segments += attachmentTitles
    return segments.joinToString("\n")
}

private fun userBlocks(value: JsonElement?, parts: JsonArray?): List<HistoryBlock> {
    if (parts.isNullOrEmpty())
        return listOf(HistoryBlock(HistoryBlockKind.Unsupported, value.toString()))
    val forwardedChatTitle = parts.firstNotNullOfOrNull { element ->
        val obj = element as? JsonObject ?: return@firstNotNullOfOrNull null
        obj.stringField("titleSnapshot")?.takeIf {
            it.isNotBlank() && obj.chatResourceOrigin() is ChatResourceOrigin.Forwarded
        }
    }
    return buildList {
        // The snapshot removes files and run references before pairing suggestion context.
        var previousPublicIndex = -1
        for ((index, part) in parts.withIndex()) {
            val objectPart = part as? JsonObject
            val block =
                when (objectPart?.stringField("type")) {
                    "chat_fork",
                    "chat_thread" -> part.inlineUserBlock() ?: continue
                    "voice" ->
                        objectPart.voiceClipIds()?.let { ids ->
                            HistoryBlock(HistoryBlockKind.Voice, "", voiceClipIds = ids)
                        } ?: HistoryBlock(HistoryBlockKind.Unsupported, "")
                    "file" -> {
                        add(objectPart.fileBlock())
                        continue
                    }
                    "feedback" ->
                        objectPart.feedbackBlock(
                            suggestion =
                                readSuggestionContext(parts.getOrNull(previousPublicIndex)),
                            adjacent = previousPublicIndex == index - 1,
                            forwardedChatTitle = forwardedChatTitle,
                        )
                    "text" -> {
                        val text = objectPart.stringField("text")
                        val answer = text?.let {
                            readChatQuestionAnswer(parts.getOrNull(index - 1), it)
                        }
                        if (answer != null) {
                            HistoryBlock(
                                kind = HistoryBlockKind.QuestionAnswer,
                                text = text,
                                questionAnswer = answer,
                            )
                        } else {
                            part.inlineUserBlock()
                        }
                    }
                    "attachment",
                    "image",
                    "annotation" -> objectPart.reference()
                    else -> part.inlineUserBlock()
                }
            if (block != null) add(block)
            previousPublicIndex = index
        }
    }
}

private fun JsonObject.fileBlock(): HistoryBlock {
    val id = stringField("fileId")
    val name = stringField("filenameSnapshot")
    val mime = stringField("contentType")
    val annotatedId = stringField("annotatedFileId")
    if (
        id.isNullOrBlank() ||
            name.isNullOrBlank() ||
            mime.isNullOrBlank() ||
            ("annotatedFileId" in this && annotatedId.isNullOrBlank())
    )
        return reference("filenameSnapshot")
    return ChatAttachmentReference(id, name, mime).historyBlock(annotatedId)
}

private const val SuggestionContextPrefix = "Okou suggestion context v1:\n"

private val suggestionContextKeys =
    setOf(
        "suggestionId",
        "draftId",
        "optionId",
        "titleSnapshot",
        "rationaleSnapshot",
        "contextVersion",
        "attachmentIds",
    )

private data class ParsedSuggestionContext(
    val suggestionId: String,
    val titleSnapshot: String,
    val rationaleSnapshot: String,
)

// The public schemas count Unicode code points. Most strings fit without a second pass.
internal fun String.hasAtMostCodePoints(limit: Int): Boolean =
    length <= limit || codePointCount(0, length) <= limit

private fun readSuggestionContext(part: JsonElement?): ParsedSuggestionContext? {
    val objectPart = part as? JsonObject ?: return null
    if (
        objectPart.keys != setOf("type", "text") ||
            objectPart.stringField("type") != "additional_info"
    )
        return null
    val rawText = objectPart.stringField("text") ?: return null
    if (!rawText.startsWith(SuggestionContextPrefix)) return null
    val parsed =
        try {
            Json.parseToJsonElement(rawText.removePrefix(SuggestionContextPrefix))
        } catch (_: Exception) {
            return null
        }
            as? JsonObject ?: return null
    if (parsed.keys != suggestionContextKeys) return null
    val suggestionId = parsed.stringField("suggestionId")?.takeIf(::isStrictUuid) ?: return null
    if (!isStrictUuid(parsed.stringField("draftId"))) return null
    if (parsed.stringField("optionId") != "custom") return null
    val title =
        parsed.stringField("titleSnapshot")?.takeIf {
            it.isNotEmpty() && it.hasAtMostCodePoints(120)
        } ?: return null
    val rationale =
        parsed.stringField("rationaleSnapshot")?.takeIf { it.hasAtMostCodePoints(200) }
            ?: return null
    if (parsed.stringField("contextVersion").isNullOrEmpty()) return null
    val attachmentIds = parsed["attachmentIds"] as? JsonArray ?: return null
    val hasInvalidAttachment = attachmentIds.any { element ->
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content.isNullOrEmpty()
    }
    if (hasInvalidAttachment) return null
    return ParsedSuggestionContext(suggestionId, title, rationale)
}

private val mailFeedbackSourceKeys = setOf("type", "id", "status", "sentId")

private val artifactFeedbackSourceKeys = setOf("type", "fileId", "filenameSnapshot", "artifactId")

private fun parseFeedbackSource(raw: JsonElement): HistoryFeedbackSource? {
    val obj = raw as? JsonObject ?: return null
    return when (obj.stringField("type")) {
        "mail" -> {
            if (!mailFeedbackSourceKeys.containsAll(obj.keys)) return null
            val id = obj.stringField("id")?.takeIf { it.isNotEmpty() } ?: return null
            val status =
                when (obj.stringField("status")) {
                    "draft" -> HistoryFeedbackSource.Mail.MailStatus.Draft
                    "sent" -> HistoryFeedbackSource.Mail.MailStatus.Sent
                    else -> return null
                }
            val sentId =
                if ("sentId" in obj)
                    obj.stringField("sentId")?.takeIf { it.isNotEmpty() } ?: return null
                else null
            HistoryFeedbackSource.Mail(id, status, sentId)
        }
        "artifact" -> {
            if (!artifactFeedbackSourceKeys.containsAll(obj.keys)) return null
            val fileId = obj.stringField("fileId")?.takeIf { it.isNotEmpty() } ?: return null
            val filename =
                obj.stringField("filenameSnapshot")?.takeIf { it.isNotEmpty() } ?: return null
            val artifactId =
                if ("artifactId" in obj)
                    obj.stringField("artifactId")?.takeIf { it.isNotEmpty() } ?: return null
                else null
            HistoryFeedbackSource.Artifact(fileId, filename, artifactId)
        }
        else -> null
    }
}

private fun JsonObject.feedbackBlock(
    suggestion: ParsedSuggestionContext?,
    adjacent: Boolean,
    forwardedChatTitle: String?,
): HistoryBlock {
    val quote =
        stringField("quote")?.takeIf { it.isNotEmpty() }
            ?: return HistoryBlock(HistoryBlockKind.Unsupported, toString())
    val rawNote =
        get("note") as? JsonArray ?: return HistoryBlock(HistoryBlockKind.Unsupported, toString())
    val parsedSource =
        if ("source" in this)
            parseFeedbackSource(getValue("source"))
                ?: return HistoryBlock(HistoryBlockKind.Unsupported, toString())
        else HistoryFeedbackSource.Reply
    val source =
        if (suggestion != null && adjacent)
            HistoryFeedbackSource.Suggestion(suggestion.suggestionId)
        else parsedSource
    val note = rawNote.mapNotNull { it.inlineUserBlock() }
    val feedback =
        HistoryFeedback(
            quote = quote,
            source = source,
            note = note,
            suggestionTitle = suggestion?.titleSnapshot,
            suggestionRationale = suggestion?.rationaleSnapshot,
            forwardedChatTitle =
                forwardedChatTitle.takeIf {
                    source !is HistoryFeedbackSource.Suggestion &&
                        source !is HistoryFeedbackSource.Artifact
                },
        )
    return HistoryBlock(
        kind = HistoryBlockKind.Feedback,
        text = toString(),
        title = feedback.displayQuote,
        feedback = feedback,
    )
}

// The public projection uses the same inline text in prompts and feedback notes.
private fun JsonElement.inlineUserBlock(): HistoryBlock? {
    val fields = this as? JsonObject
    return when (fields?.stringField("type")) {
        "model",
        "additional_info",
        "source",
        "automation" -> null
        "chat_fork" ->
            if (fields.chatResourceOrigin() != null) null
            else HistoryBlock(HistoryBlockKind.Unsupported, fields.toString())
        "text" ->
            fields.stringField("text")?.let { HistoryBlock(HistoryBlockKind.Text, it) }
                ?: HistoryBlock(HistoryBlockKind.Unsupported, fields.toString())
        "artifact" -> fields.artifactReference()
        "chat_thread" -> if ("runId" in fields) null else fields.inlineReference("titleSnapshot")
        "project" -> fields.inlineReference("nameSnapshot")
        "template" -> fields.inlineReference("titleSnapshot")
        "workspace_file",
        "workspace_skill" -> fields.workspaceReference()
        else -> HistoryBlock(HistoryBlockKind.Unsupported, toString())
    }
}

private fun JsonObject.workspaceReference(): HistoryBlock {
    val workspaceId = stringField("workspaceId")
    val path = stringField("path")
    val name = stringField("name")?.trim(Char::isWebWhitespace)
    val label =
        when {
            !isStrictUuid(workspaceId) || path.isNullOrEmpty() -> null
            stringField("type") == "workspace_file" ->
                if (
                    size == 4 &&
                        path.hasAtMostCodePoints(4096) &&
                        stringField("entryKind") in listOf("file", "directory")
                )
                    "@$path"
                else null
            size == 5 &&
                path.hasAtMostCodePoints(2048) &&
                !name.isNullOrEmpty() &&
                name.hasAtMostCodePoints(120) &&
                stringField("scope") in listOf("workspace", "personal") -> "/$name"
            else -> null
        }
    return if (label == null) HistoryBlock(HistoryBlockKind.Unsupported, toString())
    else
        HistoryBlock(
            HistoryBlockKind.Reference,
            toString(),
            label,
            inlineReference = HistoryInlineReference.Workspace,
        )
}

private fun JsonObject.artifactReference(): HistoryBlock {
    val id = stringField("artifactId")
    val title = stringField("titleSnapshot")
    return if (
        keys == setOf("type", "artifactId", "titleSnapshot") &&
            isStrictUuid(id) &&
            !title.isNullOrEmpty()
    )
        inlineReference("titleSnapshot")
    else HistoryBlock(HistoryBlockKind.Unsupported, toString())
}

private fun JsonObject.inlineReference(titleKey: String): HistoryBlock {
    val title = stringField(titleKey)?.takeIf { it.isNotEmpty() }
    return HistoryBlock(
        HistoryBlockKind.Reference,
        toString(),
        title,
        inlineReference = title?.let { HistoryInlineReference.Title },
    )
}

private fun JsonObject.reference(titleKey: String? = null) =
    HistoryBlock(
        HistoryBlockKind.Reference,
        toString(),
        titleKey?.let { stringField(it)?.takeIf(String::isNotBlank) },
    )
