package ai.okou.android.push

import ai.okou.android.api.generated.ReconcileAndroidNotificationsRequest
import ai.okou.android.api.generated.ReconcileAndroidNotificationsResponse
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestPushHostApplication::class)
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
        val requests = mutableListOf<Pair<NativeSession, ReconcileAndroidNotificationsRequest>>()
        var reconcileAction:
            suspend (
                NativeSession,
                ReconcileAndroidNotificationsRequest,
            ) -> ReconcileAndroidNotificationsResponse =
            { _, _ ->
                ReconcileAndroidNotificationsResponse(emptyList())
            }

        override suspend fun reconcile(
            session: NativeSession,
            request: ReconcileAndroidNotificationsRequest,
        ): ReconcileAndroidNotificationsResponse {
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
            ReconcileAndroidNotificationsResponse(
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
            ReconcileAndroidNotificationsResponse(emptyList())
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
            ReconcileAndroidNotificationsResponse(emptyList())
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
        val response = CompletableDeferred<ReconcileAndroidNotificationsResponse>()
        h.service.reconcileAction = { _, _ -> response.await() }
        val job = h.reconciler.requestReconcile()
        runCurrent()
        assertEquals(1, h.service.requests.size)

        assertEquals(NotificationPostResult.Posted, h.tray.post(first))
        response.complete(
            ReconcileAndroidNotificationsResponse(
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
        val response = CompletableDeferred<ReconcileAndroidNotificationsResponse>()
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
        response.complete(ReconcileAndroidNotificationsResponse(listOf(payload.notificationId)))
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

    private fun runPayload(
        id: String,
        threadId: String = UUID.randomUUID().toString(),
        runId: String = UUID.randomUUID().toString(),
        status: AndroidPushRunStatus = AndroidPushRunStatus.Completed,
        body: String = "Run finished",
    ) =
        AndroidPushPayload(
            version = 1,
            userId = "user-a",
            workspaceId = "org-a",
            threadId = threadId,
            runId = runId,
            status = status,
            notificationId = id,
            title = "Okou",
            body = body,
        )

    @Test
    fun failedAuthenticationKeepsNotificationsWhenAnEarlierResponseArrives() = runTest {
        val item = entry("notification-a", "user-a")
        val h = harness(initial = listOf(item))
        val response = CompletableDeferred<ReconcileAndroidNotificationsResponse>()
        h.service.reconcileAction = { _, _ -> response.await() }
        h.reconciler.start()
        runCurrent()
        assertEquals(1, h.service.requests.size)
        h.auth.state.value = h.auth.state.value.copy(failed = true)
        runCurrent()
        response.complete(ReconcileAndroidNotificationsResponse(listOf(item.tag)))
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
            ReconcileAndroidNotificationsResponse(emptyList())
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
    @Config(sdk = [28, 35])
    fun systemTrayRecoversNotificationInstancesAfterRecreation() = runTest {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }
        val manager = app.getSystemService(NotificationManager::class.java)
        shadowOf(manager).setNotificationsEnabled(true)
        val otherChannel = "unrelated"
        manager.createNotificationChannel(
            NotificationChannel(
                otherChannel,
                otherChannel,
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        manager.notify(
            "other",
            PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
            NotificationCompat.Builder(app, otherChannel)
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .build(),
        )

        val threadId = "11111111-1111-4111-8111-111111111111"
        val run1 = "22222222-2222-4222-8222-222222222222"
        val run2 = "33333333-3333-4333-8333-333333333333"
        assertEquals(
            NotificationPostResult.Posted,
            app.notificationTray.post(
                runPayload("$run1:completed", threadId, run1, body = "First run finished"),
            ),
        )
        assertEquals(
            NotificationPostResult.Posted,
            app.notificationTray.post(
                runPayload(
                    "$run2:failed",
                    threadId,
                    run2,
                    status = AndroidPushRunStatus.Failed,
                    body = "Second run failed",
                ),
            ),
        )

        val recreated =
            AndroidNotificationTray(
                app.authentication,
                SystemNotificationTrayStore(app) { Intent(it, Activity::class.java) },
                PushForegroundTracker(),
                StandardTestDispatcher(testScheduler),
            )
        val session = checkNotNull(app.authentication.state.value.session)
        val active = recreated.snapshot(session)
        assertEquals(
            setOf("$run1:completed", "$run2:failed"),
            active.map { it.notificationId }.toSet(),
        )
        assertTrue(active.all { it.belongsTo(session) && it.threadId == threadId })

        recreated.removeReconciled(session, active.filter { it.runId == run1 })
        assertEquals(listOf("$run2:failed"), recreated.snapshot(session).map { it.notificationId })
        recreated.clearSession(session)
        assertTrue(recreated.snapshot(session).isEmpty())
        assertEquals(listOf("other"), manager.activeNotifications.map { it.tag })
    }
}
