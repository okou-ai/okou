package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import com.clerk.api.network.model.client.Client
import com.clerk.api.network.model.error.*
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.organizations.*
import com.clerk.api.session.Session
import com.clerk.api.user.User
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test

class ClerkAuthenticationTest {
    @Test
    fun signOutTargetsTheConfirmedSessionWhenOtherAccountsAreSignedIn() = runTest {
        val other = clerkSession("other")
        for (status in listOf(Session.SessionStatus.ACTIVE, Session.SessionStatus.PENDING)) {
            val current = clerkSession("current").copy(status = status)
            val client = Client(sessions = listOf(other, current), lastActiveSessionId = current.id)
            val expected =
                NativeSession(
                    "user-current",
                    current.id,
                    null,
                    active = status == Session.SessionStatus.ACTIVE,
                )
            val remaining = client.sessions.toMutableList()
            signOutClerkSession(expected, client) { id ->
                    remaining.removeAll { it.id == id }
                    ClerkResult.success(Unit)
                }
                .required()
            assertEquals(listOf(other), remaining)
        }
    }

    @Test
    fun staleSignOutCannotRemoveTheLastRemainingAccount() = runTest {
        val current = clerkSession("current")
        val other = clerkSession("other")
        val expected = NativeSession("user-current", current.id, "org", active = true)
        val switched = Client(sessions = listOf(current, other), lastActiveSessionId = other.id)
        val expired = current.copy(status = Session.SessionStatus.EXPIRED)
        for (client in
            listOf(
                switched,
                switched.copy(sessions = listOf(other)),
                switched.copy(sessions = listOf(expired, other), lastActiveSessionId = expired.id),
                null,
            )) {
            val failure = runCatching {
                signOutClerkSession(expected, client) { error("Unexpected sign-out") }
            }
                .exceptionOrNull()
            assertTrue(failure is ApiFailure.Unauthenticated)
        }
    }

    private fun clerkSession(name: String) =
        Session(
            id = "session-$name",
            status = Session.SessionStatus.ACTIVE,
            expireAt = 0,
            lastActiveAt = 0,
            createdAt = 0,
            updatedAt = 0,
            user =
                User(
                    id = "user-$name",
                    hasImage = false,
                    imageUrl = "",
                    passkeys = emptyList(),
                    passwordEnabled = false,
                    phoneNumbers = emptyList(),
                    totpEnabled = false,
                    twoFactorEnabled = false,
                    updatedAt = 0,
                ),
        )

    @Test
    fun workspaceSlugSupportsDeterministicRandomAndDisabledModes() {
        val actual =
            workspaceCreationSlug(userId = "user_2abc", deterministic = true, slugEnabled = true)
        assertEquals("workspace-9ef1275adf8c85cf1bb6144d", actual)
        assertNull(
            workspaceCreationSlug(userId = "user_2abc", deterministic = true, slugEnabled = false),
        )
        assertNull(
            workspaceCreationSlug(userId = "user_2abc", deterministic = false, slugEnabled = false),
        )
        val actualValue =
            workspaceCreationSlug(userId = "user_2abc", deterministic = false, slugEnabled = true) {
                "abcdef123456"
            }
        assertEquals("workspace-abcdef123456", actualValue)
    }

    @Test
    fun userOrganizationInvitationMapsUploadedImageOnlyWhenHasImageIsTrue() {
        val uploaded =
            UserOrganizationInvitation(
                id = "inv_1",
                emailAddress = "member@example.test",
                publicOrganizationData =
                    UserOrganizationInvitation.PublicOrganizationData(
                        hasImage = true,
                        imageUrl = "https://images.example.test/org.png",
                        name = "Acme Team",
                        id = "org_1",
                    ),
                publicMetadata = "{}",
                role = "org:member",
                status = "pending",
                createdAt = 1L,
                updatedAt = 2L,
            )
        val newPublicOrganizationData = uploaded.publicOrganizationData.copy(hasImage = false)
        val generated =
            uploaded.copy(id = "inv_2", publicOrganizationData = newPublicOrganizationData)

        assertEquals(
            WorkspaceInvitation(
                id = "inv_1",
                workspaceId = "org_1",
                workspaceName = "Acme Team",
                role = "org:member",
                uploadedImageUrl = "https://images.example.test/org.png",
            ),
            uploaded.toWorkspaceInvitation(),
        )
        assertNull(generated.toWorkspaceInvitation().uploadedImageUrl)
    }

