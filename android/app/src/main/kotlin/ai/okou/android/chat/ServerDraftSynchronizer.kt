package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.boundedApiRetryDelayMillis
import ai.okou.android.auth.WorkspaceIdentity
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

/** Serializes canonical draft reads and writes by target for the shared workspace composer. */
internal class ServerDraftSynchronizer(
    private val store: ComposerJournalStore,
    private val identity: WorkspaceIdentity,
    private val state: StateFlow<ComposerState>,
    private val replace: (ComposerJournal) -> Unit,
    private val syncStatus: (String, ComposerSync) -> Unit,
    private val restoreCompatibleDraft: (ComposerTarget) -> Unit,
    private val discardAttachment: (String) -> Unit,
    private val report: (ChatComposerOwner.Connection, Exception) -> Unit,
) {
    private class DraftWork(
        val connection: ChatComposerOwner.Connection,
        val target: ServerDraftTarget,
    ) {
        var job: Job? = null
        var refresh = false
    }

    private val draftWork = mutableMapOf<String, DraftWork>()
    private val readableDrafts = mutableSetOf<String>()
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

    fun isWorking(key: String): Boolean = key in draftWork

    fun markReadable(key: String) {
        readableDrafts += key
    }

    fun retire(connection: ChatComposerOwner.Connection): List<ServerDraftTarget> =
        draftWork.values
            .filter { it.connection === connection }
            .map { work ->
                draftWork.remove(work.target.key)
                work.job?.cancel()
                work.target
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
            it.refresh = it.refresh || refresh
            return it.job
        }
        if (!refresh && state.value.synchronization[target.key] == ComposerSync.Unsupported)
            return null
        val work = DraftWork(connection, target)
        draftWork[target.key] = work
        work.job =
            connection.scope.launch {
                fun current() = connection.current() && draftWork[target.key] === work
                try {
                    var journal = state.value.journal ?: return@launch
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
                        val threadId = target.threadId
                        if (threadId != null && indexVersion != null)
                            list.confirmDraftPresence(threadId, remote.hasContent, indexVersion)
                        readableDrafts += target.key
                        journal = state.value.journal ?: return@launch
                        val local = journal.drafts[target.key] ?: EditableComposerDraft()
                        val sync = document["sync"] as? JsonObject
                        if (
                            local.dirty &&
                                (local.sync == null || sync == null) &&
                                local.sync != sync
                        ) {
                            replace(
                                journal.copy(
                                    drafts =
                                        journal.drafts + (target.key to local.copy(sync = sync)),
                                ),
                            )
                        }
                        if (
                            !local.dirty &&
                                local.revision == before.revision &&
                                (!local.sameContentAs(remote) || local.sync != sync)
                        ) {
                            val attachments = remote.restoreAttachments(local.attachments)
                            replace(
                                journal.copy(
                                    drafts =
                                        journal.drafts +
                                            (target.key to
                                                local.copy(
                                                    sync = sync,
                                                    text = remote.text,
                                                    mentions = remote.mentions,
                                                    attachments = attachments,
                                                    structuredParts = remote.structuredParts,
                                                    feedbackBlocks = remote.feedbackBlocks,
                                                    textGaps = remote.textGaps,
                                                )),
                                ),
                            )
                            (local.attachments - attachments.toSet()).forEach {
                                discardAttachment(it.key)
                            }
                        }
                        val opened = openedTarget
                        if (
                            opened != null &&
                                !local.dirty &&
                                local.revision == before.revision &&
                                remote.text.isEmpty() &&
                                !remote.hasContent &&
                                state.value.draftKey(opened) == target.key &&
                                state.value.entry(opened).pending == null &&
                                target.key !in state.value.readingAttachmentKeys.values
                        )
                            restoreCompatibleDraft(opened)
                    }
                    while (current()) {
                        val composer = state.value
                        val draft = composer.journal?.drafts?.get(target.key) ?: break
                        if (!draft.dirty) break
                        if (
                            draft.sync != null &&
                                !draft.resetAfterSend &&
                                composer.journal?.entries?.get(target.key)?.pending != null
                        )
                            break
                        // Keep the shared source draft while an empty next editor awaits
                        // acceptance.
                        if (
                            target.threadId == null &&
                                composer.firstInputPending &&
                                !draft.hasContent &&
                                !draft.resetAfterSend
                        )
                            break
                        val attachments = draft.attachments.mapNotNull { it.reference }
                        if (
                            attachments.size != draft.attachments.size ||
                                draft.attachments.voiceOverLimit
                        ) {
                            syncStatus(target.key, ComposerSync.Idle)
                            return@launch
                        }
                        syncStatus(target.key, ComposerSync.Saving)
                        // Web flushes explicit clears immediately; ordinary edits use its 500ms
                        // debounce.
                        if (
                            draft.sync == null &&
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
                        if (!current()) return@launch
                        if (state.value.journal?.drafts?.get(target.key) != draft) continue
                        if (!saved.durable || saved.journal.drafts[target.key] != draft)
                            throw IOException("Draft is not durable")
                        var failures = 0
                        while (current() && state.value.journal?.drafts?.get(target.key) == draft) {
                            try {
                                if (draft.sync != null) {
                                    val content =
                                        if (draft.resetAfterSend) plainDraftDocument("")
                                        else draft.draftDocument(attachments)
                                    val receipt =
                                        connection.service.commitDraft(
                                            target,
                                            JsonObject(
                                                content +
                                                    mapOf(
                                                        "sync" to draft.sync,
                                                        "sent" to
                                                            JsonPrimitive(draft.resetAfterSend),
                                                    ),
                                            ),
                                        )
                                    currentCoroutineContext().ensureActive()
                                    if (!current()) return@launch
                                    val now = state.value.journal ?: return@launch
                                    val next = now.drafts[target.key] ?: return@launch
                                    val updated =
                                        next.copy(
                                            sync =
                                                Json.encodeToJsonElement(receipt.sync).jsonObject,
                                            resetAfterSend =
                                                next.resetAfterSend && !draft.resetAfterSend,
                                            dirty =
                                                next.revision != draft.revision ||
                                                    (draft.resetAfterSend && next.hasContent) ||
                                                    (next.resetAfterSend && !draft.resetAfterSend),
                                        )
                                    replace(now.copy(drafts = now.drafts + (target.key to updated)))
                                    if (receipt.refresh) work.refresh = true
                                    target.threadId?.let {
                                        connection.chatList?.confirmDraftPresence(
                                            it,
                                            updated.hasContent,
                                        )
                                    }
                                    break
                                } else if (
                                    draft.structuredParts != null ||
                                        draft.mentions.isNotEmpty() ||
                                        draft.hasFeedback ||
                                        attachments.any { it.voice }
                                )
                                    connection.service.saveComposerDocument(
                                        target,
                                        draft.draftDocument(attachments),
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
                                    state.value.journal?.drafts?.get(target.key) != draft &&
                                        error.boundedApiRetryDelayMillis(0) != null
                                )
                                    break
                                val wait =
                                    error.boundedApiRetryDelayMillis(failures++) ?: throw error
                                withTimeoutOrNull(wait) {
                                    state.first { it.journal?.drafts?.get(target.key) != draft }
                                }
                            }
                        }
                        currentCoroutineContext().ensureActive()
                        if (!current()) return@launch
                        if (state.value.journal?.drafts?.get(target.key) != draft) continue
                        target.threadId?.let {
                            connection.chatList?.confirmDraftPresence(
                                it,
                                draft.hasContent,
                            )
                        }
                        journal = state.value.journal ?: return@launch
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
}
