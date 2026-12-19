package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CanonicalAndroidPushServiceTest {
    @Test
    fun closeBeforeFirstUseFailsClosedWithoutTouchingAuthenticationOrNetwork() = runTest {
        var tokenCalls = 0
        withCanonicalServer(
            setupAuth = {
                sessionTokenAction = { _, _ ->
                    tokenCalls++
                    "unexpected-token"
                }
            },
        ) { server, auth, service, _ ->
            service.close()
            service.close()

            val session = checkNotNull(auth.state.value.session)
            val registerError =
                runCatching { service.register(session, registerRequest(1L, "token-1")) }
                    .exceptionOrNull()
            assertTrue(registerError is IllegalStateException)

            val unregisterError =
                runCatching {
                        service.unregister(
                            session,
                            PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 1L),
                        )
                    }
                    .exceptionOrNull()
            assertTrue(unregisterError is IllegalStateException)

            val reconcileError =
                runCatching {
                        service.reconcile(
                            session,
                            PushNotificationReconcileRequest(notifications = emptyList()),
                        )
                    }
                    .exceptionOrNull()
            assertTrue(reconcileError is IllegalStateException)

            assertEquals(0, tokenCalls)
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun closeAfterUseIsIdempotentAndRejectsSubsequentWrites() = runTest {
        withCanonicalServer(
            setupAuth = { sessionTokenAction = { _, _ -> "tok-1" } },
        ) { server, auth, service, _ ->
            server.enqueue(MockResponse().setResponseCode(204))
            val session = checkNotNull(auth.state.value.session)
            service.unregister(session, PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 1L))
            assertEquals(1, server.requestCount)

            service.close()
            service.close()

            val error =
                runCatching {
                        service.unregister(
                            session,
                            PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 1L),
                        )
                    }
                    .exceptionOrNull()
            assertTrue(error is IllegalStateException)
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun canonicalServiceRenewsTokenOn401AndSendsRegisterAndUnregisterRequests() = runTest {
        var renewed = 0
        withCanonicalServer(
            setupAuth = {
                tokenAction = { "stale-jwt" }
                renewTokenAction = {
                    renewed++
                    "fresh-jwt"
                }
            },
        ) { server, auth, service, _ ->
            server.enqueue(unauthorizedResponse())
            server.enqueue(MockResponse().setResponseCode(204))
            server.enqueue(MockResponse().setResponseCode(204))

            val session = checkNotNull(auth.state.value.session)
            service.register(session, registerRequest(1L, "fcm-tok"))
            service.unregister(session, PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 2L))

            assertEquals(1, renewed)
            val first = server.requireRequest()
            assertEquals("POST", first.method)
            assertEquals("/api/android-push-registrations", first.path)
            assertEquals(TEST_PUSH_APP_VERSION, first.getHeader(ApiTransport.VERSION_HEADER))
            assertEquals("Bearer stale-jwt", first.getHeader("Authorization"))

            val second = server.requireRequest()
            assertEquals("POST", second.method)
            assertEquals("Bearer fresh-jwt", second.getHeader("Authorization"))
            assertTrue(
                second.body.readUtf8().contains(""""applicationId":"ai.okou.android.debug""""),
            )

            val third = server.requireRequest()
            assertEquals("DELETE", third.method)
            assertEquals("/api/android-push-registrations", third.path)
            assertTrue(third.body.readUtf8().contains(""""revision":2"""))

            // Session-scoped token acquisition resolves by (userId, sessionId) even when the
            // active workspace switches before or during token minting, while rejecting a
            // replaced session before issuing HTTP traffic.
            server.enqueue(MockResponse().setResponseCode(204))
            var sessionTokenCalls = 0
            auth.state.value = testPushAuthState("user-a", "sess-a", "org-b")
            auth.sessionTokenAction = { userId, sessionId ->
                sessionTokenCalls++
                assertEquals("user-a", userId)
                assertEquals("sess-a", sessionId)
                auth.state.value = testPushAuthState("user-a", "sess-a", "org-c")
                "session-jwt"
            }
            service.register(session, registerRequest(3L, "fcm-tok-2"))
            assertEquals(1, sessionTokenCalls)
            val fourth = server.requireRequest()
            assertEquals("POST", fourth.method)
            assertEquals("Bearer session-jwt", fourth.getHeader("Authorization"))

            auth.sessionTokenAction = { u, s ->
                auth.state.value.session
                    ?.takeIf { it.userId == u && it.sessionId == s && it.active }
                    ?.let { "unexpected-jwt" }
            }
            auth.state.value = testPushAuthState("user-b", "sess-b", "org-c")
            val rejected = runCatching {
                service.register(session, registerRequest(4L, "fcm-tok-3"))
            }
            assertTrue(rejected.exceptionOrNull() is ApiFailure.Unauthenticated)
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun canonicalServiceReconcilesNotificationsAndRenewsOn401() = runTest {
        var renewed = 0
        withCanonicalServer(
            setupAuth = {
                tokenAction = { "stale-jwt" }
                renewTokenAction = {
                    renewed++
                    "fresh-jwt"
                }
            },
        ) { server, auth, service, _ ->
            server.enqueue(unauthorizedResponse())
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"removeIdentifiers":["run-1:completed"]}"""),
            )
            val session = checkNotNull(auth.state.value.session)
            val response = service.reconcile(session, testReconcileRequest())
            assertEquals(1, renewed)
            assertEquals(listOf("run-1:completed"), response.removeIdentifiers)
            for (expectedAuth in listOf("Bearer stale-jwt", "Bearer fresh-jwt")) {
                val req = server.requireRequest()
                assertEquals("POST", req.method)
                assertEquals("/api/android-notifications/reconcile", req.path)
                assertEquals(expectedAuth, req.getHeader("Authorization"))
            }
        }
    }

    private fun unauthorizedResponse() =
        MockResponse().setResponseCode(401).setBody("""{"error":{"code":"UNAUTHORIZED"}}""")

    private fun registerRequest(revision: Long, fcmToken: String) =
        PushRegistrationRequest(
            installationId = TEST_PUSH_INSTALL_UUID,
            revision = revision,
            fcmToken = fcmToken,
            applicationId = PushApplicationId.AI_OKOU_ANDROID_DEBUG,
        )
}
