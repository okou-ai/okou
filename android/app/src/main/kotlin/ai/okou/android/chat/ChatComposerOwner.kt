package ai.okou.android.chat

import ai.okou.android.FeedbackReceipt
import ai.okou.android.R
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.AttachmentStorageRejection
import ai.okou.android.api.MaxChatAttachmentBytes
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.continuousRetryDelayMillis
import ai.okou.android.api.continuousRetryDelays
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreatedThread
import ai.okou.android.api.generated.ResetSubscriptionResultOutcome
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
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.api.retryAfterDelayMillis
import ai.okou.android.api.retryAfterSeconds
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.settings.DefaultModelOptions
import android.net.Uri
import androidx.annotation.StringRes
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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
        val workflowCatalog: ComposerWorkflowCatalog? = null,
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
    private var restoring: Job? = null
    private var contextJob: Job? = null
    private var contextConnection: Connection? = null
    private var openedTarget: ComposerTarget? = null
    private var revision = 0L

    private class DraftWork(val connection: Connection, val target: ServerDraftTarget) {
        var job: Job? = null
        var refresh = false
    }

    private val draftWork = mutableMapOf<String, DraftWork>()
    private val openingThreadDrafts = mutableSetOf<String>()
    private val readableDrafts = mutableSetOf<String>()
    private val attachmentJobs = mutableMapOf<String, Pair<Connection?, Job>>()
    private val localWork = mutableSetOf<Job>()
    private val attachmentSlots = Semaphore(2)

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
            localScope.launch {
                if (localWork.remove(job)) releaseWhenIdle()
            }
        }
    }

    fun attachmentFile(key: String): File =
        store.attachmentDirectory(identity).resolve(UUID.fromString(key).toString())

    fun attach(connection: Connection) {
        connections += connection
        if (!connection.current()) return
        connection.chatList?.onAcceptedChatMissing = { acknowledge(connection, it) }
        val journal = mutable.value.journal
        if (journal == null) restoreJournal()
        else {
            connection.chatList?.retainAcceptedNewChats(journal.acceptedNewChats(), restored = true)
            synchronizeOpeningThreadDrafts()
            resumeSends(connection)
            if (restoring?.isActive != true) resumeAttachmentUploads(connection)
        }
    }

    fun detach(connection: Connection): Boolean {
        connection.chatList?.onAcceptedChatMissing = null
        val retired = draftWork.values.filter { it.connection === connection }.toList()
        val retiredUploads =
            attachmentJobs.values.filter { it.first === connection }.map { it.second }
        retiredUploads.forEach { it.cancel() }
        retired.forEach {
            draftWork.remove(it.target.key)
            it.job?.cancel()
        }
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
                retired.forEach { synchronize(next, it.target, refresh = true) }
                resumeSends(next)
                if (retiredUploads.isNotEmpty())
                    next.scope.launch {
                        retiredUploads.forEach { it.join() }
                        resumeAttachmentUploads(next)
                    }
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
        val (key, entry) =
            mutable.value.journal?.entries?.entries?.firstOrNull {
                it.value.pending?.firstInput != null
            } ?: return
        entry.pending?.eventId?.let(userInitiatedEventIds::remove)
        put(key, entry.copy(pending = null))
        operations[key]?.let { op ->
            finish(op)
            op.job?.cancel()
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
    ) {
        val ticket = ++revision
        val value =
            if (journal.format < 2 && journal.entries.values.any { it.recovery != null })
                journal.copy(format = 2)
            else journal
        val pending = store.persist(identity, value.withoutProcessPending())
        mutable.value =
            mutable.value.copy(
                journal = value,
                persistence = ComposerPersistence.Pending,
                receiptMessages = receiptMessages,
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
                    value.sendDestination == null &&
                    !value.destinationUnavailable &&
                    value.recovery == null &&
                    value.suggestionOption == null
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
                else
                    restored.copy(
                        entries =
                            restored.entries +
                                firstInputs.mapValues { (key, input) ->
                                    (restored.entries[key] ?: ComposerEntry()).copy(pending = input)
                                },
                    )
            val journal =
                opening.fold(hydrated) { value, action ->
                    when (action) {
                        is OpeningComposerAction.Edit -> {
                            val key = action.target.draftKey(value)
                            serverTarget(key)?.threadId?.let(openingThreadDrafts::add)
                            value.editDraft(key, action.target.key, action.text)
                        }
                        is OpeningComposerAction.BeginNew -> value.beginNew(action.target.key)
                    }
                }
            mutable.value =
                mutable.value.copy(
                    journal = journal,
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
            if (saved != null)
                store.pruneAttachmentCache(
                    identity,
                    (restored.drafts.values +
                            firstInputs.values.mapNotNull { it.firstInput?.draft })
                        .flatMap { draft -> draft.attachments.map { it.key } }
                        .toSet(),
                )
            synchronizeOpeningThreadDrafts()
            connections.firstOrNull { it.canUseRemote() }?.let(::resumeSends)
            connections
                .firstOrNull { it.canUseRemote() && it.service.attachmentService != null }
                ?.let(::resumeAttachmentUploads)
        }
    }

    fun open(connection: Connection, target: ComposerTarget): Job? {
        if (!connection.current()) return null
        restoreJournal()
        if (target.suggestionId != null) return restoring
        if (!connection.canUseRemote()) return null
        openedTarget = target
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
                server?.let { synchronize(connection, it, refresh = true)?.join() }
            }
        }
    }

    suspend fun prefillNew(connection: Connection, prefix: String): ComposerPrefillResult {
        val target = ComposerTarget()
        open(connection, target)?.join() ?: return ComposerPrefillResult.Unavailable
        val key = ServerDraftTarget().key
        // Joining a draft read can also start a follow-up refresh queued while it was in flight.
        while (true) {
            val job = draftWork[key]?.job ?: break
            job.join()
        }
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
        beginNew(connection, null)
        val text = mutable.value.entry(target).text
        val command = prefix.trimEnd()
        val existing = text.trimStart()
        val alreadyPrefilled =
            existing.startsWith(command) &&
                (existing.length == command.length || existing[command.length].isWhitespace())
        if (!alreadyPrefilled) edit(connection, target, prefix + text)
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
                while (true) {
                    val job = draftWork[key]?.job ?: break
                    job.join()
                }
                requireCurrent(operation)
                check(key !in operations)
                var journal = checkNotNull(mutable.value.journal)
                val target = ServerDraftTarget(threadId)
                val before = journal.drafts[key]
                val original = connection.service.composerDraft(target)
                currentCoroutineContext().ensureActive()
                requireCurrent(operation)
                check(key !in operations && key !in draftWork)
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
                    if (keepRemote)
                        remote.attachments.map { reference ->
                            local.attachments.firstOrNull { it.reference?.id == reference.id }
                                ?: reference.restoredAttachment()
                        }
                    else emptyList()
                val retainedFiles = if (localOwnsDraft) local.attachments else emptyList()
                val files =
                    (retainedFiles +
                            existingFiles +
                            preset.attachments.map { it.restoredAttachment() })
                        .distinctBy { it.reference?.id ?: it.key }
                val existingParts = buildList {
                    if (keepRemote) addAll(checkNotNull(original.messageParts()))
                    if (localOwnsDraft) {
                        if (keepRemote && remote.text.isNotEmpty() && local.text.isNotEmpty())
                            add(textDraftPart("\n\n"))
                        addAll(
                            local.structuredParts?.replaceDraftText(local.text)
                                ?: listOf(textDraftPart(local.text)).filter {
                                    local.text.isNotEmpty()
                                },
                        )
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
                    if (existingParts.any { it.stringField("type") == "text" })
                        add(textDraftPart("\n\n"))
                    addAll(existingParts)
                }
                    .withDraftFiles(files.mapNotNull { it.reference })
                val merged =
                    local.copy(
                        text = parts.draftText(),
                        dirty = true,
                        revision = local.revision + 1,
                        source = key,
                        attachments = files,
                        structuredParts =
                            parts.takeIf {
                                preset.structuredParts != null ||
                                    keepRemote && remote.structuredParts != null ||
                                    localOwnsDraft && local.structuredParts != null
                            },
                    )
                readableDrafts += key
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
            if (syncDraft) synchronize(connection, ServerDraftTarget(threadId))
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
        parts: () -> List<JsonObject>,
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
                    val document = parts()
                    val text =
                        document.draftText().takeUnless(String::isBlankWebDraft)
                            ?: previous.text.takeUnless(String::isBlankWebDraft)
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
                ),
            )
        }
        dispatch(op)
        op.job?.join()
        return mutable.value.entry(target).receipt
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
        draft?.attachments?.forEach { discardAttachment(it.key) }
    }

    fun edit(connection: Connection, target: ComposerTarget, text: String) {
        if (!connection.current()) return
        val journal = mutable.value.journal
        if (journal == null) {
            queueOpening(OpeningComposerAction.Edit(target, text))
            return
        }
        val key = target.draftKey(journal)
        if (journal.drafts[key]?.text.orEmpty() == text) return
        replace(journal.editDraft(key, target.key, text))
        val draft = serverTarget(key) ?: return
        if (connection.canUseRemote()) synchronize(connection, draft)
        else if (draft.threadId != null) {
            openingThreadDrafts += draft.threadId
            synchronizeOpeningThreadDrafts()
        }
    }

    // open() refreshes the workspace draft once new-chat access is ready. A thread edited
    // during startup may no longer be on screen when the journal or workspace access is ready.
    private fun synchronizeOpeningThreadDrafts() {
        if (openingThreadDrafts.isEmpty()) return
        val connection = connections.firstOrNull { it.canUseRemote() } ?: return
        openingThreadDrafts.forEach { synchronize(connection, ServerDraftTarget(it)) }
        openingThreadDrafts.clear()
    }

    private fun ComposerJournal.editDraft(
        key: String,
        source: String,
        text: String,
    ): ComposerJournal {
        val draft = drafts[key] ?: EditableComposerDraft()
        return copy(drafts = drafts + (key to draft.editedText(text, source)))
    }

    fun receiveShare(connection: Connection, text: String, uris: List<Uri>) {
        if (!connection.current()) return
        val sharedText = text.takeUnless(String::isBlankWebDraft).orEmpty()
        val contentUris = uris.filter { it.scheme.equals("content", ignoreCase = true) }
        if (sharedText.isEmpty() && contentUris.isEmpty()) return
        val draftKey = ServerDraftTarget().key
        if (mutable.value.journal != null) beginNew(connection, null)
        val selection =
            if (contentUris.isEmpty()) null else PendingAttachmentSelection(draftKey, draftKey)
        if (selection != null) {
            val initial = mutable.value
            mutable.value =
                initial.copy(
                    readingAttachmentSelections = initial.readingAttachmentSelections + selection,
                )
        }
        val work =
            localScope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                try {
                    restoreJournal()
                    restoring?.join()
                    val selected =
                        if (contentUris.isEmpty()) emptyList()
                        else store.readAttachmentMetadata(contentUris)
                    if (selection != null) {
                        uiState.first { state ->
                            val key = selection.destination(state.journal)
                            state.readingAttachmentSelections.firstOrNull {
                                it.destination(state.journal) == key
                            } === selection
                        }
                    }
                    val initialJournal = mutable.value.journal ?: return@launch
                    val journal = initialJournal.beginNew(draftKey)
                    if (journal.entries[draftKey]?.pending != null) return@launch
                    val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
                    val mergedText =
                        when {
                            sharedText.isEmpty() -> draft.text
                            draft.text.isBlankWebDraft() -> sharedText
                            else -> "${draft.text}\n\n$sharedText"
                        }
                    val freshAttachments = selected.map { it.second }
                    val mergedAttachments = draft.attachments + freshAttachments
                    val updatedDraft =
                        draft.copy(
                            text = mergedText,
                            dirty = true,
                            revision = draft.revision + 1,
                            source = draftKey,
                            attachments = mergedAttachments,
                            structuredParts = draft.structuredParts?.replaceDraftText(mergedText),
                        )
                    replace(journal.copy(drafts = journal.drafts + (draftKey to updatedDraft)))
                    val remote = connections.firstOrNull {
                        it.canUseRemote() && it.service.attachmentService != null
                    }
                    if (mergedAttachments.all { it.reference != null }) {
                        connections
                            .firstOrNull { it.canUseRemote() }
                            ?.let { synchronize(it, ServerDraftTarget()) }
                    }
                    selected.forEach { (uri, attachment) ->
                        if (remote != null) startAttachment(remote, attachment, uri)
                        else stageLocalAttachment(attachment, uri)
                    }
                } finally {
                    if (selection != null) {
                        val state = mutable.value
                        mutable.value =
                            state.copy(
                                readingAttachmentSelections =
                                    state.readingAttachmentSelections - selection,
                            )
                    }
                    if (localWork.remove(self)) releaseWhenIdle()
                }
            }
        retainLocalWork(work)
        restoreJournal()
        work.start()
    }

    fun addAttachments(
        connection: Connection,
        draftKey: String,
        source: String,
        uris: List<Uri>,
        replacing: String? = null,
    ) {
        if (!connection.canUseRemote() || connection.service.attachmentService == null) return
        val contentUris = uris.filter { it.scheme == "content" }
        if (contentUris.isEmpty()) return
        val selection = PendingAttachmentSelection(draftKey, source)
        connection.scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val initial = mutable.value
            mutable.value =
                initial.copy(
                    readingAttachmentSelections = initial.readingAttachmentSelections + selection,
                )
            try {
                restoreJournal()
                restoring?.join()
                if (!connection.current()) return@launch
                val selected = store.readAttachmentMetadata(contentUris)
                // Publish picker results for the same draft in selection order.
                uiState.first { state ->
                    val key = selection.destination(state.journal)
                    state.readingAttachmentSelections.firstOrNull {
                        it.destination(state.journal) == key
                    } === selection
                }
                if (!connection.current()) return@launch
                val journal = mutable.value.journal ?: return@launch
                val key = selection.destination(journal)
                val draft = journal.drafts[key] ?: EditableComposerDraft()
                val old = draft.attachments
                val fresh = selected.map { it.second }
                val attachments =
                    if (replacing == null) old + fresh
                    else {
                        val index = old.indexOfFirst { it.key == replacing }
                        if (index < 0) return@launch
                        old.take(index) + fresh + old.drop(index + 1)
                    }
                putAttachments(connection, key, draft.copy(source = source), attachments)
                replacing?.let(::discardAttachment)
                selected.forEach { (uri, attachment) ->
                    startAttachment(connection, attachment, uri)
                }
            } finally {
                val state = mutable.value
                mutable.value =
                    state.copy(
                        readingAttachmentSelections = state.readingAttachmentSelections - selection,
                    )
            }
        }
    }

    fun removeAttachment(connection: Connection, key: String) {
        if (!connection.current()) return
        val (draftKey, draft) = attachmentDraft(key) ?: return
        putAttachments(connection, draftKey, draft, draft.attachments.filterNot { it.key == key })
        discardAttachment(key)
    }

    fun retryAttachment(connection: Connection, key: String) {
        if (!connection.canUseRemote() || key in attachmentJobs) return
        val attachment = attachmentDraft(key)?.value?.attachments?.firstOrNull { it.key == key }
        if (attachment?.failure == AttachmentFailure.UploadFailed) {
            val reset = updateAttachment(connection, key) { it.copy(failure = null) } ?: return
            startAttachment(connection, reset)
        }
    }

    private fun attachmentDraft(key: String): Map.Entry<String, EditableComposerDraft>? =
        mutable.value.journal?.drafts?.entries?.firstOrNull { (_, draft) ->
            draft.attachments.any { it.key == key }
        }

    private fun putAttachments(
        connection: Connection,
        draftKey: String,
        draft: EditableComposerDraft,
        attachments: List<DraftChatAttachment>,
    ) {
        val journal = mutable.value.journal ?: return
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
        if (attachments.all { it.reference != null })
            serverTarget(draftKey)?.let { synchronize(connection, it) }
    }

    private fun updateAttachment(
        connection: Connection,
        key: String,
        transform: (DraftChatAttachment) -> DraftChatAttachment,
    ): DraftChatAttachment? {
        if (!connection.current()) return null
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

    private fun discardAttachment(key: String) {
        val work = attachmentJobs.remove(key)?.second
        work?.cancel()
        setAttachmentProgress(key, null)
        localScope.launch {
            work?.join()
            withContext(Dispatchers.IO) { attachmentFile(key).delete() }
        }
    }

    private fun resumeAttachmentUploads(connection: Connection) {
        if (!connection.canUseRemote()) return
        mutable.value.journal?.drafts?.values?.forEach { draft ->
            draft.attachments.forEach { startAttachment(connection, it) }
        }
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

    private fun updateAttachmentLocal(
        key: String,
        transform: (DraftChatAttachment) -> DraftChatAttachment,
    ): DraftChatAttachment? {
        val (draftKey, draft) = attachmentDraft(key) ?: return null
        val updated = transform(draft.attachments.first { it.key == key })
        val attachments = draft.attachments.map { if (it.key == key) updated else it }
        val journal = mutable.value.journal ?: return null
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
            val remote = connections.firstOrNull { it.canUseRemote() }
            if (remote != null) serverTarget(draftKey)?.let { synchronize(remote, it) }
        }
        return updated
    }

    private fun stageLocalAttachment(attachment: DraftChatAttachment, source: Uri) {
        val key = attachment.key
        if (attachment.reference != null || attachment.failure != null || key in attachmentJobs)
            return
        val job =
            localScope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                fun active() = attachmentJobs[key]?.second === self
                try {
                    var stagedForUpload: DraftChatAttachment? = null
                    try {
                        val file = attachmentFile(key)
                        val size = attachmentSlots.withPermit {
                            if (!active()) return@launch
                            store.contentResolver.stageChatAttachment(source, file)
                        }
                        if (size > MaxChatAttachmentBytes) throw AttachmentTooLarge()
                        if (!active()) return@launch
                        stagedForUpload =
                            updateAttachmentLocal(key) { it.copy(staged = true, size = size) }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (active()) {
                            updateAttachmentLocal(key) {
                                it.copy(
                                    failure =
                                        when (error) {
                                            is AttachmentTooLarge -> AttachmentFailure.TooLarge
                                            is AttachmentSourceUnavailable ->
                                                AttachmentFailure.SourceUnavailable
                                            else -> AttachmentFailure.UploadFailed
                                        },
                                )
                            }
                        }
                    } finally {
                        if (attachmentJobs[key]?.second === self) {
                            attachmentJobs.remove(key)
                        }
                    }
                    val ready = stagedForUpload ?: return@launch
                    connections
                        .firstOrNull { it.canUseRemote() && it.service.attachmentService != null }
                        ?.let { startAttachment(it, ready) }
                } finally {
                    if (localWork.remove(self)) releaseWhenIdle()
                }
            }
        attachmentJobs[key] = null to job
        retainLocalWork(job)
        job.start()
    }

    private fun startAttachment(
        connection: Connection,
        attachment: DraftChatAttachment,
        source: Uri? = null,
    ) {
        val service = connection.service.attachmentService ?: return
        val key = attachment.key
        if (attachment.reference != null || attachment.failure != null || key in attachmentJobs)
            return
        val job =
            connection.scope.launch(start = CoroutineStart.LAZY) {
                val self = checkNotNull(currentCoroutineContext()[Job])
                fun current() = attachmentJobs[key]?.second === self && connection.current()
                try {
                    val file = attachmentFile(key)
                    val size = attachmentSlots.withPermit {
                        if (!current()) return@launch
                        when {
                            source != null ->
                                store.contentResolver.stageChatAttachment(source, file)
                            else ->
                                withContext(Dispatchers.IO) {
                                    if (!file.isFile) throw AttachmentSourceUnavailable()
                                    file.length()
                                }
                        }
                    }
                    if (size > MaxChatAttachmentBytes) throw AttachmentTooLarge()
                    if (!current()) return@launch
                    val staged =
                        updateAttachment(connection, key) { it.copy(staged = true, size = size) }
                            ?: return@launch
                    val progress = MutableStateFlow<Int?>(null)
                    val observer = launch {
                        progress.collect { if (current()) setAttachmentProgress(key, it) }
                    }
                    try {
                        var failures = 0
                        while (current()) {
                            try {
                                val reference = attachmentSlots.withPermit {
                                    if (!current()) return@launch
                                    progress.value = 0
                                    service.uploadChatAttachment(file, staged) { bytes ->
                                        progress.value =
                                            if (size == 0L) 100
                                            else ((bytes.coerceIn(0, size) * 100) / size).toInt()
                                    }
                                }
                                if (current())
                                    updateAttachment(connection, key) {
                                        it.copy(reference = reference)
                                    }
                                break
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val wait = uploadRetryDelay(error)
                                if (wait == null || failures == ChatDependencyRetryCount)
                                    throw error
                                failures++
                                progress.value = null
                                delay(wait)
                            }
                        }
                    } finally {
                        observer.cancel()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (current()) {
                        updateAttachment(connection, key) {
                            it.copy(
                                failure =
                                    when (error) {
                                        is AttachmentTooLarge -> AttachmentFailure.TooLarge
                                        is AttachmentSourceUnavailable ->
                                            AttachmentFailure.SourceUnavailable
                                        else -> AttachmentFailure.UploadFailed
                                    },
                            )
                        }
                        report(connection, error)
                    }
                } finally {
                    if (attachmentJobs[key]?.second === self) {
                        attachmentJobs.remove(key)
                        setAttachmentProgress(key, null)
                    }
                }
            }
        attachmentJobs[key] = connection to job
        job.start()
    }

    private fun uploadRetryDelay(error: Exception): Long? =
        when (error) {
            is AttachmentStorageRejection -> uploadRetryDelay(error.response)
            is IOException,
            is ApiFailure.Network -> ChatDependencyRetryDelayMillis
            is ApiFailure.Http ->
                if (error.status in 500..599 || error.status in setOf(408, 425, 429))
                    retryAfterDelayMillis(error.retryAfterSeconds) ?: ChatDependencyRetryDelayMillis
                else null
            else -> null
        }

    private fun restoreCompatibleDraft(target: ComposerTarget) {
        val state = mutable.value
        val journal = state.journal ?: return
        val key = journal.compatibleDraftKey(target) ?: return
        val draftKey = state.draftKey(target)
        val draft = journal.drafts[draftKey] ?: EditableComposerDraft()
        if (draft.text.isNotEmpty() || draft.hasContent) return
        replace(
            journal.copy(
                legacyDrafts = journal.legacyDrafts - key,
                drafts =
                    journal.drafts +
                        (draftKey to
                            draft.editedText(journal.legacyDrafts.getValue(key), target.key)),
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

    /**
     * One serialized read/write worker per canonical target; newer edits never cancel an in-flight
     * PATCH.
     */
    private fun synchronize(
        connection: Connection,
        target: ServerDraftTarget,
        refresh: Boolean = false,
    ): Job? {
        if (
            !connection.canUseRemote() ||
                target.threadId == null && mutable.value.context != ComposerContext.Ready
        )
            return null
        draftWork[target.key]?.let {
            it.refresh = it.refresh || refresh
            return it.job
        }
        if (!refresh && mutable.value.synchronization[target.key] == ComposerSync.Unsupported)
            return null
        val work = DraftWork(connection, target)
        draftWork[target.key] = work
        work.job =
            connection.scope.launch {
                fun current() = connection.current() && draftWork[target.key] === work
                try {
                    var journal = mutable.value.journal ?: return@launch
                    if (refresh || target.key !in readableDrafts) {
                        val before = journal.drafts[target.key] ?: EditableComposerDraft()
                        readableDrafts.remove(target.key)
                        syncStatus(target.key, ComposerSync.Loading)
                        val list = connection.chatList
                        val indexVersion = list?.draftIndexRequestVersion
                        val document =
                            ChatDependencyRetry().read(isCurrent = ::current) {
                                connection.service.composerDraft(target)
                            }
                        val remote =
                            if (before.structuredParts != null) document.structuredContent()
                            else document.editableContent()
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@launch
                        if (remote == null) {
                            syncStatus(target.key, ComposerSync.Unsupported)
                            return@launch
                        }
                        if (target.threadId != null && indexVersion != null)
                            list.confirmDraftPresence(
                                target.threadId,
                                remote.hasContent,
                                indexVersion,
                            )
                        readableDrafts += target.key
                        journal = mutable.value.journal ?: return@launch
                        val local = journal.drafts[target.key] ?: EditableComposerDraft()
                        val localReferences = local.attachments.map { it.reference }
                        if (
                            !local.dirty &&
                                local.revision == before.revision &&
                                (local.text != remote.text ||
                                    localReferences != remote.attachments ||
                                    local.structuredParts != remote.structuredParts)
                        ) {
                            val unmatched =
                                local.attachments
                                    .groupBy { it.reference }
                                    .mapValues { (_, files) ->
                                        ArrayDeque(files)
                                    }
                            val attachments =
                                remote.attachments.map { reference ->
                                    unmatched[reference]?.removeFirstOrNull()
                                        ?: reference.restoredAttachment()
                                }
                            replace(
                                journal.copy(
                                    drafts =
                                        journal.drafts +
                                            (target.key to
                                                local.copy(
                                                    text = remote.text,
                                                    attachments = attachments,
                                                    structuredParts = remote.structuredParts,
                                                )),
                                ),
                            )
                            unmatched.values.flatten().forEach { discardAttachment(it.key) }
                        }
                        val opened = openedTarget
                        if (
                            opened != null &&
                                !local.dirty &&
                                local.revision == before.revision &&
                                remote.text.isEmpty() &&
                                !remote.hasContent &&
                                mutable.value.draftKey(opened) == target.key &&
                                mutable.value.entry(opened).pending == null &&
                                mutable.value.readingAttachmentSelections.none {
                                    it.destination(journal) == target.key
                                }
                        )
                            restoreCompatibleDraft(opened)
                    }
                    while (current()) {
                        val state = mutable.value
                        val draft = state.journal?.drafts?.get(target.key) ?: break
                        if (!draft.dirty) break
                        // Keep the shared source draft while an empty next editor awaits
                        // acceptance.
                        if (target.threadId == null && state.firstInputPending && !draft.hasContent)
                            break
                        val attachments = draft.attachments.mapNotNull { it.reference }
                        if (attachments.size != draft.attachments.size) {
                            syncStatus(target.key, ComposerSync.Idle)
                            return@launch
                        }
                        syncStatus(target.key, ComposerSync.Saving)
                        // Web flushes explicit clears immediately; ordinary edits use its 500ms
                        // debounce.
                        if (
                            (draft.text.isNotEmpty() || draft.attachments.isNotEmpty()) &&
                                withTimeoutOrNull(500) {
                                    uiState.first { it.journal?.drafts?.get(target.key) != draft }
                                } != null
                        )
                            continue
                        val latest = mutable.value.journal?.drafts?.get(target.key) ?: break
                        if (latest != draft) continue
                        val saved = store.load(identity)
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@launch
                        if (mutable.value.journal?.drafts?.get(target.key) != draft) continue
                        if (!saved.durable || saved.journal.drafts[target.key] != draft)
                            throw IOException("Draft is not durable")
                        var failures = 0
                        while (
                            current() && mutable.value.journal?.drafts?.get(target.key) == draft
                        ) {
                            try {
                                if (draft.structuredParts != null)
                                    connection.service.saveComposerDocument(
                                        target,
                                        plainDraftDocument(
                                            draft.text,
                                            attachments,
                                            draft.structuredParts,
                                        ),
                                    )
                                else if (attachments.isEmpty())
                                    connection.service.saveComposerDraft(target, draft.text)
                                else {
                                    val service =
                                        connection.service.attachmentService ?: return@launch
                                    service.saveAttachmentDraft(target, draft.text, attachments)
                                }
                                break
                            } catch (error: ApiFailure) {
                                if (
                                    mutable.value.journal?.drafts?.get(target.key) != draft &&
                                        error.boundedApiRetryDelayMillis(0) != null
                                )
                                    break
                                val wait =
                                    error.boundedApiRetryDelayMillis(failures++) ?: throw error
                                withTimeoutOrNull(wait) {
                                    uiState.first { it.journal?.drafts?.get(target.key) != draft }
                                }
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@launch
                        if (mutable.value.journal?.drafts?.get(target.key) != draft) continue
                        target.threadId?.let {
                            connection.chatList?.confirmDraftPresence(
                                it,
                                draft.hasContent,
                            )
                        }
                        journal = mutable.value.journal ?: return@launch
                        if (journal.drafts[target.key] == draft)
                            replace(
                                journal.copy(
                                    drafts =
                                        journal.drafts + (target.key to draft.copy(dirty = false)),
                                ),
                            )
                    }
                    if (current()) syncStatus(target.key, ComposerSync.Saved)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (current()) {
                        report(connection, error)
                        syncStatus(
                            target.key,
                            if (error is ApiFailure.Network) ComposerSync.NetworkFailed
                            else ComposerSync.Failed,
                        )
                    }
                } finally {
                    if (draftWork[target.key] === work) {
                        draftWork.remove(target.key)
                        if (work.refresh && connection.current())
                            synchronize(connection, target, refresh = true)
                    }
                }
            }
        return work.job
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
        deletedProjectId: String,
    ) {
        if (!connection.current() || target.threadId != null || target.suggestionId != null) return
        val state = mutable.value
        val journal = state.journal ?: return
        if (state.firstInputPending) return
        val current = state.entry(target)
        if (
            current.pending != null ||
                current.createdThreadId != null ||
                current.destinationUnavailable
        )
            return
        val selected = current.sendDestination
        val effectiveProjectId = if (selected != null) selected.projectId else target.projectId
        val workspaceKey = ComposerTarget().key
        val migratedDestination =
            when {
                effectiveProjectId == deletedProjectId -> null
                target.projectId == deletedProjectId && selected != null ->
                    selected.takeIf { it.projectId != null || it.projectName != null }
                else -> return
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
    }

    fun acknowledgeProjectChildren(connection: Connection, ids: Set<String>) {
        if (!connection.current()) return
        val journal = mutable.value.journal ?: return
        if (ids.any(journal.awaitingProjectChildren::containsKey))
            replace(journal.copy(awaitingProjectChildren = journal.awaitingProjectChildren - ids))
    }

    fun acknowledge(connection: Connection, threadId: String) {
        if (!connection.current()) return
        val journal = mutable.value.journal ?: return
        journal.entries
            .filterValues { it.createdThreadId == threadId }
            .forEach { (key, entry) ->
                put(key, entry.copy(createdThreadId = null, sendDestination = null))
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
                journal.newChatModel == selection
        )
            return
        replace(journal.copy(newChatModel = selection))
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
        val attachments = uploaded.map { checkNotNull(it.reference) }
        val hasPlainText = !entry.text.isBlankWebDraft()
        val hasText = hasPlainText || draft.hasStructuredContent
        val structuredMessage =
            draft.structuredParts?.let {
                wireMessage(it.replaceDraftText(entry.text).withDraftFiles(attachments))
            }
        val threadId = target.threadId ?: newProjectOperationId(store.wallMillis())
        val eventId = UUID.randomUUID().toString()
        val draftModel = journal.newChatModel.takeIf { target.threadId == null }
        val pending =
            PendingText(
                    eventId,
                    threadId,
                    null,
                    SendRequestVariant1(
                        prompt = if (hasPlainText) entry.text else AttachmentOnlyPrompt,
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
                                ),
                        )
                    }
                }
        userInitiatedEventIds.add(pending.eventId)
        replace(
            journal.copy(
                entries =
                    journal.entries +
                        (op.key to entry.copy(text = "", pending = pending, receipt = null)),
                newChatModel = journal.newChatModel.takeIf { pending.create == null },
                drafts =
                    journal.drafts +
                        (draftKey to
                            draft.copy(
                                text = "",
                                attachments = emptyList(),
                                structuredParts = null,
                                dirty = true,
                                revision = draft.revision + 1,
                                source = target.key,
                            )),
            ),
        )
        skip?.attachments?.forEach { discardAttachment(it.key) }
        if (pending.firstInput == null) serverTarget(draftKey)?.let { synchronize(connection, it) }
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
            if (reset && unconfirmed != null) RecoveryOperationPhase.CheckingReset
            else RecoveryOperationPhase.Preparing
        val op = begin(connection, target.key, recovery = selected to phase) ?: return
        op.job =
            connection.scope.launch {
                try {
                    val data = recovery.validate(selected, generation)
                    requireCurrent(op)
                    if (!data.classification.canContinue) throw RecoveryUnavailable()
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
                                attempt.outcome == ResetSubscriptionResultOutcome.NOCREDIT)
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
                    if (reset && attempt.outcome == ResetSubscriptionResultOutcome.NOCREDIT)
                        return@launch
                    val current = recovery.validate(selected, generation)
                    requireCurrent(op)
                    if (
                        !current.classification.canContinue ||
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
                    if (entry.suggestionOption == "custom") deliverCustomDirection(op, pending)
                    else if (pending.firstInput != null) deliverFirstInput(op)
                    else if (pending.started == null) deliverSuggestion(op)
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

    private suspend fun deliverCustomDirection(op: Operation, initial: PendingText) {
        op.inputMayHaveBeenSent = initial.stage == TextStage.Sending
        val service = op.connection.service
        op.connection.chatList?.showOutgoingActivity(initial)
        var failures = 0
        while (true) {
            requireCurrent(op)
            val pending = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
            val checking = op.inputMayHaveBeenSent
            var observation: InputObservation? = null
            var retryAfterSeconds: Long? = null
            try {
                if (checking) observation = readInput(op, pending.threadId, pending.eventId)
                val disposition = observation?.disposition
                val canPost = !checking || pending.canReplayDirection(store.wallMillis())
                if (disposition != null && (disposition == TextDisposition.Rejected || !canPost)) {
                    settle(op, pending, disposition, sequence = observation.sequence)
                    return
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
                    // A same-ID replay also completes the feed receipt after input acceptance.
                    val receipt = service.sendInput(sending.send)
                    requireCurrent(op)
                    if (receipt.threadId != sending.threadId)
                        throw ApiFailure.IncompatibleResponse()
                    settle(
                        op,
                        sending,
                        disposition ?: TextDisposition.Accepted,
                        sequence = observation?.sequence,
                    )
                    return
                }
            } catch (error: ApiFailure) {
                requireCurrent(op)
                observation?.disposition?.let {
                    settle(op, pending, it, sequence = observation.sequence)
                    report(op.connection, error)
                    return
                }
                // Rejection of a replay says nothing about acceptance of the earlier attempt.
                if (!checking && error.definitelyUnsentDirection()) {
                    op.inputMayHaveBeenSent = false
                    throw error
                }
                if (
                    error is ApiFailure.Unauthenticated ||
                        error is ApiFailure.UpdateRequired ||
                        error is ApiFailure.Http && error.status == 401
                )
                    throw error
                retryAfterSeconds = error.retryAfterSeconds()
            }
            delay(continuousRetryDelayMillis(failures, retryAfterSeconds))
            if (failures < continuousRetryDelays.lastIndex) failures++
        }
    }

    private fun ApiFailure.definitelyUnsentDirection(): Boolean =
        when (this) {
            is ApiFailure.Unauthenticated -> true
            is ApiFailure.Network -> connectionFailed
            is ApiFailure.Http -> status in 400..499 && status !in setOf(408, 425, 429)
            is ApiFailure.UpdateRequired,
            is ApiFailure.IncompatibleResponse -> false
        }

    private suspend fun deliverFirstInput(op: Operation) {
        var failures = 0
        while (true) {
            requireCurrent(op)
            val pending = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
            val replay = pending.stage == TextStage.Sending
            var sending = if (replay) pending else stage(op, pending, TextStage.Sending)
            op.inputMayHaveBeenSent = replay
            var retryAfterSeconds: Long? = null
            try {
                if (replay) {
                    sending = restrictFirstInputReplay(op, sending)
                    val observed =
                        readInput(op, sending.threadId, sending.eventId, firstInput = true)
                    observed?.disposition?.let {
                        settle(op, sending, it, sequence = observed.sequence)
                        return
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
                        return
                    } catch (error: ApiFailure.Http) {
                        requireCurrent(op)
                        // The server can reject an expired identity before it looks up acceptance.
                        if (
                            replay &&
                                error.status == 409 &&
                                (error.code == "CONFLICT" || error.code == null)
                        ) {
                            keepFirstInputUnconfirmed(op, sending)
                            retryAfterSeconds = error.retryAfterSeconds()
                        } else if (
                            error.status in 400..499 &&
                                error.status !in setOf(401, 408, 425, 429) &&
                                error.code != "PROJECT_ORDER_CHANGED"
                        ) {
                            rejectFirstInput(op, sending, error)
                            return
                        } else throw error
                    }
                }
            } catch (error: ApiFailure) {
                requireCurrent(op)
                if (
                    error is ApiFailure.Unauthenticated ||
                        error is ApiFailure.UpdateRequired ||
                        error is ApiFailure.Http && error.status in setOf(401, 403)
                ) {
                    // A read denial leaves earlier delivery unknown.
                    userInitiatedEventIds.remove(sending.eventId)
                    val entry = checkNotNull(mutable.value.journal?.entries?.get(op.key))
                    put(op.key, entry.copy(pending = null))
                    op.connection.onFailure(error)
                    return
                }
                retryAfterSeconds = error.retryAfterSeconds()
            }
            delay(continuousRetryDelayMillis(failures, retryAfterSeconds))
            if (failures < continuousRetryDelays.lastIndex) failures++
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
        val currentDraft = journal.drafts["new:"] ?: EditableComposerDraft()
        val restored =
            if (!currentDraft.hasContent) draft
            else
                draft.copy(
                    text =
                        listOf(draft.text, currentDraft.text)
                            .filter { it.isNotEmpty() }
                            .joinToString("\n\n"),
                    attachments =
                        (draft.attachments + currentDraft.attachments).distinctBy { it.key },
                    structuredParts =
                        (draft.structuredParts.orEmpty() + currentDraft.structuredParts.orEmpty())
                            .takeIf { it.isNotEmpty() },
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
                drafts =
                    journal.drafts +
                        ("new:" to
                            restored.copy(
                                dirty = true,
                                revision = currentDraft.revision + 1,
                                source = op.key,
                            )),
            ),
        )
        synchronize(op.connection, ServerDraftTarget())
        if (unavailable) op.connection.chatList?.invalidateProjectMetadata()
        op.connection.publishFirstSendFailure(
            op.key,
            if (unavailable) R.string.composer_project_target_unavailable
            else R.string.composer_first_send_rejected,
        )
    }

    private suspend fun deliverAutomatically(op: Operation) {
        var failures = 0
        val first = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
        op.connection.chatList?.showOutgoingActivity(first)
        while (true) {
            requireCurrent(op)
            val pending = checkNotNull(mutable.value.journal?.entries?.get(op.key)?.pending)
            var retryAfterSeconds: Long? = null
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
                        settle(op, pending, it, sequence = observed.sequence)
                        return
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
                    return
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: ApiFailure) {
                requireCurrent(op)
                if (
                    error is ApiFailure.Unauthenticated ||
                        error is ApiFailure.UpdateRequired ||
                        error is ApiFailure.Http && error.status == 401
                ) {
                    report(op.connection, error)
                    return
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
                    return
                }
                retryAfterSeconds = error.retryAfterSeconds()
            }
            delay(continuousRetryDelayMillis(failures, retryAfterSeconds))
            if (failures < continuousRetryDelays.lastIndex) failures++
        }
    }

    private suspend fun deliverSuggestion(op: Operation) {
        val entry = checkNotNull(mutable.value.journal?.entries?.get(op.key))
        var pending = checkNotNull(entry.pending)
        op.inputMayHaveBeenSent = pending.stage == TextStage.Sending
        op.connection.chatList?.showOutgoingActivity(pending)
        if (pending.stage == TextStage.Sending) {
            val observed = op.connection.service.observeInput(pending.threadId, pending.eventId)
            requireCurrent(op)
            if (observed.threadId != pending.threadId || observed.eventId != pending.eventId)
                throw ApiFailure.IncompatibleResponse()
            if (observed.disposition != null) {
                settle(op, pending, observed.disposition, sequence = observed.sequence)
                return
            }
        }
        pending =
            createInputThread(op, pending) { create ->
                requestSuggestionInput(op) { op.connection.service.createThread(create) }
            }
        pending = stage(op, pending, TextStage.Sending)
        durable(op, pending)
        op.inputMayHaveBeenSent = true
        val result = requestSuggestionInput(op) { op.connection.service.sendInput(pending.send) }
        requireCurrent(op)
        if (result.threadId != pending.threadId) throw ApiFailure.IncompatibleResponse()
        settle(op, pending, TextDisposition.Accepted)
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

    private suspend fun <T> requestSuggestionInput(op: Operation, request: suspend () -> T): T =
        try {
            request()
        } catch (error: ApiFailure.Http) {
            if (error.status in setOf(400, 403, 404, 409, 422) && current(op)) {
                val entry = checkNotNull(mutable.value.journal?.entries?.get(op.key))
                entry.pending?.let {
                    op.connection.chatList?.refreshAfterSendFailure(it, rejected = true)
                }
                put(
                    op.key,
                    entry.copy(
                        pending = null,
                        suggestionOption = null,
                        createdThreadId =
                            entry.pending
                                ?.takeIf {
                                    it.create != null && it.stage == TextStage.Sending
                                }
                                ?.threadId ?: entry.createdThreadId,
                    ),
                )
            }
            throw error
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
                                        preview.copy(
                                            disposition = observed.disposition,
                                            sequence = observed.sequence ?: preview.sequence,
                                        )),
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
        sequence: Long? = null,
        retainRejectedSend: Boolean = false,
    ) {
        if (!current(op)) return
        val journal = mutable.value.journal ?: return
        val entry = journal.entries[op.key] ?: return
        if (entry.pending?.eventId != pending.eventId) return
        if (op.key.startsWith(SuggestionDraftPrefix)) {
            settleSuggestion(op, entry, pending, disposition, sequence)
            return
        }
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
                receipt = TextReceipt(pending.threadId, pending.eventId, disposition),
                createdThreadId = null,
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
                    it.sendDestination != null ||
                    it.destinationUnavailable ||
                    it.recovery != null ||
                    it.suggestionOption != null
            }
        var entries = (meaningful - op.key) + (destination to value)
        if (pending.createsChat)
            entries =
                entries +
                    (op.key to
                        ComposerEntry(
                            createdThreadId = pending.threadId,
                            sendDestination =
                                pending.firstInput?.let { DraftSendDestination(pending.projectId) },
                        ))
        var drafts = journal.drafts
        // Late acceptance can find a draft already synced for the confirmed chat.
        if (pending.createsChat && !destinationHasDraft) {
            val source = "new:"
            val draft = drafts[source]
            if (draft != null && draft.source == op.key && draft.hasContent) {
                drafts =
                    drafts +
                        (destination to draft.copy(dirty = true)) +
                        (source to
                            draft.copy(
                                text = "",
                                attachments = emptyList(),
                                structuredParts = null,
                                dirty = true,
                                revision = draft.revision + 1,
                            ))
            }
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
                newChatModel = journal.newChatModel.takeIf { !pending.createsChat },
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
                                .preview(disposition, sequence = sequence)
                                .copy(
                                    rejectedSend =
                                        pending
                                            .takeIf { retainRejectedSend }
                                            ?.copy(attachmentFiles = emptyMap()),
                                )),
        )
        deleteSentAttachmentFiles(pending)
        if (pending.createsChat) {
            synchronize(op.connection, ServerDraftTarget())
            synchronize(op.connection, ServerDraftTarget(pending.threadId))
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
            list?.refreshAfterSendFailure(pending, rejected = true)
        } else {
            list?.acknowledgeOutgoingActivity(pending)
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
        sequence: Long?,
    ) {
        val userInitiated = userInitiatedEventIds.remove(pending.eventId)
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
            op.connection.chatList?.refreshAfterSendFailure(pending, rejected = true)
            return
        }
        val receipt = TextReceipt(pending.threadId, pending.eventId, disposition)
        put(
            op.key,
            entry.copy(pending = null, receipt = receipt),
            mutable.value.receiptMessages +
                (pending.eventId to pending.preview(disposition, sequence = sequence)),
        )
        val create = pending.create
        if (create != null)
            op.connection.chatList?.retainAcceptedNewChats(
                listOf(ProvisionalChat(pending.threadId, create.projectId)),
            )
        else op.connection.chatList?.acknowledgeOutgoingActivity(pending)
        op.connection.accepted(pending.threadId)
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

    private fun report(connection: Connection, error: Exception) {
        if (
            error is ApiFailure.Unauthenticated ||
                error is ApiFailure.UpdateRequired ||
                error is ApiFailure.Http && error.status == 401
        )
            connection.onFailure(error)
    }

    private fun fail(op: Operation, error: Exception) {
        if (current(op)) {
            val entry = mutable.value.journal?.entries?.get(op.key)
            val pending = entry?.pending
            if (!op.checking && pending != null) {
                if (entry.suggestionOption == "custom" && !op.inputMayHaveBeenSent) {
                    settleSuggestion(op, entry, pending, TextDisposition.Rejected, sequence = null)
                } else {
                    val rejected =
                        !op.inputMayHaveBeenSent ||
                            error is ApiFailure.Http && error.status in setOf(400, 403, 404, 422)
                    op.connection.chatList?.refreshAfterSendFailure(pending, rejected)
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
