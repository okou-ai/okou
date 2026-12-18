package ai.okou.android.push

import ai.okou.android.auth.NativeSession
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalAndroidPushServiceTest {
    @Test
    fun closeBeforeFirstUseFailsClosedWithoutTouchingAuthenticationOrNetwork() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var tokenCalls = 0
            val auth =
                FakePushAuthentication().apply {
                    sessionTokenAction = { _, _ ->
                        tokenCalls++
                        "unexpected-token"
                    }
                }
            val service =
                CanonicalAndroidPushService(
                    apiOrigin = server.url("/").toString().trimEnd('/'),
                    authentication = auth,
                    appVersion = TEST_PUSH_APP_VERSION,
                    allowLoopbackCleartext = true,
                )
            service.close()
            service.close()

            val session = NativeSession("user-a", "session-a", "org-a", active = true)
            val registerError = runCatching {
                service.register(
                    session,
                    PushRegistrationRequest(
                        installationId = "11111111-1111-4111-8111-111111111111",
                        revision = 1L,
                        fcmToken = "token-1",
                        applicationId = PushApplicationId.AI_OKOU_ANDROID_DEBUG,
                    ),
                )
            }
                .exceptionOrNull()
            assertTrue(registerError is IllegalStateException)

            val unregisterError = runCatching {
                service.unregister(
                    session,
                    PushUnregistrationRequest(
                        installationId = "11111111-1111-4111-8111-111111111111",
                        revision = 1L,
                    ),
                )
            }
                .exceptionOrNull()
            assertTrue(unregisterError is IllegalStateException)

            val reconcileError = runCatching {
                service.reconcile(
                    session,
                    PushNotificationReconcileRequest(notifications = emptyList()),
                )
            }
                .exceptionOrNull()
            assertTrue(reconcileError is IllegalStateException)

            assertEquals(0, tokenCalls)
            assertEquals(0, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun closeAfterUseIsIdempotentAndRejectsSubsequentWrites() = runTest {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(204))
        server.start()
        try {
            val auth = FakePushAuthentication().apply { sessionTokenAction = { _, _ -> "tok-1" } }
            val service =
                CanonicalAndroidPushService(
                    apiOrigin = server.url("/").toString().trimEnd('/'),
                    authentication = auth,
                    appVersion = TEST_PUSH_APP_VERSION,
                    allowLoopbackCleartext = true,
                )
            val session = NativeSession("user-a", "session-a", "org-a", active = true)
            service.unregister(
                session,
                PushUnregistrationRequest(
                    installationId = "11111111-1111-4111-8111-111111111111",
                    revision = 1L,
                ),
            )
            assertEquals(1, server.requestCount)

            service.close()
            service.close()

            val error = runCatching {
                service.unregister(
                    session,
                    PushUnregistrationRequest(
                        installationId = "11111111-1111-4111-8111-111111111111",
                        revision = 1L,
                    ),
                )
            }
                .exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals(1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }
}
