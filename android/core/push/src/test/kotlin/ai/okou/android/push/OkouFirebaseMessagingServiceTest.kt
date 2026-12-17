package ai.okou.android.push

import ai.okou.android.api.generated.RegisterAndroidPushRequest
import ai.okou.android.api.generated.RegisterAndroidPushRequestApplicationId
import ai.okou.android.auth.AuthenticationState
import ai.okou.android.auth.NativeSession
import ai.okou.android.core.push.R
import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = TestPushHostApplication::class)
class PushChannelAndPermissionsTest {
    @Test
    fun chatRunsChannelIsCreatedWithHighImportanceAndLocalizedAcrossAllTwelveLocales() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PushNotificationRenderer.ensureChatRunsChannel(context)

        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = manager.getNotificationChannel(PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS)
        assertNotNull(channel)
        assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
        assertEquals("Chat updates", channel.name.toString())

        val zhConfig =
            Configuration(context.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags("zh-Hans"))
            }
        PushNotificationRenderer.ensureChatRunsChannel(
            context.createConfigurationContext(zhConfig),
        )
        val localizedChannel =
            manager.getNotificationChannel(PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS)
        assertEquals("对话更新", localizedChannel.name.toString())

        val locales =
            listOf(
                "en-US",
                "zh-Hans",
                "zh-Hant",
                "de-DE",
                "es-ES",
                "fr-FR",
                "hi-IN",
                "id-ID",
                "it-IT",
                "ja-JP",
                "ko-KR",
                "pt-BR",
            )
        for (tag in locales) {
            val config =
                Configuration(context.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(tag))
                }
            val res = context.createConfigurationContext(config).resources
            assertTrue(tag, res.getString(R.string.push_channel_chat_runs_name).isNotBlank())
            assertTrue(tag, res.getString(R.string.push_channel_chat_runs_description).isNotBlank())
        }
    }

    @Test
    fun notificationPostingRespectsRuntimePermissionAndSystemToggle() = runTest {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        val shadowApp = shadowOf(app)
        val notificationManager = app.getSystemService(NotificationManager::class.java)
        val shadowNm = shadowOf(notificationManager)
        val payload = samplePayload()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            shadowApp.denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
            assertFalse(PushNotificationRenderer.canPostNotifications(app))
            assertEquals(NotificationPostResult.Blocked, app.notificationTray.post(payload))
            shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        }

        shadowNm.setNotificationsEnabled(false)
        assertFalse(PushNotificationRenderer.canPostNotifications(app))
        assertEquals(NotificationPostResult.Blocked, app.notificationTray.post(payload))

        shadowNm.setNotificationsEnabled(true)
        assertTrue(PushNotificationRenderer.canPostNotifications(app))
        assertEquals(NotificationPostResult.Posted, app.notificationTray.post(payload))
        assertEquals(1, shadowNm.allNotifications.size)

        val channel =
            checkNotNull(
                notificationManager.getNotificationChannel(
                    PushNotificationRenderer.CHANNEL_ID_CHAT_RUNS,
                ),
            )
        channel.importance = NotificationManager.IMPORTANCE_NONE
        notificationManager.createNotificationChannel(channel)
        assertFalse(PushNotificationRenderer.canPostNotifications(app))
        assertEquals(NotificationPostResult.Blocked, app.notificationTray.post(payload))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestPushHostApplication::class)
class OkouFirebaseMessagingServiceTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun grantNotifications(app: TestPushHostApplication): NotificationManager {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val nm = app.getSystemService(NotificationManager::class.java)
        shadowOf(nm).setNotificationsEnabled(true)
        return nm
    }

    @Test
    fun waitsForColdStartAuthAndDropsSignedOutOrMismatchedUserPayloads() = runTest {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        val nm = grantNotifications(app)
        val auth = app.fakeAuthentication
        auth.state.value = AuthenticationState(initialized = false)

        val job = launch {
            delay(50)
            auth.state.value =
                testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")
        }
        val postedMatching =
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-1"),
            )
        job.join()
        assertTrue(postedMatching)
        assertEquals(1, shadowOf(nm).allNotifications.size)

        // Mismatched userId must be dropped.
        val postedWrongUser =
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(userId = "user-b", workspaceId = "org-a", runId = "run-2"),
            )
        assertFalse(postedWrongUser)
        assertEquals(1, shadowOf(nm).allNotifications.size)

        // Signed-out session must be dropped.
        auth.state.value = AuthenticationState(initialized = true, session = null, complete = false)
        val postedSignedOut =
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-3"),
            )
        assertFalse(postedSignedOut)
        assertEquals(1, shadowOf(nm).allNotifications.size)

        // Cold-start initialization timeout and failed auth states fail closed without posting.
        auth.state.value = AuthenticationState(initialized = false)
        assertFalse(
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-4"),
                authReadyTimeoutMillis = 20L,
            ),
        )
        auth.state.value =
            AuthenticationState(
                initialized = true,
                failed = true,
                session = NativeSession("user-a", "sess-a", "org-a", active = true),
                complete = true,
            )
        assertFalse(
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-5"),
            ),
        )
        assertEquals(1, shadowOf(nm).allNotifications.size)

        // When a prior cold-start attempt failed (initialized = false, failed = true),
        // awaitInitialized() clears failed inside initialize() before waiting for restoration.
        auth.state.value = AuthenticationState(initialized = false, failed = true)
        auth.initializeAction = { auth.state.value = AuthenticationState(initialized = false) }
        try {
            val reinitJob = launch {
                delay(20)
                auth.state.value =
                    testPushAuthState(
                        user = "user-a",
                        session = "sess-a",
                        workspace = "org-a",
                    )
            }
            assertTrue(
                OkouFirebaseMessagingService.handleRunNotification(
                    app,
                    samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-6"),
                ),
            )
            reinitJob.join()
            assertEquals(2, shadowOf(nm).allNotifications.size)
        } finally {
            auth.initializeAction = {}
        }
    }

    @Test
    fun suppressesOnlyWhenForegroundedInSameWorkspaceAndAllowsOtherWorkspaceOrBackground() =
        runTest {
            val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
            val nm = grantNotifications(app)
            app.fakeAuthentication.state.value =
                testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")
            val owner = Any()
            app.pushForeground.setForeground(owner, true)
            app.pushForeground.setActiveWorkspace(owner, "user-a", "org-a")

            // Foreground + same workspace -> suppressed.
            assertFalse(
                OkouFirebaseMessagingService.handleRunNotification(
                    app,
                    samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-same"),
                ),
            )
            assertEquals(0, shadowOf(nm).allNotifications.size)
            assertEquals(
                NotificationPostResult.ForegroundSuppressed,
                app.pushDiagnostics.snapshots.first().receipt?.outcome,
            )

            // Foreground + different workspace -> posted.
            assertTrue(
                OkouFirebaseMessagingService.handleRunNotification(
                    app,
                    samplePayload(userId = "user-a", workspaceId = "org-b", runId = "run-other"),
                ),
            )
            assertEquals(1, shadowOf(nm).allNotifications.size)
            assertEquals(
                NotificationPostResult.Posted,
                app.pushDiagnostics.snapshots.first().receipt?.outcome,
            )

            // Background + same workspace -> posted.
            app.pushForeground.setForeground(owner, false)
            assertTrue(
                OkouFirebaseMessagingService.handleRunNotification(
                    app,
                    samplePayload(userId = "user-a", workspaceId = "org-a", runId = "run-bg"),
                ),
            )
            assertEquals(2, shadowOf(nm).allNotifications.size)
            app.pushForeground.clearOwner(owner)
        }

    private fun delivery(runId: String, messageId: String = runId, body: String = "Done") =
        Intent("com.google.android.c2dm.intent.RECEIVE")
            .putExtra("google.message_id", messageId)
            .putExtra(
                AndroidPushPayloadParser.DATA_KEY,
                """{"version":1,"userId":"user-a","workspaceId":"org-a","threadId":"thread-1","runId":"$runId","status":"completed","notificationId":"$runId:completed","title":"Okou","body":"$body"}""",
            )

    @Test
    fun overlappingServicesDeliverDistinctMessagesWithoutRevivingDismissedDuplicates() {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        val nm = grantNotifications(app)
        app.fakeAuthentication.state.value =
            testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")
        val services =
            List(2) { Robolectric.buildService(OkouFirebaseMessagingService::class.java).create() }
        val workers = Executors.newFixedThreadPool(2)
        val start = CyclicBarrier(2)
        val warming = CountDownLatch(2)
        val resume = CompletableDeferred<Unit>()
        val owner = Any()
        app.pushForeground.setActiveWorkspace(owner, "user-a", "org-a") {
            warming.countDown()
            try {
                resume.await()
            } finally {
                assertTrue("Prefetch timed out before both workers entered", resume.isCompleted)
            }
        }
        try {
            val deliveries = services.mapIndexed { index, service ->
                workers.submit {
                    // Cross the ten-ID eviction boundary with both service workers active.
                    repeat(6) { round ->
                        start.await(5, TimeUnit.SECONDS)
                        service.get().handleIntent(delivery("burst-$index-$round"))
                    }
                }
            }
            // Both workers must reach prefetch without waiting for the other callback to finish.
            assertTrue(warming.await(5, TimeUnit.SECONDS))
            assertEquals(2, shadowOf(nm).allNotifications.size)
            resume.complete(Unit)
            deliveries.forEach { it.get(5, TimeUnit.SECONDS) }
            assertEquals(12, shadowOf(nm).allNotifications.size)

            nm.cancelAll()
            workers
                .submit { services[1].get().handleIntent(delivery("burst-0-5")) }
                .get(5, TimeUnit.SECONDS)
            workers
                .submit { services[0].get().handleIntent(delivery("new-run")) }
                .get(5, TimeUnit.SECONDS)
            val remaining = shadowOf(nm).allNotifications.single()
            assertEquals(
                "new-run",
                remaining.extras.getString(PushNotificationRenderer.EXTRA_RUN_ID),
            )
        } finally {
            resume.complete(Unit)
            workers.shutdownNow()
            workers.awaitTermination(5, TimeUnit.SECONDS)
            app.pushForeground.clearOwner(owner)
            services.forEach { it.destroy() }
        }
    }

    @Test
    fun deduplicatesByNotificationIdTagKeepsDistinctRunsAndAttachesMetadataExtras() {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        val nm = grantNotifications(app)
        app.fakeAuthentication.state.value =
            testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")
        val service = Robolectric.buildService(OkouFirebaseMessagingService::class.java).create()
        try {
            service.get().handleIntent(delivery("run-1", "first", "First body"))
            service.get().handleIntent(delivery("run-1", "update", "Updated body"))
            service.get().handleIntent(delivery("run-2", "second", "Second run"))
        } finally {
            service.destroy()
        }

        val shadowNm = shadowOf(nm)
        assertEquals(2, shadowNm.allNotifications.size)
        val first =
            shadowNm.getNotification(
                notificationTag("user-a", "run-1:completed"),
                PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
            )
        assertNotNull(first)
        assertEquals("user-a", first.extras.getString(PushNotificationRenderer.EXTRA_USER_ID))
        assertEquals("org-a", first.extras.getString(PushNotificationRenderer.EXTRA_WORKSPACE_ID))
        assertEquals("thread-1", first.extras.getString(PushNotificationRenderer.EXTRA_THREAD_ID))
        assertEquals("run-1", first.extras.getString(PushNotificationRenderer.EXTRA_RUN_ID))
        assertEquals("completed", first.extras.getString(PushNotificationRenderer.EXTRA_STATUS))
        assertEquals(
            "run-1:completed",
            first.extras.getString(PushNotificationRenderer.EXTRA_NOTIFICATION_ID),
        )
        assertNotNull(first.contentIntent)
        val launchFlags = shadowOf(first.contentIntent).savedIntent.flags
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP,
            launchFlags and
                (Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP),
        )
        assertNotNull(
            shadowNm.getNotification(
                notificationTag("user-a", "run-2:completed"),
                PushNotificationRenderer.NOTIFICATION_ID_CHAT_RUN,
            ),
        )
    }

    @Test
    fun warmsActiveWorkspaceThreadWithinTimeoutWithoutBlockingNotificationDisplay() = runTest {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        val nm = grantNotifications(app)
        app.fakeAuthentication.state.value =
            testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")
        val warmed = mutableListOf<String>()
        val owner = Any()
        app.pushForeground.setForeground(owner, false)
        app.pushForeground.setActiveWorkspace(owner, "user-a", "org-a") { threadId ->
            warmed += threadId
            throw IllegalStateException("transient warm failure")
        }

        val posted =
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(userId = "user-a", workspaceId = "org-a", threadId = "thread-warm"),
                prefetchTimeoutMillis = 200L,
            )
        assertTrue(posted)
        assertEquals(listOf("thread-warm"), warmed)
        assertEquals(1, shadowOf(nm).allNotifications.size)

        // A hanging warmer is bounded by prefetchTimeoutMillis after the notification is posted.
        app.pushForeground.setActiveWorkspace(owner, "user-a", "org-a") { threadId ->
            warmed += threadId
            delay(5_000L)
        }
        val postedWithHangingWarm =
            OkouFirebaseMessagingService.handleRunNotification(
                app,
                samplePayload(
                    userId = "user-a",
                    workspaceId = "org-a",
                    threadId = "thread-hanging",
                    runId = "run-hanging",
                ),
                prefetchTimeoutMillis = 50L,
            )
        assertTrue(postedWithHangingWarm)
        assertEquals(listOf("thread-warm", "thread-hanging"), warmed)
        assertEquals(2, shadowOf(nm).allNotifications.size)
        app.pushForeground.clearOwner(owner)
    }

    @Test
    fun onNewTokenForwardsRotatedTokenToPushRegistrar() {
        val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
        app.fakeAuthentication.state.value =
            testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")
        val uploaded = mutableListOf<RegisterAndroidPushRequest>()
        val storeFile = temporary.newFolder().resolve("push-on-new-token.preferences_pb")
        // Synchronous test: OkouFirebaseMessagingService.onNewToken uses
        // runBlocking(Dispatchers.IO),
        // so DataStore must run on a real IO scope rather than a single-threaded TestScope.
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            app.pushRegistrarOverride =
                AndroidPushRegistrar(
                    authentication = app.authentication,
                    store = AndroidPushStore.create(ioScope, { "install-rot" }) { storeFile },
                    service =
                        object : FakeAndroidPushService() {
                            override suspend fun register(
                                session: NativeSession,
                                request: RegisterAndroidPushRequest,
                            ) {
                                uploaded += request
                            }
                        },
                    tokenProvider = { PushTokenResult.Available("initial") },
                    apiOrigin = "https://api.okou.ai",
                    applicationId = RegisterAndroidPushRequestApplicationId.AI_OKOU_ANDROID_DEBUG,
                    notificationsEnabled = { true },
                    ensureChannel = {},
                    scope = ioScope,
                )

            val service =
                Robolectric.buildService(OkouFirebaseMessagingService::class.java).create()
            try {
                service
                    .get()
                    .handleIntent(
                        Intent("com.google.firebase.messaging.NEW_TOKEN")
                            .putExtra("token", "rotated-fcm-token"),
                    )
            } finally {
                service.destroy()
            }
            assertEquals(1, uploaded.size)
            assertEquals("rotated-fcm-token", uploaded[0].fcmToken)
            assertEquals("install-rot", uploaded[0].installationId)
        } finally {
            app.pushRegistrarOverride = null
            ioScope.cancel()
        }
    }

    @Test
    fun handleRunNotificationInvokesHostHookForPostedAndBlockedButSkipsRejectedAndSuppressed() =
        runTest {
            val app = ApplicationProvider.getApplicationContext<TestPushHostApplication>()
            val shadowApp = shadowOf(app)
            val nm = app.getSystemService(NotificationManager::class.java)
            val received = mutableListOf<String>()
            app.onRunNotificationHook = { received += it.runId }
            try {
                shadowApp.grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
                shadowOf(nm).setNotificationsEnabled(true)
                app.fakeAuthentication.state.value =
                    testPushAuthState(user = "user-a", session = "sess-a", workspace = "org-a")

                // Posted -> triggers host hook.
                assertTrue(
                    OkouFirebaseMessagingService.handleRunNotification(
                        app,
                        samplePayload(runId = "run-posted"),
                    ),
                )

                // Notifications blocked -> still invokes host hook for active user.
                shadowOf(nm).setNotificationsEnabled(false)
                assertFalse(
                    OkouFirebaseMessagingService.handleRunNotification(
                        app,
                        samplePayload(runId = "run-blocked"),
                    ),
                )
                shadowOf(nm).setNotificationsEnabled(true)

                // Session rejected (wrong user) -> does not invoke host hook.
                assertFalse(
                    OkouFirebaseMessagingService.handleRunNotification(
                        app,
                        samplePayload(userId = "user-other", runId = "run-rejected"),
                    ),
                )

                // Foreground suppressed -> does not invoke host hook.
                val owner = Any()
                app.pushForeground.setActiveWorkspace(owner, "user-a", "org-a", true)
                try {
                    assertFalse(
                        OkouFirebaseMessagingService.handleRunNotification(
                            app,
                            samplePayload(runId = "run-foreground"),
                        ),
                    )
                } finally {
                    app.pushForeground.clearOwner(owner)
                }

                assertEquals(listOf("run-posted", "run-blocked"), received)
            } finally {
                app.onRunNotificationHook = {}
            }
        }
}

private fun samplePayload(
    userId: String = "user-a",
    workspaceId: String = "org-a",
    threadId: String = "thread-1",
    runId: String = "run-1",
    status: AndroidPushRunStatus = AndroidPushRunStatus.Completed,
): AndroidPushPayload =
    AndroidPushPayload(
        version = 1,
        userId = userId,
        workspaceId = workspaceId,
        threadId = threadId,
        runId = runId,
        status = status,
        notificationId = "$runId:${status.wireValue}",
        title = "Okou",
        body = "Your run completed.",
    )
