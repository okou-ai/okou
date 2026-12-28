package ai.okou.android

import java.util.concurrent.*
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*

suspend fun cancelAndJoinFixtureJobs(jobs: Collection<Job>) {
    jobs.forEach { it.cancel() }
    joinFixtureJobs(jobs)
}

suspend fun joinFixtureJobs(jobs: Collection<Job>) {
    withContext(NonCancellable) {
        // Use a real deadline while runTest drives the owners and HTTP callbacks return from I/O.
        withContext(Dispatchers.Default) { withTimeout(5.seconds) { jobs.joinAll() } }
    }
}

/** Block a worker thread while the test inspects the in-flight request. */
class LatchGate {
    val started = CountDownLatch(1)
    val release = CountDownLatch(1)

    fun hold() {
        started.countDown()
        release.await()
    }

    fun hold(seconds: Long) {
        started.countDown()
        check(release.await(seconds, TimeUnit.SECONDS))
    }
}

inline fun <T> CountDownLatch.signalAndAwait(awaitResult: () -> T): T {
    countDown()
    return awaitResult()
}

inline fun <T> CompletableDeferred<Unit>.signalAndAwait(awaitResult: () -> T): T {
    complete(Unit)
    return awaitResult()
}

inline fun releaseLatches(vararg latches: CountDownLatch, block: () -> Unit) =
    releaseLatchesResult(*latches, block = block)

inline fun <T> releaseLatchesResult(vararg latches: CountDownLatch, block: () -> T): T =
    try {
        block()
    } finally {
        latches.forEach(CountDownLatch::countDown)
    }

/** Signal arrival and suspend the caller until the test releases it. */
class SuspendGate {
    val started = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()

    suspend fun hold() {
        started.complete(Unit)
        release.await()
    }
}

inline fun completeOnExit(vararg gates: CompletableDeferred<Unit>, block: () -> Unit) {
    try {
        block()
    } finally {
        gates.forEach { it.complete(Unit) }
    }
}

inline fun withFixtureScope(context: CoroutineContext, block: (CoroutineScope) -> Unit) {
    val scope = CoroutineScope(context)
    try {
        block(scope)
    } finally {
        scope.cancel()
    }
}

/** Notify a suspending test when a blocking callback arrives, then wait for its release. */
class RequestBarrier(private val timeoutSeconds: Long = 5) {
    private val entered = CompletableDeferred<Unit>()
    val latch = CountDownLatch(1)

    fun hold() {
        entered.complete(Unit)
        check(latch.await(timeoutSeconds, TimeUnit.SECONDS))
    }

    suspend fun await() = entered.await()

    fun release() = latch.countDown()

    suspend fun <T> run(block: suspend () -> T): T =
        try {
            block()
        } finally {
            release()
        }
}
