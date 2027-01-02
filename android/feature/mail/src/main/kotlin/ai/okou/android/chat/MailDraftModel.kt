package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isAuthorizationLostFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import java.io.File
import java.util.EnumSet
import java.util.Locale
import java.util.UUID
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okio.Buffer

private const val GoogleRemediation = "_googleOAuthRemediation"
private const val RecentBatchMissLimit = 64

/**
 * Host hook coordinating exclusive connector-authorization overlay ownership for mail reconnects.
 */
interface MailReconnectHost {
    data class Event(val authorizedSlug: String?, val authorizedConnectionId: String?)

    val events: Flow<Event>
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

sealed class MailBatchDialog(
    val action: MailDraftModel.Write,
    val ids: List<String>,
    val moveToTrash: Boolean,
    val hasGmailReview: Boolean,
) {
    class Confirmation(
        action: MailDraftModel.Write,
        val drafts: List<Pair<String, MailReviewDraft>>,
    ) :
        MailBatchDialog(
            action,
            drafts.map { it.first },
            drafts.all { it.second.gmailReview == GmailReviewState.READY },
            drafts.any { it.second.gmailReview != null },
        ) {
        internal val reviewed = drafts.toMap()
    }

    // Keep the disabled dialog's wording, never its recipients or subjects.
    class Unavailable(previous: Confirmation) :
        MailBatchDialog(
            previous.action,
            previous.ids,
            previous.moveToTrash,
            previous.hasGmailReview,
        )
}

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
                accessLoss = MailDraftModel.AccessLoss.Draft.takeIf { detail.unavailable },
                error =
                    detail.error.takeUnless {
                        it == MailDraftModel.Error.GmailReadTimeout ||
                            it == MailDraftModel.Error.ReadFailed
                    },
                writing = detail.writing,
            )
        else -> null
    }

private enum class ReviewOverlap {
    HeaderAfterDetail,
    DetailAfterHeader,
}

private fun MailReviewDraft.supersedesHeader(header: MailReviewDraft): Boolean {
    if (status != header.status || header.needsReconnect) return false
    if (status.isTerminal) {
        // Final content is stable. A new bounce or the first available preview can still arrive.
        if (!header.bounces.isNullOrEmpty() && header.bounces != bounces) return false
        return needsReconnect ||
            (gmailMessageId == header.gmailMessageId &&
                (detailAvailable || !header.detailAvailable))
    }

    // Approval for a header-only read is independent of a one-time grant for the full message.
    return gmailMessageId != null &&
        gmailMessageId == header.gmailMessageId &&
        gmailReview == GmailReviewState.READY &&
        header.gmailReview == GmailReviewState.APPROVAL
}

// Overlapping reads have no shared revision, so compare the same fields in either order.
private fun MailDraftModel.BatchMemberReview?.needsDetailRecheck(
    incoming: MailReviewDraft,
    overlap: ReviewOverlap?,
): Boolean {
    if (this == null || incoming.status.isTerminal) return false
    // A later send can supersede a check, but another draft header cannot.
    if (overlap != ReviewOverlap.DetailAfterHeader && recheck == MailDraftModel.Recheck.Detail) {
        return !incoming.status.isInFlight
    }
    return overlap != null && summary?.status == MailDraftStatus.DRAFT && summary != incoming
}

internal fun MailDraftBatchMember?.canWriteBatchMember(
    review: MailDraftModel.BatchMemberReview?,
    action: MailDraftModel.Write,
    expected: MailReviewDraft? = null,
    allowActiveWrite: Boolean = false,
): Boolean {
    if (this == null || !isAvailable || review == null) return false
    if (expected != null && review.summary != expected) return false
    val allowed =
        when (action) {
            MailDraftModel.Write.Send ->
                if (allowActiveWrite) {
                    review.showWriteActions && review.summary?.hasRecipients() == true
                } else {
                    review.canSend
                }
            MailDraftModel.Write.Delete ->
                if (allowActiveWrite) review.showWriteActions else review.canDelete
        }
    return allowed && effectiveReviewStatus(review.summary) == MailDraftStatus.DRAFT
}

private val MailDraftModel.Error?.isUnconfirmed: Boolean
    get() =
        this == MailDraftModel.Error.SendUnconfirmed ||
            this == MailDraftModel.Error.DeleteUnconfirmed

internal fun MailDraftBatchMember?.canRetainBatchSelection(
    review: MailDraftModel.BatchMemberReview?,
): Boolean {
    if (this == null || !isAvailable) return false
    if (review?.summary == null) {
        return review?.unavailable != true &&
            review?.failed != true &&
            !review?.error.isUnconfirmed &&
            effectiveReviewStatus(null) == MailDraftStatus.DRAFT
    }
    return canWriteBatchMember(review, MailDraftModel.Write.Send, allowActiveWrite = true)
}

