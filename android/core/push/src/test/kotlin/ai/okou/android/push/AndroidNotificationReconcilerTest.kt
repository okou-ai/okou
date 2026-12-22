package ai.okou.android.push

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AndroidNotificationReconcilerTest {
    private fun entry(
        tag: String,
        userId: String,
        threadId: String = UUID.randomUUID().toString(),
        runId: String = UUID.randomUUID().toString(),
        sessionId: String = "sess-${userId.substringAfterLast('-')}",
    ) =
        ActiveChatNotification(
            tag,
            userId,
            threadId,
            runId,
            tag,
            sessionId,
            UUID.randomUUID().toString(),
        )

    private class FakeNotificationTray(
        initial: List<ActiveChatNotification> = emptyList(),
        private val beforeRead: (MutableList<ActiveChatNotification>) -> Unit = {},
    ) : NotificationTrayStore {
        val items = initial.toMutableList()
        val cancelledTags = mutableListOf<String>()
        var reads = 0

        override fun active(): List<ActiveChatNotification> {
            beforeRead(items)
            reads++
            return items.toList()
        }

        override fun post(payload: AndroidPushPayload, entry: ActiveChatNotification): Boolean {
            items.removeAll { it.tag == entry.tag }
            items += entry
            return true
        }

        override fun cancel(entries: Collection<ActiveChatNotification>) {
            cancelledTags += entries.map { it.tag }
            items.removeAll(entries.toSet())
        }
    }

    private class Harness(
        val auth: FakePushAuthentication,
        val service: FakeReconcileService,
        val store: FakeNotificationTray,
        val tray: AndroidNotificationTray,
        val reconciler: AndroidNotificationReconciler,
    )

    private fun TestScope.harness(
        authState: AuthenticationState = testPushAuthState("user-a", "sess-a", "org-a"),
        initial: List<ActiveChatNotification> = emptyList(),
        beforeRead: (MutableList<ActiveChatNotification>) -> Unit = {},
    ): Harness {
        val auth = FakePushAuthentication(authState)
        val service = FakeReconcileService()
        val store = FakeNotificationTray(initial, beforeRead)
        val tray =
            AndroidNotificationTray(
                auth,
                store,
                PushForegroundTracker(),
                StandardTestDispatcher(testScheduler),
            )
        return Harness(
            auth = auth,
            service = service,
            store = store,
            tray = tray,
            reconciler = AndroidNotificationReconciler(auth, service, tray, backgroundScope),
        )
    }

    private class FakeReconcileService : FakeAndroidPushService() {
        val requests = mutableListOf<Pair<NativeSession, PushNotificationReconcileRequest>>()
        var reconcileAction:
            suspend (
                NativeSession,
                PushNotificationReconcileRequest,
            ) -> PushNotificationReconcileResponse =
            { _, _ ->
                PushNotificationReconcileResponse(emptyList())
            }

        override suspend fun reconcile(
            session: NativeSession,
            request: PushNotificationReconcileRequest,
        ): PushNotificationReconcileResponse {
            requests += session to request
            return reconcileAction(session, request)
        }
    }

    @Test
    fun skipsHttpWhenTrayIsEmptyOrOnlyHasForeignOrMalformedEntries() = runTest {
        val h = harness()

        h.reconciler.reconcileNow()
        assertTrue(h.service.requests.isEmpty())

        h.store.items +=
            listOf(
                entry(tag = "foreign-1", userId = "user-b"),
                entry(
                    tag = "malformed-1",
                    userId = "user-a",
                    threadId = "not-a-uuid",
                    runId = "also-bad",
                ),
                entry(
                    tag = "invalid-variant",
                    userId = "user-a",
                    threadId = "11111111-1111-4111-1111-111111111111",
                ),
            )
        h.reconciler.reconcileNow()
        assertTrue(h.service.requests.isEmpty())
        assertEquals(listOf("foreign-1"), h.store.cancelledTags)
        assertEquals(listOf("malformed-1", "invalid-variant"), h.store.items.map { it.tag })
    }

    @Test
    fun batchesOver500ActiveNotificationsAndCancelsOnlyValidatedRemoveIdentifiers() = runTest {
        val h = harness(initial = (1..502).map { entry(tag = "notif-$it", userId = "user-a") })
        h.service.reconcileAction = { _, req ->
            val firstTag = req.notifications.first().identifier
            PushNotificationReconcileResponse(
                removeIdentifiers = listOf(firstTag, firstTag, "unsubmitted-injected-tag"),
            )
        }

        h.reconciler.reconcileNow()

        assertEquals(2, h.service.requests.size)
        assertEquals(500, h.service.requests[0].second.notifications.size)
        assertEquals(2, h.service.requests[1].second.notifications.size)
        assertEquals(listOf("notif-1", "notif-501"), h.store.cancelledTags)
        assertEquals(500, h.store.items.size)
    }

    @Test
    fun signOutAndAccountSwitchClearPriorNotificationsLocallyWithoutHttp() = runTest {
        val h =
            harness(
                initial = listOf(entry("user-a-1", "user-a"), entry("user-b-1", "user-b")),
            )
        h.reconciler.start()
        runCurrent()

        // Starting as user-a clears user-b locally and reconciles only user-a.
        assertEquals(1, h.store.reads)
        assertEquals(listOf("user-b-1"), h.store.cancelledTags)
        assertEquals(1, h.service.requests.size)
        assertEquals(
            listOf("user-a-1"),
            h.service.requests[0].second.notifications.map { it.identifier },
        )

        // Signing out clears remaining tray notifications locally with zero extra HTTP.
        h.auth.state.value =
            AuthenticationState(initialized = true, session = null, complete = false)
        runCurrent()
        assertTrue(h.store.items.isEmpty())
        assertEquals(1, h.service.requests.size)

        // Switching accounts cancels an in-flight stale-session reconcile immediately and clears
        // stale user-a tray entries locally before reconciling user-b.
        val inFlightEntered = CompletableDeferred<Unit>()
        var cancelledStale = false
        h.service.reconcileAction = { session, _ ->
            if (session.userId == "user-a") {
                inFlightEntered.complete(Unit)
                try {
                    kotlinx.coroutines.delay(10_000L)
                } finally {
                    cancelledStale = true
                }
            }
            PushNotificationReconcileResponse(emptyList())
        }
        h.store.items += entry(tag = "stale-a", userId = "user-a", sessionId = "sess-a2")
        h.auth.state.value = testPushAuthState("user-a", "sess-a2", "org-a")
        runCurrent()
        assertTrue(inFlightEntered.isCompleted)

        h.store.items += entry(tag = "active-b", userId = "user-b")
        h.auth.state.value = testPushAuthState("user-b", "sess-b", "org-b")
        runCurrent()
        assertTrue(cancelledStale)
        assertTrue("stale-a" in h.store.cancelledTags)
        assertEquals("user-b", h.service.requests.last().first.userId)

        // Transitioning to an inactive session cancels any in-flight reconcile immediately.
        val inactiveEntered = CompletableDeferred<Unit>()
        var cancelledOnInactive = false
        h.service.reconcileAction = { _, _ ->
            inactiveEntered.complete(Unit)
            try {
                kotlinx.coroutines.delay(10_000L)
            } finally {
                cancelledOnInactive = true
            }
            PushNotificationReconcileResponse(emptyList())
        }
        h.reconciler.requestReconcile(0L)
        runCurrent()
        assertTrue(inactiveEntered.isCompleted)
        h.auth.state.value =
            AuthenticationState(
                initialized = true,
                session = NativeSession("user-b", "sess-b", "org-b", active = false),
                complete = true,
            )
        runCurrent()
        assertTrue(cancelledOnInactive)
    }

    @Test
    fun accountChangeDuringLocalTrayReadKeepsNewAccountsNotification() = runTest {
        val previous = testPushAuthState("user-a", "sess-a", "org-a").copy(complete = false)
        assertAccountTransitionDuringTrayRead(previous) { it == previous }
    }

    @Test
    fun signInDuringSignedOutTrayReadKeepsNewAccountsNotification() = runTest {
        assertAccountTransitionDuringTrayRead(AuthenticationState(initialized = true)) {
            it.session == null
        }
    }

    private fun TestScope.assertAccountTransitionDuringTrayRead(
        initialAuth: AuthenticationState,
        shouldSwitch: (AuthenticationState) -> Boolean,
    ) {
        val current = testPushAuthState("user-b", "sess-b", "org-b")
        val oldNotification = entry(tag = "stale-a", userId = "user-a")
        val newNotification =
            oldNotification.copy(
                tag = "active-b",
                userId = "user-b",
                sessionId = "sess-b",
                notificationId = "active-b",
            )
        lateinit var h: Harness
        h =
            harness(authState = initialAuth, initial = listOf(oldNotification)) { items ->
                if (shouldSwitch(h.auth.state.value)) {
                    h.auth.state.value = current
                    items += newNotification
                }
            }
        h.reconciler.start()
        runCurrent()

        assertEquals(listOf(oldNotification.tag), h.store.cancelledTags)
        assertEquals(listOf(newNotification), h.store.items)
        assertEquals(listOf("user-b"), h.service.requests.map { it.first.userId })
    }

    @Test
    fun delayedReconcileRemovesOriginalsAndKeepsRedeliveredInstance() = runTest {
        val h = harness()
        val first = runPayload("first")
        val second = runPayload("second")
        assertEquals(NotificationPostResult.Posted, h.tray.post(first))
        assertEquals(NotificationPostResult.Posted, h.tray.post(second))
        val firstInstance = h.store.items.first().instanceId
        val response = CompletableDeferred<PushNotificationReconcileResponse>()
        h.service.reconcileAction = { _, _ -> response.await() }
        val job = h.reconciler.requestReconcile()
        runCurrent()
        assertEquals(1, h.service.requests.size)

        assertEquals(NotificationPostResult.Posted, h.tray.post(first))
        response.complete(
            PushNotificationReconcileResponse(
                listOf(first.notificationId, second.notificationId),
            ),
        )
        job.join()

        assertEquals(listOf(first.notificationId), h.store.items.map { it.notificationId })
        assertTrue(firstInstance != h.store.items.single().instanceId)
    }

    @Test
    fun previousAccountsReconcileResponseCannotRemoveCurrentAccountsNotification() = runTest {
        val h = harness()
        val previous = checkNotNull(h.auth.state.value.session)
        val payload = runPayload("shared-id")
        assertEquals(NotificationPostResult.Posted, h.tray.post(payload))
        val response = CompletableDeferred<PushNotificationReconcileResponse>()
        h.service.reconcileAction = { _, _ -> response.await() }
        val job = h.reconciler.requestReconcile()
        runCurrent()
        assertEquals(1, h.service.requests.size)

        h.auth.state.value = testPushAuthState("user-b", "sess-b", "org-b")
        assertEquals(
            NotificationPostResult.Posted,
            h.tray.post(payload.copy(userId = "user-b", workspaceId = "org-b")),
        )
        h.tray.clearSession(previous)
        response.complete(PushNotificationReconcileResponse(listOf(payload.notificationId)))
        job.join()

        assertEquals("user-b", h.store.items.single().userId)
        assertEquals(payload.notificationId, h.store.items.single().notificationId)
    }

    @Test
    fun delayedExplicitClearKeepsReplacementSessionEvenForTheSameAccount() = runTest {
        val h = harness()
        val previous = checkNotNull(h.auth.state.value.session)
        val repeated = runPayload("repeat")
        assertEquals(NotificationPostResult.Posted, h.tray.post(runPayload("old-only")))
        assertEquals(NotificationPostResult.Posted, h.tray.post(repeated))

        h.auth.state.value = testPushAuthState("user-a", "sess-a2", "org-a")
        assertEquals(NotificationPostResult.Posted, h.tray.post(repeated))
        h.tray.clearSession(previous)

        assertEquals(listOf(repeated.notificationId), h.store.items.map { it.notificationId })
        assertEquals("sess-a2", h.store.items.single().sessionId)
    }

    private fun runPayload(id: String) =
        samplePushPayload(
            threadId = UUID.randomUUID().toString(),
            runId = UUID.randomUUID().toString(),
            notificationId = id,
            body = "Run finished",
        )

    @Test
    fun failedAuthenticationKeepsNotificationsWhenAnEarlierResponseArrives() = runTest {
        val item = entry("notification-a", "user-a")
        val h = harness(initial = listOf(item))
        val response = CompletableDeferred<PushNotificationReconcileResponse>()
        h.service.reconcileAction = { _, _ -> response.await() }
        h.reconciler.start()
        runCurrent()
        assertEquals(1, h.service.requests.size)
        h.auth.state.value = h.auth.state.value.copy(failed = true)
        runCurrent()
        response.complete(PushNotificationReconcileResponse(listOf(item.tag)))
        runCurrent()
        assertEquals(listOf(item), h.store.items)
    }

    @Test
    fun coalescesDebouncedRequestsSupersedesWithImmediateAndSchedulesTrailingPass() = runTest {
        val h = harness(initial = listOf(entry(tag = "n-1", userId = "user-a")))

        // Multiple debounced Ably requests collapse into one HTTP call after 350ms.
        h.reconciler.requestReconcile(350L)
        h.reconciler.requestReconcile(350L)
        advanceTimeBy(349L)
        runCurrent()
        assertEquals(0, h.service.requests.size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, h.service.requests.size)

        // An immediate request cancels a pending debounce and runs right away.
        h.reconciler.requestReconcile(350L)
        advanceTimeBy(100L)
        h.reconciler.requestReconcile(0L)
        runCurrent()
        assertEquals(2, h.service.requests.size)

        // A request arriving while HTTP is in flight triggers exactly one trailing pass.
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var callCount = 0
        h.service.reconcileAction = { _, _ ->
            callCount++
            if (callCount == 1) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            PushNotificationReconcileResponse(emptyList())
        }
        h.reconciler.requestReconcile(0L)
        runCurrent()
        assertTrue(firstEntered.isCompleted)
        h.reconciler.requestReconcile(0L)
        h.reconciler.requestReconcile(350L)
        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(4, h.service.requests.size)
    }

    @Test
    fun closeBeforeAndAfterUseIsIdempotentAndFailsClosed() = runTest {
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
            assertTrue(
                runCatching { service.register(session, registerRequest(1L, "token-1")) }
                    .exceptionOrNull() is IllegalStateException,
            )
            assertTrue(
                runCatching {
                    service.unregister(
                        session,
                        PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 1L),
                    )
                }
                    .exceptionOrNull() is IllegalStateException,
            )
            assertTrue(
                runCatching {
                    service.reconcile(
                        session,
                        PushNotificationReconcileRequest(notifications = emptyList()),
                    )
                }
                    .exceptionOrNull() is IllegalStateException,
            )
            assertEquals(0, tokenCalls)
            assertEquals(0, server.requestCount)
        }

        withCanonicalServer(
            setupAuth = { sessionTokenAction = { _, _ -> "tok-1" } },
        ) { server, auth, service, _ ->
            server.enqueue(MockResponse().setResponseCode(204))
            val session = checkNotNull(auth.state.value.session)
            service.unregister(session, PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 1L))
            assertEquals(1, server.requestCount)

            service.close()
            service.close()

            assertTrue(
                runCatching {
                    service.unregister(
                        session,
                        PushUnregistrationRequest(TEST_PUSH_INSTALL_UUID, 1L),
                    )
                }
                    .exceptionOrNull() is IllegalStateException,
            )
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
            assertEquals(TEST_PUSH_APP_VERSION, first.getHeader(ApiHeaders.VERSION_HEADER))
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

    @Test
    fun parsesValidCompletedAndFailedPayloadsAndIgnoresUnknownFields() {
        val completed =
            AndroidPushPayloadParser.parse(
                """{"version":1,"userId":"user_1","workspaceId":"org_1","threadId":"thread_1","runId":"run_1","status":"completed","notificationId":"run_1:completed","title":"Okou","body":"Task finished","extraField":true}""",
            )
        assertEquals(
            AndroidPushPayload(
                version = 1,
                userId = "user_1",
                workspaceId = "org_1",
                threadId = "thread_1",
                runId = "run_1",
                status = AndroidPushRunStatus.Completed,
                notificationId = "run_1:completed",
                title = "Okou",
                body = "Task finished",
            ),
            completed,
        )

        val failed =
            AndroidPushPayloadParser.parse(
                """{"version":1,"userId":"user_1","workspaceId":"org_1","threadId":"thread_1","runId":"run_2","status":"failed","notificationId":"run_2:failed","title":"Okou","body":"Task failed"}""",
            )
        assertNotNull(failed)
        assertEquals(AndroidPushRunStatus.Failed, failed?.status)
    }

    @Test
    fun rejectsMalformedUnknownVersionOrIncompletePayloads() {
        val invalid =
            listOf(
                null,
                "",
                "   ",
                "not json",
                "{}",
                """{"version":2,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"cancelled","notificationId":"r:cancelled","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":" ","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"","title":"Okou","body":"Done"}""",
                """{"version":1,"userId":"u","workspaceId":"w","threadId":"t","runId":"r","status":"completed","notificationId":"r:completed","title":"Okou","body":" "}""",
            )
        for (raw in invalid) {
            assertNull("Expected null for $raw", AndroidPushPayloadParser.parse(raw))
        }
    }

    @Test
    fun resolvesFirebaseConfigOnlyForRegisteredReleaseAndDebugPackages() {
        val release = FirebasePushConfigs.forApplicationId("ai.okou.android")
        assertNotNull(release)
        assertEquals(PushApplicationId.AI_OKOU_ANDROID, release?.apiApplicationId)
        assertEquals("1:662642595011:android:ebbda5d6953a70cad33e76", release?.firebaseAppId)
        assertEquals("vm0-ai-488909", release?.projectId)
        assertEquals("662642595011", release?.gcmSenderId)

        val debug = FirebasePushConfigs.forApplicationId("ai.okou.android.debug")
        assertNotNull(debug)
        assertEquals(PushApplicationId.AI_OKOU_ANDROID_DEBUG, debug?.apiApplicationId)
        assertEquals("1:662642595011:android:927751588203112cd33e76", debug?.firebaseAppId)

        assertNull(FirebasePushConfigs.forApplicationId("ai.okou.android.other"))
    }

    @Test
    fun confirmedPushBindingPreservesLegacyPersistedApplicationIdWireFormat() {
        val json = Json { ignoreUnknownKeys = true }
        val legacyRelease =
            """{"apiOrigin":"https://api.okou.ai","userId":"u1","sessionId":"s1","applicationId":"ai.okou.android","fcmToken":"tok1","revision":2}"""
        val decodedRelease = json.decodeFromString<ConfirmedPushBinding>(legacyRelease)
        assertEquals(PushApplicationId.AI_OKOU_ANDROID, decodedRelease.applicationId)
        assertEquals(legacyRelease, json.encodeToString(decodedRelease))

        val legacyDebug = legacyRelease.replace("ai.okou.android", "ai.okou.android.debug")
        val decodedDebug = json.decodeFromString<ConfirmedPushBinding>(legacyDebug)
        assertEquals(PushApplicationId.AI_OKOU_ANDROID_DEBUG, decodedDebug.applicationId)
        assertEquals(legacyDebug, json.encodeToString(decodedDebug))
    }

    @Test
    fun exposesCurrentSessionAndIgnoresResultsFromThePreviousSession() = runTest {
        val auth = FakePushAuthentication()
        val diagnostics = PushDiagnostics(auth, backgroundScope) { 100L }
        val previous = checkNotNull(auth.state.value.session)
        diagnostics.recordRegistration(
            previous,
            PushRegistrationState.Registered("installation", 1L),
        )
        val lateReceipt = diagnostics.beginReceipt()
        diagnostics.beginReceipt()(previous, NotificationPostResult.Posted)
        val first = diagnostics.snapshots.first()
        assertEquals(PushRegistrationOutcome.Registered, first.registration?.outcome)
        assertEquals(PushDiagnosticEvent(100L, NotificationPostResult.Posted), first.receipt)

        auth.state.value = testPushAuthState(session = "replacement")
        val current = checkNotNull(auth.state.value.session)
        lateReceipt(previous, NotificationPostResult.Blocked)
        assertEquals(PushDiagnosticSnapshot(), diagnostics.snapshots.first())

        diagnostics.recordRegistration(current, PushRegistrationState.TransientFailure)
        diagnostics.recordRegistration(previous, PushRegistrationState.Idle)
        val second = diagnostics.snapshots.first()
        assertEquals(PushRegistrationOutcome.Failed, second.registration?.outcome)
        assertNull(second.receipt)
    }

    @Test
    fun wallClockRollbackAndLateCompletionKeepTheMostRecentlyReceivedPush() = runTest {
        val auth = FakePushAuthentication()
        var now = 200L
        val diagnostics = PushDiagnostics(auth, backgroundScope) { now }
        val session = checkNotNull(auth.state.value.session)
        val older = diagnostics.beginReceipt()
        diagnostics.beginReceipt()(session, NotificationPostResult.Posted)
        now = 100L
        diagnostics.beginReceipt()(session, NotificationPostResult.ForegroundSuppressed)
        older(session, NotificationPostResult.Posted)
        assertEquals(
            PushDiagnosticEvent(100L, NotificationPostResult.ForegroundSuppressed),
            diagnostics.snapshots.first().receipt,
        )
    }
}
