package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.writeDidNotExecute
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/** Runs chat-event mutations in the list model's workspace scope. */
internal class ChatRowMutationOwner(
    private val service: ChatListService,
    private val projection: ChatListProjection,
    private val dispatcher: CoroutineDispatcher,
    private val wallMillis: () -> Long,
    private val requireCurrent: suspend () -> Unit,
    private val onFailure: (Exception) -> Unit,
    private val publishRows: () -> Unit,
    private val awaitListRead: suspend (needsRead: () -> Boolean) -> Unit,
) {
    class Submission(
        val action: ChatRowAction,
        val edits: List<ChatRowEdit>,
        val submittedCount: Int,
        val targetMissing: Boolean,
        val connectionFailed: Boolean,
        val alreadySatisfied: Boolean,
        val recoverByTarget: Boolean,
        val renameAcknowledged: Boolean,
        val uncertainEdit: ChatRowEdit?,
    )

    class Confirmation(val failure: ChatRowActionFailure?, val ownWriteConfirmed: Boolean)

    enum class Rollback {
        Rejected,
        ConnectionFailed,
        MissingTarget,
        CheckMissingDelete,
    }

    suspend fun prepareEdits(
        threadId: String,
        action: ChatRowAction,
        value: String?,
        pinOrderLock: ChatPinOrderLock?,
        threads: List<ConfirmedChat>,
        eventId: String?,
    ): List<ChatRowEdit> {
        val orders =
            when (action) {
                ChatRowAction.Pin ->
                    withContext(dispatcher) {
                        val order =
                            ChatPinOrder.first(threads, checkNotNull(pinOrderLock).projectId)
                        listOf(ChatPinOrderUpdate(threadId, order))
                    }
                ChatRowAction.MovePinUp,
                ChatRowAction.MovePinDown ->
                    withContext(dispatcher) {
                        val lock = checkNotNull(pinOrderLock)
                        ChatPinOrder.move(
                            threads,
                            lock.projectId,
                            threadId,
                            checkNotNull(lock.moveTargetId),
                            before = action == ChatRowAction.MovePinUp,
                        )
                    }
                ChatRowAction.MoveProject ->
                    return listOf(
                        ChatRowEdit(threadId, newProjectOperationId(wallMillis()), action, value),
                    )
                else -> return listOf(ChatRowEdit(threadId, eventId ?: newEventId(), action, value))
            }
        return orders.map { ChatRowEdit(it.threadId, newEventId(), action, it.pinOrder) }
    }

    suspend fun submit(
        action: ChatRowAction,
        edits: List<ChatRowEdit>,
        optimistic: Boolean,
        publishOptimistic: () -> Unit = publishRows,
        acknowledgeRead: suspend () -> Unit,
    ): Submission {
        var submittedCount = 0
        var targetMissing = false
        var connectionFailed = false
        var alreadySatisfied = false
        var renameAcknowledged = false
        var uncertainEdit: ChatRowEdit? = null
        val retries = if (optimistic && action.recoversInBackground) ChatWriteRetries() else null
        try {
            requireCurrent()
            if (edits.isNotEmpty()) {
                projection.addEdits(edits, optimistic)
                if (optimistic) publishOptimistic()
            }
            if (action == ChatRowAction.Unmute) acknowledgeRead()
            // Submit the tied suffix first so it keeps its order on partial failure.
            for (edit in edits.asReversed()) {
                requireCurrent()
                submittedCount++
                if (retries == null) {
                    write(edit)
                    if (action == ChatRowAction.Rename) {
                        requireCurrent()
                        renameAcknowledged = true
                        if (projection.acknowledgeRename(edit)) publishRows()
                    }
                } else
                    retries.run { retrying ->
                        requireCurrent()
                        if (retrying && !projection.hasUnsettledEdits(listOf(edit))) {
                            alreadySatisfied = true
                        } else if (retrying && projection.settleConfirmedTargets(listOf(edit))) {
                            alreadySatisfied = true
                            publishRows()
                        } else {
                            val cursor = checkNotNull(projection.confirmedCheckpoint).cursor
                            write(edit)
                            requireCurrent()
                            projection.acknowledgeRowEdit(edit, cursor)
                        }
                    }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            requireCurrent()
            targetMissing = error is ApiFailure.Http && error.status == 404
            connectionFailed = error is ApiFailure.Network && error.connectionFailed
            // Resource-level denials and missing targets do not retire the workspace session.
            if (error.isWorkspaceSessionFailure()) onFailure(error)
            requireCurrent()
            // Rename keeps the confirmed title and ends even when delivery was ambiguous.
            if (
                submittedCount > 0 && (action == ChatRowAction.Rename || error.rejectsEdit(action))
            ) {
                submittedCount--
            } else if (submittedCount > 0) {
                uncertainEdit = edits[edits.size - submittedCount]
            }
        }
        return Submission(
            action,
            edits,
            submittedCount,
            targetMissing,
            connectionFailed,
            alreadySatisfied,
            retries != null,
            renameAcknowledged,
            uncertainEdit,
        )
    }

    fun discardRejected(submission: Submission): Rollback? {
        val rejected = submission.edits.dropLast(submission.submittedCount)
        val confirmedElsewhere =
            submission.recoverByTarget && projection.settleConfirmedTargets(rejected)
        if (!projection.discardEdits(rejected)) {
            if (confirmedElsewhere) publishRows()
            return null
        }
        return when {
            submission.connectionFailed -> Rollback.ConnectionFailed
            !submission.targetMissing -> Rollback.Rejected
            submission.action == ChatRowAction.Delete -> Rollback.CheckMissingDelete
            else -> Rollback.MissingTarget
        }
    }

    suspend fun confirm(
        submission: Submission,
        rollback: Rollback?,
        conversationId: String?,
        feedbackWorkflowId: String?,
        feedbackInSearch: Boolean,
    ): Confirmation {
        requireCurrent()
        val edits = submission.edits.takeLast(submission.submittedCount)
        val missingDeleteTarget =
            if (rollback == Rollback.CheckMissingDelete) submission.edits.single().threadId
            else null
        val needsRead = {
            projection.hasUnsettledEdits(edits) ||
                missingDeleteTarget?.let(projection::hasConfirmedThread) == true
        }
        val canOfferUndo = edits.isNotEmpty() && !submission.alreadySatisfied
        if (!needsRead()) return Confirmation(null, canOfferUndo)
        // Even when a response is lost, the original event ID can confirm the write.
        awaitListRead(needsRead)
        requireCurrent()
        if (missingDeleteTarget != null) {
            // A concurrent deletion can make the requested result canonical after a 404.
            return Confirmation(
                if (projection.hasConfirmedThread(missingDeleteTarget))
                    ChatRowActionFailure(
                        submission.action,
                        conversationId = conversationId,
                        feedbackWorkflowId = feedbackWorkflowId,
                        feedbackInSearch = feedbackInSearch,
                    )
                else null,
                false,
            )
        }
        val confirmedElsewhere =
            submission.recoverByTarget && projection.settleConfirmedTargets(edits)
        val rolledBackUnknown =
            submission.uncertainEdit?.let { projection.discardEdits(listOf(it)) } == true
        if (confirmedElsewhere || rolledBackUnknown) publishRows()
        val settled = projection.confirmEdits(edits)
        // A move that never reached its requested rank write already reported failure.
        // Its attempted rank edits still need event reconciliation.
        return if (rolledBackUnknown && rollback == null)
            Confirmation(
                ChatRowActionFailure(
                    submission.action,
                    conversationId = conversationId,
                    feedbackWorkflowId = feedbackWorkflowId,
                    feedbackInSearch = feedbackInSearch,
                ),
                false,
            )
        else {
            // Successful write responses remain valid when the canonical list read is late.
            val archiveAcknowledged =
                submission.uncertainEdit == null &&
                    (submission.action == ChatRowAction.Archive ||
                        submission.action == ChatRowAction.Unarchive)
            Confirmation(
                null,
                canOfferUndo &&
                    !rolledBackUnknown &&
                    (archiveAcknowledged || settled && !confirmedElsewhere),
            )
        }
    }

    private suspend fun write(edit: ChatRowEdit) {
        val (threadId, eventId, action, value) = edit
        when (action) {
            ChatRowAction.Mute,
            ChatRowAction.Unmute ->
                service.setMuted(threadId, action == ChatRowAction.Mute, eventId)
            ChatRowAction.Archive,
            ChatRowAction.Unarchive ->
                service.setArchived(threadId, action == ChatRowAction.Archive, eventId)
            ChatRowAction.Rename -> service.renameThread(threadId, checkNotNull(value), eventId)
            ChatRowAction.MoveProject -> service.moveThreadToProject(threadId, value, eventId)
            ChatRowAction.Delete -> service.deleteThread(threadId, eventId)
            ChatRowAction.Pin,
            ChatRowAction.Unpin -> service.setPinned(threadId, value, eventId)
            ChatRowAction.MovePinUp,
            ChatRowAction.MovePinDown ->
                service.reorderPinnedThread(threadId, checkNotNull(value), eventId)
            ChatRowAction.MarkRead,
            ChatRowAction.MarkUnread -> error("Read state is separate")
        }
    }

    private fun newEventId() = UUID.randomUUID().toString()

    private fun Exception.rejectsEdit(action: ChatRowAction): Boolean =
        when (this) {
            is ApiFailure.Http ->
                when (status) {
                    402 -> action == ChatRowAction.Delete
                    409 -> action == ChatRowAction.MoveProject
                    else -> writeDidNotExecute()
                }
            else -> writeDidNotExecute()
        }
}
