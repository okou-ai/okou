package ai.okou.android.auth

import com.clerk.api.network.serialization.ClerkResult
import com.clerk.ui.reverification.*
import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SessionReverificationTest {
    @Test
    fun classifyClerkReverificationResultMapsOutcomes() {
        val actual = classifyClerkReverificationResult(ClerkResult.success(ReverificationResult()))
        assertEquals(ReverificationOutcome.Verified, actual)
        val cancelled =
            ReverificationCancellationException::class.java.getDeclaredConstructor().newInstance()
        fun failure(cause: Throwable?) =
            classifyClerkReverificationResult(ClerkResult.Failure(error = null, throwable = cause))

        assertEquals(ReverificationOutcome.Cancelled, failure(cancelled))
        val background = IllegalStateException("background")
        assertEquals(ReverificationOutcome.Unavailable, failure(background))
        val io = IOException("offline")
        assertSame(io, (failure(io) as ReverificationOutcome.NetworkFailure).cause)
        val other = IllegalArgumentException("invalid")
        assertSame(other, (failure(other) as ReverificationOutcome.Failed).cause)
        assertEquals(ReverificationOutcome.Failed(null), failure(null))
    }
}
