package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApiHeaders.CHAT_THREAD_USAGE_RUN_LIMIT
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRunUsageTest {
    @Test
    fun unrelatedChangesDoNotStartReadsOrSetRevisionsForUnopenedChats() = runTest {
        val reads = mutableListOf<String>()
        val store = usageStore { thread, _ ->
            reads += thread
            emptyMap()
        }

        store.invalidate()
        val initial = showRun(store, "selected")
        repeat(1_000) { store.invalidate("other-$it") }
        runCurrent()
        assertEquals(listOf("selected"), reads)
        assertEquals(initial.revision, showRun(store, "other-0").revision)
        assertEquals(initial.revision, showRun(store, "other-999").revision)
        store.close()
    }

    @Test
    fun targetedChangesExpireWithEvictedRunsButRefreshRetainedEmptyResults() = runTest {
        var settled = false
        val reads = mutableListOf<String>()
        val store = usageStore { thread, _ ->
            reads += thread
            if (settled) mapOf("run" to usage(42)) else emptyMap()
        }
        val viewport = Any()

        val chats = (1..2 * CHAT_THREAD_USAGE_RUN_LIMIT + 50).map { "chat-$it" }
        for (chat in chats) {
            showRun(store, chat, viewport)
            store.hide(viewport)
            store.invalidate(chat)
        }
        runCurrent()
        assertEquals(chats, reads)

        settled = true
        val retained = chats[chats.lastIndex - 1]
        store.historyChanged(retained, setOf("run"))
        assertNull(store.state.value.results.getValue("run").usage)
        assertEquals(usage(42), showRun(store, retained).usage)
        store.invalidate(chats.first())
        assertEquals(RunUsageResult(0L, usage(42)), showRun(store, chats.first()))
        assertEquals(chats + retained + chats.first(), reads)
        store.close()
    }

    @Test
    fun historyPruningKeepsTheRevisionUntilTheLastDependentRunIsRemoved() = runTest {
        var credits = 1L
        val store = usageStore { _, ids -> ids.associateWith { usage(credits) } }
        val viewport = Any()
        store.historyChanged("chat", setOf("first", "second"))
        store.show("chat", viewport, listOf("first", "second"))
        runCurrent()
        store.hide(viewport)
        store.invalidate("chat")

        credits = 2L
        store.historyChanged("chat", setOf("second"))
        store.show("chat", viewport, listOf("second"))
        runCurrent()
        assertEquals(usage(2), store.state.value.results.getValue("second").usage)

        store.historyChanged("chat", emptySet())
        store.historyChanged("chat", setOf("second"))
        runCurrent()
        assertEquals(RunUsageResult(0L, usage(2)), store.state.value.results["second"])
        store.close()
    }

    @Test
    fun targetedChangeSupersedesTheFirstReadBeforeAnyRunIsCached() = runTest {
        val first = CompletableDeferred<Unit>()
        val refresh = CompletableDeferred<Unit>()
        var calls = 0
        val store = usageStore { _, _ ->
            val attempt = ++calls
            if (attempt == 1) first.await() else refresh.await()
            mapOf("run" to usage(attempt.toLong()))
        }
        store.historyChanged("chat", setOf("run"))
        store.show("chat", Any(), listOf("run"))
        runCurrent()
        store.invalidate("chat")
        first.complete(Unit)
        runCurrent()
        assertTrue(store.state.value.results.isEmpty())
        refresh.complete(Unit)
        runCurrent()
        assertEquals(usage(2), store.state.value.results.getValue("run").usage)
        store.close()
    }

    @Test
    fun hidingTheOnlyPendingReadReleasesItsTargetedChange() = runTest {
        val pending = CompletableDeferred<Unit>()
        val store = usageStore { _, _ ->
            pending.await()
            mapOf("run" to usage(5))
        }
        val viewport = Any()
        store.historyChanged("chat", setOf("run"))
        store.show("chat", viewport, listOf("run"))
        runCurrent()
        store.invalidate("chat")
        store.hide(viewport)
        pending.complete(Unit)
        runCurrent()

        assertTrue(store.state.value.results.isEmpty())
        assertEquals(RunUsageResult(0L, usage(5)), showRun(store, "chat"))
        store.close()
    }

    @Test
    fun visibleTerminatedRunsAreBatchedAndCacheIsScopedToTheirThread() = runTest {
        val visible = (1..CHAT_THREAD_USAGE_RUN_LIMIT + 2).map { "run-$it" }
        val terminated = visible.toSet()
        val requests = mutableListOf<Pair<String, List<String>>>()
        val store =
            ConversationRunUsageStore(
                service = { thread, ids ->
                    requests += thread to ids
                    ids.associateWith { usage(0) }
                },
                scope = this,
                authorized = { true },
                onFailure = { throw it },
                onDenied = { _, error -> throw error },
            )
        val viewport = Any()
        store.historyChanged("thread", terminated + "out-of-view")
        store.show("thread", viewport, visible + "active")
        advanceUntilIdle()
        assertEquals(visible.chunked(CHAT_THREAD_USAGE_RUN_LIMIT).map { "thread" to it }, requests)
        assertEquals(0L, store.state.value.results.getValue(visible.first()).usage?.totalCredits)

        store.hide(viewport)
        store.show("thread", Any(), visible.take(1))
        advanceUntilIdle()
        assertEquals(2, requests.size)

        store.historyChanged("another", terminated)
        store.show("another", Any(), visible.take(1))
        advanceUntilIdle()
        assertEquals("another" to visible.take(1), requests.last())
        store.historyChanged("thread", terminated)
        assertEquals(0L, store.state.value.results.getValue(visible.first()).usage?.totalCredits)
        store.close()
    }

    @Test
    fun resyncRefreshesCachedAmountsAndEmptyResultsWhenTheirChatIsVisibleAgain() = runTest {
        val reads = mutableListOf<String>()
        var firstChat = CompletableDeferred(mapOf("paid" to usage(10)))
        var otherCredits = 5L
        val store =
            ConversationRunUsageStore(
                service = { thread, ids ->
                    reads += thread
                    if (thread == "A") firstChat.await().filterKeys { it in ids }
                    else ids.associateWith { usage(otherCredits) }
                },
                scope = this,
                authorized = { true },
                onFailure = { throw it },
                onDenied = { _, error -> throw error },
            )
        fun show(thread: String, vararg runs: String) {
            store.historyChanged(thread, runs.toSet())
            store.show(thread, Any(), runs.toList())
            runCurrent()
        }

        show("A", "paid", "empty")
        show("B", "other")
        firstChat = CompletableDeferred()
        otherCredits = 20L
        store.invalidate()
        runCurrent()
        assertEquals(listOf("A", "B", "B"), reads)
        assertEquals(usage(20), store.state.value.results.getValue("other").usage)

        show("A", "paid", "empty")
        assertEquals(usage(10), store.state.value.results.getValue("paid").usage)
        assertNull(store.state.value.results.getValue("empty").usage)
        firstChat.complete(mapOf("paid" to usage(148), "empty" to usage(42)))
        runCurrent()
        assertEquals(usage(148), store.state.value.results.getValue("paid").usage)
        assertEquals(usage(42), store.state.value.results.getValue("empty").usage)

        otherCredits = 30L
        store.invalidate("B")
        show("A", "paid", "empty")
        assertEquals(listOf("A", "B", "B", "A"), reads)
        show("B", "other")
        assertEquals(usage(30), store.state.value.results.getValue("other").usage)
        store.close()
    }

    @Test
    fun invalidationsDoNotPublishOlderResponsesAndKeepTheLastConfirmedAmountDuringRefresh() =
        runTest {
            val blocked = CompletableDeferred<Unit>()
            val finalRead = CompletableDeferred<Unit>()
            var calls = 0
            val store =
                ConversationRunUsageStore(
                    service = { _, _ ->
                        val attempt = ++calls
                        when (attempt) {
                            2 -> blocked.await()
                            3 -> finalRead.await()
                        }
                        mapOf("run" to usage(attempt.toLong()))
                    },
                    scope = this,
                    authorized = { true },
                    onFailure = { throw it },
                    onDenied = { _, error -> throw error },
                )
            store.historyChanged("thread", setOf("run"))
            store.show("thread", Any(), listOf("run"))
            runCurrent()
            store.invalidate("thread")
            runCurrent()
            store.invalidate()
            assertEquals(RunUsageResult(0L, usage(1)), store.state.value.results["run"])
            blocked.complete(Unit)
            runCurrent()
            assertEquals(3, calls)
            assertEquals(RunUsageResult(0L, usage(1)), store.state.value.results["run"])

            finalRead.complete(Unit)
            runCurrent()
            assertEquals(RunUsageResult(2L, usage(3)), store.state.value.results["run"])
            store.historyChanged("thread", emptySet())
            assertTrue(store.state.value.results.isEmpty())
            store.close()
        }

    @Test
    fun unavailableUsageEndsAfterThreeAttemptsAndAnInvalidationCanRecover() = runTest {
        var calls = 0
        val store =
            ConversationRunUsageStore(
                service = { _, _ ->
                    if (++calls <= 3) throw http(503)
                    mapOf("run" to usage(4))
                },
                scope = this,
                authorized = { true },
                onFailure = {},
                onDenied = { _, error -> throw error },
            )
        store.historyChanged("thread", setOf("run"))
        store.show("thread", Any(), listOf("run"))
        advanceUntilIdle()
        assertEquals(3, calls)
        assertEquals(RunUsageResult(0L, null), store.state.value.results["run"])

        store.invalidate("thread")
        advanceUntilIdle()
        assertEquals(RunUsageResult(1L, usage(4)), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun aDeniedReadClearsItsThreadAndARetiredOwnerCannotPublishLateAmounts() = runTest {
        val release = CompletableDeferred<Unit>()
        val denied = mutableListOf<String>()
        var calls = 0
        val store =
            ConversationRunUsageStore(
                service = { _, _ ->
                    when (++calls) {
                        2 -> throw http(404)
                        3 -> withContext(NonCancellable) { release.await() }
                    }
                    mapOf("run" to usage(15))
                },
                scope = this,
                authorized = { true },
                onFailure = { throw it },
                onDenied = { thread, _ -> denied += thread },
            )
        store.historyChanged("thread", setOf("run"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        assertEquals(15L, store.state.value.results["run"]?.usage?.totalCredits)

        store.invalidate("thread")
        runCurrent()
        assertEquals(listOf("thread"), denied)
        assertTrue(store.state.value.results.isEmpty())

        store.historyChanged("thread", setOf("run"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        assertEquals(3, calls)
        store.close()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(ConversationUsageSnapshot(), store.state.value)
    }

    private fun TestScope.showRun(
        store: ConversationRunUsageStore,
        thread: String,
        viewport: Any = Any(),
    ): RunUsageResult {
        store.historyChanged(thread, setOf("run"))
        store.show(thread, viewport, listOf("run"))
        runCurrent()
        return store.state.value.results.getValue("run")
    }

    private fun TestScope.usageStore(service: ConversationRunUsageService) =
        ConversationRunUsageStore(
            service = service,
            scope = this,
            authorized = { true },
            onFailure = { throw it },
            onDenied = { _, error -> throw error },
        )

    private fun usage(amount: Long) =
        SettledRunUsage(CanonicalInteger1, amount, "settled", emptyList())

    private fun http(status: Int) = ApiFailure.Http(status, null, null, null)
}