internal fun List<MailDraftBatchMember>.selectedBatchDrafts(
    selectedIds: Set<String>,
    memberReview: (String) -> MailDraftModel.BatchMemberReview?,
): List<Pair<String, MailReviewDraft>> {
    if (selectedIds.isEmpty()) return emptyList()
    return mapNotNull { member ->
        val id = member.mailDraftId
        if (id !in selectedIds) return@mapNotNull null
        val review = memberReview(id) ?: return@mapNotNull null
        // Both footer actions use the same ready checkboxes in batch order.
        if (!member.canWriteBatchMember(review, MailDraftModel.Write.Send)) return@mapNotNull null
        review.summary?.let { id to it }
    }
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

    enum class Write {
        Send,
        Delete,
    }

    private enum class BatchOutcome(val clearSelection: Boolean = true) {
        Sent,
        Queued,
        Deleted,
        Discarded,
        Failed(false),
        Unconfirmed,
        NotStarted(false),
        Skipped,
    }

    // A detail read can lose authorization while another member awaits approval.
    private inner class BatchReservation(val id: String) {
        private val denialVersion = featureSwitches.snapshot.value.denialVersion

        fun canReviewGmail(action: Write): Boolean {
            val switches = featureSwitches.snapshot.value
            if (switches.denialVersion != denialVersion) return false
            // The draft itself can require trash approval before any switch read.
            return when (action) {
                Write.Send -> switches[GoogleRemediation] == true
                Write.Delete -> switches[GoogleRemediation] != false
            }
        }

        var authorizationLost = false
            private set

        fun recordFailure(error: ApiFailure) {
            if (error.isAuthorizationLostFailure()) authorizationLost = true
        }
    }

    private class WriteAttempt(val action: Write, val batch: BatchReservation?) {
        val batchId = batch?.id

        var approved = true
        var readInvalidated = false
        var approvedElsewhere = false
        var outlookDeleteAcknowledged = false
        val unconfirmedError: Error
            get() = if (action == Write.Send) Error.SendUnconfirmed else Error.DeleteUnconfirmed

        var observedStatus: MailDraftStatus? = null
        var receipt = BatchOutcome.NotStarted

        // A read can settle this attempt before its response or while the next draft is pending.
        val batchOutcome: BatchOutcome
            get() {
                if (receipt != BatchOutcome.Unconfirmed && receipt != BatchOutcome.Queued)
                    return receipt
                return when (observedStatus) {
                    MailDraftStatus.SENT ->
                        if (action == Write.Send) BatchOutcome.Sent else BatchOutcome.Skipped
                    MailDraftStatus.QUEUED -> BatchOutcome.Queued
                    MailDraftStatus.DELETED ->
                        if (action == Write.Send) BatchOutcome.Deleted else BatchOutcome.Discarded
                    MailDraftStatus.DRAFT -> BatchOutcome.Failed
                    MailDraftStatus.SENDING,
                    null -> receipt
                }
            }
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
                !error.isUnconfirmed &&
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

    enum class AccessLoss {
        Draft,
        Batch,
    }

    enum class Recheck {
        Summary,
        Detail,
    }

    data class BatchMemberReview(
        val summary: MailReviewDraft? = null,
        val accessLoss: AccessLoss? = null,
        val failed: Boolean = false,
        val recheck: Recheck? = null,
        val error: Error? = null,
        val writing: Write? = null,
    ) {
        val unavailable: Boolean
            get() = accessLoss != null

        val rechecking: Boolean
            get() = recheck != null

        val busy: Boolean
            get() = writing != null

        val showWriteActions: Boolean
            get() =
                !error.isUnconfirmed &&
                    !unavailable &&
                    !failed &&
                    !rechecking &&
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
        private val reviewedSendIds: List<String> = emptyList(),
        internal val resumeUntil: TimeMark? = null,
    ) {
        val busy: Boolean
            get() = active != null

        internal fun remainingSelection(selectedIds: Set<String>): Set<String> =
            reviewedSendIds.asSequence().drop(completed).filter { it in selectedIds }.toSet()
    }

    data class BatchReviewState(
        val selectedDraftId: String? = null,
        val filter: MailBatchFilter = MailBatchFilter.All,
        val requestedPage: Int = 0,
        val selectedIds: Set<String> = emptySet(),
        val openedBatch: Boolean = false,
        val dialog: MailBatchDialog? = null,
        val checkingGmailReview: Boolean = false,
        val gmailReviewCheckFailed: Boolean = false,
    )

    // A replacement dialog can show the same draft after access is restored.
    class DraftConfirmation(val draft: MailDraft, val action: Write)

    data class DraftReviewState(
        val confirmation: DraftConfirmation? = null,
        val attachmentPreview: MailDraftAttachment? = null,
    )

    private class BatchReviewStream(val job: Job) {
        var refreshPending = false
        val verifiedDetails = mutableSetOf<String>()
        val writesAcknowledgedDuringStream = mutableSetOf<String>()
        val outlookDeletes = mutableSetOf<String>()

        private enum class Member {
            Delivered,
            Invalidated,
        }

        private val members = mutableMapOf<String, Member>()
        val settledLowercase: Set<String>
            get() = members.keys

        fun invalidate(id: String) {
            members[id.lowercase()] = Member.Invalidated
        }

        // Repeated items are valid until a read confirms this member is unavailable.
        fun accept(id: String): Boolean =
            members.getOrPut(id.lowercase()) { Member.Delivered } == Member.Delivered
    }

    private class BatchMemberIndex(
        val drafts: List<MailDraftBatchMember>,
        private val indexById: Map<String, Int>,
        private val firstIndexByLowercaseId: Map<String, Int>,
    ) {
        fun resolveId(rawId: String): String? {
            val index =
                firstIndexByLowercaseId[rawId]
                    ?: firstIndexByLowercaseId[rawId.lowercase(Locale.ROOT)]
                    ?: return null
            return drafts[index].mailDraftId
        }

        fun indexOf(id: String): Int? = indexById[id]

        fun memberOf(id: String): MailDraftBatchMember? = indexById[id]?.let(drafts::get)

        fun withUpdatedDrafts(nextDrafts: List<MailDraftBatchMember>): BatchMemberIndex =
            BatchMemberIndex(nextDrafts, indexById, firstIndexByLowercaseId)

        companion object {
            fun build(drafts: List<MailDraftBatchMember>): BatchMemberIndex {
                val capacity = (drafts.size * 4) / 3 + 1
                val exact = HashMap<String, Int>(capacity)
                var lower: HashMap<String, Int>? = null
                for (i in drafts.indices) {
                    val id = drafts[i].mailDraftId
                    exact.putIfAbsent(id, i)
                    val lowerId = id.lowercase(Locale.ROOT)
                    if (lower == null && lowerId != id) {
                        lower = HashMap(capacity)
                        for (j in 0 until i) {
                            lower.putIfAbsent(drafts[j].mailDraftId.lowercase(Locale.ROOT), j)
                        }
                    }
                    lower?.putIfAbsent(lowerId, i)
                }
                return BatchMemberIndex(drafts, exact, lower ?: exact)
            }
        }
    }

    data class Reconnect(
        val draftId: String,
        val slug: String,
        val connectionId: String?,
        val presented: Boolean = true,
    )

    // A pending reconnect owns the connector until release, even while its sheet is hidden.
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
        MutableStateFlow<Map<String, BatchMemberReviewMap>>(emptyMap())
    internal val batchMemberReviews = mutableBatchMemberReviews.asStateFlow()
    private val mutableBatchReviewStreaming = MutableStateFlow<Set<String>>(emptySet())
    internal val batchReviewStreaming = mutableBatchReviewStreaming.asStateFlow()
    private val mutableBatchActions = MutableStateFlow<Map<String, BatchActionState>>(emptyMap())
    internal val batchActions = mutableBatchActions.asStateFlow()
    private val mutableBatchReviews = MutableStateFlow<Map<String, BatchReviewState>>(emptyMap())
    val batchReviews = mutableBatchReviews.asStateFlow()
    private val mutableDraftReviews = MutableStateFlow<Map<String, DraftReviewState>>(emptyMap())
    val draftReviews = mutableDraftReviews.asStateFlow()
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
    private val draftReads = mutableMapOf<String, DraftRead>()
    private val batchReads = mutableMapOf<String, BatchRead>()
    private val batchIndexes = mutableMapOf<String, BatchMemberIndex>()
    private val batchReviewStreams = mutableMapOf<String, BatchReviewStream>()
    private val batchReviewStarted = mutableSetOf<String>()
    private val batchReviewNeedsRefresh = mutableSetOf<String>()
    private val reviewingBatches = mutableSetOf<String>()
    private val batchReviewGenerations = mutableMapOf<String, Long>()

    private class GmailRead(val draft: MailDraft, val job: Job)

    private val reviewedSend = GmailReviewedSend(service::get, ::submitReviewed)
    private var gmailDenialVersion = featureSwitches.snapshot.value.denialVersion
    internal val gmailReviews = reviewedSend.reviews
    private val gmailReads = mutableMapOf<String, GmailRead>()
    private val openReviews = mutableSetOf<String>()
    // A batch can own a draft before its detail or a second batch's summary has loaded.
    private val activeWrites = mutableMapOf<String, WriteAttempt>()
    // Releasing a reservation does not end an uncertain write. Keep its identity for readback.
    private val unconfirmedWrites = mutableMapOf<String, WriteAttempt>()

    // Keep one interrupted review in the normal selection pruning path, without its dialog.
    private class InterruptedReview(val batchId: String, val expires: TimeMark)

    private var interruptedReview: InterruptedReview? = null

    private fun forgetInterruptedReview() {
        val saved = interruptedReview ?: return
        interruptedReview = null
        mutableBatchReviews.update { it - saved.batchId }
    }

    internal fun chooseGmail(review: GmailReview, choice: GmailChoice) {
        if (featureSwitches.snapshot.value.denialVersion != gmailDenialVersion) return
        reviewedSend.choose(review, choice)
    }

    private var nextBatchResultId = 0L

    init {
        if (reconnectHost != null) {
            scope.launch {
                reconnectHost.events.collect { event ->
                    val pending = reconnecting.value ?: return@collect
                    val verified =
                        event.authorizedSlug != null &&
                            event.authorizedSlug == pending.slug &&
                            (pending.connectionId == null ||
                                event.authorizedConnectionId == pending.connectionId)
                    if (verified) {
                        clearReconnect(reconnectHost)
                        onDraftChanged(pending.draftId)
                    } else if (!pending.presented) {
                        closeReconnect(pending.draftId)
                    }
                }
            }
        }
        scope.launch {
            featureSwitches.snapshot
                .map { it.denialVersion to it[GoogleRemediation] }
                .distinctUntilChanged()
                .collect { (denialVersion, enabled) ->
                    if (denialVersion != gmailDenialVersion || enabled == false) {
                        gmailDenialVersion = denialVersion
                        cancelAllGmailReads()
                        reviewedSend.stop()
                        forgetInterruptedReview()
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
        for (id in visibleBatches.keys) {
            val batch = batchEntries.value[id]?.batch
            val members = batch?.drafts.orEmpty()
            val matchesBatch =
                when {
                    changes.resync -> true
                    batch != null && changes.mailConnectorSlugs.isEmpty() -> {
                        val index = batchIndexFor(id, batch)
                        changes.mailDraftIds.any { index.indexOf(it) != null }
                    }
                    else ->
                        members.any {
                            it.mailDraftId in changes.mailDraftIds ||
                                it.provider?.connectorSlug?.let { slug ->
                                    slug in changes.mailConnectorSlugs
                                } == true
                        }
                }
            if (matchesBatch) {
                if (id in reviewingBatches && id !in pausedBatches && !isBatchUnavailable(id)) {
                    batchReviewNeedsRefresh += id
                }
                refreshBatch(id)
            } else if (members.isEmpty()) {
                // The first summary will tell us which changes belong to this batch.
                batchReads[id]?.changedDraftIds?.addAll(changes.mailDraftIds)
            }
        }
        // After Back the batch may be the only observer of a conflicting draft.
        for (id in drafts.visibleKeys + draftReads.keys) {
            val provider = mutable.value[id]?.draft?.provider?.connectorSlug
            val changed =
                id in changes.mailDraftIds ||
                    provider != null && provider in changes.mailConnectorSlugs
            if (provider == null && changes.mailConnectorSlugs.isNotEmpty()) {
                // The first detail response will tell us which provider owns this draft.
                draftReads[id]?.observeConnectorChanges(changes.mailConnectorSlugs)
            }
            if (changed) onDraftChanged(id)
            else if (changes.resync) refresh(id, DraftRefresh.Passive)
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

    fun dismissReconnectSheet(draftId: String) {
        if (closeReconnect(draftId)) refresh(draftId, DraftRefresh.Passive)
    }

    internal fun closeReconnect(draftId: String): Boolean {
        if (reconnecting.value?.draftId != draftId) return true
        val host = checkNotNull(reconnectHost)
        if (!host.canDismiss) {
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

    internal suspend fun part(id: String, partId: String, maxBytes: Long): Buffer =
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

    fun isBatchUnavailable(id: String): Boolean =
        id in batchMisses.value || batchEntries.value[id]?.unavailable == true

    private fun currentBatchIndex(batchId: String): BatchMemberIndex? =
        if (isBatchUnavailable(batchId)) null else batchIndex(batchId)

    private fun currentBatchMember(batchId: String, draftId: String): MailDraftBatchMember? =
        currentBatchIndex(batchId)?.memberOf(draftId)

    private fun approvedBatchMember(batchId: String, id: String): MailDraftBatchMember? {
        val write = activeWrites[id] ?: return null
        return if (write.approved && write.batchId == batchId) currentBatchMember(batchId, id)
        else null
    }

    fun activateBatch(id: String, reviewing: Boolean = false) {
        if (reviewing) {
            val saved = interruptedReview
            if (reviewingBatches.add(id) && saved?.batchId == id) {
                if (
                    saved.expires.hasPassedNow() ||
                        featureSwitches.snapshot.value[GoogleRemediation] != true
                )
                    forgetInterruptedReview()
                else interruptedReview = null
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
        if (id in resumedBatches) return
        if (id in visibleBatches) pausedBatches += id
        batchReads[id]?.request?.cancel(keepScheduledRetry = true)
        cancelBatchReviewStream(id)
    }

    fun deactivateBatch(id: String) {
        visibleBatches.leave(id)
        if (id in visibleBatches) return
        pausedBatches.remove(id)
        batchReads[id]?.request?.cancel()
        cancelBatchReviewStream(id)
        releaseInactiveBatch(id)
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
            else it.copy(filter = filter, requestedPage = 0, gmailReviewCheckFailed = false)
        }
    }

    internal fun setBatchPage(batchId: String, page: Int) {
        val bounded = page.coerceAtLeast(0)
        updateBatchReview(batchId) {
            if (it.requestedPage == bounded) it else it.copy(requestedPage = bounded)
        }
    }

    fun toggleBatchSelection(batchId: String, draftId: String, checked: Boolean) =
        toggleBatchSelectAll(batchId, listOf(draftId), checked)

    internal fun toggleBatchSelectAll(
        batchId: String,
        targetIds: Collection<String>,
        selectAll: Boolean,
    ) {
        if (batchId !in reviewingBatches || mutableBatchActions.value[batchId]?.busy == true) return
        if (selectAll) {
            // A checkbox tap can arrive after a refresh removed the row's eligibility.
            val index = currentBatchIndex(batchId) ?: return
            for (id in targetIds) {
                val row = batchRowReview(batchId, id)
                if (!index.memberOf(id).canWriteBatchMember(row, Write.Send)) return
            }
        }
        clearBatchActionResult(batchId)
        updateExistingBatchReview(batchId) {
            val next =
                if (selectAll) it.selectedIds + targetIds else it.selectedIds - targetIds.toSet()
            if (it.checkingGmailReview || next == it.selectedIds) it
            else it.copy(selectedIds = next, dialog = null, gmailReviewCheckFailed = false)
        }
    }

    private fun BatchReviewState.currentSelection(
        batchId: String,
    ): List<Pair<String, MailReviewDraft>> {
        if (
            checkingGmailReview ||
                mutableBatchActions.value[batchId]?.busy == true ||
                isBatchUnavailable(batchId)
        )
            return emptyList()
        val members = batchEntries.value[batchId]?.batch?.drafts ?: return emptyList()
        return members.selectedBatchDrafts(selectedIds) { batchRowReview(batchId, it) }
    }

    internal fun openBatchConfirmation(
        batchId: String,
        action: Write,
        displayed: List<Pair<String, MailReviewDraft>>,
    ) {
        if (batchId !in reviewingBatches || displayed.isEmpty()) return
        mutableBatchReviews.update { reviews ->
            val review = reviews[batchId] ?: return
            if (review.dialog != null) return
            val selected = review.currentSelection(batchId)
            if (selected != displayed) return
            val dialog = MailBatchDialog.Confirmation(action, selected)
            reviews + (batchId to review.copy(dialog = dialog, gmailReviewCheckFailed = false))
        }
        clearBatchActionResult(batchId)
    }

    internal fun dismissBatchConfirmation(batchId: String, dialog: MailBatchDialog) {
        updateExistingBatchReview(batchId) {
            if (it.checkingGmailReview || it.dialog !== dialog) it else it.copy(dialog = null)
        }
    }

    internal fun confirmBatch(batchId: String, dialog: MailBatchDialog) {
        val current = mutableBatchReviews.value[batchId] ?: return
        if (dialog !is MailBatchDialog.Confirmation || dialog !== current.dialog) return
        if (dialog.drafts != current.currentSelection(batchId)) return

        // From here on the confirmed scope is fixed. Writes recheck each reviewed draft.
        val confirmationIds = dialog.ids
        val reviewedSnapshot = dialog.reviewed
        val checkGmail =
            dialog.action == Write.Send &&
                reviewedSnapshot.values.any { it.provider == MailDraftProvider.GMAIL }
        if (!checkGmail) {
            updateExistingBatchReview(batchId) { it.copy(dialog = null) }
            when (dialog.action) {
                Write.Send -> sendBatch(batchId, confirmationIds, reviewedSnapshot)
                Write.Delete -> discardBatch(batchId, confirmationIds, reviewedSnapshot)
            }
            return
        }
        val generation = batchReviewGeneration(batchId)
        // Policy lookup can suspend. Keep the same reservations through dispatch.
        val reservation = BatchReservation(batchId)
        beginWrites(confirmationIds, Write.Send, reservation)
        updateBatchReview(batchId) {
            it.copy(checkingGmailReview = true, gmailReviewCheckFailed = false)
        }
        scope.launch {
            var failed = false
            try {
                val reviewedGmail = GoogleRemediation in featureSwitches.read()
                currentCoroutineContext().ensureActive()
                if (batchReviewGeneration(batchId) != generation) return@launch
                updateExistingBatchReview(batchId) {
                    it.copy(dialog = null, checkingGmailReview = false)
                }
                val writes =
                    prepareBatchWrites(
                        reservation,
                        confirmationIds,
                        reviewedSnapshot,
                        Write.Send,
                        afterPolicyCheck = true,
                    ) ?: return@launch
                sendReservedBatch(writes, reviewedSnapshot, reviewedGmail)
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                failed = true
                report(error)
            } finally {
                if (
                    batchReviewGeneration(batchId) == generation &&
                        mutableBatchReviews.value[batchId]?.checkingGmailReview == true
                ) {
                    updateExistingBatchReview(batchId) {
                        it.copy(
                            dialog = null,
                            checkingGmailReview = false,
                            gmailReviewCheckFailed = failed,
                        )
                    }
                    for (id in confirmationIds) finishWrite(id)
                    releaseInactiveBatch(batchId)
                }
            }
        }
    }

    private fun retainRemainingSelection(batchId: String, selectedIds: Set<String>) {
        val action = mutableBatchActions.value[batchId]
        val expires = action?.resumeUntil
        if (expires != null && featureSwitches.snapshot.value[GoogleRemediation] == true) {
            val remaining = action.remainingSelection(selectedIds)
            if (remaining.isNotEmpty()) {
                forgetInterruptedReview()
                interruptedReview = InterruptedReview(batchId, expires)
                updateBatchReview(batchId) { BatchReviewState(selectedIds = remaining) }
                return
            }
        }
        mutableBatchReviews.update { it - batchId }
    }

    fun closeBatchReview(batchId: String) {
        if (interruptedReview?.batchId == batchId) return
        val previous = mutableBatchReviews.value[batchId]
        // Completing a pending choice can immediately resume the batch on the main thread.
        batchReviewGenerations[batchId] = batchReviewGeneration(batchId) + 1L
        reviewingBatches.remove(batchId)
        retainRemainingSelection(batchId, previous?.selectedIds.orEmpty())
        reviewedSend.close(batchId = batchId)
        batchReviewNeedsRefresh.remove(batchId)
        cancelBatchReviewStream(batchId)
        previous?.selectedDraftId?.let(::closeDraftReview)
        if (mutableBatchActions.value[batchId]?.busy != true) {
            mutableBatchMemberReviews.update { if (batchId in it) it - batchId else it }
        }
        clearBatchActionResult(batchId)
        if (previous?.checkingGmailReview == true) {
            // A refresh may have dismissed the dialog before the policy request completed.
            for (id in activeWrites.filterValues { it.batchId == batchId }.keys) finishWrite(id)
        }
        releaseInactiveBatch(batchId)
    }

    // A tap queued before the controls were disabled must still respect the batch check.
    private fun detailForAction(id: String) = mutable.value[id]?.takeUnless { isRechecking(id) }

    internal fun openDraftConfirmation(id: String, draft: MailDraft, action: Write) {
        val entry = detailForAction(id) ?: return
        if (entry.draft != draft || !(if (action == Write.Send) entry.canSend else entry.canDelete))
            return
        updateDraftReview(id) { it.copy(confirmation = DraftConfirmation(draft, action)) }
    }

    internal fun answerDraftConfirmation(
        id: String,
        dialog: DraftConfirmation,
        confirmed: Boolean,
    ) {
        if (mutableDraftReviews.value[id]?.confirmation !== dialog) return
        dismissDraftConfirmation(id)
        if (confirmed) mutate(id, dialog.draft, sending = dialog.action == Write.Send)
    }

    private fun dismissDraftConfirmation(id: String) {
        updateExistingDraftReview(id) { it.copy(confirmation = null) }
    }

    internal fun openAttachmentPreview(id: String, attachment: MailDraftAttachment) {
        val draft = mutable.value[id]?.draft ?: return
        if (!draft.canPreview(attachment)) return
        updateDraftReview(id) { it.copy(attachmentPreview = attachment) }
    }

    internal fun closeAttachmentPreview(id: String) {
        updateExistingDraftReview(id) { it.copy(attachmentPreview = null) }
    }

    fun closeDraftReview(id: String) {
        openReviews.remove(id)
        cancelGmailRead(id)
        reviewedSend.close(id)
        clearDraftReviewState(id)
    }

    private fun clearDraftReviewState(id: String) {
        mutableDraftReviews.update { if (id in it) it - id else it }
    }

    private fun removeDraftFromBatchSelections(id: String, summaryBatchId: String?) {
        mutableBatchReviews.update { reviews ->
            reviews.mapValues { (batchId, review) ->
                val dialog = review.dialog
                val dismiss =
                    dialog != null &&
                        id in dialog.ids &&
                        !(batchId == summaryBatchId && dialog is MailBatchDialog.Unavailable)
                if (!dismiss && id !in review.selectedIds) review
                else
                    review.copy(
                        selectedIds = review.selectedIds - id,
                        dialog = dialog.takeUnless { dismiss },
                    )
            }
        }
    }

    fun closeAllDraftReviews() {
        openReviews.clear()
        cancelAllGmailReads()
        reviewedSend.close()
        if (mutableDraftReviews.value.isNotEmpty()) mutableDraftReviews.value = emptyMap()
    }

    private fun updateDraftReview(id: String, change: (DraftReviewState) -> DraftReviewState) {
        mutableDraftReviews.update { reviews ->
            val current = reviews[id] ?: DraftReviewState()
            val next = change(current)
            if (next.confirmation == null && next.attachmentPreview == null) {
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
            if (next.confirmation == null && next.attachmentPreview == null) reviews - id
            else if (next == current) reviews else reviews + (id to next)
        }
    }

    private fun MailDraft.canPreview(attachment: MailDraftAttachment): Boolean =
        detailAvailable &&
            !needsReconnect &&
            status != MailDraftStatus.DELETED &&
            attachment in attachments

    private fun reconcileDraftReview(id: String) {
        val current = mutableDraftReviews.value[id] ?: return
        val attachment = current.attachmentPreview ?: return
        val entry = mutable.value[id]
        val draft = entry?.draft
        val memberUnavailable =
            mutableBatchMemberReviews.value.values.any { it[id]?.unavailable == true }
        val memberMissingOrDeleted =
            batchEntries.value.any { (batchId, batchEntry) ->
                val batch = batchEntry.batch ?: return@any false
                val member = batchIndexFor(batchId, batch).memberOf(id) ?: return@any false
                !member.isAvailable || member.effectiveStatus(draft) == MailDraftStatus.DELETED
            }
        if (memberMissingOrDeleted || memberUnavailable || entry?.unavailable == true) {
            updateExistingDraftReview(id) { it.copy(attachmentPreview = null) }
            return
        }
        if (draft == null) return
        if (!draft.canPreview(attachment)) {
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

    private fun releaseInactiveBatch(batchId: String) {
        if (
            batchId !in visibleBatches &&
                mutableBatchReviews.value[batchId]?.checkingGmailReview != true &&
                mutableBatchActions.value[batchId]?.busy != true
        ) {
            batchEntries.update { it - batchId }
            batchIndexes.remove(batchId)
            if (batchId !in reviewingBatches) {
                mutableBatchMemberReviews.update { if (batchId in it) it - batchId else it }
            }
        }
    }

    private fun batchIndexSnapshot(batchId: String, batch: MailDraftBatch): BatchMemberIndex {
        val cached = batchIndexes[batchId]
        if (cached != null && cached.drafts === batch.drafts) return cached
        return BatchMemberIndex.build(batch.drafts)
    }

    private fun batchIndexFor(batchId: String, batch: MailDraftBatch): BatchMemberIndex {
        val cached = batchIndexes[batchId]
        if (cached != null && cached.drafts === batch.drafts) return cached
        return BatchMemberIndex.build(batch.drafts).also { batchIndexes[batchId] = it }
    }

    private fun batchIndex(batchId: String): BatchMemberIndex? {
        val batch = batchEntries.value[batchId]?.batch
        if (batch == null) {
            batchIndexes.remove(batchId)
            return null
        }
        return batchIndexFor(batchId, batch)
    }

    private fun BatchReviewState.withPrunedSelection(
        retained: Set<String>,
        index: BatchMemberIndex?,
    ): BatchReviewState {
        val pending =
            when {
                dialog == null -> null
                !checkingGmailReview &&
                    dialog.ids.any {
                        it !in retained && index?.memberOf(it)?.isAvailable != false
                    } -> null
                dialog is MailBatchDialog.Confirmation &&
                    dialog.ids.any { index?.memberOf(it)?.isAvailable == false } ->
                    MailBatchDialog.Unavailable(dialog)
                else -> dialog
            }
        if (retained == selectedIds && pending === dialog) return this
        return copy(selectedIds = retained, dialog = pending)
    }

    private fun pruneBatchReviewSelectionsForDraft(draftId: String) {
        val currentReviews = mutableBatchReviews.value
        if (currentReviews.isEmpty()) return
        val batchMap = batchEntries.value
        val missedBatches = batchMisses.value
        var hasCandidate = false
        for ((batchId, review) in currentReviews) {
            if (draftId in review.selectedIds) {
                hasCandidate = true
                if (batchId !in missedBatches) {
                    batchMap[batchId]
                        ?.takeUnless { it.unavailable }
                        ?.batch
                        ?.let {
                            batchIndexFor(batchId, it)
                        }
                }
            }
        }
        if (!hasCandidate) return
        val draftMap = mutable.value
        val memberReviewMap = mutableBatchMemberReviews.value
        mutableBatchReviews.update { reviews ->
            var changed = false
            var updated: LinkedHashMap<String, BatchReviewState>? = null
            for ((batchId, review) in reviews) {
                val selected = review.selectedIds
                if (draftId !in selected) {
                    updated?.put(batchId, review)
                    continue
                }
                val batchEntry = batchMap[batchId]
                val batchUnavailable = batchEntry?.unavailable == true || batchId in missedBatches
                val batch = batchEntry?.batch
                if (batchEntry == null || (batch == null && !batchUnavailable)) {
                    updated?.put(batchId, review)
                    continue
                }
                val index =
                    if (batchUnavailable || batch == null) null
                    else batchIndexSnapshot(batchId, batch)
                val item =
                    resolveBatchRowReview(memberReviewMap[batchId]?.get(draftId), draftMap[draftId])
                if (index?.memberOf(draftId).canRetainBatchSelection(item)) {
                    updated?.put(batchId, review)
                    continue
                }
                if (updated == null) {
                    updated = LinkedHashMap(reviews.size)
                    for ((prevId, prevReview) in reviews) {
                        if (prevId == batchId) break
                        updated[prevId] = prevReview
                    }
                }
                updated[batchId] = review.withPrunedSelection(selected - draftId, index)
                changed = true
            }
            if (changed) checkNotNull(updated) else reviews
        }
    }

    private fun pruneBatchReviewSelections() {
        val currentReviews = mutableBatchReviews.value
        if (currentReviews.isEmpty()) return
        val batchMap = batchEntries.value
        val missedBatches = batchMisses.value
        var hasSelected = false
        for ((batchId, review) in currentReviews) {
            if (review.selectedIds.isNotEmpty()) {
                hasSelected = true
                if (batchId !in missedBatches) {
                    batchMap[batchId]
                        ?.takeUnless { it.unavailable }
                        ?.batch
                        ?.let {
                            batchIndexFor(batchId, it)
                        }
                }
            }
        }
        if (!hasSelected) return
        val draftMap = mutable.value
        val memberReviewMap = mutableBatchMemberReviews.value
        mutableBatchReviews.update { reviews ->
            var changed = false
            val updated = reviews.mapValues { (batchId, review) ->
                val selected = review.selectedIds
                if (selected.isEmpty()) return@mapValues review
                val batchEntry = batchMap[batchId] ?: return@mapValues review
                val batchUnavailable = batchEntry.unavailable || batchId in missedBatches
                val batch = batchEntry.batch
                if (batch == null && !batchUnavailable) return@mapValues review
                val index =
                    if (batchUnavailable || batch == null) null
                    else batchIndexSnapshot(batchId, batch)
                val batchStreamed = memberReviewMap[batchId]
                val pruned =
                    selected.filterTo(linkedSetOf()) { mailId ->
                        val item =
                            resolveBatchRowReview(batchStreamed?.get(mailId), draftMap[mailId])
                        index?.memberOf(mailId).canRetainBatchSelection(item)
                    }
                val next = review.withPrunedSelection(pruned, index)
                if (next !== review) changed = true
                next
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

    private fun <T : Any> mailRead(
        canRead: () -> Boolean,
        read: suspend () -> T,
        onSuccess: (T) -> Unit,
        onFailure: (ApiFailure) -> Unit,
        onFinish: () -> Unit,
    ): CoalescedRead<T> {
        lateinit var request: CoalescedRead<T>
        request =
            CoalescedRead(
                scope = scope,
                canRead = canRead,
                read = {
                    permits.withPermit {
                        // This attempt also covers changes received while waiting for a permit.
                        request.takePending()
                        read()
                    }
                },
                onSuccess = onSuccess,
                onFailure = { error, _ ->
                    if (error !is ApiFailure) throw error
                    onFailure(error)
                },
                onFinish = onFinish,
                isAccessDenied = Throwable::isMailDraftUnavailable,
            )
        return request
    }

    private fun canReadBatch(id: String): Boolean =
        id in visibleBatches && id !in pausedBatches && !isBatchUnavailable(id)

    private fun refreshBatch(id: String) {
        if (!scope.isActive || !canReadBatch(id)) return
        batchReads.getOrPut(id) { BatchRead(id) }.request.refresh()
    }

    private inner class BatchRead(id: String) {
        val changedDraftIds = mutableSetOf<String>()
        // A batch card can finish its first load after the write has left activeWrites.
        val outlookDeletes = mutableMapOf<String, WriteAttempt>()
        private var atDispatch: BatchEntry? = null
        val request =
            mailRead(
                canRead = { canReadBatch(id) },
                read = {
                    atDispatch = batchEntries.value[id]
                    changedDraftIds.clear()
                    outlookDeletes.clear()
                    service.getBatch(id)
                },
                onSuccess = { batch ->
                    if (batchEntries.value[id] != atDispatch) {
                        // A member changed while this batch read was in flight.
                        refreshBatch(id)
                    } else {
                        acceptBatch(id, batch, this)
                        if (
                            changedDraftIds.isNotEmpty() &&
                                batch.drafts.any { it.mailDraftId in changedDraftIds }
                        ) {
                            refreshBatch(id)
                        }
                    }
                },
                onFailure = { batchReadFailure(id, it) },
                onFinish = { batchReads.remove(id, this) },
            )
    }

    private fun batchReadFailure(id: String, error: ApiFailure, stream: BatchReviewStream? = null) {
        val unavailable = error.isMailDraftUnavailable()
        when {
            unavailable || error.isWorkspaceSessionFailure() ->
                invalidateBatchReads(id, unavailable, stream)
            stream != null -> markUndeliveredBatchReviewMembersFailed(id, stream.settledLowercase)
            else -> {
                val entry = BatchEntry(batch = batchEntries.value[id]?.batch, failed = true)
                batchEntries.update { it + (id to entry) }
            }
        }
        report(error)
    }

    private fun invalidateBatchReads(id: String, unavailable: Boolean, stream: BatchReviewStream?) {
        // The failing read is already finishing. Retire its peer and both sources of queued work.
        batchReviewNeedsRefresh.remove(id)
        cancelBatchReviewStream(id, finishing = stream)
        if (stream != null) batchReads[id]?.request?.cancel()
        clearBatchMemberReviews(id, unavailable)
        batchEntries.update { it + (id to BatchEntry(failed = true, unavailable = unavailable)) }
        batchIndexes.remove(id)
        updateExistingBatchReview(id) { it.copy(selectedIds = emptySet(), dialog = null) }
        for (write in activeWrites.values) {
            if (write.batchId == id) write.approved = false
        }
        reviewedSend.close(batchId = id)
        if (unavailable) {
            // Keep canonical misses after an inline review leaves composition.
            batchMisses.update { misses ->
                val recent = (misses - id) + id
                if (recent.size <= RecentBatchMissLimit) recent
                else recent.drop(recent.size - RecentBatchMissLimit).toSet()
            }
        }
        reconcileDraftReviews()
    }

    private fun clearBatchMemberReviews(id: String, unavailable: Boolean) {
        val index = if (unavailable) null else batchIndex(id)
        mutableBatchMemberReviews.update { batches ->
            val current = batches[id] ?: return@update batches
            if (index == null) return@update batches - id
            // Session loss keeps only failed placeholders for rows still in this batch.
            var cleared = BatchMemberReviewMap.empty()
            for ((draftId, row) in current) {
                if (index.indexOf(draftId) == null) continue
                val failed = row.onSessionLoss(unconfirmedReadError(draftId))
                cleared = cleared.put(draftId, failed)
            }
            batches + (id to cleared)
        }
    }

    private fun BatchMemberReview.onSessionLoss(error: Error?) =
        copy(summary = null, recheck = null, failed = !unavailable, error = error)

    private fun acceptBatch(id: String, batch: MailDraftBatch, read: BatchRead) {
        val previous = batchIndex(id)
        var reconciled = false
        val drafts =
            batch.drafts.map { member ->
                val knownDraft = mutable.value[member.mailDraftId]?.draft
                val knownSummary =
                    mutableBatchMemberReviews.value[id]?.get(member.mailDraftId)?.summary
                val knownStatus = knownDraft?.status ?: knownSummary?.status
                val status =
                    when {
                        isProvisionalDelete(
                            member.mailDraftId,
                            member.provider,
                            member.status,
                            member.mailDraftId in read.outlookDeletes,
                        ) ->
                            read.outlookDeletes[member.mailDraftId]?.observedStatus
                                ?: knownStatus
                                ?: MailDraftStatus.DRAFT
                        knownStatus?.isTerminal == true && member.status?.isTerminal == false ->
                            knownStatus
                        else -> member.status
                    }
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
        val index = BatchMemberIndex.build(accepted.drafts)
        val availableIds =
            accepted.drafts.mapNotNullTo(hashSetOf()) { member ->
                member.mailDraftId.takeIf { member.isAvailable }
            }
        if (id in reviewingBatches) {
            updateBatchReview(id) { review ->
                // Redact a missing member or retire its notice before publishing the summary.
                val current = review.withPrunedSelection(review.selectedIds, index)
                if (current.openedBatch) current else current.copy(openedBatch = true)
            }
        }
        batchEntries.update { it + (id to BatchEntry(accepted)) }
        batchIndexes[id] = index
        reviewedSend.closeBatchExcept(id, availableIds)
        pruneBatchReviewSelections()
        reconcileDraftReviews()
        batchMisses.update { if (id in it) it - id else it }
        accepted.commonProvider?.let(::readProviderMark)
        for (member in accepted.drafts) {
            if (!member.isAvailable) {
                unavailableBatchMember(member.mailDraftId, id, fromSummary = true)
                continue
            }
            // A card can confirm a write without opening a detail or starting a review stream.
            // A stored DRAFT alone cannot verify an Outlook deletion or a reviewed revision.
            val draft = mutable.value[member.mailDraftId]?.draft
            val status = member.status
            if (status != null) {
                draftReads[member.mailDraftId]?.observeBatchStatus(
                    previous?.memberOf(member.mailDraftId)?.status,
                    status,
                )
                acceptBatchStatus(id, member.mailDraftId, status)
            }
            // Compare against the loaded detail before publishing the card's status.
            if (draft == null) continue
            if (draft.status != status || member.bounced == true && draft.bounces.isNullOrEmpty()) {
                val changed = member != previous?.memberOf(member.mailDraftId)
                refresh(
                    member.mailDraftId,
                    if (changed) DraftRefresh.Change else DraftRefresh.Passive,
                )
            }
        }
        if (id in reviewingBatches) {
            val forceStream = batchChanged || batchReviewNeedsRefresh.remove(id)
            startBatchReviewStream(id, force = forceStream)
        }
    }

    private fun acceptBatchStatus(batchId: String, id: String, status: MailDraftStatus) {
        // Gmail can require approval to read queued and sent mail too. A sibling refresh
        // must preserve that approval unless this message changed status, including rollback.
        val read = gmailReads[id]
        if (read != null && read.draft.status != status) cancelGmailRead(id)
        if (status == MailDraftStatus.DRAFT) return

        // An older stream cannot undo an observed send.
        batchReviewStreams[batchId]?.writesAcknowledgedDuringStream?.add(id)
        val resolved = recordWriteStatus(id, status, canVerifyOutlookDelete = false)
        val retired = retireApproval(id)
        if (resolved || retired && !hasDispatchedWrite(id)) {
            publishBatchMemberStatus(id, status, error = null)
            return
        }

        if (!status.isInFlight || batchId !in reviewingBatches) return
        val row = batchRowReview(batchId, id) ?: return
        // Progress alone cannot verify recipients if the send rolls back to a draft.
        if (row.summary?.status == MailDraftStatus.DRAFT) {
            putBatchMemberReview(batchId, id, row.copy(recheck = Recheck.Summary))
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
                mutableBatchReviewStreaming.update { it + id }
                try {
                    service.reviewBatch(id).collect { item ->
                        currentCoroutineContext().ensureActive()
                        val memberId = resolveBatchMemberId(id, item.mailDraftId) ?: return@collect
                        if (stream.accept(memberId))
                            acceptBatchReviewItem(id, memberId, item, stream)
                    }
                    currentCoroutineContext().ensureActive()
                    markUndeliveredBatchReviewMembersFailed(id, stream.settledLowercase)
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    batchReadFailure(id, error, stream)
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
        batchIndex(batchId)?.resolveId(rawId)

    // Reads during a write must not leave an unknown outcome on other rows after a rejection.
    private fun unconfirmedReadError(id: String): Error? =
        if (id in activeWrites) null else unconfirmedWrites[id]?.unconfirmedError

    private fun hasDispatchedWrite(id: String): Boolean =
        id in unconfirmedWrites || activeWrites[id]?.observedStatus != null

    // A later refresh can restore the original content, but must never revive an old dialog.
    // Detail actions review the whole draft. A batch only reviews its summaries.
    private fun retireApproval(
        id: String,
        summary: MailReviewDraft? = null,
        detail: MailDraft? = null,
    ): Boolean {
        fun changed(shown: MailDraft?) =
            when {
                shown == null -> false
                detail != null -> detail != shown
                else -> summary != shown.toReviewDraft()
            }

        // A late Gmail grant must not replace a conflicting header while the old body is visible.
        if (summary != null && changed(gmailReads[id]?.draft)) cancelGmailRead(id)

        var retired = changed(mutableDraftReviews.value[id]?.confirmation?.draft)
        if (retired) dismissDraftConfirmation(id)
        for ((batchId, review) in mutableBatchReviews.value) {
            val dialog = review.dialog as? MailBatchDialog.Confirmation ?: continue
            val expected = dialog.reviewed[id] ?: continue
            if (!review.checkingGmailReview && summary != expected) {
                dismissBatchConfirmation(batchId, dialog)
                retired = true
            }
        }

        // After confirmation keep the reservation until the writer releases it.
        val write = activeWrites[id] ?: return retired
        if (!write.approved) return retired
        if (summary != null) {
            val reviewed =
                if (write.batchId == null) mutable.value[id]?.draft?.toReviewDraft()
                else batchRowReview(write.batchId, id)?.summary
            if (summary == reviewed) return retired
        }
        write.approved = false
        // A request already in flight can still return a prompt requiring another submission.
        reviewedSend.close(id, write.batchId)
        return true
    }

    // The server can roll back the deleted status it stores before contacting Outlook.
    private fun isProvisionalDelete(
        id: String,
        provider: MailDraftProvider?,
        status: MailDraftStatus?,
        overlapsDelete: Boolean = false,
    ): Boolean {
        if (status != MailDraftStatus.DELETED || provider != MailDraftProvider.OUTLOOK) return false
        val pending = unconfirmedWrites[id]
        return overlapsDelete ||
            pending?.action == Write.Delete &&
                !pending.outlookDeleteAcknowledged &&
                id in activeWrites
    }

    private fun recordWriteStatus(
        id: String,
        status: MailDraftStatus,
        canVerifyOutlookDelete: Boolean = true,
        gmailReview: GmailReviewState? = null,
    ): Boolean {
        val pending = unconfirmedWrites[id]
        val write = pending ?: activeWrites[id] ?: return false
        // Another device can answer a pending Gmail prompt. Record its result before closing
        // the prompt resumes the batch. During a local POST, SENDING and TRASHING are only
        // temporary claims that Gmail can roll back on a prompt, decline or rejection.
        val awaitingAnswer =
            pending == null &&
                write.batchId != null &&
                gmailReviews.value[id]?.batchId == write.batchId
        val started = pending != null || awaitingAnswer
        val trashing = gmailReview == GmailReviewState.TRASHING && status == MailDraftStatus.DRAFT
        val accepted =
            when {
                trashing -> awaitingAnswer && write.action == Write.Delete
                status == MailDraftStatus.SENT || status == MailDraftStatus.DELETED ->
                    started || write.observedStatus == MailDraftStatus.QUEUED
                status == MailDraftStatus.QUEUED -> started && write.action == Write.Send
                status == MailDraftStatus.DRAFT ->
                    pending?.outlookDeleteAcknowledged == true && canVerifyOutlookDelete
                status == MailDraftStatus.SENDING -> awaitingAnswer && write.action == Write.Send
                else -> false
            }
        if (!accepted) return false
        if (awaitingAnswer) trackPendingWrite(id).approvedElsewhere = true
        if (status != MailDraftStatus.SENDING && !trashing) unconfirmedWrites.remove(id)
        if (!trashing) write.observedStatus = status
        return true
    }

    private fun recheckBatchDetail(batchId: String, id: String, status: MailDraftStatus) {
        // A shared card read can finish after the batch paused. Only an active batch
        // can keep a row loading until the next result.
        val active = batchId in reviewingBatches && canReadBatch(batchId)
        updateBatchMemberReview(batchId, id) {
            it.copy(recheck = Recheck.Detail.takeIf { active }, failed = !active)
        }
        // Show progress without replacing the verified recipients or account state.
        if (status.isInFlight) syncBatchMemberStatus(id, status)
        else pruneBatchReviewSelectionsForDraft(id)
        onDraftChanged(id)
    }

    private inline fun MailReviewDraft.retainedError(
        previous: Error?,
        unchanged: () -> Boolean,
    ): Error? = previous?.takeIf {
        status == MailDraftStatus.DRAFT &&
            !needsReconnect &&
            (it == Error.WriteRejected || it == Error.ReviewChanged) &&
            unchanged()
    }

    private fun MailReviewDraft.asBatchMemberReview(
        id: String,
        existing: BatchMemberReview?,
        error: Error?,
    ) =
        BatchMemberReview(
            summary = this,
            error = error ?: retainedError(existing?.error) { existing?.summary == this },
            writing = activeWrites[id]?.action,
        )

    // A missing or failed header must not retire a detail check from an earlier stream.
    private val BatchMemberReview?.ignoreHeaderFailure: Boolean
        get() =
            this != null &&
                (busy ||
                    recheck == Recheck.Detail ||
                    unavailable ||
                    summary?.status?.isTerminal == true)

    private fun acceptBatchReviewItem(
        batchId: String,
        memberId: String,
        item: MailReviewItem,
        stream: BatchReviewStream,
    ) {
        val existing = mutableBatchMemberReviews.value[batchId]?.get(memberId)
        if (item.failed) {
            if (existing.ignoreHeaderFailure) return
            putBatchMemberReview(
                batchId,
                memberId,
                BatchMemberReview(
                    summary = existing?.summary,
                    failed = true,
                    error = unconfirmedReadError(memberId),
                    writing = null,
                ),
            )
            pruneBatchReviewSelectionsForDraft(memberId)
            return
        }
        val incoming = item.draft
        if (incoming == null) {
            unavailableBatchMember(memberId, batchId)
            return
        }
        val overlapsDelete = memberId in stream.outlookDeletes
        if (isProvisionalDelete(memberId, incoming.provider, incoming.status, overlapsDelete))
            return
        val verified = memberId in stream.verifiedDetails
        if (verified && existing?.summary?.supersedesHeader(incoming) == true) return
        val predatesWrite = memberId in stream.writesAcknowledgedDuringStream || overlapsDelete
        // A superseded stream can still confirm a terminal result. Its draft or progress
        // headers must not replace a row verified by a later detail or batch update.
        if (
            !incoming.status.isTerminal &&
                existing != null &&
                (predatesWrite || existing.summary?.status?.isTerminal == true)
        )
            return
        val member = currentBatchMember(batchId, memberId)
        val knownStatus =
            mutable.value[memberId]?.draft?.status?.takeIf { it.isTerminal }
                ?: member?.status?.takeIf { it.isTerminal }
                ?: if (predatesWrite) member.effectiveReviewStatus(incoming) else null
        // A first header can display a locked row but cannot reopen a rolled-back send.
        if (predatesWrite && knownStatus == MailDraftStatus.DRAFT && !overlapsDelete) return
        val knownReview =
            if (knownStatus == MailDraftStatus.DELETED) {
                mutable.value[memberId]?.draft?.gmailReview?.takeIf {
                    it == GmailReviewState.TRASHED
                } ?: existing?.summary?.gmailReview?.takeIf { it == GmailReviewState.TRASHED }
            } else null
        val summary =
            if (
                knownStatus != null && knownStatus != incoming.status && !incoming.status.isTerminal
            ) {
                incoming.withStatus(knownStatus, knownReview = knownReview)
            } else {
                incoming
            }
        // A cancelled preflight still holds its reservation. Keep the row busy, but let a
        // fresh stream update it on resume. Only a submitted write needs its result protected.
        val dispatched = existing?.busy == true && hasDispatchedWrite(memberId)
        val overlap =
            ReviewOverlap.HeaderAfterDetail.takeIf {
                verified && member?.status == MailDraftStatus.DRAFT
            }
        val resolved =
            recordWriteStatus(
                memberId,
                summary.status,
                canVerifyOutlookDelete = !predatesWrite && memberId !in activeWrites,
                gmailReview = summary.gmailReview,
            )
        val recheck = !resolved && !dispatched && existing.needsDetailRecheck(summary, overlap)
        // Record the overlap before dismissing a confirmation can change how we publish the row.
        draftReads[memberId]?.observeBatchStatus(
            member?.status,
            summary.status,
            acceptedHeaderBatchId = batchId.takeUnless { dispatched || recheck },
        )
        val retired = retireApproval(memberId, summary)
        if (recheck) {
            recheckBatchDetail(batchId, memberId, summary.status)
            return
        }
        if (resolved || retired && !hasDispatchedWrite(memberId)) {
            publishReview(memberId, summary, resolvedWrite = resolved, sourceBatchId = batchId)
            return
        }
        if (dispatched) return
        putBatchMemberReview(
            batchId,
            memberId,
            summary.asBatchMemberReview(memberId, existing, unconfirmedReadError(memberId)),
        )
        syncBatchMemberStatus(
            memberId,
            summary.status,
            hasBounce = !summary.bounces.isNullOrEmpty(),
        )
        readProviderMark(summary.provider)
        if (!drafts.isVisible(memberId)) return
        val loaded = mutable.value[memberId] ?: return
        if (loaded.busy) return
        val detail = loaded.draft?.toReviewDraft() ?: return
        if (detail == summary) return
        // The batch may already have reported this status before the header arrived.
        val previous = existing?.summary ?: detail
        val changed =
            member?.status != summary.status || previous.withStatus(summary.status) != summary
        refresh(memberId, if (changed) DraftRefresh.Change else DraftRefresh.Passive)
    }

    private fun markUndeliveredBatchReviewMembersFailed(
        batchId: String,
        settledLowercase: Set<String>,
    ) {
        val members = batchEntries.value[batchId]?.batch?.drafts.orEmpty()
        if (members.isEmpty()) return
        var changed = false
        mutableBatchMemberReviews.update { batches ->
            changed = false
            val current = batches[batchId] ?: BatchMemberReviewMap.empty()
            var updated = current
            for (member in members) {
                if (!member.isAvailable) continue
                val memberId = member.mailDraftId
                if (memberId.lowercase() in settledLowercase) continue
                val existing = current[memberId]
                if (existing.ignoreHeaderFailure || mutable.value[memberId]?.busy == true) {
                    continue
                }
                val next =
                    BatchMemberReview(
                        summary = existing?.summary,
                        failed = true,
                        error = unconfirmedReadError(memberId) ?: existing?.error,
                    )
                if (next != existing) {
                    updated = updated.put(memberId, next)
                    changed = true
                }
            }
            if (changed) batches + (batchId to updated) else batches
        }
        if (changed) pruneBatchReviewSelections()
    }

    private fun cancelBatchReviewStream(id: String, finishing: BatchReviewStream? = null) {
        // A row waiting for headers or a preflight may have no detail reader to cancel.
        for ((draftId, row) in mutableBatchMemberReviews.value[id].orEmpty()) {
            if (!row.rechecking) continue
            updateBatchMemberReview(id, draftId) { it.copy(recheck = null, failed = true) }
            cancelUnobservedRead(draftId)
        }
        batchReviewStarted.remove(id)
        val stream = batchReviewStreams.remove(id) ?: return
        if (stream !== finishing) stream.job.cancel()
        clearBatchReviewStreaming(id)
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
            val members = batches[batchId] ?: BatchMemberReviewMap.empty()
            val updated = members.put(draftId, review)
            if (updated === members) batches else batches + (batchId to updated)
        }
    }

    private fun updateBatchMemberReview(
        batchId: String,
        draftId: String,
        change: (BatchMemberReview) -> BatchMemberReview,
    ) {
        mutableBatchMemberReviews.update { batches ->
            val members = batches[batchId] ?: return@update batches
            val current = members[draftId] ?: return@update batches
            val updated = members.put(draftId, change(current))
            if (updated === members) batches else batches + (batchId to updated)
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
                val nextMembers = members.put(draftId, change(current))
                if (nextMembers === members) members
                else {
                    changed = true
                    nextMembers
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

    private fun setMemberError(batchId: String, draftId: String, error: Error) {
        val member = currentBatchMember(batchId, draftId)
        if (member?.isAvailable == false) return
        // A rejected batch action cannot validate a timed-out detail. The row shows the rejection.
        mutable.value[draftId]?.let {
            val status = member.effectiveStatus(it.draft)
            if (
                it.error != Error.GmailReadTimeout &&
                    !it.unavailable &&
                    (status == null || status == MailDraftStatus.DRAFT)
            ) {
                put(draftId, it.copy(error = error))
            }
        }
        updateBatchMemberReview(batchId, draftId) {
            val status = member.effectiveReviewStatus(it.summary)
            if (!it.unavailable && (status == null || status == MailDraftStatus.DRAFT)) {
                it.copy(error = error)
            } else {
                it
            }
        }
        pruneBatchReviewSelectionsForDraft(draftId)
    }

    private fun MailDraft.isReviewableDraft(effectiveStatus: MailDraftStatus? = status): Boolean =
        effectiveStatus == MailDraftStatus.DRAFT && detailAvailable && !needsReconnect

    fun activate(ids: List<String>, reviewing: Boolean = false) {
        for (id in ids) {
            if (drafts.activate(id)) refresh(id, DraftRefresh.Passive)
            else if (reviewing) refreshOnReviewEntry(id)
        }
    }

    internal fun refreshOnReviewEntry(id: String) {
        val entry = mutable.value[id] ?: return
        if (
            !entry.busy &&
                id !in draftReads &&
                (entry.error == Error.ReadFailed ||
                    entry.error == Error.RateLimited ||
                    entry.error == Error.SendTemporarilyRejected ||
                    entry.draft?.status?.isInFlight == true)
        ) {
            refresh(id, DraftRefresh.Passive)
        }
    }

    internal fun observeDraftsResumed(ids: List<String>, refresh: Boolean) {
        for (id in ids) {
            resumedDrafts.enter(id)
            val wasPaused = pausedDrafts.remove(id)
            if ((refresh || wasPaused) && id !in draftReads) refresh(id, DraftRefresh.Passive)
        }
    }

    internal fun pauseDrafts(ids: List<String>) {
        for (id in ids) {
            resumedDrafts.leave(id)
            if (id in resumedDrafts) continue
            if (drafts.isVisible(id)) pausedDrafts += id
            cancelUnobservedRead(id)
        }
    }

    fun deactivate(ids: List<String>) {
        for (id in ids) {
            if (!drafts.deactivate(id)) continue
            pausedDrafts.remove(id)
            cancelUnobservedRead(id)
            cancelGmailRead(id)
            mutable.update { entries ->
                if (entries[id]?.busy != true) entries - id else entries
            }
        }
    }

    internal fun checkStatus(id: String) = refreshManually(id, mutableChecking)

    internal fun retryTimedOutDraft(id: String) {
        if (mutable.value[id]?.error == Error.GmailReadTimeout) refreshManually(id, mutableRetrying)
    }

    private fun refreshManually(id: String, progress: MutableStateFlow<Set<String>>) {
        if (
            !drafts.isVisible(id) ||
                id in pausedDrafts ||
                mutable.value[id]?.busy == true ||
                id in mutableChecking.value ||
                id in mutableRetrying.value
        ) {
            return
        }
        progress.update { it + id }
        refresh(id, DraftRefresh.Manual)
        if (id !in draftReads) clearManualRefresh(id)
    }

    private fun clearManualRefresh(id: String) {
        mutableChecking.update { if (id in it) it - id else it }
        mutableRetrying.update { if (id in it) it - id else it }
    }

    // A failed first load can have an entry but still need its first usable detail.
    private val Entry?.defersRefresh: Boolean
        get() = this?.draft != null && busy

    private fun isRechecking(id: String): Boolean = reviewingBatches.any { batchId ->
        mutableBatchMemberReviews.value[batchId]?.get(id)?.rechecking == true
    }

    private fun needsBatchRecheck(id: String): Boolean = reviewingBatches.any { batchId ->
        mutableBatchMemberReviews.value[batchId]?.get(id)?.recheck == Recheck.Detail &&
            canReadBatch(batchId) &&
            currentBatchMember(batchId, id)?.status?.isTerminal == false
    }

    private fun observesDraft(id: String): Boolean =
        drafts.isVisible(id) && id !in pausedDrafts || needsBatchRecheck(id)

    private enum class DraftRefresh {
        Passive,
        Change,
        Manual,
    }

    fun onDraftChanged(id: String) = refresh(id, DraftRefresh.Change)

    private fun refresh(id: String, intent: DraftRefresh) {
        if (!scope.isActive) return
        val entry = mutable.value[id]
        if (entry?.error == Error.GmailReadTimeout) {
            // A change survives a pause until a read settles it. A tap only requests one read.
            when (intent) {
                DraftRefresh.Passive -> if (!drafts.hasPending(id) || id in draftReads) return
                DraftRefresh.Change -> if (drafts.isVisible(id)) drafts.requestPending(id)
                DraftRefresh.Manual -> Unit
            }
        }
        if (!observesDraft(id)) return
        if (entry.defersRefresh) {
            drafts.requestPending(id)
            return
        }
        draftReads.getOrPut(id) { DraftRead(id) }.enqueue(intent)
    }

    private inner class DraftRead(private val id: String) {
        private val changedConnectorSlugs = mutableSetOf<String>()
        private val batchesWithDraftHeaders = mutableSetOf<String>()
        private val batchStatuses = EnumSet.noneOf(MailDraftStatus::class.java)
        private var approvalWaiter: CompletableDeferred<Unit>? = null
        private var explicitRequestSinceDispatch = false
        val request =
            mailRead(
                canRead = { observesDraft(id) && !mutable.value[id].defersRefresh },
                read = ::read,
                onSuccess = ::accept,
                onFailure = { error ->
                    drafts.clearPending(id)
                    if (id in gmailReviews.value) cancelGmailRead(id)
                    readFailure(id, error, fromDetailRead = true)
                    if (needsBatchRecheck(id)) {
                        updateAllBatchMemberReviews(id) {
                            if (it.recheck == Recheck.Detail) it.copy(recheck = null, failed = true)
                            else it
                        }
                    }
                },
                onFinish = {
                    if (draftReads.remove(id, this)) clearManualRefresh(id)
                    approvalWaiter?.cancel()
                },
            )

        fun enqueue(intent: DraftRefresh) {
            if (intent != DraftRefresh.Passive) explicitRequestSinceDispatch = true
            request.refresh()
        }

        private suspend fun read(): MailDraft {
            explicitRequestSinceDispatch = false
            changedConnectorSlugs.clear()
            batchesWithDraftHeaders.clear()
            batchStatuses.clear()
            return try {
                service.get(id)
            } catch (error: ApiFailure.Http) {
                // A resync queued during the GET must not retry a manual Gmail timeout.
                if (
                    error.isGmailDraftReadTimeout() &&
                        !explicitRequestSinceDispatch &&
                        unconfirmedReadError(id) == null
                ) {
                    request.takePending()
                }
                throw error
            }
        }

        suspend fun awaitForApproval() {
            val waiter = approvalWaiter ?: CompletableDeferred<Unit>().also { approvalWaiter = it }
            waiter.await()
        }

        fun observeConnectorChanges(slugs: Set<String>) {
            changedConnectorSlugs.addAll(slugs)
        }

        fun observeBatchStatus(
            previous: MailDraftStatus?,
            status: MailDraftStatus,
            acceptedHeaderBatchId: String? = null,
        ) {
            if (status == MailDraftStatus.DRAFT && acceptedHeaderBatchId != null) {
                batchesWithDraftHeaders.add(acceptedHeaderBatchId)
            }
            // Only a transition back from send progress is evidence of a rollback.
            // An unchanged DRAFT header must not hide a send discovered by this GET.
            if (status != MailDraftStatus.DRAFT || previous?.isInFlight == true) {
                batchStatuses.add(status)
            }
        }

        private fun accept(draft: MailDraft) {
            // A send can start and roll back between two DRAFT snapshots. Conversely,
            // a late SENDING response can predate a rollback or a confirmed send.
            if (!draft.status.isTerminal && batchStatuses.any { it != draft.status }) {
                onDraftChanged(id)
                return
            }
            // Applying the draft releases the batch observer. Queue a matching change first.
            if (draft.provider.connectorSlug in changedConnectorSlugs) onDraftChanged(id)
            // Neither a draft nor temporary progress can settle a superseded check.
            if (!draft.status.isTerminal && request.pending && conflictsWithBatch(draft)) return
            if (recheckConflictingHeaders(draft)) return
            drafts.clearPending(id)
            applyDraft(id, draft)
            if (!request.pending) approvalWaiter?.complete(Unit)
        }

        // A header delivered during this GET can have newer recipients or account access
        // even when both reads report DRAFT. Verify once more before enabling either one.
        private fun recheckConflictingHeaders(draft: MailDraft): Boolean {
            if (draft.status != MailDraftStatus.DRAFT || batchesWithDraftHeaders.isEmpty())
                return false
            val summary = draft.toReviewDraft()
            val conflicts = batchesWithDraftHeaders.filter { batchId ->
                val row = mutableBatchMemberReviews.value[batchId]?.get(id)
                row.needsDetailRecheck(summary, ReviewOverlap.DetailAfterHeader)
            }
            if (conflicts.isEmpty()) return false
            retireApproval(id, summary, draft)
            for (batchId in conflicts) recheckBatchDetail(batchId, id, draft.status)
            return true
        }

        private fun conflictsWithBatch(draft: MailDraft): Boolean =
            needsBatchRecheck(id) ||
                batchEntries.value.keys.any { batchId ->
                    currentBatchMember(batchId, id).effectiveStatus(draft) != draft.status
                }
    }

    private fun cancelUnobservedRead(id: String) {
        if (observesDraft(id)) return
        val paused = id in pausedDrafts
        if (!paused) drafts.clearPending(id)
        draftReads[id]?.request?.cancel(keepScheduledRetry = paused)
    }

    private fun cancelRead(id: String) {
        val request = draftReads[id]?.request ?: return
        // A writer takes over queued changes until finishWrite. A batch status can supersede
        // an in-flight GET, but a scheduled retry will already read the updated draft.
        val writing = id in activeWrites
        if (writing && request.takePending()) drafts.requestPending(id)
        request.cancel(keepScheduledRetry = !writing && drafts.isVisible(id))
    }

    private fun acceptWriteDraft(id: String, draft: MailDraft) {
        // A receipt can settle a write, but cannot restore access lost since dispatch.
        if (activeWrites[id]?.readInvalidated == true) {
            if (draft.status != MailDraftStatus.DRAFT) applyBatchMemberStatus(id, draft.status)
            return
        }
        // A later batch member can suspend before this draft's writer is released.
        if (id in draftReads) cancelRead(id)
        applyDraft(id, draft)
    }

    private fun applyDraft(id: String, draft: MailDraft) {
        if (isProvisionalDelete(id, draft.provider, draft.status)) return
        val resolved = recordWriteStatus(id, draft.status, gmailReview = draft.gmailReview)
        val summary = draft.toReviewDraft()
        retireApproval(id, summary, draft)
        publishReview(id, summary, resolved, draft = draft)
    }

    private fun publishReview(
        id: String,
        summary: MailReviewDraft,
        resolvedWrite: Boolean,
        draft: MailDraft? = null,
        sourceBatchId: String? = null,
    ) {
        val survivingDraft =
            resolvedWrite && summary.status == MailDraftStatus.DRAFT && id !in unconfirmedWrites
        if (summary.status != MailDraftStatus.DRAFT || survivingDraft) markWriteForActiveStreams(id)
        val existing = mutable.value[id]
        val error =
            if (survivingDraft && !summary.needsReconnect) Error.WriteRejected
            else
                unconfirmedReadError(id)
                    ?: summary.retainedError(existing?.error) { existing?.draft == draft }
        syncBatchMember(id, summary, error, sourceBatchId)
        if (draft == null) {
            applyDetailStatus(id, summary.status, error, summary)
        } else if (drafts.isVisible(id) || existing != null) {
            put(id, Entry(draft, error, writing = activeWrites[id]?.action))
        } else {
            pruneBatchReviewSelectionsForDraft(id)
            reconcileDraftReview(id)
        }
        readProviderMark(summary.provider)
    }

    private fun syncBatchMember(
        id: String,
        summary: MailReviewDraft,
        detailError: Error?,
        sourceBatchId: String?,
    ) {
        val batchSnapshot = batchEntries.value
        val currentReviews = mutableBatchMemberReviews.value
        for ((batchId, batchEntry) in batchSnapshot) {
            if (batchId !in reviewingBatches && batchId !in currentReviews) continue
            val index = batchEntry.batch?.let { batchIndexFor(batchId, it) } ?: continue
            if (sourceBatchId == null && index.memberOf(id)?.isAvailable == true) {
                batchReviewStreams[batchId]?.verifiedDetails?.add(id)
            }
        }
        mutableBatchMemberReviews.update { batches ->
            var changed = false
            var updated: MutableMap<String, BatchMemberReviewMap>? = null
            for ((batchId, batchEntry) in batchEntries.value) {
                if (batchId !in reviewingBatches && batchId !in batches) continue
                val batch = batchEntry.batch ?: continue
                if (batchIndexSnapshot(batchId, batch).memberOf(id)?.isAvailable != true) continue
                val currentMembers = batches[batchId] ?: BatchMemberReviewMap.empty()
                val existing = currentMembers[id]
                val next =
                    if (sourceBatchId != batchId && existing?.accessLoss == AccessLoss.Batch) {
                        // Only the batch that reported a missing member can restore that row.
                        existing.copy(error = detailError.takeIf { it.isUnconfirmed })
                    } else {
                        summary.asBatchMemberReview(id, existing, detailError)
                    }
                val nextMembers = currentMembers.put(id, next)
                if (nextMembers !== currentMembers) {
                    (updated ?: batches.toMutableMap().also { updated = it })[batchId] = nextMembers
                    changed = true
                }
            }
            if (changed) checkNotNull(updated) else batches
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
        val currentEntries = batchEntries.value
        var missingBounce = false
        var anyChange = false
        for ((batchId, entry) in currentEntries) {
            val batch = entry.batch ?: continue
            val index = batchIndexFor(batchId, batch)
            val pos = index.indexOf(id) ?: continue
            val item = batch.drafts[pos]
            val stored = item.status ?: continue
            if (item.bounced == true && !hasBounce) missingBounce = true
            val resolved = if (!stored.isTerminal || status.isTerminal) status else stored
            val bounced = if (resolved == MailDraftStatus.SENT && hasBounce) true else item.bounced
            if (resolved != stored || bounced != item.bounced) {
                anyChange = true
            }
        }
        if (anyChange) {
            var updatedIndexes: MutableList<Pair<String, BatchMemberIndex>>? = null
            batchEntries.update { entries ->
                missingBounce = false
                updatedIndexes = null
                var mapChanged = false
                val updated = LinkedHashMap<String, BatchEntry>(entries.size)
                for ((batchId, entry) in entries) {
                    val batch = entry.batch
                    val index = if (batch != null) batchIndexSnapshot(batchId, batch) else null
                    val pos = index?.indexOf(id)
                    if (batch == null || index == null || pos == null) {
                        updated[batchId] = entry
                        continue
                    }
                    val item = batch.drafts[pos]
                    val stored = item.status
                    if (stored == null) {
                        updated[batchId] = entry
                        continue
                    }
                    if (item.bounced == true && !hasBounce) missingBounce = true
                    val resolved = if (!stored.isTerminal || status.isTerminal) status else stored
                    val bounced =
                        if (resolved == MailDraftStatus.SENT && hasBounce) true else item.bounced
                    if (resolved != stored || bounced != item.bounced) {
                        val nextDrafts = batch.drafts.toMutableList()
                        nextDrafts[pos] = item.copy(status = resolved, bounced = bounced)
                        updated[batchId] = entry.copy(batch = batch.copy(drafts = nextDrafts))
                        (updatedIndexes
                                ?: mutableListOf<Pair<String, BatchMemberIndex>>().also {
                                    updatedIndexes = it
                                })
                            .add(batchId to index.withUpdatedDrafts(nextDrafts))
                        mapChanged = true
                    } else {
                        updated[batchId] = entry
                    }
                }
                if (mapChanged) updated else entries
            }
            updatedIndexes?.forEach { (batchId, nextIndex) ->
                if (batchEntries.value[batchId]?.batch?.drafts === nextIndex.drafts) {
                    batchIndexes[batchId] = nextIndex
                }
            }
        }
        // acceptBatch can refresh a loaded draft, but the first read may still be in flight
        // when the batch learns about a bounce. Recheck once if that read missed it.
        if (missingBounce && mutable.value[id]?.draft == null && id in draftReads)
            onDraftChanged(id)
        pruneBatchReviewSelectionsForDraft(id)
        reconcileDraftReview(id)
    }

    private fun applyBatchMemberStatus(
        id: String,
        status: MailDraftStatus,
        error: Error? = null,
    ) {
        recordWriteStatus(id, status)
        publishBatchMemberStatus(id, status, error)
    }

    private fun publishBatchMemberStatus(id: String, status: MailDraftStatus, error: Error?) {
        markWriteForActiveStreams(id)
        updateAllBatchMemberReviews(id) { existing ->
            existing.copy(
                summary = existing.summary?.withStatus(status),
                recheck = null,
                error = error,
            )
        }
        syncBatchMemberStatus(id, status)
        applyDetailStatus(id, status, error)
    }

    private fun applyDetailStatus(
        id: String,
        status: MailDraftStatus,
        error: Error?,
        summary: MailReviewDraft? = null,
    ) {
        val existing = mutable.value[id]
        val updatedDraft = existing?.draft?.withStatus(status, knownReview = summary?.gmailReview)
        val changed =
            summary != null && updatedDraft != null && updatedDraft.toReviewDraft() != summary
        // A header that dismissed a confirmation can invalidate cached details. Keep a timed-out
        // first load and any manual retry intact until the detail read settles.
        if (status == MailDraftStatus.DRAFT && existing?.error == Error.GmailReadTimeout) {
            if (changed) onDraftChanged(id)
            return
        }
        val reading = id in draftReads
        if (reading) cancelRead(id)
        if (updatedDraft == null) {
            // Replace obsolete reads and unknown outcomes, but keep a manual read retry available.
            if (reading || existing?.error.isUnconfirmed) onDraftChanged(id)
            return
        }
        // A different review cannot make the old body safe to send or discard.
        val usable = updatedDraft.takeUnless { changed && status == MailDraftStatus.DRAFT }
        put(id, existing.copy(draft = usable, error = error))
        if (changed) onDraftChanged(id)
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

    private fun unavailableBatchMember(id: String, batchId: String, fromSummary: Boolean = false) {
        // A missing member has the same ownership check as a detail 404. Both detail reads
        // can still be in flight when the batch learns about it.
        draftReads[id]?.request?.cancel()
        invalidateDraftReads(
            id,
            unavailable = true,
            summaryBatchId = batchId.takeIf { fromSummary },
        )
        updateBatchMemberReview(batchId, id) { it.copy(accessLoss = AccessLoss.Batch) }
    }

    private fun invalidateDraftReads(
        id: String,
        unavailable: Boolean,
        summaryBatchId: String? = null,
    ) {
        activeWrites[id]?.readInvalidated = true
        cancelGmailRead(id)
        retireApproval(id)
        val unconfirmedError = unconfirmedReadError(id)
        drafts.clearPending(id)
        clearDraftReviewState(id)
        removeDraftFromBatchSelections(id, summaryBatchId)
        val cleared =
            BatchMemberReview(
                accessLoss = AccessLoss.Draft.takeIf { unavailable },
                failed = !unavailable,
                error = unconfirmedError,
            )
        for ((batchId, stream) in batchReviewStreams) {
            val memberId = resolveBatchMemberId(batchId, id) ?: continue
            stream.invalidate(memberId)
            // The detail may close before this stream delivers its first row.
            if (mutableBatchMemberReviews.value[batchId]?.get(memberId) == null) {
                putBatchMemberReview(batchId, memberId, cleared)
            }
        }
        updateAllBatchMemberReviews(id) {
            if (unavailable)
                cleared.copy(writing = it.writing, accessLoss = it.accessLoss ?: cleared.accessLoss)
            else it.onSessionLoss(unconfirmedError ?: it.error)
        }
        updateFailedDraft(id) {
            it.copy(
                draft = null,
                unavailable = unavailable,
                error = unconfirmedError ?: Error.ReadFailed,
            )
        }
    }

    private fun invalidateDeniedRead(
        id: String,
        error: ApiFailure,
        fromDetailRead: Boolean = false,
    ): Boolean {
        val unavailable = error.isMailDraftUnavailable()
        if (!unavailable && !error.isWorkspaceSessionFailure()) return false
        val reservation = activeWrites[id]?.batch
        reservation?.recordFailure(error)
        // A preflight or approval read can lose access while a detail load is running.
        if (!fromDetailRead) draftReads[id]?.request?.cancel()
        invalidateDraftReads(id, unavailable)
        if (reservation?.authorizationLost == true) reviewedSend.close(batchId = reservation.id)
        return true
    }

    private fun readFailure(id: String, error: ApiFailure, fromDetailRead: Boolean = false) {
        if (!invalidateDeniedRead(id, error, fromDetailRead)) {
            val unconfirmedError = unconfirmedReadError(id)
            if (unconfirmedError != null) {
                updateAllBatchMemberReviews(id) { it.copy(error = unconfirmedError) }
            }
            val reason =
                unconfirmedError
                    ?: when {
                        error.isGmailDraftReadTimeout() -> Error.GmailReadTimeout
                        error.isMailRateLimited() -> Error.RateLimited
                        else -> Error.ReadFailed
                    }
            updateFailedDraft(id) { it.copy(error = reason, unavailable = false) }
        }
        report(error)
    }

    // A preflight or approval refresh can lose read access. A rejected POST alone cannot
    // establish that. A late approval read also cannot reject a write started on another device.
    private fun handleBatchReadFailure(
        id: String,
        write: WriteAttempt,
        error: ApiFailure,
    ): Boolean {
        if (!write.approvedElsewhere && hasDispatchedWrite(id)) return false
        val denied = invalidateDeniedRead(id, error)
        if (denied && !write.approvedElsewhere) write.receipt = BatchOutcome.Failed
        return denied || write.approvedElsewhere
    }

    private inline fun updateFailedDraft(id: String, change: (Entry) -> Entry) {
        if (drafts.isVisible(id) || id in mutable.value) {
            put(id, change(mutable.value[id] ?: Entry(writing = activeWrites[id]?.action)))
        } else {
            pruneBatchReviewSelectionsForDraft(id)
            reconcileDraftReview(id)
        }
    }

    private fun cancelGmailRead(id: String) {
        val read = gmailReads.remove(id) ?: return
        // Retire the prompt before a late approval can consume a buffered change.
        read.job.cancel()
        reviewedSend.close(id)
    }

    private fun cancelAllGmailReads() {
        for (id in gmailReads.keys.toList()) cancelGmailRead(id)
    }

    internal fun requestRead(id: String, draft: MailDraft) {
        if (
            draft.gmailReview != GmailReviewState.APPROVAL ||
                detailForAction(id)?.draft != draft ||
                id in activeWrites ||
                id in unconfirmedWrites ||
                id in openReviews ||
                id in gmailReads
        )
            return
        lateinit var read: GmailRead
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = reviewedSend.review(id, draft, null, GmailAction.Read)
                    currentCoroutineContext().ensureActive()
                    gmailReads.remove(id, read)
                    if (result != null && mutable.value[id]?.draft == draft) applyDraft(id, result)
                } catch (error: ApiFailure) {
                    currentCoroutineContext().ensureActive()
                    gmailReads.remove(id, read)
                    readFailure(id, error)
                }
            }
        read = GmailRead(draft, job)
        gmailReads[id] = read
        job.invokeOnCompletion { gmailReads.remove(id, read) }
        job.start()
    }

    internal fun send(id: String, reviewed: MailDraft) = mutate(id, reviewed, sending = true)

    internal fun delete(id: String, reviewed: MailDraft) {
        dismissDraftConfirmation(id)
        mutate(id, reviewed, sending = false)
    }

    private inner class BatchWrites(
        val reservation: BatchReservation,
        private val action: Write,
        val activeIds: List<String>,
        val clearedIds: MutableSet<String>,
    ) {
        private val initiallySkipped = clearedIds.size
        val attempts = activeIds.associateWith { activeWrites.getValue(it) }

        fun result(rateLimited: Boolean = false): BatchActionResult {
            val counts = mutableMapOf<BatchOutcome, Int>().withDefault { 0 }
            for ((id, write) in attempts) {
                val outcome = write.batchOutcome
                counts[outcome] = counts.getValue(outcome) + 1
                // A readback can allow retry, but it must not restore a cleared selection.
                if (write.receipt.clearSelection) clearedIds += id
            }
            return BatchActionResult(
                id = ++nextBatchResultId,
                action = action,
                sent = counts.getValue(BatchOutcome.Sent),
                queued = counts.getValue(BatchOutcome.Queued),
                deleted = counts.getValue(BatchOutcome.Deleted),
                discarded = counts.getValue(BatchOutcome.Discarded),
                failed = counts.getValue(BatchOutcome.Failed),
                awaitingConfirmation = counts.getValue(BatchOutcome.Unconfirmed),
                notStarted = counts.getValue(BatchOutcome.NotStarted),
                skipped = initiallySkipped + counts.getValue(BatchOutcome.Skipped),
                rateLimited = rateLimited,
                clearedIds = clearedIds,
            )
        }
    }

    private fun prepareBatchWrites(
        batch: BatchReservation,
        ids: List<String>,
        reviewed: Map<String, MailReviewDraft>,
        action: Write,
        afterPolicyCheck: Boolean = false,
    ): BatchWrites? {
        val batchId = batch.id
        if (ids.isEmpty() || mutableBatchActions.value[batchId]?.busy == true) return null
        val index = currentBatchIndex(batchId)
        val activeIds = mutableListOf<String>()
        val clearedIds = linkedSetOf<String>()
        for (id in ids.distinct()) {
            val member = index?.memberOf(id)
            val current = batchRowReview(batchId, id)
            val expected = reviewed[id]
            val eligible =
                if (afterPolicyCheck) approvedBatchMember(batchId, id) != null
                else id !in activeWrites
            if (
                eligible &&
                    member.canWriteBatchMember(
                        current,
                        action,
                        expected,
                        allowActiveWrite = afterPolicyCheck,
                    )
            ) {
                activeIds += id
                continue
            }
            if (afterPolicyCheck) finishWrite(id)
            if (
                expected != null &&
                    current?.summary != expected &&
                    member.canWriteBatchMember(current, action, allowActiveWrite = afterPolicyCheck)
            ) {
                setMemberError(batchId, id, Error.ReviewChanged)
            }
            clearedIds += id
        }
        if (activeIds.isEmpty()) {
            publishBatchResult(batchId, BatchWrites(batch, action, activeIds, clearedIds).result())
            return null
        }
        if (batchReviewStreams.remove(batchId)?.also { it.job.cancel() } != null) {
            batchReviewNeedsRefresh += batchId
            clearBatchReviewStreaming(batchId)
        }
        if (!afterPolicyCheck) beginWrites(activeIds, action, batch)
        return BatchWrites(batch, action, activeIds, clearedIds)
    }

    internal fun sendBatch(
        batchId: String,
        ids: List<String>,
        reviewed: Map<String, MailReviewDraft> = emptyMap(),
        reviewedGmail: Boolean = featureSwitches.snapshot.value[GoogleRemediation] == true,
    ) {
        val writes =
            prepareBatchWrites(BatchReservation(batchId), ids, reviewed, Write.Send) ?: return
        sendReservedBatch(writes, reviewed, reviewedGmail)
    }

    private fun sendReservedBatch(
        writes: BatchWrites,
        reviewed: Map<String, MailReviewDraft>,
        reviewedGmail: Boolean,
    ) {
        val reservation = writes.reservation
        val batchId = reservation.id
        val activeIds = writes.activeIds
        val sequential =
            reviewedGmail &&
                activeIds.any {
                    (reviewed[it] ?: batchRowReview(batchId, it)?.summary)?.provider ==
                        MailDraftProvider.GMAIL
                }
        val generation = batchReviewGeneration(batchId)
        val confirmed = activeIds.associateWith {
            reviewed[it] ?: batchRowReview(batchId, it)?.summary
        }
        if (sequential) forgetInterruptedReview()
        mutableBatchActions.update {
            it +
                (batchId to
                    BatchActionState(
                        active = Write.Send,
                        total = activeIds.size,
                        reviewedSendIds = if (sequential) activeIds else emptyList(),
                    ))
        }
        scope.launch {
            var rateLimited = false
            val refreshIds = linkedSetOf<String>()
            val suppressPendingRefresh = linkedSetOf<String>()

            try {
                if (reservation.authorizationLost) return@launch
                if (!sequential) activeIds.forEach { trackPendingWrite(it) }
                val byId =
                    if (sequential) null
                    else
                        service.sendBatch(activeIds).results.associateBy {
                            it.mailDraftId.lowercase()
                        }
                for ((index, id) in activeIds.withIndex()) {
                    val write = writes.attempts.getValue(id)
                    val item =
                        if (byId != null) byId[id.lowercase()]
                        else {
                            if (
                                batchReviewGeneration(batchId) != generation ||
                                    reservation.authorizationLost ||
                                    rateLimited ||
                                    !reservation.canReviewGmail(Write.Send)
                            ) {
                                break
                            }
                            // Closing the panel must not extend the current step's resume window.
                            val resumeUntil = TimeSource.Monotonic.markNow() + 10.minutes
                            updateBatchProgress(batchId, index, resumeUntil)
                            try {
                                sendMember(reservation, id, confirmed[id], generation)
                            } catch (error: ApiFailure) {
                                currentCoroutineContext().ensureActive()
                                reservation.recordFailure(error)
                                val handled = handleBatchReadFailure(id, write, error)
                                report(error)
                                when {
                                    handled || write.observedStatus != null -> {
                                        rateLimited = error.isMailRateLimited()
                                        null
                                    }
                                    error.isMailRateLimited() ->
                                        MailDraftBatchSendResult(
                                            id,
                                            MailDraftBatchSendOutcome.RATE_LIMITED,
                                        )
                                    !hasDispatchedWrite(id) || error.rejectsReviewedSend() ->
                                        MailDraftBatchSendResult(
                                            id,
                                            MailDraftBatchSendOutcome.FAILED,
                                        )
                                    else -> null
                                }
                            }
                        }
                    when (item?.outcome) {
                        MailDraftBatchSendOutcome.SENT,
                        MailDraftBatchSendOutcome.DELETED -> {
                            val sent = item.outcome == MailDraftBatchSendOutcome.SENT
                            val draft = item.mailDraft
                            if (draft != null) {
                                acceptWriteDraft(id, draft)
                                suppressPendingRefresh += id
                            } else {
                                applyBatchMemberStatus(
                                    id,
                                    if (sent) MailDraftStatus.SENT else MailDraftStatus.DELETED,
                                )
                            }
                            write.receipt = if (sent) BatchOutcome.Sent else BatchOutcome.Deleted
                        }
                        MailDraftBatchSendOutcome.QUEUED -> {
                            if (write.observedStatus != null) continue
                            applyBatchMemberStatus(id, MailDraftStatus.QUEUED)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.Queued
                        }
                        MailDraftBatchSendOutcome.SENDING -> {
                            if (write.observedStatus != null) continue
                            val draft = item.mailDraft
                            if (draft == null) {
                                applyBatchMemberStatus(
                                    id,
                                    MailDraftStatus.SENDING,
                                    Error.SendUnconfirmed,
                                )
                            } else {
                                if (draft.needsReconnect && draft.status == MailDraftStatus.DRAFT) {
                                    unconfirmedWrites.remove(id)
                                    write.receipt = BatchOutcome.Failed
                                    writes.clearedIds += id
                                }
                                acceptWriteDraft(id, draft)
                                suppressPendingRefresh += id
                            }
                        }
                        MailDraftBatchSendOutcome.RATE_LIMITED -> {
                            unconfirmedWrites.remove(id)
                            setMemberError(batchId, id, Error.RateLimited)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.NotStarted
                            rateLimited = true
                        }
                        MailDraftBatchSendOutcome.NOT_STARTED -> {
                            unconfirmedWrites.remove(id)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.NotStarted
                            refreshIds += id
                        }
                        MailDraftBatchSendOutcome.FAILED -> {
                            unconfirmedWrites.remove(id)
                            setMemberError(batchId, id, Error.WriteRejected)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.Failed
                            refreshIds += id
                        }
                        MailDraftBatchSendOutcome.SKIPPED -> {
                            unconfirmedWrites.remove(id)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.Skipped
                            refreshIds += id
                        }
                        null -> Unit
                    }
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                when {
                    error.isMailRateLimited() -> {
                        for (id in activeIds) {
                            val write = writes.attempts.getValue(id)
                            if (write.observedStatus != null) continue
                            unconfirmedWrites.remove(id)
                            setMemberError(batchId, id, Error.RateLimited)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.NotStarted
                        }
                        rateLimited = true
                    }
                    error.isDefinitivelyRejectedMailWrite() -> {
                        reservation.recordFailure(error)
                        for (id in activeIds) {
                            val write = writes.attempts.getValue(id)
                            if (write.observedStatus != null) continue
                            unconfirmedWrites.remove(id)
                            setMemberError(batchId, id, Error.WriteRejected)
                            suppressPendingRefresh += id
                            write.receipt = BatchOutcome.Failed
                        }
                        report(error)
                        if (!reservation.authorizationLost) {
                            for (id in activeIds) {
                                if (writes.attempts.getValue(id).observedStatus == null) {
                                    refreshIds += id
                                }
                            }
                        }
                    }
                    else -> report(error)
                }
            } finally {
                val allowRefresh = !rateLimited && !reservation.authorizationLost
                for (id in activeIds) {
                    finishWrite(
                        id,
                        allowPendingRefresh = allowRefresh && id !in suppressPendingRefresh,
                    )
                }
                val result = writes.result(rateLimited)
                publishBatchResult(batchId, result)
                if (allowRefresh && currentCoroutineContext().isActive) {
                    for (id in refreshIds) {
                        if (drafts.isVisible(id)) onDraftChanged(id)
                    }
                    val refreshBatchAfterSend =
                        result.queued == 0 &&
                            result.awaitingConfirmation == 0 &&
                            batchId in visibleBatches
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

    private fun trackPendingWrite(id: String): WriteAttempt {
        val write = activeWrites.getValue(id)
        write.receipt = BatchOutcome.Unconfirmed
        unconfirmedWrites[id] = write
        return write
    }

    private suspend fun submitReviewed(
        id: String,
        messageId: String,
        answer: GmailAnswer?,
        action: GmailAction,
    ): GmailSendResult {
        if (action == GmailAction.Read) {
            // A refresh can invalidate the initial request or an answer to an existing prompt.
            draftReads[id]?.awaitForApproval()
            val result = service.reviewGmail(id, messageId, answer, action)
            // A passive read started during approval must not undo a one-time grant.
            if (result is GmailSendResult.Updated) draftReads[id]?.awaitForApproval()
            return result
        }
        val write = trackPendingWrite(id)
        val result = service.reviewGmail(id, messageId, answer, action)
        // A prompt or decline did not write locally. Another device may already have acted.
        if (result !is GmailSendResult.Updated && write.observedStatus == null) {
            unconfirmedWrites.remove(id)
            write.receipt = BatchOutcome.NotStarted
        }
        return result
    }

    private suspend fun sendDirect(id: String): MailDraft {
        trackPendingWrite(id)
        return service.send(id)
    }

    private suspend fun sendMember(
        reservation: BatchReservation,
        id: String,
        expected: MailReviewDraft?,
        generation: Long,
    ): MailDraftBatchSendResult? {
        val batchId = reservation.id
        val initialMember = approvedBatchMember(batchId, id)
        val initialReview = batchRowReview(batchId, id)
        if (
            !initialMember.canWriteBatchMember(
                initialReview,
                Write.Send,
                expected = expected,
                allowActiveWrite = true,
            )
        ) {
            return MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.SKIPPED)
        }
        val cached = mutable.value[id]?.draft
        val fresh =
            cached?.takeIf {
                it.gmailReview == GmailReviewState.READY &&
                    (expected == null || it.toReviewDraft() == expected)
            } ?: permits.withPermit { service.get(id) }
        currentCoroutineContext().ensureActive()
        val member = approvedBatchMember(batchId, id)
        if (
            batchReviewGeneration(batchId) != generation ||
                reservation.authorizationLost ||
                !reservation.canReviewGmail(Write.Send)
        )
            return MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.NOT_STARTED)
        if (member == null || !member.isAvailable) {
            return MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.SKIPPED)
        }
        val effectiveStatus = member.effectiveStatus(fresh)
        if (
            fresh.toReviewDraft() != expected ||
                cached != null && cached.detailAvailable && cached != fresh ||
                effectiveStatus != MailDraftStatus.DRAFT ||
                !Entry(fresh).canSend ||
                fresh.provider == MailDraftProvider.GMAIL && fresh.gmailMessageId.isNullOrBlank()
        ) {
            acceptWriteDraft(id, fresh)
            if (fresh.isReviewableDraft(effectiveStatus)) {
                setMemberError(batchId, id, Error.ReviewChanged)
            }
            return MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.SKIPPED)
        }
        val result =
            if (fresh.provider == MailDraftProvider.GMAIL)
                reviewedSend.review(id, fresh, batchId, GmailAction.Send)
            else sendDirect(id)
        if (result == null && hasDispatchedWrite(id)) return null
        // Approval on another device can advance the send without a local submission.
        if (result?.status?.isInFlight == true && !hasDispatchedWrite(id)) trackPendingWrite(id)
        val outcome =
            when (result?.status) {
                null ->
                    if (
                        batchReviewGeneration(batchId) != generation ||
                            reservation.authorizationLost ||
                            !reservation.canReviewGmail(Write.Send)
                    )
                        MailDraftBatchSendOutcome.NOT_STARTED
                    else MailDraftBatchSendOutcome.SKIPPED
                MailDraftStatus.SENT -> MailDraftBatchSendOutcome.SENT
                MailDraftStatus.QUEUED -> MailDraftBatchSendOutcome.QUEUED
                MailDraftStatus.DELETED -> MailDraftBatchSendOutcome.DELETED
                MailDraftStatus.DRAFT -> {
                    if (!result.needsReconnect && result != fresh) {
                        unconfirmedWrites.remove(id)
                        acceptWriteDraft(id, result)
                        if (result.isReviewableDraft()) {
                            setMemberError(batchId, id, Error.ReviewChanged)
                        }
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
        val reservation = BatchReservation(batchId)
        val writes = prepareBatchWrites(reservation, ids, reviewed, Write.Delete) ?: return
        val activeIds = writes.activeIds
        val hasGmailReview = activeIds.any {
            (reviewed[it] ?: batchRowReview(batchId, it)?.summary)?.gmailReview != null
        }
        fun canContinue() =
            !reservation.authorizationLost &&
                (!hasGmailReview || reservation.canReviewGmail(Write.Delete))

        mutableBatchActions.update {
            it +
                (batchId to
                    BatchActionState(
                        active = Write.Delete,
                        completed = 0,
                        total = activeIds.size,
                    ))
        }
        val generation = batchReviewGeneration(batchId)
        scope.launch {
            var rateLimited = false
            val refreshIds = linkedSetOf<String>()
            var index = 0
            try {
                while (index < activeIds.size && canContinue()) {
                    val id = activeIds[index++]
                    val write = writes.attempts.getValue(id)
                    val member = approvedBatchMember(batchId, id)
                    val current = batchRowReview(batchId, id)
                    val summary = current?.summary
                    if (
                        summary == null ||
                            !member.canWriteBatchMember(
                                current,
                                Write.Delete,
                                expected = reviewed[id],
                                allowActiveWrite = true,
                            )
                    ) {
                        write.receipt = BatchOutcome.Skipped
                        finishWrite(id)
                        updateBatchProgress(batchId, index)
                        continue
                    }
                    var stopLoop = false
                    var allowPendingRefresh = true
                    try {
                        if (summary.gmailReview != null) {
                            val expected = reviewed[id] ?: summary
                            val fresh =
                                mutable.value[id]?.draft?.takeIf {
                                    it.gmailReview == GmailReviewState.READY &&
                                        it.toReviewDraft() == expected
                                } ?: permits.withPermit { service.get(id) }
                            currentCoroutineContext().ensureActive()
                            if (!canContinue()) break
                            val currentMember = approvedBatchMember(batchId, id)
                            val effectiveStatus = currentMember.effectiveStatus(fresh)
                            if (batchReviewGeneration(batchId) != generation) {
                                writes.clearedIds += id
                                stopLoop = true
                                allowPendingRefresh = false
                            } else if (currentMember == null || !currentMember.isAvailable) {
                                write.receipt = BatchOutcome.Skipped
                                allowPendingRefresh = false
                            } else if (
                                fresh.toReviewDraft() != expected ||
                                    fresh.gmailReview != GmailReviewState.READY ||
                                    effectiveStatus != MailDraftStatus.DRAFT ||
                                    !Entry(fresh).canDelete
                            ) {
                                acceptWriteDraft(id, fresh)
                                if (fresh.isReviewableDraft(effectiveStatus)) {
                                    setMemberError(batchId, id, Error.ReviewChanged)
                                }
                                write.receipt = BatchOutcome.Skipped
                                allowPendingRefresh = false
                            } else {
                                val result =
                                    reviewedSend.review(id, fresh, batchId, GmailAction.Trash)
                                if (
                                    result?.gmailReview == GmailReviewState.TRASHING &&
                                        !hasDispatchedWrite(id)
                                ) {
                                    trackPendingWrite(id)
                                }
                                if (result != null) acceptWriteDraft(id, result)
                                if (result?.gmailReview == GmailReviewState.TRASHED) {
                                    write.receipt = BatchOutcome.Discarded
                                } else if (
                                    result?.gmailReview != GmailReviewState.TRASHING &&
                                        canContinue() &&
                                        !hasDispatchedWrite(id)
                                ) {
                                    write.receipt = BatchOutcome.Skipped
                                }
                                stopLoop = batchReviewGeneration(batchId) != generation
                                allowPendingRefresh = result == null && !stopLoop
                            }
                        } else {
                            val result = deleteDirect(id, summary.provider)
                            write.receipt =
                                when (result.status) {
                                    MailDraftStatus.DELETED -> BatchOutcome.Discarded
                                    MailDraftStatus.DRAFT -> BatchOutcome.Failed
                                    null -> BatchOutcome.Unconfirmed
                                    else -> BatchOutcome.Skipped
                                }
                            if (result.needsReconnect) writes.clearedIds += id
                            val failure = result.verificationFailure
                            if (failure != null) {
                                rateLimited = failure.isMailRateLimited()
                                reservation.recordFailure(failure)
                                stopLoop = rateLimited || reservation.authorizationLost
                            }
                            allowPendingRefresh = failure != null && !stopLoop
                        }
                    } catch (error: ApiFailure) {
                        currentCoroutineContext().ensureActive()
                        reservation.recordFailure(error)
                        when {
                            handleBatchReadFailure(id, write, error) ||
                                write.observedStatus != null -> {
                                rateLimited = error.isMailRateLimited()
                                stopLoop = rateLimited || reservation.authorizationLost
                            }
                            error.isMailRateLimited() -> {
                                unconfirmedWrites.remove(id)
                                setMemberError(batchId, id, Error.RateLimited)
                                allowPendingRefresh = false
                                write.receipt = BatchOutcome.NotStarted
                                rateLimited = true
                                stopLoop = true
                            }
                            error.isAuthorizationLostFailure() -> {
                                unconfirmedWrites.remove(id)
                                setMemberError(batchId, id, Error.WriteRejected)
                                allowPendingRefresh = false
                                write.receipt = BatchOutcome.Failed
                                stopLoop = true
                            }
                            (if (summary.gmailReview != null)
                                !hasDispatchedWrite(id) || error.rejectsReviewedSend()
                            else error.isDefinitivelyRejectedMailWrite()) -> {
                                unconfirmedWrites.remove(id)
                                setMemberError(batchId, id, Error.WriteRejected)
                                allowPendingRefresh = false
                                write.receipt = BatchOutcome.Failed
                                refreshIds += id
                            }
                        }
                        report(error)
                    } finally {
                        finishWrite(
                            id,
                            allowPendingRefresh =
                                allowPendingRefresh && !reservation.authorizationLost,
                        )
                    }
                    if (stopLoop) break
                    updateBatchProgress(batchId, index)
                }
            } finally {
                val allowRefresh = !rateLimited && !reservation.authorizationLost
                for (remaining in index until activeIds.size) {
                    finishWrite(activeIds[remaining], allowPendingRefresh = allowRefresh)
                }
                publishBatchResult(batchId, writes.result(rateLimited))
                if (allowRefresh && currentCoroutineContext().isActive) {
                    for (id in refreshIds) {
                        if (drafts.isVisible(id)) onDraftChanged(id)
                    }
                    val needsReviewStream =
                        (refreshIds.isNotEmpty() || batchReviewNeedsRefresh.remove(batchId)) &&
                            batchId in reviewingBatches &&
                            batchId !in pausedBatches
                    if (batchId in visibleBatches) {
                        if (needsReviewStream) batchReviewNeedsRefresh += batchId
                        refreshBatch(batchId)
                    } else if (needsReviewStream) {
                        startBatchReviewStream(batchId, force = true)
                    }
                }
            }
        }
    }

    private fun updateBatchProgress(
        batchId: String,
        completed: Int,
        resumeUntil: TimeMark? = null,
    ) {
        mutableBatchActions.update { actions ->
            val current = actions[batchId] ?: return@update actions
            if (!current.busy) return@update actions
            actions + (batchId to current.copy(completed = completed, resumeUntil = resumeUntil))
        }
    }

    private fun publishBatchResult(batchId: String, result: BatchActionResult) {
        mutableBatchActions.update { actions ->
            if (batchId in visibleBatches || batchId in reviewingBatches) {
                actions + (batchId to BatchActionState(result = result))
            } else {
                actions - batchId
            }
        }
        releaseInactiveBatch(batchId)
        if (result.clearedIds.isNotEmpty()) {
            updateExistingBatchReview(batchId) {
                val next = it.selectedIds - result.clearedIds
                if (next == it.selectedIds) it else it.copy(selectedIds = next)
            }
        }
        pruneBatchReviewSelections()
    }

    private data class DeleteResult(
        val status: MailDraftStatus?,
        val needsReconnect: Boolean = false,
        val verificationFailure: ApiFailure? = null,
    )

    private suspend fun deleteDirect(id: String, provider: MailDraftProvider): DeleteResult {
        val write = trackPendingWrite(id)
        try {
            service.delete(id)
        } finally {
            if (provider == MailDraftProvider.OUTLOOK) retireProvisionalReads(id, write)
        }
        if (write.observedStatus != null) return DeleteResult(write.observedStatus)
        if (provider != MailDraftProvider.OUTLOOK) {
            val draft = mutable.value[id]?.draft
            if (draft == null) applyBatchMemberStatus(id, MailDraftStatus.DELETED)
            else acceptWriteDraft(id, draft.withStatus(MailDraftStatus.DELETED))
            return DeleteResult(MailDraftStatus.DELETED)
        }

        // An Outlook acknowledgement can also mean the user needs to reconnect.
        write.outlookDeleteAcknowledged = true
        val verified =
            try {
                permits.withPermit {
                    if (write.readInvalidated) return DeleteResult(write.observedStatus)
                    service.get(id)
                }
            } catch (error: ApiFailure) {
                currentCoroutineContext().ensureActive()
                readFailure(id, error)
                return DeleteResult(
                    write.observedStatus,
                    mutable.value[id]?.draft?.needsReconnect == true,
                    error,
                )
            }
        currentCoroutineContext().ensureActive()
        if (write.readInvalidated || write.observedStatus?.isTerminal == true)
            return DeleteResult(write.observedStatus)
        acceptWriteDraft(id, verified)
        return DeleteResult(verified.status, verified.needsReconnect)
    }

    private fun retireProvisionalReads(id: String, write: WriteAttempt) {
        // A read can return the provisional status even after the DELETE response was lost.
        cancelRead(id)
        if (drafts.isVisible(id) && id !in mutable.value) put(id, Entry(writing = Write.Delete))
        for (read in batchReads.values) read.outlookDeletes[id] = write
        for ((batchId, stream) in batchReviewStreams) {
            if (currentBatchMember(batchId, id) != null) stream.outlookDeletes += id
        }
    }

    private fun markWriteForActiveStreams(id: String) {
        for ((batchId, stream) in batchReviewStreams) {
            if (currentBatchMember(batchId, id) != null) stream.writesAcknowledgedDuringStream += id
        }
    }

    private fun beginWrites(ids: List<String>, action: Write, batch: BatchReservation? = null) {
        for (id in ids) activeWrites[id] = WriteAttempt(action, batch)
        for (id in ids) {
            cancelGmailRead(id)
            mutable.value[id]?.let { entry ->
                val writing =
                    entry.copy(
                        writing = action,
                        error = if (entry.showWriteActions) null else entry.error,
                    )
                put(id, writing)
                if (writing.defersRefresh) cancelRead(id)
            }
            updateAllBatchMemberReviews(id) { it.copy(writing = action, error = null) }
        }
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
        activeWrites.remove(id)
        pruneBatchReviewSelectionsForDraft(id)
        if (drafts.takePending(id) && allowPendingRefresh) onDraftChanged(id)
    }

    private suspend fun gmailReviewRequired(id: String): Boolean? {
        featureSwitches.snapshot.value[GoogleRemediation]?.let {
            return it
        }
        return try {
            GoogleRemediation in featureSwitches.read()
        } catch (error: ApiFailure) {
            currentCoroutineContext().ensureActive()
            if (error.isWorkspaceSessionFailure()) throw error
            // A failed policy check blocks this send without revoking the draft itself.
            val reason = if (error.isMailRateLimited()) Error.RateLimited else Error.WriteRejected
            updateFailedDraft(id) { it.copy(error = reason) }
            updateAllBatchMemberReviews(id) { it.copy(error = reason) }
            null
        }
    }

    private fun mutate(id: String, reviewed: MailDraft, sending: Boolean) {
        val current = detailForAction(id) ?: return
        val allowed = if (sending) current.canSend else current.canDelete
        if (
            current.draft != reviewed ||
                !allowed ||
                id in mutableRetrying.value ||
                id in activeWrites
        )
            return
        if (sending || reviewed.gmailReview != null) openReviews += id
        val denialVersion = featureSwitches.snapshot.value.denialVersion
        val writing = if (sending) Write.Send else Write.Delete
        beginWrites(listOf(id), writing)
        val write = activeWrites.getValue(id)
        scope.launch {
            var gmailReview = false
            try {
                val fresh =
                    try {
                        // Google can grant one read. The reviewed endpoints verify this exact
                        // revision.
                        if (reviewed.gmailReview == GmailReviewState.READY) reviewed
                        else permits.withPermit { service.get(id) }
                    } catch (error: ApiFailure) {
                        currentCoroutineContext().ensureActive()
                        readFailure(id, error)
                        return@launch
                    }
                if (!write.approved) return@launch
                if (fresh != reviewed) {
                    acceptWriteDraft(id, fresh)
                    if (fresh.isReviewableDraft()) {
                        put(id, Entry(fresh, Error.ReviewChanged, writing = writing))
                        updateAllBatchMemberReviews(id) { it.copy(error = Error.ReviewChanged) }
                    }
                    return@launch
                }
                if (sending || fresh.gmailReview != null) {
                    if (
                        fresh.provider == MailDraftProvider.GMAIL &&
                            featureSwitches.snapshot.value.denialVersion != denialVersion
                    )
                        return@launch
                    gmailReview =
                        fresh.gmailReview != null ||
                            fresh.provider == MailDraftProvider.GMAIL &&
                                (gmailReviewRequired(id) ?: return@launch)
                    if (!write.approved || gmailReview && id !in openReviews) return@launch
                    if (gmailReview && fresh.gmailMessageId.isNullOrBlank()) {
                        put(id, Entry(fresh, Error.ReviewChanged, writing = writing))
                        return@launch
                    }
                    val result =
                        if (gmailReview)
                            reviewedSend.review(
                                id,
                                fresh,
                                null,
                                if (sending) GmailAction.Send else GmailAction.Trash,
                            )
                        else sendDirect(id)
                    if (write.observedStatus != null && result?.status?.isTerminal != true)
                        return@launch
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
                        acceptWriteDraft(id, result)
                        if (!write.readInvalidated && result.isReviewableDraft()) {
                            put(id, Entry(result, Error.ReviewChanged, writing = writing))
                        }
                        return@launch
                    }
                    if (result.needsReconnect && result.status == MailDraftStatus.DRAFT) {
                        unconfirmedWrites.remove(id)
                    }
                    acceptWriteDraft(id, result)
                } else {
                    deleteDirect(id, fresh.provider)
                }
            } catch (error: ApiFailure) {
                if (write.observedStatus != null && !error.isAuthorizationLostFailure()) {
                    currentCoroutineContext().ensureActive()
                    report(error)
                    return@launch
                }
                if (gmailReview && !hasDispatchedWrite(id)) {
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
                val clearCached = error.isAuthorizationLostFailure()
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
                        accessLoss = it.accessLoss ?: AccessLoss.Draft.takeIf { forbidden },
                        error = message,
                    )
                }
                report(error)
                // A confirmed temporary provider failure doesn't need its own readback.
                if (temporaryFailure == null && !clearCached) drafts.requestPending(id)
            } finally {
                openReviews.remove(id)
                finishWrite(id)
            }
        }
    }

    private fun put(id: String, entry: Entry) {
        mutable.update { it + (id to entry) }
        pruneBatchReviewSelectionsForDraft(id)
        reconcileDraftReview(id)
    }

    private fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}

private fun Throwable.isMailDraftUnavailable(): Boolean =
    this is ApiFailure.Http && (status == 403 || status == 404)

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
