package ai.okou.android.chat

import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant12
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant9
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3
import java.io.File
import kotlin.time.Duration.Companion.days
import kotlin.time.TimeMark
import kotlinx.serialization.Required
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

const val CURRENT_COMPOSER_JOURNAL_FORMAT = 5

/** A pending operation is a frozen request, independent of the next editable draft. */
@Serializable
data class PendingText(
    val eventId: String,
    val threadId: String,
    val create: CreateThreadRequest?,
    val send: SendRequestVariant1,
    val stage: TextStage,
    @Transient val started: TimeMark? = null,
    @Transient val attachmentReferences: List<ChatAttachmentReference> = emptyList(),
    @Transient val attachmentFiles: Map<String, File> = emptyMap(),
    val firstInput: PendingFirstInput? = null,
    val directionDispatchAtMillis: Long? = null,
    @Transient internal val retryAt: TimeMark? = null,
) {
    internal val resumesWithConnection: Boolean
        get() = started != null || firstInput != null

    internal val resolvedAttachments: List<ChatAttachmentReference> by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            attachmentReferences.ifEmpty {
                firstInput?.draft?.attachments?.filterNot { it.voice }?.mapNotNull { it.reference }
                    ?: send.userMessage.parts
                        .filterIsInstance<SendRequestVariant1UserMessagePartsItemVariant9>()
                        .map {
                            ChatAttachmentReference(it.fileId, it.filenameSnapshot, it.contentType)
                        }
            }
        }

    val visualization by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            send.userMessage.parts
                .asSequence()
                .filterIsInstance<SendRequestVariant1UserMessagePartsItemVariant7>()
                .map { it.text }
                .visualizationSelection()
        }

    val structuredUserMessage: JsonElement? by
        lazy(LazyThreadSafetyMode.PUBLICATION) {
            val hasStructuredParts =
                send.userMessage.parts.any {
                    it !is SendRequestVariant1UserMessagePartsItemVariant1 &&
                        it !is SendRequestVariant1UserMessagePartsItemVariant7 &&
                        it !is SendRequestVariant1UserMessagePartsItemVariant9 &&
                        it !is SendRequestVariant1UserMessagePartsItemVariant12
                }
            if (!hasStructuredParts) null
            // Structured sends already include their files. Staged uploads supply bytes only.
            else
                Json.encodeToJsonElement(
                    SendRequestVariant1UserMessage.serializer(),
                    send.userMessage,
                )
        }
}

@Serializable
@ConsistentCopyVisibility
data class PendingFirstInput
internal constructor(
    val request: SendRequestVariant4,
    val draft: EditableComposerDraft,
    val confirmationOnly: Boolean = false,
    @Transient internal val followUp: FollowUpDraft? = null,
)

internal fun PendingFirstInput.canReplayAt(wallMillis: Long): Boolean {
    val project = request.destination as? SendRequestVariant4DestinationVariant3
    return isFreshProjectOperationId(request.clientThreadId, wallMillis) &&
        (project == null || isFreshProjectOperationId(project.projectId, wallMillis))
}

internal val PendingText.createsChat: Boolean
    get() = create != null || firstInput != null

val PendingText.projectId: String?
    get() =
        when (val target = firstInput?.request?.destination) {
            is SendRequestVariant4DestinationVariant2 -> target.projectId
            is SendRequestVariant4DestinationVariant3 -> target.projectId
            else -> create?.projectId
        }

@Serializable
enum class TextStage {
    Prepared,
    Creating,
    Created,
    Sending,
}

@Serializable
enum class TextDisposition {
    Accepted,
    Queued,
    Consumed,
    Completed,
    Failed,
    Cancelled,
    Rejected,
    Revoked,
}

@Serializable
data class TextReceipt(val threadId: String, val eventId: String, val disposition: TextDisposition)

/** Local presentation of a frozen input while its history row is unavailable. */
data class ComposerMessagePreview(
    val eventId: String,
    val threadId: String,
    val text: String,
    val disposition: TextDisposition? = null,
    val sending: Boolean = false,
    val attachments: List<ChatAttachmentReference> = emptyList(),
    val attachmentFiles: Map<String, File> = emptyMap(),
    val rejectedSend: PendingText? = null,
    val structuredUserMessage: JsonElement? = null,
    val visualization: VisualizationSelection? = null,
)

