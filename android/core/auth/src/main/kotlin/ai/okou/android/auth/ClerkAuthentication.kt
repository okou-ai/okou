package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.retryAfter
import android.content.Context
import com.clerk.api.Clerk
import com.clerk.api.ClerkConfigurationOptions
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.organizations.Organization
import com.clerk.api.organizations.OrganizationMembership
import com.clerk.api.organizations.UserOrganizationInvitation
import com.clerk.api.organizations.accept
import com.clerk.api.session.GetTokenOptions
import com.clerk.api.session.ReverificationConfig
import com.clerk.api.session.Session
import com.clerk.api.session.SessionTaskKey
import com.clerk.api.session.SessionVerification
import com.clerk.api.session.pendingTaskKey
import com.clerk.api.session.sendEmailCode
import com.clerk.api.session.sendMfaPhoneCode
import com.clerk.api.session.sendPhoneCode
import com.clerk.api.session.startVerification
import com.clerk.api.session.verifyWithEmailCode
import com.clerk.api.session.verifyWithMfaPhoneCode
import com.clerk.api.session.verifyWithPhoneCode
import com.clerk.api.session.verifyWithTOTP
import com.clerk.api.user.getOrganizationInvitations
import com.clerk.api.user.getOrganizationMemberships
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import okhttp3.Response

