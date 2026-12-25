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
import android.app.ActivityManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.res.Configuration
import android.os.LocaleList
import android.view.KeyEvent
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
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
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
                    store,
                    { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                )
            val session = autoClose(ThisPhone(host))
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
            val am = checkNotNull(app.getSystemService(ActivityManager::class.java))
            fun restrict(restricted: Boolean) {
                val mode = if (restricted) "ignore" else "allow"
                val output =
                    device.executeShellCommand(
                        "cmd appops set ${app.packageName} RUN_ANY_IN_BACKGROUND $mode",
                    )
                check(
                    device.wait(
                        object : Condition<UiDevice, Boolean> {
                            override fun apply(value: UiDevice) =
                                am.isBackgroundRestricted == restricted
                        },
                        10000,
                    ) == true,
                ) {
                    "Background restriction did not change to $restricted. $output"
                }
            }
            check(!am.isBackgroundRestricted)
            onCleanup { if (am.isBackgroundRestricted) restrict(false) }
            fun event(e: EmbeddedHostEvent) {
                check(fixture.events.trySend(e).isSuccess)
            }
            fun shade(file: String, warning: String) {
                check(device.openNotification())
                shot(file, warning)
                check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
                nav.await(By.text("This phone"))
            }
            shot("catalog.png", "This phone")
            tap("This phone")
            tap("Go online")
            shot("consent.png", "Bring this phone online")
            tap("Go online")
            nav.await(By.text("Going online"))
            shade("starting.png", "Dismiss this notification to cancel")
            event(EmbeddedHostEvent.Ready)
            shot("online.png", "Okou will run in the background")
            check(!device.hasObject(By.text("Not now")))
            val old = stopIntent()
            check(old == hostNotification().deleteIntent)
            event(EmbeddedHostEvent.ActiveSessions(1))
            check(
                device.wait(
                    object : Condition<UiDevice, Boolean> {
                        override fun apply(value: UiDevice) =
                            hostNotification()
                                .extras
                                .getCharSequence(android.app.Notification.EXTRA_TITLE)
                                .toString()
                                .contains("In use")
                    },
                    10000,
                ) == true,
            )
            shade("active.png", "Dismiss this notification to go offline")
            restrict(true)
            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            shot("restricted.png", "Not now")
            check(!device.hasObject(By.textContains("Okou will run in the background")))
            scenario.onActivity { language = "zh-Hans" }
            shot("restricted-zh.png", "暂不处理")
            val normalPause = nav.await(By.text("暂停")).visibleBounds
            scenario.onActivity { large = true }
            nav.await(By.text("暂停")) {
                it.visibleBounds.height() > normalPause.height() ||
                    it.visibleBounds.width() > normalPause.width()
            }
            shot("large.png", "后台运行受限")
            scenario.onActivity { large = false }
            nav.await(By.text("暂停")) { it.visibleBounds.width() == normalPause.width() }
            tap("暂不处理")
            shot("collapsed-zh.png", "受限")
            nav.await(By.textContains("后台运行")) { it.isEnabled }.click()
            shot("sheet-zh.png", "可能增加耗电")
            tap("关闭")
            scenario.onActivity { language = "en-US" }
            shot("collapsed.png", "Restricted")
            event(EmbeddedHostEvent.Offline)
            shot("reconnecting.png", "Reconnecting")
            check(!device.hasObject(By.text("Restricted")))
            event(EmbeddedHostEvent.Ready)
            nav.await(By.text("Restricted"))
            tap("Pause")
            shot("paused.png", "Resume")
            check(!device.hasObject(By.text("Restricted")))
            tap("Resume")
            event(EmbeddedHostEvent.Ready)
            nav.await(By.text("Restricted"))
            check(!device.hasObject(By.text("Not now")))
            checkNotNull(hostNotification().deleteIntent).let { check(it != old) }
            old.send()
            instrumentation.waitForIdleSync()
            nav.await(By.text("Pause"))
            nav.await(By.textContains("Background activity")) { it.isEnabled }.click()
            shot("sheet.png", "Choose Optimized")
            // Lift the restriction while the sheet is open. The next resume must reread it.
            restrict(false)
            tap("Open settings")
            // The app has no resumed window while the system owns the screen.
            nav.await(By.text("App info"))
            nav.await(By.text("Okou Debug"))
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            shot("returned.png", "Okou will run in the background")
            check(!device.hasObject(By.text("Restricted")))
            check(host.state.value.status == AndroidNodeHostStatus.Online)
            val current = hostNotification()
            check(current.deleteIntent == current.actions.single().actionIntent)
            check(device.openNotification())
            val warning = By.textContains("Dismiss this notification to go offline")
            nav.await(warning).swipe(Direction.LEFT, 1f, 4000)
            check(device.wait(Until.gone(warning), 10000) == true)
            check(device.pressKeyCode(KeyEvent.KEYCODE_BACK))
            shot("offline.png", "still uses 1 slot")
            check(host.state.value.status == AndroidNodeHostStatus.Idle)
        }

    private class Fixture :
        AndroidNodeHostApi, EmbeddedNodeHostEngine, RemoteDeviceDirectoryService {
        @Volatile var fail = false
        @Volatile var failRead = false
        @Volatile var linked = false
        @Volatile var id = "phone"
        val events = Channel<EmbeddedHostEvent>(Channel.UNLIMITED)
        private val registration =
            AndroidHostTransportRegistration("a".repeat(64), "proof", 1700000000L)

        override suspend fun createIdentity(installationId: String) =
            EmbeddedHostIdentityResult(1L, registration)

        override suspend fun startHost(
            identityHandle: Long,
            params: EmbeddedHostStartParams,
        ): EmbeddedHostStarted {
            return EmbeddedHostStarted(2L, registration)
        }

        override suspend fun registration(hostHandle: Long, installationId: String) = registration

        override suspend fun configureRelays(
            hostHandle: Long,
            relayUrls: List<String>,
            relayToken: String?,
        ) = false

        override suspend fun nextEvent(hostHandle: Long): EmbeddedHostEvent = events.receive()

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