@Serializable
data class ComposerEntry(
    val text: String = "",
    val pending: PendingText? = null,
    val receipt: TextReceipt? = null,
    val createdThreadId: String? = null,
    val createdModel: DraftModelSelection? = null,
    val recovery: ComposerRecovery? = null,
    val suggestionOption: String? = null,
    val suggestionDraftThreadId: String? = null,
    val sendDestination: DraftSendDestination? = null,
    val destinationUnavailable: Boolean = false,
    @Transient val forkModel: DraftModelSelection? = null,
    @Transient val forkRejected: Boolean = false,
)

@Serializable
data class DraftSendDestination(
    val projectId: String? = null,
    val projectName: String? = null,
    val folder: ProjectFolder? = null,
)

// An explicit Outside projects choice also overrides a project supplied by the entry point.
internal fun ComposerEntry.destinationFor(target: ComposerTarget): DraftSendDestination =
    sendDestination ?: DraftSendDestination(target.projectId)

@Serializable
data class DraftVisualization(
    val selection: VisualizationSelection,
    // A newer choice, even the same value, belongs to the next message.
    val submittedEventId: String? = null,
)

@Serializable
data class ComposerJournal(
    @Required val format: Int = 1,
    val entries: Map<String, ComposerEntry> = emptyMap(),
    val drafts: Map<String, EditableComposerDraft> = emptyMap(),
    @SerialName("retainedDrafts") val legacyDrafts: Map<String, String> = emptyMap(),
    val newChatModel: DraftModelSelection? = null,
    val awaitingProjectChildren: Map<String, NewProjectChild> = emptyMap(),
    // Keyed like drafts, but never part of a shared document or its save revision.
    val visualizations: Map<String, DraftVisualization> = emptyMap(),
)

@Serializable data class NewProjectChild(val threadId: String, val name: String)

// Home and Project share one editable draft while a single first message is pending.
internal val ComposerJournal.workspaceSend: PendingText?
    get() =
        entries.values.firstNotNullOfOrNull {
            it.pending?.takeIf { send -> send.firstInput?.followUp != null }
        }

internal val ComposerJournal.followUp: FollowUpDraft?
    get() = workspaceSend?.firstInput?.followUp

fun ComposerJournal.unconfirmedProjectChildren(): Map<String, NewProjectChild> =
    entries.values
        .mapNotNull { entry ->
            val request = entry.pending?.firstInput?.request ?: return@mapNotNull null
            val target =
                request.destination as? SendRequestVariant4DestinationVariant3
                    ?: return@mapNotNull null
            target.projectId to NewProjectChild(request.clientThreadId, target.name)
        }
        .toMap()

internal fun ComposerJournal.withVisualization(key: String, choice: DraftVisualization?) =
    copy(
        visualizations =
            if (choice == null) visualizations - key else visualizations + (key to choice),
    )

private fun <T> Map<String, T>.withoutForks() =
    if (keys.any { it.startsWith(ForkDraftPrefix) }) filterKeys { !it.startsWith(ForkDraftPrefix) }
    else this

internal fun ComposerJournal.withoutProcessPending(): ComposerJournal {
    var storedFormat = format
    val storedEntries =
        entries
            .mapValues { (key, entry) ->
                if (key.startsWith(SuggestionDraftPrefix)) return@mapValues entry
                val attempt = entry.recovery
                val durable = attempt?.forJournal()
                // Older readers require a frozen send on every reset record.
                if (durable != null && durable.send == null) storedFormat = maxOf(storedFormat, 5)
                if (entry.pending == null && durable === attempt) entry
                else entry.copy(pending = null, recovery = durable)
            }
            .filter { (key, entry) -> !key.startsWith(ForkDraftPrefix) && entry != ComposerEntry() }
    return copy(
        format = storedFormat,
        entries = storedEntries,
        drafts = drafts.withoutForks(),
        visualizations = visualizations.withoutForks(),
    )
}

fun ComposerJournal.acceptedNewChats(): List<ProvisionalChat> =
    entries.entries.toList().asReversed().mapNotNull { (key, entry) ->
        if (!key.startsWith("new:")) return@mapNotNull null
        val id = entry.createdThreadId ?: return@mapNotNull null
        if (awaitingProjectChildren.values.any { it.threadId == id }) return@mapNotNull null
        val projectId =
            if (entry.sendDestination == null) key.removePrefix("new:").ifEmpty { null }
            else entry.sendDestination.projectId
        ProvisionalChat(id, projectId)
    }