/** Application-lifetime SDK adapter. Its encrypted storage is the only credential owner. */
class ClerkAuthentication(private val context: Context, private val publishableKey: String) :
    Authentication {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val setupFailed = MutableStateFlow(false)
    private val cachedInvitations =
        ConcurrentHashMap<Pair<String, String>, Map<String, UserOrganizationInvitation>>()

    override val account =
        Clerk.userFlow.map { user ->
            user?.primaryEmailAddress?.emailAddress?.let { NativeAccount(user.id, it) }
        }

    override val state =
        combine(
                Clerk.isInitialized,
                Clerk.clientFlow,
                Clerk.isAuthFlowCompleteFlow,
                Clerk.initializationError,
                setupFailed,
            ) { initialized, client, complete, error, failed ->
                val session = client?.sessions?.firstOrNull { it.id == client.lastActiveSessionId }
                val user = session?.user
                AuthenticationState(
                    initialized = initialized,
                    session =
                        if (session != null && user != null)
                            NativeSession(
                                userId = user.id,
                                sessionId = session.id,
                                workspaceId = session.lastActiveOrganizationId,
                                active =
                                    session.status ==
                                        com.clerk.api.session.Session.SessionStatus.ACTIVE,
                                choosingWorkspace =
                                    session.pendingTaskKey == SessionTaskKey.CHOOSE_ORGANIZATION,
                            )
                        else null,
                    complete = complete,
                    failed = failed || error != null,
                    membershipAccess =
                        user
                            ?.organizationMemberships
                            ?.map {
                                MembershipAccess(
                                    it.organization.id,
                                    it.role,
                                    it.permissions?.sorted(),
                                )
                            }
                            ?.sortedBy { it.workspaceId },
                )
            }
            .stateIn(scope, SharingStarted.Eagerly, AuthenticationState())

    override fun initialize() {
        setupFailed.value = false
        try {
            if (Clerk.publishableKey != null) {
                if (Clerk.initializationError.value != null) Clerk.reinitialize()
                return
            }
            Clerk.initialize(
                context,
                publishableKey,
                ClerkConfigurationOptions(telemetryEnabled = false, enableDebugMode = false),
            )
        } catch (_: IllegalArgumentException) {
            setupFailed.value = true
        } catch (_: IllegalStateException) {
            setupFailed.value = true
        }
    }

    override suspend fun awaitInitialized(): AuthenticationState {
        withContext(Dispatchers.Main.immediate) { initialize() }
        return state.first { it.initialized || it.failed }
    }

    private fun matchingSessionIdentity(
        userId: String,
        sessionId: String,
        session: Session?,
    ): Session? = session?.takeIf { it.id == sessionId && it.user?.id == userId }

    private fun matchingSession(expected: NativeSession, session: Session?): Session? =
        matchingSessionIdentity(expected.userId, expected.sessionId, session)?.takeIf {
            it.lastActiveOrganizationId == expected.workspaceId
        }

    private fun requireSession(
        expected: NativeSession,
        session: Session? = Clerk.session,
    ): Session = matchingSession(expected, session) ?: throw ApiFailure.Unauthenticated()

    private fun requireActiveSessionIdentity(
        userId: String,
        sessionId: String,
        session: Session? = Clerk.session,
    ): Session =
        matchingSessionIdentity(userId, sessionId, session)?.takeIf {
            it.status == Session.SessionStatus.ACTIVE
        } ?: throw ApiFailure.Unauthenticated()

    override suspend fun refresh(expected: NativeSession): MembershipAccess? {
        requireSession(expected)
        val client = Clerk.refreshClient().required()
        currentCoroutineContext().ensureActive()
        requireSession(expected)
        val refreshed =
            requireSession(
                expected,
                client.sessions.firstOrNull { it.id == client.lastActiveSessionId },
            )
        if (expected.active && refreshed.status != Session.SessionStatus.ACTIVE) {
            throw ApiFailure.Unauthenticated()
        }
        return refreshed.user
            ?.organizationMemberships
            ?.firstOrNull { it.organization.id == expected.workspaceId }
            ?.let { MembershipAccess(it.organization.id, it.role, it.permissions?.sorted()) }
    }

    override fun cachedWorkspaceMembership(expected: NativeSession): WorkspaceMembership? =
        matchingSession(expected, Clerk.session)
            ?.user
            ?.organizationMemberships
            ?.firstOrNull { it.organization.id == expected.workspaceId }
            ?.toWorkspaceMembership()

    override fun canCreateWorkspace(expected: NativeSession): Boolean =
        matchingSession(expected, Clerk.session)?.user?.createOrganizationEnabled == true

    override suspend fun memberships(expected: NativeSession): List<WorkspaceMembership> {
        requireSession(expected)
        val user = checkNotNull(Clerk.user)
        val result = mutableListOf<WorkspaceMembership>()
        var offset = 0
        do {
            val page = user.getOrganizationMemberships(limit = 100, offset = offset).required()
            currentCoroutineContext().ensureActive()
            requireSession(expected)
            result += page.data.map(OrganizationMembership::toWorkspaceMembership)
            offset += page.data.size
            check(page.data.isNotEmpty() || offset >= page.totalCount) {
                "Membership pagination made no progress"
            }
        } while (offset < page.totalCount)
        return result.distinctBy { it.id }
    }

    override suspend fun pendingInvitations(expected: NativeSession): List<WorkspaceInvitation> =
        fetchPendingInvitations(expected)
            .map(UserOrganizationInvitation::toWorkspaceInvitation)
            .distinctBy { it.id }

    private suspend fun fetchPendingInvitations(
        expected: NativeSession,
    ): List<UserOrganizationInvitation> {
        val user = checkNotNull(requireSession(expected).user)
        val result = mutableListOf<UserOrganizationInvitation>()
        var offset = 0
        do {
            val page =
                user
                    .getOrganizationInvitations(limit = 100, offset = offset, status = "pending")
                    .required()
            currentCoroutineContext().ensureActive()
            requireSession(expected)
            result += page.data
            offset += page.data.size
            check(page.data.isNotEmpty() || offset >= page.totalCount) {
                "Invitation pagination made no progress"
            }
        } while (offset < page.totalCount)
        val key = expected.userId to expected.sessionId
        cachedInvitations.keys.retainAll(setOf(key))
        cachedInvitations[key] = result.associateBy { it.id }
        return result
    }

    override suspend fun acceptInvitation(expected: NativeSession, invitationId: String): String {
        requireSession(expected)
        val key = expected.userId to expected.sessionId
        val invitation =
            cachedInvitations[key]?.get(invitationId)
                ?: fetchPendingInvitations(expected).firstOrNull { it.id == invitationId }
                ?: throw IllegalStateException("Workspace invitation is no longer available")
        val accepted = invitation.accept().requiredForWorkspaceAction()
        currentCoroutineContext().ensureActive()
        requireSession(expected)
        cachedInvitations.computeIfPresent(key) { _, entries -> entries - invitationId }
        return accepted.publicOrganizationData.id
    }

    override suspend fun createWorkspace(
        expected: NativeSession,
        name: String,
        deterministicSlug: Boolean,
    ): WorkspaceMembership {
        requireSession(expected)
        val slug =
            workspaceCreationSlug(
                userId = expected.userId,
                deterministic = deterministicSlug,
                slugEnabled = Clerk.organizationSlugIsEnabled,
            )
        val created =
            Organization.create(name = name, slug = slug)
                .requiredForWorkspaceAction(
                    allowSlugConflict = deterministicSlug,
                    mapForbiddenToCreationDenied = true,
                )
        currentCoroutineContext().ensureActive()
        requireSession(expected)
        return WorkspaceMembership(
            created.id,
            created.name,
            "org:admin",
            uploadedImageUrl = created.imageUrl.takeIf { created.hasImage },
        )
    }

    override suspend fun selectWorkspace(expected: NativeSession, workspaceId: String) {
        requireSession(expected)
        Clerk.auth.setActive(expected.sessionId, workspaceId).required()
        currentCoroutineContext().ensureActive()
        val sdkWorkspace =
            Clerk.sessionFlow.map { session ->
                matchingSessionIdentity(expected.userId, expected.sessionId, session)
                    ?.lastActiveOrganizationId
            }
        awaitClerkWorkspaceSelection(expected, workspaceId, sdkWorkspace, state)
    }

    override suspend fun reverify(
        expected: NativeSession,
        code: suspend (VerificationSource) -> String,
    ) {
        val session = requireSession(expected)
        if (session.checkAuthorization(reverification = ReverificationConfig.Strict)) return
        val level =
            if (session.user?.twoFactorEnabled == true) SessionVerification.Level.SECOND_FACTOR
            else SessionVerification.Level.FIRST_FACTOR
        val challenge = session.startVerification(level).required()
        val verified =
            when (challenge.status) {
                SessionVerification.Status.NEEDS_FIRST_FACTOR -> {
                    val factors = challenge.supportedFirstFactors.orEmpty()
                    val email = factors.firstOrNull { it.strategy == "email_code" }?.emailAddressId
                    if (email != null) {
                        session.sendEmailCode(email).required()
                        val input = code(VerificationSource.Email)
                        requireSession(expected).verifyWithEmailCode(input).required()
                    } else {
                        val phone =
                            factors.firstOrNull { it.strategy == "phone_code" }?.phoneNumberId
                        session.sendPhoneCode(checkNotNull(phone)).required()
                        val input = code(VerificationSource.Sms)
                        requireSession(expected).verifyWithPhoneCode(input).required()
                    }
                }
                SessionVerification.Status.NEEDS_SECOND_FACTOR -> {
                    val factors = challenge.supportedSecondFactors.orEmpty()
                    if (factors.any { it.strategy == "totp" }) {
                        val input = code(VerificationSource.Authenticator)
                        requireSession(expected).verifyWithTOTP(input).required()
                    } else {
                        val phone =
                            factors.firstOrNull { it.strategy == "phone_code" }?.phoneNumberId
                        session.sendMfaPhoneCode(checkNotNull(phone)).required()
                        val input = code(VerificationSource.Sms)
                        requireSession(expected).verifyWithMfaPhoneCode(input).required()
                    }
                }
                else -> challenge
            }
        if (verified.status != SessionVerification.Status.COMPLETE)
            throw ApiFailure.Unauthenticated()
        renewToken(expected)
    }

    override suspend fun token(expected: NativeSession): String =
        fetchToken(null) { requireSession(expected) }

    override suspend fun renewToken(expected: NativeSession): String =
        fetchToken(GetTokenOptions(skipCache = true)) { requireSession(expected) }

    override suspend fun sessionToken(userId: String, sessionId: String): String =
        fetchToken(null) { requireActiveSessionIdentity(userId, sessionId) }

    override suspend fun renewSessionToken(userId: String, sessionId: String): String =
        fetchToken(GetTokenOptions(skipCache = true)) {
            requireActiveSessionIdentity(userId, sessionId)
        }

    private suspend fun fetchToken(options: GetTokenOptions?, verify: () -> Unit): String {
        verify()
        if (Clerk.activeSession == null || !Clerk.isAuthFlowComplete)
            throw ApiFailure.Unauthenticated()
        // Clerk reuses a valid cached token and owns refresh/deduplication. No forced mint per API
        // call.
        val token = Clerk.auth.getToken(options).required()
        currentCoroutineContext().ensureActive()
        verify()
        return token
    }

    override suspend fun signOut() {
        val sessionId = state.value.session?.sessionId
        val result = Clerk.auth.signOut()
        cachedInvitations.clear()
        // Clerk can clear its local session even when remote revocation reports an error.
        // Wait for that change to reach the app before returning the operation result.
        if (sessionId != null && Clerk.session?.id != sessionId) {
            state.first { it.session?.sessionId != sessionId }
        }
        result.required()
    }
}

