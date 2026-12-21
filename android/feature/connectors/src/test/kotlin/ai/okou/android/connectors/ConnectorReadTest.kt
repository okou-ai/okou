package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConnectorReadTest {
    @Test
    fun theThirdFailureEndsTheReadAndKeepsConfirmedEmptyContent() = runTest {
        var attempts = 0
        var state = ConnectorRead(emptyList<String>())
        val read = launch {
            retryConnectorRead<List<String>>(
                read = {
                    attempts++
                    throw unavailable()
                },
                canRead = { true },
                onError = {},
                publish = { state = it.retaining(state) },
            )
        }

        runCurrent()
        assertEquals(1, attempts)
        advanceTimeBy(2_999)
        runCurrent()
        assertEquals(1, attempts)
        assertNull(state.failure)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, attempts)
        assertNull(state.failure)
        advanceTimeBy(3_000)
        runCurrent()
        read.join()
        assertEquals(3, attempts)
        assertEquals(ConnectorRead(emptyList<String>(), ConnectorReadFailure.Sustained), state)
        advanceTimeBy(60_000)
        assertEquals(3, attempts)
    }

    @Test
    fun connectionFailureAndResponseTimeoutShowDifferentFeedback() = runTest {
        val cases =
            listOf(
                ConnectException() to ConnectorReadFailure.Network,
                SocketTimeoutException() to ConnectorReadFailure.Sustained,
            )
        for ((cause, expected) in cases) {
            val failure = ApiFailure.Network(cause)
            val published = mutableListOf<ConnectorRead<String>>()
            retryConnectorRead<String>(
                read = { throw failure },
                canRead = { true },
                onError = {},
                publish = { published += it },
            )
            assertEquals(listOf(ConnectorRead<String>(failure = expected)), published)
        }
    }

    @Test
    fun aPendingThirdReadDoesNotCountAsAFailure() = runTest {
        val thirdRead = CompletableDeferred<Unit>()
        var attempts = 0
        var state = ConnectorRead<List<String>>()
        val read = launch {
            withConnectorReadClock(TestTimeSource(), update = { state = it(state) }) {
                retryConnectorRead<List<String>>(
                    read = {
                        if (++attempts == 3) thirdRead.await()
                        throw unavailable()
                    },
                    canRead = { true },
                    onError = {},
                    publish = { state = it },
                )
            }
        }
        runCurrent()
        val startedAt = checkNotNull(state.startedAt)
        advanceTimeBy(30_000)
        runCurrent()
        assertEquals(3, attempts)
        assertNull(state.failure)
        assertTrue(state.startedAt === startedAt)

        thirdRead.complete(Unit)
        runCurrent()
        assertEquals(ConnectorReadFailure.Sustained, state.failure)
        assertNull(state.startedAt)
        read.join()
        advanceTimeBy(60_000)
        assertEquals(3, attempts)
    }

    @Test
    fun authorizationAndIncompatibleResponsesAreTerminal() = runTest {
        val failures =
            listOf(
                ApiFailure.Http(401, null, null, 8) to ConnectorReadFailure.Sustained,
                ApiFailure.Http(403, null, null, 8) to ConnectorReadFailure.Unavailable,
                ApiFailure.Http(404, null, null, 8) to ConnectorReadFailure.Unavailable,
                ApiFailure.IncompatibleResponse() to ConnectorReadFailure.Sustained,
            )
        for ((failure, expected) in failures) {
            val startedAt = testScheduler.currentTime
            val reported = mutableListOf<Exception>()
            val published = mutableListOf<ConnectorRead<String>>()
            retryConnectorRead<String>(
                read = { throw failure },
                canRead = { true },
                onError = { reported += it },
                publish = { published += it },
            )
            assertEquals(listOf(failure), reported)
            assertEquals(listOf(ConnectorRead<String>(failure = expected)), published)
            assertEquals(startedAt, testScheduler.currentTime)
        }
    }

    @Test
    fun hasUncertainResponseMatchesWriteDidNotExecuteOnApiFailures() {
        assertTrue(ApiFailure.Network(SocketTimeoutException()).hasUncertainResponse())
        assertTrue(ApiFailure.IncompatibleResponse().hasUncertainResponse())
        assertTrue(ApiFailure.Http(408, null, null, null).hasUncertainResponse())
        assertTrue(ApiFailure.Http(409, null, null, null).hasUncertainResponse())
        assertTrue(ApiFailure.Http(503, null, null, null).hasUncertainResponse())

        assertFalse(ApiFailure.Network(ConnectException()).hasUncertainResponse())
        assertFalse(ApiFailure.Http(429, null, null, 5).hasUncertainResponse())
        assertFalse(ApiFailure.Http(400, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Http(401, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Http(403, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Http(404, null, null, null).hasUncertainResponse())
        assertFalse(ApiFailure.Unauthenticated().hasUncertainResponse())
        assertFalse(ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")).hasUncertainResponse())
        assertFalse(IllegalStateException("local").hasUncertainResponse())
    }

    @Test
    fun definitiveAuthorizationFailureCoversClientAuthVersionConflictAndIncompatible() {
        assertTrue(ApiFailure.Unauthenticated().isDefinitiveAuthorizationFailure())
        assertTrue(
            ApiFailure.UpdateRequired(RequiredUpdate("1.0.0")).isDefinitiveAuthorizationFailure(),
        )
        assertTrue(ApiFailure.IncompatibleResponse().isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(400, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(401, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(403, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(404, null, null, null).isDefinitiveAuthorizationFailure())
        assertTrue(ApiFailure.Http(409, null, null, null).isDefinitiveAuthorizationFailure())

        assertFalse(ApiFailure.Http(408, null, null, null).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Http(429, null, null, 5).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Http(503, null, null, null).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Network(ConnectException()).isDefinitiveAuthorizationFailure())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).isDefinitiveAuthorizationFailure())
    }

    private fun unavailable() = ApiFailure.Http(503, null, null, null)
}
