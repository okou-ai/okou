package ai.okou.android.connectors

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RequiredUpdate
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlin.time.TestTimeSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectorReadTest {
    @Test
    fun connectorUnavailableAndFailureMappingDistinguish403_404_NetworkAndSustained() {
        val clock = TestTimeSource()
        val forbidden = ApiFailure.Http(403, null, null, 8)
        val missing = ApiFailure.Http(404, null, null, 8)
        val offline = ApiFailure.Network(ConnectException())
        val timeout = ApiFailure.Network(SocketTimeoutException())
        val unauthenticated = ApiFailure.Http(401, null, null, 8)
        val incompatible = ApiFailure.IncompatibleResponse()

        assertTrue(forbidden.isConnectorUnavailable())
        assertTrue(missing.isConnectorUnavailable())
        assertFalse(unauthenticated.isConnectorUnavailable())
        assertFalse(offline.isConnectorUnavailable())

        assertEquals(ConnectorReadFailure.Unavailable, forbidden.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Unavailable, missing.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Network, offline.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Sustained, timeout.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Sustained, unauthenticated.toConnectorReadFailure())
        assertEquals(ConnectorReadFailure.Sustained, incompatible.toConnectorReadFailure())

        val deniedRead = forbidden.toConnectorRead<List<String>>(clock)
        assertEquals(ConnectorReadFailure.Unavailable, deniedRead.failure)
        assertNotNull(deniedRead.confirmedAt)
        assertNull(deniedRead.failureRound)
        assertTrue(deniedRead.isConfirmed)

        val previousEmpty = ConnectorRead(emptyList<String>(), confirmedAt = clock.markNow())
        val transientRead = timeout.toConnectorRead<List<String>>(clock).retaining(previousEmpty)
        assertEquals(emptyList<String>(), transientRead.data)
        assertEquals(ConnectorReadFailure.Sustained, transientRead.failure)
        assertEquals(previousEmpty.confirmedAt, transientRead.confirmedAt)
        assertNotNull(transientRead.failureRound)

        val evictedByDenied = deniedRead.retaining(previousEmpty)
        assertNull(evictedByDenied.data)
        assertEquals(ConnectorReadFailure.Unavailable, evictedByDenied.failure)
    }

    @Test
    fun startingClearsColdTransientFailureWhileKeepingCachedDataAndUnavailable() {
        val clock = TestTimeSource()
        val mark = clock.markNow()

        val coldTransient =
            ConnectorRead<String>(failure = ConnectorReadFailure.Network, failureRound = 7L)
        val startedCold = coldTransient.starting(mark)
        assertNull(startedCold.failure)
        assertNull(startedCold.failureRound)
        assertEquals(mark, startedCold.startedAt)

        val warmTransient =
            ConnectorRead(
                data = "cached",
                failure = ConnectorReadFailure.Sustained,
                confirmedAt = mark,
                failureRound = 9L,
            )
        val startedWarm = warmTransient.starting(mark)
        assertEquals("cached", startedWarm.data)
        assertEquals(ConnectorReadFailure.Sustained, startedWarm.failure)
        assertEquals(9L, startedWarm.failureRound)
        assertEquals(mark, startedWarm.startedAt)

        val unavailable =
            ConnectorRead<String>(failure = ConnectorReadFailure.Unavailable, confirmedAt = mark)
        val startedUnavailable = unavailable.starting(mark)
        assertEquals(ConnectorReadFailure.Unavailable, startedUnavailable.failure)
        assertEquals(mark, startedUnavailable.startedAt)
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
}
