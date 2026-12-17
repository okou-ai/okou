package ai.okou.android.auth

import ai.okou.android.api.scopeHash as apiScopeHash
import okhttp3.HttpUrl.Companion.toHttpUrl

data class WorkspaceIdentity(
    val apiOrigin: String,
    val userId: String,
    val sessionId: String,
    val workspaceId: String,
    val authorizationScope: String = "",
)

/** Stable across sign-ins to the same account and workspace on the same backend. */
fun WorkspaceIdentity.workspaceStorageKey(): String =
    scopeHash(listOf(apiOrigin.toHttpUrl().toString(), userId, workspaceId))

fun scopeHash(parts: List<String>): String = apiScopeHash(parts)
