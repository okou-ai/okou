package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.model.error.Error
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.organizations.UserOrganizationInvitation
import java.io.IOException
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
