package ai.okou.android.chat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Shared by the list and conversation on the workspace's main dispatcher. */
class ChatReadCoordinator : AutoCloseable {
    private val manual = mutableMapOf<String, CompletableDeferred<Unit>>()
    private val visits = mutableMapOf<String, Visit>()
    private val queues = mutableMapOf<String, Queue>()

    /** Register before publishing the row action, so a newly opened visit waits for it. */
    fun beginManualWrite(threadId: String): AutoCloseable {
        val done = CompletableDeferred<Unit>()
        manual[threadId] = done
        return AutoCloseable {
            manual.remove(threadId)
            done.complete(Unit)
        }
    }

    /** An unread action waits for the request on the wire, never its retry delay. */
    suspend fun awaitSubmission(threadId: String) {
        queues[threadId]?.submission?.join()
    }

    fun markUnread(threadId: String) {
        // Undo may finish validation after a new visit has already queued a read behind it.
        val write = manual.getValue(threadId)
        fun precedesWrite(visit: Visit) = visit.openedDuring !== write
        visits[threadId]?.takeIf(::precedesWrite)?.close()
        stopPending(threadId, ::precedesWrite)
    }

    fun stopPending(threadId: String) = stopPending(threadId) { true }

    private inline fun stopPending(threadId: String, shouldStop: (Visit) -> Boolean) {
        val queue = queues[threadId] ?: return
        queue.next?.let { if (shouldStop(it.visit)) queue.replaceNext(null) }
        queue.active?.let { if (shouldStop(it.visit)) it.stop() }
    }

    fun observeHistory(threadId: String, boundary: HistoryReadBoundary?) {
        val queue = queues[threadId] ?: return
        if (boundary == null) return
        queue.next?.observe(boundary)
        queue.active?.observe(boundary)
    }

    fun receiptOverlapsNewerEvent(threadId: String): Boolean =
        queues[threadId]?.active?.overlapsNewerEvent == true

    fun beginVisit(threadId: String, workspaceScope: CoroutineScope): Visit =
        Visit(threadId, workspaceScope).also { visits[threadId] = it }

    /** Closing a visit ends admission. An admitted display can finish after navigation. */
    inner class Visit
    internal constructor(
        private val threadId: String,
        private val workspaceScope: CoroutineScope,
    ) : AutoCloseable {
        internal val openedDuring: Job? = manual[threadId]

        fun display(
            boundary: HistoryReadBoundary,
            onAdmitted: () -> (() -> Unit)?,
            write: suspend () -> Boolean,
            onResult: (Boolean) -> Unit,
            onFailure: (Exception) -> Unit,
        ) {
            if (visits[threadId] !== this) return
            val existing = queues[threadId]
            val outstanding = existing?.next ?: existing?.active
            // An unchanged terminal in this visit keeps its projection and retry budget.
            if (
                outstanding != null &&
                    !outstanding.stopped.isCompleted &&
                    outstanding.visit === this &&
                    outstanding.boundary == boundary
            )
                return
            val display =
                Display(this, boundary, manual[threadId], onAdmitted(), write, onResult, onFailure)
            val queue =
                queues.getOrPut(threadId) {
                    Queue(workspaceScope.launch(start = CoroutineStart.LAZY) { drain(threadId) })
                }
            queue.replaceNext(display)
            queue.job.start()
        }

        override fun close() {
            visits.remove(threadId, this)
        }
    }

    private suspend fun drain(threadId: String) {
        val queue = queues.getValue(threadId)
        try {
            while (true) {
                val display = queue.next ?: break
                queue.next = null
                queue.active = display
                try {
                    submit(threadId, queue, display)
                } finally {
                    queue.active = null
                    display.discard()
                }
            }
        } finally {
            queues.remove(threadId)
            queue.replaceNext(null)
        }
    }

    private suspend fun submit(threadId: String, queue: Queue, display: Display) {
        display.precedingWrite?.join()
        val marked =
            try {
                ChatWriteRetries().run(awaitRetired = display.stopped::await) {
                    if (display.stopped.isCompleted || queue.next != null || threadId in manual)
                        return@run false
                    val submission = CompletableDeferred<Unit>()
                    queue.submission = submission
                    try {
                        display.write()
                    } finally {
                        queue.submission = null
                        submission.complete(Unit)
                    }
                }
            } catch (cancelled: CancellationException) {
                // A retired retry must release the queue for a reopened visit.
                if (!display.stopped.isCompleted) throw cancelled
                false
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                display.onFailure(error)
                return
            }
        currentCoroutineContext().ensureActive()
        display.onResult(marked)
    }

    override fun close() {
        visits.clear()
        queues.values.toList().forEach { queue ->
            queue.job.cancel()
            queue.active?.discard()
            queue.replaceNext(null)
        }
        queues.clear()
    }

    private class Queue(val job: Job) {
        var submission: Job? = null
        var active: Display? = null
        var next: Display? = null

        fun replaceNext(display: Display?) {
            val previous = next
            next = display
            previous?.discard()
        }
    }

    private class Display(
        val visit: Visit,
        val boundary: HistoryReadBoundary,
        val precedingWrite: Job?,
        private var discardProjection: (() -> Unit)?,
        val write: suspend () -> Boolean,
        val onResult: (Boolean) -> Unit,
        val onFailure: (Exception) -> Unit,
    ) {
        val stopped = CompletableDeferred<Unit>()
        var overlapsNewerEvent = false

        fun stop() {
            discard()
            stopped.complete(Unit)
        }

        fun observe(latest: HistoryReadBoundary) {
            if (latest.seqId <= boundary.seqId) return
            // A timestamp alone can no longer distinguish the displayed prefix.
            if (latest.watermark <= boundary.watermark) {
                overlapsNewerEvent = true
                discard()
            }
            stopped.complete(Unit)
        }

        fun discard() {
            discardProjection?.invoke()
            discardProjection = null
        }
    }
}
