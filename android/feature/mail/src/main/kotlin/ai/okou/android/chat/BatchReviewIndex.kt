package ai.okou.android.chat

import ai.okou.android.chat.MailDraftModel.BatchMemberReview
import ai.okou.android.chat.MailDraftModel.Entry
import ai.okou.android.chat.MailDraftModel.Write

/**
 * Memoize one immutable result per panel. Any observed map can follow any other, including after a
 * skipped composition. Action callbacks keep the snapshot that produced their labels.
 */
internal class BatchReviewIndex(
    private val members: List<MailDraftBatchMember>,
    private val byId: Map<String, MailDraftBatchMember>,
    private val details: Map<String, Entry>,
) {
    private var cached: Snapshot? = null

    fun snapshot(
        reviews: BatchMemberReviewMap,
        selectedIds: Set<String>,
        filter: MailBatchFilter,
    ): Snapshot {
        val old = cached
        if (
            old != null &&
                old.reviews === reviews &&
                old.selectedIds === selectedIds &&
                old.filter == filter
        ) {
            return old
        }
        return Snapshot(reviews, selectedIds, filter, old).also { cached = it }
    }

    inner class Snapshot(
        val reviews: BatchMemberReviewMap,
        val selectedIds: Set<String>,
        val filter: MailBatchFilter,
        previous: Snapshot?,
    ) {
        var draftCount: Int = previous?.draftCount ?: 0
            private set

        var sentCount: Int = previous?.sentCount ?: 0
            private set

        var readyCount: Int = previous?.readyCount ?: 0
            private set

        var selectedCount: Int = previous?.selectedCount ?: 0
            private set

        private var terminalCount: Int = previous?.terminalCount ?: 0
        val allTerminal: Boolean
            get() = members.isNotEmpty() && terminalCount == members.size

        val filteredMembers: List<MailDraftBatchMember>

        init {
            var reuseFilter = previous?.filter == filter
            if (previous == null) {
                for (row in members) count(row, review(row.mailDraftId), 1)
            } else {
                reviews.forEachChangeFrom(previous.reviews) { id, before, after ->
                    val row = byId[id] ?: return@forEachChangeFrom
                    val oldGroup = count(row, resolveBatchRowReview(before, details[id]), -1)
                    val newGroup = count(row, resolveBatchRowReview(after, details[id]), 1)
                    if (oldGroup != newGroup && (oldGroup == filter || newGroup == filter)) {
                        reuseFilter = false
                    }
                }
                if (previous.selectedIds !== selectedIds) {
                    selectedCount = selectedIds.count { id ->
                        byId[id].canWriteBatchMember(review(id), Write.Send)
                    }
                }
            }
            filteredMembers =
                when {
                    filter == MailBatchFilter.All -> members
                    previous != null && reuseFilter -> previous.filteredMembers
                    else -> members.filter { row -> row.group(review(row.mailDraftId)) == filter }
                }
        }

        private fun count(
            row: MailDraftBatchMember,
            item: BatchMemberReview?,
            delta: Int,
        ): MailBatchFilter? {
            if (row.effectiveReviewStatus(item?.summary)?.isTerminal == true) terminalCount += delta
            val group = row.group(item)
            if (group == MailBatchFilter.Drafts) draftCount += delta
            if (group == MailBatchFilter.Sent) sentCount += delta
            if (row.canWriteBatchMember(item, Write.Send)) {
                readyCount += delta
                if (row.mailDraftId in selectedIds) selectedCount += delta
            }
            return group
        }

        fun review(id: String): BatchMemberReview? = resolveBatchRowReview(reviews[id], details[id])

        fun readyIds(): List<String> = members.mapNotNull { row ->
            row.mailDraftId.takeIf { row.canWriteBatchMember(review(it), Write.Send) }
        }

        fun selectedDrafts(): List<Pair<String, MailReviewDraft>> =
            members.selectedBatchDrafts(selectedIds, ::review)
    }
}

private fun MailDraftBatchMember.group(review: BatchMemberReview?): MailBatchFilter? {
    if (review?.unavailable == true) return null
    return when (effectiveReviewStatus(review?.summary)) {
        MailDraftStatus.DRAFT -> MailBatchFilter.Drafts
        MailDraftStatus.SENT -> MailBatchFilter.Sent
        else -> null
    }
}