suspend fun awaitClerkWorkspaceSelection(
    expected: NativeSession,
    workspaceId: String,
    selectedWorkspace: Flow<String?>,
    state: StateFlow<AuthenticationState>,
) {
    // setActive can finish before the combined app state publishes the active, completed workspace.
    selectedWorkspace
        .combine(state) { selected, snapshot ->
            if (selected != workspaceId || snapshot.failed) throw ApiFailure.Unauthenticated()
            val published = snapshot.session
            snapshot.complete &&
                published?.active == true &&
                published.sessionId == expected.sessionId &&
                published.userId == expected.userId &&
                published.workspaceId == workspaceId
        }
        .first { it }
}

internal fun OrganizationMembership.toWorkspaceMembership(): WorkspaceMembership =
    WorkspaceMembership(
        organization.id,
        organization.name,
        role,
        // Clerk supplies a generated image URL for organizations without an upload.
        uploadedImageUrl = organization.imageUrl.takeIf { organization.hasImage },
    )

internal fun UserOrganizationInvitation.toWorkspaceInvitation(): WorkspaceInvitation =
    WorkspaceInvitation(
        id = id,
        workspaceId = publicOrganizationData.id,
        workspaceName = publicOrganizationData.name,
        role = role,
        // Clerk supplies a generated image URL for organizations without an upload.
        uploadedImageUrl =
            publicOrganizationData.imageUrl?.takeIf { publicOrganizationData.hasImage },
    )

