package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.model.error.Error
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.organizations.OrganizationMembership
import com.clerk.api.organizations.UserOrganizationInvitation
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ClerkAuthenticationTest {
    @Test
    fun deterministicWorkspaceSlugMatchesIosSha256Prefix() {
        assertEquals(
            "workspace-9ef1275adf8c85cf1bb6144d",
            workspaceCreationSlug(userId = "user_2abc", deterministic = true, slugEnabled = true),
        )
    }

    @Test
    fun workspaceSlugRespectsSlugEnabledAndRandomFallback() {
        assertNull(
            workspaceCreationSlug(userId = "user_2abc", deterministic = true, slugEnabled = false),
        )
        assertNull(
            workspaceCreationSlug(userId = "user_2abc", deterministic = false, slugEnabled = false),
        )
        assertEquals(
            "workspace-abcdef123456",
            workspaceCreationSlug(
                userId = "user_2abc",
                deterministic = false,
                slugEnabled = true,
                randomSuffix = { "abcdef123456" },
            ),
        )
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
        val generated =
            uploaded.copy(
                id = "inv_2",
                publicOrganizationData = uploaded.publicOrganizationData.copy(hasImage = false),
            )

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
                result.requiredForWorkspaceAction(
                    allowSlugConflict = allowSlugConflict,
                    mapForbiddenToCreationDenied = mapForbiddenToCreationDenied,
                )
                null
            } catch (error: Throwable) {
                error
            }

        assertEquals("ok", ClerkResult.success("ok").requiredForWorkspaceAction())

        val unauthorized: ClerkResult<String, ClerkErrorResponse> = ClerkResult.httpFailure(401)
        assertTrue(failureOf(unauthorized) is ApiFailure.Unauthenticated)

        val forbidden: ClerkResult<String, ClerkErrorResponse> = ClerkResult.httpFailure(403)
        val forbiddenDenied = failureOf(forbidden, mapForbiddenToCreationDenied = true)
        assertTrue(forbiddenDenied is WorkspaceCreationForbiddenException)
        val forbiddenDefault = failureOf(forbidden, mapForbiddenToCreationDenied = false)
        assertTrue(forbiddenDefault is IllegalStateException)

        val slugConflict: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(
                422,
                ClerkErrorResponse(errors = listOf(Error(code = "form_identifier_exists"))),
            )
        val conflictError = failureOf(slugConflict, allowSlugConflict = true)
        assertTrue(conflictError is WorkspaceSlugConflictException)
        val plainConflict = failureOf(slugConflict, allowSlugConflict = false)
        assertTrue(plainConflict is IllegalStateException)

        val otherValidation: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure(
                422,
                ClerkErrorResponse(errors = listOf(Error(code = "form_param_nil"))),
            )
        val validationError = failureOf(otherValidation, allowSlugConflict = true)
        assertTrue(validationError is IllegalStateException)

        val request = Request.Builder().url("https://clerk.example.test/v1/organizations").build()
        val response =
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(429)
                .message("Too Many Requests")
                .header("Retry-After", "5")
                .build()
        val throttled: ClerkResult<String, ClerkErrorResponse> =
            ClerkResult.httpFailure<ClerkErrorResponse>(429)
                .withTags(mapOf(Response::class to response))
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
        fun failureOf(result: ClerkResult<String, Unit>): Throwable? =
            try {
                result.required()
                null
            } catch (error: Throwable) {
                error
            }

        val ok: ClerkResult<String, Unit> = ClerkResult.success("ok")
        assertEquals("ok", ok.required())

        val unauthorized: ClerkResult<String, Unit> = ClerkResult.httpFailure(401)
        assertTrue(failureOf(unauthorized) is ApiFailure.Unauthenticated)

        val forbidden: ClerkResult<String, Unit> = ClerkResult.httpFailure(403)
        assertTrue(failureOf(forbidden) is ApiFailure.Unauthenticated)

        val request =
            Request.Builder()
                .url("https://clerk.example.test/v1/me/organization_memberships")
                .build()
        fun httpFailure(status: Int, retryAfterHeader: String?): ClerkResult<String, Unit> {
            val builder =
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(status)
                    .message("Fixture rejection")
            if (retryAfterHeader != null) builder.header("Retry-After", retryAfterHeader)
            return ClerkResult.httpFailure<Unit>(status)
                .withTags(mapOf(Response::class to builder.build()))
        }

        val throttled = failureOf(httpFailure(429, "1")) as ApiFailure.Http
        assertEquals(429, throttled.status)
        assertEquals(1L, throttled.retryAfterSeconds)

        val invalidRetryAfter = failureOf(httpFailure(503, "-1")) as ApiFailure.Http
        assertEquals(503, invalidRetryAfter.status)
        assertNull(invalidRetryAfter.retryAfterSeconds)

        val timeout = failureOf(httpFailure(408, null)) as ApiFailure.Http
        assertEquals(408, timeout.status)
        assertNull(timeout.retryAfterSeconds)

        val network: ClerkResult<String, Unit> =
            ClerkResult.Failure(error = null, throwable = IOException("offline"))
        assertTrue(failureOf(network) is ApiFailure.Network)

        val badRequest: ClerkResult<String, Unit> = ClerkResult.httpFailure(400)
        assertTrue(failureOf(badRequest) is IllegalStateException)
    }

    @Test
    fun completeClerkReverificationFailsBeforePresentingWhenSessionIsInactive() = runTest {
        var presented = false
        var renewed = false
        val failure =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = { throw ApiFailure.Unauthenticated() },
                        present = {
                            presented = true
                            ReverificationOutcome.Verified
                        },
                        renewSessionToken = { renewed = true },
                    )
                }
                .exceptionOrNull()
        assertTrue(failure is ApiFailure.Unauthenticated)
        assertFalse(presented)
        assertFalse(renewed)
    }

    @Test
    fun completeClerkReverificationVerifiesSessionAndRenewsTokenOnSuccess() = runTest {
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
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = { if (!active) throw ApiFailure.Unauthenticated() },
                        present = {
                            active = false
                            ReverificationOutcome.Verified
                        },
                        renewSessionToken = { lostRenewed = true },
                    )
                }
                .exceptionOrNull()
        assertTrue(lostSession is ApiFailure.Unauthenticated)
        assertFalse(lostRenewed)
    }

    @Test
    fun completeClerkReverificationMapsCancellationAndUnavailableBySessionState() = runTest {
        val cancelled =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = {},
                        present = { ReverificationOutcome.Cancelled },
                        renewSessionToken = { throw AssertionError("Should not renew") },
                    )
                }
                .exceptionOrNull()
        assertTrue(cancelled is CancellationException)

        val backgrounded =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = {},
                        present = { ReverificationOutcome.Unavailable },
                        renewSessionToken = { throw AssertionError("Should not renew") },
                    )
                }
                .exceptionOrNull()
        assertTrue(backgrounded is CancellationException)

        var signedIn = true
        val signedOut =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = {
                            if (!signedIn) throw ApiFailure.Unauthenticated()
                        },
                        present = {
                            signedIn = false
                            ReverificationOutcome.Unavailable
                        },
                        renewSessionToken = { throw AssertionError("Should not renew") },
                    )
                }
                .exceptionOrNull()
        assertTrue(signedOut is ApiFailure.Unauthenticated)
    }

    @Test
    fun completeClerkReverificationMapsNetworkAndOtherFailures() = runTest {
        val io = IOException("offline")
        val network =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = {},
                        present = { ReverificationOutcome.NetworkFailure(io) },
                        renewSessionToken = { throw AssertionError("Should not renew") },
                    )
                }
                .exceptionOrNull() as ApiFailure.Network
        assertSame(io, network.cause)

        val cause = IllegalArgumentException("unsupported")
        val incompatible =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = {},
                        present = { ReverificationOutcome.Failed(cause) },
                        renewSessionToken = { throw AssertionError("Should not renew") },
                    )
                }
                .exceptionOrNull() as ApiFailure.IncompatibleResponse
        assertSame(cause, incompatible.cause)

        var signedIn = true
        val failedAfterSignOut =
            runCatching {
                    completeClerkReverification(
                        requireActiveSession = {
                            if (!signedIn) throw ApiFailure.Unauthenticated()
                        },
                        present = {
                            signedIn = false
                            ReverificationOutcome.Failed(cause)
                        },
                        renewSessionToken = { throw AssertionError("Should not renew") },
                    )
                }
                .exceptionOrNull()
        assertTrue(failedAfterSignOut is ApiFailure.Unauthenticated)
    }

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
}
