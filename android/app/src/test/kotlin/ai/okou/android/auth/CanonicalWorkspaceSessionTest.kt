package ai.okou.android.auth

import ai.okou.android.TEST_APP_VERSION
import ai.okou.android.TEST_PREFERENCES
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.generated.InitializePreferencesRequestLocale
import ai.okou.android.api.generated.UpdatePreferencesRequest
import ai.okou.android.api.generated.UpdatePreferencesRequestLocale
import ai.okou.android.api.initialLocale
import ai.okou.android.requireRequest
import ai.okou.android.testImageContext
import java.util.Locale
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
            InitializePreferencesRequestLocale.ZH_HANT,
            timezone,
        )

    @Test
    fun preferenceUpdateUsesTheCanonicalScopedRouteAndOnlyTheSelectedFields() = runTest {
        server.enqueue(MockResponse().setBody(TEST_PREFERENCES))
        owner().use {
            it.updatePreferences(
                UpdatePreferencesRequest(locale = UpdatePreferencesRequestLocale.ZH_HANT),
            )
        }
        val request = server.requireRequest()
        assertEquals("POST", request.method)
        assertEquals("/api/user-preferences", request.path)
        assertEquals("Bearer token", request.getHeader("Authorization"))
        assertEquals("Android", request.getHeader("X-Client-Type"))
        assertEquals("""{"locale":"zh-Hant"}""", request.body.readUtf8())
    }

    @Test
    fun initializedCanonicalPreferencesNeedNoWrite() = runTest {
        server.enqueue(MockResponse().setBody(TEST_PREFERENCES))
        owner().use { assertTrue(it.preferences().memoryInitialized) }
        assertEquals(1, server.requestCount)
        assertEquals("/api/user-preferences", server.requireRequest().path)
    }

    @Test
    fun canonicalTimezoneIsNotRewrittenUsingTheDevicesTimezoneCatalog() = runTest {
        server.enqueue(MockResponse().setBody(TEST_PREFERENCES.replace("UTC", "America/Coyhaique")))
        owner().use { assertEquals("America/Coyhaique", it.preferences().timezone) }
    }

    @Test
    fun missingPreferencesOrMemoryUsesCanonicalIdempotentInitialization() = runTest {
        for (response in
            listOf(
                MockResponse()
                    .setResponseCode(409)
                    .setBody("""{"error":{"code":"NOT_INITIALIZED","message":"Initialize"}}"""),
                MockResponse()
                    .setBody(
                        TEST_PREFERENCES.replace(
                            "\"memoryInitialized\":true",
                            "\"memoryInitialized\":false",
                        ),
                    ),
            )) {
            server.enqueue(response)
            server.enqueue(MockResponse().setBody(TEST_PREFERENCES))
            owner().use { assertTrue(it.preferences().memoryInitialized) }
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
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(
            MockResponse().setBody(TEST_PREFERENCES.replace("UTC", "America/Los_Angeles")),
        )
        owner(timezone).use { assertEquals("America/Los_Angeles", it.preferences().timezone) }
        server.requireRequest()
        val initialize = server.requireRequest()
        assertEquals("/api/user-preferences/initialize", initialize.path)
        assertEquals("""{"locale":"zh-Hant"}""", initialize.body.readUtf8())
    }

    @Test
    fun organizationMustMatchTheActiveWorkspace() = runTest {
        server.enqueue(MockResponse().setBody("""{"id":"org-b","name":"Other"}"""))
        owner().use {
            assertTrue(
                runCatching { it.organization() }.exceptionOrNull() is ApiFailure.Unauthenticated,
            )
        }
        assertEquals("/api/org", server.requireRequest().path)
        server.enqueue(MockResponse().setBody("""{"id":"org-a","name":"A"}"""))
        owner().use { assertEquals("org-a", it.organization().id) }
    }

    @Test
    fun closingWorkspaceImmediatelyRejectsFurtherRequests() = runTest {
        server.enqueue(MockResponse().setBody("""{"id":"org-a","name":"A"}"""))
        owner().use { session ->
            assertEquals("org-a", session.organization().id)
            session.close()
            assertTrue(
                runCatching { session.organization() }.exceptionOrNull() is IllegalStateException,
            )
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun incompleteInitializationNeverGrantsReadyPreferences() = runTest {
        val uninitialized =
            TEST_PREFERENCES.replace("\"memoryInitialized\":true", "\"memoryInitialized\":false")
        server.enqueue(MockResponse().setBody(uninitialized))
        server.enqueue(MockResponse().setBody(uninitialized))
        owner().use {
            assertTrue(runCatching { it.preferences() }.exceptionOrNull() is IllegalStateException)
        }
    }

    @Test
    fun bootstrapLocaleFollowsSupportedLanguageAndChineseScript() {
        assertEquals(
            InitializePreferencesRequestLocale.ZH_HANT,
            initialLocale(Locale.forLanguageTag("zh-HK")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.ZH_HANS,
            initialLocale(Locale.forLanguageTag("zh-Hans-TW")),
        )
        assertEquals(
            InitializePreferencesRequestLocale.EN_US,
            initialLocale(Locale.forLanguageTag("ar-EG")),
        )
    }

    @Test
    fun newChatReadyChecksOnlyActiveOrganizationMembership() = runTest {
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"needsOnboarding":true,"onboardingComplete":false,"isAdmin":true,"hasOrg":true}""",
                ),
        )
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"needsOnboarding":false,"onboardingComplete":true,"isAdmin":false,"hasOrg":true}""",
                ),
        )
        server.enqueue(
            MockResponse()
                .setBody(
                    """{"needsOnboarding":true,"onboardingComplete":false,"isAdmin":false,"hasOrg":false}""",
                ),
        )
        owner().use { session ->
            assertTrue(session.newChatReady())
            assertTrue(session.newChatReady())
            assertFalse(session.newChatReady())
        }
        assertEquals("/api/onboarding/status", server.requireRequest().path)
    }
}
