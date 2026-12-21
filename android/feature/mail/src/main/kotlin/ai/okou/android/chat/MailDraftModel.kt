package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isAccessDeniedFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.auth.WorkspaceFeatureSwitches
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

private const val GoogleRemediation = "_googleOAuthRemediation"
private const val RecentBatchMissLimit = 64

/**
 * Host hook coordinating exclusive connector-authorization overlay ownership for mail reconnects.
 */
interface MailReconnectHost {
    data class Event(val authorizedSlug: String?, val authorizedConnectionId: String?)

    val occupiedByOtherOwner: Flow<Boolean>
    val events: Flow<Event>
    val isOccupiedByOtherOwner: Boolean
    val isOwnedByMail: Boolean
    val canDismiss: Boolean

    fun tryAcquire(slug: String): Boolean

    fun showOverlay(): Boolean

    fun hideOverlay()

    fun release()
}

enum class MailBatchFilter {
    All,
    Drafts,
    Sent,
}

data class MailBatchConfirmation(
    val action: MailDraftModel.Write,
    val drafts: List<Pair<String, MailReviewDraft>>,
)

internal fun resolveBatchRowReview(
    streamed: MailDraftModel.BatchMemberReview?,
    detail: MailDraftModel.Entry?,
): MailDraftModel.BatchMemberReview? =
    when {
        streamed != null -> streamed
        detail == null -> null
        detail.draft != null || detail.unavailable || detail.busy ->
            MailDraftModel.BatchMemberReview(
                summary = detail.draft?.toReviewDraft(),
                unavailable = detail.unavailable,
                error =
                    detail.error.takeUnless {
                        it == MailDraftModel.Error.GmailReadTimeout ||
                            it == MailDraftModel.Error.ReadFailed
                    },
                writing = detail.writing,
            )
        else -> null
    }

/** Marker interface for opaque provider icon data supplied by `:app` and rendered via host. */
interface MailProviderMark

