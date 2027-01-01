@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class WorkspaceCredentialsTest {
    private val auth = FakeAuthentication()
    private var current = true

    private fun TestScope.credentials(
        verification: Deferred<Unit>? = null,
        scope: CoroutineScope = backgroundScope,
    ) =
        WorkspaceCredentials(auth, auth.session, scope, verification) {
            if (!current) throw CancellationException("Workspace retired")
        }

    @Test
    fun cachedAccessGatesBothTokensAndRequirementsAndSkipsUnneededChallenges() = runTest {
        val access = CompletableDeferred<Unit>()
        val provider = credentials(access)
        var checked = false
        val token = async { provider.token() }
        val action = async {
            provider.reverify {
                checked = true
                false
            }
        }
        runCurrent()
        assertEquals(0, auth.reads)
        assertFalse(checked)

        access.complete(Unit)
        assertEquals("original", token.await())
        action.await()
        assertTrue(checked)
        assertEquals(0, auth.challenges)
    }

    @Test
    fun concurrentRejectionsReuseTheCredentialRenewedByTheFirstCaller() = runTest {
        val provider = credentials()
        val first = async { provider.renew("original") }
        val second = async { provider.renew("original") }
        runCurrent()
        assertEquals(1, auth.renewals)

        auth.renewed.complete("replacement")
        assertEquals("replacement", first.await())
        assertEquals("replacement", second.await())
        assertEquals(1, auth.renewals)
    }

    @Test
    fun retirementDuringRenewalRejectsTheLateCredential() = runTest {
        val provider = credentials()
        val renewal = async { provider.renew("original") }
        runCurrent()
        assertEquals(1, auth.renewals)
        current = false
        auth.renewed.complete("late")
        assertTrue(runCatching { renewal.await() }.exceptionOrNull() is CancellationException)
    }

    @Test
    fun retirementDuringTheRequirementReadRejectsTheActionEvenWithoutAChallenge() = runTest {
        val required = CompletableDeferred<Boolean>()
        val provider = credentials()
        val action =
            async(start = CoroutineStart.UNDISPATCHED) { provider.reverify { required.await() } }
        current = false
        required.complete(false)
        assertTrue(runCatching { action.await() }.exceptionOrNull() is CancellationException)
        assertEquals(0, auth.challenges)
    }

    @Test
    fun retirementBeforeOwnerDispatchPreventsPresentation() = runTest {
        val provider = credentials()
        val action = async(start = CoroutineStart.UNDISPATCHED) { provider.reverify { true } }
        current = false
        runCurrent()
        assertEquals(0, auth.challenges)
        assertTrue(runCatching { action.await() }.exceptionOrNull() is CancellationException)
    }

    private fun TestScope.startPair(
        provider: WorkspaceCredentials,
    ): Pair<Deferred<Result<Unit>>, Deferred<Result<Unit>>> {
        fun request() = async { runCatching { provider.reverify { true } } }
        val pair = request() to request()
        runCurrent()
        assertEquals(1, auth.challenges)
        return pair
    }

    @Test
    fun verifySharesActiveChallengeAcrossConcurrentCallers() = runTest {
        val provider = credentials()
        val (first, second) = startPair(provider)
        auth.firstChallenge.complete(Unit)
        first.await().getOrThrow()
        second.await().getOrThrow()
        assertEquals(1, auth.challenges)

        provider.reverify { true }
        assertEquals(2, auth.challenges)
    }

    @Test
    fun cancellingOneWaiterLeavesSharedChallengeRunningForSibling() = runTest {
        val (first, second) = startPair(credentials())
        first.cancelAndJoin()
        runCurrent()
        assertFalse(auth.challengeCancelled)
        assertFalse(second.isCompleted)

        auth.firstChallenge.complete(Unit)
        second.await().getOrThrow()
        assertFalse(auth.challengeCancelled)
    }

    @Test
    fun cancellingAllWaitersCancelsUnderlyingReverification() = runTest {
        val provider = credentials()
        val (first, second) = startPair(provider)
        first.cancelAndJoin()
        second.cancelAndJoin()
        runCurrent()
        assertTrue(auth.challengeCancelled)

        provider.reverify { true }
        assertEquals(2, auth.challenges)
    }

    @Test
    fun cancelledReverificationPropagatesCancellationToAllWaitersAndAllowsRetry() = runTest {
        val provider = credentials()
        val (first, second) = startPair(provider)
        auth.firstChallenge.cancel()
        assertTrue(first.await().exceptionOrNull() is CancellationException)
        assertTrue(second.await().exceptionOrNull() is CancellationException)

        provider.reverify { true }
        assertEquals(2, auth.challenges)
    }

    @Test
    fun failedReverificationPropagatesFailureToAllWaitersWithoutCancellingScope() = runTest {
        val scope =
            CoroutineScope(
                Job(backgroundScope.coroutineContext.job) + StandardTestDispatcher(testScheduler),
            )
        val provider = credentials(scope = scope)
        val (first, second) = startPair(provider)
        val failure = ApiFailure.Network(IOException("offline"))
        auth.firstChallenge.completeExceptionally(failure)
        assertSame(failure, first.await().exceptionOrNull())
        assertSame(failure, second.await().exceptionOrNull())
        assertTrue(scope.isActive)

        provider.reverify { true }
        assertEquals(2, auth.challenges)
    }

    private class FakeAuthentication : Authentication {
        val session = NativeSession("user-a", "session-a", "org-a", active = true)
        override val state =
            MutableStateFlow(
                AuthenticationState(initialized = true, session = session, complete = true),
            )
        private var credential = "original"
        val renewed = CompletableDeferred<String>()
        val firstChallenge = CompletableDeferred<Unit>()
        var reads = 0
        var renewals = 0
        var challenges = 0
        var challengeCancelled = false

        override suspend fun token(expected: NativeSession): String {
            assertEquals(session, expected)
            reads++
            return credential
        }

        override suspend fun renewToken(expected: NativeSession): String {
            assertEquals(session, expected)
            renewals++
            credential = renewed.await()
            return credential
        }

        override suspend fun reverify(expected: NativeSession) {
            assertEquals(session, expected)
            challenges++
            if (challenges == 1) {
                try {
                    firstChallenge.await()
                } catch (cancelled: CancellationException) {
                    challengeCancelled = true
                    throw cancelled
                }
            }
        }

        override fun initialize() = error("Unexpected initialization")

        override suspend fun refresh(expected: NativeSession) = error("Unexpected refresh")

        override suspend fun memberships(expected: NativeSession) = error("Unexpected memberships")

        override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) =
            error("Unexpected switch")

        override suspend fun signOut(expected: NativeSession) = error("Unexpected sign-out")
    }
}
