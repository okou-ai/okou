package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.remotedevices.*
import ai.okou.android.state.*
import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.res.Configuration
import android.os.LocaleList
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureScenario {
    @Test
    fun phone() =
        runNativeCase("phone-error.png", "phone-error.xml") {
            instrumentation.uiAutomation.grantRuntimePermission(
                app.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
            val nav = CaptureNavigation(instrumentation)
            val fixture = Fixture()
            val store = FileAndroidHostIdentityStore({ app.cacheDir }, UUID.randomUUID().toString())
            val host =
                AndroidNodeHostController(
                    fixture,
                    fixture,
                    object : AndroidHostIdentityStore by store {
                        var first = true

                        override fun clear() {
                            if (first) {
                                first = false
                                throw IOException("read-only")
                            }
                            store.clear()
                        }
                    },
                    { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                )
            val session = autoClose(ThisPhone(host, true))
            autoClose(app.hostVisibility.attach(session::onBackgrounded))
            val model =
                RemoteDeviceDirectoryModel(
                    fixture,
                    { true },
                    phone = session,
                    onSessionFailure = { throw it },
                )
            onCleanup { model.viewModelScope.cancel() }
            val scenario = launchMain()
            var large by mutableStateOf(false)
            var wide by mutableStateOf(false)
            var language by mutableStateOf("en-US")
            var selected by mutableStateOf<String?>(null)
            scenario.onActivity { activity ->
                model.setOpen(true)
                activity.setContent {
                    val base = LocalDensity.current
                    val configuration =
                        remember(language) {
                            Configuration(activity.resources.configuration).apply {
                                setLocales(LocaleList.forLanguageTags(language))
                            }
                        }
                    val strings =
                        remember(configuration) {
                            activity.createConfigurationContext(configuration).resources
                        }
                    CompositionLocalProvider(
                        LocalConfiguration provides configuration,
                        LocalResources provides strings,
                        LocalDensity provides
                            if (wide) Density(1.2f, 1f)
                            else Density(base.density, if (large) 1.7f else 1f),
                    ) {
                        OkouTheme(dark = large) {
                            val state by model.uiState.collectAsState()
                            Row(
                                Modifier.fillMaxSize()
                                    .background(MaterialTheme.colorScheme.background)
                                    .systemBarsPadding(),
                            ) {
                                if (selected == null || wide) {
                                    ComputersCatalogBody(
                                        model,
                                        state,
                                        ComputersDirectoryScope.All,
                                        "",
                                        false,
                                        "user",
                                        5,
                                        false,
                                        emptyList(),
                                        {},
                                        rememberLazyListState(),
                                        remember { PaneReadAnnouncements() },
                                        selected,
                                        rememberDirectoryReturnFocus(),
                                        remember { FocusRequester() },
                                        remember { FocusRequester() },
                                        { true },
                                        true,
                                        {},
                                        {},
                                        {
                                            selected = it
                                            model.select(it)
                                        },
                                        {},
                                        null,
                                        if (wide) Modifier.width(350.dp)
                                        else Modifier.fillMaxWidth(),
                                    )
                                }
                                if (selected != null) {
                                    ComputerDetailHost(
                                        model,
                                        state,
                                        selected,
                                        "user",
                                        wide,
                                        remember { PaneReadAnnouncements() },
                                        { selected = null },
                                        { selected = null },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }
            fun tap(label: String) = nav.await(By.text(label)) { it.isEnabled }.click()
            fun shot(file: String, label: String) {
                nav.await(By.textContains(label))
                instrumentation.waitForIdleSync()
                ScreenCapture.takeScreenshot(file)
            }
            fun hostNotification() =
                checkNotNull(app.getSystemService(NotificationManager::class.java))
                    .activeNotifications
                    .single { it.notification.channelId == "phone-host" }
                    .notification
            fun stopIntent(): PendingIntent = hostNotification().actions.single().actionIntent
            shot("catalog.png", "This phone")
            tap("This phone")
            tap("Go online")
            val phoneRoute = checkNotNull(selected)
            shot("first.png", "Bring this phone online")
            scenario.onActivity { language = "zh-Hans" }
            shot("first-zh.png", "首次上线会占用")
            scenario.onActivity { language = "en-US" }
            tap("Go online")
            shot("online.png", "Pause")
            nav.await(By.text("Online"))
            scenario.onActivity { language = "zh-Hans" }
            shot("online-zh.png", "切换应用或锁屏后")
            scenario.onActivity { language = "en-US" }
            nav.await(By.text("Pause"))
            val old = stopIntent()
            val dismissed = checkNotNull(hostNotification().deleteIntent)
            check(dismissed == old)
            scenario.moveToState(Lifecycle.State.CREATED)
            check(host.state.value.status == AndroidNodeHostStatus.Online)
            check(stopIntent() == old)
            scenario.moveToState(Lifecycle.State.RESUMED)
            tap("Pause")
            shot("paused.png", "Resume")
            tap("Resume")
            nav.await(By.text("Online"))
            dismissed.send()
            instrumentation.waitForIdleSync()
            nav.await(By.text("Pause"))
            stopIntent().send()
            shot("offline.png", "still uses 1 slot")
            scenario.onActivity { language = "zh-Hans" }
            shot("offline-zh.png", "设备仍占用")
            scenario.onActivity { language = "ko" }
            shot("offline-ko.png", "기기 슬롯 1개를 계속")
            scenario.onActivity { language = "en-US" }
            tap("Go online")
            nav.await(By.text("Online"))
            val normalPause = nav.await(By.text("Pause")).visibleBounds
            scenario.onActivity { large = true }
            // Wait for the vertically stacked buttons instead of matching the previous frame.
            nav.await(By.text("Pause")) { it.visibleBounds.top > normalPause.bottom }
            shot("large.png", "Pause")
            scenario.onActivity {
                large = false
                wide = true
            }
            shot("wide.png", "Pixel 9 · This phone")
            nav.await(By.textContains("Pixel 9 · This phone")).click()
            instrumentation.waitForIdleSync()
            check(selected == phoneRoute)
            scenario.onActivity { wide = false }
            val current = hostNotification()
            check(current.deleteIntent == current.actions.single().actionIntent)
            checkNotNull(current.deleteIntent).send()
            nav.await(By.text("Go online"))
            nav.await(By.desc("More actions")).click()
            tap("Unlink")
            nav.await(By.textContains("The slot is freed"))
            scenario.onActivity {
                fixture.linked = false
                fixture.id = "replacement-phone"
                model.onExternalChange()
            }
            shot("removed.png", "Going online for the first time")
            val device = UiDevice.getInstance(instrumentation)
            check(!device.hasObject(By.desc("More actions")))
            check(!device.hasObject(By.textContains("The slot is freed")))
            scenario.onActivity {
                fixture.failRead = true
                model.onExternalChange()
            }
            runBlocking {
                withTimeout(10000) {
                    model.uiState.first { it.directoryFailure == RemoteDeviceReadFailure.Transient }
                }
            }
            shot("refresh-failed.png", "Going online for the first time")
            check(!device.hasObject(By.desc("More actions")))
            check(selected == phoneRoute)
            fixture.failRead = false
            tap("Go online")
            shot("relink.png", "Bring this phone online")
            check(!fixture.linked && store.read()?.hostId == "phone")
            tap("Go online")
            shot("relinked.png", "Pause")
            nav.await(By.text("Online"))
            check(store.read()?.hostId == fixture.id)
            check(selected == phoneRoute)
            runBlocking {
                withTimeout(10000) { model.uiState.first { it.deviceById(fixture.id) != null } }
            }
            val manager = checkNotNull(app.getSystemService(NotificationManager::class.java))
            val channel = hostNotification().channelId
            scenario.onActivity {
                fixture.linked = false
                fixture.id = "second-phone"
                model.onExternalChange()
            }
            shot("removed-online.png", "Going online for the first time")
            check(host.state.value.status == AndroidNodeHostStatus.Idle)
            check(manager.activeNotifications.none { it.notification.channelId == channel })
            check(!device.hasObject(By.desc("More actions")))
            check(selected == phoneRoute)
            tap("Go online")
            nav.await(By.text("Bring this phone online"))
            check(!fixture.linked)
            tap("Go online")
            nav.await(By.text("Online"))
            check(store.read()?.hostId == fixture.id)
            tap("Go offline")
            nav.await(By.textContains("still uses 1 slot"))
            fixture.fail = true
            tap("Go online")
            shot("failed.png", "Check your network")
            fixture.fail = false
            tap("Go online")
            nav.await(By.text("Online"))
            scenario.onActivity {
                it.startActivity(
                    Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                        .putExtra(Settings.EXTRA_CHANNEL_ID, channel),
                )
            }
            val toggle = nav.await(By.text("Show notifications"))
            check(host.state.value.status == AndroidNodeHostStatus.Online)
            toggle.click()
            runBlocking {
                withTimeout(10000) { host.state.first { it.status == AndroidNodeHostStatus.Idle } }
            }
            check(scenario.state == Lifecycle.State.CREATED)
            check(
                checkNotNull(manager.getNotificationChannel(channel)).importance ==
                    NotificationManager.IMPORTANCE_NONE,
            )
            tap("Show notifications")
            UiDevice.getInstance(instrumentation).pressBack()
            shot("blocked.png", "Background access requires")
            check(host.state.value.status == AndroidNodeHostStatus.Idle)
            check(manager.activeNotifications.none { it.notification.channelId == channel })
            scenario.onActivity {
                fixture.linked = false
                fixture.id = "third-phone"
                model.onExternalChange()
            }
            runBlocking {
                withTimeout(10000) {
                    model.uiState.first {
                        it.directoryConfirmedAt != null && it.deviceById("second-phone") == null
                    }
                }
            }
            instrumentation.waitForIdleSync()
            tap("Stay online only in the app")
            shot("in-app.png", "Leaving the app or locking the screen")
            check(!fixture.linked && store.read()?.hostId == "second-phone")
            scenario.onActivity { language = "zh-Hans" }
            shot("in-app-zh.png", "离开应用或锁屏后")
            scenario.onActivity { language = "en-US" }
            nav.await(By.textContains("Leaving the app or locking the screen"))
            tap("Go online")
            nav.await(By.text("Online"))
            check(fixture.linked && store.read()?.hostId == fixture.id)
            check(manager.activeNotifications.none { it.notification.channelId == channel })
            scenario.moveToState(Lifecycle.State.CREATED)
            runBlocking {
                withTimeout(10000) { host.state.first { it.status == AndroidNodeHostStatus.Idle } }
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            shot("left-app.png", "This phone went offline when you left the app")
            nav.await(By.desc("More actions")).click()
            tap("Unlink")
            nav.await(By.textContains("The slot is freed"))
            tap("Unlink")
            shot("cleanup.png", "clear the saved link")
            check(!fixture.linked && store.read()?.hostId == fixture.id)
            tap("Try again")
            runBlocking {
                withTimeout(10000) { host.state.first { it.status == AndroidNodeHostStatus.Idle } }
            }
            check(store.read() == null)
        }

    private class Fixture :
        AndroidNodeHostApi, EmbeddedNodeHostEngine, RemoteDeviceDirectoryService {
        @Volatile var fail = false
        @Volatile var failRead = false
        @Volatile var linked = false
        @Volatile var id = "phone"
        private var ready = false
        private val registration =
            AndroidHostTransportRegistration("a".repeat(64), "proof", 1700000000L)

        override suspend fun createIdentity(installationId: String) =
            EmbeddedHostIdentityResult(1L, registration)

        override suspend fun startHost(
            identityHandle: Long,
            params: EmbeddedHostStartParams,
        ): EmbeddedHostStarted {
            ready = false
            return EmbeddedHostStarted(2L, registration)
        }

        override suspend fun registration(hostHandle: Long, installationId: String) = registration

        override suspend fun configureRelays(
            hostHandle: Long,
            relayUrls: List<String>,
            relayToken: String?,
        ) = false

        override suspend fun nextEvent(hostHandle: Long): EmbeddedHostEvent {
            if (ready) awaitCancellation()
            ready = true
            return EmbeddedHostEvent.Ready
        }

        override fun reply(hostHandle: Long, replyId: Long, payload: ByteArray?) = Unit

        override fun watchNetworkChanges(hostHandle: Long) = AutoCloseable {}

        override suspend fun close(handle: Long) = Unit

        override fun discard(handle: Long) = Unit

        override suspend fun fetchTicketKeys() = listOf(AndroidHostTicketKey("k1", "A".repeat(43)))

        override suspend fun register(
            installationId: String,
            hostName: String,
            appVersion: String,
            osVersion: String,
            transport: AndroidHostTransportRegistration,
        ): AndroidHostRegistered {
            if (fail) throw ApiFailure.Network(IOException("offline"))
            linked = true
            return AndroidHostRegistered(
                id,
                1L,
                "computer-use-host:u:o:$id:1",
                listOf("https://relay.example"),
                "okr1.token",
            )
        }

        override suspend fun syncState(
            hostId: String,
            connectionGeneration: Long,
            installationId: String,
            hostName: String,
            appVersion: String,
            osVersion: String,
            transport: AndroidHostTransportRegistration,
        ) = AndroidHostStateSyncResult(hostId, listOf("https://relay.example"), "okr1.token")

        override suspend fun realtimeToken(hostId: String, connectionGeneration: Long) =
            byteArrayOf()

        override suspend fun v3Access(hostId: String, connectionGeneration: Long) = byteArrayOf()

        override suspend fun unregister(hostId: String, connectionGeneration: Long) = Unit

        override suspend fun deleteHost(hostId: String) {
            check(linked && hostId == id)
            linked = false
        }

        override suspend fun listDevices() =
            if (failRead) throw ApiFailure.Http(400, null, "read failed", null)
            else
                listOfNotNull(
                    if (linked)
                        RemoteDeviceItem(
                            id,
                            "Pixel 9",
                            false,
                            isAndroidHost = true,
                            services =
                                listOf(
                                        RemoteDevicePolicyService.EXEC,
                                        RemoteDevicePolicyService.FS,
                                        RemoteDevicePolicyService.FORWARD,
                                    )
                                    .map {
                                        RemoteDeviceServicePolicy(it, RemoteDevicePolicyAction.ASK)
                                    },
                            connections = listOf(RemoteDeviceConnectionInfo(id, "Pixel 9", null)),
                        )
                    else null,
                    RemoteDeviceItem(
                        "laptop",
                        "MacBook Air",
                        false,
                        connections =
                            listOf(RemoteDeviceConnectionInfo("laptop", "MacBook Air", null)),
                    ),
                )

        override suspend fun releases() = RemoteDeviceReleasesInfo()

        override suspend fun hostPresence(hostId: String) =
            RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Offline, null)

        override suspend fun orgMembers() = emptyList<WorkspaceMemberSummary>()

        override suspend fun cloudComputersUsage() = CloudComputersUsage(4, 0, 4)

        override suspend fun setServiceAccess(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            choice: RemoteDevicePolicyChoice,
        ) = Unit

        override suspend fun setSharing(deviceId: String, audience: RemoteDeviceSharingAudience) =
            Unit

        override suspend fun renameDevice(deviceId: String, displayName: String) = displayName

        override suspend fun deleteDevice(deviceId: String) = Unit

        override suspend fun updateDevice(deviceId: String, currentVersion: String) = Unit
    }
}
