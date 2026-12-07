package ai.okou.android.push

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.NativeSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal enum class PushRegistrationOutcome {
    NotRegistered,
    PermissionDenied,
    Unavailable,
    Registered,
    Failed,
}

internal data class PushDiagnosticEvent<T>(val timeMillis: Long, val outcome: T)

internal data class PushDiagnosticSnapshot(
    val registration: PushDiagnosticEvent<PushRegistrationOutcome>? = null,
    val receipt: PushDiagnosticEvent<NotificationPostResult>? = null,
)

internal class PushDiagnostics(
    private val authentication: Authentication,
    scope: CoroutineScope,
) {
    private data class SessionKey(val userId: String, val sessionId: String)

    private data class OwnedSnapshot(val key: SessionKey, val snapshot: PushDiagnosticSnapshot)

    private val latest = MutableStateFlow<OwnedSnapshot?>(null)
    private val sessionKeys = authentication.state.map { it.session?.diagnosticKey() }
    val snapshots =
        combine(sessionKeys, latest) { _, owned ->
                val key = authentication.state.value.session?.diagnosticKey()
                owned?.snapshot?.takeIf { owned.key == key } ?: PushDiagnosticSnapshot()
            }
            .distinctUntilChanged()

    init {
        scope.launch {
            sessionKeys.distinctUntilChanged().collect {
                latest.update { owned ->
                    owned?.takeIf { it.key == authentication.state.value.session?.diagnosticKey() }
                }
            }
        }
    }

    fun recordRegistration(session: NativeSession, state: PushRegistrationState) {
        val outcome =
            when (state) {
                PushRegistrationState.Idle -> PushRegistrationOutcome.NotRegistered
                PushRegistrationState.PermissionDenied -> PushRegistrationOutcome.PermissionDenied
                PushRegistrationState.Unavailable -> PushRegistrationOutcome.Unavailable
                is PushRegistrationState.Registered -> PushRegistrationOutcome.Registered
                PushRegistrationState.TransientFailure -> PushRegistrationOutcome.Failed
            }
        val event = PushDiagnosticEvent(System.currentTimeMillis(), outcome)
        record(session) { it.copy(registration = event) }
    }

    fun recordReceipt(session: NativeSession, timeMillis: Long, outcome: NotificationPostResult) {
        record(session) { snapshot ->
            if (snapshot.receipt != null && snapshot.receipt.timeMillis > timeMillis) snapshot
            else snapshot.copy(receipt = PushDiagnosticEvent(timeMillis, outcome))
        }
    }

    private fun record(
        session: NativeSession,
        transform: (PushDiagnosticSnapshot) -> PushDiagnosticSnapshot,
    ) {
        val key = session.diagnosticKey()
        latest.update { owned ->
            if (authentication.state.value.session?.diagnosticKey() != key) return@update owned
            val snapshot = owned?.snapshot?.takeIf { owned.key == key } ?: PushDiagnosticSnapshot()
            OwnedSnapshot(key, transform(snapshot))
        }
    }

    private fun NativeSession.diagnosticKey() = SessionKey(userId, sessionId)
}