internal const val ForkDraftPrefix = "fork:"

/** A fresh key keeps late picker results from entering a later fork of the same output. */
class ReplyFork(
    val threadId: String,
    val runId: String,
    val eventId: String,
    val key: String = ForkDraftPrefix + java.util.UUID.randomUUID(),
)

internal const val SuggestionDraftPrefix = "suggestion:"

data class ComposerTarget(
    val threadId: String? = null,
    val projectId: String? = null,
    val suggestionId: String? = null,
    val fork: ReplyFork? = null,
) {
    val key: String
        get() =
            fork?.key
                ?: suggestionId?.let { "$SuggestionDraftPrefix$it" }
                ?: threadId?.let { "thread:$it" }
                ?: "new:${projectId.orEmpty()}"

    internal fun draftKey(journal: ComposerJournal?): String {
        if (suggestionId != null || fork != null) return key
        val thread = journal?.entries?.get(key)?.createdThreadId ?: threadId
        return thread?.let { "thread:$it" } ?: "new:"
    }
}

internal sealed interface OpeningComposerAction {
    data class Edit(val target: ComposerTarget, val content: ComposerInlineContent) :
        OpeningComposerAction

    data class AddFeedback(
        val target: ComposerTarget,
        val selection: ComposerFeedbackSelection,
        val blockId: String,
    ) : OpeningComposerAction

    data class BeginNew(val target: ComposerTarget) : OpeningComposerAction
}

enum class ComposerPersistence {
    Loading,
    Pending,
    Durable,
    Failed,
}

enum class ComposerContext {
    Idle,
    Loading,
    Ready,
    Unavailable,
    Failed,
    NetworkFailed,
}

enum class RecoveryOperationPhase {
    Preparing,
    Resetting,
    CheckingReset,
}

data class AttachmentSkip(
    val targetKey: String,
    val draftKey: String,
    val attachments: List<DraftChatAttachment>,
)

// Each read has its own place in the queue, even for repeated selections in the same draft.
internal class AttachmentRead

