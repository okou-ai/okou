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
        threadId: String,
        runId: String,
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

    private fun reconciler(
        auth: FakePushAuthentication,
        service: FakeReconcileService,
        store: NotificationTrayStore,
        scope: kotlinx.coroutines.CoroutineScope,
        dispatcher: kotlinx.coroutines.CoroutineDispatcher,
    ) =
        AndroidNotificationReconciler(
            auth,
            service,
            AndroidNotificationTray(auth, store, PushForegroundTracker(), dispatcher),
            scope,
        )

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
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = FakeReconcileService()
        val tray = FakeNotificationTray()
        val reconciler = reconciler(auth, service, tray, backgroundScope, dispatcher)

        reconciler.reconcileNow()
        assertTrue(service.requests.isEmpty())

        tray.items +=
            listOf(
                entry(
                    tag = "foreign-1",
                    userId = "user-b",
                    threadId = UUID.randomUUID().toString(),
                    runId = UUID.randomUUID().toString(),
                ),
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
                    runId = UUID.randomUUID().toString(),
                ),
            )
        reconciler.reconcileNow()
        assertTrue(service.requests.isEmpty())
        assertEquals(listOf("foreign-1"), tray.cancelledTags)
        assertEquals(listOf("malformed-1", "invalid-variant"), tray.items.map { it.tag })
    }

    @Test
    fun batchesOver500ActiveNotificationsAndCancelsOnlyValidatedRemoveIdentifiers() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = FakeReconcileService()
        val items =
            (1..502).map { index ->
                entry(
                    tag = "notif-$index",
                    userId = "user-a",
                    threadId = UUID.randomUUID().toString(),
                    runId = UUID.randomUUID().toString(),
                )
            }
        val tray = FakeNotificationTray(items)
        service.reconcileAction = { _, req ->
            val firstTag = req.notifications.first().identifier
            ReconcileAndroidNotificationsResponse(
                removeIdentifiers = listOf(firstTag, firstTag, "unsubmitted-injected-tag"),
            )
        }
        val reconciler = reconciler(auth, service, tray, backgroundScope, dispatcher)

        reconciler.reconcileNow()

        assertEquals(2, service.requests.size)
        assertEquals(500, service.requests[0].second.notifications.size)
        assertEquals(2, service.requests[1].second.notifications.size)
        assertEquals(listOf("notif-1", "notif-501"), tray.cancelledTags)
        assertEquals(500, tray.items.size)
    }

    @Test
    fun signOutAndAccountSwitchClearPriorNotificationsLocallyWithoutHttp() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = FakeReconcileService()
        val tray =
            FakeNotificationTray(
                listOf(
                    entry(
                        tag = "user-a-1",
                        userId = "user-a",
                        threadId = UUID.randomUUID().toString(),
                        runId = UUID.randomUUID().toString(),
                    ),
                    entry(
                        tag = "user-b-1",
                        userId = "user-b",
                        threadId = UUID.randomUUID().toString(),
                        runId = UUID.randomUUID().toString(),
                    ),
                ),
            )
        val reconciler = reconciler(auth, service, tray, backgroundScope, dispatcher)
        reconciler.start()
        runCurrent()

        // Starting as user-a clears user-b locally and reconciles only user-a.
        assertEquals(1, tray.reads)
        assertEquals(listOf("user-b-1"), tray.cancelledTags)
        assertEquals(1, service.requests.size)
        assertEquals(
            listOf("user-a-1"),
            service.requests[0].second.notifications.map { it.identifier },
        )

        // Signing out clears remaining tray notifications locally with zero extra HTTP.
        auth.state.value = AuthenticationState(initialized = true, session = null, complete = false)
        runCurrent()
        assertTrue(tray.items.isEmpty())
        assertEquals(1, service.requests.size)

        // Switching accounts cancels an in-flight stale-session reconcile immediately and clears
        // stale user-a tray entries locally before reconciling user-b.
        val inFlightEntered = CompletableDeferred<Unit>()
        var cancelledStale = false
        service.reconcileAction = { session, _ ->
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
        tray.items +=
            entry(
                tag = "stale-a",
                userId = "user-a",
                sessionId = "sess-a2",
                threadId = UUID.randomUUID().toString(),
                runId = UUID.randomUUID().toString(),
            )
        auth.state.value = testPushAuthState("user-a", "sess-a2", "org-a")
        runCurrent()
        assertTrue(inFlightEntered.isCompleted)

        tray.items +=
            entry(
                tag = "active-b",
                userId = "user-b",
                threadId = UUID.randomUUID().toString(),
                runId = UUID.randomUUID().toString(),
            )
        auth.state.value = testPushAuthState("user-b", "sess-b", "org-b")
        runCurrent()
        assertTrue(cancelledStale)
        assertTrue("stale-a" in tray.cancelledTags)
        assertEquals("user-b", service.requests.last().first.userId)

        // Transitioning to an inactive session cancels any in-flight reconcile immediately.
        val inactiveEntered = CompletableDeferred<Unit>()
        var cancelledOnInactive = false
        service.reconcileAction = { _, _ ->
            inactiveEntered.complete(Unit)
            try {
                kotlinx.coroutines.delay(10_000L)
            } finally {
                cancelledOnInactive = true
            }
            ReconcileAndroidNotificationsResponse(emptyList())
        }
        reconciler.requestReconcile(0L)
        runCurrent()
        assertTrue(inactiveEntered.isCompleted)
        auth.state.value =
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
        val dispatcher = StandardTestDispatcher(testScheduler)
        val previous = testPushAuthState("user-a", "sess-a", "org-a").copy(complete = false)
        val current = testPushAuthState("user-b", "sess-b", "org-b")
        val auth = FakePushAuthentication(previous)
        val service = FakeReconcileService()
        val oldNotification =
            entry(
                tag = "stale-a",
                userId = "user-a",
                threadId = UUID.randomUUID().toString(),
                runId = UUID.randomUUID().toString(),
            )
        val newNotification =
            oldNotification.copy(
                tag = "active-b",
                userId = "user-b",
                sessionId = "sess-b",
                notificationId = "active-b",
            )
        val tray =
            FakeNotificationTray(listOf(oldNotification)) { items ->
                if (auth.state.value == previous) {
                    auth.state.value = current
                    items += newNotification
                }
            }
        reconciler(auth, service, tray, backgroundScope, dispatcher).start()
        runCurrent()

        assertEquals(listOf(oldNotification.tag), tray.cancelledTags)
        assertEquals(listOf(newNotification), tray.items)
        assertEquals(listOf("user-b"), service.requests.map { it.first.userId })
    }

    @Test
    fun signInDuringSignedOutTrayReadKeepsNewAccountsNotification() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(AuthenticationState(initialized = true))
        val service = FakeReconcileService()
        val oldNotification =
            entry(
                tag = "stale-a",
                userId = "user-a",
                threadId = UUID.randomUUID().toString(),
                runId = UUID.randomUUID().toString(),
            )
        val newNotification =
            oldNotification.copy(
                tag = "active-b",
                userId = "user-b",
                sessionId = "sess-b",
                notificationId = "active-b",
            )
        val tray =
            FakeNotificationTray(listOf(oldNotification)) { items ->
                if (auth.state.value.session == null) {
                    auth.state.value = testPushAuthState("user-b", "sess-b", "org-b")
                    items += newNotification
                }
            }
        reconciler(auth, service, tray, backgroundScope, dispatcher).start()
        runCurrent()

        assertEquals(listOf(oldNotification.tag), tray.cancelledTags)
        assertEquals(listOf(newNotification), tray.items)
        assertEquals(listOf("user-b"), service.requests.map { it.first.userId })
    }

    @Test
    fun delayedReconcileRemovesOriginalsAndKeepsRedeliveredInstance() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val store = FakeNotificationTray()
        val tray = AndroidNotificationTray(auth, store, PushForegroundTracker(), dispatcher)
        val first = runPayload("first")
        val second = runPayload("second")
        assertEquals(NotificationPostResult.Posted, tray.post(first))
        assertEquals(NotificationPostResult.Posted, tray.post(second))
        val firstInstance = store.items.first().instanceId
        val service = FakeReconcileService()
        val response = CompletableDeferred<ReconcileAndroidNotificationsResponse>()
        service.reconcileAction = { _, _ -> response.await() }
        val coordinator = AndroidNotificationReconciler(auth, service, tray, backgroundScope)
        val job = coordinator.requestReconcile()
        runCurrent()
        assertEquals(1, service.requests.size)

        assertEquals(NotificationPostResult.Posted, tray.post(first))
        response.complete(
            ReconcileAndroidNotificationsResponse(
                listOf(first.notificationId, second.notificationId),
            ),
        )
        job.join()

        assertEquals(listOf(first.notificationId), store.items.map { it.notificationId })
        assertTrue(firstInstance != store.items.single().instanceId)
    }

    @Test
    fun previousAccountsReconcileResponseCannotRemoveCurrentAccountsNotification() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val store = FakeNotificationTray()
        val tray = AndroidNotificationTray(auth, store, PushForegroundTracker(), dispatcher)
        val previous = checkNotNull(auth.state.value.session)
        val payload = runPayload("shared-id")
        assertEquals(NotificationPostResult.Posted, tray.post(payload))
        val service = FakeReconcileService()
        val response = CompletableDeferred<ReconcileAndroidNotificationsResponse>()
        service.reconcileAction = { _, _ -> response.await() }
        val coordinator = AndroidNotificationReconciler(auth, service, tray, backgroundScope)
        val job = coordinator.requestReconcile()
        runCurrent()
        assertEquals(1, service.requests.size)

        auth.state.value = testPushAuthState("user-b", "sess-b", "org-b")
        assertEquals(
            NotificationPostResult.Posted,
            tray.post(payload.copy(userId = "user-b", workspaceId = "org-b")),
        )
        tray.clearSession(previous)
        response.complete(ReconcileAndroidNotificationsResponse(listOf(payload.notificationId)))
        job.join()

        assertEquals("user-b", store.items.single().userId)
        assertEquals(payload.notificationId, store.items.single().notificationId)
    }

    @Test
    fun delayedExplicitClearKeepsReplacementSessionEvenForTheSameAccount() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val store = FakeNotificationTray()
        val tray = AndroidNotificationTray(auth, store, PushForegroundTracker(), dispatcher)
        val previous = checkNotNull(auth.state.value.session)
        val repeated = runPayload("repeat")
        assertEquals(NotificationPostResult.Posted, tray.post(runPayload("old-only")))
        assertEquals(NotificationPostResult.Posted, tray.post(repeated))

        auth.state.value = testPushAuthState("user-a", "sess-a2", "org-a")
        assertEquals(NotificationPostResult.Posted, tray.post(repeated))
        tray.clearSession(previous)

        assertEquals(listOf(repeated.notificationId), store.items.map { it.notificationId })
        assertEquals("sess-a2", store.items.single().sessionId)
    }

    private fun runPayload(id: String) =
        AndroidPushPayload(
            version = 1,
            userId = "user-a",
            workspaceId = "org-a",
            threadId = UUID.randomUUID().toString(),
            runId = UUID.randomUUID().toString(),
            status = AndroidPushRunStatus.Completed,
            notificationId = id,
            title = "Okou",
            body = "Run finished",
        )

    @Test
    fun failedAuthenticationKeepsNotificationsWhenAnEarlierResponseArrives() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val item =
            entry(
                "notification-a",
                "user-a",
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
            )
        val tray = FakeNotificationTray(listOf(item))
        val response = CompletableDeferred<ReconcileAndroidNotificationsResponse>()
        val service =
            FakeReconcileService().apply { reconcileAction = { _, _ -> response.await() } }
        val reconciler = reconciler(auth, service, tray, backgroundScope, dispatcher)
        reconciler.start()
        runCurrent()
        assertEquals(1, service.requests.size)
        auth.state.value = auth.state.value.copy(failed = true)
        runCurrent()
        response.complete(ReconcileAndroidNotificationsResponse(listOf(item.tag)))
        runCurrent()
        assertEquals(listOf(item), tray.items)
    }

    @Test
    fun coalescesDebouncedRequestsSupersedesWithImmediateAndSchedulesTrailingPass() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val auth = FakePushAuthentication(testPushAuthState("user-a", "sess-a", "org-a"))
        val service = FakeReconcileService()
        val tray =
            FakeNotificationTray(
                listOf(
                    entry(
                        tag = "n-1",
                        userId = "user-a",
                        threadId = UUID.randomUUID().toString(),
                        runId = UUID.randomUUID().toString(),
                    ),
                ),
            )
        val reconciler = reconciler(auth, service, tray, backgroundScope, dispatcher)

        // Multiple debounced Ably requests collapse into one HTTP call after 350ms.
        reconciler.requestReconcile(350L)
        reconciler.requestReconcile(350L)
        advanceTimeBy(349L)
        runCurrent()
        assertEquals(0, service.requests.size)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, service.requests.size)

        // An immediate request cancels a pending debounce and runs right away.
        reconciler.requestReconcile(350L)
        advanceTimeBy(100L)
        reconciler.requestReconcile(0L)
        runCurrent()
        assertEquals(2, service.requests.size)

        // A request arriving while HTTP is in flight triggers exactly one trailing pass.
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        var callCount = 0
        service.reconcileAction = { _, _ ->
            callCount++
            if (callCount == 1) {
                firstEntered.complete(Unit)
                releaseFirst.await()
            }
            ReconcileAndroidNotificationsResponse(emptyList())
        }
        reconciler.requestReconcile(0L)
        runCurrent()
        assertTrue(firstEntered.isCompleted)
        reconciler.requestReconcile(0L)
        reconciler.requestReconcile(350L)
        releaseFirst.complete(Unit)
        runCurrent()
        assertEquals(4, service.requests.size)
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
                AndroidPushPayload(
                    version = 1,
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = threadId,
                    runId = run1,
                    status = AndroidPushRunStatus.Completed,
                    notificationId = "$run1:completed",
                    title = "Okou",
                    body = "First run finished",
                ),
            ),
        )
        assertEquals(
            NotificationPostResult.Posted,
            app.notificationTray.post(
                AndroidPushPayload(
                    version = 1,
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = threadId,
                    runId = run2,
                    status = AndroidPushRunStatus.Failed,
                    notificationId = "$run2:failed",
                    title = "Okou",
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
