package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftBatchDraftsItemStatus
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val RecentBatchMissLimit = 64

class MailDraftModel
internal constructor(
    private val service: MailDraftService,
    private val featureSwitches: WorkspaceFeatureSwitches,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val overlayAuthorization: ConversationConnectorAuthorization? = null,
    private val providerMark: suspend (MailDraftProvider) -> ConnectorBrandIcon? = { null },
    changes: Flow<ChatChanges> = emptyFlow(),
    recoveredWrites: Map<String, PendingWrite> = emptyMap(),
) : ViewModel() {
    internal val authorization: ConnectorModel?
        get() = overlayAuthorization?.connector

    internal val overlayOccupiedByOtherOwner: Flow<Boolean> =
        overlayAuthorization
            ?.owner
            ?.map { it != null && it != ConversationAuthorizationOwner.MailDraft }
            ?.distinctUntilChanged() ?: flowOf(false)

    internal fun isOverlayOccupiedByOtherOwner(): Boolean =
        overlayAuthorization?.isAvailableFor(ConversationAuthorizationOwner.MailDraft) == false

    internal enum class Error {
        ReadFailed,
        RateLimited,
        SendTemporarilyRejected,
        ReviewChanged,
        WriteRejected,
        SendUnconfirmed,
        DeleteUnconfirmed,
    }

    internal enum class PendingWrite(val unconfirmedError: Error) {
        Send(Error.SendUnconfirmed),
        Delete(Error.DeleteUnconfirmed),
        OutlookDeleteAcknowledged(Error.DeleteUnconfirmed),
    }

    internal enum class Write {
        Send,
        Delete,
    }

    internal data class Entry(
        val draft: MailDraft? = null,
        val error: Error? = null,
        val unavailable: Boolean = false,
        val writing: Write? = null,
    ) {
        val busy: Boolean
            get() = writing != null

        val showWriteActions: Boolean
            get() =
                error != Error.SendUnconfirmed &&
                    error != Error.DeleteUnconfirmed &&
                    !unavailable &&
                    draft?.status == MailDraftStatus.DRAFT &&
                    draft.detailAvailable &&
                    !draft.needsReconnect

        val canDelete: Boolean
            get() = showWriteActions && !busy

        val canSend: Boolean
            get() =
                canDelete &&
                    draft != null &&
                    (draft.to.isNotEmpty() || draft.cc.isNotEmpty() || draft.bcc.isNotEmpty())
    }

    internal data class BatchEntry(
        val batch: MailDraftBatch? = null,
        val failed: Boolean = false,
        val unavailable: Boolean = false,
    )

    internal enum class BatchSendSwitchCheck {
        Enabled,
        Disabled,
        Failed,
    }

    internal data class BatchActionResult(
        val id: Long,
        val action: Write,
        val sent: Int = 0,
        val queued: Int = 0,
        val discarded: Int = 0,
        val deleted: Int = 0,
        val failed: Int = 0,
        val awaitingConfirmation: Int = 0,
        val notStarted: Int = 0,
        val skipped: Int = 0,
        val rateLimited: Boolean = false,
        val clearedIds: Set<String> = emptySet(),
    )

    internal data class BatchActionState(
        val active: Write? = null,
        val completed: Int = 0,
        val total: Int = 0,
        val result: BatchActionResult? = null,
    ) {
        val busy: Boolean
            get() = active != null
    }

    private class BatchRead(val job: Job) {
        var refreshPending = false
        val changedDraftIds = mutableSetOf<String>()
    }

    internal data class Switches(
        val batchEnabled: Boolean? = null,
        val bounceEnabled: Boolean = false,
        val failed: Boolean = false,
    )

    internal data class Reconnect(
        val draftId: String,
        val slug: String,
        val connectionId: String?,
        val presented: Boolean = true,
    )

    private val reconnecting = MutableStateFlow<Reconnect?>(null)
    internal val reconnect = reconnecting.asStateFlow()
    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val batchEntries = MutableStateFlow<Map<String, BatchEntry>>(emptyMap())
    internal val batches = batchEntries.asStateFlow()
    private val mutableBatchActions = MutableStateFlow<Map<String, BatchActionState>>(emptyMap())
    internal val batchActions = mutableBatchActions.asStateFlow()
    private val mutableSwitches = MutableStateFlow(Switches())
    internal val switches = mutableSwitches.asStateFlow()
    private val batchMisses = MutableStateFlow<Set<String>>(emptySet())
    internal val findMailLinks =
        combine(mutableSwitches, batchMisses, batchEntries) { switch, misses, entries ->
                MailLinkPresentation(
                    switch.batchEnabled,
                    misses + entries.filterValues { it.unavailable }.keys,
                )
            }
            .distinctUntilChanged()
    internal val inlineImageCacheScope by lazy { UUID.randomUUID().toString() }
    private val marks = MutableStateFlow<Map<MailDraftProvider, ConnectorBrandIcon?>>(emptyMap())
    internal val icons = marks.asStateFlow()
    private val loadingMarks = mutableSetOf<MailDraftProvider>()
    private val visible = VisibleConversationCards<String>()
    private val visibleBatches = VisibleConversationCards<String>()
    private val permits = Semaphore(4)
    private val partPermits = Semaphore(2)
    private val reads = mutableMapOf<String, Job>()
    private val pending = mutableSetOf<String>()
    private val batchReads = mutableMapOf<String, BatchRead>()
    private val unconfirmedWrites = recoveredWrites.toMutableMap()
    private var mountedSwitchObservers = 0
    private var resumedSwitchObservers = 0
    private var switchRead: Job? = null
    private var pendingSwitchRead = false
    private var nextBatchResultId = 0L

    init {
        if (overlayAuthorization != null) {
            viewModelScope.launch {
                overlayAuthorization.connector.uiState.collect { state ->
                    val pending = reconnecting.value ?: return@collect
                    if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.MailDraft)) {
                        return@collect
                    }
                    val action = state.action
                    val verified =
                        action?.result == ConnectorResult.Authorized &&
                            action.target.slug == pending.slug &&
                            (pending.connectionId == null ||
                                action.target.connectionId == pending.connectionId)
                    if (verified) {
                        clearReconnect(overlayAuthorization)
                        refresh(pending.draftId)
                    } else if (!pending.presented) {
                        closeReconnect(pending.draftId)
                    }
                }
            }
        }
        viewModelScope.launch {
            featureSwitches.snapshot
                .map { it["mailBatchSend"] to it["mailBounceStatus"] }
                .distinctUntilChanged()
                .collect { (batch, bounce) ->
                    if (batch == null && bounce == null) return@collect
                    val current = mutableSwitches.value
                    mutableSwitches.value =
                        Switches(
                            batchEnabled = batch ?: current.batchEnabled,
                            bounceEnabled =
                                when {
                                    bounce == false -> false
                                    resumedSwitchObservers > 0 && bounce != null -> bounce
                                    else -> current.bounceEnabled
                                },
                            failed = if (batch != null && bounce != null) false else current.failed,
                        )
                }
        }
        viewModelScope.launch {
            changes.collect { change ->
                if (change.resync) refreshSwitches()
                visibleBatches.keys.toList().forEach { id ->
                    val members = batchEntries.value[id]?.batch?.drafts.orEmpty()
                    if (
                        change.resync ||
                            members.any {
                                it.mailDraftId in change.mailDraftIds ||
                                    it.draftProvider?.connectorSlug?.let { slug ->
                                        slug in change.mailConnectorSlugs
                                    } == true
                            }
                    ) {
                        refreshBatch(id)
                    } else if (members.isEmpty()) {
                        // The first summary will tell us which changes belong to this batch.
                        batchReads[id]?.changedDraftIds?.addAll(change.mailDraftIds)
                    }
                }
                visible.keys.toList().forEach { id ->
                    val provider = mutable.value[id]?.draft?.provider?.connectorSlug
                    if (
                        change.resync ||
                            id in change.mailDraftIds ||
                            provider != null && provider in change.mailConnectorSlugs
                    )
                        refresh(id)
                }
            }
        }
    }

    internal fun openReconnect(draftId: String, reviewed: MailDraft) {
        val overlay = overlayAuthorization ?: return
        if (mutable.value[draftId]?.draft != reviewed) return
        val request =
            Reconnect(draftId, reviewed.provider.connectorSlug, reviewed.reconnectConnectionId)
        val current = reconnecting.value
        if (current != null) {
            if (current.copy(presented = true) == request) reconnecting.value = request
            return
        }
        if (!overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, request.slug)) return
        reconnecting.value = request
    }

    internal fun closeReconnect(draftId: String): Boolean {
        if (reconnecting.value?.draftId != draftId) return true
        val overlay = checkNotNull(overlayAuthorization)
        if (overlay.isOwnedBy(ConversationAuthorizationOwner.MailDraft) && !overlay.canDismiss) {
            return false
        }
        clearReconnect(overlay)
        return true
    }

    private fun clearReconnect(overlay: ConversationConnectorAuthorization) {
        reconnecting.value = null
        overlay.release(ConversationAuthorizationOwner.MailDraft)
    }

    internal fun hideReconnect(draftId: String? = null) {
        val current = reconnecting.value ?: return
        if (draftId != null && draftId != current.draftId) return
        if (!closeReconnect(current.draftId)) reconnecting.value = current.copy(presented = false)
    }

    internal fun recoverWrites(): Map<String, PendingWrite> = unconfirmedWrites.toMap()

    internal suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
        partPermits.withPermit {
            try {
                service.part(id, partId, maxBytes)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                report(error)
                throw error
            }
        }

    internal suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) =
        partPermits.withPermit {
            try {
                service.downloadPart(id, partId, file, maxBytes)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                report(error)
                throw error
            }
        }

    internal fun mountSwitches() {
        mountedSwitchObservers++
    }

    internal fun unmountSwitches() {
        // A pause keeps mounted content. A new visit must confirm bounce visibility again.
        if (--mountedSwitchObservers == 0) {
            mutableSwitches.value = mutableSwitches.value.copy(bounceEnabled = false)
        }
    }

    internal fun observeSwitches(reviewing: Boolean = false) {
        if (++resumedSwitchObservers == 1) {
            refreshSwitches()
        } else if (reviewing) {
            retrySwitches()
        }
    }

    internal fun stopObservingSwitches() {
        if (--resumedSwitchObservers <= 0) {
            resumedSwitchObservers = 0
            pendingSwitchRead = false
            switchRead?.cancel()
            switchRead = null
        }
    }

    internal fun retrySwitches() {
        if (mutableSwitches.value.failed) refreshSwitches()
    }

    internal fun isBatchUnavailable(id: String): Boolean =
        id in batchMisses.value || batchEntries.value[id]?.unavailable == true

    internal fun reviewLink(url: String): MailReviewLink? =
        mailReviewLink(url, mutableSwitches.value.batchEnabled != false)?.takeUnless {
            it is MailReviewLink.Batch && isBatchUnavailable(it.id)
        }

    private fun refreshSwitches() {
        if (resumedSwitchObservers <= 0) return
        if (switchRead?.isActive == true) {
            pendingSwitchRead = true
            return
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                mutableSwitches.value = mutableSwitches.value.copy(failed = false)
                try {
                    val enabled =
                        readWithBoundedRetry({ resumedSwitchObservers > 0 }) {
                            featureSwitches.read()
                        }
                    currentCoroutineContext().ensureActive()
                    mutableSwitches.value =
                        Switches(
                            batchEnabled = "mailBatchSend" in enabled,
                            bounceEnabled = "mailBounceStatus" in enabled,
                        )
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    mutableSwitches.value =
                        if (error.isWorkspaceSessionFailure()) Switches(failed = true)
                        else mutableSwitches.value.copy(failed = true)
                    report(error)
                } finally {
                    if (switchRead === currentCoroutineContext()[Job]) {
                        switchRead = null
                        if (pendingSwitchRead) {
                            pendingSwitchRead = false
                            refreshSwitches()
                        }
                    }
                }
            }
        switchRead = job
        job.start()
    }

    internal fun activateBatch(id: String, reviewing: Boolean = false) {
        if (visibleBatches.enter(id) || reviewing && id !in batchReads) refreshBatch(id)
    }

    internal fun resumeBatch(id: String) {
        if (id !in batchReads) refreshBatch(id)
    }

    internal fun deactivateBatch(id: String) {
        visibleBatches.leave(id)
        if (id in visibleBatches.keys) return
        batchReads.remove(id)?.job?.cancel()
        batchEntries.value = batchEntries.value - id
        if (mutableBatchActions.value[id]?.busy != true) {
            mutableBatchActions.value = mutableBatchActions.value - id
        }
    }

    internal fun clearBatchActionResult(batchId: String) {
        val current = mutableBatchActions.value[batchId] ?: return
        if (current.busy || current.result == null) return
        mutableBatchActions.value = mutableBatchActions.value - batchId
    }

    internal suspend fun confirmBatchSendEnabled(): BatchSendSwitchCheck =
        try {
            val enabled = featureSwitches.read()
            currentCoroutineContext().ensureActive()
            val batchEnabled = "mailBatchSend" in enabled
            val bounceEnabled = "mailBounceStatus" in enabled
            mutableSwitches.value =
                Switches(
                    batchEnabled = batchEnabled,
                    bounceEnabled =
                        when {
                            !bounceEnabled -> false
                            resumedSwitchObservers > 0 -> true
                            else -> mutableSwitches.value.bounceEnabled
                        },
                )
            if (batchEnabled) BatchSendSwitchCheck.Enabled else BatchSendSwitchCheck.Disabled
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (error.isWorkspaceSessionFailure()) {
                mutableSwitches.value = Switches(failed = true)
            }
            report(error)
            BatchSendSwitchCheck.Failed
        }

    private fun refreshBatch(id: String) {
        if (isBatchUnavailable(id)) return
        batchReads[id]?.let { read ->
            read.refreshPending = true
            return
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                val read = batchReads.getValue(id)
                val latest = batchEntries.value[id]
                try {
                    val batch =
                        readWithBoundedRetry({ id in visibleBatches.keys }) {
                            permits.withPermit { service.getBatch(id) }
                        }
                    currentCoroutineContext().ensureActive()
                    if (batchEntries.value[id] == latest) {
                        acceptBatch(id, batch)
                        if (
                            read.changedDraftIds.isNotEmpty() &&
                                batch.drafts.any { it.mailDraftId in read.changedDraftIds }
                        ) {
                            read.refreshPending = true
                        }
                    } else {
                        // A member changed while this batch read was in flight.
                        read.refreshPending = true
                    }
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    val unavailable = error is ApiFailure.Http && error.status in setOf(403, 404)
                    val cached = batchEntries.value[id]?.batch
                    val entry =
                        BatchEntry(
                            batch =
                                cached.takeUnless {
                                    unavailable || error.isWorkspaceSessionFailure()
                                },
                            failed = true,
                            unavailable = unavailable,
                        )
                    batchEntries.value = batchEntries.value + (id to entry)
                    if (unavailable) {
                        // Keep canonical misses after an inline review leaves composition.
                        val recent = (batchMisses.value - id) + id
                        batchMisses.value =
                            if (recent.size <= RecentBatchMissLimit) recent
                            else recent.drop(recent.size - RecentBatchMissLimit).toSet()
                    }
                    report(error)
                } finally {
                    if (batchReads[id] === read) {
                        batchReads.remove(id)
                        if (read.refreshPending) refreshBatch(id)
                    }
                }
            }
        batchReads[id] = BatchRead(job)
        job.start()
    }

    private fun acceptBatch(id: String, batch: MailDraftBatch) {
        var reconciled = false
        val drafts =
            batch.drafts.map { member ->
                val known = mutable.value[member.mailDraftId]?.draft
                val knownStatus = known?.status
                val status =
                    if (knownStatus?.isTerminal == true && member.status?.isTerminal == false)
                        MailDraftBatchDraftsItemStatus.valueOf(knownStatus.name)
                    else member.status
                val bounced =
                    if (
                        status == MailDraftBatchDraftsItemStatus.SENT &&
                            !known?.bounces.isNullOrEmpty()
                    )
                        true
                    else member.bounced
                if (status != member.status || bounced != member.bounced) {
                    reconciled = true
                    member.copy(status = status, bounced = bounced)
                } else {
                    member
                }
            }
        val accepted = if (reconciled) batch.copy(drafts = drafts) else batch
        batchEntries.value = batchEntries.value + (id to BatchEntry(accepted))
        if (id in batchMisses.value) batchMisses.value = batchMisses.value - id
        accepted.commonProvider?.let(::readProviderMark)
        for (member in accepted.drafts) {
            val status = member.draftStatus ?: continue
            val draft = mutable.value[member.mailDraftId]?.draft ?: continue
            if (draft.status != status || member.bounced == true && draft.bounces.isNullOrEmpty()) {
                refresh(member.mailDraftId)
            }
        }
    }

    internal fun activate(ids: List<String>, reviewing: Boolean = false) {
        for (id in ids) {
            if (visible.enter(id)) refresh(id) else if (reviewing) refreshOnReviewEntry(id)
        }
    }

    internal fun refreshOnReviewEntry(id: String) {
        val entry = mutable.value[id] ?: return
        if (
            !entry.busy &&
                id !in reads &&
                (entry.error == Error.ReadFailed ||
                    entry.error == Error.RateLimited ||
                    entry.error == Error.SendTemporarilyRejected ||
                    entry.draft?.status?.isInFlight == true)
        ) {
            refresh(id)
        }
    }

    internal fun resumeDrafts(ids: List<String>) {
        ids.forEach { if (it !in reads) refresh(it) }
    }

    internal fun deactivate(ids: List<String>) {
        for (id in ids) {
            visible.leave(id)
            if (id in visible.keys) continue
            pending.remove(id)
            cancelRead(id)
            if (mutable.value[id]?.busy != true) mutable.value = mutable.value - id
        }
    }

    internal fun refresh(id: String) {
        if (id !in visible.keys) return
        if (reads.containsKey(id) || mutable.value[id]?.busy == true) {
            pending.add(id)
            return
        }
        val job =
            viewModelScope.launch(start = CoroutineStart.LAZY) {
                try {
                    val draft =
                        readWithBoundedRetry({ id in visible.keys }) {
                            permits.withPermit { service.get(id) }
                        }
                    currentCoroutineContext().ensureActive()
                    acceptRead(id, draft)
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    readFailure(id, error)
                } finally {
                    if (reads[id] === currentCoroutineContext()[Job]) {
                        reads.remove(id)
                        if (pending.remove(id)) refresh(id)
                    }
                }
            }
        reads[id] = job
        job.start()
    }

    private fun cancelRead(id: String) {
        // A job cancelled before its body runs cannot release its own entry.
        reads.remove(id)?.cancel()
    }

    private fun acceptRead(id: String, draft: MailDraft) {
        val pendingWrite = unconfirmedWrites[id]
        val survivingOutlookDraft =
            pendingWrite == PendingWrite.OutlookDeleteAcknowledged &&
                draft.status == MailDraftStatus.DRAFT
        val queuedSend = pendingWrite == PendingWrite.Send && draft.status == MailDraftStatus.QUEUED
        if (draft.status.isTerminal || survivingOutlookDraft || queuedSend) {
            unconfirmedWrites.remove(id)
        }
        syncBatchMember(id, draft)
        val existing = mutable.value[id]
        val error =
            if (survivingOutlookDraft && !draft.needsReconnect) Error.WriteRejected
            else
                unconfirmedWrites[id]?.unconfirmedError
                    ?: existing?.error?.takeIf {
                        draft.status == MailDraftStatus.DRAFT &&
                            !draft.needsReconnect &&
                            existing.draft == draft &&
                            (it == Error.WriteRejected || it == Error.ReviewChanged)
                    }
        put(id, Entry(draft, error, writing = existing?.writing))
        readProviderMark(draft.provider)
    }

    private fun syncBatchMember(id: String, draft: MailDraft) {
        syncBatchMemberStatus(id, draft.status, hasBounce = !draft.bounces.isNullOrEmpty())
    }

    private fun syncBatchMemberStatus(
        id: String,
        status: MailDraftStatus,
        hasBounce: Boolean = false,
    ) {
        val target = MailDraftBatchDraftsItemStatus.valueOf(status.name)
        var missingBounce = false
        batchEntries.value =
            batchEntries.value.mapValues { (_, entry) ->
                val batch = entry.batch ?: return@mapValues entry
                var changed = false
                val drafts =
                    batch.drafts.map { item ->
                        val stored = item.status
                        if (item.mailDraftId != id || stored == null) return@map item
                        if (item.bounced == true && !hasBounce) missingBounce = true
                        val resolved =
                            if (!stored.isTerminal || target.isTerminal) target else stored
                        val bounced =
                            if (resolved == MailDraftBatchDraftsItemStatus.SENT && hasBounce) true
                            else item.bounced
                        if (resolved != stored || bounced != item.bounced) {
                            changed = true
                            item.copy(status = resolved, bounced = bounced)
                        } else {
                            item
                        }
                    }
                if (changed) entry.copy(batch = batch.copy(drafts = drafts)) else entry
            }
        // acceptBatch can refresh a loaded draft, but the first read may still be in flight
        // when the batch learns about a bounce. Recheck once if that read missed it.
        if (missingBounce && mutable.value[id]?.draft == null) pending.add(id)
    }

    private fun applyBatchMemberStatus(
        id: String,
        status: MailDraftStatus,
        error: Error? = null,
    ) {
        syncBatchMemberStatus(id, status)
        val existing = mutable.value[id] ?: return
        val draft = existing.draft
        val updatedDraft =
            draft?.copy(
                status = status,
                detailAvailable =
                    if (status == MailDraftStatus.DELETED) false else draft.detailAvailable,
            )
        put(id, existing.copy(draft = updatedDraft, error = error))
    }

    private fun readProviderMark(provider: MailDraftProvider) {
        if (marks.value.containsKey(provider) || !loadingMarks.add(provider)) return
        viewModelScope.launch {
            try {
                marks.value = marks.value + (provider to providerMark(provider))
            } catch (_: ApiFailure) {
                // Mail details remain available even if the decorative provider mark fails.
            } finally {
                loadingMarks.remove(provider)
            }
        }
    }

    private fun readFailure(id: String, error: ApiFailure) {
        val unavailable = error is ApiFailure.Http && error.status in setOf(403, 404)
        val current = mutable.value[id] ?: Entry()
        put(
            id,
            current.copy(
                draft =
                    current.draft.takeUnless { unavailable || error.isWorkspaceSessionFailure() },
                error =
                    unconfirmedWrites[id]?.unconfirmedError
                        ?: if (error.isMailRateLimited()) Error.RateLimited else Error.ReadFailed,
                unavailable = unavailable,
            ),
        )
        report(error)
    }

    internal fun send(id: String, reviewed: MailDraft) = mutate(id, reviewed, sending = true)

    internal fun delete(id: String, reviewed: MailDraft) = mutate(id, reviewed, sending = false)

    internal fun sendBatch(
        batchId: String,
        ids: List<String>,
        reviewed: Map<String, MailDraft> = emptyMap(),
    ) {
        if (ids.isEmpty() || mutableBatchActions.value[batchId]?.busy == true) return
        val members =
            batchEntries.value[batchId]?.batch?.drafts?.associateBy { it.mailDraftId }.orEmpty()
        val activeIds = mutableListOf<String>()
        val clearedIds = linkedSetOf<String>()
        var skipped = 0
        for (id in ids.distinct()) {
            val current = mutable.value[id]
            val effective = members[id].effectiveStatus(current?.draft)
            val expected = reviewed[id]
            val changed = expected != null && current?.draft != expected
            if (
                current != null && !changed && current.canSend && effective == MailDraftStatus.DRAFT
            ) {
                activeIds += id
            } else {
                if (
                    changed &&
                        current != null &&
                        current.canSend &&
                        effective == MailDraftStatus.DRAFT
                ) {
                    put(id, current.copy(error = Error.ReviewChanged))
                }
                skipped++
                clearedIds += id
            }
        }
        if (activeIds.isEmpty()) {
            if (skipped > 0) {
                publishBatchResult(
                    batchId,
                    BatchActionResult(
                        id = ++nextBatchResultId,
                        action = Write.Send,
                        skipped = skipped,
                        clearedIds = clearedIds,
                    ),
                )
            }
            return
        }
        for (id in activeIds) {
            val current = checkNotNull(mutable.value[id])
            put(id, current.copy(writing = Write.Send, error = null))
            cancelRead(id)
            unconfirmedWrites[id] = PendingWrite.Send
        }
        mutableBatchActions.value =
            mutableBatchActions.value +
                (batchId to
                    BatchActionState(active = Write.Send, completed = 0, total = activeIds.size))
        viewModelScope.launch {
            var sent = 0
            var queued = 0
            var deleted = 0
            var failed = 0
            var awaitingConfirmation = 0
            var notStarted = 0
            var rateLimited = false
            var authFailed = false
            val refreshIds = linkedSetOf<String>()
            val suppressPendingRefresh = linkedSetOf<String>()
            try {
                val response = service.sendBatch(activeIds)
                val byId = response.results.associateBy { it.mailDraftId.lowercase() }
                for (id in activeIds) {
                    val item = byId[id.lowercase()]
                    when (item?.outcome) {
                        MailDraftBatchSendOutcome.SENT -> {
                            unconfirmedWrites.remove(id)
                            val draft = item.mailDraft
                            if (draft != null) {
                                acceptRead(id, draft)
                                suppressPendingRefresh += id
                            } else {
                                applyBatchMemberStatus(id, MailDraftStatus.SENT)
                            }
                            sent++
                            clearedIds += id
                        }
                        MailDraftBatchSendOutcome.QUEUED -> {
                            unconfirmedWrites.remove(id)
                            applyBatchMemberStatus(id, MailDraftStatus.QUEUED)
                            suppressPendingRefresh += id
                            queued++
                            clearedIds += id
                        }
                        MailDraftBatchSendOutcome.SENDING -> {
                            val draft = item.mailDraft
                            if (
                                draft != null &&
                                    draft.needsReconnect &&
                                    draft.status == MailDraftStatus.DRAFT
                            ) {
                                unconfirmedWrites.remove(id)
                                acceptRead(id, draft)
                                suppressPendingRefresh += id
                                failed++
                            } else {
                                if (draft != null) {
                                    acceptRead(id, draft)
                                    suppressPendingRefresh += id
                                } else {
                                    applyBatchMemberStatus(
                                        id,
                                        MailDraftStatus.SENDING,
                                        Error.SendUnconfirmed,
                                    )
                                }
                                awaitingConfirmation++
                            }
                            clearedIds += id
                        }
                        MailDraftBatchSendOutcome.DELETED -> {
                            unconfirmedWrites.remove(id)
                            val draft = item.mailDraft
                            if (draft != null) {
                                acceptRead(id, draft)
                                suppressPendingRefresh += id
                            } else {
                                applyBatchMemberStatus(id, MailDraftStatus.DELETED)
                            }
                            deleted++
                            clearedIds += id
                        }
                        MailDraftBatchSendOutcome.RATE_LIMITED -> {
                            unconfirmedWrites.remove(id)
                            mutable.value[id]?.let { put(id, it.copy(error = Error.RateLimited)) }
                            suppressPendingRefresh += id
                            notStarted++
                            rateLimited = true
                        }
                        MailDraftBatchSendOutcome.NOT_STARTED -> {
                            unconfirmedWrites.remove(id)
                            suppressPendingRefresh += id
                            notStarted++
                            refreshIds += id
                        }
                        MailDraftBatchSendOutcome.FAILED -> {
                            unconfirmedWrites.remove(id)
                            mutable.value[id]?.let { put(id, it.copy(error = Error.WriteRejected)) }
                            suppressPendingRefresh += id
                            failed++
                            refreshIds += id
                        }
                        MailDraftBatchSendOutcome.SKIPPED -> {
                            unconfirmedWrites.remove(id)
                            suppressPendingRefresh += id
                            skipped++
                            clearedIds += id
                            refreshIds += id
                        }
                        null -> {
                            mutable.value[id]?.let {
                                put(id, it.copy(error = Error.SendUnconfirmed))
                            }
                            awaitingConfirmation++
                            clearedIds += id
                        }
                    }
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                when {
                    error.isMailRateLimited() -> {
                        for (id in activeIds) {
                            unconfirmedWrites.remove(id)
                            mutable.value[id]?.let { put(id, it.copy(error = Error.RateLimited)) }
                            suppressPendingRefresh += id
                        }
                        notStarted += activeIds.size
                        rateLimited = true
                    }
                    error.isDefinitivelyRejectedMailWrite() -> {
                        authFailed =
                            error.isWorkspaceSessionFailure() ||
                                (error is ApiFailure.Http && error.status == 403)
                        for (id in activeIds) {
                            unconfirmedWrites.remove(id)
                            mutable.value[id]?.let { put(id, it.copy(error = Error.WriteRejected)) }
                            suppressPendingRefresh += id
                        }
                        failed += activeIds.size
                        report(error)
                        if (!authFailed) refreshIds += activeIds
                    }
                    else -> {
                        for (id in activeIds) {
                            mutable.value[id]?.let {
                                put(id, it.copy(error = Error.SendUnconfirmed))
                            }
                            clearedIds += id
                        }
                        awaitingConfirmation += activeIds.size
                        report(error)
                    }
                }
            } finally {
                for (id in activeIds) {
                    finishWrite(
                        id,
                        allowPendingRefresh =
                            !rateLimited && !authFailed && id !in suppressPendingRefresh,
                    )
                }
                publishBatchResult(
                    batchId,
                    BatchActionResult(
                        id = ++nextBatchResultId,
                        action = Write.Send,
                        sent = sent,
                        queued = queued,
                        deleted = deleted,
                        failed = failed,
                        awaitingConfirmation = awaitingConfirmation,
                        notStarted = notStarted,
                        skipped = skipped,
                        rateLimited = rateLimited,
                        clearedIds = clearedIds,
                    ),
                )
                if (!rateLimited && !authFailed && currentCoroutineContext().isActive) {
                    for (id in refreshIds) {
                        if (id in visible.keys) refresh(id)
                    }
                    if (
                        queued == 0 && awaitingConfirmation == 0 && batchId in visibleBatches.keys
                    ) {
                        refreshBatch(batchId)
                    }
                }
            }
        }
    }

    internal fun discardBatch(
        batchId: String,
        ids: List<String>,
        reviewed: Map<String, MailDraft> = emptyMap(),
    ) {
        if (ids.isEmpty() || mutableBatchActions.value[batchId]?.busy == true) return
        val members =
            batchEntries.value[batchId]?.batch?.drafts?.associateBy { it.mailDraftId }.orEmpty()
        val activeIds = mutableListOf<String>()
        val clearedIds = linkedSetOf<String>()
        var skipped = 0
        for (id in ids.distinct()) {
            val current = mutable.value[id]
            val effective = members[id].effectiveStatus(current?.draft)
            val expected = reviewed[id]
            val changed = expected != null && current?.draft != expected
            if (
                current != null &&
                    !changed &&
                    current.canDelete &&
                    effective == MailDraftStatus.DRAFT
            ) {
                activeIds += id
            } else {
                if (
                    changed &&
                        current != null &&
                        current.canDelete &&
                        effective == MailDraftStatus.DRAFT
                ) {
                    put(id, current.copy(error = Error.ReviewChanged))
                }
                skipped++
                clearedIds += id
            }
        }
        if (activeIds.isEmpty()) {
            if (skipped > 0) {
                publishBatchResult(
                    batchId,
                    BatchActionResult(
                        id = ++nextBatchResultId,
                        action = Write.Delete,
                        skipped = skipped,
                        clearedIds = clearedIds,
                    ),
                )
            }
            return
        }
        for (id in activeIds) {
            val current = checkNotNull(mutable.value[id])
            put(id, current.copy(writing = Write.Delete, error = null))
            cancelRead(id)
        }
        mutableBatchActions.value =
            mutableBatchActions.value +
                (batchId to
                    BatchActionState(
                        active = Write.Delete,
                        completed = 0,
                        total = activeIds.size,
                    ))
        viewModelScope.launch {
            var discarded = 0
            var failed = 0
            var awaitingConfirmation = 0
            var notStarted = 0
            var rateLimited = false
            var authStopped = false
            val refreshIds = linkedSetOf<String>()
            var index = 0
            try {
                while (index < activeIds.size) {
                    val id = activeIds[index]
                    val current = mutable.value[id]
                    val member =
                        batchEntries.value[batchId]?.batch?.drafts?.firstOrNull {
                            it.mailDraftId == id
                        }
                    val draft = current?.draft
                    val effective = member.effectiveStatus(draft)
                    if (
                        current == null ||
                            draft == null ||
                            !current.showWriteActions ||
                            effective != MailDraftStatus.DRAFT
                    ) {
                        skipped++
                        clearedIds += id
                        finishWrite(id)
                        index++
                        updateBatchProgress(batchId, index, activeIds.size)
                        continue
                    }
                    unconfirmedWrites[id] = PendingWrite.Delete
                    var stopLoop = false
                    var allowPendingRefresh = true
                    try {
                        service.delete(id)
                        if (draft.provider == MailDraftProvider.OUTLOOK) {
                            unconfirmedWrites[id] = PendingWrite.OutlookDeleteAcknowledged
                            try {
                                val verified = permits.withPermit { service.get(id) }
                                currentCoroutineContext().ensureActive()
                                acceptRead(id, verified)
                                allowPendingRefresh = false
                                when {
                                    verified.status == MailDraftStatus.DELETED -> {
                                        discarded++
                                        clearedIds += id
                                    }
                                    verified.status != MailDraftStatus.DRAFT -> {
                                        skipped++
                                        clearedIds += id
                                    }
                                    verified.needsReconnect -> {
                                        failed++
                                        clearedIds += id
                                    }
                                    else -> {
                                        failed++
                                    }
                                }
                            } catch (error: ApiFailure) {
                                currentCoroutineContext().ensureActive()
                                readFailure(id, error)
                                awaitingConfirmation++
                                clearedIds += id
                                when {
                                    error.isMailRateLimited() -> {
                                        rateLimited = true
                                        allowPendingRefresh = false
                                        stopLoop = true
                                    }
                                    error.isWorkspaceSessionFailure() ||
                                        (error is ApiFailure.Http &&
                                            error.status in setOf(401, 403)) -> {
                                        authStopped = true
                                        allowPendingRefresh = false
                                        stopLoop = true
                                    }
                                }
                            }
                        } else {
                            acceptRead(
                                id,
                                draft.copy(
                                    status = MailDraftStatus.DELETED,
                                    detailAvailable = false,
                                ),
                            )
                            allowPendingRefresh = false
                            discarded++
                            clearedIds += id
                        }
                    } catch (error: ApiFailure) {
                        currentCoroutineContext().ensureActive()
                        when {
                            error.isMailRateLimited() -> {
                                unconfirmedWrites.remove(id)
                                mutable.value[id]?.let {
                                    put(id, it.copy(error = Error.RateLimited))
                                }
                                allowPendingRefresh = false
                                notStarted++
                                rateLimited = true
                                stopLoop = true
                            }
                            error.isWorkspaceSessionFailure() ||
                                (error is ApiFailure.Http && error.status in setOf(401, 403)) -> {
                                unconfirmedWrites.remove(id)
                                mutable.value[id]?.let {
                                    put(id, it.copy(error = Error.WriteRejected))
                                }
                                allowPendingRefresh = false
                                failed++
                                authStopped = true
                                report(error)
                                stopLoop = true
                            }
                            error.isDefinitivelyRejectedMailWrite() -> {
                                unconfirmedWrites.remove(id)
                                mutable.value[id]?.let {
                                    put(id, it.copy(error = Error.WriteRejected))
                                }
                                allowPendingRefresh = false
                                failed++
                                refreshIds += id
                            }
                            else -> {
                                mutable.value[id]?.let {
                                    put(id, it.copy(error = Error.DeleteUnconfirmed))
                                }
                                awaitingConfirmation++
                                clearedIds += id
                                report(error)
                            }
                        }
                    } finally {
                        finishWrite(id, allowPendingRefresh = allowPendingRefresh)
                    }
                    index++
                    if (stopLoop) {
                        notStarted += activeIds.size - index
                        break
                    }
                    updateBatchProgress(batchId, index, activeIds.size)
                }
            } finally {
                for (remaining in index until activeIds.size) {
                    finishWrite(
                        activeIds[remaining],
                        allowPendingRefresh = !rateLimited && !authStopped,
                    )
                }
                publishBatchResult(
                    batchId,
                    BatchActionResult(
                        id = ++nextBatchResultId,
                        action = Write.Delete,
                        discarded = discarded,
                        failed = failed,
                        awaitingConfirmation = awaitingConfirmation,
                        notStarted = notStarted,
                        skipped = skipped,
                        rateLimited = rateLimited,
                        clearedIds = clearedIds,
                    ),
                )
                if (!rateLimited && !authStopped && currentCoroutineContext().isActive) {
                    for (id in refreshIds) {
                        if (id in visible.keys) refresh(id)
                    }
                    if (batchId in visibleBatches.keys) refreshBatch(batchId)
                }
            }
        }
    }

    private fun updateBatchProgress(batchId: String, completed: Int, total: Int) {
        val current = mutableBatchActions.value[batchId] ?: return
        if (!current.busy) return
        mutableBatchActions.value =
            mutableBatchActions.value +
                (batchId to current.copy(completed = completed, total = total))
    }

    private fun publishBatchResult(batchId: String, result: BatchActionResult) {
        if (batchId in visibleBatches.keys) {
            mutableBatchActions.value =
                mutableBatchActions.value + (batchId to BatchActionState(result = result))
        } else {
            mutableBatchActions.value = mutableBatchActions.value - batchId
        }
    }

    private fun finishWrite(id: String, allowPendingRefresh: Boolean = true) {
        val updated = mutable.value[id]
        val unconfirmed = unconfirmedWrites[id]
        if (id !in visible.keys) mutable.value = mutable.value - id
        else if (updated != null)
            put(
                id,
                updated.copy(
                    writing = null,
                    error = unconfirmed?.unconfirmedError ?: updated.error,
                ),
            )
        if (pending.remove(id) && allowPendingRefresh) refresh(id)
    }

    private fun mutate(id: String, reviewed: MailDraft, sending: Boolean) {
        val current = mutable.value[id] ?: return
        val allowed = if (sending) current.canSend else current.canDelete
        if (current.draft != reviewed || !allowed) return
        val writing = if (sending) Write.Send else Write.Delete
        put(id, current.copy(writing = writing, error = null))
        cancelRead(id)
        viewModelScope.launch {
            try {
                val fresh =
                    try {
                        permits.withPermit { service.get(id) }
                    } catch (error: ApiFailure) {
                        currentCoroutineContext().ensureActive()
                        readFailure(id, error)
                        return@launch
                    }
                if (fresh != reviewed) {
                    acceptRead(id, fresh)
                    if (
                        fresh.status == MailDraftStatus.DRAFT &&
                            fresh.detailAvailable &&
                            !fresh.needsReconnect
                    )
                        put(id, Entry(fresh, Error.ReviewChanged, writing = writing))
                    return@launch
                }
                if (sending) {
                    unconfirmedWrites[id] = PendingWrite.Send
                    val result = service.send(id)
                    if (result.needsReconnect && result.status == MailDraftStatus.DRAFT) {
                        unconfirmedWrites.remove(id)
                    }
                    acceptRead(id, result)
                } else {
                    unconfirmedWrites[id] = PendingWrite.Delete
                    service.delete(id)
                    if (fresh.provider == MailDraftProvider.OUTLOOK) {
                        unconfirmedWrites[id] = PendingWrite.OutlookDeleteAcknowledged
                        // The endpoint can acknowledge a delete when Outlook requires reconnecting.
                        try {
                            val result = permits.withPermit { service.get(id) }
                            currentCoroutineContext().ensureActive()
                            acceptRead(id, result)
                        } catch (error: ApiFailure) {
                            currentCoroutineContext().ensureActive()
                            readFailure(id, error)
                        }
                    } else {
                        acceptRead(
                            id,
                            fresh.copy(status = MailDraftStatus.DELETED, detailAvailable = false),
                        )
                    }
                }
            } catch (error: ApiFailure) {
                val latest = mutable.value[id] ?: current
                val temporaryFailure =
                    when {
                        error.isMailRateLimited() -> Error.RateLimited
                        sending && error.isMailSendTemporarilyRejected() ->
                            Error.SendTemporarilyRejected
                        else -> null
                    }
                if (temporaryFailure != null || error.isDefinitivelyRejectedMailWrite()) {
                    unconfirmedWrites.remove(id)
                }
                val message =
                    unconfirmedWrites[id]?.unconfirmedError
                        ?: temporaryFailure
                        ?: Error.WriteRejected
                put(id, latest.copy(error = message))
                report(error)
                // A confirmed temporary provider failure doesn't need its own readback.
                if (temporaryFailure == null && !error.isWorkspaceSessionFailure()) pending.add(id)
            } finally {
                finishWrite(id)
            }
        }
    }

    private fun put(id: String, entry: Entry) {
        mutable.value = mutable.value + (id to entry)
    }

    private fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}

private fun ApiFailure.isMailRateLimited(): Boolean =
    this is ApiFailure.Http &&
        (status == 429 || (code == "MAIL_RATE_LIMITED" && (status == 400 || status == 409)))

private fun ApiFailure.isMailSendTemporarilyRejected(): Boolean =
    this is ApiFailure.Http && status == 400 && code == "MAIL_SEND_TEMPORARILY_REJECTED"

private fun ApiFailure.isDefinitivelyRejectedMailWrite(): Boolean =
    definitivelyRejectedWrite() || this is ApiFailure.Http && status == 409
