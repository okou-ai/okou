package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.awaitContinuousForegroundRetry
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
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryAfterDeadline
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.composer.R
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
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

data class FirstSendFeedback(
    val targetKey: String? = null,
    val failures: List<FeedbackReceipt<Int>> = emptyList(),
)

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
        val recovery: ComposerRecoveryAccess? = null,
        val history: ComposerHistory? = null,
        val sendActions: ComposerSendActions? = null,
        val foreground: StateFlow<Boolean>,
        val onWorkflowsAccepted: (Set<String>) -> Unit = {},
        val onMessageAccepted: () -> Unit = {},
    ) {
        var retired = false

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
        var retryIndex = 0
    }

    private class UnsentReset(val previous: ComposerRecovery?, val prepared: ComposerRecovery)

    private class PendingRead(val input: DraftInput, val job: Job, val replacing: String?)

    private val mutable = MutableStateFlow(ComposerState())
    val uiState = mutable.asStateFlow()
    private val userInitiatedEventIds = java.util.Collections.synchronizedSet(hashSetOf<String>())
    private val localScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val connections = mutableSetOf<Connection>()
    private val operations = mutableMapOf<String, Operation>()
    private val reads = mutableMapOf<AttachmentRead, PendingRead>()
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
            uploadConnection = ::uploadConnection,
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
            publish = ::publishDrafts,
            syncStatus = ::syncStatus,
            restoreCompatibleDraft = ::restoreCompatibleDraft,
            discardAttachments = ::discardAttachments,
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

    private fun uploadConnection() = connections.firstOrNull {
        it.canUseRemote() && it.service.attachmentService != null
    }

    fun draftChanged(connection: Connection, id: String) {
        val target = ServerDraftTarget(id.takeUnless { it == "new" })
        if (
            target.key in mutable.value.journal?.drafts.orEmpty() ||
                target.threadId == null ||
                target.threadId == connection.history?.current()?.threadId
        )
            draftSynchronizer.synchronize(connection, target, refresh = true)
    }

    fun resyncDraft(connection: Connection, editor: ComposerTarget?): String? {
        if (editor == null) return null
        val target = serverTarget(mutable.value.draftKey(editor)) ?: return null
        // open() waits for restoration to finish even after the journal becomes visible.
        // A first-send handoff can point at a different chat than the one open() will read.
        val opening = restoring?.isActive == true && target.threadId == editor.threadId
        if (!opening) draftSynchronizer.synchronize(connection, target, refresh = true)
        return target.threadId ?: "new"
    }

    fun attach(connection: Connection) {
        connections += connection
        if (!connection.current()) return
        connection.sendActions?.let { actions ->
            // Restoring a provisional chat can start verification immediately.
            connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                actions.missingAcceptedChats.collect { acknowledge(connection, it) }
            }
        }
        val journal = mutable.value.journal
        if (journal == null) restoreJournal()
        else {
            connection.sendActions?.restoreChats?.invoke(journal.acceptedNewChats())
            synchronizeOpeningThreadDrafts()
            resumeSends(connection)
            if (restoring?.isActive != true) attachmentUploads.resume(connection)
        }
    }

    fun detach(connection: Connection): Boolean {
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

    private fun publishDrafts(journal: ComposerJournal?, flags: ThreadDraftFlags) {
        // A read or a late save receipt can change just the marker, with nothing to persist.
        if (journal == null) mutable.value = mutable.value.copy(draftFlags = flags)
        else replace(journal, draftFlags = flags)
    }

    private fun replace(
        journal: ComposerJournal,
        receiptMessages: Map<String, ComposerMessagePreview> = mutable.value.receiptMessages,
        debounce: Boolean = false,
        draftFlags: ThreadDraftFlags = draftSynchronizer.listDraftFlags(journal),
    ) {
        val ticket = ++revision
        val value =
            if (journal.format < 2 && journal.entries.values.any { it.recovery != null })
                journal.copy(format = 2)
            else journal
        val pending = store.persist(identity, value.withoutProcessPending(), debounce)
        val state = mutable.value
        mutable.value =
            state.copy(
                journal = value,
                draftFlags = draftFlags,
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
                            val draft = value.drafts[key] ?: EditableComposerDraft()
                            serverTarget(key)?.threadId?.let(openingThreadDrafts::add)
                            value.withEditedDraft(
                                key,
                                action.target.key,
                                draft.withOpeningEdit(hydrated.drafts[key], action.content),
                            )
                        }
                        is OpeningComposerAction.AddFeedback -> {
                            val key = action.target.draftKey(value)
                            val existing = value.drafts[key]
                            if (existing?.structuredParts != null) value
                            else {
                                serverTarget(key)?.threadId?.let(openingThreadDrafts::add)
                                val (updated, _) =
                                    (existing ?: EditableComposerDraft()).withAppendedFeedback(
                                        action.selection,
                                        action.blockId,
                                    )
                                value.withEditedDraft(key, action.target.key, updated)
                            }
                        }
                        is OpeningComposerAction.BeginNew -> value.beginNew(action.target.key)
                    }
                }
            // A restored camera or picker result can arrive before the workspace opens.
            reads.values.forEach { it.input.bind(journal) }
            mutable.value =
                mutable.value.copy(
                    journal = journal,
                    draftFlags = draftSynchronizer.listDraftFlags(journal),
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
                .forEach { it.sendActions?.restoreChats?.invoke(accepted) }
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
            uploadConnection()?.let(attachmentUploads::resume)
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
        val content = gap?.inlineContent ?: current.inlineContent(target)
        val alreadyPrefilled =
            if (computer != null) draft?.hasComputerMention(computer.deviceId) == true
            else content.startsWithCommand(prefix.trimEnd())
        if (!alreadyPrefilled) {
            val binding = computer?.let { ComposerInlineMention(0, it.displayToken().length, it) }
            val leading = ComposerInlineContent(prefix, listOfNotNull(binding))
            edit(connection, target, leading.append(content, ""), gap?.id)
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
        val target = ServerDraftTarget(threadId)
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
                val handoff = ServerDraftSynchronizer.Suggestion(suggestionKey, option, suggestion)
                draftSynchronizer.prependSuggestion(connection, target, handoff) {
                    requireCurrent(operation)
                    check(target.key !in operations)
                }
            }
            val saved = store.load(identity)
            requireCurrent(operation)
            val savedAttempt = saved.journal.entries[suggestionKey]
            check(
                saved.durable &&
                    savedAttempt?.suggestionOption == option &&
                    savedAttempt.suggestionDraftThreadId == threadId,
            )
            if (syncDraft) draftSynchronizer.synchronize(connection, target)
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
            skip?.attachments?.let(::discardAttachments)
        }
        dispatch(op)
        op.job?.join()
        return mutable.value.entry(target).receipt
    }

    fun beginFork(
        connection: Connection,
        origin: ReplyForkOrigin,
        initialFeedback: ComposerFeedbackSelection? = null,
    ): ComposerTarget? {
        val state = mutable.value
        val journal = state.journal ?: return null
        if (!connection.canUseRemote()) return null
        val runId = origin.runId
        // Reopening during recovery observes the frozen submission, never a second send.
        val sending =
            journal.entries.entries.firstOrNull { (_, entry) ->
                val request = entry.pending?.firstInput?.request
                request?.sourceRunId == runId && request.sourceEventId == origin.eventId
            }
        val source =
            if (sending == null) ReplyFork(origin.threadId, runId, origin.eventId)
            else ReplyFork(origin.threadId, runId, origin.eventId, sending.key)
        val projectId = if (sending == null) origin.projectId else sending.value.pending?.projectId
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

    fun closeFork(target: ComposerTarget) =
        discardDraftAttachments(target.key) { journal ->
            if (target.key !in journal.drafts) return@discardDraftAttachments
            // A dispatched first input keeps its frozen request until delivery resolves.
            val entries =
                if (journal.entries[target.key]?.pending == null) journal.entries - target.key
                else journal.entries
            mutable.value =
                mutable.value.copy(
                    journal =
                        journal
                            .withVisualization(target.key, null)
                            .copy(entries = entries, drafts = journal.drafts - target.key),
                )
        }

    fun finishSuggestion(target: ComposerTarget, retainReceipt: Boolean) =
        discardDraftAttachments(target.key) { journal ->
            if (target.key !in journal.drafts && target.key !in journal.entries)
                return@discardDraftAttachments
            val receipt =
                journal.entries[target.key]?.takeIf { retainReceipt && it.receipt != null }
            replace(
                journal.copy(
                    entries =
                        if (receipt == null) journal.entries - target.key
                        else journal.entries + (target.key to receipt),
                    drafts = journal.drafts - target.key,
                ),
            )
        }

    fun edit(
        connection: Connection,
        target: ComposerTarget,
        content: ComposerInlineContent,
        blockId: String? = null,
    ) {
        if (!connection.current()) return
        val edited = content.normalized()
        val journal = mutable.value.journal
        if (journal == null) {
            if (blockId == null) queueOpening(OpeningComposerAction.Edit(target, edited))
            return
        }
        val key = target.draftKey(journal)
        val previous = journal.drafts[key]
        if (target.fork != null && (previous == null || journal.entries[key]?.pending != null))
            return
        val draft = previous ?: EditableComposerDraft()
        val updated =
            if (blockId == null) {
                if (draft.hasFeedback || draft.inlineContent == edited) return
                draft.editedText(edited)
            } else draft.withEditedBlock(blockId, edited) ?: return
        journal.commitDraftEdit(connection, target, key, updated, debounce = true)
    }

    fun editVisualization(
        connection: Connection,
        target: ComposerTarget,
        change: (VisualizationSelection) -> VisualizationSelection,
    ) {
        val state = mutable.value
        if (!connection.current() || !state.canEditVisualization(target)) return
        val journal = state.journal ?: return
        val key = target.draftKey(journal)
        val current = state.visualization(target)
        val selection = change(current ?: VisualizationSelection()).nonEmpty()
        if (current == selection) return
        if (key == "new:") journal.followUp?.editedFrom(target.key)
        val updated = journal.withVisualization(key, selection?.let { DraftVisualization(it) })
        if (target.fork != null) mutable.value = state.copy(journal = updated) else replace(updated)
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
        val draft = journal.drafts[key] ?: EditableComposerDraft()
        val (updated, blockId) = draft.withAppendedFeedback(selection)
        journal.commitDraftEdit(connection, target, key, updated)
        return blockId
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
        journal.commitDraftEdit(connection, target, key, updatedDraft)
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

    private fun ComposerJournal.withEditedDraft(
        key: String,
        source: String,
        draft: EditableComposerDraft,
    ): ComposerJournal {
        if (key == "new:") followUp?.editedFrom(source)
        return copy(drafts = drafts + (key to draft))
    }

    private fun ComposerJournal.commitDraftEdit(
        connection: Connection,
        target: ComposerTarget,
        key: String,
        draft: EditableComposerDraft,
        debounce: Boolean = false,
    ) {
        val updated = withEditedDraft(key, target.key, draft)
        if (target.fork != null) {
            mutable.value = mutable.value.copy(journal = updated)
            return
        }
        replace(updated, debounce = debounce)
        synchronizeServerDraft(connection, key)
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
        launchAttachmentRead(DraftInput(draftKey).apply { bind(null, null) }) { read ->
            restoreJournal()
            restoring?.join()
            val selected =
                if (contentUris.isEmpty()) emptyList()
                else
                    store.readAttachmentMetadataSources(
                        contentUris.map { IncomingAttachmentSource(it) },
                    )
            awaitSelectionTurn(read)
            val state = mutable.value
            if (!state.canReceiveShare) return@launchAttachmentRead
            val journal = checkNotNull(state.journal).beginNew(draftKey)
            val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
            val freshAttachments = selected.map { it.attachment }
            val mergedAttachments = draft.attachments + freshAttachments
            val updatedDraft = draft.withAppendedShareText(sharedText, mergedAttachments)
            replace(journal.copy(drafts = journal.drafts + (draftKey to updatedDraft)))
            if (mergedAttachments.all { it.reference != null }) {
                connections
                    .firstOrNull { it.canUseRemote() }
                    ?.let { draftSynchronizer.synchronize(it, ServerDraftTarget()) }
            }
            selected.forEach(attachmentUploads::stage)
        }
    }

    fun draftInput(key: String, source: String): DraftInput =
        DraftInput(key, source).also { it.bind(mutable.value.journal) }

    private fun DraftInput.bind(journal: ComposerJournal?) {
        if (journal == null || !source.startsWith("new:")) return
        bind(journal.entries[source]?.createdThreadId, journal.followUp)
    }

    private fun readingKeys(): Map<AttachmentRead, String> =
        if (reads.isEmpty()) emptyMap() else reads.mapValues { it.value.input.key }

    private fun launchAttachmentRead(
        input: DraftInput,
        scope: CoroutineScope = localScope,
        replacing: String? = null,
        block: suspend (AttachmentRead) -> Unit,
    ) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val job = checkNotNull(currentCoroutineContext()[Job])
            val read = AttachmentRead()
            input.bind(mutable.value.journal)
            reads[read] = PendingRead(input, job, replacing)
            if (scope === localScope) retainLocalWork(job)
            try {
                mutable.value = mutable.value.copy(readingAttachmentKeys = readingKeys())
                block(read)
            } finally {
                if (reads.remove(read) != null) {
                    input.close()
                    mutable.value = mutable.value.copy(readingAttachmentKeys = readingKeys())
                }
                if (scope === localScope) releaseLocalWork(job)
            }
        }
    }

    fun clearAttachments(connection: Connection, target: ComposerTarget) {
        if (!connection.current()) return
        val draftKey = mutable.value.draftKey(target)
        discardDraftAttachments(draftKey) { journal ->
            val draft = journal.drafts[draftKey] ?: return@discardDraftAttachments
            if (draft.attachments.isEmpty()) return@discardDraftAttachments
            if (draftKey == "new:") journal.followUp?.editedFrom(target.key)
            putAttachments(
                connection,
                draftKey,
                draft.copy(structuredParts = draft.structuredParts?.withDraftFiles(emptyList())),
                emptyList(),
            )
        }
    }

    private fun discardDraftAttachments(key: String, update: (ComposerJournal) -> Unit) {
        // The first file can still be resolving before the draft has any rows or even exists.
        cancelAttachmentReads { it.input.key == key }
        val journal = mutable.value.journal ?: return
        val previous = journal.drafts[key]?.attachments.orEmpty()
        update(journal)
        discardAttachments(previous)
    }

    private fun discardAttachments(attachments: List<DraftChatAttachment>) {
        if (attachments.isEmpty()) return
        discardAttachmentRows(attachments.mapTo(mutableSetOf()) { it.key })
    }

    private fun discardAttachmentRows(keys: Set<String>, applied: DraftInput? = null) {
        attachmentUploads.discardAll(keys)
        // Let the selection that replaced a row finish, but release all other picks for it.
        cancelAttachmentReads { it.replacing in keys && it.input !== applied }
    }

    private fun cancelAttachmentReads(matches: (PendingRead) -> Boolean) {
        // Detach all discarded reads before cancellation can wake the next one.
        val pending = reads.filterValues(matches)
        if (pending.isEmpty()) return
        reads.keys.removeAll(pending.keys)
        pending.values.forEach {
            it.input.close()
            it.job.cancel()
        }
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
        if (incoming.isEmpty()) return selection.close()
        val scope = if (preparingLocal) localScope else connection.scope
        launchAttachmentRead(selection, scope, replacing) { read ->
            restoreJournal()
            restoring?.join()
            if (!preparingLocal && !connection.current()) return@launchAttachmentRead
            // The original row may have been replaced while the system picker was open.
            if (replacing != null && attachmentDraft(replacing)?.key != selection.key)
                return@launchAttachmentRead
            val selected = store.readAttachmentMetadataSources(incoming)
            if (selected.isEmpty()) return@launchAttachmentRead
            awaitSelectionTurn(read)
            if (!preparingLocal && !connection.current()) return@launchAttachmentRead
            if (
                preparingLocal &&
                    connections.isNotEmpty() &&
                    connections.all {
                        it.hasRemoteService && it.service.attachmentService == null
                    }
            )
                return@launchAttachmentRead
            val journal = mutable.value.journal ?: return@launchAttachmentRead
            val key = selection.key
            if (journal.forkLocked(key)) return@launchAttachmentRead
            val draft = journal.drafts[key] ?: EditableComposerDraft()
            val old = draft.attachments
            val fresh = selected.map { it.attachment }
            val attachments =
                if (replacing == null) old + fresh
                else {
                    val index = old.indexOfFirst { it.key == replacing }
                    if (index < 0) return@launchAttachmentRead
                    old.take(index) + fresh + old.drop(index + 1)
                }
            val remote =
                connection.takeIf { it.canUseRemote() }
                    ?: connections.firstOrNull { it.canUseRemote() }
            putAttachments(remote, key, draft, attachments, selection)
            if (replacing != null) discardAttachmentRows(setOf(replacing), selection)
            selected.forEach(attachmentUploads::stage)
        }
    }

    private fun ComposerJournal.forkLocked(key: String) =
        key.startsWith(ForkDraftPrefix) && (key !in drafts || entries[key]?.pending != null)

    suspend fun newVoiceFile(): File {
        // Restoration prunes unreferenced files in this workspace before admitting new work.
        restoring?.join()
        return attachmentFile(UUID.randomUUID().toString())
    }

    fun addVoice(
        connection: Connection,
        input: DraftInput,
        recording: VoiceResult,
        upload: VoiceOpusUpload?,
    ): String? {
        if (!connection.current()) return null
        val journal = mutable.value.journal ?: return null
        val draftKey = input.key
        if (journal.forkLocked(draftKey)) return null
        val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
        // A rejected first send can restore clips after capture starts. Keep the recording
        // and check the combined draft at send and sync time.
        val clip =
            DraftChatAttachment(
                key = recording.file.name,
                filename = "voice.wav",
                contentType = "audio/wav",
                size = recording.bytes,
                staged = true,
                voice = true,
            )
        putAttachments(connection, draftKey, draft, draft.attachments + clip, input)
        recording.staged = true
        attachmentUploads.uploadVoice(clip, upload)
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
        launchAttachmentRead(selection) { read ->
            var stagedKey: String? = null
            try {
                restoreJournal()
                restoring?.join()
                awaitSelectionTurn(read)
                val journal = mutable.value.journal ?: return@launchAttachmentRead
                val key = selection.key
                if (journal.forkLocked(key)) return@launchAttachmentRead
                val rawSize =
                    withContext(store.dispatcher) {
                        if (!file.isFile) -1L else file.length()
                    }
                if (rawSize <= 0L) return@launchAttachmentRead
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
                            // A clear can cancel the return to Main after the file has moved.
                            stagedKey = attachmentKey
                            val size = moveCapturedAttachment(file, destination, store.dispatcher)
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
                            return@launchAttachmentRead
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
                // A failed move can deliver its IOException even after Clear draft cancelled us.
                currentCoroutineContext().ensureActive()
                val latestJournal = mutable.value.journal ?: return@launchAttachmentRead
                val latestKey = selection.key
                if (latestJournal.forkLocked(latestKey)) return@launchAttachmentRead
                val draft = latestJournal.drafts[latestKey] ?: EditableComposerDraft()
                val remote = uploadConnection()
                putAttachments(remote, latestKey, draft, draft.attachments + attachment, selection)
                stagedKey = null
                if (attachment.failure == null && remote != null) {
                    attachmentUploads.start(remote, attachment)
                }
            } finally {
                val orphanStagedKey = stagedKey
                withContext(NonCancellable + store.dispatcher) {
                    deleteTempCapture()
                    orphanStagedKey?.let { attachmentUploads.file(it).delete() }
                }
            }
        }
        return true
    }

    fun removeAttachment(connection: Connection, key: String, source: String?) {
        if (!connection.current()) return
        val (draftKey, draft) = attachmentDraft(key) ?: return
        if (draftKey == "new:" && source != null)
            mutable.value.journal?.followUp?.editedFrom(source)
        putAttachments(
            connection,
            draftKey,
            draft.withoutFilePart(key),
            draft.attachments.filterNot { it.key == key },
        )
        discardAttachmentRows(setOf(key))
    }

    private fun attachment(key: String) =
        attachmentDraft(key)?.value?.attachments?.firstOrNull { it.key == key }

    fun resumeAttachment(key: String) {
        val connection = uploadConnection() ?: return
        attachmentUploads.start(connection, attachment(key) ?: return)
    }

    fun retryAttachment(connection: Connection, key: String) {
        attachmentUploads.retry(connection, attachment(key) ?: return)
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
                        (draftKey to
                            draft.editedText(
                                ComposerInlineContent(journal.legacyDrafts.getValue(key)),
                            )),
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

    private fun Connection.editableDestination(target: ComposerTarget): ComposerEntry? {
        if (!current() || target.threadId != null || target.suggestionId != null) return null
        val state = mutable.value
        if (state.journal == null || state.firstInputPending) return null
        return state.entry(target).takeIf { it.pending == null && it.createdThreadId == null }
    }

    fun selectDestination(
        connection: Connection,
        target: ComposerTarget,
        destination: DraftSendDestination,
    ) {
        val entry = connection.editableDestination(target) ?: return
        put(target.key, entry.copy(sendDestination = destination, destinationUnavailable = false))
    }

    fun revokeDestinationFolder(
        connection: Connection,
        target: ComposerTarget,
        folder: ProjectFolder,
    ) {
        val entry = connection.editableDestination(target) ?: return
        if (
            entry.destinationUnavailable ||
                !entry.sendDestination?.folder.matchesBinding(folder.deviceId, folder.path)
        )
            return
        put(target.key, entry.copy(destinationUnavailable = true))
    }

    fun recoverDeletedProjectNewChat(
        connection: Connection,
        target: ComposerTarget,
        isDeleted: (String) -> Boolean,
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
        val effectiveProjectId = current.destinationFor(target).projectId
        fun needsRecovery(id: String): Boolean =
            id !in journal.awaitingProjectChildren && isDeleted(id)
        val deletedProjectId =
            effectiveProjectId?.takeIf(::needsRecovery)
                ?: target.projectId?.takeIf(::needsRecovery)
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
        // Home can still point to an earlier accepted chat while its list row catches up.
        var updated = journal.beginNew(workspaceKey)
        if (target.key != workspaceKey && current.sendDestination != null) {
            updated = updated.withEntry(target.key, current.copy(sendDestination = null))
        }
        val workspaceEntry = updated.entries[workspaceKey] ?: ComposerEntry()
        // A previous Home rejection belongs to the old destination.
        val recovered =
            workspaceEntry.copy(
                sendDestination = migratedDestination,
                destinationUnavailable = false,
            )
        if (workspaceEntry.pending == null && workspaceEntry != recovered)
            updated = updated.withEntry(workspaceKey, recovered)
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
        modelPolicy: DraftModelPolicy? = null,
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
        val hasBody = ComposerInlineContent(entry.text, draft.mentions).hasContent
        val hasText = hasBody || hasVoice || draft.hasFeedback || draft.hasStructuredContent
        val visualization = state.visualization(target)
        val structuredMessage =
            if (
                hasVoice ||
                    visualization != null ||
                    draft.structuredParts != null ||
                    draft.mentions.isNotEmpty() ||
                    draft.hasFeedback
            ) {
                val parts = draft.sendMessageParts()
                wireMessage(
                    if (visualization == null) parts else listOf(visualization.part()) + parts,
                )
            } else null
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
                        val choice = entry.destinationFor(target)
                        val model = draftModel?.resolve(modelPolicy)?.applyTo(CreateThreadRequest())
                        val destination =
                            when {
                                choice.projectName != null ->
                                    SendRequestVariant4DestinationVariant3(
                                        SendRequestVariant4DestinationVariant3Kind.NEW_PROJECT,
                                        newProjectOperationId(store.wallMillis()),
                                        choice.projectName,
                                        deviceId = choice.folder?.deviceId,
                                        path = choice.folder?.path,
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
                                        if (draftKey == "new:")
                                            FollowUpDraft(
                                                target.key,
                                                draftSynchronizer.session(draftKey),
                                            )
                                        else null,
                                ),
                        )
                    }
                }
        val cleared =
            if (target.fork != null) draft.cleared()
            else draftSynchronizer.session(draftKey).submit(draft, eventId)
        val next =
            if (visualization == null) journal
            else journal.withVisualization(draftKey, DraftVisualization(visualization, eventId))
        userInitiatedEventIds.add(pending.eventId)
        replace(
            next.copy(
                entries =
                    journal.entries +
                        (op.key to
                            entry.copy(
                                text = "",
                                pending = pending,
                                receipt = null,
                                forkRejected = false,
                            )),
                drafts = journal.drafts + (draftKey to cleared),
            ),
        )
        skip?.attachments?.let(::discardAttachments)
        dispatch(op)
    }

    fun retryRejectedSend(connection: Connection, threadId: String, eventId: String) {
        val state = mutable.value
        if (!state.canRetryRejectedSend(threadId, eventId)) return
        val pending = checkNotNull(state.receiptMessages[eventId]?.rejectedSend)
        val target = ComposerTarget(threadId)
        val op = begin(connection, target.key) ?: return
        val journal =
            checkNotNull(state.journal)
                .withEntry(
                    target.key,
                    state.entry(target).copy(pending = pending, receipt = null),
                )
        // A recovery continuation can be retried without ever opening a draft.
        val next =
            journal.drafts[target.key]?.let {
                draftSynchronizer.session(target.key).retry(it, eventId)
            }
        userInitiatedEventIds.add(pending.eventId)
        replace(
            if (next == null) journal
            else journal.copy(drafts = journal.drafts + (target.key to next)),
        )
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
        confirmedAccount: ReviewedRecoveryAccount? = null,
        originalResetKey: String? = null,
    ) {
        val recovery = connection.recovery ?: return
        val threadId = target.threadId ?: return
        val context = recovery.current(threadId, failureId) ?: return
        val selected = context.selection
        if (selected.failureId != failureId || selected.threadId != threadId) return
        val state = mutable.value
        if (state.journal == null || state.entry(target).pending != null) return
        val previous = state.entry(target).recovery
        if (previous?.selection == selected && state.hasRejectedContinuation(previous)) return
        val generation = context.generation
        val displayed = context.displayed
        val unconfirmed = previous?.takeIf { it.outcome == null }?.reset
        if (confirmedAccount != null && unconfirmed != null) return
        if (originalResetKey != null && unconfirmed?.idempotencyKey != originalResetKey) return
        if (previous?.submitted == true && previous.selection == selected) return
        if (previous?.reset != null && previous.outcome == null && previous.selection != selected)
            return
        val expectedResetAccount =
            if (reset && unconfirmed == null) displayed?.resetAccount else null
        val expectedAccount = unconfirmed?.accountId ?: expectedResetAccount?.accountId
        if (reset && expectedAccount == null) return
        if (confirmedAccount != null && expectedResetAccount != confirmedAccount) return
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
                    if (reset && data.accountId != expectedAccount) throw RecoveryUnavailable()
                    if (expectedResetAccount != null && data.resetAccount != expectedResetAccount)
                        throw RecoveryUnavailable()
                    var attempt =
                        mutable.value.entry(target).recovery?.takeIf { it.selection == selected }
                    if (
                        attempt?.reset != null &&
                            attempt.outcome != null &&
                            attempt.reset.accountId != data.accountId
                    ) {
                        // The previous reset is settled and no input was dispatched. A fresh
                        // displayed account choice starts its own intent, never inherits that
                        // reset.
                        if (displayed == null || displayed.accountId != data.accountId)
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
                                attempt.outcome == RecoveryResetOutcome.NOCREDIT)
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
                                data.accountId != resetIntent.accountId ||
                                !data.canResetAccount
                        )
                            throw RecoveryUnavailable()
                        requireDurableReset(op, attempt)
                        recovery.requireWritable(selected, generation)
                        if (expectedResetAccount != null) {
                            val latest = recovery.current(threadId, failureId)
                            if (
                                latest == null ||
                                    latest.selection != selected ||
                                    latest.generation != generation ||
                                    latest.displayed?.resetAccount != expectedResetAccount
                            )
                                throw RecoveryUnavailable()
                        }
                        // From this call onward the outcome may be unknown. Never restore the
                        // previous intent after a reset could have reached the provider.
                        op.unsentReset = null
                        val outcome =
                            recovery.resetAccount(
                                resetIntent.accountId,
                                resetIntent.idempotencyKey,
                            )
                        requireCurrent(op)
                        attempt = attempt.copy(outcome = outcome)
                        put(op.key, mutable.value.entry(target).copy(recovery = attempt))
                    }
                    if (reset && attempt.outcome == RecoveryResetOutcome.NOCREDIT) return@launch
                    val confirmedReset =
                        attempt.reset != null &&
                            attempt.outcome != null &&
                            attempt.outcome != RecoveryResetOutcome.NOCREDIT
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
                            attempt.reset != null && current.accountId != attempt.reset.accountId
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

    fun reconcileRecovery(
        connection: Connection,
        threadId: String,
        evidence: ComposerHistoryEvidence,
    ) {
        if (!connection.current() || !evidence.hasConfirmedCheckpoint) return
        val key = "thread:$threadId"
        val entry = mutable.value.journal?.entries?.get(key) ?: return
        val recovery = entry.recovery ?: return
        if (entry.pending != null) return
        val id = recovery.send?.clientEventId ?: return
        if (evidence.hasConfirmedEvent(id)) put(key, entry.copy(recovery = null))
    }

    fun reconcileMessages(
        connection: Connection,
        threadId: String,
        evidence: ComposerHistoryEvidence,
    ) {
        if (!connection.current() || !evidence.hasConfirmedTranscript) return
        val state = mutable.value
        val matched =
            state.receiptMessages.values
                .filter { it.threadId == threadId && evidence.hasSettledInput(it.eventId) }
                .map { it.eventId }
        if (matched.isNotEmpty())
            mutable.value = state.copy(receiptMessages = state.receiptMessages - matched)
        for (op in operations.values.toList()) {
            val pending = mutable.value.journal?.entries?.get(op.key)?.pending ?: continue
            if (
                !pending.resumesWithConnection ||
                    pending.threadId != threadId ||
                    pending.eventId !in evidence.persistedIds ||
                    !current(op)
            )
                continue
            settle(op, pending, TextDisposition.Accepted, evidence = evidence)
            finish(op)
            op.job?.cancel()
        }
        val retained =
            mutable.value.journal?.entries?.entries?.firstOrNull { (key, entry) ->
                val pending = entry.pending
                pending?.firstInput?.confirmationOnly == true &&
                    pending.threadId == threadId &&
                    pending.eventId in evidence.persistedIds &&
                    key !in operations
            } ?: return
        val op = begin(connection, retained.key, checking = true) ?: return
        try {
            settle(
                op,
                checkNotNull(retained.value.pending),
                TextDisposition.Accepted,
                evidence = evidence,
            )
        } finally {
            finish(op)
        }
    }

    private fun resumeSends(connection: Connection) {
        mutable.value.journal?.entries?.forEach { (key, entry) ->
            if (key in operations) return@forEach
            val pending = entry.pending ?: return@forEach
            if (pending.resumesWithConnection) begin(connection, key)?.let(::dispatch)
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
        if (!pending.resumesWithConnection) put(key, next)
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

    private fun pendingInput(op: Operation) =
        checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)

    private suspend fun awaitDeliveryForeground(op: Operation) {
        if (op.connection.foreground.value) return
        op.connection.foreground.first { it }
        requireCurrent(op)
        // A pause between requests resets backoff just like a pause during the timer.
        op.retryIndex = 0
    }

    private suspend inline fun canReplayInForeground(
        op: Operation,
        eligible: () -> Boolean,
    ): Boolean {
        // A status-only attempt must enter backoff now so returning can interrupt it.
        if (!eligible()) return false
        if (op.connection.foreground.value) return true
        awaitDeliveryForeground(op)
        return eligible()
    }

    /**
     * A delivery attempt either requests another iteration or finishes. Each route owns its
     * authorization, readback and replay decisions.
     */
    private suspend inline fun retryDelivery(
        op: Operation,
        attempt: (PendingText) -> DeliveryRetry?,
    ) {
        // Restore local recency on handoff. Only the network request inherits the server delay.
        val initial = pendingInput(op)
        showExistingChatActivity(op, initial)
        if (initial.retryAt != null) {
            awaitContinuousForegroundRetry(0, initial.retryAt, op.connection.foreground)
        } else if (initial.stage != TextStage.Prepared) {
            awaitDeliveryForeground(op)
        }
        while (true) {
            requireCurrent(op)
            val pending = pendingInput(op)
            val retry = attempt(pending) ?: return
            val retryAt = store.sendClock.retryAfterDeadline(retry.afterSeconds)
            if (pending.resumesWithConnection && retryAt != null && retryAt.hasNotPassedNow()) {
                // The attempt may have advanced the stage or restricted the input to readback.
                updatePending(op.key, pendingInput(op).copy(retryAt = retryAt))
            }
            op.retryIndex =
                awaitContinuousForegroundRetry(op.retryIndex, retryAt, op.connection.foreground)
        }
    }

    private fun showExistingChatActivity(op: Operation, pending: PendingText) {
        if (pending.createsChat) return
        val sortEventId = pending.send.chatThreadSortEventId ?: return
        op.connection.sendActions?.showOutgoingActivity?.invoke(pending.threadId, sortEventId)
    }

    private suspend fun deliverSuggestion(op: Operation, initial: PendingText, custom: Boolean) {
        op.inputMayHaveBeenSent = initial.stage == TextStage.Sending
        val service = op.connection.service
        retryDelivery(op) { pending ->
            val checking = op.inputMayHaveBeenSent
            var reading = checking
            var observation: InputObservation? = null
            try {
                if (checking) observation = readInput(op, pending.threadId, pending.eventId)
                reading = false
                val disposition = observation?.disposition
                val needsPost =
                    disposition == null || custom && disposition != TextDisposition.Rejected
                val canPost =
                    needsPost &&
                        (!checking ||
                            canReplayInForeground(op) {
                                pending.canReplayDirection(store.wallMillis())
                            })
                if (disposition != null && !canPost) {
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
                                    if (pending.stage != TextStage.Prepared)
                                        awaitDeliveryForeground(op)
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
            val sending =
                if (replay) restrictFirstInputReplay(op, pending)
                else stage(op, pending, TextStage.Sending)
            op.inputMayHaveBeenSent = replay
            try {
                if (replay) {
                    val observed =
                        readInput(op, sending.threadId, sending.eventId, firstInput = true)
                    observed?.disposition?.let {
                        settle(op, sending, it)
                        return@retryDelivery null
                    }
                }
                val firstInput = checkNotNull(sending.firstInput)
                if (firstInput.confirmationOnly) return@retryDelivery DeliveryRetry()
                if (
                    replay &&
                        !canReplayInForeground(op) { firstInput.canReplayAt(store.wallMillis()) }
                ) {
                    keepFirstInputUnconfirmed(op, sending)
                    return@retryDelivery DeliveryRetry()
                }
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
                op.connection.sendActions?.invalidateProjectMetadata?.invoke()
            return
        }
        val currentDraft = journal.drafts["new:"] ?: EditableComposerDraft()
        val sentVoice = draft.attachments.any { it.voice }
        val nextDraft =
            draftSynchronizer
                .session("new:")
                .rejectFirstInput(
                    draft.takeUnless { sentVoice },
                    currentDraft,
                )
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
                drafts = journal.drafts + ("new:" to nextDraft),
            ),
        )
        if (sentVoice) deleteSentAttachmentFiles(pending)
        draftSynchronizer.synchronize(op.connection, ServerDraftTarget())
        if (unavailable) op.connection.sendActions?.invalidateProjectMetadata?.invoke()
        op.connection.publishFirstSendFailure(
            op.key,
            when {
                unavailable -> R.string.composer_project_target_unavailable
                sentVoice -> R.string.voice_send_failed
                else -> UiR.string.composer_first_send_rejected
            },
        )
    }

    private suspend fun deliverAutomatically(op: Operation) {
        retryDelivery(op) { pending ->
            var posting = false
            try {
                val canPost =
                    if (pending.stage == TextStage.Sending) {
                        readInput(op, pending.threadId, pending.eventId)?.disposition?.let {
                            settle(op, pending, it)
                            return@retryDelivery null
                        }
                        canReplayInForeground(op, pending::canReplayExistingSend)
                    } else pending.canReplayExistingSend()
                if (canPost) {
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
                if (
                    error is ApiFailure.Http &&
                        error.status < 500 &&
                        error.status !in setOf(408, 425, 429)
                ) {
                    settle(
                        op,
                        pendingInput(op),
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
        val retrying = pending.stage == TextStage.Creating
        val creating = if (retrying) pending else stage(op, pending, TextStage.Creating)
        durable(op, creating)
        if (retrying) awaitDeliveryForeground(op)
        val created = createThread(create)
        requireCurrent(op)
        if (created.id != pending.threadId || created.projectId != create.projectId)
            throw ApiFailure.IncompatibleResponse()
        val prepared = stage(op, creating, TextStage.Created)
        // Keep the confirmed chat without recording a message dispatch while paused.
        if (retrying) awaitDeliveryForeground(op)
        return prepared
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
        evidence: ComposerHistoryEvidence? = null,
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
        val newChat = pending.createsChat && !fork
        val source =
            when {
                fork -> op.key
                newChat -> "new:"
                else -> destination
            }
        val accepted =
            disposition != TextDisposition.Rejected && disposition != TextDisposition.Revoked
        val choice = journal.visualizations[source]
        var visualizations = journal.visualizations
        if (accepted && choice?.submittedEventId == pending.eventId)
            visualizations = visualizations - source
        var drafts = journal.drafts
        if (!fork) {
            val local = drafts[source]
            // Late acceptance can find a draft already synced for the confirmed chat.
            val move =
                !destinationHasDraft &&
                    destination !in visualizations &&
                    pending.firstInput?.followUp?.moveTo(pending.threadId) == true
            if (move && choice != null && choice.submittedEventId == null)
                visualizations = visualizations - source + (destination to choice)
            if (local != null) {
                val followUp = move && local.dirty && local.hasContent
                if (followUp)
                    drafts =
                        drafts +
                            (destination to
                                local.copy(dirty = true, sync = null, resetAfterSend = false))
                val settled =
                    draftSynchronizer
                        .session(source)
                        .settle(local, pending.eventId, accepted, followUp)
                drafts = drafts + (source to settled)
            }
        }
        val canonical =
            evidence ?: op.connection.history?.current()?.takeIf { it.threadId == pending.threadId }
        val receiptMessages = mutable.value.receiptMessages
        val namedProject =
            pending.firstInput?.request?.destination as? SendRequestVariant4DestinationVariant3
        replace(
            journal.copy(
                entries = entries,
                drafts = drafts,
                visualizations = visualizations,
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
        if (newChat) draftSynchronizer.synchronize(op.connection, ServerDraftTarget())
        if (newChat || drafts[destination]?.needsSave == true)
            draftSynchronizer.synchronize(op.connection, ServerDraftTarget(pending.threadId))
        op.connection.sendActions?.run {
            if (pending.createsChat) {
                if (namedProject == null)
                    retainChat(ProvisionalChat(pending.threadId, pending.projectId))
                else invalidateProjectMetadata()
            } else if (disposition == TextDisposition.Rejected) {
                refreshAfterSendFailure(pending.send.chatThreadSortEventId, true)
            } else {
                acknowledgeOutgoingActivity(pending.send.chatThreadSortEventId)
            }
        }
        val userInitiated = userInitiatedEventIds.remove(pending.eventId)
        op.connection.accepted(pending.threadId)
        if (disposition == TextDisposition.Accepted) {
            sentWorkflowNames(pending.send.userMessage)
                .takeIf { it.isNotEmpty() }
                ?.let(op.connection.onWorkflowsAccepted)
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
        val actions = op.connection.sendActions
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
            actions?.refreshAfterSendFailure?.invoke(pending.send.chatThreadSortEventId, true)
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
            actions?.retainChat?.invoke(ProvisionalChat(pending.threadId, create.projectId))
        else actions?.acknowledgeOutgoingActivity?.invoke(pending.send.chatThreadSortEventId)
        op.connection.accepted(pending.threadId)
        if (disposition == TextDisposition.Accepted) {
            sentWorkflowNames(pending.send.userMessage)
                .takeIf { it.isNotEmpty() }
                ?.let(op.connection.onWorkflowsAccepted)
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
        store.deleteAttachmentFiles(files)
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
                val actions = op.connection.sendActions
                val sortEventId = pending.send.chatThreadSortEventId
                if (op.key.startsWith(SuggestionDraftPrefix)) {
                    if (!op.inputMayHaveBeenSent)
                        settleSuggestion(op, entry, pending, TextDisposition.Rejected)
                    else actions?.refreshAfterSendFailure?.invoke(sortEventId, false)
                } else {
                    val rejected =
                        !op.inputMayHaveBeenSent ||
                            error is ApiFailure.Http && error.status in setOf(400, 403, 404, 422)
                    actions?.refreshAfterSendFailure?.invoke(sortEventId, rejected)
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