class MailDraftModel(
    private val service: MailDraftService,
    private val featureSwitches: WorkspaceFeatureSwitches,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val reconnectHost: MailReconnectHost? = null,
    private val providerMark: suspend (MailDraftProvider) -> MailProviderMark? = { null },
) {
    val canReconnect: Boolean
        get() = reconnectHost != null

    val overlayOccupiedByOtherOwner: Flow<Boolean> =
        reconnectHost?.occupiedByOtherOwner ?: flowOf(false)

    fun isOverlayOccupiedByOtherOwner(): Boolean = reconnectHost?.isOccupiedByOtherOwner == true

    enum class Error {
        ReadFailed,
        GmailReadTimeout,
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

    enum class Write {
        Send,
        Delete,
    }

    data class Entry(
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
                    error != Error.GmailReadTimeout &&
                    !unavailable &&
                    draft?.status == MailDraftStatus.DRAFT &&
                    draft.detailAvailable &&
                    !draft.needsReconnect

        val canDelete: Boolean
            get() = showWriteActions && !busy

        val canSend: Boolean
            get() = canDelete && draft != null && draft.hasRecipients()
    }

    data class BatchMemberReview(
        val summary: MailReviewDraft? = null,
        val unavailable: Boolean = false,
        val failed: Boolean = false,
        val error: Error? = null,
        val writing: Write? = null,
    ) {
        val busy: Boolean
            get() = writing != null

        val showWriteActions: Boolean
            get() =
                error != Error.SendUnconfirmed &&
                    error != Error.DeleteUnconfirmed &&
                    !unavailable &&
                    !failed &&
                    summary?.status == MailDraftStatus.DRAFT &&
                    summary.detailAvailable &&
                    !summary.needsReconnect

        val canDelete: Boolean
            get() = showWriteActions && !busy

        val canSend: Boolean
            get() = canDelete && summary != null && summary.hasRecipients()
    }

    data class BatchEntry(
        val batch: MailDraftBatch? = null,
        val failed: Boolean = false,
        val unavailable: Boolean = false,
    )

    internal enum class BatchSendSwitchCheck {
        Enabled,
        Disabled,
        Failed,
    }

    data class BatchActionResult(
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

    data class BatchActionState(
        val active: Write? = null,
        val completed: Int = 0,
        val total: Int = 0,
        val result: BatchActionResult? = null,
    ) {
        val busy: Boolean
            get() = active != null
    }

    data class BatchReviewState(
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

    data class DraftReviewState(
        val deleteConfirmation: MailDraft? = null,
        val attachmentPreview: MailDraftAttachment? = null,
    )

    private class BatchRead(val job: Job) {
        var refreshPending = false
        val changedDraftIds = mutableSetOf<String>()
    }

    private class BatchReviewStream(val job: Job) {
        var refreshPending = false
    }

    data class Switches(
        val batchEnabled: Boolean? = null,
        val bounceEnabled: Boolean = false,
        val gmailReviewEnabled: Boolean = false,
        val failed: Boolean = false,
    )

    data class Reconnect(
        val draftId: String,
        val slug: String,
        val connectionId: String?,
        val presented: Boolean = true,
    )

    private val reconnecting = MutableStateFlow<Reconnect?>(null)
    val reconnect = reconnecting.asStateFlow()
    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val state = mutable.asStateFlow()
    private val mutableChecking = MutableStateFlow<Set<String>>(emptySet())
    internal val checking = mutableChecking.asStateFlow()
    private val mutableRetrying = MutableStateFlow<Set<String>>(emptySet())
    internal val retrying = mutableRetrying.asStateFlow()
    private val batchEntries = MutableStateFlow<Map<String, BatchEntry>>(emptyMap())
    val batches = batchEntries.asStateFlow()
    private val mutableBatchMemberReviews =
        MutableStateFlow<Map<String, Map<String, BatchMemberReview>>>(emptyMap())
    internal val batchMemberReviews = mutableBatchMemberReviews.asStateFlow()
    private val mutableBatchReviewStreaming = MutableStateFlow<Set<String>>(emptySet())
    internal val batchReviewStreaming = mutableBatchReviewStreaming.asStateFlow()
    private val mutableBatchActions = MutableStateFlow<Map<String, BatchActionState>>(emptyMap())
    internal val batchActions = mutableBatchActions.asStateFlow()
    private val mutableBatchReviews = MutableStateFlow<Map<String, BatchReviewState>>(emptyMap())
    val batchReviews = mutableBatchReviews.asStateFlow()
    private val mutableDraftReviews = MutableStateFlow<Map<String, DraftReviewState>>(emptyMap())
    val draftReviews = mutableDraftReviews.asStateFlow()
    private val mutableSwitches = MutableStateFlow(Switches())
    val switches = mutableSwitches.asStateFlow()
    private val batchMisses = MutableStateFlow<Set<String>>(emptySet())
    internal val inlineImageCacheScope by lazy { UUID.randomUUID().toString() }
    private val marks = MutableStateFlow<Map<MailDraftProvider, MailProviderMark?>>(emptyMap())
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
    private val batchReviewStreams = mutableMapOf<String, BatchReviewStream>()
    private val batchReviewStarted = mutableSetOf<String>()
    private val batchReviewNeedsRefresh = mutableSetOf<String>()
    private val reviewingBatches = mutableSetOf<String>()
    private val batchReviewGenerations = mutableMapOf<String, Long>()
    private val reviewedSend = GmailReviewedSend(service::get, ::submitReviewed)
    internal val gmailReviews = reviewedSend.reviews
    private val openSends = mutableSetOf<String>()
    private val batchReservations = mutableSetOf<String>()
    private var checkpoint: GmailBatchSelection? = null

    internal fun chooseGmail(review: GmailReview, choice: GmailChoice) =
        reviewedSend.choose(review, choice)

    private val unconfirmedWrites = mutableMapOf<String, PendingWrite>()
    private var mountedSwitchObservers = 0
    private var resumedSwitchObservers = 0
    private var switchRead: Job? = null
    private var pendingSwitchRead = false
    private var nextBatchResultId = 0L

    init {
        if (reconnectHost != null) {
            scope.launch {
                reconnectHost.events.collect { event ->
                    val pending = reconnecting.value ?: return@collect
                    if (!reconnectHost.isOwnedByMail) {
                        return@collect
                    }
                    val verified =
                        event.authorizedSlug != null &&
                            event.authorizedSlug == pending.slug &&
                            (pending.connectionId == null ||
                                event.authorizedConnectionId == pending.connectionId)
                    if (verified) {
                        clearReconnect(reconnectHost)
                        refresh(pending.draftId)
                    } else if (!pending.presented) {
                        closeReconnect(pending.draftId)
                    }
                }
            }
        }
        scope.launch {
            featureSwitches.snapshot
                .map { Triple(it["mailBatchSend"], it["mailBounceStatus"], it[GoogleRemediation]) }
                .distinctUntilChanged()
                .collect { (batch, bounce, gmail) ->
                    if (batch == null && bounce == null && gmail == null) return@collect
                    if (gmail == false) {
                        reviewedSend.stop()
                        checkpoint = null
                    }
                    mutableSwitches.update { current ->
                        Switches(
                            batchEnabled = batch ?: current.batchEnabled,
                            gmailReviewEnabled = gmail ?: current.gmailReviewEnabled,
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

    fun onChatChanges(changes: ChatChanges) {
        reviewedSend.changed(changes)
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
                            it.provider?.connectorSlug?.let { slug ->
                                slug in changes.mailConnectorSlugs
                            } == true
                    }
            ) {
                if (id in reviewingBatches && id !in pausedBatches && !isBatchUnavailable(id)) {
                    batchReviewNeedsRefresh += id
                }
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

    fun openReconnect(draftId: String, reviewed: MailDraft) {
        val host = reconnectHost ?: return
        if (mutable.value[draftId]?.draft != reviewed) return
        val request =
            Reconnect(draftId, reviewed.provider.connectorSlug, reviewed.reconnectConnectionId)
        val current = reconnecting.value
        if (current != null) {
            if (current.copy(presented = true) == request && host.showOverlay()) {
                reconnecting.update { request }
            }
            return
        }
        if (!host.tryAcquire(request.slug)) return
        reconnecting.update { request }
    }

    fun closeReconnect(draftId: String): Boolean {
        if (reconnecting.value?.draftId != draftId) return true
        val host = checkNotNull(reconnectHost)
        if (host.isOwnedByMail && !host.canDismiss) {
            return false
        }
        clearReconnect(host)
        return true
    }

    private fun clearReconnect(host: MailReconnectHost) {
        reconnecting.update { null }
        host.release()
    }

    fun hideReconnect(draftId: String? = null) {
        val current = reconnecting.value ?: return
        if (draftId != null && draftId != current.draftId) return
        if (!closeReconnect(current.draftId)) {
            reconnectHost?.hideOverlay()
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

    fun mountSwitches() {
        mountedSwitchObservers++
    }

    fun unmountSwitches() {
        // A pause keeps mounted content. A new visit must confirm bounce visibility again.
        if (--mountedSwitchObservers == 0) {
            mutableSwitches.update { it.copy(bounceEnabled = false) }
        }
    }

    fun observeSwitches(reviewing: Boolean = false) {
        if (++resumedSwitchObservers == 1) {
            refreshSwitches()
        } else if (reviewing) {
            retrySwitches()
        }
    }

    fun stopObservingSwitches() {
        if (--resumedSwitchObservers <= 0) {
            resumedSwitchObservers = 0
            pendingSwitchRead = false
            switchRead?.cancel()
            switchRead = null
        }
    }

    fun retrySwitches() {
        if (mutableSwitches.value.failed) refreshSwitches()
    }

    fun isBatchUnavailable(id: String): Boolean =
        id in batchMisses.value || batchEntries.value[id]?.unavailable == true

    fun reviewLink(url: String, webOrigin: String, apiOrigin: String): MailReviewLink? =
        mailReviewLink(url, webOrigin, apiOrigin)?.takeUnless {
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
                            gmailReviewEnabled = GoogleRemediation in enabled,
                            bounceEnabled = "mailBounceStatus" in enabled,
                        )
                    }
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    val clearSwitches =
                        error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure()
                    if (clearSwitches) pendingSwitchRead = false
                    mutableSwitches.update {
                        if (clearSwitches) Switches(failed = true) else it.copy(failed = true)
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

    fun activateBatch(id: String, reviewing: Boolean = false) {
        if (reviewing) {
            if (
                reviewingBatches.add(id) &&
                    featureSwitches.snapshot.value[GoogleRemediation] == true
            ) {
                checkpoint
                    ?.takeIf { it.batchId == id && it.valid }
                    ?.let { saved ->
                        updateBatchReview(id) { it.copy(selectedIds = saved.ids) }
                        checkpoint = null
                    }
            }
            if (batchEntries.value[id]?.batch != null) {
                updateBatchReview(id) { if (it.openedBatch) it else it.copy(openedBatch = true) }
            }
        }
        if (visibleBatches.enter(id) || reviewing && id !in batchReads) refreshBatch(id)
        if (reviewing && batchEntries.value[id]?.batch != null) {
            startBatchReviewStream(id)
        }
    }

    internal fun observeBatchResumed(id: String, refresh: Boolean) {
        resumedBatches.enter(id)
        val wasPaused = pausedBatches.remove(id)
        if (refresh || wasPaused) {
            if (id in reviewingBatches && !isBatchUnavailable(id)) {
                batchReviewNeedsRefresh += id
            }
            if (id !in batchReads) refreshBatch(id)
        }
    }

    internal fun pauseBatch(id: String) {
        resumedBatches.leave(id)
        if (id in resumedBatches.keys) return
        if (id in visibleBatches.keys) pausedBatches += id
        batchReads.remove(id)?.job?.cancel()
        if (batchReviewStreams.remove(id)?.also { it.job.cancel() } != null) {
            batchReviewStarted.remove(id)
        }
        clearBatchReviewStreaming(id)
    }

    fun deactivateBatch(id: String) {
        visibleBatches.leave(id)
        if (id in visibleBatches.keys) return
        pausedBatches.remove(id)
        batchReads.remove(id)?.job?.cancel()
        if (batchReviewStreams.remove(id)?.also { it.job.cancel() } != null) {
            batchReviewStarted.remove(id)
        }
        clearBatchReviewStreaming(id)
        if (
            mutableBatchReviews.value[id]?.checkingBatchSwitch != true &&
                mutableBatchActions.value[id]?.busy != true
        ) {
            batchEntries.update { it - id }
            if (id !in reviewingBatches) {
                mutableBatchMemberReviews.update { if (id in it) it - id else it }
            }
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

    fun setBatchFilter(batchId: String, filter: MailBatchFilter) {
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

    fun toggleBatchSelection(batchId: String, draftId: String, checked: Boolean) {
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
        drafts: List<Pair<String, MailReviewDraft>>,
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

    fun closeBatchReview(batchId: String) {
        // Completing a pending choice can immediately resume the batch on the main thread.
        batchReviewGenerations[batchId] = batchReviewGeneration(batchId) + 1L
        reviewedSend.close(batchId = batchId)
        reviewingBatches.remove(batchId)
        batchReviewStarted.remove(batchId)
        batchReviewNeedsRefresh.remove(batchId)
        batchReviewStreams.remove(batchId)?.job?.cancel()
        clearBatchReviewStreaming(batchId)
        val previous = mutableBatchReviews.value[batchId]
        previous?.selectedDraftId?.let(::closeDraftReview)
        mutableBatchReviews.update { it - batchId }
        if (mutableBatchActions.value[batchId]?.busy != true) {
            mutableBatchMemberReviews.update { if (batchId in it) it - batchId else it }
        }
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

    fun closeDraftReview(id: String) {
        openSends.remove(id)
        reviewedSend.close(id)
        mutableDraftReviews.update { if (id in it) it - id else it }
    }

    fun closeAllDraftReviews() {
        openSends.clear()
        reviewedSend.close()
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
        val memberUnavailable =
            mutableBatchMemberReviews.value.values.any { it[id]?.unavailable == true }
        val memberDeleted =
            batchEntries.value.values.any { batchEntry ->
                batchEntry.batch?.drafts?.any {
                    it.mailDraftId == id && it.effectiveStatus(draft) == MailDraftStatus.DELETED
                } == true
            }
        if (memberDeleted || memberUnavailable || entry?.unavailable == true) {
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
            if (batchId !in reviewingBatches) {
                mutableBatchMemberReviews.update { if (batchId in it) it - batchId else it }
            }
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
        val memberReviewMap = mutableBatchMemberReviews.value
        val batchMap = batchEntries.value
        mutableBatchReviews.update { reviews ->
            var changed = false
            val updated = reviews.mapValues { (batchId, review) ->
                val selected = review.selectedIds
                if (selected.isEmpty()) return@mapValues review
                val batchEntry = batchMap[batchId] ?: return@mapValues review
                val members = batchEntry.batch?.drafts?.associateBy { it.mailDraftId }.orEmpty()
                if (members.isEmpty() && !batchEntry.unavailable) return@mapValues review
                val batchStreamed = memberReviewMap[batchId]
                val pruned =
                    selected.filterTo(linkedSetOf()) { mailId ->
                        val row = members[mailId] ?: return@filterTo false
                        if (!row.isAvailable) return@filterTo false
                        val item =
                            resolveBatchRowReview(batchStreamed?.get(mailId), draftMap[mailId])
                        if (item?.unavailable == true || item?.failed == true) {
                            return@filterTo false
                        }
                        if (
                            item?.error == Error.SendUnconfirmed ||
                                item?.error == Error.DeleteUnconfirmed
                        ) {
                            return@filterTo false
                        }
                        if (row.effectiveReviewStatus(item?.summary) != MailDraftStatus.DRAFT) {
                            return@filterTo false
                        }
                        val loaded = item?.summary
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
                    gmailReviewEnabled = GoogleRemediation in enabled,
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
            if (error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure()) {
                pendingSwitchRead = false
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
        val previous = batchEntries.value[id]?.batch
        var reconciled = false
        val drafts =
            batch.drafts.map { member ->
                val knownDraft = mutable.value[member.mailDraftId]?.draft
                val knownSummary =
                    mutableBatchMemberReviews.value[id]?.get(member.mailDraftId)?.summary
                val knownStatus = knownDraft?.status ?: knownSummary?.status
                val status =
                    if (knownStatus?.isTerminal == true && member.status?.isTerminal == false)
                        knownStatus
                    else member.status
                val bounced =
                    if (
                        status == MailDraftStatus.SENT &&
                            (!knownDraft?.bounces.isNullOrEmpty() ||
                                !knownSummary?.bounces.isNullOrEmpty())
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
        val batchChanged = previous != null && previous.drafts != accepted.drafts
        batchEntries.update { it + (id to BatchEntry(accepted)) }
        if (id in reviewingBatches) {
            updateBatchReview(id) { if (it.openedBatch) it else it.copy(openedBatch = true) }
        }
        pruneBatchReviewSelections()
        reconcileDraftReviews()
        batchMisses.update { if (id in it) it - id else it }
        accepted.commonProvider?.let(::readProviderMark)
        for (member in accepted.drafts) {
            val status = member.status ?: continue
            val draft = mutable.value[member.mailDraftId]?.draft ?: continue
            if (draft.status != status || member.bounced == true && draft.bounces.isNullOrEmpty()) {
                refresh(member.mailDraftId)
            }
        }
        if (id in reviewingBatches) {
            val forceStream = batchChanged || batchReviewNeedsRefresh.remove(id)
            startBatchReviewStream(id, force = forceStream)
        }
    }

    private fun startBatchReviewStream(id: String, force: Boolean = false) {
        if (
            id !in reviewingBatches ||
                id in pausedBatches ||
                isBatchUnavailable(id) ||
                batchEntries.value[id]?.batch == null
        ) {
            return
        }
        if (mutableBatchActions.value[id]?.busy == true) {
            batchReviewNeedsRefresh += id
            return
        }
        batchReviewStreams[id]?.let { active ->
            if (force) active.refreshPending = true
            return
        }
        if (!force && id in batchReviewStarted) return
        batchReviewStarted += id
        batchReviewNeedsRefresh.remove(id)
        lateinit var stream: BatchReviewStream
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                val delivered = mutableSetOf<String>()
                mutableBatchReviewStreaming.update { it + id }
                try {
                    service.reviewBatch(id).collect { item ->
                        currentCoroutineContext().ensureActive()
                        val memberId = resolveBatchMemberId(id, item.mailDraftId) ?: return@collect
                        delivered += memberId.lowercase()
                        acceptBatchReviewItem(id, memberId, item)
                    }
                    currentCoroutineContext().ensureActive()
                    markUndeliveredBatchReviewMembersFailed(id, delivered, clearCached = false)
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    handleBatchReviewStreamFailure(id, delivered, error)
                } finally {
                    if (batchReviewStreams[id] === stream) {
                        batchReviewStreams.remove(id)
                        clearBatchReviewStreaming(id)
                        if (
                            stream.refreshPending &&
                                id in reviewingBatches &&
                                id !in pausedBatches &&
                                !isBatchUnavailable(id) &&
                                mutableBatchActions.value[id]?.busy != true
                        ) {
                            startBatchReviewStream(id, force = true)
                        }
                    }
                }
            }
        stream = BatchReviewStream(job)
        batchReviewStreams[id] = stream
        job.start()
    }

    private fun resolveBatchMemberId(batchId: String, rawId: String): String? =
        batchEntries.value[batchId]
            ?.batch
            ?.drafts
            ?.firstOrNull { it.mailDraftId.equals(rawId, ignoreCase = true) }
            ?.mailDraftId

    private fun acceptBatchReviewItem(batchId: String, memberId: String, item: MailReviewItem) {
        val existing = mutableBatchMemberReviews.value[batchId]?.get(memberId)
        if (existing?.busy == true || mutable.value[memberId]?.busy == true) return
        if (item.failed) {
            if (existing?.summary?.status?.isTerminal == true) return
            putBatchMemberReview(
                batchId,
                memberId,
                BatchMemberReview(
                    summary = existing?.summary,
                    unavailable = false,
                    failed = true,
                    error = unconfirmedWrites[memberId]?.unconfirmedError,
                    writing = null,
                ),
            )
            pruneBatchReviewSelections()
            return
        }
        val incoming = item.draft
        if (incoming == null) {
            putBatchMemberReview(
                batchId,
                memberId,
                BatchMemberReview(
                    summary = null,
                    unavailable = true,
                    failed = false,
                    error = unconfirmedWrites[memberId]?.unconfirmedError,
                    writing = null,
                ),
            )
            pruneBatchReviewSelections()
            reconcileDraftReview(memberId)
            return
        }
        val knownTerminal =
            mutable.value[memberId]?.draft?.status?.takeIf { it.isTerminal }
                ?: existing?.summary?.status?.takeIf { it.isTerminal }
        val summary =
            if (knownTerminal != null && !incoming.status.isTerminal) {
                incoming.withStatus(
                    status = knownTerminal,
                    detailAvailable =
                        if (knownTerminal == MailDraftStatus.DELETED) false
                        else incoming.detailAvailable,
                )
            } else {
                incoming
            }
        val pendingWrite = unconfirmedWrites[memberId]
        val survivingOutlookDraft =
            pendingWrite == PendingWrite.OutlookDeleteAcknowledged &&
                summary.status == MailDraftStatus.DRAFT
        val queuedSend =
            pendingWrite == PendingWrite.Send && summary.status == MailDraftStatus.QUEUED
        if (summary.status.isTerminal || survivingOutlookDraft || queuedSend) {
            unconfirmedWrites.remove(memberId)
        }
        val error =
            if (survivingOutlookDraft && !summary.needsReconnect) Error.WriteRejected
            else
                unconfirmedWrites[memberId]?.unconfirmedError
                    ?: existing?.error?.takeIf {
                        summary.status == MailDraftStatus.DRAFT &&
                            !summary.needsReconnect &&
                            existing.summary == summary &&
                            (it == Error.WriteRejected || it == Error.ReviewChanged)
                    }
        putBatchMemberReview(
            batchId,
            memberId,
            BatchMemberReview(
                summary = summary,
                unavailable = false,
                failed = false,
                error = error,
                writing = null,
            ),
        )
        syncBatchMemberStatus(
            memberId,
            summary.status,
            hasBounce = !summary.bounces.isNullOrEmpty(),
        )
        readProviderMark(summary.provider)
        if (drafts.isVisible(memberId)) {
            val loaded = mutable.value[memberId]
            if (
                loaded?.busy != true &&
                    loaded?.draft != null &&
                    loaded.draft.toReviewDraft() != summary
            ) {
                refresh(memberId)
            }
        }
    }

    private fun markUndeliveredBatchReviewMembersFailed(
        batchId: String,
        deliveredLowercase: Set<String>,
        clearCached: Boolean,
    ) {
        val members = batchEntries.value[batchId]?.batch?.drafts.orEmpty()
        if (members.isEmpty()) return
        var changed = false
        mutableBatchMemberReviews.update { batches ->
            changed = false
            val current = batches[batchId].orEmpty()
            val updated = current.toMutableMap()
            for (member in members) {
                if (!member.isAvailable) continue
                val memberId = member.mailDraftId
                if (memberId.lowercase() in deliveredLowercase) continue
                val existing = current[memberId]
                if (
                    existing?.busy == true ||
                        mutable.value[memberId]?.busy == true ||
                        existing?.unavailable == true ||
                        (!clearCached && existing?.summary?.status?.isTerminal == true)
                ) {
                    continue
                }
                val next =
                    BatchMemberReview(
                        summary = existing?.summary.takeUnless { clearCached },
                        unavailable = false,
                        failed = true,
                        error =
                            unconfirmedWrites[memberId]?.unconfirmedError
                                ?: existing?.error.takeUnless { clearCached },
                        writing = null,
                    )
                if (next != existing) {
                    updated[memberId] = next
                    changed = true
                }
            }
            if (changed) batches + (batchId to updated) else batches
        }
        if (changed) pruneBatchReviewSelections()
    }

    private fun handleBatchReviewStreamFailure(
        batchId: String,
        deliveredLowercase: Set<String>,
        error: ApiFailure,
    ) {
        val unavailable = error is ApiFailure.Http && error.status in setOf(403, 404)
        if (unavailable) {
            batchEntries.update {
                it + (batchId to BatchEntry(batch = null, failed = true, unavailable = true))
            }
            mutableBatchMemberReviews.update { if (batchId in it) it - batchId else it }
            batchMisses.update { misses ->
                val recent = (misses - batchId) + batchId
                if (recent.size <= RecentBatchMissLimit) recent
                else recent.drop(recent.size - RecentBatchMissLimit).toSet()
            }
            pruneBatchReviewSelections()
            reconcileDraftReviews()
        } else {
            markUndeliveredBatchReviewMembersFailed(
                batchId,
                deliveredLowercase,
                clearCached = error.isWorkspaceSessionFailure(),
            )
        }
        report(error)
    }

    private fun clearBatchReviewStreaming(batchId: String) {
        mutableBatchReviewStreaming.update { if (batchId in it) it - batchId else it }
    }

    private fun putBatchMemberReview(
        batchId: String,
        draftId: String,
        review: BatchMemberReview,
    ) {
        mutableBatchMemberReviews.update { batches ->
            val members = batches[batchId].orEmpty()
            if (members[draftId] == review) batches
            else batches + (batchId to (members + (draftId to review)))
        }
    }

    private fun updateBatchMemberReview(
        batchId: String,
        draftId: String,
        change: (BatchMemberReview) -> BatchMemberReview,
    ) {
        mutableBatchMemberReviews.update { batches ->
            val members = batches[batchId]
            val current = members?.get(draftId) ?: return@update batches
            val next = change(current)
            if (next == current) batches else batches + (batchId to (members + (draftId to next)))
        }
    }

    private fun updateAllBatchMemberReviews(
        draftId: String,
        change: (BatchMemberReview) -> BatchMemberReview,
    ) {
        mutableBatchMemberReviews.update { batches ->
            var changed = false
            val updated = batches.mapValues { (_, members) ->
                val current = members[draftId] ?: return@mapValues members
                val next = change(current)
                if (next == current) members
                else {
                    changed = true
                    members + (draftId to next)
                }
            }
            if (changed) updated else batches
        }
    }

    private fun batchRowReview(batchId: String, draftId: String): BatchMemberReview? =
        resolveBatchRowReview(
            mutableBatchMemberReviews.value[batchId]?.get(draftId),
            mutable.value[draftId],
        )

    private fun setMemberError(batchId: String, draftId: String, error: Error?) {
        mutable.value[draftId]?.let { put(draftId, it.copy(error = error)) }
        updateBatchMemberReview(batchId, draftId) { it.copy(error = error) }
        pruneBatchReviewSelections()
    }

    fun activate(ids: List<String>, reviewing: Boolean = false) {
        for (id in ids) {
            if (drafts.activate(id)) refresh(id) else if (reviewing) refreshOnReviewEntry(id)
        }
    }

    internal fun refreshOnReviewEntry(id: String) {
        val entry = mutable.value[id] ?: return
        if (
            !entry.busy &&
                !drafts.hasJob(id) &&
                entry.error != Error.GmailReadTimeout &&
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
            clearRetrying(id)
        }
    }

    fun deactivate(ids: List<String>) {
        for (id in ids) {
            if (!drafts.deactivate(id)) continue
            pausedDrafts.remove(id)
            drafts.cancel(id)
            clearChecking(id)
            clearRetrying(id)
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
                id in mutableChecking.value ||
                id in mutableRetrying.value
        ) {
            return
        }
        mutableChecking.update { it + id }
        refresh(id)
        if (!drafts.hasJob(id)) clearChecking(id)
    }

    internal fun retryTimedOutDraft(id: String) {
        val current = mutable.value[id]
        if (
            !drafts.isVisible(id) ||
                id in pausedDrafts ||
                current?.busy == true ||
                current?.error != Error.GmailReadTimeout ||
                id in mutableRetrying.value ||
                id in mutableChecking.value
        ) {
            return
        }
        mutableRetrying.update { it + id }
        refresh(id)
        if (!drafts.hasJob(id)) clearRetrying(id)
    }

    fun refresh(id: String) {
        if (!drafts.isVisible(id) || id in pausedDrafts) return
        drafts.launchCoalesced(
            key = id,
            busy = mutable.value[id]?.busy == true,
            shouldContinue = {
                drafts.isVisible(id) && id !in pausedDrafts && mutable.value[id]?.busy != true
            },
            onFinally = {
                clearChecking(id)
                clearRetrying(id)
            },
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
        clearRetrying(id)
    }

    private fun clearChecking(id: String) {
        mutableChecking.update { if (id in it) it - id else it }
    }

    private fun clearRetrying(id: String) {
        mutableRetrying.update { if (id in it) it - id else it }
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
        val summary = draft.toReviewDraft()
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
        syncBatchMember(id, summary, survivingOutlookDraft, error)
        if (drafts.isVisible(id) || id in mutable.value || isPinnedByBatchSendCheck(id)) {
            put(id, Entry(draft, error, writing = existing?.writing))
        } else {
            pruneBatchReviewSelections()
            reconcileDraftReview(id)
        }
        readProviderMark(draft.provider)
    }

    private fun syncBatchMember(
        id: String,
        summary: MailReviewDraft,
        survivingOutlookDraft: Boolean,
        detailError: Error?,
    ) {
        mutableBatchMemberReviews.update { batches ->
            var changed = false
            val updated = batches.toMutableMap()
            for ((batchId, batchEntry) in batchEntries.value) {
                if (batchId !in reviewingBatches && batchId !in batches) continue
                val members = batchEntry.batch?.drafts ?: continue
                if (members.none { it.mailDraftId == id }) continue
                val currentMembers = batches[batchId].orEmpty()
                val existing = currentMembers[id]
                val rowError =
                    if (survivingOutlookDraft && !summary.needsReconnect) Error.WriteRejected
                    else
                        unconfirmedWrites[id]?.unconfirmedError
                            ?: existing?.error?.takeIf {
                                summary.status == MailDraftStatus.DRAFT &&
                                    !summary.needsReconnect &&
                                    existing.summary == summary &&
                                    (it == Error.WriteRejected || it == Error.ReviewChanged)
                            }
                            ?: detailError
                val next =
                    BatchMemberReview(
                        summary = summary,
                        unavailable = false,
                        failed = false,
                        error = rowError,
                        writing = existing?.writing,
                    )
                if (next != existing) {
                    updated[batchId] = currentMembers + (id to next)
                    changed = true
                }
            }
            if (changed) updated else batches
        }
        syncBatchMemberStatus(
            id,
            summary.status,
            hasBounce = !summary.bounces.isNullOrEmpty(),
        )
    }

    private fun syncBatchMemberStatus(
        id: String,
        status: MailDraftStatus,
        hasBounce: Boolean = false,
    ) {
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
                            if (!stored.isTerminal || status.isTerminal) status else stored
                        val bounced =
                            if (resolved == MailDraftStatus.SENT && hasBounce) true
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
        updateAllBatchMemberReviews(id) { existing ->
            val updatedSummary =
                existing.summary?.withStatus(
                    status = status,
                    detailAvailable =
                        if (status == MailDraftStatus.DELETED) false
                        else existing.summary.detailAvailable,
                )
            existing.copy(summary = updatedSummary, error = error)
        }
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
        val unconfirmedError = unconfirmedWrites[id]?.unconfirmedError
        if (unavailable) {
            updateAllBatchMemberReviews(id) {
                it.copy(
                    summary = null,
                    unavailable = true,
                    failed = false,
                    error = unconfirmedError,
                )
            }
        } else if (error.isWorkspaceSessionFailure()) {
            updateAllBatchMemberReviews(id) {
                it.copy(summary = null, error = unconfirmedError ?: it.error)
            }
        } else if (unconfirmedError != null) {
            updateAllBatchMemberReviews(id) { it.copy(error = unconfirmedError) }
        }
        if (drafts.isVisible(id) || id in mutable.value || isPinnedByBatchSendCheck(id)) {
            val current = mutable.value[id] ?: Entry()
            put(
                id,
                current.copy(
                    draft =
                        current.draft.takeUnless {
                            unavailable || error.isWorkspaceSessionFailure()
                        },
                    error =
                        unconfirmedError
                            ?: when {
                                error.isGmailDraftReadTimeout() -> Error.GmailReadTimeout
                                error.isMailRateLimited() -> Error.RateLimited
                                else -> Error.ReadFailed
                            },
                    unavailable = unavailable,
                ),
            )
        } else {
            pruneBatchReviewSelections()
            reconcileDraftReview(id)
        }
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
        reviewed: Map<String, MailReviewDraft> = emptyMap(),
    ) {
        if (ids.isEmpty() || mutableBatchActions.value[batchId]?.busy == true) return
        val members =
            batchEntries.value[batchId]?.batch?.drafts?.associateBy { it.mailDraftId }.orEmpty()
        val sequential =
            mutableSwitches.value.gmailReviewEnabled &&
                ids.any {
                    (reviewed[it] ?: batchRowReview(batchId, it)?.summary)?.provider ==
                        MailDraftProvider.GMAIL
                }
        val activeIds = mutableListOf<String>()
        val clearedIds = linkedSetOf<String>()
        var skipped = 0
        for (id in ids.distinct()) {
            val current = batchRowReview(batchId, id)
            val effective = members[id].effectiveReviewStatus(current?.summary)
            val expected = reviewed[id]
            val changed = expected != null && current?.summary != expected
            if (
                id !in batchReservations &&
                    current != null &&
                    !changed &&
                    current.canSend &&
                    effective == MailDraftStatus.DRAFT
            ) {
                activeIds += id
            } else {
                if (
                    changed &&
                        current != null &&
                        current.canSend &&
                        effective == MailDraftStatus.DRAFT
                ) {
                    setMemberError(batchId, id, Error.ReviewChanged)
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
        if (batchReviewStreams.remove(batchId)?.also { it.job.cancel() } != null) {
            batchReviewNeedsRefresh += batchId
            clearBatchReviewStreaming(batchId)
        }
        val generation = batchReviewGeneration(batchId)
        val confirmed = activeIds.associateWith {
            reviewed[it] ?: batchRowReview(batchId, it)?.summary
        }
        if (sequential) batchReservations += activeIds
        for (id in activeIds) {
            mutable.value[id]?.let { put(id, it.copy(writing = Write.Send, error = null)) }
            if (sequential)
                updateAllBatchMemberReviews(id) { it.copy(writing = Write.Send, error = null) }
            else
                updateBatchMemberReview(batchId, id) { it.copy(writing = Write.Send, error = null) }
            cancelRead(id)
            if (!sequential) unconfirmedWrites[id] = PendingWrite.Send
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
                val byId =
                    if (sequential) null
                    else
                        service.sendBatch(activeIds).results.associateBy {
                            it.mailDraftId.lowercase()
                        }
                for ((index, id) in activeIds.withIndex()) {
                    val item =
                        if (byId != null) byId[id.lowercase()]
                        else {
                            if (
                                batchReviewGeneration(batchId) != generation ||
                                    authFailed ||
                                    rateLimited ||
                                    featureSwitches.snapshot.value[GoogleRemediation] != true
                            ) {
                                notStarted += activeIds.size - index
                                break
                            }
                            updateBatchProgress(batchId, index, activeIds.size)
                            checkpoint = GmailBatchSelection(batchId, activeIds.drop(index).toSet())
                            try {
                                sendMember(batchId, id, confirmed[id], generation)
                            } catch (error: ApiFailure) {
                                currentCoroutineContext().ensureActive()
                                authFailed =
                                    error.isWorkspaceSessionFailure() ||
                                        error.isAccessDeniedFailure()
                                report(error)
                                when {
                                    error.isMailRateLimited() ->
                                        MailDraftBatchSendResult(
                                            id,
                                            MailDraftBatchSendOutcome.RATE_LIMITED,
                                        )
                                    id !in unconfirmedWrites || error.rejectsReviewedSend() ->
                                        MailDraftBatchSendResult(
                                            id,
                                            MailDraftBatchSendOutcome.FAILED,
                                        )
                                    else -> null
                                }
                            }
                        }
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
                            setMemberError(batchId, id, Error.RateLimited)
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
                            setMemberError(batchId, id, Error.WriteRejected)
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
                            setMemberError(batchId, id, Error.SendUnconfirmed)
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
                            setMemberError(batchId, id, Error.RateLimited)
                            suppressPendingRefresh += id
                        }
                        notStarted += activeIds.size
                        rateLimited = true
                    }
                    error.isDefinitivelyRejectedMailWrite() -> {
                        authFailed =
                            error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure()
                        for (id in activeIds) {
                            unconfirmedWrites.remove(id)
                            setMemberError(batchId, id, Error.WriteRejected)
                            suppressPendingRefresh += id
                        }
                        failed += activeIds.size
                        report(error)
                        if (!authFailed) refreshIds += activeIds
                    }
                    else -> {
                        for (id in activeIds) {
                            setMemberError(batchId, id, Error.SendUnconfirmed)
                            clearedIds += id
                        }
                        awaitingConfirmation += activeIds.size
                        report(error)
                    }
                }
            } finally {
                if (sequential) {
                    batchReservations.removeAll(activeIds.toSet())
                    if (
                        batchReviewGeneration(batchId) == generation &&
                            checkpoint?.batchId == batchId
                    )
                        checkpoint = null
                }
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
                    val refreshBatchAfterSend =
                        queued == 0 && awaitingConfirmation == 0 && batchId in visibleBatches.keys
                    val needsReviewStream =
                        (refreshIds.isNotEmpty() || batchReviewNeedsRefresh.remove(batchId)) &&
                            batchId in reviewingBatches &&
                            batchId !in pausedBatches
                    if (refreshBatchAfterSend) {
                        if (needsReviewStream) batchReviewNeedsRefresh += batchId
                        refreshBatch(batchId)
                    } else if (needsReviewStream) {
                        startBatchReviewStream(batchId, force = true)
                    }
                }
            }
        }
    }

    private suspend fun submitReviewed(
        id: String,
        messageId: String,
        answer: GmailAnswer?,
    ): GmailSendResult {
        unconfirmedWrites[id] = PendingWrite.Send
        val result = service.sendReviewed(id, messageId, answer)
        // A 202 confirms that this step ended at a prompt. Only the next POST can send again.
        if (result is GmailSendResult.Approval) unconfirmedWrites.remove(id)
        return result
    }

    private suspend fun sendDirect(id: String): MailDraft {
        unconfirmedWrites[id] = PendingWrite.Send
        return service.send(id)
    }

    private suspend fun sendMember(
        batchId: String,
        id: String,
        expected: MailReviewDraft?,
        generation: Long,
    ): MailDraftBatchSendResult {
        val cached = mutable.value[id]?.draft
        val fresh = permits.withPermit { service.get(id) }
        currentCoroutineContext().ensureActive()
        val member =
            batchEntries.value[batchId]?.batch?.drafts?.firstOrNull { it.mailDraftId == id }
        if (
            batchReviewGeneration(batchId) != generation ||
                featureSwitches.snapshot.value[GoogleRemediation] != true
        )
            return MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.NOT_STARTED)
        if (
            fresh.toReviewDraft() != expected ||
                cached != null && cached != fresh ||
                member?.status != MailDraftStatus.DRAFT ||
                !Entry(fresh).canSend ||
                fresh.provider == MailDraftProvider.GMAIL && fresh.gmailMessageId.isNullOrBlank()
        ) {
            acceptRead(id, fresh)
            if (fresh.status == MailDraftStatus.DRAFT)
                setMemberError(batchId, id, Error.ReviewChanged)
            return MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.SKIPPED)
        }
        val result =
            if (fresh.provider == MailDraftProvider.GMAIL) reviewedSend.send(id, fresh, batchId)
            else sendDirect(id)
        val outcome =
            when (result?.status) {
                null ->
                    if (batchReviewGeneration(batchId) != generation)
                        MailDraftBatchSendOutcome.NOT_STARTED
                    else MailDraftBatchSendOutcome.SKIPPED
                MailDraftStatus.SENT -> MailDraftBatchSendOutcome.SENT
                MailDraftStatus.QUEUED -> MailDraftBatchSendOutcome.QUEUED
                MailDraftStatus.DELETED -> MailDraftBatchSendOutcome.DELETED
                MailDraftStatus.DRAFT -> {
                    if (!result.needsReconnect && result != fresh) {
                        unconfirmedWrites.remove(id)
                        acceptRead(id, result)
                        setMemberError(batchId, id, Error.ReviewChanged)
                        MailDraftBatchSendOutcome.SKIPPED
                    } else MailDraftBatchSendOutcome.SENDING
                }
                MailDraftStatus.SENDING -> MailDraftBatchSendOutcome.SENDING
            }
        return MailDraftBatchSendResult(id, outcome, result)
    }

    internal fun discardBatch(
        batchId: String,
        ids: List<String>,
        reviewed: Map<String, MailReviewDraft> = emptyMap(),
    ) {
        if (ids.isEmpty() || mutableBatchActions.value[batchId]?.busy == true) return
        val members =
            batchEntries.value[batchId]?.batch?.drafts?.associateBy { it.mailDraftId }.orEmpty()
        val activeIds = mutableListOf<String>()
        val clearedIds = linkedSetOf<String>()
        var skipped = 0
        for (id in ids.distinct()) {
            val current = batchRowReview(batchId, id)
            val effective = members[id].effectiveReviewStatus(current?.summary)
            val expected = reviewed[id]
            val changed = expected != null && current?.summary != expected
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
                    setMemberError(batchId, id, Error.ReviewChanged)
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
        if (batchReviewStreams.remove(batchId)?.also { it.job.cancel() } != null) {
            batchReviewNeedsRefresh += batchId
            clearBatchReviewStreaming(batchId)
        }
        for (id in activeIds) {
            mutable.value[id]?.let { put(id, it.copy(writing = Write.Delete, error = null)) }
            updateBatchMemberReview(batchId, id) { it.copy(writing = Write.Delete, error = null) }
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
                    val current = batchRowReview(batchId, id)
                    val member =
                        batchEntries.value[batchId]?.batch?.drafts?.firstOrNull {
                            it.mailDraftId == id
                        }
                    val summary = current?.summary
                    val effective = member.effectiveReviewStatus(summary)
                    if (
                        current == null ||
                            summary == null ||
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
                        if (summary.provider == MailDraftProvider.OUTLOOK) {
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
                                        error.isAccessDeniedFailure() -> {
                                        authStopped = true
                                        allowPendingRefresh = false
                                        stopLoop = true
                                    }
                                }
                            }
                        } else {
                            unconfirmedWrites.remove(id)
                            val loadedDraft = mutable.value[id]?.draft
                            if (loadedDraft != null) {
                                acceptRead(
                                    id,
                                    loadedDraft.copy(
                                        status = MailDraftStatus.DELETED,
                                        detailAvailable = false,
                                    ),
                                )
                            } else {
                                applyBatchMemberStatus(id, MailDraftStatus.DELETED)
                            }
                            allowPendingRefresh = false
                            discarded++
                            clearedIds += id
                        }
                    } catch (error: ApiFailure) {
                        currentCoroutineContext().ensureActive()
                        when {
                            error.isMailRateLimited() -> {
                                unconfirmedWrites.remove(id)
                                setMemberError(batchId, id, Error.RateLimited)
                                allowPendingRefresh = false
                                notStarted++
                                rateLimited = true
                                stopLoop = true
                            }
                            error.isWorkspaceSessionFailure() || error.isAccessDeniedFailure() -> {
                                unconfirmedWrites.remove(id)
                                setMemberError(batchId, id, Error.WriteRejected)
                                allowPendingRefresh = false
                                failed++
                                authStopped = true
                                report(error)
                                stopLoop = true
                            }
                            error.isDefinitivelyRejectedMailWrite() -> {
                                unconfirmedWrites.remove(id)
                                setMemberError(batchId, id, Error.WriteRejected)
                                allowPendingRefresh = false
                                failed++
                                refreshIds += id
                            }
                            else -> {
                                setMemberError(batchId, id, Error.DeleteUnconfirmed)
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
                    val needsReviewStream =
                        (refreshIds.isNotEmpty() || batchReviewNeedsRefresh.remove(batchId)) &&
                            batchId in reviewingBatches &&
                            batchId !in pausedBatches
                    if (batchId in visibleBatches.keys) {
                        if (needsReviewStream) batchReviewNeedsRefresh += batchId
                        refreshBatch(batchId)
                    } else if (needsReviewStream) {
                        startBatchReviewStream(batchId, force = true)
                    }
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
            if (batchId !in reviewingBatches) {
                mutableBatchMemberReviews.update { if (batchId in it) it - batchId else it }
            }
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
        updateAllBatchMemberReviews(id) {
            it.copy(writing = null, error = unconfirmed?.unconfirmedError ?: it.error)
        }
        pruneBatchReviewSelections()
        if (drafts.takePending(id) && allowPendingRefresh) refresh(id)
    }

    private fun mutate(id: String, reviewed: MailDraft, sending: Boolean) {
        val current = mutable.value[id] ?: return
        val allowed = if (sending) current.canSend else current.canDelete
        if (
            current.draft != reviewed ||
                !allowed ||
                id in mutableRetrying.value ||
                id in batchReservations
        )
            return
        if (sending) openSends += id
        val writing = if (sending) Write.Send else Write.Delete
        put(id, current.copy(writing = writing, error = null))
        updateAllBatchMemberReviews(id) { it.copy(writing = writing, error = null) }
        cancelRead(id)
        scope.launch {
            var gmailReview = false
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
                    ) {
                        put(id, Entry(fresh, Error.ReviewChanged, writing = writing))
                        updateAllBatchMemberReviews(id) { it.copy(error = Error.ReviewChanged) }
                    }
                    return@launch
                }
                if (sending) {
                    gmailReview =
                        fresh.provider == MailDraftProvider.GMAIL &&
                            (featureSwitches.snapshot.value[GoogleRemediation]
                                ?: (GoogleRemediation in featureSwitches.read()))
                    if (gmailReview && id !in openSends) return@launch
                    if (gmailReview && fresh.gmailMessageId.isNullOrBlank()) {
                        put(id, Entry(fresh, Error.ReviewChanged, writing = writing))
                        return@launch
                    }
                    val result =
                        if (gmailReview) reviewedSend.send(id, fresh, null) else sendDirect(id)
                    if (result == null) {
                        unconfirmedWrites.remove(id)
                        return@launch
                    }
                    if (
                        gmailReview &&
                            result.status == MailDraftStatus.DRAFT &&
                            result != fresh &&
                            !result.needsReconnect
                    ) {
                        unconfirmedWrites.remove(id)
                        acceptRead(id, result)
                        put(id, Entry(result, Error.ReviewChanged, writing = writing))
                        return@launch
                    }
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
                if (gmailReview && id !in unconfirmedWrites) {
                    currentCoroutineContext().ensureActive()
                    readFailure(id, error)
                    return@launch
                }
                val latest = mutable.value[id] ?: current
                val temporaryFailure =
                    when {
                        error.isMailRateLimited() -> Error.RateLimited
                        sending && error.isMailSendTemporarilyRejected() ->
                            Error.SendTemporarilyRejected
                        else -> null
                    }
                if (
                    temporaryFailure != null ||
                        (if (gmailReview) error.rejectsReviewedSend()
                        else error.isDefinitivelyRejectedMailWrite())
                ) {
                    unconfirmedWrites.remove(id)
                }
                val message =
                    unconfirmedWrites[id]?.unconfirmedError
                        ?: temporaryFailure
                        ?: Error.WriteRejected
                val sessionFailure = error.isWorkspaceSessionFailure()
                val clearCached = sessionFailure || error.isAccessDeniedFailure()
                val forbidden = !sessionFailure && clearCached
                if (clearCached) drafts.clearPending(id)
                put(
                    id,
                    latest.copy(
                        draft = latest.draft.takeUnless { clearCached },
                        error = message,
                        unavailable = latest.unavailable || forbidden,
                    ),
                )
                updateAllBatchMemberReviews(id) {
                    it.copy(
                        summary = it.summary.takeUnless { clearCached },
                        unavailable = it.unavailable || forbidden,
                        error = message,
                    )
                }
                report(error)
                // A confirmed temporary provider failure doesn't need its own readback.
                if (temporaryFailure == null && !clearCached) drafts.requestPending(id)
            } finally {
                openSends.remove(id)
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

private fun ApiFailure.isGmailDraftReadTimeout(): Boolean =
    this is ApiFailure.Http && status == 409 && code == "GMAIL_DRAFT_READ_TIMEOUT"

private fun ApiFailure.isMailRateLimited(): Boolean =
    this is ApiFailure.Http &&
        (status == 429 || (code == "MAIL_RATE_LIMITED" && (status == 400 || status == 409)))

private fun ApiFailure.isMailSendTemporarilyRejected(): Boolean =
    this is ApiFailure.Http && status == 400 && code == "MAIL_SEND_TEMPORARILY_REJECTED"

private fun ApiFailure.rejectsReviewedSend(): Boolean =
    this is ApiFailure.Http && status in setOf(400, 401, 403, 404) || isWorkspaceSessionFailure()

private fun ApiFailure.isDefinitivelyRejectedMailWrite(): Boolean =
    definitivelyRejectedWrite() || this is ApiFailure.Http && status == 409
