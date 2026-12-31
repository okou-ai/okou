package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.generated.*
import ai.okou.android.api.generated.ApiHeaders.CHAT_THREAD_USAGE_RUN_LIMIT
import ai.okou.android.api.httpError
import ai.okou.android.settings.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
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
        expectCurrent { assertEquals(listOf("selected"), reads) }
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
        expectCurrent { assertEquals(chats, reads) }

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
        runStep { store.show("chat", Any(), listOf("run")) }
        store.invalidate("chat")
        runStep { first.complete(Unit) }
        assertTrue(store.state.value.results.isEmpty())
        runStep { refresh.complete(Unit) }
        assertEquals(usage(2), store.state.value.results.getValue("run").usage)
        store.close()
    }

    @Test
    fun unavailableUsageEndsAfterThreeAttemptsAndAnInvalidationCanRecover() = runTest {
        var calls = 0
        val store =
            usageStore(onFailure = {}) { _, _ ->
                if (++calls <= 3) throw httpError(503)
                mapOf("run" to usage(4))
            }
        store.historyChanged("thread", setOf("run"))
        settleAfter { store.show("thread", Any(), listOf("run")) }
        assertEquals(3, calls)
        assertEquals(RunUsageResult(0L, null), store.state.value.results["run"])

        settleAfter { store.invalidate("thread") }
        assertEquals(RunUsageResult(1L, usage(4)), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun aDeniedReadClearsItsThreadAndARetiredOwnerCannotPublishLateAmounts() = runTest {
        val release = CompletableDeferred<Unit>()
        val denied = mutableListOf<String>()
        var calls = 0
        val store =
            usageStore(onDenied = { thread, _ -> denied += thread }) { _, _ ->
                when (++calls) {
                    2 -> throw httpError(404)
                    3 -> withContext(NonCancellable) { release.await() }
                }
                mapOf("run" to usage(15))
            }
        store.historyChanged("thread", setOf("run"))
        runStep { store.show("thread", Any(), listOf("run")) }
        assertEquals(15L, store.state.value.results["run"]?.usage?.totalCredits)

        runStep { store.invalidate("thread") }
        assertEquals(listOf("thread"), denied)
        assertTrue(store.state.value.results.isEmpty())

        store.historyChanged("thread", setOf("run"))
        runStep { store.show("thread", Any(), listOf("run")) }
        assertEquals(3, calls)
        store.close()
        settleAfter { release.complete(Unit) }
        assertEquals(ConversationUsageSnapshot(), store.state.value)
    }

    private fun TestScope.showRun(
        store: ConversationRunUsageStore,
        thread: String,
        viewport: Any = Any(),
    ): RunUsageResult {
        store.historyChanged(thread, setOf("run"))
        runStep { store.show(thread, viewport, listOf("run")) }
        return store.state.value.results.getValue("run")
    }

    private fun TestScope.usageStore(
        onFailure: (Exception) -> Unit = { throw it },
        onDenied: (String, Exception) -> Unit = { _, error -> throw error },
        service: ConversationRunUsageService,
    ) =
        ConversationRunUsageStore(
            service = service,
            scope = this,
            authorized = { true },
            onFailure = onFailure,
            onDenied = onDenied,
            clock = testScheduler.timeSource,
        )

    private fun usage(amount: Long) =
        SettledRunUsage(CanonicalInteger1, amount, "settled", emptyList())
}
