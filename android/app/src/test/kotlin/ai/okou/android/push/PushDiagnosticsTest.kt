package ai.okou.android.push

import ai.okou.android.TestAuthentication
import ai.okou.android.testAuthenticationState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushDiagnosticsTest {
    @Test
    fun exposesCurrentSessionAndIgnoresResultsFromThePreviousSession() = runTest {
        val auth = TestAuthentication()
        val diagnostics = PushDiagnostics(auth, backgroundScope)
        val previous = checkNotNull(auth.state.value.session)
        diagnostics.recordRegistration(
            previous,
            PushRegistrationState.Registered("installation", 1L),
        )
        diagnostics.recordReceipt(previous, 100L, NotificationPostResult.Posted)
        val first = diagnostics.snapshots.first()
        assertEquals(PushRegistrationOutcome.Registered, first.registration?.outcome)
        assertEquals(PushDiagnosticEvent(100L, NotificationPostResult.Posted), first.receipt)

        auth.state.value = testAuthenticationState(session = "replacement")
        val current = checkNotNull(auth.state.value.session)
        diagnostics.recordReceipt(previous, 200L, NotificationPostResult.Blocked)
        assertEquals(PushDiagnosticSnapshot(), diagnostics.snapshots.first())

        diagnostics.recordRegistration(current, PushRegistrationState.TransientFailure)
        diagnostics.recordRegistration(previous, PushRegistrationState.Idle)
        val second = diagnostics.snapshots.first()
        assertEquals(PushRegistrationOutcome.Failed, second.registration?.outcome)
        assertNull(second.receipt)
    }

    @Test
    fun lateCompletionKeepsTheMostRecentlyReceivedPush() = runTest {
        val auth = TestAuthentication()
        val diagnostics = PushDiagnostics(auth, backgroundScope)
        val session = checkNotNull(auth.state.value.session)
        diagnostics.recordReceipt(session, 200L, NotificationPostResult.ForegroundSuppressed)
        diagnostics.recordReceipt(session, 100L, NotificationPostResult.Posted)
        assertEquals(
            PushDiagnosticEvent(200L, NotificationPostResult.ForegroundSuppressed),
            diagnostics.snapshots.first().receipt,
        )
    }
}