internal fun workspaceCreationSlug(
    userId: String,
    deterministic: Boolean,
    slugEnabled: Boolean,
    randomSuffix: () -> String = {
        UUID.randomUUID().toString().replace("-", "").take(12).lowercase(Locale.ROOT)
    },
): String? {
    if (!slugEnabled) return null
    if (!deterministic) return "workspace-${randomSuffix()}"
    val digest = MessageDigest.getInstance("SHA-256").digest(userId.toByteArray(Charsets.UTF_8))
    val prefix =
        buildString(24) {
            for (index in 0 until 12) {
                append("%02x".format(Locale.ROOT, digest[index].toInt() and 0xff))
            }
        }
    return "workspace-$prefix"
}

internal fun <T : Any> ClerkResult<T, ClerkErrorResponse>.requiredForWorkspaceAction(
    allowSlugConflict: Boolean = false,
    mapForbiddenToCreationDenied: Boolean = false,
): T =
    when (this) {
        is ClerkResult.Success -> value
        is ClerkResult.Failure -> {
            val status = code
            if (status == 401) throw ApiFailure.Unauthenticated()
            if (mapForbiddenToCreationDenied && status == 403) {
                throw WorkspaceCreationForbiddenException()
            }
            if (
                allowSlugConflict &&
                    status == 422 &&
                    error?.errors?.any { it.code == "form_identifier_exists" } == true
            ) {
                throw WorkspaceSlugConflictException()
            }
            if (status != null && (status == 408 || status == 429 || status in 500..599)) {
                val response = tags[Response::class] as? Response
                throw ApiFailure.Http(
                    status,
                    null,
                    null,
                    retryAfter(response?.header("Retry-After")),
                )
            }
            val cause = throwable
            if (cause is IOException) throw ApiFailure.Network(cause)
            throw IllegalStateException("Workspace action failed")
        }
    }

internal fun <T : Any, E : Any> ClerkResult<T, E>.required(): T =
    when (this) {
        is ClerkResult.Success -> value
        is ClerkResult.Failure -> {
            val status = code
            if (status == 401 || status == 403) throw ApiFailure.Unauthenticated()
            if (status != null && (status == 408 || status == 429 || status in 500..599)) {
                val response = tags[Response::class] as? Response
                throw ApiFailure.Http(
                    status,
                    null,
                    null,
                    retryAfter(response?.header("Retry-After")),
                )
            }
            val cause = throwable
            if (cause is IOException) throw ApiFailure.Network(cause)
            // Provider diagnostics may contain identifiers; the UI uses localized generic recovery.
            throw IllegalStateException("Authentication request failed")
        }
    }
