package ai.okou.android.auth

import ai.okou.android.api.WorkspaceTokenProvider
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

/** One provider per workspace owner. Only the app can confirm the captured authorization. */
class WorkspaceCredentials(
    private val authentication: Authentication,
    private val session: NativeSession,
    scope: CoroutineScope,
    private val verification: Deferred<Unit>?,
    private val requireCurrent: () -> Unit,
) : WorkspaceTokenProvider {
    private val renewal = Mutex()
    private val reverification =
        SessionReverification(scope) {
            // The workspace can retire before the shared coroutine starts on the owner scope.
            requireCurrent()
            authentication.reverify(session)
        }

    override suspend fun token(): String? = whileCurrent { authentication.token(session) }

    override suspend fun renew(rejectedToken: String): String? = renewal.withLock {
        token()?.takeIf { it != rejectedToken }
            ?: whileCurrent { authentication.renewToken(session) }
    }

    override suspend fun reverify(required: suspend () -> Boolean) {
        if (!whileCurrent(required)) return
        reverification.verify()
        currentCoroutineContext().ensureActive()
        requireCurrent()
    }

    private suspend fun <T> whileCurrent(read: suspend () -> T): T {
        verification?.await()
        requireCurrent()
        val result = read()
        currentCoroutineContext().ensureActive()
        requireCurrent()
        return result
    }
}

/** Shares one active reverification challenge across concurrent callers in one workspace. */
private class SessionReverification(
    private val scope: CoroutineScope,
    private val runChallenge: suspend () -> Unit,
) {
    private class ActiveChallenge(val work: Deferred<Result<Unit>>, var waiters: Int = 1)

    private val lock = Mutex()
    private var active: ActiveChallenge? = null

    suspend fun verify() {
        val challenge = lock.withLock {
            val existing = active?.takeIf { !it.work.isCompleted }
            if (existing != null) {
                existing.waiters++
                existing
            } else {
                val work =
                    scope.async(start = CoroutineStart.LAZY) {
                        try {
                            runChallenge()
                            Result.success(Unit)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                    }
                ActiveChallenge(work).also {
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
