package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.writeDidNotExecute
import ai.okou.android.auth.WorkspaceIdentity
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Serializes canonical draft reads and writes by target for the shared workspace composer. */
internal class ServerDraftSynchronizer(
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
    private val state: StateFlow<ComposerState>,
    private val publish: (ComposerJournal?, ThreadDraftFlags) -> Unit,
    private val syncStatus: (String, ComposerSync) -> Unit,
    private val restoreCompatibleDraft: (ComposerTarget) -> Unit,
    private val discardAttachment: (String) -> Unit,
    private val report: (ChatComposerOwner.Connection, Exception) -> Unit,
) {
    class Suggestion(val key: String, val option: String, val draft: ComposerDraft)

    private class DraftRead(val order: Long, val document: ComposerDraft) {
        // Match the server's hasDraft rule even for parts this editor cannot restore.
        fun marker(readOnly: Boolean): SavedDraftMarker? {
            val message = document["draftUserMessage"]
            if (message == JsonNull) return SavedDraftMarker(hasContent = false, order = order)
            val parts = (message as? JsonObject)?.get("parts") as? JsonArray
            if (parts.isNullOrEmpty()) return null
            return SavedDraftMarker(hasContent = true, order = order, readOnly = readOnly)
        }
    }

    private class DraftWork(
        val connection: ChatComposerOwner.Connection,
        val target: ServerDraftTarget,
    ) {
        var job: Job? = null
        var refresh = false
        var syncRequested = false
    }

    private val draftWork = mutableMapOf<String, DraftWork>()
    private val sessions = mutableMapOf<String, DraftSyncSession>()
    private var openedTarget: ComposerTarget? = null

    fun show(target: ComposerTarget) {
        openedTarget = target
    }

    suspend fun awaitIdle(key: String) {
        // A completed read can start another refresh queued while it was in flight.
        while (true) {
            val job = draftWork[key]?.job ?: break
            job.join()
        }
    }

    fun session(key: String) =
        sessions.getOrPut(key) {
            // A pending first send can move to a new workspace owner within the same process.
            if (key == "new:") state.value.journal?.followUp?.sync ?: DraftSyncSession()
            else DraftSyncSession(isThread = true)
        }

    // After process death the journal is the only evidence of a possible write.
    // Capture it before opening edits can change the draft being compared.
    fun restoreReplacements(journal: ComposerJournal) {
        for ((key, draft) in journal.drafts) {
            if (draft.replaceIfUnchanged)
                session(key).pendingWrite(DraftSyncSession.Write.ReplaceIfUnchanged(draft))
        }
    }

    // Resolve ownership here, while the pending event and its draft session are in sync.
    fun listDraftFlags(
        journal: ComposerJournal,
        saved: Map<String, SavedDraftMarker> = state.value.draftFlags.saved,
    ) =
        threadDraftFlags(journal.drafts, saved) { key ->
            val eventId = journal.entries[key]?.pending?.eventId
            eventId != null && sessions[key]?.isSubmitting(eventId) == true
        }

    private fun DraftWork.current() = connection.current() && draftWork[target.key] === this

    private fun ComposerJournal.pendingFor(target: ServerDraftTarget) =
        if (target.threadId == null) workspaceSend else entries[target.key]?.pending

    private fun ServerDraftTarget.publishDraft(
        changed: ComposerJournal?,
        marker: SavedDraftMarker?,
    ) {
        val saved = state.value.draftFlags.saved
        val id = threadId
        val markers = if (id == null || marker == null) saved else saved + (id to marker)
        publish(changed, listDraftFlags(changed ?: checkNotNull(state.value.journal), markers))
    }

    // Reserve the same worker as an ordinary refresh. The caller waits for the draft and
    // card receipt to be durable before requesting a save.
    suspend fun prependSuggestion(
        connection: ChatComposerOwner.Connection,
        target: ServerDraftTarget,
        suggestion: Suggestion,
        checkDestination: suspend () -> Unit,
    ) = coroutineScope {
        val key = target.key
        awaitIdle(key)
        checkDestination()
        val work = DraftWork(connection, target)
        work.job = coroutineContext.job
        draftWork[key] = work
        try {
            val read = work.fetch()
            checkDestination()
            if (!applyRead(target, read, suggestion)) throw ApiFailure.IncompatibleResponse()
        } catch (error: Exception) {
            // A failed preset must not swallow a concurrent edit or refresh.
            work.refresh = work.syncRequested
            throw error
        } finally {
            work.finish()
        }
    }

    private fun applyRead(
        target: ServerDraftTarget,
        read: DraftRead,
        suggestion: Suggestion? = null,
    ): Boolean {
        val journal = state.value.journal ?: return false
        val local = journal.drafts[target.key] ?: EditableComposerDraft()
        val pending = journal.pendingFor(target)
        val updated =
            session(target.key).read(local, read.document, pending?.eventId, suggestion?.draft)
        if (updated == null) {
            if (suggestion != null) return false
            target.publishDraft(null, read.marker(readOnly = true))
            syncStatus(target.key, ComposerSync.Unsupported)
            return false
        }
        val changed =
            if (updated == local) null
            else {
                val entries =
                    if (suggestion == null) journal.entries
                    else
                        journal.entries +
                            (suggestion.key to
                                ComposerEntry(
                                    suggestionOption = suggestion.option,
                                    suggestionDraftThreadId = target.threadId,
                                ))
                journal.copy(drafts = journal.drafts + (target.key to updated), entries = entries)
            }
        target.publishDraft(changed, read.marker(readOnly = false))
        if (changed != null)
            (local.attachments - updated.attachments.toSet()).forEach { discardAttachment(it.key) }
        if (
            suggestion != null &&
                state.value.synchronization[target.key] == ComposerSync.Unsupported
        )
            syncStatus(target.key, ComposerSync.Idle)
        val opened = openedTarget
        if (
            opened != null &&
                !updated.needsSave &&
                pending == null &&
                updated.text.isEmpty() &&
                !updated.hasContent &&
                state.value.draftKey(opened) == target.key &&
                target.key !in state.value.readingAttachmentKeys.values
        )
            restoreCompatibleDraft(opened)
        return true
    }

    fun retire(connection: ChatComposerOwner.Connection): List<ServerDraftTarget> =
        draftWork.values
            .filter { it.connection === connection }
            .map { work ->
                draftWork.remove(work.target.key)
                work.job?.cancel()
                work.target
            }

    private fun DraftWork.finish() {
        if (draftWork[target.key] !== this) return
        draftWork.remove(target.key)
        if (refresh && connection.current()) synchronize(connection, target, refresh = true)
    }

    private suspend fun DraftWork.fetch(): DraftRead {
        session(target.key).readable = false
        while (true) {
            val read =
                ChatDependencyRetry().read(isCurrent = { current() }) {
                    // Each attempt covers refreshes received during the preceding backoff.
                    refresh = false
                    val order = ChatDraftOrder.next()
                    DraftRead(order, connection.service.composerDraft(target))
                }
            currentCoroutineContext().ensureActive()
            if (!current()) throw CancellationException("Draft connection retired")
            if (!refresh) return read
        }
    }

    private suspend fun DraftWork.read(): Boolean {
        syncStatus(target.key, ComposerSync.Loading)
        return applyRead(target, fetch())
    }

    private suspend fun DraftWork.save(
        draft: EditableComposerDraft,
        attachments: List<ChatAttachmentReference>,
        write: DraftSyncSession.Write,
    ): Boolean {
        val service = connection.service
        val session = session(target.key)
        val reset = write == DraftSyncSession.Write.Reset
        val started = ChatDraftOrder.next()
        // A replacement connection can observe a committed write before the receipt
        // arrives. Keep the attempted document in the shared session across cancellation.
        if (write is DraftSyncSession.Write.Replacement) session.pendingWrite(write)
        val receipt =
            if (write is DraftSyncSession.Write.Patch) {
                when {
                    draft.structuredParts != null ||
                        draft.mentions.isNotEmpty() ||
                        draft.hasFeedback ||
                        attachments.any { it.voice } ->
                        service.saveComposerDocument(target, draft.draftDocument(attachments))
                    attachments.isEmpty() -> service.saveComposerDraft(target, draft.text)
                    else -> {
                        val uploads = service.attachmentService
                        if (uploads == null) {
                            session.pendingWrite(null)
                            return false
                        }
                        uploads.saveAttachmentDraft(target, draft.text, attachments)
                    }
                }
                null
            } else {
                val content =
                    if (reset) plainDraftDocument("") else draft.draftDocument(attachments)
                val sent =
                    if (write is DraftSyncSession.Write.ReplaceIfUnchanged)
                        JsonPrimitive("replaceIfUnchanged")
                    else JsonPrimitive(reset)
                service.commitDraft(
                    target,
                    JsonObject(
                        content +
                            mapOf(
                                "sync" to checkNotNull(draft.sync),
                                "sent" to sent,
                            ),
                    ),
                )
            }

        currentCoroutineContext().ensureActive()
        if (!current()) return false
        val journal = state.value.journal ?: return false
        val latest = journal.drafts[target.key] ?: return false
        val updated = session.saved(latest, draft, write, receipt)
        // Send can free the editor while a PATCH is in flight. Its receipt still confirms
        // the saved content even when the editor no longer needs a journal update.
        val changed =
            if (updated == latest) null
            else journal.copy(drafts = journal.drafts + (target.key to updated))
        val marker =
            if (receipt != null && (receipt.refresh || !session.readable)) {
                refresh = true
                // A superseded signed write drops its base. Retire the old marker, but let
                // a list read started during the write describe the next draft immediately.
                if (!session.readable) SavedDraftMarker(hasContent = false, order = started)
                else null
            } else SavedDraftMarker(!reset && draft.hasContent)
        target.publishDraft(changed, marker)
        return true
    }

    /**
     * One serialized read/write worker per canonical target; newer edits never cancel an in-flight
     * PATCH.
     */
    fun synchronize(
        connection: ChatComposerOwner.Connection,
        target: ServerDraftTarget,
        refresh: Boolean = false,
    ): Job? {
        if (
            !connection.canUseRemote() ||
                target.threadId == null && state.value.context != ComposerContext.Ready
        )
            return null
        draftWork[target.key]?.let {
            it.syncRequested = true
            it.refresh = it.refresh || refresh
            return it.job
        }
        if (!refresh && state.value.synchronization[target.key] == ComposerSync.Unsupported)
            return null
        val work = DraftWork(connection, target)
        draftWork[target.key] = work
        work.job =
            connection.scope.launch {
                // A queued refresh gets the next turn before any write or retry. An in-flight
                // save still records its receipt as long as this worker owns the target.
                fun canContinue() = work.current() && !work.refresh
                try {
                    val session = session(target.key)
                    if ((refresh || !session.readable) && !work.read()) return@launch
                    while (canContinue()) {
                        val journal = state.value.journal ?: return@launch
                        val draft = journal.drafts[target.key] ?: break
                        val write =
                            when (
                                val step = session.next(draft, journal.pendingFor(target) != null)
                            ) {
                                null -> break
                                DraftSyncSession.Read -> {
                                    if (!work.read()) return@launch
                                    continue
                                }
                                is DraftSyncSession.Write -> step
                            }
                        // A signed reset has no files. These belong to the follow-up.
                        val files =
                            if (write == DraftSyncSession.Write.Reset) emptyList()
                            else draft.attachments
                        val attachments = files.mapNotNull { it.reference }
                        if (attachments.size != files.size || files.voiceOverLimit) {
                            syncStatus(target.key, ComposerSync.Idle)
                            return@launch
                        }
                        syncStatus(target.key, ComposerSync.Saving)
                        // Web flushes explicit clears immediately; ordinary edits use its 500ms
                        // debounce.
                        if (
                            write is DraftSyncSession.Write.Patch &&
                                (draft.text.isNotEmpty() || draft.hasContent) &&
                                withTimeoutOrNull(500) {
                                    state.first { it.journal?.drafts?.get(target.key) != draft }
                                } != null
                        )
                            continue
                        val latest = state.value.journal?.drafts?.get(target.key) ?: break
                        if (latest != draft) continue
                        val saved = store.load(identity)
                        currentCoroutineContext().ensureActive()
                        if (!canContinue()) return@launch
                        if (state.value.journal?.drafts?.get(target.key) != draft) continue
                        if (!saved.durable || saved.journal.drafts[target.key] != draft)
                            throw IOException("Draft is not durable")
                        var failures = 0
                        while (canContinue()) {
                            // A failed write may already have replaced the previous draft.
                            // Confirm it before retrying or moving on to a newer send's clear.
                            if (!session.readable && !work.read()) return@launch
                            if (state.value.journal?.drafts?.get(target.key) != draft) break
                            try {
                                if (!work.save(draft, attachments, write)) return@launch
                                break
                            } catch (error: ApiFailure) {
                                if (!work.current()) return@launch
                                // An unreadable success stops retries but still needs confirmation.
                                if (
                                    write is DraftSyncSession.Write.Replacement &&
                                        error.writeDidNotExecute()
                                )
                                    session.pendingWrite(null)
                                if (!error.isTransientApiFailure()) throw error
                                if (state.value.journal?.drafts?.get(target.key) != draft) continue
                                val wait =
                                    error.boundedApiRetryDelayMillis(failures++) ?: throw error
                                withTimeoutOrNull(wait) {
                                    state.first { it.journal?.drafts?.get(target.key) != draft }
                                }
                            }
                        }
                    }
                    if (canContinue()) syncStatus(target.key, ComposerSync.Saved)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (work.current()) {
                        report(connection, error)
                        syncStatus(
                            target.key,
                            if (error is ApiFailure.Network) ComposerSync.NetworkFailed
                            else ComposerSync.Failed,
                        )
                    }
                } finally {
                    work.finish()
                }
            }
        return work.job
    }
}
