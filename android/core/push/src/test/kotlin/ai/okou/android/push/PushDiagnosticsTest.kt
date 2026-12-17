package ai.okou.android.push

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PushDiagnosticsTest {
    @Test
    fun exposesCurrentSessionAndIgnoresResultsFromThePreviousSession() = runTest {
        val auth = FakePushAuthentication()
        val diagnostics = PushDiagnostics(auth, backgroundScope) { 100L }
        val previous = checkNotNull(auth.state.value.session)
        diagnostics.recordRegistration(
            previous,
            PushRegistrationState.Registered("installation", 1L),
        )
        val lateReceipt = diagnostics.beginReceipt()
        diagnostics.beginReceipt()(previous, NotificationPostResult.Posted)
        val first = diagnostics.snapshots.first()
        assertEquals(PushRegistrationOutcome.Registered, first.registration?.outcome)
        assertEquals(PushDiagnosticEvent(100L, NotificationPostResult.Posted), first.receipt)

        auth.state.value = testPushAuthState(session = "replacement")
        val current = checkNotNull(auth.state.value.session)
        lateReceipt(previous, NotificationPostResult.Blocked)
        assertEquals(PushDiagnosticSnapshot(), diagnostics.snapshots.first())

        diagnostics.recordRegistration(current, PushRegistrationState.TransientFailure)
        diagnostics.recordRegistration(previous, PushRegistrationState.Idle)
        val second = diagnostics.snapshots.first()
        assertEquals(PushRegistrationOutcome.Failed, second.registration?.outcome)
        assertNull(second.receipt)
    }

    @Test
    fun wallClockRollbackAndLateCompletionKeepTheMostRecentlyReceivedPush() = runTest {
        val auth = FakePushAuthentication()
        var now = 200L
        val diagnostics = PushDiagnostics(auth, backgroundScope) { now }
        val session = checkNotNull(auth.state.value.session)
        val older = diagnostics.beginReceipt()
        diagnostics.beginReceipt()(session, NotificationPostResult.Posted)
        now = 100L
        diagnostics.beginReceipt()(session, NotificationPostResult.ForegroundSuppressed)
        older(session, NotificationPostResult.Posted)
        assertEquals(
            PushDiagnosticEvent(100L, NotificationPostResult.ForegroundSuppressed),
            diagnostics.snapshots.first().receipt,
        )
    }
}
