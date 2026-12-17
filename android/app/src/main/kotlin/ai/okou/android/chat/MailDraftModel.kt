package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftBatchDraftsItem
import ai.okou.android.api.generated.MailDraftBatchDraftsItemStatus
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val RecentBatchMissLimit = 64

internal enum class MailBatchFilter {
    All,
    Drafts,
    Sent,
}

internal data class MailBatchConfirmation(
    val action: MailDraftModel.Write,
    val drafts: List<Pair<String, MailDraft>>,
)

internal val MailDraftBatchDraftsItem.isAvailable: Boolean
    get() = provider != null && status != null

internal fun MailDraft.hasRecipients(): Boolean =
    to.isNotEmpty() || cc.isNotEmpty() || bcc.isNotEmpty()

class MailDraftModel
internal constructor(
    private val service: MailDraftService,
    private val featureSwitches: WorkspaceFeatureSwitches,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    internal val overlayAuthorization: ConversationConnectorAuthorization? = null,
    private val providerMark: suspend (MailDraftProvider) -> ConnectorBrandIcon? = { null },
) {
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

    internal data class BatchReviewState(
        val selectedDraftId: String? = null,
        val filter: MailBatchFilter = MailBatchFilter.All,
        val requestedPage: Int = 0,
        val selectedIds: Set<String> = emptySet(),
        val openedBatch: Boolean = false,
        val confirmation: MailBatchConfirmation? = null,
        val checkingBatchSwitch: Boolean = false,
        val switchCheckFailed: Boolean = false,
        val dismissBatchSendDisabled: Boolean = false,
    )

    internal data class DraftReviewState(
        val deleteConfirmation: MailDraft? = null,
        val attachmentPreview: MailDraftAttachment? = null,
    )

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
    private val mutableChecking = MutableStateFlow<Set<String>>(emptySet())
    internal val checking = mutableChecking.asStateFlow()
    private val batchEntries = MutableStateFlow<Map<String, BatchEntry>>(emptyMap())
    internal val batches = batchEntries.asStateFlow()
    private val mutableBatchActions = MutableStateFlow<Map<String, BatchActionState>>(emptyMap())
    internal val batchActions = mutableBatchActions.asStateFlow()
    private val mutableBatchReviews = MutableStateFlow<Map<String, BatchReviewState>>(emptyMap())
    internal val batchReviews = mutableBatchReviews.asStateFlow()
    private val mutableDraftReviews = MutableStateFlow<Map<String, DraftReviewState>>(emptyMap())
    internal val draftReviews = mutableDraftReviews.asStateFlow()
    private val mutableSwitches = MutableStateFlow(Switches())
    internal val switches = mutableSwitches.asStateFlow()
    private val batchMisses = MutableStateFlow<Set<String>>(emptySet())
    internal val inlineImageCacheScope by lazy { UUID.randomUUID().toString() }
    private val marks = MutableStateFlow<Map<MailDraftProvider, ConnectorBrandIcon?>>(emptyMap())
    internal val icons = marks.asStateFlow()
    private val loadingMarks = mutableSetOf<MailDraftProvider>()
    private val drafts = ConversationCardTracker<String>(scope)
    private val resumedDrafts = VisibleConversationCards<String>()
    private val pausedDrafts = mutableSetOf<String>()
    private val visibleBatches = VisibleConversationCards<String>()
    private val resumedBatches = VisibleConversationCards<String>()
    private val pausedBatches = mutableSetOf<String>()
    private val permits = Semaphore(4)
    private val partPermits = Semaphore(2)
    private val batchReads = mutableMapOf<String, BatchRead>()
    private val reviewingBatches = mutableSetOf<String>()
    private val batchReviewGenerations = mutableMapOf<String, Long>()
    private val unconfirmedWrites = mutableMapOf<String, PendingWrite>()
    private var mountedSwitchObservers = 0
    private var resumedSwitchObservers = 0
    private var switchRead: Job? = null
    private var pendingSwitchRead = false
    private var nextBatchResultId = 0L

    init {
        if (overlayAuthorization != null) {
            scope.launch {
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
        scope.launch {
            featureSwitches.snapshot
                .map { it["mailBatchSend"] to it["mailBounceStatus"] }
                .distinctUntilChanged()
                .collect { (batch, bounce) ->
                    if (batch == null && bounce == null) return@collect
                    mutableSwitches.update { current ->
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
        }
    }

    internal fun onChatChanges(changes: ChatChanges) {
        if (
            !changes.resync &&
                changes.mailDraftIds.isEmpty() &&
                changes.mailConnectorSlugs.isEmpty()
        )
            return
        if (changes.resync) refreshSwitches()
        visibleBatches.keys.toList().forEach { id ->
            val members = batchEntries.value[id]?.batch?.drafts.orEmpty()
            if (
                changes.resync ||
                    members.any {
                        it.mailDraftId in changes.mailDraftIds ||
                            it.draftProvider?.connectorSlug?.let { slug ->
                                slug in changes.mailConnectorSlugs
                            } == true
                    }
            ) {
                refreshBatch(id)
            } else if (members.isEmpty()) {
                // The first summary will tell us which changes belong to this batch.
                batchReads[id]?.changedDraftIds?.addAll(changes.mailDraftIds)
            }
        }
        drafts.visibleKeys.toList().forEach { id ->
            val provider = mutable.value[id]?.draft?.provider?.connectorSlug
            if (
                changes.resync ||
                    id in changes.mailDraftIds ||
                    provider != null && provider in changes.mailConnectorSlugs
            )
                refresh(id)
        }
    }

    internal fun openReconnect(draftId: String, reviewed: MailDraft) {
        val overlay = overlayAuthorization ?: return
        if (mutable.value[draftId]?.draft != reviewed) return
        val request =
            Reconnect(draftId, reviewed.provider.connectorSlug, reviewed.reconnectConnectionId)
        val current = reconnecting.value
        if (current != null) {
            if (
                current.copy(presented = true) == request &&
                    overlay.overlays.show(ConversationAuthorizationOwner.MailDraft)
            )
                reconnecting.update { request }
            return
        }
        if (!overlay.tryAcquire(ConversationAuthorizationOwner.MailDraft, request.slug)) return
        reconnecting.update { request }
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
        reconnecting.update { null }
        overlay.release(ConversationAuthorizationOwner.MailDraft)
    }

    internal fun hideReconnect(draftId: String? = null) {
        val current = reconnecting.value ?: return
        if (draftId != null && draftId != current.draftId) return
        if (!closeReconnect(current.draftId)) {
            overlayAuthorization?.overlays?.close(ConversationAuthorizationOwner.MailDraft)
            reconnecting.update {
                it?.takeIf { item -> item.draftId == current.draftId }?.copy(presented = false)
                    ?: it
            }
        }
    }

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
            mutableSwitches.update { it.copy(bounceEnabled = false) }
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
        mailReviewLink(url)?.takeUnless {
            it is MailReviewLink.Batch &&
                (mutableSwitches.value.batchEnabled == false || isBatchUnavailable(it.id))
        }

    private fun refreshSwitches() {
        if (resumedSwitchObservers <= 0) return
        if (switchRead?.isActive == true) {
            pendingSwitchRead = true
            return
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                mutableSwitches.update { it.copy(failed = false) }
                try {
                    val enabled =
                        readWithBoundedRetry({ resumedSwitchObservers > 0 }) {
                            featureSwitches.read()
                        }
                    currentCoroutineContext().ensureActive()
                    mutableSwitches.update {
                        Switches(
                            batchEnabled = "mailBatchSend" in enabled,
                            bounceEnabled = "mailBounceStatus" in enabled,
                        )
                    }
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    mutableSwitches.update {
                        if (error.isWorkspaceSessionFailure()) Switches(failed = true)
                        else it.copy(failed = true)
                    }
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
        if (reviewing) {
            reviewingBatches += id
            if (batchEntries.value[id]?.batch != null) {
                updateBatchReview(id) { if (it.openedBatch) it else it.copy(openedBatch = true) }
            }
        }
        if (visibleBatches.enter(id) || reviewing && id !in batchReads) refreshBatch(id)
    }

    internal fun observeBatchResumed(id: String, refresh: Boolean) {
        resumedBatches.enter(id)
        val wasPaused = pausedBatches.remove(id)
        if ((refresh || wasPaused) && id !in batchReads) refreshBatch(id)
    }

    internal fun pauseBatch(id: String) {
        resumedBatches.leave(id)
        if (id in resumedBatches.keys) return
        if (id in visibleBatches.keys) pausedBatches += id
        batchReads.remove(id)?.job?.cancel()
    }

    internal fun deactivateBatch(id: String) {
        visibleBatches.leave(id)
        if (id in visibleBatches.keys) return
        pausedBatches.remove(id)
        batchReads.remove(id)?.job?.cancel()
        if (
            mutableBatchReviews.value[id]?.checkingBatchSwitch != true &&
                mutableBatchActions.value[id]?.busy != true
        ) {
            batchEntries.update { it - id }
        }
        mutableBatchActions.update { actions ->
            if (actions[id]?.busy != true && id !in reviewingBatches) actions - id else actions
        }
    }

    internal fun selectBatchDraft(batchId: String, draftId: String?) {
        val previous = mutableBatchReviews.value[batchId]?.selectedDraftId
        if (previous != null && previous != draftId) closeDraftReview(previous)
        updateBatchReview(batchId) { it.copy(selectedDraftId = draftId) }
    }

    internal fun setBatchFilter(batchId: String, filter: MailBatchFilter) {
        updateBatchReview(batchId) {
            if (it.filter == filter) it
            else it.copy(filter = filter, requestedPage = 0, switchCheckFailed = false)
        }
    }

    internal fun setBatchPage(batchId: String, page: Int) {
        val bounded = page.coerceAtLeast(0)
        updateBatchReview(batchId) {
            if (it.requestedPage == bounded) it else it.copy(requestedPage = bounded)
        }
    }

    internal fun toggleBatchSelection(batchId: String, draftId: String, checked: Boolean) {
        clearBatchActionResult(batchId)
        updateBatchReview(batchId) {
            val next = if (checked) it.selectedIds + draftId else it.selectedIds - draftId
            it.copy(selectedIds = next, switchCheckFailed = false)
        }
    }

    internal fun toggleBatchSelectAll(
        batchId: String,
        targetIds: Collection<String>,
        selectAll: Boolean,
    ) {
        clearBatchActionResult(batchId)
        updateBatchReview(batchId) {
            val next =
                if (selectAll) it.selectedIds + targetIds else it.selectedIds - targetIds.toSet()
            it.copy(selectedIds = next, switchCheckFailed = false)
        }
    }

    internal fun openBatchConfirmation(
        batchId: String,
        action: Write,
        drafts: List<Pair<String, MailDraft>>,
    ) {
        if (drafts.isEmpty()) return
        clearBatchActionResult(batchId)
        updateBatchReview(batchId) {
            it.copy(
                confirmation = MailBatchConfirmation(action, drafts),
                switchCheckFailed = false,
                dismissBatchSendDisabled = false,
            )
        }
    }

    internal fun dismissBatchConfirmation(batchId: String) {
        updateExistingBatchReview(batchId) {
            if (it.checkingBatchSwitch) it else it.copy(confirmation = null)
        }
    }

    internal fun confirmAndSendBatch(batchId: String) {
        val current = mutableBatchReviews.value[batchId] ?: return
        val confirmation = current.confirmation ?: return
        if (confirmation.action != Write.Send || current.checkingBatchSwitch) return
        val confirmationIds = confirmation.drafts.map { it.first }
        val reviewedSnapshot = confirmation.drafts.toMap()
        val generation = batchReviewGeneration(batchId)
        updateBatchReview(batchId) {
            it.copy(
                checkingBatchSwitch = true,
                switchCheckFailed = false,
                dismissBatchSendDisabled = false,
            )
        }
        scope.launch {
            try {
                when (confirmBatchSendEnabled()) {
                    BatchSendSwitchCheck.Enabled -> {
                        if (batchReviewGeneration(batchId) != generation) return@launch
                        updateExistingBatchReview(batchId) {
                            it.copy(confirmation = null, checkingBatchSwitch = false)
                        }
                        sendBatch(batchId, confirmationIds, reviewedSnapshot)
                    }
                    BatchSendSwitchCheck.Disabled -> {
                        if (batchReviewGeneration(batchId) != generation) return@launch
                        updateExistingBatchReview(batchId) {
                            it.copy(
                                confirmation = null,
                                checkingBatchSwitch = false,
                                dismissBatchSendDisabled = true,
                            )
                        }
                    }
                    BatchSendSwitchCheck.Failed -> {
                        if (batchReviewGeneration(batchId) != generation) return@launch
                        updateExistingBatchReview(batchId) {
                            it.copy(
                                confirmation = null,
                                checkingBatchSwitch = false,
                                switchCheckFailed = true,
                            )
                        }
                    }
                }
            } finally {
                if (batchReviewGeneration(batchId) == generation) {
                    updateExistingBatchReview(batchId) {
                        if (it.checkingBatchSwitch) it.copy(checkingBatchSwitch = false) else it
                    }
                }
                releaseUnpinnedAfterBatchSendCheck(batchId, confirmationIds)
            }
        }
    }

    internal fun confirmAndDiscardBatch(batchId: String) {
        val confirmation = mutableBatchReviews.value[batchId]?.confirmation ?: return
        if (confirmation.action != Write.Delete) return
        val confirmationIds = confirmation.drafts.map { it.first }
        val reviewedSnapshot = confirmation.drafts.toMap()
        updateExistingBatchReview(batchId) { it.copy(confirmation = null) }
        discardBatch(batchId, confirmationIds, reviewedSnapshot)
    }

    internal fun closeBatchReview(batchId: String) {
        reviewingBatches.remove(batchId)
        batchReviewGenerations[batchId] = batchReviewGeneration(batchId) + 1L
        val previous = mutableBatchReviews.value[batchId]
        previous?.selectedDraftId?.let(::closeDraftReview)
        mutableBatchReviews.update { it - batchId }
        clearBatchActionResult(batchId)
        val pinnedIds = previous?.confirmation?.drafts?.map { it.first }.orEmpty()
        releaseUnpinnedAfterBatchSendCheck(batchId, pinnedIds)
    }

    internal fun openDeleteConfirmation(id: String, draft: MailDraft) {
        updateDraftReview(id) { it.copy(deleteConfirmation = draft) }
    }

    internal fun dismissDeleteConfirmation(id: String) {
        updateExistingDraftReview(id) { it.copy(deleteConfirmation = null) }
    }

    internal fun openAttachmentPreview(id: String, attachment: MailDraftAttachment) {
        updateDraftReview(id) { it.copy(attachmentPreview = attachment) }
    }

    internal fun closeAttachmentPreview(id: String) {
        updateExistingDraftReview(id) { it.copy(attachmentPreview = null) }
    }

    internal fun closeDraftReview(id: String) {
        mutableDraftReviews.update { if (id in it) it - id else it }
    }

    internal fun closeAllDraftReviews() {
        if (mutableDraftReviews.value.isNotEmpty()) mutableDraftReviews.value = emptyMap()
    }

    private fun updateDraftReview(id: String, change: (DraftReviewState) -> DraftReviewState) {
        mutableDraftReviews.update { reviews ->
            val current = reviews[id] ?: DraftReviewState()
            val next = change(current)
            if (next.deleteConfirmation == null && next.attachmentPreview == null) {
                if (id in reviews) reviews - id else reviews
            } else if (next == current && id in reviews) {
                reviews
            } else {
                reviews + (id to next)
            }
        }
    }

    private fun updateExistingDraftReview(
        id: String,
        change: (DraftReviewState) -> DraftReviewState,
    ) {
        mutableDraftReviews.update { reviews ->
            val current = reviews[id] ?: return@update reviews
            val next = change(current)
            if (next.deleteConfirmation == null && next.attachmentPreview == null) reviews - id
            else if (next == current) reviews else reviews + (id to next)
        }
    }

    private fun reconcileDraftReview(id: String) {
        val current = mutableDraftReviews.value[id] ?: return
        val attachment = current.attachmentPreview ?: return
        val entry = mutable.value[id]
        val draft = entry?.draft
        val memberDeleted =
            batchEntries.value.values.any { batchEntry ->
                batchEntry.batch?.drafts?.any {
                    it.mailDraftId == id && it.effectiveStatus(draft) == MailDraftStatus.DELETED
                } == true
            }
        if (memberDeleted || entry?.unavailable == true) {
            updateExistingDraftReview(id) { it.copy(attachmentPreview = null) }
            return
        }
        if (draft == null) return
        val valid =
            draft.detailAvailable &&
                !draft.needsReconnect &&
                draft.status != MailDraftStatus.DELETED &&
                attachment in draft.attachments
        if (!valid) {
            updateExistingDraftReview(id) { it.copy(attachmentPreview = null) }
        }
    }

    private fun reconcileDraftReviews() {
        for (id in mutableDraftReviews.value.keys.toList()) reconcileDraftReview(id)
    }

    private fun batchReviewGeneration(batchId: String): Long = batchReviewGenerations[batchId] ?: 0L

    private fun updateBatchReview(
        batchId: String,
        change: (BatchReviewState) -> BatchReviewState,
    ) {
        mutableBatchReviews.update { reviews ->
            val current = reviews[batchId] ?: BatchReviewState()
            val next = change(current)
            if (next == current && batchId in reviews) reviews else reviews + (batchId to next)
        }
    }

    private fun updateExistingBatchReview(
        batchId: String,
        change: (BatchReviewState) -> BatchReviewState,
    ) {
        mutableBatchReviews.update { reviews ->
            val current = reviews[batchId] ?: return@update reviews
            val next = change(current)
            if (next == current) reviews else reviews + (batchId to next)
        }
    }

    private fun isPinnedByBatchSendCheck(draftId: String): Boolean =
        mutableBatchReviews.value.values.any { review ->
            review.checkingBatchSwitch &&
                review.confirmation?.drafts?.any { it.first == draftId } == true
        }

    private fun releaseUnpinnedAfterBatchSendCheck(batchId: String, draftIds: List<String>) {
        if (
            batchId !in visibleBatches.keys &&
                mutableBatchReviews.value[batchId]?.checkingBatchSwitch != true &&
                mutableBatchActions.value[batchId]?.busy != true
        ) {
            batchEntries.update { it - batchId }
        }
        if (draftIds.isNotEmpty()) {
            mutable.update { entries ->
                var next = entries
                for (id in draftIds) {
                    if (
                        !drafts.isVisible(id) &&
                            next[id]?.busy != true &&
                            !isPinnedByBatchSendCheck(id)
                    ) {
                        next = next - id
                    }
                }
                next
            }
        }
    }

    private fun pruneBatchReviewSelections() {
        if (mutableBatchReviews.value.isEmpty()) return
        val draftMap = mutable.value
        val batchMap = batchEntries.value
        mutableBatchReviews.update { reviews ->
            var changed = false
            val updated = reviews.mapValues { (batchId, review) ->
                val selected = review.selectedIds
                if (selected.isEmpty()) return@mapValues review
                val batchEntry = batchMap[batchId] ?: return@mapValues review
                val members = batchEntry.batch?.drafts?.associateBy { it.mailDraftId }.orEmpty()
                if (members.isEmpty() && !batchEntry.unavailable) return@mapValues review
                val pruned =
                    selected.filterTo(linkedSetOf()) { mailId ->
                        val row = members[mailId] ?: return@filterTo false
                        if (!row.isAvailable) return@filterTo false
                        val item = draftMap[mailId]
                        if (item?.unavailable == true) return@filterTo false
                        if (
                            item?.error == Error.SendUnconfirmed ||
                                item?.error == Error.DeleteUnconfirmed
                        ) {
                            return@filterTo false
                        }
                        if (row.effectiveStatus(item?.draft) != MailDraftStatus.DRAFT) {
                            return@filterTo false
                        }
                        val loaded = item?.draft
                        loaded == null ||
                            (loaded.detailAvailable &&
                                !loaded.needsReconnect &&
                                loaded.hasRecipients())
                    }
                if (pruned == selected) review
                else {
                    changed = true
                    review.copy(selectedIds = pruned)
                }
            }
            if (changed) updated else reviews
        }
    }

    internal fun clearBatchActionResult(batchId: String) {
        mutableBatchActions.update { actions ->
            val current = actions[batchId] ?: return@update actions
            if (current.busy || current.result == null) actions else actions - batchId
        }
    }

    internal suspend fun confirmBatchSendEnabled(): BatchSendSwitchCheck =
        try {
            val enabled = featureSwitches.read()
            currentCoroutineContext().ensureActive()
            val batchEnabled = "mailBatchSend" in enabled
            val bounceEnabled = "mailBounceStatus" in enabled
            mutableSwitches.update { current ->
                Switches(
                    batchEnabled = batchEnabled,
                    bounceEnabled =
                        when {
                            !bounceEnabled -> false
                            resumedSwitchObservers > 0 -> true
                            else -> current.bounceEnabled
                        },
                )
            }
            if (batchEnabled) BatchSendSwitchCheck.Enabled else BatchSendSwitchCheck.Disabled
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (error.isWorkspaceSessionFailure()) {
                mutableSwitches.update { Switches(failed = true) }
            }
            report(error)
            BatchSendSwitchCheck.Failed
        }

    private fun refreshBatch(id: String) {
        if (isBatchUnavailable(id) || id !in visibleBatches.keys || id in pausedBatches) return
        batchReads[id]?.let { read ->
            read.refreshPending = true
            return
        }
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val read = batchReads.getValue(id)
                val latest = batchEntries.value[id]
                try {
                    val batch =
                        readWithBoundedRetry({
                            id in visibleBatches.keys && id !in pausedBatches
                        }) {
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
                    batchEntries.update { it + (id to entry) }
                    pruneBatchReviewSelections()
                    if (unavailable) {
                        // Keep canonical misses after an inline review leaves composition.
                        batchMisses.update { misses ->
                            val recent = (misses - id) + id
                            if (recent.size <= RecentBatchMissLimit) recent
                            else recent.drop(recent.size - RecentBatchMissLimit).toSet()
                        }
                    }
                    report(error)
                } finally {
                    if (batchReads[id] === read) {
                        batchReads.remove(id)
                        if (
                            read.refreshPending && id in visibleBatches.keys && id !in pausedBatches
                        ) {
                            refreshBatch(id)
                        }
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
        batchEntries.update { it + (id to BatchEntry(accepted)) }
        if (id in reviewingBatches) {
            updateBatchReview(id) { if (it.openedBatch) it else it.copy(openedBatch = true) }
        }
        pruneBatchReviewSelections()
        reconcileDraftReviews()
        batchMisses.update { if (id in it) it - id else it }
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
            if (drafts.activate(id)) refresh(id) else if (reviewing) refreshOnReviewEntry(id)
        }
    }

    internal fun refreshOnReviewEntry(id: String) {
        val entry = mutable.value[id] ?: return
        if (
            !entry.busy &&
                !drafts.hasJob(id) &&
                (entry.error == Error.ReadFailed ||
                    entry.error == Error.RateLimited ||
                    entry.error == Error.SendTemporarilyRejected ||
                    entry.draft?.status?.isInFlight == true)
        ) {
            refresh(id)
        }
    }

    internal fun observeDraftsResumed(ids: List<String>, refresh: Boolean) {
        for (id in ids) {
            resumedDrafts.enter(id)
            val wasPaused = pausedDrafts.remove(id)
            if ((refresh || wasPaused) && !drafts.hasJob(id)) refresh(id)
        }
    }

    internal fun pauseDrafts(ids: List<String>) {
        for (id in ids) {
            resumedDrafts.leave(id)
            if (id in resumedDrafts.keys) continue
            if (drafts.isVisible(id)) pausedDrafts += id
            drafts.cancel(id)
            clearChecking(id)
        }
    }

    internal fun deactivate(ids: List<String>) {
        for (id in ids) {
            if (!drafts.deactivate(id)) continue
            pausedDrafts.remove(id)
            drafts.cancel(id)
            clearChecking(id)
            mutable.update { entries ->
                if (entries[id]?.busy != true && !isPinnedByBatchSendCheck(id)) entries - id
                else entries
            }
        }
    }

    internal fun checkStatus(id: String) {
        if (
            !drafts.isVisible(id) ||
                id in pausedDrafts ||
                mutable.value[id]?.busy == true ||
                id in mutableChecking.value
        ) {
            return
        }
        mutableChecking.update { it + id }
        refresh(id)
        if (!drafts.hasJob(id)) clearChecking(id)
    }

    internal fun refresh(id: String) {
        if (!drafts.isVisible(id) || id in pausedDrafts) return
        drafts.launchCoalesced(
            key = id,
            busy = mutable.value[id]?.busy == true,
            shouldContinue = {
                drafts.isVisible(id) && id !in pausedDrafts && mutable.value[id]?.busy != true
            },
            onFinally = { clearChecking(id) },
        ) {
            try {
                val draft =
                    readWithBoundedRetry({
                        isActive && drafts.isVisible(id) && id !in pausedDrafts
                    }) {
                        permits.withPermit { service.get(id) }
                    }
                ensureActive()
                acceptRead(id, draft)
            } catch (error: ApiFailure) {
                ensureActive()
                readFailure(id, error)
            }
        }
    }

    private fun cancelRead(id: String) {
        // Keep queued invalidations so writes can still trigger a trailing refresh.
        drafts.cancel(id, clearPending = false)
        clearChecking(id)
    }

    private fun clearChecking(id: String) {
        mutableChecking.update { if (id in it) it - id else it }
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
        batchEntries.update { entries ->
            missingBounce = false
            entries.mapValues { (_, entry) ->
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
        }
        // acceptBatch can refresh a loaded draft, but the first read may still be in flight
        // when the batch learns about a bounce. Recheck once if that read missed it.
        if (missingBounce && mutable.value[id]?.draft == null) drafts.requestPending(id)
        pruneBatchReviewSelections()
        reconcileDraftReview(id)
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
        scope.launch {
            try {
                val mark = providerMark(provider)
                marks.update { it + (provider to mark) }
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

    internal fun delete(id: String, reviewed: MailDraft) {
        dismissDeleteConfirmation(id)
        mutate(id, reviewed, sending = false)
    }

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
        mutableBatchActions.update {
            it +
                (batchId to
                    BatchActionState(active = Write.Send, completed = 0, total = activeIds.size))
        }
        scope.launch {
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
                        if (drafts.isVisible(id)) refresh(id)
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
        mutableBatchActions.update {
            it +
                (batchId to
                    BatchActionState(
                        active = Write.Delete,
                        completed = 0,
                        total = activeIds.size,
                    ))
        }
        scope.launch {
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
                        if (drafts.isVisible(id)) refresh(id)
                    }
                    if (batchId in visibleBatches.keys) refreshBatch(batchId)
                }
            }
        }
    }

    private fun updateBatchProgress(batchId: String, completed: Int, total: Int) {
        mutableBatchActions.update { actions ->
            val current = actions[batchId] ?: return@update actions
            if (!current.busy) return@update actions
            actions + (batchId to current.copy(completed = completed, total = total))
        }
    }

    private fun publishBatchResult(batchId: String, result: BatchActionResult) {
        mutableBatchActions.update { actions ->
            if (batchId in visibleBatches.keys || batchId in reviewingBatches) {
                actions + (batchId to BatchActionState(result = result))
            } else {
                actions - batchId
            }
        }
        if (
            batchId !in visibleBatches.keys &&
                mutableBatchReviews.value[batchId]?.checkingBatchSwitch != true
        ) {
            batchEntries.update { it - batchId }
        }
        if (result.clearedIds.isNotEmpty()) {
            updateExistingBatchReview(batchId) {
                val next = it.selectedIds - result.clearedIds
                if (next == it.selectedIds) it else it.copy(selectedIds = next)
            }
        }
        pruneBatchReviewSelections()
    }

    private fun finishWrite(id: String, allowPendingRefresh: Boolean = true) {
        val unconfirmed = unconfirmedWrites[id]
        mutable.update { entries ->
            if (!drafts.isVisible(id)) entries - id
            else {
                val updated = entries[id] ?: return@update entries
                entries +
                    (id to
                        updated.copy(
                            writing = null,
                            error = unconfirmed?.unconfirmedError ?: updated.error,
                        ))
            }
        }
        pruneBatchReviewSelections()
        if (drafts.takePending(id) && allowPendingRefresh) refresh(id)
    }

    private fun mutate(id: String, reviewed: MailDraft, sending: Boolean) {
        val current = mutable.value[id] ?: return
        val allowed = if (sending) current.canSend else current.canDelete
        if (current.draft != reviewed || !allowed) return
        val writing = if (sending) Write.Send else Write.Delete
        put(id, current.copy(writing = writing, error = null))
        cancelRead(id)
        scope.launch {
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
                if (temporaryFailure == null && !error.isWorkspaceSessionFailure())
                    drafts.requestPending(id)
            } finally {
                finishWrite(id)
            }
        }
    }

    private fun put(id: String, entry: Entry) {
        mutable.update { it + (id to entry) }
        pruneBatchReviewSelections()
        reconcileDraftReview(id)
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
