package ai.okou.android.chat

import ai.okou.android.api.generated.ChatEventsEventsItemVariant1
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1Kind
import ai.okou.android.api.generated.SetThreadModelRequest

data class ProvisionalChat(val threadId: String, val projectId: String?)

/** Main-thread owner of the published chat baseline and its optimistic list overlays. */
class ChatListProjection {
    var confirmedCheckpoint: ChatCheckpoint? = null
        private set

    var replayedRows = ReplayedChats(emptyList(), emptyList())
        private set

    var confirmedRows = replayedRows
        private set

    var confirmedRenameIds = emptyMap<String, String>()
        private set

    private enum class RenameAcknowledgement {
        ShowSubmittedName,
        KeepCanonicalName,
    }

    private class PendingRowEdit(
        val edit: ChatRowEdit,
        private val optimistic: Boolean,
        var waitingForTargetChange: Boolean,
        private val renameBaseline: Pair<String?, String?>?,
        val renameSnapshotCursor: ChatCursor?,
    ) {
        // HTTP acknowledgment precedes the first readback. Target recovery starts after it.
        var cursorBeforeAcknowledgedWrite: ChatCursor? = null
        var awaitingRecovery = false
        var confirmedMembershipChanged = false
        var renameAcknowledgement: RenameAcknowledgement? = null

        val visibleEdit: ChatRowEdit?
            get() = edit.takeIf {
                renameAcknowledgement == RenameAcknowledgement.ShowSubmittedName ||
                    optimistic && !(awaitingRecovery && confirmedMembershipChanged)
            }

        fun keepsRenameBaseline(row: ConfirmedChat?): Boolean =
            row != null && row.hidden != true && (row.title to row.renamedAt) == renameBaseline

        val canRecoverByTarget: Boolean
            get() = optimistic && edit.action.recoversInBackground

        fun matchesTarget(row: ConfirmedChat): Boolean =
            !waitingForTargetChange && edit.matchesRecoveryTarget(row)
    }

    private var rowEdits = emptyList<PendingRowEdit>()
    private var detachedProjectIds = emptySet<String>()

    private class PinOrdering(
        val baseline: ReplayedChats,
        val pinEdits: List<ChatRowEdit>,
        val order: ProjectedPinOrder,
    )

    private var pinOrdering: PinOrdering? = null

    private class ModelReceipt(
        val request: SetThreadModelRequest,
        val cursorBeforeWrite: Long,
        val lastEventId: String,
    )

    private val unobservedModelEvents = mutableSetOf<String>()
    private val acknowledgedModels = mutableMapOf<String, List<ModelReceipt>>()

    class OutgoingAttempt internal constructor(internal val threadId: String) {
        internal var sending = true
    }

    private val outgoingActivity = linkedMapOf<String, OutgoingAttempt>()
    var acceptedNewChats = emptyList<ProvisionalChat>()
        private set

    /** An advancing snapshot could skip the events needed to settle these writes. */
    val hasPendingMutations: Boolean
        get() =
            rowEdits.isNotEmpty() ||
                outgoingActivity.isNotEmpty() ||
                unobservedModelEvents.isNotEmpty()

    fun restore(checkpoint: ChatCheckpoint, rows: ReplayedChats) {
        recordMembershipChanges(rows)
        for (pending in rowEdits) {
            if (!pending.waitingForTargetChange) continue
            val row = rows.byRecency.firstOrNull { it.id == pending.edit.threadId }
            if (row != null && !pending.edit.matchesRecoveryTarget(row)) {
                pending.waitingForTargetChange = false
            }
        }
        confirmedCheckpoint = checkpoint
        replayedRows = rows
        confirmedRows =
            if (acknowledgedModels.isEmpty()) rows
            else
                rows.withModelRows(
                    rows.threads
                        .mapNotNull { row ->
                            acknowledgedModels[row.id]?.let { receipts ->
                                row.id to
                                    receipts.fold(row) { chat, receipt ->
                                        chat.withModelEdit(receipt.request)
                                    }
                            }
                        }
                        .toMap(),
                )
        acceptedNewChats = unobservedNewChats(acceptedNewChats)
    }

    fun setDetachedProjects(ids: Set<String>): Boolean {
        if (detachedProjectIds == ids) return false
        detachedProjectIds = ids
        return true
    }

