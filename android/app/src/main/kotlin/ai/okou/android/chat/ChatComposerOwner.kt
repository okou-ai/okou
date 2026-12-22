package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1RunOptions
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsCodexServiceTier
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsReasoningEffort
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.api.generated.SendRequestVariant4
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant1
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant1Kind
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant2Kind
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3
import ai.okou.android.api.generated.SendRequestVariant4DestinationVariant3Kind
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.nextContinuousRetryIndex
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.SubscriptionResetOutcome
import ai.okou.android.workflows.WorkflowRepository
import android.net.Uri
import android.util.LruCache
import androidx.annotation.StringRes
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Main-thread transaction owner shared by attached workspace presentation controllers. */
internal class ChatComposerOwner(
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
) {
    class Connection(
        private val remoteService: ChatComposerService?,
        val scope: CoroutineScope,
        val authorized: () -> Boolean,
        val onFailure: (Exception) -> Unit,
        val accepted: (String) -> Unit,
        val recovery: AssistantRecoveryModel? = null,
        val history: ConversationHistoryModel? = null,
        val chatList: ChatListModel? = null,
        val workflowCatalog: WorkflowRepository? = null,
        val onMessageAccepted: () -> Unit = {},
    ) {
        var retired = false

        data class FirstSendFeedback(
            val targetKey: String? = null,
            val failures: List<FeedbackReceipt<Int>> = emptyList(),
        )

        private val mutableFirstSendFeedback = MutableStateFlow(FirstSendFeedback())
        val firstSendFeedback = mutableFirstSendFeedback.asStateFlow()

        fun showFirstSendFeedbackFor(targetKey: String?) {
            if (mutableFirstSendFeedback.value.targetKey != targetKey)
                mutableFirstSendFeedback.value = FirstSendFeedback(targetKey)
        }

        fun publishFirstSendFailure(targetKey: String, @StringRes message: Int) {
            val feedback = mutableFirstSendFeedback.value
            if (feedback.targetKey == targetKey)
                mutableFirstSendFeedback.value =
                    feedback.copy(failures = feedback.failures + FeedbackReceipt(message))
        }

        fun dismissFirstSendFailure(receipt: FeedbackReceipt<Int>) {
            val feedback = mutableFirstSendFeedback.value
            mutableFirstSendFeedback.value = feedback.copy(failures = feedback.failures - receipt)
        }

        val hasRemoteService: Boolean
            get() = remoteService != null

        val service
            get() = checkNotNull(remoteService)

        fun canUseRemote() = remoteService != null && current()

        fun current() = !retired && scope.isActive && authorized()
    }

    private class Operation(
        val key: String,
        val connection: Connection,
        val checking: Boolean = false,
        val recovery: Pair<RecoverySelection, RecoveryOperationPhase>? = null,
    ) {
        var job: Job? = null
        var unsentReset: UnsentReset? = null
        var inputMayHaveBeenSent = false
    }

    private class UnsentReset(val previous: ComposerRecovery?, val prepared: ComposerRecovery)

    private val mutable = MutableStateFlow(ComposerState())
    val uiState = mutable.asStateFlow()
    private val userInitiatedEventIds = java.util.Collections.synchronizedSet(hashSetOf<String>())
    private val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connections = mutableSetOf<Connection>()
    private val operations = mutableMapOf<String, Operation>()
    private val reads = mutableMapOf<AttachmentRead, DraftInput>()
    // The wire document contains only clip IDs. Keep recent local timing through history sync.
    private val sentVoiceDurations = LruCache<String, Int>(MaxVoiceClips)

    fun sentVoiceSeconds(fileId: String): Int? = sentVoiceDurations.get(fileId)

    private var restoring: Job? = null
    private var contextJob: Job? = null
    private var contextConnection: Connection? = null
    private var revision = 0L

    private val openingThreadDrafts = mutableSetOf<String>()
    private val localWork = mutableSetOf<Job>()
    private val attachmentUploads =
        AttachmentUploadCoordinator(
            store,
            identity,
            uiState,
            localScope,
            uploadConnection = {
                connections.firstOrNull {
                    it.canUseRemote() && it.service.attachmentService != null
                }
            },
            retainLocalWork = ::retainLocalWork,
            releaseLocalWork = ::releaseLocalWork,
            updateAttachment = ::updateAttachment,
            setProgress = ::setAttachmentProgress,
            report = ::report,
        )
    private val draftSynchronizer =
        ServerDraftSynchronizer(
            store,
            identity,
            uiState,
            replace = { replace(it) },
            syncStatus = ::syncStatus,
            restoreCompatibleDraft = ::restoreCompatibleDraft,
            discardAttachment = attachmentUploads::discard,
            report = ::report,
        )

    private fun hasRetainedLocalWork(): Boolean =
        mutable.value.openingActions.isNotEmpty() || localWork.isNotEmpty()

    private fun releaseWhenIdle() {
        if (connections.isEmpty() && !hasRetainedLocalWork()) {
            localScope.cancel()
            store.releaseEditor(identity, this)
        }
    }

    private fun retainLocalWork(job: Job) {
        localWork += job
        store.retainOpeningWrite(job)
        job.invokeOnCompletion {
            localScope.launch { releaseLocalWork(job) }
        }
    }

    private fun releaseLocalWork(job: Job) {
        if (localWork.remove(job)) releaseWhenIdle()
    }

    fun attachmentFile(key: String): File = attachmentUploads.file(key)

    fun attach(connection: Connection) {
        connections += connection
        if (!connection.current()) return
        connection.chatList?.onDraftChanged = { id ->
            val target = ServerDraftTarget(id.takeUnless { it == "new" })
            if (
                target.key in mutable.value.journal?.drafts.orEmpty() ||
                    target.threadId == null ||
                    target.threadId == connection.history?.uiState?.value?.thread?.id
            )
                draftSynchronizer.synchronize(connection, target, refresh = true)
        }
        connection.chatList?.onAcceptedChatMissing = { acknowledge(connection, it) }
        val journal = mutable.value.journal
        if (journal == null) restoreJournal()
        else {
            connection.chatList?.retainAcceptedNewChats(journal.acceptedNewChats(), restored = true)
            synchronizeOpeningThreadDrafts()
            resumeSends(connection)
            if (restoring?.isActive != true) attachmentUploads.resume(connection)
        }
    }

    fun detach(connection: Connection): Boolean {
        connection.chatList?.onDraftChanged = null
        connection.chatList?.onAcceptedChatMissing = null
        val retiredUploads = attachmentUploads.retire(connection)
        val retiredDrafts = draftSynchronizer.retire(connection)
        if (contextConnection === connection) {
            contextJob?.cancel()
            contextJob = null
            contextConnection = null
            if (
                mutable.value.context != ComposerContext.Ready ||
                    connections.none { it !== connection && it.canUseRemote() }
            )
                mutable.value = mutable.value.copy(context = ComposerContext.Idle)
        }
        operations.values
            .filter { it.connection === connection }
            .toList()
            .forEach { op ->
                finish(op)
                op.job?.cancel()
            }
        connections -= connection
        connections
            .firstOrNull { it.canUseRemote() }
            ?.let { next ->
                retiredDrafts.forEach { draftSynchronizer.synchronize(next, it, refresh = true) }
                resumeSends(next)
                attachmentUploads.resumeAfter(next, retiredUploads)
            }
        if (connections.isNotEmpty()) return false
        if (hasRetainedLocalWork()) {
            // Finish accepted edits, shares, and navigation even if the last presentation goes
            // away.
            restoring?.invokeOnCompletion {
                localScope.launch { releaseWhenIdle() }
            }
            return false
        }
        userInitiatedEventIds.clear()
        localScope.cancel()
        return true
    }

    fun discardFirstInput(sessionId: String) {
        if (identity.sessionId != sessionId) return
        mutable.value.journal?.entries?.forEach { (key, entry) ->
            if (entry.pending?.firstInput == null) return@forEach
            userInitiatedEventIds.remove(entry.pending.eventId)
            put(key, entry.copy(pending = null))
            operations[key]?.let { op ->
                finish(op)
                op.job?.cancel()
            }
        }
    }

    private fun current(op: Operation) = operations[op.key] === op && op.connection.current()

    private suspend fun requireCurrent(op: Operation) {
        currentCoroutineContext().ensureActive()
        if (!current(op)) throw CancellationException("Composer connection retired")
    }

    private fun replace(
        journal: ComposerJournal,
        receiptMessages: Map<String, ComposerMessagePreview> = mutable.value.receiptMessages,
        debounce: Boolean = false,
    ) {
        val ticket = ++revision
        val value =
            if (journal.format < 2 && journal.entries.values.any { it.recovery != null })
                journal.copy(format = 2)
            else journal
        val pending = store.persist(identity, value.withoutProcessPending(), debounce)
        mutable.value =
            mutable.value.copy(
                journal = value,
                persistence = ComposerPersistence.Pending,
                receiptMessages = receiptMessages,
                readingAttachmentKeys = readingKeys(),
            )
        localScope.launch {
            val result =
                try {
                    pending.await()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            if (revision == ticket)
                mutable.value =
                    mutable.value.copy(
                        persistence =
                            if (result == ComposerCommit.Committed) ComposerPersistence.Durable
                            else ComposerPersistence.Failed,
                    )
        }
    }

    private fun put(
        key: String,
        value: ComposerEntry,
        receiptMessages: Map<String, ComposerMessagePreview> = mutable.value.receiptMessages,
    ) {
        val journal = mutable.value.journal ?: return
        replace(journal.withEntry(key, value), receiptMessages)
    }

    private fun ComposerJournal.withEntry(key: String, entry: ComposerEntry): ComposerJournal {
        val value = if (format >= 3) entry.copy(text = "") else entry
        val entries =
            if (
                value.text.isEmpty() &&
                    value.pending == null &&
                    value.receipt == null &&
                    value.createdThreadId == null &&
                    value.createdModel == null &&
                    value.sendDestination == null &&
                    !value.destinationUnavailable &&
                    value.recovery == null &&
                    value.suggestionOption == null &&
                    value.forkModel == null &&
                    !value.forkRejected
            )
                this.entries - key
            else this.entries + (key to value)
        return copy(entries = entries)
    }

    private fun restoreJournal() {
        if (mutable.value.journal != null || restoring?.isActive == true) return
        restoring = localScope.launch {
            val saved =
                try {
                    store.load(identity)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
            val opening = mutable.value.openingActions
            if (connections.none { it.current() } && opening.isEmpty() && localWork.isEmpty())
                return@launch
            val restored =
                (saved?.journal ?: ComposerJournal()).withServerDrafts().withoutProcessPending()
            val firstInputs = store.takeFirstInputs(identity)
            val hydrated =
                if (firstInputs.isEmpty()) restored
                else restored.copy(entries = restored.entries + firstInputs)
            val journal =
                opening.fold(hydrated) { value, action ->
                    when (action) {
                        is OpeningComposerAction.Edit -> {
                            val key = action.target.draftKey(value)
                            if (value.drafts[key]?.hasFeedback == true) value
                            else {
                                serverTarget(key)?.threadId?.let(openingThreadDrafts::add)
                                value.editDraft(
                                    key,
                                    action.target.key,
                                    action.text,
                                    action.mentions,
                                )
                            }
                        }
                        is OpeningComposerAction.AddFeedback -> {
                            val key = action.target.draftKey(value)
                            val existing = value.drafts[key]
                            if (existing?.structuredParts != null) value
                            else {
                                serverTarget(key)?.threadId?.let(openingThreadDrafts::add)
                                if (key == "new:") value.followUp?.editedFrom(action.target.key)
                                val (updated, _) =
                                    (existing ?: EditableComposerDraft()).withAppendedFeedback(
                                        action.selection,
                                        action.blockId,
                                    )
                                value.copy(drafts = value.drafts + (key to updated))
                            }
                        }
                        is OpeningComposerAction.BeginNew -> value.beginNew(action.target.key)
                    }
                }
            // A restored camera or picker result can arrive before the workspace opens.
            reads.values.forEach { it.bind(journal) }
            mutable.value =
                mutable.value.copy(
                    journal = journal,
                    readingAttachmentKeys = readingKeys(),
                    openingActions = emptyList(),
                    persistence =
                        if (saved?.durable == true) ComposerPersistence.Durable
                        else ComposerPersistence.Failed,
                )
            if (
                journal !== hydrated ||
                    saved != null && restored != saved.journal && saved.journal != ComposerJournal()
            )
                replace(journal)
            val accepted = restored.acceptedNewChats()
            connections
                .filter { it.current() }
                .forEach {
                    it.chatList?.retainAcceptedNewChats(accepted, restored = true)
                }
            if (saved != null) {
                store.pruneAttachmentCache(
                    identity,
                    (restored.drafts.values +
                            firstInputs.values.mapNotNull { it.pending?.firstInput?.draft })
                        .flatMap { draft -> draft.attachments.map { it.key } }
                        .toSet(),
                )
                store.pruneCameraCaptures()
            }
            synchronizeOpeningThreadDrafts()
            connections.firstOrNull { it.canUseRemote() }?.let(::resumeSends)
            connections
                .firstOrNull { it.canUseRemote() && it.service.attachmentService != null }
                ?.let(attachmentUploads::resume)
        }
    }

    fun open(connection: Connection, target: ComposerTarget): Job? {
        if (!connection.current()) return null
        restoreJournal()
        if (target.suggestionId != null || target.fork != null) return restoring
        if (!connection.canUseRemote()) return null
        draftSynchronizer.show(target)
        if (target.threadId == null && contextJob?.isActive != true) {
            contextConnection = connection
            mutable.value = mutable.value.copy(context = ComposerContext.Loading)
            contextJob =
                connection.scope.launch {
                    try {
                        val ready =
                            readWithBoundedRetry(connection::canUseRemote) {
                                connection.service.newChatReady()
                            }
                        currentCoroutineContext().ensureActive()
                        restoring?.join()
                        if (connection.current()) {
                            mutable.value =
                                mutable.value.copy(
                                    context =
                                        if (ready) ComposerContext.Ready
                                        else ComposerContext.Unavailable,
                                )
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (connection.current()) {
                            report(connection, error)
                            mutable.value =
                                mutable.value.copy(
                                    context =
                                        if (error is ApiFailure.Network)
                                            ComposerContext.NetworkFailed
                                        else ComposerContext.Failed,
                                )
                        }
                    }
                }
        }
        return connection.scope.launch {
            restoring?.join()
            if (target.threadId == null) contextJob?.join()
            if (connection.current() && mutable.value.journal != null) {
                val server =
                    if (target.threadId != null || mutable.value.context == ComposerContext.Ready)
                        ServerDraftTarget(target.threadId)
                    else null
                server?.let {
                    draftSynchronizer.synchronize(connection, it, refresh = true)?.join()
                }
            }
        }
    }

    suspend fun prefillNew(
        connection: Connection,
        prefix: String,
        computer: ComposerMentionTarget.Computer? = null,
        projectId: String? = null,
    ): ComposerPrefillResult {
        val target = ComposerTarget(projectId = projectId)
        open(connection, target)?.join() ?: return ComposerPrefillResult.Unavailable
        val key = ServerDraftTarget().key
        draftSynchronizer.awaitIdle(key)
        val state = mutable.value
        if (
            !connection.current() ||
                state.journal == null ||
                state.entry(target).pending != null ||
                target.key in state.busy
        )
            return ComposerPrefillResult.Unavailable
        if (
            state.context == ComposerContext.NetworkFailed ||
                state.context == ComposerContext.Ready &&
                    state.synchronization[key] == ComposerSync.NetworkFailed
        )
            return ComposerPrefillResult.NetworkFailed
        if (
            state.context != ComposerContext.Ready ||
                state.synchronization[key] != ComposerSync.Saved
        )
            return ComposerPrefillResult.Unavailable
        if (computer == null || state.entry(target).createdThreadId != null) {
            beginNew(connection, projectId)
        }
        val current = mutable.value
        val draft = current.draft(target)
        val gap = draft?.takeIf { it.hasFeedback }?.normalizedTextGaps()?.first()
        val text = gap?.text ?: current.entry(target).text
        val mentions = gap?.mentions ?: current.mentions(target)
        val existing = text.trimStart()
        val command = prefix.trimEnd()
        val alreadyPrefilled =
            if (computer != null) {
                mentions.any {
                    (it.target as? ComposerMentionTarget.Computer)?.deviceId == computer.deviceId
                }
            } else {
                val start = text.length - existing.length
                existing.startsWith(command) &&
                    (existing.length == command.length ||
                        existing[command.length].isWhitespace()) &&
                    !mentions.overlaps(start, start + command.length)
            }
        if (!alreadyPrefilled) {
            val updated = buildList {
                if (computer != null)
                    add(ComposerInlineMention(0, computer.displayToken().length, computer))
                mentions.mapTo(this) { it.shiftedBy(prefix.length) }
            }
            if (gap != null) editBlock(connection, target, gap.id, prefix + text, updated)
            else edit(connection, target, prefix + text, updated)
        }
        return ComposerPrefillResult.Ready
    }

    suspend fun prependSuggestion(
        connection: Connection,
        cardId: String,
        option: String,
        threadId: String,
        suggestion: ComposerDraft,
        syncDraft: Boolean,
    ) {
        restoreJournal()
        restoring?.join()
        val key = ComposerTarget(threadId = threadId).key
        val suggestionKey = ComposerTarget(suggestionId = cardId).key
        val operation = begin(connection, suggestionKey) ?: throw ApiFailure.IncompatibleResponse()
        try {
            val prepared = checkNotNull(mutable.value.journal).entries[suggestionKey]
            check(
                prepared?.suggestionOption == null ||
                    prepared.suggestionOption == option &&
                        prepared.suggestionDraftThreadId == threadId,
            )
            if (prepared?.suggestionOption == null) {
                // Only a new handoff needs to merge with the destination's draft work.
                draftSynchronizer.awaitIdle(key)
                requireCurrent(operation)
                check(key !in operations)
                var journal = checkNotNull(mutable.value.journal)
                val target = ServerDraftTarget(threadId)
                val before = journal.drafts[key]
                val original = connection.service.composerDraft(target)
                currentCoroutineContext().ensureActive()
                requireCurrent(operation)
                check(key !in operations && !draftSynchronizer.isWorking(key))
                journal = checkNotNull(mutable.value.journal)
                val local = journal.drafts[key] ?: EditableComposerDraft()
                val remote = original.structuredContent() ?: throw ApiFailure.IncompatibleResponse()
                val preset =
                    suggestion.structuredContent() ?: throw ApiFailure.IncompatibleResponse()
                val localOwnsDraft = local.dirty || journal.drafts[key] != before
                // A locally edited draft may coexist with an unsupported remote document.
                // Keep both when the plain editor has never loaded those remote references.
                val keepRemote =
                    !localOwnsDraft ||
                        local.structuredParts == null && remote.structuredParts != null
                val existingFiles =
                    if (keepRemote) remote.restoreAttachments(local.attachments) else emptyList()
                val retainedFiles = if (localOwnsDraft) local.attachments else emptyList()
                val suggestedFiles = preset.attachments.map { it.restoredAttachment() }
                val files =
                    (retainedFiles + existingFiles + suggestedFiles)
                        .filterNot { it.voice }
                        .distinctBy { it.reference?.id ?: it.key }
                // A remote row can also be in the retained local draft. Only collapse that row,
                // never distinct occurrences of the same recording or an ordinary file.
                val clips =
                    (suggestedFiles + existingFiles + retainedFiles)
                        .filter { it.voice }
                        .distinctBy { it.key }
                if (clips.size > MaxVoiceClips) throw ApiFailure.IncompatibleResponse()
                val references = files.mapNotNull { it.reference }
                val existingParts = buildList {
                    if (keepRemote) addAll(checkNotNull(original.messageParts()))
                    if (localOwnsDraft) {
                        val localParts =
                            if (
                                local.structuredParts != null ||
                                    local.mentions.isNotEmpty() ||
                                    local.hasFeedback
                            )
                                local.messageParts()
                            else if (local.text.isNotEmpty()) listOf(textDraftPart(local.text))
                            else emptyList()
                        if (
                            keepRemote &&
                                remote.text.isNotEmpty() &&
                                localParts.startsWithInlineBodyText()
                        )
                            add(textDraftPart("\n\n"))
                        addAll(localParts)
                    }
                }
                val keepCurrentSource = existingParts.any(JsonObject::isMessageSource)
                val parts = buildList {
                    for (part in checkNotNull(suggestion.messageParts())) {
                        // A message can carry one source. Keep the destination draft's source.
                        if (keepCurrentSource && part.isMessageSource()) {
                            add(
                                buildJsonObject {
                                    put("type", "additional_info")
                                    put("text", "Suggested action source context: $part")
                                },
                            )
                        } else add(part)
                    }
                    if (existingParts.startsWithInlineBodyText()) add(textDraftPart("\n\n"))
                    addAll(existingParts)
                }
                    .filterNot { it.stringField("type") == "voice" }
                    .withDraftFiles(references)
                val content =
                    handoffDraftContent(parts, references)
                        ?: throw ApiFailure.IncompatibleResponse()
                val merged =
                    local.copy(
                        text = content.text,
                        dirty = true,
                        revision = local.revision + 1,
                        attachments = files + clips,
                        structuredParts = content.structuredParts,
                        mentions = content.mentions,
                        feedbackBlocks = content.feedbackBlocks,
                        textGaps = content.textGaps,
                    )
                draftSynchronizer.markReadable(key)
                replace(
                    journal.copy(
                        drafts = journal.drafts + (key to merged),
                        entries =
                            journal.entries +
                                (suggestionKey to
                                    ComposerEntry(
                                        suggestionOption = option,
                                        suggestionDraftThreadId = threadId,
                                    )),
                    ),
                )
            }
            val saved = store.load(identity)
            requireCurrent(operation)
            val savedAttempt = saved.journal.entries[suggestionKey]
            check(
                saved.durable &&
                    savedAttempt?.suggestionOption == option &&
                    savedAttempt.suggestionDraftThreadId == threadId,
            )
            if (syncDraft) draftSynchronizer.synchronize(connection, ServerDraftTarget(threadId))
        } finally {
            finish(operation)
        }
    }

    /** The recommendation owns its note and receipt. The destination's draft remains editable. */
    suspend fun sendSuggestion(
        connection: Connection,
        target: ComposerTarget,
        threadId: String?,
        title: String,
        option: String,
        skip: AttachmentSkip?,
        parts: (ComposerState) -> List<JsonObject>,
    ): TextReceipt? {
        restoreJournal()
        restoring?.join()
        val state = mutable.value
        val journal = state.journal ?: return null
        val previous = state.entry(target)
        check(previous.suggestionOption == null || previous.suggestionOption == option)
        check(
            previous.suggestionOption == null ||
                previous.pending != null ||
                previous.receipt != null,
        )
        previous.receipt?.let {
            return it
        }
        val pending =
            previous.pending
                ?: run {
                    if (
                        if (option == "custom")
                            !state.canSend(target) || state.attachmentSkip(target) != skip
                        else skip != null
                    )
                        return null
                    val document = parts(state)
                    val text =
                        document.draftText().takeUnless(String::isBlankWebDraft)
                            ?: composerPromptText(previous.text, state.mentions(target))
                                .takeUnless(String::isBlankWebDraft)
                            ?: title
                    // A confirmed rejection can leave an empty chat to reuse when there is no
                    // target.
                    val existing = threadId ?: previous.createdThreadId
                    val destination = existing ?: UUID.randomUUID().toString()
                    val eventId = UUID.randomUUID().toString()
                    PendingText(
                        eventId,
                        destination,
                        if (existing == null)
                            CreateThreadRequest(
                                clientThreadId = destination,
                                eventId = UUID.randomUUID().toString(),
                                title = title,
                            )
                        else null,
                        SendRequestVariant1(
                            prompt = text,
                            threadId = destination,
                            clientEventId = eventId,
                            chatThreadSortEventId = UUID.randomUUID().toString(),
                            hasTextContent = document.any { it.stringField("type") != "file" },
                            userMessage = wireMessage(document),
                        ),
                        TextStage.Prepared,
                    )
                }
        val op = begin(connection, target.key) ?: return null
        if (previous.pending == null) {
            val drafts =
                if (skip == null) journal.drafts
                else {
                    val draft = journal.drafts.getValue(skip.draftKey)
                    journal.drafts +
                        (skip.draftKey to
                            draft.copy(
                                attachments = draft.attachments - skip.attachments.toSet(),
                                revision = draft.revision + 1,
                            ))
                }
            userInitiatedEventIds.add(pending.eventId)
            replace(
                journal.copy(
                    entries =
                        journal.entries +
                            (op.key to
                                previous.copy(
                                    text = "",
                                    pending = pending,
                                    suggestionOption = option,
                                )),
                    drafts = drafts,
                ),
            )
            skip?.attachments?.forEach { attachmentUploads.discard(it.key) }
        }
        dispatch(op)
        op.job?.join()
        return mutable.value.entry(target).receipt
    }

    fun beginFork(
        connection: Connection,
        thread: ConfirmedChat,
        reply: HistoryMessage,
        initialFeedback: ComposerFeedbackSelection? = null,
    ): ComposerTarget? {
        val state = mutable.value
        val journal = state.journal ?: return null
        if (!connection.canUseRemote()) return null
        val runId = checkNotNull(reply.runId)
        // Reopening during recovery observes the frozen submission, never a second send.
        val sending =
            journal.entries.entries.firstOrNull { (_, entry) ->
                val request = entry.pending?.firstInput?.request
                request?.sourceRunId == runId && request.sourceEventId == reply.id
            }
        val source =
            if (sending == null) ReplyFork(thread.id, runId, reply.id)
            else ReplyFork(thread.id, runId, reply.id, sending.key)
        val projectId = if (sending == null) thread.projectId else sending.value.pending?.projectId
        val target = ComposerTarget(projectId = projectId, fork = source)
        if (target.key in journal.drafts) return null
        val initialDraft =
            if (sending == null && initialFeedback != null) {
                EditableComposerDraft().withAppendedFeedback(initialFeedback).first
            } else EditableComposerDraft()
        mutable.value =
            state.copy(
                journal = journal.copy(drafts = journal.drafts + (target.key to initialDraft)),
            )
        return target
    }

    fun closeFork(target: ComposerTarget) {
        val state = mutable.value
        val journal = state.journal ?: return
        val draft = journal.drafts[target.key] ?: return
        // A dispatched first input keeps its frozen request until delivery resolves.
        val entries =
            if (journal.entries[target.key]?.pending == null) journal.entries - target.key
            else journal.entries
        mutable.value =
            state.copy(
                journal = journal.copy(entries = entries, drafts = journal.drafts - target.key),
            )
        draft.attachments.forEach { attachmentUploads.discard(it.key) }
    }

    fun finishSuggestion(target: ComposerTarget, retainReceipt: Boolean) {
        val journal = mutable.value.journal ?: return
        val draft = journal.drafts[target.key]
        val receipt = journal.entries[target.key]?.takeIf { retainReceipt && it.receipt != null }
        if (draft == null && target.key !in journal.entries) return
        replace(
            journal.copy(
                entries =
                    if (receipt == null) journal.entries - target.key
                    else journal.entries + (target.key to receipt),
                drafts = journal.drafts - target.key,
            ),
        )
        draft?.attachments?.forEach { attachmentUploads.discard(it.key) }
    }

    fun edit(
        connection: Connection,
        target: ComposerTarget,
        text: String,
        mentions: List<ComposerInlineMention> = emptyList(),
    ) {
        if (!connection.current()) return
        val normalized = normalizeMentions(text, mentions)
        val journal = mutable.value.journal
        if (journal == null) {
            queueOpening(OpeningComposerAction.Edit(target, text, normalized))
            return
        }
        val key = target.draftKey(journal)
        val previous = journal.drafts[key]
        if (previous?.hasFeedback == true) return
        if (target.fork != null && (previous == null || journal.entries[key]?.pending != null))
            return
        if (previous?.text.orEmpty() == text && previous?.mentions.orEmpty() == normalized) return
        val updated = journal.editDraft(key, target.key, text, normalized)
        if (target.fork != null) {
            mutable.value = mutable.value.copy(journal = updated)
            return
        }
        replace(updated, debounce = true)
        synchronizeServerDraft(connection, key)
    }

    data class FeedbackRemovalResult(val nextFocusBlockId: String?)

    fun addFeedback(
        connection: Connection,
        target: ComposerTarget,
        selection: ComposerFeedbackSelection,
    ): String? {
        if (!connection.current() || selection.quote.isBlankWebDraft()) return null
        val state = mutable.value
        if (!state.canAddFeedback(target)) return null
        val journal = state.journal
        if (journal == null) {
            restoreJournal()
            val blockId = newComposerBlockId()
            queueOpening(OpeningComposerAction.AddFeedback(target, selection, blockId))
            return blockId
        }
        val key = target.draftKey(journal)
        val previous = journal.drafts[key]
        if (key == "new:") journal.followUp?.editedFrom(target.key)
        val (updatedDraft, blockId) =
            (previous ?: EditableComposerDraft()).withAppendedFeedback(selection)
        val updated = journal.copy(drafts = journal.drafts + (key to updatedDraft))
        if (target.fork != null) {
            mutable.value = state.copy(journal = updated)
            return blockId
        }
        replace(updated)
        synchronizeServerDraft(connection, key)
        return blockId
    }

    fun editBlock(
        connection: Connection,
        target: ComposerTarget,
        blockId: String,
        text: String,
        mentions: List<ComposerInlineMention> = emptyList(),
    ) {
        if (!connection.current()) return
        val journal = mutable.value.journal ?: return
        val key = target.draftKey(journal)
        val previous = journal.drafts[key] ?: return
        if (target.fork != null && journal.entries[key]?.pending != null) return
        val updatedDraft = previous.withEditedBlock(blockId, text, mentions) ?: return
        if (key == "new:") journal.followUp?.editedFrom(target.key)
        val updated = journal.copy(drafts = journal.drafts + (key to updatedDraft))
        if (target.fork != null) {
            mutable.value = mutable.value.copy(journal = updated)
            return
        }
        replace(updated, debounce = true)
        synchronizeServerDraft(connection, key)
    }

    fun removeFeedback(
        connection: Connection,
        target: ComposerTarget,
        blockId: String,
        focusedBlockId: String? = null,
    ): FeedbackRemovalResult? {
        if (!connection.current()) return null
        val journal = mutable.value.journal ?: return null
        val key = target.draftKey(journal)
        val previous = journal.drafts[key] ?: return null
        if (target.fork != null && journal.entries[key]?.pending != null) return null
        val (updatedDraft, nextFocus) =
            previous.withRemovedFeedback(blockId, focusedBlockId) ?: return null
        if (key == "new:") journal.followUp?.editedFrom(target.key)
        val updated = journal.copy(drafts = journal.drafts + (key to updatedDraft))
        if (target.fork != null) {
            mutable.value = mutable.value.copy(journal = updated)
            return FeedbackRemovalResult(nextFocus)
        }
        replace(updated)
        synchronizeServerDraft(connection, key)
        return FeedbackRemovalResult(nextFocus)
    }

    private fun synchronizeServerDraft(connection: Connection, key: String) {
        val draft = serverTarget(key) ?: return
        val threadId = draft.threadId
        if (connection.canUseRemote()) draftSynchronizer.synchronize(connection, draft)
        else if (threadId != null) {
            openingThreadDrafts += threadId
            synchronizeOpeningThreadDrafts()
        }
    }

    // open() refreshes the workspace draft once new-chat access is ready. A thread edited
    // during startup may no longer be on screen when the journal or workspace access is ready.
    private fun synchronizeOpeningThreadDrafts() {
        if (openingThreadDrafts.isEmpty()) return
        val connection = connections.firstOrNull { it.canUseRemote() } ?: return
        openingThreadDrafts.forEach {
            draftSynchronizer.synchronize(connection, ServerDraftTarget(it))
        }
        openingThreadDrafts.clear()
    }

    private fun ComposerJournal.editDraft(
        key: String,
        source: String,
        text: String,
        mentions: List<ComposerInlineMention>,
    ): ComposerJournal {
        val draft = drafts[key] ?: EditableComposerDraft()
        if (key == "new:") followUp?.editedFrom(source)
        return copy(drafts = drafts + (key to draft.editedText(text, mentions)))
    }

    fun receiveShare(connection: Connection, text: String, uris: List<Uri>) {
        if (!connection.current()) return
        val sharedText = text.takeUnless(String::isBlankWebDraft).orEmpty()
        val contentUris = uris.filter { it.scheme.equals("content", ignoreCase = true) }
        if (sharedText.isEmpty() && contentUris.isEmpty()) return
        val draftKey = ServerDraftTarget().key
        if (mutable.value.journal != null) {
            if (!mutable.value.canReceiveShare) return
            beginNew(connection, null)
        }
        val read = if (contentUris.isEmpty()) null else startReading(DraftInput(draftKey))
        val work =
            localScope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                try {
                    restoreJournal()
                    restoring?.join()
                    val selected =
                        if (contentUris.isEmpty()) emptyList()
                        else
                            store.readAttachmentMetadataSources(
                                contentUris.map { IncomingAttachmentSource(it) },
                            )
                    if (read != null) awaitSelectionTurn(read)
                    val state = mutable.value
                    if (!state.canReceiveShare) return@launch
                    val journal = checkNotNull(state.journal).beginNew(draftKey)
                    val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
                    val freshAttachments = selected.map { it.second.attachment }
                    val mergedAttachments = draft.attachments + freshAttachments
                    val updatedDraft = draft.withAppendedShareText(sharedText, mergedAttachments)
                    replace(journal.copy(drafts = journal.drafts + (draftKey to updatedDraft)))
                    val remote = connections.firstOrNull {
                        it.canUseRemote() && it.service.attachmentService != null
                    }
                    if (mergedAttachments.all { it.reference != null }) {
                        connections
                            .firstOrNull { it.canUseRemote() }
                            ?.let { draftSynchronizer.synchronize(it, ServerDraftTarget()) }
                    }
                    selected.forEach { (incomingSource, resolved) ->
                        if (remote != null)
                            attachmentUploads.start(
                                remote,
                                resolved.attachment,
                                incomingSource.uri,
                                incomingSource.permissionRetainer,
                                resolved.sniffStagedImage,
                            )
                        else
                            attachmentUploads.stage(
                                resolved.attachment,
                                incomingSource.uri,
                                incomingSource.permissionRetainer,
                                resolved.sniffStagedImage,
                            )
                    }
                } finally {
                    if (read != null) finishReading(read)
                    releaseLocalWork(self)
                }
            }
        retainLocalWork(work)
        restoreJournal()
        work.start()
    }

    fun draftInput(key: String, source: String): DraftInput =
        DraftInput(key, source).also { it.bind(mutable.value.journal) }

    private fun DraftInput.bind(journal: ComposerJournal?) {
        if (journal == null || !source.startsWith("new:")) return
        bind(journal.entries[source]?.createdThreadId, journal.followUp)
    }

    private fun readingKeys(): Map<AttachmentRead, String> =
        if (reads.isEmpty()) emptyMap() else reads.mapValues { it.value.key }

    private fun startReading(selection: DraftInput): AttachmentRead {
        val read = AttachmentRead()
        selection.bind(mutable.value.journal)
        reads[read] = selection
        mutable.value = mutable.value.copy(readingAttachmentKeys = readingKeys())
        return read
    }

    private fun finishReading(read: AttachmentRead) {
        reads.remove(read)?.close()
        mutable.value = mutable.value.copy(readingAttachmentKeys = readingKeys())
    }

    // Preserve selection order even when the whole queue moves to the confirmed thread.
    private suspend fun awaitSelectionTurn(read: AttachmentRead) {
        uiState.first { state ->
            val keys = state.readingAttachmentKeys
            val key = keys.getValue(read)
            keys.entries.first { it.value == key }.key === read
        }
    }

    fun addAttachments(
        connection: Connection,
        selection: DraftInput,
        uris: List<Uri>,
        replacing: String? = null,
    ) =
        addAttachmentSources(
            connection,
            selection,
            uris.map { IncomingAttachmentSource(it) },
            replacing,
        )

    fun addAttachmentSources(
        connection: Connection,
        selection: DraftInput,
        incoming: List<IncomingAttachmentSource>,
        replacing: String? = null,
    ) {
        if (!connection.current()) return selection.close()
        val preparingLocal = !connection.hasRemoteService
        if (
            !preparingLocal &&
                (!connection.canUseRemote() || connection.service.attachmentService == null)
        )
            return selection.close()
        val contentSources = incoming.filter { it.uri.scheme.equals("content", ignoreCase = true) }
        if (contentSources.isEmpty()) return selection.close()
        val scope = if (preparingLocal) localScope else connection.scope
        val work =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                val read = startReading(selection)
                try {
                    restoreJournal()
                    restoring?.join()
                    if (!preparingLocal && !connection.current()) return@launch
                    val selected = store.readAttachmentMetadataSources(contentSources)
                    awaitSelectionTurn(read)
                    if (!preparingLocal && !connection.current()) return@launch
                    if (
                        preparingLocal &&
                            connections.isNotEmpty() &&
                            connections.all {
                                it.hasRemoteService && it.service.attachmentService == null
                            }
                    )
                        return@launch
                    val journal = mutable.value.journal ?: return@launch
                    val input = reads.getValue(read)
                    val key = input.key
                    if (journal.forkLocked(key)) return@launch
                    val draft = journal.drafts[key] ?: EditableComposerDraft()
                    val old = draft.attachments
                    val fresh = selected.map { it.second.attachment }
                    val attachments =
                        if (replacing == null) old + fresh
                        else {
                            val index = old.indexOfFirst { it.key == replacing }
                            if (index < 0) return@launch
                            old.take(index) + fresh + old.drop(index + 1)
                        }
                    val remote =
                        connection.takeIf { it.canUseRemote() }
                            ?: connections.firstOrNull { it.canUseRemote() }
                    putAttachments(remote, key, draft, attachments, input)
                    replacing?.let(attachmentUploads::discard)
                    selected.forEach { (incomingSource, resolved) ->
                        attachmentUploads.stage(
                            resolved.attachment,
                            incomingSource.uri,
                            incomingSource.permissionRetainer,
                            resolved.sniffStagedImage,
                        )
                    }
                } finally {
                    finishReading(read)
                    if (preparingLocal) releaseLocalWork(self)
                }
            }
        if (preparingLocal && !work.isCompleted) retainLocalWork(work)
    }

    private fun ComposerJournal.forkLocked(key: String) =
        key.startsWith(ForkDraftPrefix) && (key !in drafts || entries[key]?.pending != null)

    fun addVoice(
        connection: Connection,
        input: DraftInput,
        wav: ByteArray,
    ): String? {
        if (!connection.current()) return null
        val journal = mutable.value.journal ?: return null
        val draftKey = input.key
        if (journal.forkLocked(draftKey)) return null
        val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
        // A rejected first send can restore clips after capture starts. Keep the recording
        // and check the combined draft at send and sync time.
        if (wav.size.toLong() !in 1..MaxVoiceBytes) return null
        val clip =
            DraftChatAttachment(
                key = UUID.randomUUID().toString(),
                filename = "voice.wav",
                contentType = "audio/wav",
                size = wav.size.toLong(),
                voice = true,
            )
        putAttachments(connection, draftKey, draft, draft.attachments + clip, input)
        attachmentUploads.stageVoice(clip, wav)
        return clip.key
    }

    fun addCapturedPhoto(
        connection: Connection,
        selection: DraftInput,
        file: File,
        filename: String,
    ): Boolean {
        if (!connection.current()) return false
        fun deleteTempCapture() {
            val captureDir =
                try {
                    val capturesRoot = cameraCapturesRoot(store.cacheDir).canonicalFile
                    file.parentFile?.takeIf { it.canonicalFile.parentFile == capturesRoot }
                } catch (_: IOException) {
                    null
                }
            if (captureDir != null) captureDir.deleteRecursively() else file.delete()
        }
        val safeFilename =
            requireNotNull(validCameraCaptureFilename(filename)) {
                "Invalid camera capture filename"
            }
        val read = startReading(selection)
        val work =
            localScope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                var stagedKey: String? = null
                try {
                    restoreJournal()
                    restoring?.join()
                    awaitSelectionTurn(read)
                    val journal = mutable.value.journal ?: return@launch
                    val key = reads.getValue(read).key
                    if (journal.forkLocked(key)) return@launch
                    val rawSize =
                        withContext(store.dispatcher) {
                            if (!file.isFile) -1L else file.length()
                        }
                    if (rawSize <= 0L) return@launch
                    val attachmentKey = UUID.randomUUID().toString()
                    val attachment =
                        if (rawSize > MaxChatAttachmentBytes) {
                            DraftChatAttachment(
                                attachmentKey,
                                safeFilename,
                                "image/jpeg",
                                rawSize,
                                staged = false,
                                failure = AttachmentFailure.TooLarge,
                            )
                        } else {
                            val destination = attachmentUploads.file(attachmentKey)
                            try {
                                val size =
                                    moveCapturedAttachment(file, destination, store.dispatcher)
                                stagedKey = attachmentKey
                                DraftChatAttachment(
                                    attachmentKey,
                                    safeFilename,
                                    "image/jpeg",
                                    size,
                                    staged = true,
                                )
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: AttachmentTooLarge) {
                                DraftChatAttachment(
                                    attachmentKey,
                                    safeFilename,
                                    "image/jpeg",
                                    rawSize,
                                    staged = false,
                                    failure = AttachmentFailure.TooLarge,
                                )
                            } catch (_: AttachmentSourceUnavailable) {
                                return@launch
                            } catch (_: IOException) {
                                DraftChatAttachment(
                                    attachmentKey,
                                    safeFilename,
                                    "image/jpeg",
                                    rawSize,
                                    staged = false,
                                    failure = AttachmentFailure.SourceUnavailable,
                                )
                            }
                        }
                    val latestJournal = mutable.value.journal ?: return@launch
                    val input = reads.getValue(read)
                    val latestKey = input.key
                    if (latestJournal.forkLocked(latestKey)) return@launch
                    val draft = latestJournal.drafts[latestKey] ?: EditableComposerDraft()
                    val remote = connections.firstOrNull {
                        it.canUseRemote() && it.service.attachmentService != null
                    }
                    putAttachments(remote, latestKey, draft, draft.attachments + attachment, input)
                    stagedKey = null
                    if (attachment.failure == null && remote != null) {
                        attachmentUploads.start(remote, attachment)
                    }
                } finally {
                    val orphanStagedKey = stagedKey
                    try {
                        withContext(NonCancellable + store.dispatcher) {
                            deleteTempCapture()
                            orphanStagedKey?.let { attachmentUploads.file(it).delete() }
                        }
                    } finally {
                        finishReading(read)
                        releaseLocalWork(self)
                    }
                }
            }
        retainLocalWork(work)
        restoreJournal()
        work.start()
        return true
    }

    fun removeAttachment(connection: Connection, key: String, source: String?) {
        if (!connection.current()) return
        val (draftKey, draft) = attachmentDraft(key) ?: return
        if (draftKey == "new:" && source != null)
            mutable.value.journal?.followUp?.editedFrom(source)
        putAttachments(connection, draftKey, draft, draft.attachments.filterNot { it.key == key })
        attachmentUploads.discard(key)
    }

    fun retryAttachment(connection: Connection, key: String) {
        val attachment =
            attachmentDraft(key)?.value?.attachments?.firstOrNull { it.key == key } ?: return
        attachmentUploads.retry(connection, attachment)
    }

    // The journal survives cache eviction. Only retire sources that still match the failed rows
    // we checked, since a retry or replacement can finish while the file check is running.
    suspend fun checkFailedUploads(
        connection: Connection,
        draftKey: String,
        failed: List<DraftChatAttachment>,
    ) {
        val missing =
            withContext(store.dispatcher) {
                failed.filterNot { attachmentFile(it.key).isFile }.toSet()
            }
        if (missing.isEmpty() || !connection.current()) return
        val draft = mutable.value.journal?.drafts?.get(draftKey) ?: return
        val attachments =
            draft.attachments.map {
                if (it in missing)
                    it.copy(staged = false, failure = AttachmentFailure.SourceUnavailable)
                else it
            }
        if (attachments != draft.attachments)
            putAttachments(connection, draftKey, draft, attachments)
    }

    private fun attachmentDraft(key: String): Map.Entry<String, EditableComposerDraft>? =
        mutable.value.journal?.drafts?.entries?.firstOrNull { (_, draft) ->
            draft.attachments.any { it.key == key }
        }

    private fun putAttachments(
        connection: Connection?,
        draftKey: String,
        draft: EditableComposerDraft,
        attachments: List<DraftChatAttachment>,
        input: DraftInput? = null,
    ) {
        val journal = mutable.value.journal ?: return
        if (draftKey == "new:" && input != null) journal.followUp?.attached(input)
        replace(
            journal.copy(
                drafts =
                    journal.drafts +
                        (draftKey to
                            draft.copy(
                                attachments = attachments,
                                dirty = true,
                                revision = draft.revision + 1,
                            )),
            ),
        )
        if (attachments.all { it.reference != null }) {
            val remote = connection ?: connections.firstOrNull { it.canUseRemote() }
            if (remote != null)
                serverTarget(draftKey)?.let { draftSynchronizer.synchronize(remote, it) }
        }
    }

    private fun updateAttachment(
        connection: Connection?,
        key: String,
        transform: (DraftChatAttachment) -> DraftChatAttachment,
    ): DraftChatAttachment? {
        if (connection?.current() == false) return null
        val (draftKey, draft) = attachmentDraft(key) ?: return null
        val updated = transform(draft.attachments.first { it.key == key })
        putAttachments(
            connection,
            draftKey,
            draft,
            draft.attachments.map {
                if (it.key == key) updated else it
            },
        )
        return updated
    }

    private fun setAttachmentProgress(key: String, percent: Int?) {
        val state = mutable.value
        if (state.attachmentProgress[key] == percent) return
        mutable.value =
            state.copy(
                attachmentProgress =
                    if (percent == null) state.attachmentProgress - key
                    else state.attachmentProgress + (key to percent),
            )
    }

    private fun restoreCompatibleDraft(target: ComposerTarget) {
        val state = mutable.value
        val journal = state.journal ?: return
        val key = journal.compatibleDraftKey(target) ?: return
        val draftKey = state.draftKey(target)
        val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
        if (draft.text.isNotEmpty() || draft.hasContent) return
        if (draftKey == "new:") journal.followUp?.editedFrom(target.key)
        replace(
            journal.copy(
                legacyDrafts = journal.legacyDrafts - key,
                drafts =
                    journal.drafts +
                        (draftKey to draft.editedText(journal.legacyDrafts.getValue(key))),
            ),
        )
    }

    private fun serverTarget(key: String): ServerDraftTarget? =
        when {
            key.startsWith("thread:") -> ServerDraftTarget(key.removePrefix("thread:"))
            key == "new:" -> ServerDraftTarget()
            else -> null
        }

    private fun syncStatus(key: String, status: ComposerSync) {
        mutable.value =
            mutable.value.copy(synchronization = mutable.value.synchronization + (key to status))
    }

    fun beginNew(connection: Connection, projectId: String?) {
        if (!connection.current()) return
        val target = ComposerTarget(projectId = projectId)
        val journal = mutable.value.journal
        if (journal == null) {
            queueOpening(OpeningComposerAction.BeginNew(target))
            return
        }
        val updated = journal.beginNew(target.key)
        if (updated !== journal) replace(updated)
    }

    private fun queueOpening(action: OpeningComposerAction) {
        val state = mutable.value
        val opening = state.openingActions
        if (opening.isEmpty()) store.retainOpeningWrite(checkNotNull(restoring))
        val last = opening.lastOrNull()
        val actions =
            if (
                action is OpeningComposerAction.Edit &&
                    last is OpeningComposerAction.Edit &&
                    last.target == action.target
            )
                opening.dropLast(1) + action
            else opening + action
        mutable.value = state.copy(openingActions = actions)
    }

    private fun ComposerJournal.beginNew(key: String): ComposerJournal {
        val old = entries[key] ?: return this
        val clearDestination =
            drafts["new:"]?.hasContent != true &&
                (old.sendDestination != null || old.destinationUnavailable)
        if (old.pending != null || old.createdThreadId == null && !clearDestination) return this
        return withEntry(
            key,
            old.copy(
                createdThreadId = null,
                createdModel = null,
                sendDestination = null,
                destinationUnavailable = false,
            ),
        )
    }

    fun selectDestination(
        connection: Connection,
        target: ComposerTarget,
        destination: DraftSendDestination,
    ) {
        if (!connection.current() || target.threadId != null || target.suggestionId != null) return
        val state = mutable.value
        if (state.journal == null) return
        val entry = state.entry(target)
        if (!state.firstInputPending && entry.createdThreadId == null)
            put(
                target.key,
                entry.copy(sendDestination = destination, destinationUnavailable = false),
            )
    }

    fun recoverDeletedProjectNewChat(
        connection: Connection,
        target: ComposerTarget,
        list: ChatListUiState,
        deletingProjectId: String?,
    ): Boolean {
        if (!connection.current() || target.threadId != null || target.suggestionId != null)
            return false
        val state = mutable.value
        val journal = state.journal ?: return false
        val current = journal.entries[target.key] ?: ComposerEntry()
        if (
            current.pending != null ||
                current.createdThreadId != null ||
                current.destinationUnavailable
        )
            return false
        val selected = current.sendDestination
        val effectiveProjectId = if (selected != null) selected.projectId else target.projectId
        fun isDeleted(id: String): Boolean =
            id !in journal.awaitingProjectChildren &&
                if (deletingProjectId != null) id == deletingProjectId
                else
                    list.projectList.isDeleting(id) ||
                        (list.projectsSource == ChatListSource.Network &&
                            list.projectsPhase == ChatReadPhase.Ready &&
                            list.projects.none { it.id == id })
        val deletedProjectId =
            effectiveProjectId?.takeIf(::isDeleted)
                ?: target.projectId?.takeIf(::isDeleted)
                ?: return false
        if (state.firstInputPending) return false
        val workspaceKey = ComposerTarget().key
        val migratedDestination =
            when {
                effectiveProjectId == deletedProjectId -> null
                target.projectId == deletedProjectId && selected != null ->
                    selected.takeIf { it.projectId != null || it.projectName != null }
                else -> return false
            }
        var updated = journal
        if (target.key != workspaceKey && current.sendDestination != null) {
            updated = updated.withEntry(target.key, current.copy(sendDestination = null))
        }
        val workspaceEntry = updated.entries[workspaceKey] ?: ComposerEntry()
        if (
            workspaceEntry.pending == null &&
                workspaceEntry.createdThreadId == null &&
                !workspaceEntry.destinationUnavailable &&
                workspaceEntry.sendDestination != migratedDestination
        ) {
            updated =
                updated.withEntry(
                    workspaceKey,
                    workspaceEntry.copy(sendDestination = migratedDestination),
                )
        }
        if (updated !== journal) replace(updated)
        return true
    }

    fun acknowledgeProjectChildren(connection: Connection, children: Map<String, NewProjectChild>) {
        if (!connection.current()) return
        val journal = mutable.value.journal ?: return
        val ids =
            children.filter { (id, child) -> journal.awaitingProjectChildren[id] == child }.keys
        if (ids.isNotEmpty())
            replace(journal.copy(awaitingProjectChildren = journal.awaitingProjectChildren - ids))
    }

    fun acknowledge(connection: Connection, threadId: String) {
        if (!connection.current()) return
        val journal = mutable.value.journal ?: return
        journal.entries
            .filterValues { it.createdThreadId == threadId }
            .forEach { (key, entry) ->
                put(
                    key,
                    entry.copy(createdThreadId = null, createdModel = null, sendDestination = null),
                )
            }
    }

    private fun checkingTargets() =
        operations.values.filter { it.checking }.mapTo(hashSetOf()) { it.key }

    private fun begin(
        connection: Connection,
        key: String,
        checking: Boolean = false,
        recovery: Pair<RecoverySelection, RecoveryOperationPhase>? = null,
    ): Operation? {
        if (!connection.canUseRemote() || mutable.value.journal == null) return null
        operations[key]?.let { previous ->
            // A previous accepted input's replaceable read never owns the next user send.
            if (
                !checking &&
                    previous.checking &&
                    mutable.value.journal?.entries?.get(key)?.pending == null
            ) {
                operations.remove(key)
                previous.job?.cancel()
            } else return null
        }
        return Operation(key, connection, checking, recovery).also {
            operations[key] = it
            mutable.value =
                mutable.value.copy(
                    busy = operations.keys.toSet(),
                    checking = checkingTargets(),
                    recovering =
                        recovery?.let { mutable.value.recovering + it } ?: mutable.value.recovering,
                    recoveryFailures = mutable.value.recoveryFailures - key,
                    recoveryResetNewerMessage = mutable.value.recoveryResetNewerMessage - key,
                )
        }
    }

    fun editDraftModel(
        connection: Connection,
        target: ComposerTarget,
        selection: DraftModelSelection,
    ) {
        val state = mutable.value
        val journal = state.journal ?: return
        if (
            !connection.current() ||
                !state.canEditDraftModel(target) ||
                state.draftModel(target) == selection
        )
            return
        if (target.fork != null) {
            val entry = state.entry(target).copy(text = "", forkModel = selection)
            mutable.value =
                state.copy(
                    journal = journal.copy(entries = journal.entries + (target.key to entry)),
                )
        } else replace(journal.copy(newChatModel = selection))
    }

    fun send(
        connection: Connection,
        target: ComposerTarget,
        options: DefaultModelOptions? = null,
        skip: AttachmentSkip? = null,
    ) {
        val state = mutable.value
        if (!state.canSend(target) || state.attachmentSkip(target) != skip || !connection.current())
            return
        val op = begin(connection, target.key) ?: return
        val journal = checkNotNull(mutable.value.journal)
        val entry = mutable.value.entry(target)
        val draftKey = mutable.value.draftKey(target)
        val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
        val uploaded = draft.attachments.filter { it.reference != null }
        val hasVoice = uploaded.any { it.voice }
        if (hasVoice) {
            for (clip in uploaded) {
                val seconds = clip.voiceDurationSeconds ?: continue
                sentVoiceDurations.put(checkNotNull(clip.reference).id, seconds)
            }
        }
        val attachments = uploaded.filterNot { it.voice }.map { checkNotNull(it.reference) }
        val hasBody = !entry.text.isBlankWebDraft() || draft.mentions.isNotEmpty()
        val hasText = hasBody || hasVoice || draft.hasFeedback || draft.hasStructuredContent
        val structuredMessage =
            if (
                hasVoice ||
                    draft.structuredParts != null ||
                    draft.mentions.isNotEmpty() ||
                    draft.hasFeedback
            )
                wireMessage(draft.sendMessageParts())
            else null
        val threadId = target.threadId ?: newProjectOperationId(store.wallMillis())
        val eventId = UUID.randomUUID().toString()
        val draftModel = state.draftModel(target).takeIf { target.threadId == null }
        val pending =
            PendingText(
                    eventId,
                    threadId,
                    null,
                    SendRequestVariant1(
                        prompt =
                            if (draft.hasFeedback) {
                                draft.sendPromptText(
                                    voicePrompt = store.voicePrompt,
                                    attachmentOnlyPrompt = AttachmentOnlyPrompt,
                                    hasVoice = hasVoice,
                                )
                            } else if (hasBody) composerPromptText(entry.text, draft.mentions)
                            else if (hasVoice) store.voicePrompt else AttachmentOnlyPrompt,
                        threadId = threadId,
                        clientEventId = eventId,
                        chatThreadSortEventId = UUID.randomUUID().toString(),
                        hasTextContent = hasText,
                        userMessage =
                            structuredMessage
                                ?: SendRequestVariant1UserMessage(
                                    CanonicalInteger1,
                                    buildList {
                                        if (hasText)
                                            add(
                                                SendRequestVariant1UserMessagePartsItemVariant1(
                                                    SendRequestVariant1UserMessagePartsItemVariant1Type
                                                        .TEXT,
                                                    entry.text,
                                                ),
                                            )
                                        attachments.forEach { add(it.part()) }
                                    },
                                ),
                    ),
                    TextStage.Prepared,
                    started = if (target.threadId == null) null else store.sendClock.markNow(),
                    attachmentReferences = attachments,
                    attachmentFiles =
                        uploaded
                            .filter { it.staged }
                            .associate {
                                checkNotNull(it.reference).id to attachmentFile(it.key)
                            },
                )
                .let { input ->
                    if (target.threadId != null) input
                    else {
                        val choice = entry.sendDestination ?: DraftSendDestination(target.projectId)
                        val model = draftModel?.applyTo(CreateThreadRequest(), options)
                        val destination =
                            when {
                                choice.projectName != null ->
                                    SendRequestVariant4DestinationVariant3(
                                        SendRequestVariant4DestinationVariant3Kind.NEW_PROJECT,
                                        newProjectOperationId(store.wallMillis()),
                                        choice.projectName,
                                    )
                                choice.projectId != null ->
                                    SendRequestVariant4DestinationVariant2(
                                        SendRequestVariant4DestinationVariant2Kind.PROJECT,
                                        choice.projectId,
                                    )
                                else ->
                                    SendRequestVariant4DestinationVariant1(
                                        SendRequestVariant4DestinationVariant1Kind.OUTSIDE,
                                    )
                            }
                        input.copy(
                            firstInput =
                                PendingFirstInput(
                                    request =
                                        SendRequestVariant4(
                                            clientThreadId = threadId,
                                            clientEventId = eventId,
                                            chatThreadEventId = UUID.randomUUID().toString(),
                                            chatThreadSortEventId =
                                                input.send.chatThreadSortEventId,
                                            sourceRunId = target.fork?.runId,
                                            sourceEventId = target.fork?.eventId,
                                            prompt = input.send.prompt,
                                            userMessage = input.send.userMessage,
                                            hasTextContent = input.send.hasTextContent,
                                            model = model?.model ?: CanonicalOptional.Absent,
                                            runOptions =
                                                model?.let {
                                                    SendRequestVariant1RunOptions(
                                                        reasoningEffort =
                                                            it.reasoningEffort?.let { effort ->
                                                                SendRequestVariant1RunOptionsReasoningEffort
                                                                    .valueOf(effort.name)
                                                            },
                                                        codexServiceTier =
                                                            SendRequestVariant1RunOptionsCodexServiceTier
                                                                .FAST
                                                                .takeIf { _ ->
                                                                    (it.serviceTier
                                                                            as?
                                                                            CanonicalOptional.Present)
                                                                        ?.value != null
                                                                },
                                                    )
                                                },
                                            destination = destination,
                                        ),
                                    draft = draft.copy(attachments = uploaded),
                                    followUp =
                                        if (draftKey == "new:") FollowUpDraft(target.key) else null,
                                ),
                        )
                    }
                }
        userInitiatedEventIds.add(pending.eventId)
        replace(
            journal.copy(
                entries =
                    journal.entries +
                        (op.key to
                            entry.copy(
                                text = "",
                                pending = pending,
                                receipt = null,
                                forkRejected = false,
                            )),
                drafts = journal.drafts + (draftKey to draft.cleared()),
            ),
        )
        skip?.attachments?.forEach { attachmentUploads.discard(it.key) }
        if (pending.firstInput == null && draft.sync == null)
            serverTarget(draftKey)?.let { draftSynchronizer.synchronize(connection, it) }
        dispatch(op)
    }

    fun retryRejectedSend(connection: Connection, threadId: String, eventId: String) {
        val state = mutable.value
        if (!state.canRetryRejectedSend(threadId, eventId)) return
        val pending = checkNotNull(state.receiptMessages[eventId]?.rejectedSend)
        val target = ComposerTarget(threadId)
        val op = begin(connection, target.key) ?: return
        userInitiatedEventIds.add(pending.eventId)
        put(target.key, state.entry(target).copy(pending = pending, receipt = null))
        dispatch(op)
    }

    private suspend fun requireDurableReset(op: Operation, attempt: ComposerRecovery) {
        val saved = store.load(identity)
        requireCurrent(op)
        if (
            !saved.durable ||
                saved.journal.entries[op.key]?.recovery != attempt.forJournal() ||
                mutable.value.journal?.entries?.get(op.key)?.recovery != attempt
        )
            throw IOException("Exact reset intent is not durable")
    }

    private fun prepareRecovery(op: Operation, attempt: ComposerRecovery) {
        val entry = mutable.value.journal?.entries?.get(op.key) ?: ComposerEntry()
        put(op.key, entry.copy(recovery = attempt))
        if (attempt.reset != null && attempt.reset != entry.recovery?.reset)
            op.unsentReset = UnsentReset(entry.recovery, attempt)
    }

    private fun restoreUnsentReset(op: Operation) {
        val unsent = op.unsentReset ?: return
        op.unsentReset = null
        val entry = mutable.value.journal?.entries?.get(op.key) ?: return
        if (entry.recovery == unsent.prepared) put(op.key, entry.copy(recovery = unsent.previous))
    }

    fun recover(
        connection: Connection,
        target: ComposerTarget,
        failureId: String,
        reset: Boolean,
        confirmedAccount: String? = null,
        originalResetKey: String? = null,
    ) {
        val recovery = connection.recovery ?: return
        val selected =
            recovery.selection()?.takeIf {
                it.failureId == failureId && it.threadId == target.threadId
            } ?: return
        val state = mutable.value
        if (state.journal == null || state.entry(target).pending != null) return
        val previous = state.entry(target).recovery
        if (previous?.selection == selected && state.hasRejectedContinuation(previous)) return
        val generation = recovery.generation
        val displayed = recovery.uiState.value.data?.takeIf { it.selection == selected }
        val expectedAccount =
            previous?.takeIf { it.selection == selected && it.outcome == null }?.reset?.accountId
                ?: displayed?.resetAccount?.id
        if (reset && expectedAccount == null) return
        if (confirmedAccount != null && expectedAccount != confirmedAccount) return
        val unconfirmed = previous?.takeIf { it.outcome == null }?.reset
        if (confirmedAccount != null && unconfirmed != null) return
        if (originalResetKey != null && unconfirmed?.idempotencyKey != originalResetKey) return
        if (previous?.submitted == true && previous.selection == selected) return
        if (previous?.reset != null && previous.outcome == null && previous.selection != selected)
            return
        val phase =
            when {
                reset && unconfirmed != null -> RecoveryOperationPhase.CheckingReset
                reset -> RecoveryOperationPhase.Resetting
                else -> RecoveryOperationPhase.Preparing
            }
        val op = begin(connection, target.key, recovery = selected to phase) ?: return
        op.job =
            connection.scope.launch {
                try {
                    val data = recovery.validate(selected, generation)
                    requireCurrent(op)
                    if (!data.canSend) throw RecoveryUnavailable()
                    if (reset && data.account?.id != expectedAccount) throw RecoveryUnavailable()
                    var attempt =
                        mutable.value.entry(target).recovery?.takeIf { it.selection == selected }
                    if (
                        attempt?.reset != null &&
                            attempt.outcome != null &&
                            attempt.reset.accountId != data.account?.id
                    ) {
                        // The previous reset is settled and no input was dispatched. A fresh
                        // displayed account choice starts its own intent, never inherits that
                        // reset.
                        if (displayed == null || displayed.account?.id != data.account?.id)
                            throw RecoveryUnavailable()
                        attempt = null
                    }
                    if (attempt == null) {
                        if (reset && data.resetAccount == null) throw RecoveryUnavailable()
                        attempt =
                            ComposerRecovery(
                                selected,
                                newContinuation(data),
                                if (reset) newRecoveryReset(data) else null,
                            )
                        prepareRecovery(op, attempt)
                    } else if (
                        reset &&
                            (attempt.reset == null ||
                                attempt.outcome == SubscriptionResetOutcome.NOCREDIT)
                    ) {
                        // A new explicit choice is safe before input dispatch when no reset was
                        // attempted or noCredit definitively spent nothing. Keep the input UUIDs.
                        if (data.resetAccount == null) throw RecoveryUnavailable()
                        attempt =
                            attempt.copy(
                                send = attempt.send ?: newContinuation(data),
                                reset = newRecoveryReset(data),
                                outcome = null,
                            )
                        prepareRecovery(op, attempt)
                    }
                    val resetIntent = attempt.reset
                    if (resetIntent != null && attempt.outcome == null) {
                        if (
                            !reset ||
                                data.account?.id != resetIntent.accountId ||
                                data.classification.kind != FailureKind.Usage ||
                                data.classification.framework != RecoveryFramework.Codex ||
                                data.classification.limit == RecoveryLimit.Model
                        )
                            throw RecoveryUnavailable()
                        requireDurableReset(op, attempt)
                        recovery.requireWritable(selected, generation)
                        // From this call onward the outcome may be unknown. Never restore the
                        // previous intent after a reset could have reached the provider.
                        op.unsentReset = null
                        val result =
                            recovery.service.resetSubscription(
                                resetIntent.accountId,
                                resetIntent.idempotencyKey,
                            )
                        requireCurrent(op)
                        attempt = attempt.copy(outcome = result.outcome)
                        put(op.key, mutable.value.entry(target).copy(recovery = attempt))
                    }
                    if (reset && attempt.outcome == SubscriptionResetOutcome.NOCREDIT) return@launch
                    val confirmedReset =
                        attempt.reset != null &&
                            attempt.outcome != null &&
                            attempt.outcome != SubscriptionResetOutcome.NOCREDIT
                    if (confirmedReset && mutable.value.entry(target).pending != null) {
                        markRecoveryResetNewerMessage(op.key, selected)
                        return@launch
                    }
                    val current =
                        try {
                            recovery.validate(selected, generation)
                        } catch (_: RecoverySupersededByNewerMessage) {
                            if (confirmedReset) {
                                markRecoveryResetNewerMessage(op.key, selected)
                                return@launch
                            }
                            throw RecoveryUnavailable()
                        } catch (unavailable: RecoveryUnavailable) {
                            if (confirmedReset && recovery.hasNewerMessage(selected)) {
                                requireCurrent(op)
                                markRecoveryResetNewerMessage(op.key, selected)
                                return@launch
                            }
                            throw unavailable
                        }
                    requireCurrent(op)
                    if (
                        confirmedReset &&
                            (current.hasQueuedMessage ||
                                mutable.value.entry(target).pending != null)
                    ) {
                        markRecoveryResetNewerMessage(op.key, selected)
                        return@launch
                    }
                    if (
                        !current.canSend ||
                            mutable.value.entry(target).pending != null ||
                            attempt.reset != null && current.account?.id != attempt.reset.accountId
                    )
                        throw RecoveryUnavailable()
                    val send = attempt.send ?: newContinuation(current)
                    val pending =
                        PendingText(
                            checkNotNull(send.clientEventId),
                            selected.threadId,
                            null,
                            send,
                            TextStage.Prepared,
                            started = store.sendClock.markNow(),
                        )
                    put(
                        op.key,
                        mutable.value
                            .entry(target)
                            .copy(
                                pending = pending,
                                recovery = attempt.copy(send = send),
                                receipt = null,
                            ),
                    )
                    mutable.value =
                        mutable.value.copy(recovering = mutable.value.recovering - selected)
                    deliverAutomatically(op)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    fail(op, error)
                } finally {
                    finish(op)
                }
            }
    }

    fun reconcileRecovery(connection: Connection, checkpoint: HistoryCheckpoint) {
        if (!connection.current()) return
        val key = "thread:${checkpoint.threadId}"
        val entry = mutable.value.journal?.entries?.get(key) ?: return
        val recovery = entry.recovery ?: return
        if (entry.pending != null) return
        val id = recovery.send?.clientEventId ?: return
        if (checkpoint.rows.any { it.id == id || it.revokesId == id })
            put(key, entry.copy(recovery = null))
    }

    fun reconcileMessages(
        connection: Connection,
        threadId: String,
        transcript: HistoryTranscript,
    ) {
        if (!connection.current()) return
        val state = mutable.value
        val matched =
            state.receiptMessages.values
                .filter { it.threadId == threadId && transcript.hasSettledInput(it.eventId) }
                .map { it.eventId }
        if (matched.isNotEmpty())
            mutable.value = state.copy(receiptMessages = state.receiptMessages - matched)
        for (op in operations.values.toList()) {
            val pending = mutable.value.journal?.entries?.get(op.key)?.pending ?: continue
            if (
                (pending.started == null && pending.firstInput == null) ||
                    pending.threadId != threadId ||
                    pending.eventId !in transcript.persistedIds ||
                    !current(op)
            )
                continue
            settle(op, pending, TextDisposition.Accepted, transcript = transcript)
            finish(op)
            op.job?.cancel()
        }
        val retained =
            mutable.value.journal?.entries?.entries?.firstOrNull { (key, entry) ->
                val pending = entry.pending
                pending?.firstInput?.confirmationOnly == true &&
                    pending.threadId == threadId &&
                    pending.eventId in transcript.persistedIds &&
                    key !in operations
            } ?: return
        val op = begin(connection, retained.key, checking = true) ?: return
        try {
            settle(
                op,
                checkNotNull(retained.value.pending),
                TextDisposition.Accepted,
                transcript = transcript,
            )
        } finally {
            finish(op)
        }
    }

    private fun resumeSends(connection: Connection) {
        mutable.value.journal?.entries?.forEach { (key, entry) ->
            if (key in operations) return@forEach
            val pending = entry.pending ?: return@forEach
            if (pending.started != null || pending.firstInput != null)
                begin(connection, key)?.let(::dispatch)
        }
    }

    private suspend fun durable(op: Operation, pending: PendingText) {
        val saved = store.load(identity)
        requireCurrent(op)
        if (
            !saved.durable ||
                saved.journal.entries[op.key]?.pending != pending ||
                mutable.value.journal?.entries?.get(op.key)?.pending != pending
        )
            throw IOException("Exact pending input is not durable")
    }

    private fun stage(op: Operation, pending: PendingText, stage: TextStage): PendingText =
        pending.copy(stage = stage).also { updatePending(op.key, it) }

    private fun updatePending(key: String, pending: PendingText) {
        val state = mutable.value
        val journal = checkNotNull(state.journal)
        val entry = checkNotNull(journal.entries[key])
        check(entry.pending?.eventId == pending.eventId)
        val next = entry.copy(pending = pending)
        if (pending.started == null && pending.firstInput == null) put(key, next)
        else {
            mutable.value =
                state.copy(journal = journal.copy(entries = journal.entries + (key to next)))
        }
    }

    private fun dispatch(op: Operation) {
        op.job =
            op.connection.scope.launch {
                try {
                    val entry = checkNotNull(mutable.value.journal?.entries?.get(op.key))
                    val pending = checkNotNull(entry.pending)
                    if (op.key.startsWith(SuggestionDraftPrefix))
                        deliverSuggestion(op, pending, custom = entry.suggestionOption == "custom")
                    else if (pending.firstInput != null) deliverFirstInput(op)
                    else deliverAutomatically(op)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    fail(op, error)
                } finally {
                    finish(op)
                }
            }
    }

    private class DeliveryRetry(val afterSeconds: Long? = null)

    /**
     * A delivery attempt either requests another iteration or finishes. Each route owns its
     * authorization, readback and replay decisions.
     */
    private suspend inline fun retryDelivery(
        op: Operation,
        attempt: (PendingText) -> DeliveryRetry?,
    ) {
        var retryIndex = 0
        while (true) {
            requireCurrent(op)
            val pending = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
            val retry = attempt(pending) ?: return
            delay(continuousRetryDelayMillis(retryIndex, retry.afterSeconds))
            retryIndex = nextContinuousRetryIndex(retryIndex, retry.afterSeconds)
        }
    }

    private fun showExistingChatActivity(op: Operation, pending: PendingText) {
        if (pending.createsChat) return
        val sortEventId = pending.send.chatThreadSortEventId ?: return
        op.connection.chatList?.showOutgoingActivity(pending.threadId, sortEventId)
    }

    private suspend fun deliverSuggestion(op: Operation, initial: PendingText, custom: Boolean) {
        op.inputMayHaveBeenSent = initial.stage == TextStage.Sending
        val service = op.connection.service
        showExistingChatActivity(op, initial)
        retryDelivery(op) { pending ->
            val checking = op.inputMayHaveBeenSent
            var reading = checking
            var observation: InputObservation? = null
            try {
                if (checking) observation = readInput(op, pending.threadId, pending.eventId)
                reading = false
                val disposition = observation?.disposition
                val canPost = !checking || pending.canReplayDirection(store.wallMillis())
                if (
                    disposition != null &&
                        (!custom || disposition == TextDisposition.Rejected || !canPost)
                ) {
                    settle(op, pending, disposition)
                    return@retryDelivery null
                }
                if (canPost) {
                    val sending =
                        if (checking) pending
                        else {
                            val prepared = createInputThread(op, pending, service::createThread)
                            prepared
                                .copy(
                                    stage = TextStage.Sending,
                                    directionDispatchAtMillis = store.wallMillis(),
                                )
                                .also {
                                    updatePending(op.key, it)
                                    durable(op, it)
                                }
                        }
                    op.inputMayHaveBeenSent = true
                    // For a custom direction, the same-ID replay can complete its feed receipt.
                    val receipt = service.sendInput(sending.send)
                    requireCurrent(op)
                    if (receipt.threadId != sending.threadId)
                        throw ApiFailure.IncompatibleResponse()
                    settle(
                        op,
                        sending,
                        disposition ?: TextDisposition.Accepted,
                    )
                    return@retryDelivery null
                }
                DeliveryRetry()
            } catch (error: ApiFailure) {
                requireCurrent(op)
                observation?.disposition?.let {
                    settle(op, pending, it)
                    report(op.connection, error)
                    return@retryDelivery null
                }
                // Rejection of a replay says nothing about acceptance of the earlier attempt.
                if (!checking && error.definitelyUnsentSuggestion(custom)) {
                    op.inputMayHaveBeenSent = false
                    throw error
                }
                if (
                    error.isWorkspaceSessionFailure() ||
                        reading && error is ApiFailure.Http && error.status in setOf(403, 404)
                )
                    throw error
                DeliveryRetry(error.retryAfterSeconds())
            }
        }
    }

    private fun ApiFailure.definitelyUnsentSuggestion(custom: Boolean): Boolean =
        when (this) {
            is ApiFailure.Network -> custom && connectionFailed
            is ApiFailure.Http -> status != 425 && (definitivelyRejectedWrite() || status == 409)
            else -> definitivelyRejectedWrite()
        }

    private suspend fun deliverFirstInput(op: Operation) {
        retryDelivery(op) { pending ->
            val replay = pending.stage == TextStage.Sending
            var sending = if (replay) pending else stage(op, pending, TextStage.Sending)
            op.inputMayHaveBeenSent = replay
            try {
                if (replay) {
                    sending = restrictFirstInputReplay(op, sending)
                    val observed =
                        readInput(op, sending.threadId, sending.eventId, firstInput = true)
                    observed?.disposition?.let {
                        settle(op, sending, it)
                        return@retryDelivery null
                    }
                    // The safe replay window can close while the read is in flight.
                    sending = restrictFirstInputReplay(op, sending)
                }
                val firstInput = checkNotNull(sending.firstInput)
                if (!firstInput.confirmationOnly) {
                    op.inputMayHaveBeenSent = true
                    try {
                        val receipt = op.connection.service.sendFirstInput(firstInput.request)
                        requireCurrent(op)
                        if (receipt.threadId != sending.threadId)
                            throw ApiFailure.IncompatibleResponse()
                        settle(op, sending, TextDisposition.Accepted)
                        return@retryDelivery null
                    } catch (error: ApiFailure.Http) {
                        requireCurrent(op)
                        // The server can reject an expired identity before it looks up acceptance.
                        if (
                            replay &&
                                error.status == 409 &&
                                (error.code == "CONFLICT" || error.code == null)
                        ) {
                            keepFirstInputUnconfirmed(op, sending)
                            return@retryDelivery DeliveryRetry(error.retryAfterSeconds())
                        } else if (
                            error.status in 400..499 &&
                                error.status !in setOf(401, 408, 425, 429) &&
                                error.code != "PROJECT_ORDER_CHANGED"
                        ) {
                            rejectFirstInput(op, sending, error)
                            return@retryDelivery null
                        } else throw error
                    }
                }
                DeliveryRetry()
            } catch (error: ApiFailure) {
                requireCurrent(op)
                if (
                    error.isWorkspaceSessionFailure() ||
                        error is ApiFailure.Http && error.status == 403
                ) {
                    // A read denial leaves earlier delivery unknown.
                    userInitiatedEventIds.remove(sending.eventId)
                    val entry = checkNotNull(mutable.value.journal?.entries?.get(op.key))
                    put(op.key, entry.copy(pending = null))
                    op.connection.onFailure(error)
                    return@retryDelivery null
                }
                DeliveryRetry(error.retryAfterSeconds())
            }
        }
    }

    private fun restrictFirstInputReplay(op: Operation, pending: PendingText): PendingText {
        val firstInput = checkNotNull(pending.firstInput)
        return if (firstInput.confirmationOnly || firstInput.canReplayAt(store.wallMillis()))
            pending
        else keepFirstInputUnconfirmed(op, pending)
    }

    private fun keepFirstInputUnconfirmed(op: Operation, pending: PendingText): PendingText {
        val firstInput = checkNotNull(pending.firstInput)
        return pending.copy(firstInput = firstInput.copy(confirmationOnly = true)).also {
            updatePending(op.key, it)
        }
    }

    private fun rejectFirstInput(op: Operation, pending: PendingText, error: ApiFailure.Http) {
        userInitiatedEventIds.remove(pending.eventId)
        val journal = checkNotNull(mutable.value.journal)
        val entry = checkNotNull(journal.entries[op.key])
        val draft = checkNotNull(pending.firstInput).draft
        if (op.key.startsWith(ForkDraftPrefix)) {
            if (op.key !in journal.drafts) {
                put(op.key, ComposerEntry())
                deleteSentAttachmentFiles(pending)
            } else {
                val rejected = entry.copy(pending = null, forkRejected = true)
                replace(
                    journal.copy(
                        entries = journal.entries + (op.key to rejected),
                        drafts = journal.drafts + (op.key to draft),
                    ),
                )
            }
            if (error.code == "PROJECT_DESTINATION_UNAVAILABLE")
                op.connection.chatList?.invalidateProjectMetadata()
            return
        }
        val currentDraft = journal.drafts["new:"] ?: EditableComposerDraft()
        val restored = draft.mergeRejectedWith(currentDraft)
        val unavailable = error.code == "PROJECT_DESTINATION_UNAVAILABLE"
        replace(
            journal.copy(
                entries =
                    journal.entries +
                        (op.key to
                            entry.copy(
                                pending = null,
                                destinationUnavailable = unavailable,
                            )),
                drafts =
                    journal.drafts +
                        ("new:" to
                            restored.copy(
                                dirty = true,
                                revision = currentDraft.revision + 1,
                            )),
            ),
        )
        draftSynchronizer.synchronize(op.connection, ServerDraftTarget())
        if (unavailable) op.connection.chatList?.invalidateProjectMetadata()
        op.connection.publishFirstSendFailure(
            op.key,
            if (unavailable) R.string.composer_project_target_unavailable
            else R.string.composer_first_send_rejected,
        )
    }

    private suspend fun deliverAutomatically(op: Operation) {
        val first = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
        showExistingChatActivity(op, first)
        retryDelivery(op) { pending ->
            var posting = false
            try {
                if (pending.stage == TextStage.Sending) {
                    val observed =
                        op.connection.service.observeInput(pending.threadId, pending.eventId)
                    requireCurrent(op)
                    if (
                        observed.threadId != pending.threadId || observed.eventId != pending.eventId
                    )
                        throw ApiFailure.IncompatibleResponse()
                    observed.disposition?.let {
                        settle(op, pending, it)
                        return@retryDelivery null
                    }
                }
                if (pending.canReplayExistingSend()) {
                    val sending = stage(op, pending, TextStage.Sending)
                    op.inputMayHaveBeenSent = true
                    posting = true
                    val receipt = op.connection.service.sendInput(sending.send)
                    requireCurrent(op)
                    if (receipt.threadId != sending.threadId)
                        throw ApiFailure.IncompatibleResponse()
                    settle(op, sending, TextDisposition.Accepted)
                    return@retryDelivery null
                }
                DeliveryRetry()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiFailure) {
                requireCurrent(op)
                if (error.isWorkspaceSessionFailure()) {
                    report(op.connection, error)
                    return@retryDelivery null
                }
                val latest = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
                if (
                    error is ApiFailure.Http &&
                        error.status < 500 &&
                        error.status !in setOf(408, 425, 429)
                ) {
                    settle(
                        op,
                        latest,
                        TextDisposition.Rejected,
                        retainRejectedSend = posting,
                    )
                    return@retryDelivery null
                }
                DeliveryRetry(error.retryAfterSeconds())
            }
        }
    }

    private suspend fun createInputThread(
        op: Operation,
        pending: PendingText,
        createThread: suspend (CreateThreadRequest) -> CreatedThread,
    ): PendingText {
        val create = pending.create ?: return pending
        if (pending.stage !in setOf(TextStage.Prepared, TextStage.Creating)) return pending
        val creating =
            if (pending.stage == TextStage.Creating) pending
            else stage(op, pending, TextStage.Creating)
        durable(op, creating)
        val created = createThread(create)
        requireCurrent(op)
        if (created.id != pending.threadId || created.projectId != create.projectId)
            throw ApiFailure.IncompatibleResponse()
        return stage(op, creating, TextStage.Created)
    }

    private suspend fun readInput(
        op: Operation,
        threadId: String,
        eventId: String,
        firstInput: Boolean = false,
    ): InputObservation? {
        val observed =
            try {
                op.connection.service.observeInput(threadId, eventId)
            } catch (error: ApiFailure.Http) {
                if (!firstInput || error.status != 404) throw error
                null
            }
        requireCurrent(op)
        if (observed != null && (observed.threadId != threadId || observed.eventId != eventId))
            throw ApiFailure.IncompatibleResponse()
        return observed
    }

    fun observe(connection: Connection, target: ComposerTarget) = observe(connection, target.key)

    private fun observe(connection: Connection, key: String) {
        val entry = mutable.value.journal?.entries?.get(key) ?: return
        if (entry.pending != null) return
        val receipt =
            entry.receipt?.takeUnless { it.disposition == TextDisposition.Rejected } ?: return
        val op = begin(connection, key, checking = true) ?: return
        op.job =
            connection.scope.launch {
                try {
                    val observed =
                        readInput(op, receipt.threadId, receipt.eventId, firstInput = false)
                    val latest = mutable.value.journal?.entries?.get(op.key) ?: return@launch
                    if (
                        latest.receipt?.eventId == receipt.eventId && observed?.disposition != null
                    ) {
                        val messages = mutable.value.receiptMessages
                        val preview = messages[receipt.eventId]
                        put(
                            op.key,
                            latest.copy(
                                receipt =
                                    TextReceipt(
                                        receipt.threadId,
                                        receipt.eventId,
                                        observed.disposition,
                                    ),
                            ),
                            if (preview == null) messages
                            else
                                messages +
                                    (receipt.eventId to
                                        preview.copy(disposition = observed.disposition)),
                        )
                        connection.accepted(receipt.threadId)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    fail(op, error)
                } finally {
                    finish(op)
                }
            }
    }

    private fun settle(
        op: Operation,
        pending: PendingText,
        disposition: TextDisposition,
        transcript: HistoryTranscript? = null,
        retainRejectedSend: Boolean = false,
    ) {
        if (!current(op)) return
        val journal = mutable.value.journal ?: return
        val entry = journal.entries[op.key] ?: return
        if (entry.pending?.eventId != pending.eventId) return
        if (op.key.startsWith(SuggestionDraftPrefix)) {
            settleSuggestion(op, entry, pending, disposition)
            return
        }
        val fork = op.key.startsWith(ForkDraftPrefix)
        val destination = "thread:${pending.threadId}"
        val destinationHasDraft =
            destination != op.key && journal.drafts[destination]?.hasContent == true
        if (
            destination != op.key &&
                (journal.entries[destination]?.pending != null ||
                    pending.firstInput == null && destinationHasDraft)
        )
            throw ApiFailure.IncompatibleResponse()
        val value =
            entry.copy(
                pending = null,
                forkModel = null,
                receipt = TextReceipt(pending.threadId, pending.eventId, disposition),
                createdThreadId = null,
                createdModel = null,
                sendDestination = null,
                recovery =
                    entry.recovery?.let {
                        if (
                            disposition != TextDisposition.Rejected &&
                                it.send?.clientEventId == pending.eventId
                        )
                            it.copy(submitted = true)
                        else it
                    },
            )
        // Retain meaningful input, plus this one delivery receipt; do not accumulate read history.
        val meaningful =
            journal.entries.filterValues {
                it.text.isNotEmpty() ||
                    it.pending != null ||
                    it.createdThreadId != null ||
                    it.createdModel != null ||
                    it.sendDestination != null ||
                    it.destinationUnavailable ||
                    it.recovery != null ||
                    it.suggestionOption != null ||
                    it.forkModel != null ||
                    it.forkRejected
            }
        var entries = (meaningful - op.key) + (destination to value)
        if (pending.createsChat && (!fork || op.key in journal.drafts))
            entries =
                entries +
                    (op.key to
                        ComposerEntry(
                            createdThreadId = pending.threadId,
                            createdModel =
                                journal.newChatModel.takeIf { !fork && pending.firstInput != null },
                            sendDestination =
                                pending.firstInput?.let { DraftSendDestination(pending.projectId) },
                        ))
        var drafts = journal.drafts
        // Late acceptance can find a draft already synced for the confirmed chat.
        val newChat = pending.createsChat && !fork
        val followUp = pending.firstInput?.followUp
        if (!destinationHasDraft && followUp?.moveTo(pending.threadId) == true) {
            val draft = drafts["new:"]
            if (draft != null && draft.hasContent) {
                drafts =
                    drafts +
                        (destination to draft.copy(dirty = true, sync = null)) +
                        ("new:" to
                            EditableComposerDraft(
                                dirty = true,
                                revision = draft.revision + 1,
                            ))
            }
        }
        val source = if (newChat) "new:" else destination
        val previous = journal.drafts[source]
        if (
            !fork &&
                previous?.sync != null &&
                disposition != TextDisposition.Rejected &&
                disposition != TextDisposition.Revoked
        ) {
            val local = drafts[source] ?: EditableComposerDraft()
            drafts =
                drafts +
                    (source to
                        local.copy(sync = previous.sync, dirty = true, resetAfterSend = true))
        }
        val history = op.connection.history?.uiState?.value
        val canonical =
            transcript ?: history?.takeIf { it.thread?.id == pending.threadId }?.transcript
        val receiptMessages = mutable.value.receiptMessages
        val namedProject =
            pending.firstInput?.request?.destination as? SendRequestVariant4DestinationVariant3
        replace(
            journal.copy(
                entries = entries,
                drafts = drafts,
                newChatModel = journal.newChatModel.takeIf { !pending.createsChat || fork },
                awaitingProjectChildren =
                    if (namedProject == null) journal.awaitingProjectChildren
                    else
                        journal.awaitingProjectChildren +
                            (namedProject.projectId to
                                NewProjectChild(pending.threadId, namedProject.name)),
            ),
            receiptMessages =
                if (canonical?.hasSettledInput(pending.eventId) == true) receiptMessages
                else
                    receiptMessages +
                        (pending.eventId to
                            pending
                                .preview(disposition)
                                .copy(
                                    rejectedSend =
                                        pending
                                            .takeIf { retainRejectedSend }
                                            ?.copy(attachmentFiles = emptyMap()),
                                )),
        )
        deleteSentAttachmentFiles(pending)
        if (!newChat && drafts[source]?.resetAfterSend == true)
            draftSynchronizer.synchronize(op.connection, ServerDraftTarget(pending.threadId))
        if (newChat) {
            draftSynchronizer.synchronize(op.connection, ServerDraftTarget())
            draftSynchronizer.synchronize(op.connection, ServerDraftTarget(pending.threadId))
        }
        val list = op.connection.chatList
        if (pending.createsChat) {
            if (namedProject == null)
                list?.retainAcceptedNewChats(
                    listOf(ProvisionalChat(pending.threadId, pending.projectId)),
                )
            else list?.invalidateProjectMetadata()
            if (pending.firstInput != null) list?.refreshAfterSend(pending.threadId)
        } else if (disposition == TextDisposition.Rejected) {
            list?.refreshAfterSendFailure(pending.send.chatThreadSortEventId, rejected = true)
        } else {
            list?.acknowledgeOutgoingActivity(pending.send.chatThreadSortEventId)
        }
        val userInitiated = userInitiatedEventIds.remove(pending.eventId)
        op.connection.accepted(pending.threadId)
        if (disposition == TextDisposition.Accepted) {
            op.connection.workflowCatalog?.accepted(pending.send.prompt)
        }
        if (
            userInitiated &&
                disposition != TextDisposition.Rejected &&
                disposition != TextDisposition.Revoked
        ) {
            op.connection.onMessageAccepted()
        }
    }

    private fun settleSuggestion(
        op: Operation,
        entry: ComposerEntry,
        pending: PendingText,
        disposition: TextDisposition,
    ) {
        val userInitiated = userInitiatedEventIds.remove(pending.eventId)
        val list = op.connection.chatList
        if (disposition == TextDisposition.Rejected) {
            put(
                op.key,
                entry.copy(
                    pending = null,
                    suggestionOption = null,
                    createdThreadId =
                        pending.threadId.takeIf {
                            pending.create != null &&
                                pending.stage in setOf(TextStage.Created, TextStage.Sending)
                        } ?: entry.createdThreadId,
                ),
            )
            list?.refreshAfterSendFailure(pending.send.chatThreadSortEventId, rejected = true)
            return
        }
        val receipt = TextReceipt(pending.threadId, pending.eventId, disposition)
        put(
            op.key,
            entry.copy(pending = null, receipt = receipt),
            mutable.value.receiptMessages + (pending.eventId to pending.preview(disposition)),
        )
        val create = pending.create
        if (create != null)
            list?.retainAcceptedNewChats(
                listOf(ProvisionalChat(pending.threadId, create.projectId)),
            )
        else list?.acknowledgeOutgoingActivity(pending.send.chatThreadSortEventId)
        op.connection.accepted(pending.threadId)
        if (disposition == TextDisposition.Accepted) {
            op.connection.workflowCatalog?.accepted(pending.send.prompt)
        }
        if (
            userInitiated &&
                disposition != TextDisposition.Rejected &&
                disposition != TextDisposition.Revoked
        ) {
            op.connection.onMessageAccepted()
        }
    }

    private fun deleteSentAttachmentFiles(pending: PendingText) {
        val files =
            pending.firstInput
                ?.draft
                ?.attachments
                ?.filter { it.staged }
                ?.map { attachmentFile(it.key) } ?: pending.attachmentFiles.values
        if (files.isEmpty()) return
        localScope.launch(Dispatchers.IO) { files.forEach { it.delete() } }
    }

    private fun markRecoveryResetNewerMessage(key: String, selection: RecoverySelection) {
        val state = mutable.value
        mutable.value =
            state.copy(
                recoveryFailures = state.recoveryFailures - key,
                recoveryResetNewerMessage = state.recoveryResetNewerMessage + (key to selection),
            )
    }

    private fun report(connection: Connection, error: Exception) {
        if (error.isWorkspaceSessionFailure()) connection.onFailure(error)
    }

    private fun fail(op: Operation, error: Exception) {
        if (current(op)) {
            val entry = mutable.value.journal?.entries?.get(op.key)
            val pending = entry?.pending
            if (!op.checking && pending != null) {
                val list = op.connection.chatList
                val sortEventId = pending.send.chatThreadSortEventId
                if (op.key.startsWith(SuggestionDraftPrefix)) {
                    if (!op.inputMayHaveBeenSent)
                        settleSuggestion(op, entry, pending, TextDisposition.Rejected)
                    else list?.refreshAfterSendFailure(sortEventId, rejected = false)
                } else {
                    val rejected =
                        !op.inputMayHaveBeenSent ||
                            error is ApiFailure.Http && error.status in setOf(400, 403, 404, 422)
                    list?.refreshAfterSendFailure(sortEventId, rejected)
                }
            }
            report(op.connection, error)
            val state = mutable.value
            val recovery = op.recovery?.first
            if (recovery != null && state.journal?.entries?.get(op.key)?.pending == null)
                mutable.value =
                    state.copy(recoveryFailures = state.recoveryFailures + (op.key to recovery))
        }
    }

    private fun finish(op: Operation) {
        if (operations[op.key] === op) {
            restoreUnsentReset(op)
            operations.remove(op.key)
            mutable.value =
                mutable.value.copy(
                    busy = operations.keys.toSet(),
                    checking = checkingTargets(),
                    recovering =
                        op.recovery?.let { mutable.value.recovering - it.first }
                            ?: mutable.value.recovering,
                )
        }
    }
}
