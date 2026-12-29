package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ChatReadCoordinatorTest {
    private val reads = ChatReadCoordinator()
    private val first = HistoryReadBoundary("one", 1, "2026-11-13T00:00:00.000Z")
    private val second = HistoryReadBoundary("two", 2, "2026-11-13T00:01:00.000Z")

    private fun ChatReadCoordinator.Visit.display(
        boundary: HistoryReadBoundary,
        project: () -> (() -> Unit)? = { null },
        submit: suspend () -> Unit,
    ) {
        display(
            boundary,
            onAdmitted = project,
            write = {
                submit()
                true
            },
            onResult = {},
            onFailure = { throw it },
        )
    }

    @Test
    fun unreadWaitsOnlyForTheActiveAttemptAndStopsTheOldVisit() = runTest {
        val writes = mutableListOf<String>()
        val response = CompletableDeferred<Unit>()
        val visit = reads.beginVisit("chat", this)
        visit.display(first) {
            writes += "first"
            response.await()
            throw ApiFailure.Network(ConnectException())
        }
        runCurrent()
        visit.display(second) { writes += "queued" }
        val manual = reads.beginManualWrite("chat")
        reads.markUnread("chat")
        launch {
            reads.awaitSubmission("chat")
            writes += "unread"
            manual.close()
        }
        runCurrent()
        assertEquals(listOf("first"), writes)
        response.complete(Unit)
        runCurrent()
        assertEquals(listOf("first", "unread"), writes)
        visit.display(second) { writes += "old visit" }
        reads.beginVisit("chat", this).display(second) { writes += "reopened" }
        runCurrent()
        assertEquals(listOf("first", "unread", "reopened"), writes)
        advanceUntilIdle()
        assertEquals(listOf("first", "unread", "reopened"), writes)
    }

    @Test
    fun reopeningDuringUndoKeepsTheQueuedReadAndLaterDisplays() = runTest {
        val writes = mutableListOf<String>()
        val response = CompletableDeferred<Unit>()
        val unread = CompletableDeferred<Unit>()
        val original = reads.beginVisit("chat", this)
        original.display(first) {
            writes += "first"
            response.await()
        }
        runCurrent()
        val manual = reads.beginManualWrite("chat")
        launch {
            reads.awaitSubmission("chat")
            // Undo checks its target after the earlier submission completes.
            reads.markUnread("chat")
            writes += "undo"
            unread.await()
            manual.close()
        }
        runCurrent()
        original.close()
        val reopened = reads.beginVisit("chat", this)
        reopened.display(first) { writes += "reopened" }
        response.complete(Unit)
        runCurrent()
        assertEquals(listOf("first", "undo"), writes)
        unread.complete(Unit)
        runCurrent()
        reopened.display(second) { writes += "later" }
        runCurrent()
        assertEquals(listOf("first", "undo", "reopened", "later"), writes)
    }

    @Test
    fun aReopenedChatWaitsForManualCompletionWhileAnotherChatCanWrite() = runTest {
        val writes = mutableListOf<String>()
        val manual = reads.beginManualWrite("a")
        reads.markUnread("a")
        val reopened = reads.beginVisit("a", this)
        reopened.display(first) { writes += "a1" }
        runCurrent()
        reopened.display(second) { writes += "a2" }
        reads.beginVisit("b", this).display(first) { writes += "b1" }
        runCurrent()
        assertEquals(listOf("b1"), writes)
        manual.close()
        advanceUntilIdle()
        assertEquals(listOf("b1", "a2"), writes)
    }

    @Test
    fun retirementWithdrawsTheActiveAndQueuedDisplaysAndIsolatesTheNextWorkspace() = runTest {
        val response = CompletableDeferred<Unit>()
        val visible = mutableSetOf<String>()
        val receipts = mutableListOf<String>()
        fun project(id: String): () -> Unit {
            visible += id
            return { visible.remove(id) }
        }
        val old = reads.beginVisit("chat", this)
        old.display(first, { project("first") }) {
            response.await()
            receipts += "first"
        }
        runCurrent()
        old.display(second, { project("second") }) { receipts += "second" }
        reads.close()
        val replacement = ChatReadCoordinator()
        replacement.beginVisit("chat", this).display(first) { receipts += "replacement" }
        response.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptySet<String>(), visible)
        assertEquals(listOf("replacement"), receipts)
    }
}
