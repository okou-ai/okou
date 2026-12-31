package ai.okou.android.auth

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first

data class NativeAccount(
    val userId: String,
    val email: String,
    val name: String? = null,
    /** The account's picture as Web shows it: the uploaded photo, else the one Clerk generates. */
    val imageUrl: String? = null,
    val firstName: String? = null,
)

data class NativeSession(
    val userId: String,
    val sessionId: String,
    val workspaceId: String?,
    val active: Boolean,
    val choosingWorkspace: Boolean = false,
)

data class AuthenticationState(
    val initialized: Boolean = false,
    val session: NativeSession? = null,
    val complete: Boolean = false,
    val failed: Boolean = false,
    val membershipAccess: List<MembershipAccess>? = null,
)

fun AuthenticationState.effectiveForSession(): AuthenticationState {
    val activeWorkspaceId = session?.workspaceId ?: return copy(membershipAccess = null)
    val access = membershipAccess ?: return this
    return copy(membershipAccess = access.filter { it.workspaceId == activeWorkspaceId })
}

data class MembershipAccess(
    val workspaceId: String,
    val role: String,
    val permissions: List<String>?,
)

data class WorkspaceMembership(
    val id: String,
    val name: String,
    val role: String,
    val uploadedImageUrl: String? = null,
)

data class WorkspaceInvitation(
    val id: String,
    val workspaceId: String,
    val workspaceName: String,
    val role: String,
    val uploadedImageUrl: String? = null,
)

class WorkspaceSlugConflictException : IllegalStateException("Workspace slug already exists")

class WorkspaceCreationForbiddenException :
    IllegalStateException("Workspace creation is not permitted")

/** Credentials, authentication attempts and protocol callbacks remain owned by the SDK. */
interface Authentication {
    suspend fun reverify(expected: NativeSession) {
        error("Session verification unavailable")
    }

    val state: StateFlow<AuthenticationState>
    val account: Flow<NativeAccount?>
        get() = emptyFlow()

    fun initialize()

    /**
     * Trigger initialization (or reinitialization after an error) and suspend until [state] settles
     * to `initialized` or `failed`.
     */
    suspend fun awaitInitialized(): AuthenticationState {
        initialize()
        return state.first { it.initialized || it.failed }
    }

    suspend fun refresh(expected: NativeSession): MembershipAccess?

    /** Already hydrated presentation metadata for the selected workspace. */
    fun cachedWorkspaceMembership(expected: NativeSession): WorkspaceMembership? = null

    fun canCreateWorkspace(expected: NativeSession): Boolean = false

    suspend fun memberships(expected: NativeSession): List<WorkspaceMembership>

    suspend fun pendingInvitations(expected: NativeSession): List<WorkspaceInvitation> = emptyList()

    suspend fun acceptInvitation(expected: NativeSession, invitationId: String): String {
        throw UnsupportedOperationException("Workspace invitations are unavailable")
    }

    suspend fun createWorkspace(
        expected: NativeSession,
        name: String,
        deterministicSlug: Boolean = false,
    ): WorkspaceMembership {
        throw UnsupportedOperationException("Workspace creation is unavailable")
    }

    suspend fun selectWorkspace(expected: NativeSession, workspaceId: String)

    suspend fun token(expected: NativeSession): String?

    suspend fun renewToken(expected: NativeSession): String? = token(expected)

    /**
     * Resolve a session-scoped credential for `(userId, sessionId)` independent of workspace
     * switches.
     */
    suspend fun sessionToken(userId: String, sessionId: String): String? {
        val current = matchingActiveSession(userId, sessionId) ?: return null
        return token(current)
    }

    suspend fun renewSessionToken(userId: String, sessionId: String): String? {
        val current = matchingActiveSession(userId, sessionId) ?: return null
        return renewToken(current)
    }

    /** End the confirmed sign-in only, even if another account is available on this device. */
    suspend fun signOut(expected: NativeSession)
}

private fun Authentication.matchingActiveSession(
    userId: String,
    sessionId: String,
): NativeSession? =
    state.value
        .takeIf { it.initialized && !it.failed && it.complete }
        ?.session
        ?.takeIf { it.userId == userId && it.sessionId == sessionId && it.active }
