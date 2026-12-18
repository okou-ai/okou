package ai.okou.android.auth

import com.clerk.api.Clerk
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.session.ReverificationConfig
import com.clerk.ui.reverification.ReverificationCancellationException
import com.clerk.ui.reverification.ReverificationResult
import com.clerk.ui.reverification.reverify
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal suspend fun presentClerkReverification(): ReverificationOutcome =
    classifyClerkReverificationResult(Clerk.reverify(ReverificationConfig.Strict))

internal fun classifyClerkReverificationResult(
    result: ClerkResult<ReverificationResult, Nothing>,
): ReverificationOutcome =
    when (result) {
        is ClerkResult.Success -> ReverificationOutcome.Verified
        is ClerkResult.Failure ->
            when (val cause = result.throwable) {
                is ReverificationCancellationException -> ReverificationOutcome.Cancelled
                is IllegalStateException -> ReverificationOutcome.Unavailable
                is IOException -> ReverificationOutcome.NetworkFailure(cause)
                else -> ReverificationOutcome.Failed(cause)
            }
    }

/** Shares one active reverification challenge across concurrent callers in one workspace. */
internal class SessionReverification(private val scope: CoroutineScope) {
    private class ActiveChallenge(val work: Deferred<Result<Unit>>, var waiters: Int = 0)

    private val lock = Mutex()
    private var active: ActiveChallenge? = null

    suspend fun verify(authentication: Authentication, session: NativeSession) {
        currentCoroutineContext().ensureActive()
        val challenge =
            lock.withLock {
                val existing = active?.takeIf { !it.work.isCompleted }
                if (existing != null) {
                    existing.waiters++
                    existing
                } else {
                    val work =
                        scope.async(start = CoroutineStart.LAZY) {
                            try {
                                authentication.reverify(session)
                                Result.success(Unit)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                Result.failure(error)
                            }
                        }
                    ActiveChallenge(work, waiters = 1).also {
                        active = it
                        work.start()
                    }
                }
            }
        try {
            challenge.work.await().getOrThrow()
        } finally {
            withContext(NonCancellable) {
                lock.withLock {
                    challenge.waiters--
                    if (challenge.waiters == 0) {
                        if (active === challenge) active = null
                        if (!challenge.work.isCompleted) challenge.work.cancel()
                    }
                }
            }
        }
    }
}
