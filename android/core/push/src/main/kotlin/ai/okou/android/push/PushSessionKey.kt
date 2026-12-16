package ai.okou.android.push

import ai.okou.android.auth.AuthenticationState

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