    @Test
    fun requiredForWorkspaceActionClassifiesProviderFailures() {
        fun failureOf(
            result: ClerkResult<String, ClerkErrorResponse>,
            allowSlugConflict: Boolean = false,
            mapForbiddenToCreationDenied: Boolean = false,
        ): Throwable? =
            try {
                result.requiredForWorkspaceAction(allowSlugConflict, mapForbiddenToCreationDenied)
                null
            } catch (error: Throwable) {
                error
            }

        assertEquals("ok", ClerkResult.success("ok").requiredForWorkspaceAction())

        val clerkUnauthorized =
            ClerkErrorResponse(errors = listOf(Error(code = "session_not_found")))
        val unauthorized: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(401, clerkUnauthorized)
        assertTrue(failureOf(unauthorized) is ApiFailure.Unauthenticated)

        val bareUnauthorized: ClerkResult<String, ClerkErrorResponse> = ClerkResult.httpFailure(401)
        assertTrue(failureOf(bareUnauthorized) is ApiFailure.Network)

        val clerkForbidden = ClerkErrorResponse(errors = listOf(Error(code = "not_allowed")))
        val forbidden: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(403, clerkForbidden)
        val forbiddenDenied = failureOf(forbidden, mapForbiddenToCreationDenied = true)
        assertTrue(forbiddenDenied is WorkspaceCreationForbiddenException)
        val forbiddenDefault = failureOf(forbidden, mapForbiddenToCreationDenied = false)
        assertTrue(forbiddenDefault is IllegalStateException)

        val bareForbidden: ClerkResult<String, ClerkErrorResponse> = ClerkResult.httpFailure(403)
        val bareForbiddenCreate = failureOf(bareForbidden, mapForbiddenToCreationDenied = true)
        assertTrue(bareForbiddenCreate is ApiFailure.Network)
        val bareForbiddenDefault = failureOf(bareForbidden, mapForbiddenToCreationDenied = false)
        assertTrue(bareForbiddenDefault is ApiFailure.Network)

        val captivePortal: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.Failure(error = null, throwable = IllegalStateException("Unexpected HTML"))
        assertTrue(failureOf(captivePortal) is ApiFailure.Network)

        val emptyApiFailure: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.apiFailure(ClerkErrorResponse(errors = emptyList()))
        assertTrue(failureOf(emptyApiFailure) is IllegalStateException)

        val clerkErrorResponse =
            ClerkErrorResponse(errors = listOf(Error(code = "form_identifier_exists")))
        val slugConflict: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(422, clerkErrorResponse)
        val conflictError = failureOf(slugConflict, allowSlugConflict = true)
        assertTrue(conflictError is WorkspaceSlugConflictException)
        assertTrue(failureOf(slugConflict, allowSlugConflict = false) is IllegalStateException)

        val otherValidation: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(
                422,
                ClerkErrorResponse(errors = listOf(Error(code = "form_param_nil"))),
            )
        assertTrue(failureOf(otherValidation, allowSlugConflict = true) is IllegalStateException)

        val throttled: ClerkResult<String, ClerkErrorResponse> =
            httpFailure(429, "5", "https://clerk.example.test/v1/organizations")
        val httpError = failureOf(throttled) as ApiFailure.Http
        assertEquals(429, httpError.status)
        assertEquals(5L, httpError.retryAfterSeconds)

        val network: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.Failure(error = null, throwable = IOException("offline"))
        assertTrue(failureOf(network) is ApiFailure.Network)
    }

    @Test
    fun clerkUploadFlagDistinguishesAnUploadFromTheGeneratedImageUrl() {
        val uploaded = "https://img.clerk.com/upload"
        val generated = "https://img.clerk.com/generated"
        assertEquals(uploaded, membership(uploaded, hasImage = true).uploadedImageUrl)
        assertNull(membership(generated, hasImage = false).uploadedImageUrl)
    }

