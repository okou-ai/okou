package ai.okou.android.auth

import ai.okou.android.TEST_APP_VERSION
import ai.okou.android.TEST_PREFERENCES
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.httpStatusResponse
import ai.okou.android.preferences.MemberLocale
import ai.okou.android.preferences.MemberPreferencesUpdate
import ai.okou.android.requireRequest
import ai.okou.android.testImageContext
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class CanonicalWorkspaceSessionTest {
    private val server = MockWebServer()

    @Before fun start() = server.start()

    @After fun stop() = server.shutdown()

    private fun owner(timezone: String? = "Asia/Shanghai") =
        CanonicalWorkspaceSession(
            WorkspaceIdentity(server.url("/").toString(), "user-a", "session-a", "org-a"),
            WorkspaceTokenProvider { "token" },
            ::testImageContext,
            TEST_APP_VERSION,
            MemberLocale.ZH_HANT,
            timezone,
        )

    private fun enqueueBody(body: String) = server.enqueue(MockResponse().setBody(body))

    private fun preferencesBody(
        timezone: String = "UTC",
        memoryInitialized: Boolean = true,
    ): String =
        TEST_PREFERENCES.replace("UTC", timezone).let {
            if (memoryInitialized) it
            else it.replace("\"memoryInitialized\":true", "\"memoryInitialized\":false")
        }

    private fun enqueuePreferences(timezone: String = "UTC", memoryInitialized: Boolean = true) =
        enqueueBody(preferencesBody(timezone, memoryInitialized))

    private fun sessionTest(
        timezone: String? = "Asia/Shanghai",
        block: suspend (CanonicalWorkspaceSession) -> Unit,
    ) = runTest { owner(timezone).use { block(it) } }

    @Test
    fun preferenceUpdateUsesTheCanonicalScopedRouteAndOnlyTheSelectedFields() = sessionTest {
        enqueuePreferences()
        it.updatePreferences(MemberPreferencesUpdate(locale = MemberLocale.ZH_HANT))
        val request = server.requireRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/user-preferences", request.path)
        assertEquals("Bearer token", request.getHeader("Authorization"))
        assertEquals("Android", request.getHeader("X-Client-Type"))
        assertEquals("""{"locale":"zh-Hant"}""", request.body.readUtf8())
    }

    @Test
    fun initializedCanonicalPreferencesNeedNoWrite() = sessionTest {
        enqueuePreferences(timezone = "America/Coyhaique")
        assertEquals("America/Coyhaique", it.preferences().timezone)
        assertEquals(1, server.requestCount)
        assertEquals("/api/user-preferences", server.requireRequest().path)
    }

    @Test
    fun missingPreferencesOrMemoryUsesCanonicalIdempotentInitialization() = runTest {
        for (response in
            listOf(
                MockResponse()
                    .setResponseCode(409)
                    .setBody("""{"error":{"code":"NOT_INITIALIZED","message":"Initialize"}}"""),
                MockResponse().setBody(preferencesBody(memoryInitialized = false)),
            )) {
            server.enqueue(response)
            enqueuePreferences()
            owner().use { assertEquals("UTC", it.preferences().timezone) }
            server.requireRequest()
            val initialize = server.requireRequest()
            assertEquals("POST", initialize.method)
            assertEquals("/api/user-preferences/initialize", initialize.path)
            assertEquals(
                """{"timezone":"Asia/Shanghai","locale":"zh-Hant"}""",
                initialize.body.readUtf8(),
            )
        }
    }

    @Test
    fun unsupportedDeviceTimezoneUsesTheServerDefaultDuringInitialization() = runTest {
        val timezone = initialTimezone("GMT+05:30")
        assertNull(timezone)
        server.enqueue(httpStatusResponse(409))
        enqueuePreferences(timezone = "America/Los_Angeles")
        owner(timezone).use { assertEquals("America/Los_Angeles", it.preferences().timezone) }
        server.requireRequest()
        val initialize = server.requireRequest()
        assertEquals("/api/user-preferences/initialize", initialize.path)
        assertEquals("""{"locale":"zh-Hant"}""", initialize.body.readUtf8())
    }

    @Test
    fun organizationMustMatchTheActiveWorkspace() = runTest {
        enqueueBody(
            """{"id":"org-b","name":"Other","tier":"pro","role":"member","computerLimit":5}""",
        )
        owner().use {
            assertTrue(
                runCatching { it.organization() }.exceptionOrNull() is ApiFailure.Unauthenticated,
            )
        }
        assertEquals("/api/org", server.requireRequest().path)
        enqueueBody("""{"id":"org-a","name":"A","tier":"pro","role":"member","computerLimit":5}""")
        owner().use { assertEquals("org-a", it.organization().id) }
    }

    @Test
    fun closingWorkspaceImmediatelyRejectsFurtherRequests() = sessionTest { session ->
        enqueueBody("""{"id":"org-a","name":"A","tier":"pro","role":"member","computerLimit":5}""")
        assertEquals("org-a", session.organization().id)
        session.close()
        assertTrue(
            runCatching { session.organization() }.exceptionOrNull() is IllegalStateException,
        )
        assertEquals(1, server.requestCount)
    }

    @Test
    fun incompleteInitializationNeverGrantsReadyPreferences() = sessionTest {
        enqueuePreferences(memoryInitialized = false)
        enqueuePreferences(memoryInitialized = false)
        assertTrue(runCatching { it.preferences() }.exceptionOrNull() is IllegalStateException)
    }

    @Test
    fun newChatReadyChecksOnlyActiveOrganizationMembership() = sessionTest { session ->
        enqueueBody(
            """{"needsOnboarding":true,"onboardingComplete":false,"isAdmin":true,"hasOrg":true}""",
        )
        enqueueBody(
            """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}""",
        )
        enqueueBody(
            """{"needsOnboarding":true,"onboardingComplete":false,"isAdmin":false,"hasOrg":false}""",
        )
        assertTrue(session.newChatReady())
        assertTrue(session.newChatReady())
        assertFalse(session.newChatReady())
        assertEquals("/api/onboarding/status", server.requireRequest().path)
    }
}