@ConsistentCopyVisibility
data class ComposerState
internal constructor(
    val journal: ComposerJournal? = null,
    internal val openingActions: List<OpeningComposerAction>,
    val persistence: ComposerPersistence = ComposerPersistence.Loading,
    val context: ComposerContext = ComposerContext.Idle,
    val busy: Set<String> = emptySet(),
    val checking: Set<String> = emptySet(),
    val recovering: Map<RecoverySelection, RecoveryOperationPhase> = emptyMap(),
    val recoveryFailures: Map<String, RecoverySelection> = emptyMap(),
    val recoveryResetNewerMessage: Map<String, RecoverySelection> = emptyMap(),
    val synchronization: Map<String, ComposerSync> = emptyMap(),
    val draftFlags: ThreadDraftFlags = threadDraftFlags(journal?.drafts.orEmpty()),
    internal val receiptMessages: Map<String, ComposerMessagePreview>,
    val attachmentProgress: Map<String, Int> = emptyMap(),
    internal val readingAttachmentKeys: Map<AttachmentRead, String>,
) {
    constructor(
        journal: ComposerJournal? = null,
        persistence: ComposerPersistence = ComposerPersistence.Loading,
        context: ComposerContext = ComposerContext.Idle,
        busy: Set<String> = emptySet(),
        checking: Set<String> = emptySet(),
        recovering: Map<RecoverySelection, RecoveryOperationPhase> = emptyMap(),
        recoveryFailures: Map<String, RecoverySelection> = emptyMap(),
        recoveryResetNewerMessage: Map<String, RecoverySelection> = emptyMap(),
        synchronization: Map<String, ComposerSync> = emptyMap(),
        draftFlags: ThreadDraftFlags = threadDraftFlags(journal?.drafts.orEmpty()),
        attachmentProgress: Map<String, Int> = emptyMap(),
    ) : this(
        journal = journal,
        openingActions = emptyList(),
        persistence = persistence,
        context = context,
        busy = busy,
        checking = checking,
        recovering = recovering,
        recoveryFailures = recoveryFailures,
        recoveryResetNewerMessage = recoveryResetNewerMessage,
        synchronization = synchronization,
        draftFlags = draftFlags,
        receiptMessages = emptyMap(),
        attachmentProgress = attachmentProgress,
        readingAttachmentKeys = emptyMap(),
    )

    fun draftKey(target: ComposerTarget) = target.draftKey(journal)

    private fun openingEdit(target: ComposerTarget): OpeningComposerAction.Edit? =
        openingActions.lastOrNull {
            it is OpeningComposerAction.Edit && it.target.draftKey(null) == target.draftKey(null)
        } as? OpeningComposerAction.Edit

    fun openingText(target: ComposerTarget): String? = openingEdit(target)?.content?.text

    fun mentions(target: ComposerTarget) = inlineContent(target).mentions

    fun inlineContent(target: ComposerTarget): ComposerInlineContent {
        if (journal == null) return openingEdit(target)?.content ?: ComposerInlineContent()
        val draft = draft(target)
        return if (journal.format >= 3) draft?.inlineContent ?: ComposerInlineContent()
        else ComposerInlineContent(entry(target).text, draft?.mentions.orEmpty())
    }

    fun entry(target: ComposerTarget): ComposerEntry {
        val journal = journal ?: return ComposerEntry(text = openingText(target).orEmpty())
        val entry = journal.entries[target.key] ?: ComposerEntry()
        return if (journal.format >= 3)
            entry.copy(text = journal.drafts[draftKey(target)]?.text.orEmpty())
        else entry
    }

    fun sync(target: ComposerTarget) = synchronization[draftKey(target)] ?: ComposerSync.Idle

    fun hasRejectedContinuation(attempt: ComposerRecovery?) =
        receiptMessages[attempt?.send?.clientEventId]?.disposition == TextDisposition.Rejected

    fun attachments(target: ComposerTarget): List<DraftChatAttachment> =
        draft(target)?.attachments.orEmpty()

    fun isReadingAttachments(target: ComposerTarget): Boolean =
        draftKey(target) in readingAttachmentKeys.values

    internal fun attachmentSkip(target: ComposerTarget): AttachmentSkip? =
        attachments(target)
            .filter { it.reference == null && it.failure != null }
            .takeIf { it.isNotEmpty() }
            ?.let { AttachmentSkip(target.key, draftKey(target), it) }

    fun draftModel(target: ComposerTarget) =
        when {
            target.fork != null -> entry(target).forkModel
            target.threadId == null &&
                target.suggestionId == null &&
                entry(target).createdThreadId != null -> entry(target).createdModel
            else -> journal?.newChatModel
        }

    fun usesDraftModel(target: ComposerTarget) =
        journal != null &&
            target.threadId == null &&
            (if (target.fork != null) target.key in journal.drafts else draftKey(target) == "new:")

    fun displaysDraftModel(target: ComposerTarget) =
        usesDraftModel(target) ||
            (journal != null &&
                target.threadId == null &&
                target.fork == null &&
                target.suggestionId == null &&
                entry(target).createdThreadId != null)

    fun canEditDraftModel(target: ComposerTarget) =
        usesDraftModel(target) &&
            entry(target).pending == null &&
            (target.fork != null || !firstInputPending)

    val firstInputPending: Boolean
        get() = journal?.followUp != null

    val canReceiveShare: Boolean
        get() {
            val restored = journal ?: return false
            return restored.entries[ComposerTarget().key]?.pending == null && !firstInputPending
        }

    fun messagesFor(threadId: String): List<ComposerMessagePreview> = buildList {
        receiptMessages.values
            .filter { it.threadId == threadId }
            .forEach { preview ->
                add(
                    if (
                        preview.rejectedSend != null &&
                            !canRetryRejectedSend(threadId, preview.eventId)
                    )
                        preview.copy(rejectedSend = null)
                    else preview,
                )
            }
        journal?.entries?.forEach { (key, entry) ->
            val pending = entry.pending?.takeIf { it.threadId == threadId } ?: return@forEach
            val preview = pending.preview(sending = key in busy)
            val index = indexOfFirst { it.eventId == pending.eventId }
            if (index < 0) add(preview) else set(index, preview)
        }
    }

    fun canRetryRejectedSend(threadId: String, eventId: String): Boolean {
        val key = ComposerTarget(threadId).key
        return journal != null &&
            journal.entries[key]?.pending == null &&
            (key !in busy || key in checking) &&
            receiptMessages[eventId]
                ?.rejectedSend
                ?.takeIf { it.threadId == threadId }
                ?.canReplayExistingSend() == true
    }

    // The list can expose a new thread before its first input is acknowledged.
    private fun pendingFirstInputKey(threadId: String): String? =
        journal
            ?.entries
            ?.entries
            ?.firstOrNull { (_, entry) ->
                entry.pending?.threadId == threadId && entry.pending.firstInput != null
            }
            ?.key

    // Only ordinary first inputs route back to the shared New Chat editor.
    fun pendingNewChat(threadId: String): ComposerTarget? =
        pendingFirstInputKey(threadId)
            ?.takeIf { it.startsWith("new:") }
            ?.let { ComposerTarget(projectId = it.removePrefix("new:").ifEmpty { null }) }

    fun draft(target: ComposerTarget): EditableComposerDraft? =
        journal?.drafts?.get(draftKey(target))

    fun hasFeedback(target: ComposerTarget): Boolean = draft(target)?.hasFeedback == true

    fun visualization(target: ComposerTarget): VisualizationSelection? {
        val journal = journal ?: return null
        val key = target.draftKey(journal)
        val choice = journal.visualizations[key] ?: return null
        // A forwarded draft owns its hidden context.
        if (journal.drafts[key]?.structuredParts != null) return null
        // Free the editor immediately, but retain the saved choice until acceptance. On a
        // cold reopen there is no live request to own that choice.
        val event = choice.submittedEventId ?: return choice.selection
        val pending = if (key == "new:") journal.workspaceSend else journal.entries[key]?.pending
        return choice.selection.takeUnless { event == pending?.eventId }
    }

    internal fun canInsertTemplate(target: ComposerTarget): Boolean =
        journal != null &&
            target.suggestionId == null &&
            sync(target) != ComposerSync.Unsupported &&
            (target.fork == null || canAddFeedback(target))

    internal fun canEditVisualization(target: ComposerTarget): Boolean =
        journal != null &&
            target.suggestionId == null &&
            (canAddFeedback(target) || visualization(target) != null)

    fun canAddFeedback(target: ComposerTarget): Boolean {
        val journal = journal ?: return target.fork == null
        val key = target.draftKey(journal)
        val draft = journal.drafts[key]
        if (target.fork != null && (draft == null || journal.entries[key]?.pending != null)) {
            return false
        }
        return synchronization[key] != ComposerSync.Unsupported && draft?.structuredParts == null
    }

    internal fun canStartSend(
        target: ComposerTarget,
        entry: ComposerEntry,
    ): Boolean {
        return journal != null &&
            (target.fork == null || target.key in journal.drafts) &&
            (target.key !in busy || target.key in checking) &&
            entry.pending == null &&
            !entry.destinationUnavailable &&
            (target.threadId != null ||
                target.suggestionId != null ||
                target.fork != null ||
                !firstInputPending) &&
            target.threadId?.let(::pendingFirstInputKey) == null &&
            (entry.createdThreadId == null || target.suggestionId != null)
    }

    fun canSend(target: ComposerTarget): Boolean {
        val entry = entry(target)
        if (!canStartSend(target, entry) || isReadingAttachments(target)) return false
        val draft = draft(target)
        val attachments = draft?.attachments.orEmpty()
        if (
            attachments.any { it.reference == null && it.failure == null } ||
                attachments.voiceOverLimit
        )
            return false
        if (inlineContent(target).hasContent) return true
        // A custom direction needs a note or mention even when files are ready.
        if (target.suggestionId != null) return false
        return attachments.any { it.reference != null } ||
            draft?.hasFeedback == true ||
            draft?.hasStructuredContent == true
    }
}

internal val PendingText.displayText: String
    get() = send.prompt.takeUnless { send.hasTextContent == false }.orEmpty()

// The retention sweep may remove the write's deduplication evidence at 30 days.
private val SendReplayWindow = 30.days

internal fun PendingText.canReplayExistingSend(): Boolean =
    started?.elapsedNow()?.let { it < SendReplayWindow } == true

internal fun PendingText.canReplayDirection(wallMillis: Long): Boolean {
    // Older saved attempts may already have a sent input without a known replay window.
    val dispatched = directionDispatchAtMillis ?: return false
    return wallMillis - dispatched in 0L until SendReplayWindow.inWholeMilliseconds
}

fun PendingText.preview(
    disposition: TextDisposition? = null,
    sending: Boolean = false,
): ComposerMessagePreview =
    ComposerMessagePreview(
        eventId,
        threadId,
        displayText,
        disposition,
        sending,
        resolvedAttachments,
        attachmentFiles.takeIf { sending }.orEmpty(),
        structuredUserMessage = structuredUserMessage,
        visualization = visualization,
    )