    @Test
    fun requiredClassifiesProviderFailuresAndRetryAfter() {
        fun <E : Any> failureOf(result: ClerkResult<String, E>): Throwable? =
            try {
                result.required()
                null
            } catch (error: Throwable) {
                error
            }

        val ok: ClerkResult<String, Unit> = ClerkResult.success("ok")
        assertEquals("ok", ok.required())

        val clerkError = ClerkErrorResponse(errors = listOf(Error(code = "session_not_found")))
        val unauthorized: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(401, clerkError)
        assertTrue(failureOf(unauthorized) is ApiFailure.Unauthenticated)

        val forbidden: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(403, clerkError)
        assertTrue(failureOf(forbidden) is ApiFailure.Unauthenticated)

        val bareUnauthorized: ClerkResult<String, ClerkErrorResponse> = ClerkResult.httpFailure(401)
        assertTrue(failureOf(bareUnauthorized) is ApiFailure.Network)

        val emptyEnvelopeForbidden: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(403, ClerkErrorResponse(errors = emptyList()))
        assertTrue(failureOf(emptyEnvelopeForbidden) is ApiFailure.Network)

        val throttled = failureOf(httpFailure<Unit>(429, "1")) as ApiFailure.Http
        assertEquals(429, throttled.status)
        assertEquals(1L, throttled.retryAfterSeconds)

        val invalidRetryAfter = failureOf(httpFailure<Unit>(503, "-1")) as ApiFailure.Http
        assertEquals(503, invalidRetryAfter.status)
        assertNull(invalidRetryAfter.retryAfterSeconds)

        val timeout = failureOf(httpFailure<Unit>(408, null)) as ApiFailure.Http
        assertEquals(408, timeout.status)
        assertNull(timeout.retryAfterSeconds)

        val network: ClerkResult<String, Unit> =
            ClerkResult.Failure(error = null, throwable = IOException("offline"))
        assertTrue(failureOf(network) is ApiFailure.Network)

        val decodeFailure: ClerkResult<String, Unit> =
            ClerkResult.Failure(error = null, throwable = IllegalStateException("Unexpected HTML"))
        assertTrue(failureOf(decodeFailure) is ApiFailure.Network)

        val emptyBody: ClerkResult<String, Unit> =
            ClerkResult.Failure(error = null, throwable = null)
        assertTrue(failureOf(emptyBody) is ApiFailure.Network)

        val captivePortalRedirect: ClerkResult<String, Unit> = ClerkResult.httpFailure(302)
        assertTrue(failureOf(captivePortalRedirect) is ApiFailure.Network)

        val captivePortalHtml: ClerkResult<String, Unit> =
            ClerkResult.Failure(error = null, code = 200)
        assertTrue(failureOf(captivePortalHtml) is ApiFailure.Network)

        val structuredApiFailure: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.apiFailure(clerkError)
        assertTrue(failureOf(structuredApiFailure) is IllegalStateException)

        val emptyApiFailure: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.apiFailure(ClerkErrorResponse(errors = emptyList()))
        assertTrue(failureOf(emptyApiFailure) is IllegalStateException)

        val badRequest: ClerkResult<String, Unit> = ClerkResult.httpFailure(400)
        assertTrue(failureOf(badRequest) is IllegalStateException)
    }

    @Test
    fun completeClerkReverificationChecksActiveSessionBeforePresentingAndRenewsOnSuccess() =
        runTest {
            var presented = false
            var renewedOnInactive = false
            val inactiveFailure =
                reverifyFailure(
                    requireActiveSession = { throw ApiFailure.Unauthenticated() },
                    renewSessionToken = { renewedOnInactive = true },
                ) {
                    presented = true
                    ReverificationOutcome.Verified
                }
            assertTrue(inactiveFailure is ApiFailure.Unauthenticated)
            assertFalse(presented)
            assertFalse(renewedOnInactive)

            var checks = 0
            var renewed = 0
            completeClerkReverification(
                requireActiveSession = { checks++ },
                present = { ReverificationOutcome.Verified },
                renewSessionToken = { renewed++ },
            )
            assertEquals(2, checks)
            assertEquals(1, renewed)

            var lostRenewed = false
            var active = true
            val lostSession =
                reverifyFailure(
                    requireActiveSession = { if (!active) throw ApiFailure.Unauthenticated() },
                    renewSessionToken = { lostRenewed = true },
                ) {
                    active = false
                    ReverificationOutcome.Verified
                }
            assertTrue(lostSession is ApiFailure.Unauthenticated)
            assertFalse(lostRenewed)
        }