    fun rows(): ReplayedChats {
        val visibleEdits =
            if (rowEdits.isEmpty()) emptyList() else rowEdits.mapNotNull { it.visibleEdit }
        val recentThreads = outgoingActivity.values.toList().asReversed().map { it.threadId }
        val projected =
            if (recentThreads.isEmpty() && visibleEdits.none { it.field == ChatRowField.Pin }) {
                pinOrdering = null
                confirmedRows.withLocalChanges(visibleEdits, recentThreads)
            } else {
                val pinEdits = visibleEdits.filter { it.field == ChatRowField.Pin }
                val cached = pinOrdering?.takeIf {
                    it.baseline === confirmedRows && it.pinEdits == pinEdits
                }
                val rows =
                    confirmedRows.withLocalChanges(visibleEdits, recentThreads, cached?.order)
                if (rows === confirmedRows) {
                    pinOrdering = null
                } else if (cached == null) {
                    pinOrdering =
                        PinOrdering(confirmedRows, pinEdits, ProjectedPinOrder(rows.threads))
                }
                rows
            }
        return if (detachedProjectIds.isEmpty()) projected
        else projected.withoutProjects(detachedProjectIds)
    }

    private fun ReplayedChats.withoutProjects(projectIds: Set<String>): ReplayedChats {
        if (threads.none { it.projectId in projectIds }) return this
        fun detach(row: ConfirmedChat) =
            if (row.projectId in projectIds) row.copy(projectId = null) else row
        return ReplayedChats(threads = threads.map(::detach), byRecency = byRecency.map(::detach))
    }

    fun addEdits(edits: List<ChatRowEdit>, optimistic: Boolean = true) {
        rowEdits =
            rowEdits +
                edits.map { edit ->
                    // An inverse can match the baseline while an older write is still unconfirmed.
                    // Only a changed baseline or the inverse's receipt can confirm that newer
                    // write.
                    val targetAlreadyMatches =
                        optimistic &&
                            edit.action.recoversInBackground &&
                            confirmedRows.byRecency.any {
                                it.id == edit.threadId && edit.matchesRecoveryTarget(it)
                            }
                    val renameBaseline =
                        if (edit.action == ChatRowAction.Rename)
                            confirmedRows.threads
                                .firstOrNull { it.id == edit.threadId }
                                ?.let {
                                    it.title to it.renamedAt
                                }
                        else null
                    val renameSnapshotCursor =
                        confirmedCheckpoint?.snapshotCursor.takeIf { renameBaseline != null }
                    PendingRowEdit(
                        edit,
                        optimistic,
                        targetAlreadyMatches,
                        renameBaseline,
                        renameSnapshotCursor,
                    )
                }
    }

    fun acknowledgeRename(edit: ChatRowEdit): Boolean {
        val pending = rowEdits.firstOrNull { it.edit == edit } ?: return false
        recordConfirmedRename(edit)
        val row = confirmedRows.threads.firstOrNull { it.id == edit.threadId && it.hidden != true }
        // On the same snapshot, a later rename in the feed would already have settled
        // this edit by ID. A replacement snapshot may have compacted that receipt.
        val showSubmittedName =
            row != null &&
                (pending.renameSnapshotCursor == confirmedCheckpoint?.snapshotCursor ||
                    pending.keepsRenameBaseline(row))
        pending.renameAcknowledgement =
            if (showSubmittedName) RenameAcknowledgement.ShowSubmittedName
            else RenameAcknowledgement.KeepCanonicalName
        // A later acknowledged rename supersedes older receipt overlays on this row.
        rowEdits = rowEdits.filterNot {
            it !== pending && it.edit.threadId == edit.threadId && it.renameAcknowledgement != null
        }
        return true
    }

    fun beginModelWrite(threadId: String, request: SetThreadModelRequest) =
        ModelWrite(threadId, request)

