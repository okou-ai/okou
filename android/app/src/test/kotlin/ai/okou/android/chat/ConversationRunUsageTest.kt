package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApiHeaders.CHAT_THREAD_USAGE_RUN_LIMIT
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationRunUsageTest {
    @Test
    fun visibleHintedRunsAreBatchedAndCacheIsScopedToTheirThread() = runTest {
        val visible = (1..CHAT_THREAD_USAGE_RUN_LIMIT + 2).map { "run-$it" }
        val hints = visible.associateWith { "hint-$it" }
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
        store.historyChanged("thread", hints + ("out-of-view" to "later"))
        store.show("thread", viewport, visible + "unhinted")
        advanceUntilIdle()
        assertEquals(visible.chunked(CHAT_THREAD_USAGE_RUN_LIMIT).map { "thread" to it }, requests)
        assertEquals(0L, store.state.value.results.getValue(visible.first()).usage?.totalCredits)

        store.hide(viewport)
        store.show("thread", Any(), visible.take(1))
        advanceUntilIdle()
        assertEquals(2, requests.size)

        store.historyChanged("another", hints)
        store.show("another", Any(), visible.take(1))
        advanceUntilIdle()
        assertEquals("another" to visible.take(1), requests.last())
        store.historyChanged("thread", hints)
        assertEquals(0L, store.state.value.results.getValue(visible.first()).usage?.totalCredits)
        store.close()
    }

    @Test
    fun newerHintsDoNotPublishOlderResponsesAndKeepTheLastConfirmedAmountDuringRefresh() = runTest {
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
        store.historyChanged("thread", mapOf("run" to "first"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        store.historyChanged("thread", mapOf("run" to "second"))
        runCurrent()
        store.historyChanged("thread", mapOf("run" to "third"))
        assertEquals(RunUsageResult("first", usage(1)), store.state.value.results["run"])
        blocked.complete(Unit)
        runCurrent()
        assertEquals(3, calls)
        assertEquals(RunUsageResult("first", usage(1)), store.state.value.results["run"])

        finalRead.complete(Unit)
        runCurrent()
        assertEquals(RunUsageResult("third", usage(3)), store.state.value.results["run"])
        // Revoking the last hint also drops its cached presentation.
        store.historyChanged("thread", emptyMap())
        assertTrue(store.state.value.results.isEmpty())
        store.close()
    }

    @Test
    fun unavailableUsageEndsAfterThreeAttemptsAndANewHintCanRecover() = runTest {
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
        store.historyChanged("thread", mapOf("run" to "first"))
        store.show("thread", Any(), listOf("run"))
        advanceUntilIdle()
        assertEquals(3, calls)
        assertEquals(RunUsageResult("first", null), store.state.value.results["run"])

        store.historyChanged("thread", mapOf("run" to "second"))
        advanceUntilIdle()
        assertEquals(RunUsageResult("second", usage(4)), store.state.value.results["run"])
        store.close()
    }

    @Test
    fun revokingAFailedHintRestoresThePreviouslyCachedHintWithoutStaleFailureState() = runTest {
        var calls = 0
        val store =
            ConversationRunUsageStore(
                service = { _, _ ->
                    if (++calls == 1) mapOf("run" to usage(12)) else throw http(503)
                },
                scope = this,
                authorized = { true },
                onFailure = {},
                onDenied = { _, error -> throw error },
            )
        store.historyChanged("thread", mapOf("run" to "first"))
        store.show("thread", Any(), listOf("run"))
        advanceUntilIdle()
        assertEquals(RunUsageResult("first", usage(12)), store.state.value.results["run"])

        store.historyChanged("thread", mapOf("run" to "second"))
        advanceUntilIdle()
        assertEquals(4, calls)
        assertEquals(RunUsageResult("second", usage(12)), store.state.value.results["run"])

        store.historyChanged("thread", mapOf("run" to "first"))
        advanceUntilIdle()
        assertEquals(4, calls)
        assertEquals(RunUsageResult("first", usage(12)), store.state.value.results["run"])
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
        store.historyChanged("thread", mapOf("run" to "first"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        assertEquals(15L, store.state.value.results["run"]?.usage?.totalCredits)

        store.historyChanged("thread", mapOf("run" to "second"))
        runCurrent()
        assertEquals(listOf("thread"), denied)
        assertTrue(store.state.value.results.isEmpty())

        store.historyChanged("thread", mapOf("run" to "restored"))
        store.show("thread", Any(), listOf("run"))
        runCurrent()
        assertEquals(3, calls)
        store.close()
        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(ConversationUsageSnapshot(), store.state.value)
    }

    private fun usage(amount: Long) =
        SettledRunUsage(CanonicalInteger1, amount, "settled", emptyList())

    private fun http(status: Int) = ApiFailure.Http(status, null, null, null)
}