    @Test
    fun completeClerkReverificationMapsCancellationUnavailableNetworkAndOtherFailures() = runTest {
        assertTrue(reverifyFailure { ReverificationOutcome.Cancelled } is CancellationException)
        assertTrue(reverifyFailure { ReverificationOutcome.Unavailable } is CancellationException)

        var signedIn = true
        val signedOut =
            reverifyFailure({ if (!signedIn) throw ApiFailure.Unauthenticated() }) {
                signedIn = false
                ReverificationOutcome.Unavailable
            }
        assertTrue(signedOut is ApiFailure.Unauthenticated)

        val io = IOException("offline")
        val network =
            reverifyFailure { ReverificationOutcome.NetworkFailure(io) } as ApiFailure.Network
        assertSame(io, network.cause)

        val cause = IllegalArgumentException("unsupported")
        val incompatible =
            reverifyFailure { ReverificationOutcome.Failed(cause) }
                as ApiFailure.IncompatibleResponse
        assertSame(cause, incompatible.cause)

        var stillSignedIn = true
        val failedAfterSignOut =
            reverifyFailure({ if (!stillSignedIn) throw ApiFailure.Unauthenticated() }) {
                stillSignedIn = false
                ReverificationOutcome.Failed(cause)
            }
        assertTrue(failedAfterSignOut is ApiFailure.Unauthenticated)
    }

    private fun <E : Any> httpFailure(
        status: Int,
        retryAfterHeader: String? = null,
        url: String = "https://clerk.example.test/v1/me/organization_memberships",
    ): ClerkResult<String, E> {
        val request = Request.Builder().url(url).build()
        val builder =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Fixture rejection")
        if (retryAfterHeader != null) builder.header("Retry-After", retryAfterHeader)
        return ClerkResult.httpFailure<E>(status)
            .withTags(mapOf(Response::class to builder.build()))
    }

    private suspend fun reverifyFailure(
        requireActiveSession: () -> Unit = {},
        renewSessionToken: suspend () -> Unit = { throw AssertionError("Should not renew") },
        present: suspend () -> ReverificationOutcome,
    ): Throwable? = runCatching {
        completeClerkReverification(requireActiveSession, present, renewSessionToken)
    }
        .exceptionOrNull()

    @OptIn(ExperimentalSerializationApi::class)
    private fun membership(url: String, hasImage: Boolean): WorkspaceMembership {
        val json = Json { namingStrategy = JsonNamingStrategy.SnakeCase }
        return json
            .decodeFromString<OrganizationMembership>(
                """
                {
                  "id": "orgmem_test",
                  "role": "org:member",
                  "role_name": "Member",
                  "public_metadata": {},
                  "created_at": 0,
                  "updated_at": 0,
                  "organization": {
                    "id": "org_test",
                    "name": "Okou",
                    "slug": "okou",
                    "image_url": "$url",
                    "has_image": $hasImage,
                    "max_allowed_memberships": 1,
                    "admin_delete_enabled": true,
                    "created_at": 0,
                    "updated_at": 0,
                    "public_metadata": {}
                  }
                }
                """
                    .trimIndent(),
            )
            .toWorkspaceMembership()
    }

    @Test
    fun workspaceStorageKeyIsReusedPerIdentityAndStableAcrossSessions() {
        val first =
            WorkspaceIdentity("https://api.okou.ai", "user-a", "session-1", "org-a", "scope-1")
        val second =
            WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-2", "org-a", "scope-2")
        val key = first.workspaceStorageKey()

        // Existing journals use this key as their file name.
        assertEquals("53fd36a588b01d6a38441a57568d165634bbeea2877f6fc9dda790ba85b9ee16", key)
        assertSame(key, first.workspaceStorageKey())
        assertEquals(key, second.workspaceStorageKey())
        assertNotEquals(key, first.copy(apiOrigin = "https://other.test").workspaceStorageKey())
        assertNotEquals(key, first.copy(userId = "user-b").workspaceStorageKey())
        assertNotEquals(key, first.copy(workspaceId = "org-b").workspaceStorageKey())
    }

    @Test
    fun initialTimezoneAcceptsKnownIanaIdAndRejectsUnknown() {
        assertEquals("UTC", initialTimezone("UTC"))
        assertNull(initialTimezone("Invalid/Timezone_Does_Not_Exist"))
    }
}