    inner class ModelWrite
    internal constructor(
        private val threadId: String,
        private val request: SetThreadModelRequest,
    ) : AutoCloseable {
        // An expired cursor can force a snapshot past this write before HTTP returns.
        private val cursorBeforeWrite = checkNotNull(confirmedCheckpoint).cursor.seqId

        // The tier event follows the model event in the same committed write.
        private val lastEventId = checkNotNull(request.serviceTierEventId)

        init {
            unobservedModelEvents.add(lastEventId)
        }

        /** Replay of the final event can confirm the write while HTTP is still in flight. */
        val awaitingEvent: Boolean
            get() = lastEventId in unobservedModelEvents

        fun acknowledge(): Boolean {
            // A refresh can replay and compact the event before the HTTP response arrives.
            if (!unobservedModelEvents.remove(lastEventId)) return false
            val row =
                confirmedRows.threads.firstOrNull { it.id == threadId && it.hidden != true }
                    ?: return false
            val receipt = ModelReceipt(request, cursorBeforeWrite, lastEventId)
            acknowledgedModels[threadId] = acknowledgedModels[threadId].orEmpty() + receipt
            confirmedRows =
                confirmedRows.withModelRows(mapOf(threadId to row.withModelEdit(request)))
            return true
        }

        override fun close() {
            unobservedModelEvents.remove(lastEventId)
        }
    }

    fun acknowledgeRowEdit(edit: ChatRowEdit, cursorBeforeWrite: ChatCursor) {
        when (edit.field) {
            ChatRowField.Archive,
            ChatRowField.Mute,
            ChatRowField.Pin -> {
                val pending = rowEdits.firstOrNull { it.edit == edit } ?: return
                pending.cursorBeforeAcknowledgedWrite = cursorBeforeWrite
            }
            else -> Unit
        }
    }

    fun acknowledgedEventIds(includeRowEdits: Boolean): Set<String> =
        if (acknowledgedModels.isEmpty() && (!includeRowEdits || rowEdits.isEmpty())) emptySet()
        else
            buildSet {
                if (includeRowEdits)
                    for (pending in rowEdits) {
                        if (
                            pending.renameAcknowledgement != null ||
                                pending.cursorBeforeAcknowledgedWrite != null
                        )
                            add(pending.edit.eventId)
                    }
                for (receipts in acknowledgedModels.values) {
                    for (receipt in receipts) add(receipt.lastEventId)
                }
            }

    fun hasUnsettledEdits(edits: List<ChatRowEdit>) = rowEdits.any { it.edit in edits }

    fun settleConfirmedTargets(edits: List<ChatRowEdit>): Boolean {
        if (edits.isEmpty() || rowEdits.isEmpty()) return false
        val matched = buildSet {
            for (pending in rowEdits) {
                val edit = pending.edit
                val satisfied =
                    edit in edits &&
                        if (edit.action == ChatRowAction.Delete) {
                            !hasConfirmedThread(edit.threadId)
                        } else {
                            confirmedRows.byRecency.any {
                                it.id == edit.threadId && pending.matchesTarget(it)
                            }
                        }
                if (satisfied) add(edit.eventId)
            }
        }
        if (matched.isEmpty()) return false
        settleRowEdits(matched, emptySet())
        return true
    }

    fun discardEdits(edits: List<ChatRowEdit>): Boolean {
        if (!hasUnsettledEdits(edits)) return false
        settleRowEdits(emptySet(), edits.mapTo(hashSetOf()) { it.eventId })
        return true
    }

    fun discardUnconfirmedMovesToMissingProjects(projects: List<ConfirmedProject>): Boolean {
        if (rowEdits.isEmpty()) return false
        // An authoritative Project deletion supersedes a local move into that destination,
        // regardless of whether the original request reached the server.
        val discarded =
            rowEdits
                .filter { pending ->
                    pending.awaitingRecovery &&
                        pending.edit.action == ChatRowAction.MoveProject &&
                        pending.edit.value != null &&
                        projects.none { it.id == pending.edit.value }
                }
                .map { it.edit }
        return discardEdits(discarded)
    }

    fun hasConfirmedThread(threadId: String) = confirmedRows.byRecency.any { it.id == threadId }

    fun confirmEdits(edits: List<ChatRowEdit>): Boolean {
        val unresolved = rowEdits.filter { it.edit in edits }
        unresolved.forEach { it.awaitingRecovery = true }
        return unresolved.isEmpty()
    }

