package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import io.ably.pubsub.types.AblyException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RealtimeTokenBridgeTest {
    @Test
    fun bridgeFetchesFreshJwtStringsAcrossInitialConnectionAndRenewal() = runTest {
        val issued = ArrayDeque(listOf("first-jwt", "renewed-jwt"))
        val errors = mutableListOf<Exception>()
        RealtimeTokenBridge(coroutineContext, { issued.removeFirst() }, errors::add).use { bridge ->
            val first = withContext(Dispatchers.IO) { bridge.getTokenRequest(null) as String }
            val second = withContext(Dispatchers.IO) { bridge.getTokenRequest(null) as String }
            assertEquals("first-jwt", first)
            assertEquals("renewed-jwt", second)
            assertTrue(errors.isEmpty())
        }
    }

    @Test
    fun closingSdkBridgeCancelsHeldRenewalWithoutReportingRetirementAsAnApiFailure() = runTest {
        val started = CompletableDeferred<Unit>()
        val ended = CompletableDeferred<Unit>()
        val errors = mutableListOf<Exception>()
        val parent = SupervisorJob()
        val bridge =
            RealtimeTokenBridge(
                parent,
                {
                    started.complete(Unit)
                    try {
                        awaitCancellation()
                    } finally {
                        ended.complete(Unit)
                    }
                },
                errors::add,
            )
        try {
            val request = async(Dispatchers.IO) { runCatching { bridge.getTokenRequest(null) } }
            started.await()
            bridge.close()
            assertTrue(request.await().exceptionOrNull() is AblyException)
            ended.await()
            assertTrue(errors.isEmpty())
        } finally {
            bridge.close()
            parent.cancel()
        }
    }

    @Test
    fun emptyTokenOrApiFailureReportsCallbackAndWrapsAblyException() = runTest {
        val emptyErrors = mutableListOf<Exception>()
        RealtimeTokenBridge(coroutineContext, { "" }, emptyErrors::add).use { bridge ->
            val emptyResult =
                withContext(Dispatchers.IO) { runCatching { bridge.getTokenRequest(null) } }
            assertTrue(emptyResult.exceptionOrNull() is AblyException)
            assertTrue(emptyErrors.single() is IllegalArgumentException)
        }

        val denied = ApiFailure.Unauthenticated()
        val apiErrors = mutableListOf<Exception>()
        RealtimeTokenBridge(coroutineContext, { throw denied }, apiErrors::add).use { bridge ->
            val deniedResult =
                withContext(Dispatchers.IO) { runCatching { bridge.getTokenRequest(null) } }
            assertTrue(deniedResult.exceptionOrNull() is AblyException)
            assertEquals(denied, apiErrors.single())
        }
    }
}
