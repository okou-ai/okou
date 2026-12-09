package ai.okou.android.push

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.NativeSession
import java.util.concurrent.atomic.AtomicLong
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
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private data class SessionKey(val userId: String, val sessionId: String)

    private data class OwnedSnapshot(
        val key: SessionKey,
        val snapshot: PushDiagnosticSnapshot = PushDiagnosticSnapshot(),
        val receiptOrder: Long = 0L,
    )

    private val nextReceipt = AtomicLong()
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
        val event = PushDiagnosticEvent(nowMillis(), outcome)
        record(session) { it.copy(snapshot = it.snapshot.copy(registration = event)) }
    }

    fun beginReceipt(): (NativeSession, NotificationPostResult) -> Unit {
        val order = nextReceipt.incrementAndGet()
        val timeMillis = nowMillis()
        return { session, outcome ->
            record(session) { owned ->
                if (owned.receiptOrder >= order) owned
                else
                    owned.copy(
                        snapshot =
                            owned.snapshot.copy(receipt = PushDiagnosticEvent(timeMillis, outcome)),
                        receiptOrder = order,
                    )
            }
        }
    }

    private fun record(
        session: NativeSession,
        transform: (OwnedSnapshot) -> OwnedSnapshot,
    ) {
        val key = session.diagnosticKey()
        latest.update { owned ->
            if (authentication.state.value.session?.diagnosticKey() != key) return@update owned
            transform(owned?.takeIf { it.key == key } ?: OwnedSnapshot(key))
        }
    }

    private fun NativeSession.diagnosticKey() = SessionKey(userId, sessionId)
}