    private fun recordMembershipChanges(rows: ReplayedChats) {
        if (rowEdits.isEmpty()) return
        val moves = rowEdits.filter {
            it.edit.action == ChatRowAction.MoveProject && !it.confirmedMembershipChanged
        }
        if (moves.isEmpty()) return
        val threadIds = moves.mapTo(hashSetOf()) { it.edit.threadId }
        val previous = confirmedRows.membershipFor(threadIds)
        val current = rows.membershipFor(threadIds)
        for (move in moves) {
            val threadId = move.edit.threadId
            // After a confirmed change, an unconfirmed move keeps its receipt identity
            // and yields the displayed grouping to subsequent server state.
            if (threadId !in current || previous[threadId] != current[threadId]) {
                move.confirmedMembershipChanged = true
            }
        }
    }

    private fun ReplayedChats.membershipFor(threadIds: Set<String>): Map<String, String?> =
        buildMap {
            for (row in byRecency) {
                if (row.id in threadIds) put(row.id, row.projectId)
            }
        }

    fun showOutgoing(eventId: String, threadId: String): Boolean {
        if (confirmedCheckpoint?.containsEvent(eventId) == true) return false
        val existing = outgoingActivity[eventId]
        if (existing?.sending == true) return false
        outgoingActivity[eventId] = OutgoingAttempt(threadId)
        return existing == null
    }

    fun completeOutgoing(eventId: String?, rejected: Boolean = false): Boolean {
        if (rejected) return outgoingActivity.remove(eventId) != null
        outgoingActivity[eventId]?.sending = false
        return false
    }

    fun completedOutgoingAttempts(): Map<String, OutgoingAttempt> = outgoingActivity.filterValues {
        !it.sending
    }

    fun retainAcceptedNewChats(chats: List<ProvisionalChat>) {
        acceptedNewChats = unobservedNewChats((chats + acceptedNewChats).distinctBy { it.threadId })
    }

    fun removeMissingAcceptedChat(threadId: String): Boolean {
        val remaining = acceptedNewChats.filterNot { it.threadId == threadId }
        if (remaining.size == acceptedNewChats.size) return false
        acceptedNewChats = remaining
        return true
    }

    private fun unobservedNewChats(chats: List<ProvisionalChat>): List<ProvisionalChat> {
        if (chats.isEmpty()) return chats
        val targets = chats.mapTo(hashSetOf()) { it.threadId }
        val observed = findPresentChatIds(confirmedRows.threads, targets).toMutableSet()
        confirmedCheckpoint?.events?.forEach { event ->
            if (
                event is ChatEventsEventsItemVariant1 &&
                    event.kind == ChatEventsEventsItemVariant1Kind.DELETED &&
                    event.chatThreadId in targets
            )
                observed.add(event.chatThreadId)
        }
        return chats.filterNot { it.threadId in observed }
    }

    class Reconciliation
    internal constructor(
        val rowsChanged: Boolean,
        val replayedModelEvents: Set<String>,
        private val lastAcknowledgedSelection: Map<String, String>,
        private val previousSeq: Long,
        private val read: ChatListSync.Result,
        private val saved: ChatCheckpoint,
    ) {
        /** A final row alone cannot distinguish A from a trip through B and back to A. */
        fun forEachModelSelection(
            threadId: String,
            switchReceipt: String?,
            accept: (String?) -> Unit,
        ) {
            val afterEventId = switchReceipt ?: lastAcknowledgedSelection[threadId]
            var confirmed = afterEventId == null || afterEventId in read.eventIdsBeforeRebase
            fun visit(checkpoint: ChatCheckpoint, since: Long) {
                if (checkpoint.cursor.seqId <= since) return
                if (checkpoint.snapshotCursor.seqId > since) {
                    if (checkpoint.snapshotCursor.eventId == afterEventId) confirmed = true
                    if (confirmed)
                        checkpoint.archive.chatThreads
                            .firstOrNull { it.id == threadId }
                            ?.let { accept(it.selectedModel) }
                }
                val start = checkpoint.events.indexOfLast { it.cursor().seqId <= since } + 1
                for (i in start until checkpoint.events.size) {
                    val event = checkpoint.events[i] as? ChatEventsEventsItemVariant1 ?: continue
                    if (!confirmed) {
                        if (event.id == afterEventId) confirmed = true
                    } else if (
                        event.chatThreadId == threadId &&
                            event.kind == ChatEventsEventsItemVariant1Kind.MODEL_SELECTION_UPDATED
                    ) {
                        accept(event.selectedModel)
                    }
                }
            }
            visit(read.checkpoint, previousSeq)
            // Cache persistence can return a newer checkpoint than the network read.
            if (saved !== read.checkpoint) visit(saved, read.checkpoint.cursor.seqId)
        }
    }

