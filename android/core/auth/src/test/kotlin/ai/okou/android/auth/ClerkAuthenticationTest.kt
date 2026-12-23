package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.clerk.api.network.model.client.Client
import com.clerk.api.network.model.error.ClerkErrorResponse
import com.clerk.api.network.model.error.Error
import com.clerk.api.network.serialization.ClerkResult
import com.clerk.api.organizations.OrganizationMembership
import com.clerk.api.organizations.UserOrganizationInvitation
import com.clerk.api.session.Session
import com.clerk.api.user.User
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNamingStrategy
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        assertEquals(
            "workspace-9ef1275adf8c85cf1bb6144d",
            workspaceCreationSlug(userId = "user_2abc", deterministic = true, slugEnabled = true),
        )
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
            reverifyFailure(
                requireActiveSession = { if (!signedIn) throw ApiFailure.Unauthenticated() },
            ) {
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
            reverifyFailure(
                requireActiveSession = { if (!stillSignedIn) throw ApiFailure.Unauthenticated() },
            ) {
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
        completeClerkReverification(
            requireActiveSession = requireActiveSession,
            present = present,
            renewSessionToken = renewSessionToken,
        )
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
    fun workspaceStorageKeyNormalizesOriginAndIgnoresSessionChanges() {
        val first =
            WorkspaceIdentity(
                apiOrigin = "https://api.okou.ai",
                userId = "user-a",
                sessionId = "session-1",
                workspaceId = "org-a",
                authorizationScope = "scope-1",
            )
        val second =
            WorkspaceIdentity(
                apiOrigin = "https://api.okou.ai/",
                userId = "user-a",
                sessionId = "session-2",
                workspaceId = "org-a",
                authorizationScope = "scope-2",
            )
        val differentWorkspace = first.copy(workspaceId = "org-b")

        assertEquals(first.workspaceStorageKey(), second.workspaceStorageKey())
        assertNotEquals(first.workspaceStorageKey(), differentWorkspace.workspaceStorageKey())
    }

    @Test
    fun initialTimezoneAcceptsKnownIanaIdAndRejectsUnknown() {
        assertEquals("UTC", initialTimezone("UTC"))
        assertNull(initialTimezone("Invalid/Timezone_Does_Not_Exist"))
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun concurrentReadsCoalesceAndApplyEffectiveUpdatesSnapshot() = runTest {
        val store = ViewModelStore()
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val reads = AtomicInteger()
            val gate = CompletableDeferred<Unit>()
            val switches =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            WorkspaceFeatureSwitches(
                                readEnabled = {
                                    reads.incrementAndGet()
                                    gate.await()
                                    setOf("_debug")
                                },
                            )
                        }
                    },
                )[WorkspaceFeatureSwitches::class.java]
            val owner = switches.viewModelScope.coroutineContext.job
            try {
                val first = async { switches.read() }
                val second = async { switches.read() }
                runCurrent()
                assertEquals(1, reads.get())
                switches.applyEffective(mapOf("markdownHtmlPreview" to true))
                gate.complete(Unit)
                assertEquals(setOf("_debug", "markdownHtmlPreview"), first.await())
                assertEquals(setOf("_debug", "markdownHtmlPreview"), second.await())
                assertEquals(true, switches.snapshot.value["markdownHtmlPreview"])
                switches.markDisabled("_debug")
                assertEquals(false, switches.snapshot.value["_debug"])
            } finally {
                gate.complete(Unit)
                store.clear()
                runCurrent()
                check(owner.isCompleted)
            }
        } finally {
            Dispatchers.resetMain()
        }
    }
}
