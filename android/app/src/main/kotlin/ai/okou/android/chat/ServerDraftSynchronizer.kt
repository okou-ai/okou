package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.isTransientApiFailure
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Serializes canonical draft reads and writes by target for the shared workspace composer. */
internal class ServerDraftSynchronizer(
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
    private val state: StateFlow<ComposerState>,
    private val publish: (ComposerJournal?, Map<String, SavedDraftMarker>) -> Unit,
    private val syncStatus: (String, ComposerSync) -> Unit,
    private val restoreCompatibleDraft: (ComposerTarget) -> Unit,
    private val discardAttachment: (String) -> Unit,
    private val report: (ChatComposerOwner.Connection, Exception) -> Unit,
) {
    class Suggestion(val key: String, val option: String, val draft: ComposerDraft)

    private class DraftRead(val order: Long, val document: ComposerDraft)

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
            val resumed = if (key == "new:") state.value.journal?.followUp?.sync else null
            resumed ?: DraftSyncSession()
        }

    // A send can outlive the draft it submitted. Snapshot ownership with the editor state.
    fun submittedDraftKeys(journal: ComposerJournal): Set<String> = buildSet {
        for ((key, entry) in journal.entries) {
            val eventId = entry.pending?.eventId ?: continue
            if (sessions[key]?.isSubmitting(eventId) == true) add(key)
        }
    }

    private fun DraftWork.current() = connection.current() && draftWork[target.key] === this

    private fun ComposerJournal.pendingFor(target: ServerDraftTarget) =
        if (target.threadId == null) workspaceSend else entries[target.key]?.pending

    private fun ServerDraftTarget.savedMarkers(
        marker: SavedDraftMarker,
    ): Map<String, SavedDraftMarker> {
        val markers = state.value.savedDraftMarkers
        if (threadId == null) return markers
        return markers + (key to marker)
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
            // Replacing a draft with a forwarded message need not change the list flag.
            if (target.threadId != null && !read.document.messageParts().isNullOrEmpty()) {
                val marker =
                    SavedDraftMarker(hasContent = true, order = read.order, readOnly = true)
                publish(null, target.savedMarkers(marker))
            }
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
        // An empty server draft can supersede an older list without creating a journal entry.
        val hasDraft = read.document.getValue("draftUserMessage") != JsonNull
        publish(changed, target.savedMarkers(SavedDraftMarker(hasDraft, read.order)))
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
            refresh = false
            val read =
                ChatDependencyRetry().read(isCurrent = { current() }) {
                    val order = SavedDraftMarker.nextOrder()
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
        val pendingReset = if (reset) SavedDraftMarker(hasContent = false) else null
        val receipt =
            if (write is DraftSyncSession.Write.Patch) {
                // A replacement connection may read this PATCH before this worker gets a
                // response. Keep its identity in the shared session across cancellation.
                session.pendingPatch(write)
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
                            session.pendingPatch(null)
                            return false
                        }
                        uploads.saveAttachmentDraft(target, draft.text, attachments)
                    }
                }
                null
            } else {
                val content =
                    if (reset) plainDraftDocument("") else draft.draftDocument(attachments)
                service.commitDraft(
                    target,
                    JsonObject(
                        content +
                            mapOf(
                                "sync" to checkNotNull(draft.sync),
                                "sent" to JsonPrimitive(reset),
                            ),
                    ),
                )
            }

        currentCoroutineContext().ensureActive()
        if (!current()) return false
        val journal = state.value.journal ?: return false
        val latest = journal.drafts[target.key] ?: return false
        val snapshot = receipt?.let { Json.encodeToJsonElement(it.sync).jsonObject }
        val updated = session.saved(latest, draft, write, snapshot)
        // Send can free the editor while a PATCH is in flight. Its receipt still confirms
        // the saved content even when the editor no longer needs a journal update.
        val changed =
            if (updated == latest) null
            else journal.copy(drafts = journal.drafts + (target.key to updated))
        val markers =
            if (receipt?.refresh == true) {
                // The server can return a different epoch without applying this write.
                // Keep the optimistic reset behind any list read started during the request.
                refresh = true
                if (pendingReset != null) target.savedMarkers(pendingReset)
                else state.value.savedDraftMarkers
            } else target.savedMarkers(SavedDraftMarker(!reset && draft.hasContent))
        publish(changed, markers)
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
                            session.write(draft, journal.pendingFor(target) != null) ?: break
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
                            // A failed PATCH may already have replaced the previous draft.
                            // Confirm it before retrying or moving on to a newer send's clear.
                            if (!session.readable && !work.read()) return@launch
                            if (state.value.journal?.drafts?.get(target.key) != draft) break
                            try {
                                if (!work.save(draft, attachments, write)) return@launch
                                break
                            } catch (error: ApiFailure) {
                                if (!work.current()) return@launch
                                val transient = error.isTransientApiFailure()
                                if (
                                    write is DraftSyncSession.Write.Patch &&
                                        (!transient || error.canRetryUnexecutedWrite())
                                )
                                    session.pendingPatch(null)
                                if (!transient) throw error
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