    fun reconcile(
        read: ChatListSync.Result,
        checkpoint: ChatCheckpoint,
        rows: ReplayedChats,
        completedAttempts: Map<String, OutgoingAttempt>,
        acknowledgedBeforeRead: Set<String>,
    ): Reconciliation {
        val previousSeq = confirmedCheckpoint?.cursor?.seqId ?: 0L
        val checkpointChanged = confirmedCheckpoint !== checkpoint
        val editsBefore = rowEdits
        val activityCount = outgoingActivity.size
        val observed =
            if (!hasPendingMutations && acknowledgedModels.isEmpty()) emptySet()
            else
                buildSet {
                    read.checkpoint.snapshotCursor.eventId?.let(::add)
                    read.checkpoint.events.forEach { it.cursor().eventId?.let(::add) }
                    if (checkpoint !== read.checkpoint) {
                        checkpoint.snapshotCursor.eventId?.let(::add)
                        checkpoint.events.forEach { it.cursor().eventId?.let(::add) }
                    }
                    addAll(read.eventIdsBeforeRebase)
                    // A read started after the write returned can cover its ID through
                    // compaction, even if an earlier read already installed this snapshot.
                    for (pending in editsBefore) {
                        val beforeWrite = pending.cursorBeforeAcknowledgedWrite ?: continue
                        if (
                            pending.edit.eventId in acknowledgedBeforeRead &&
                                checkpoint.snapshotCursor.seqId > beforeWrite.seqId
                        )
                            add(pending.edit.eventId)
                    }
                    val deleteTargets =
                        editsBefore
                            .asSequence()
                            .filter { it.edit.action == ChatRowAction.Delete }
                            .mapTo(hashSetOf()) { it.edit.threadId }
                    if (deleteTargets.isNotEmpty()) {
                        val present = findPresentChatIds(rows.byRecency, deleteTargets)
                        for (pending in editsBefore) {
                            val edit = pending.edit
                            if (edit.action == ChatRowAction.Delete && edit.threadId !in present)
                                add(edit.eventId)
                        }
                    }
                    val recoveryTargets =
                        editsBefore
                            .asSequence()
                            .filter { it.awaitingRecovery && it.canRecoverByTarget }
                            .mapTo(hashSetOf()) { it.edit.threadId }
                    if (recoveryTargets.isNotEmpty()) {
                        val byId = findChatsByIds(rows.byRecency, recoveryTargets)
                        for (pending in editsBefore) {
                            if (!pending.awaitingRecovery || !pending.canRecoverByTarget) continue
                            val edit = pending.edit
                            val row = byId[edit.threadId]
                            if (row?.let(pending::matchesTarget) == true) add(edit.eventId)
                        }
                    }
                }
        val replayedModelEvents =
            if (unobservedModelEvents.isEmpty()) emptySet()
            else unobservedModelEvents.intersect(observed)
        if (replayedModelEvents.isNotEmpty()) unobservedModelEvents.removeAll(replayedModelEvents)
        if (hasPendingMutations) {
            settleRowEdits(
                observed,
                supersededRenames(checkpoint, rows, observed, acknowledgedBeforeRead),
            )
            val settledThreads = mutableSetOf<String>()
            for ((id, attempt) in outgoingActivity.entries.toList().asReversed()) {
                if (id in observed || completedAttempts[id] === attempt)
                    settledThreads.add(attempt.threadId)
                if (attempt.threadId in settledThreads) outgoingActivity.remove(id)
            }
        }
        val lastAcknowledgedSelection = mutableMapOf<String, String>()
        val modelsChanged =
            settleModelReceipts(
                checkpoint,
                rows,
                observed,
                acknowledgedBeforeRead,
                lastAcknowledgedSelection,
            )
        if (checkpointChanged || modelsChanged) restore(checkpoint, rows)
        val rowsChanged =
            checkpointChanged ||
                modelsChanged ||
                rowEdits !== editsBefore ||
                outgoingActivity.size != activityCount
        return Reconciliation(
            rowsChanged,
            replayedModelEvents,
            lastAcknowledgedSelection,
            previousSeq,
            read,
            checkpoint,
        )
    }

