package ai.okou.android.push

import ai.okou.android.auth.Authentication
import ai.okou.android.auth.AuthenticationState
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy

internal fun Authentication.pushSessions(updatesRequired: StateFlow<Boolean?>) =
    state
        .distinctUntilChangedBy(AuthenticationState::pushSessionKey)
        .combine(updatesRequired, ::Pair)

internal data class PushSessionKey(
    val initialized: Boolean,
    val failed: Boolean,
    val complete: Boolean,
    val userId: String?,
    val sessionId: String?,
    val active: Boolean,
)

internal fun AuthenticationState.pushSessionKey(): PushSessionKey =
    PushSessionKey(
        initialized = initialized,
        failed = failed,
        complete = complete,
        userId = session?.userId,
        sessionId = session?.sessionId,
        active = session?.active == true,
    )