    private fun settleModelReceipts(
        checkpoint: ChatCheckpoint,
        rows: ReplayedChats,
        observed: Set<String>,
        acknowledgedBeforeRead: Set<String>,
        lastAcknowledgedSelection: MutableMap<String, String>,
    ): Boolean {
        if (acknowledgedModels.isEmpty()) return false
        val byId = findChatsByIds(rows.threads, acknowledgedModels.keys)
        var changed = false
        val iterator = acknowledgedModels.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            val row = byId[entry.key]
            if (row == null || row.hidden == true) {
                iterator.remove()
                changed = true
                continue
            }
            // A covering snapshot may replace the event tail before we see these IDs.
            val settledThrough =
                entry.value.indexOfLast { receipt ->
                    val eventId = receipt.lastEventId
                    eventId in observed ||
                        eventId in acknowledgedBeforeRead &&
                            checkpoint.snapshotCursor.seqId > receipt.cursorBeforeWrite
                }
            // The picker already showed the last HTTP success. Older events cannot
            // invalidate choices made on that model, even if replay is still catching up.
            val last = entry.value.last().lastEventId
            lastAcknowledgedSelection[entry.key] =
                if (settledThrough == entry.value.lastIndex && last !in observed)
                    checkNotNull(checkpoint.snapshotCursor.eventId)
                else last
            if (settledThrough < 0) continue
            val remaining = entry.value.drop(settledThrough + 1)
            if (remaining.isEmpty()) iterator.remove() else entry.setValue(remaining)
            changed = true
        }
        return changed
    }

    private fun ReplayedChats.withModelRows(updated: Map<String, ConfirmedChat>) =
        ReplayedChats(
            threads = threads.map { updated[it.id] ?: it },
            byRecency = byRecency.map { updated[it.id] ?: it },
        )

    private fun supersededRenames(
        checkpoint: ChatCheckpoint,
        rows: ReplayedChats,
        observed: Set<String>,
        acknowledgedBeforeRead: Set<String>,
    ): Set<String> {
        val renameTargets =
            rowEdits
                .asSequence()
                .filter { it.renameAcknowledgement != null && it.edit.eventId !in observed }
                .mapTo(hashSetOf()) { it.edit.threadId }
        if (renameTargets.isEmpty()) return emptySet()
        val byId = findChatsByIds(rows.threads, renameTargets)
        return buildSet {
            for (pending in rowEdits) {
                val (threadId, eventId) = pending.edit
                if (pending.renameAcknowledgement == null || eventId in observed) continue
                val row = byId[threadId]
                // An older incremental page can omit this event. A full read started
                // after acknowledgement can also settle it through an advancing snapshot.
                val coveredBySnapshot =
                    eventId in acknowledgedBeforeRead &&
                        checkpoint.snapshotCursor.seqId >
                            checkNotNull(pending.renameSnapshotCursor).seqId
                if (row == null || row.hidden == true || coveredBySnapshot) add(eventId)
            }
        }
    }

    private fun recordConfirmedRename(edit: ChatRowEdit) {
        val latest = rowEdits.lastOrNull {
            it.edit.threadId == edit.threadId && it.edit.action == ChatRowAction.Rename
        }
        if (latest?.edit == edit) {
            confirmedRenameIds = confirmedRenameIds + (edit.threadId to edit.eventId)
        }
    }

    private fun settleRowEdits(observed: Set<String>, discarded: Set<String>) {
        val settledThrough = mutableMapOf<Pair<String, ChatRowField>, Int>()
        rowEdits.forEachIndexed { index, pending ->
            val edit = pending.edit
            if (edit.eventId in observed) settledThrough[edit.threadId to edit.field] = index
        }
        if (settledThrough.isEmpty() && discarded.isEmpty()) return
        for (index in settledThrough.values) {
            val edit = rowEdits[index].edit
            if (edit.action == ChatRowAction.Rename) recordConfirmedRename(edit)
        }
        rowEdits = rowEdits.filterIndexed { index, pending ->
            val edit = pending.edit
            edit.eventId !in discarded &&
                index > (settledThrough[edit.threadId to edit.field] ?: -1)
        }
    }
}
