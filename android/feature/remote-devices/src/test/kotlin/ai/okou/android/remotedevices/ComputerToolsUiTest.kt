package ai.okou.android.remotedevices

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ComputersDirectoryState
import android.app.ActivityManager
import android.content.ClipData
import android.os.PersistableBundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class ComputerToolsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h892dp-mdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun stackedSessionActionsKeepTheirBoundsWhenTheComputerArrives() {
        val clock = TestTimeSource()
        val state =
            mutableStateOf(
                RemoteDeviceDirectoryUiState(
                    directoryRefreshing = true,
                    directoryStartedAt = clock.markNow(),
                ),
            )
        clock += ContentReadFeedbackDelayMillis.milliseconds
        val announcements = PaneReadAnnouncements()
        compose.setOkouContent {
            ComputerDetailHost(null, state.value, "mac", "owner", false, announcements, {}, {})
        }
        val actions = compose.onNodeWithTag("computer-session-actions", useUnmergedTree = true)
        val before = actions.assertIsDisplayed().getUnclippedBoundsInRoot()
        val desktop = compose.onNodeWithText("Desktop")
        val terminal = compose.onNodeWithText("Terminal")
        desktop.assertDoesNotExist()
        terminal.assertDoesNotExist()

        val host =
            RemoteDeviceConnectionInfo(
                "host",
                "Mac",
                null,
                supportsTerminal = true,
                supportsRemoteDesktop = true,
            )
        val mac =
            RemoteDeviceItem(
                "mac",
                "Mac",
                accessAllowed = true,
                connections = listOf(host),
                serviceSessions = true,
                supportsTunnelV3 = true,
            )
        compose.runOnIdle {
            state.value =
                RemoteDeviceDirectoryUiState(
                    devices = listOf(mac),
                    presenceByHostId =
                        mapOf(
                            host.id to RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online),
                        ),
                )
        }
        desktop.assertIsDisplayed()
        terminal.assertIsDisplayed()
        val after = actions.getUnclippedBoundsInRoot()
        assertTrue(
            "Expected more than two 48 dp targets and their gap, got $after",
            after.height > 104.dp,
        )
        assertEquals(before, after)
    }

    @Test
    fun phoneControlBelongsOnlyToTheMatchingOwnedAndroidRow() {
        val local = phoneRow("local-id")
        val link = PhoneLink.Linked(local.id)
        assertEquals(ThisPhoneId, local.routeId(link))
        assertEquals(local.id, local.routeId(PhoneLink.Loading))
        assertEquals(local.id, local.copy(sharedWithMe = true).routeId(link))
        assertEquals(local.id, local.copy(isAndroidHost = false).routeId(link))
        assertEquals("other-id", phoneRow("other-id").routeId(link))
        assertTrue(link.allowsGrants(local))
        assertFalse(PhoneLink.Loading.allowsGrants(local))
        assertFalse(PhoneLink.ReadFailed.allowsGrants(local))
        assertFalse(PhoneLink.Corrupt.allowsGrants(local))
        assertFalse(link.canManageRemotely(local))
        assertTrue(link.canManageRemotely(phoneRow("other-id")))
    }

    private val api = AndroidNodeHostControllerTest.FakeHostApi()
    private val engine = AndroidNodeHostControllerTest.FakeHostEngine()

    private fun testPhone(
        store: AndroidHostIdentityStore =
            FileAndroidHostIdentityStore({ compose.activity.cacheDir }, "test-phone"),
        folders: PhoneFolders? = null,
    ): ThisPhone {
        val host =
            AndroidNodeHostController(
                api,
                engine,
                store,
                { AndroidHostDeviceInfo("Pixel", "1.0.0", "Android 15") },
                dispatcher = Dispatchers.Unconfined,
                folders = folders,
            )
        return ThisPhone(host)
    }

    private fun phoneRow(id: String) =
        RemoteDeviceItem(
            id = id,
            displayName = "Pixel",
            isAndroidHost = true,
            accessAllowed = true,
            connections = listOf(RemoteDeviceConnectionInfo(id, "Pixel", null)),
            services =
                listOf(
                    RemoteDeviceServicePolicy(
                        RemoteDevicePolicyService.FS,
                        RemoteDevicePolicyAction.ALLOW,
                    ),
                    RemoteDeviceServicePolicy(
                        RemoteDevicePolicyService.EXEC,
                        RemoteDevicePolicyAction.ASK,
                    ),
                    RemoteDeviceServicePolicy(
                        RemoteDevicePolicyService.FORWARD,
                        RemoteDevicePolicyAction.ASK,
                    ),
                ),
        )

    private inner class PhoneDetail(val phone: ThisPhone) {
        val service = RemoteDeviceDirectoryFixture.FakeService()
        val model =
            RemoteDeviceDirectoryModel(
                service,
                { true },
                phone = phone,
                onSessionFailure = { throw it },
            )
        val announcements = PaneReadAnnouncements()
        var deleted: String? = null

        @Composable
        fun Detail(id: String?, actionsEnabled: Boolean = true) {
            ComputerDetailHost(
                model,
                model.uiState.collectAsState().value,
                id,
                "owner",
                false,
                announcements,
                {},
                { deleted = it },
                actionsEnabled = actionsEnabled,
            )
        }

        fun openPhone(content: @Composable () -> Unit = { Detail(ThisPhoneId) }) {
            compose.runOnUiThread {
                model.setOpen(true, catalogOpen = false)
                model.select(ThisPhoneId)
            }
            compose.setOkouContent(content = content)
        }

        fun revokeAccess() {
            compose.onNodeWithTag("computer-agent-access-row").performScrollTo().performClick()
            compose.onNodeWithText("Allow for 1 hour").assertIsEnabled()
            compose.onNodeWithText("Stop access and ask every time").performClick()
        }
    }

    private fun withPhoneDetail(phone: ThisPhone = testPhone(), block: PhoneDetail.() -> Unit) {
        val detail = PhoneDetail(phone)
        try {
            detail.block()
        } finally {
            compose.runOnUiThread {
                phone.close()
                detail.model.viewModelScope.cancel()
            }
        }
    }

    @Test
    fun cachedAndroidRowAllowsRevocationWhileWaitingToIdentifyAnotherPhone() {
        withPhoneDetail {
            val other = phoneRow("other-id")
            val cached = RemoteDeviceDirectoryUiState(devices = listOf(other))
            compose.setOkouContent {
                ComputerDetailHost(model, cached, other.id, "owner", false, announcements, {}, {})
            }
            compose.onNodeWithTag("computer-agent-access-row").performScrollTo().performClick()
            compose.onNodeWithText("Stop access and ask every time").assertIsEnabled()
            compose.onNodeWithText("Allow for 1 hour").assertDoesNotExist()
            compose.runOnIdle { phone.prepare() }
            compose.onNodeWithText("Allow for 1 hour").assertIsEnabled()
            compose.runOnIdle { assertTrue(api.registerCalls.isEmpty()) }
        }
    }

    @Test
    fun backgroundRestrictionFollowsAndroidAndDismissalLastsOneSession() {
        val phone = testPhone()
        val activity = compose.activity
        val manager = shadowOf(checkNotNull(activity.getSystemService(ActivityManager::class.java)))
        val warning = compose.onNodeWithText("Background activity restricted")
        val row = compose.onNodeWithText("Background activity")
        fun event(value: EmbeddedHostEvent) {
            compose.runOnIdle { runBlocking { engine.sendEvent(value) } }
        }
        fun returnFromSettings(restricted: Boolean) {
            val intent = checkNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, intent.action)
            assertEquals("package:${activity.packageName}", intent.dataString)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            manager.setBackgroundRestricted(restricted)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        }
        try {
            manager.setBackgroundRestricted(true)
            compose.runOnUiThread { phone.prepare() }
            compose.setOkouContent {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    PhoneConnection(phone.uiState(), true, {}, {})
                }
            }
            warning.assertDoesNotExist()
            compose.runOnIdle { phone.start(AndroidNodeHostControllerTest.TestNotification()) }
            warning.assertDoesNotExist()
            event(EmbeddedHostEvent.Ready)
            warning.assertExists()
            row.assertDoesNotExist()
            val cutoff = compose.runOnIdle { checkNotNull(phone.deadline) }
            compose.onNodeWithText("Open settings").performScrollTo().performClick()
            returnFromSettings(true)
            warning.assertExists()
            compose.onNodeWithText("Not now").performScrollTo().performClick()
            warning.assertDoesNotExist()
            row.assertExists()
            event(EmbeddedHostEvent.Offline)
            row.assertDoesNotExist()
            warning.assertDoesNotExist()
            event(EmbeddedHostEvent.Ready)
            row.assertExists()
            compose.runOnIdle { phone.pause() }
            row.assertDoesNotExist()
            compose.runOnIdle { phone.start(AndroidNodeHostControllerTest.TestNotification()) }
            event(EmbeddedHostEvent.Ready)
            warning.assertDoesNotExist()
            row.performScrollTo().performClick()
            compose.onNodeWithText("Choose Optimized", substring = true).assertExists()
            compose.onNodeWithText("Open settings").performClick()
            returnFromSettings(false)
            warning.assertDoesNotExist()
            row.assertDoesNotExist()
            compose
                .onNodeWithText("Okou will run in the background", substring = true)
                .assertExists()
            compose.runOnIdle {
                assertEquals(cutoff, phone.deadline)
                phone.stop()
            }
            manager.setBackgroundRestricted(true)
            compose.runOnIdle { phone.start(null) }
            event(EmbeddedHostEvent.Ready)
            warning.assertDoesNotExist()
            row.assertDoesNotExist()
            compose.runOnIdle { phone.stop() }
            compose.runOnIdle { phone.start(AndroidNodeHostControllerTest.TestNotification()) }
            event(EmbeddedHostEvent.Ready)
            warning.assertExists()
        } finally {
            compose.runOnUiThread { phone.close() }
        }
    }

    @Test
    fun phoneFileAccessOpensFromAnOfflinePhoneAndUsesTheTreePicker() {
        val context = compose.activity.applicationContext
        val folders = PhoneFolders({ context }, "test-phone")
        runBlocking { folders.refresh() }
        withPhoneDetail(testPhone(folders = folders)) {
            service.listDevicesHandler = {
                listOfNotNull(phone.state.value.hostId?.let(::phoneRow))
            }
            openPhone()
            compose.onNodeWithText("File access").performScrollTo().performClick()
            compose.onNodeWithText("No folders added").assertExists()
            compose.onNodeWithText("Add folder").performScrollTo().performClick()
            val picker = checkNotNull(shadowOf(compose.activity).nextStartedActivityForResult)
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT_TREE, picker.intent.action)
            compose.activityRule.scenario.onActivity {
                assertTrue(
                    it.activityResultRegistry.dispatchResult(
                        picker.requestCode,
                        android.app.Activity.RESULT_CANCELED,
                        null,
                    ),
                )
            }
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("None added").assertExists()
            assertTrue(api.registerCalls.isEmpty())
            assertNull(deleted)
        }
    }

    @Test
    fun phoneDetailConfirmsBeforeRegistrationAndUnlinksThroughOfflineNote() {
        withPhoneDetail {
            service.listDevicesHandler = {
                listOfNotNull(phone.state.value.hostId?.let(::phoneRow))
            }
            openPhone()
            compose.onNodeWithText("Go online").performClick()
            compose.onNodeWithText("Bring this phone online").assertExists()
            compose.onNodeWithText("30 minutes").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(30, phone.minutes)
                assertTrue(api.registerCalls.isEmpty())
            }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Bring this phone online").assertDoesNotExist()
            compose.runOnIdle { phone.start(null) }
            compose.onNodeWithText("Going online").assertExists()
            compose.runOnIdle { runBlocking { engine.sendEvent(EmbeddedHostEvent.Ready) } }
            compose.onNodeWithText("Pause").performClick()
            compose.onNodeWithText("Paused").assertExists()
            compose.onNodeWithText("Go offline").performClick()
            compose.onNodeWithTag("computer-manage").performClick()
            compose.onNodeWithText("Rename phone").performClick()
            compose.onNodeWithTag("computer-rename-input").assertExists()
            compose.onNodeWithText("Cancel").performClick()
            revokeAccess()
            compose.runOnIdle {
                assertEquals(RemoteDevicePolicyChoice.Ask, service.policyCalls.single().third)
            }
            compose
                .onNodeWithText("This phone is still linked.", substring = true)
                .performScrollTo()
                .performFirstLinkClick()
            compose.runOnIdle { assertTrue(api.deleteCalls.isEmpty()) }
            compose.onNodeWithText("Unlink").performClick()
            compose.runOnIdle {
                assertEquals(listOf("host-1"), api.deleteCalls)
                assertTrue(service.deleteCalls.isEmpty())
                assertEquals(ThisPhoneId, deleted)
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1000dp-h800dp-mdpi")
    fun cancellingUnlinkReturnsToItsOpenerUnlessFocusMovesInEitherPane() {
        val store = FileAndroidHostIdentityStore({ compose.activity.cacheDir }, "unlink-focus")
        val id = "linked-phone"
        store.updateHostId(store.getOrCreateInstallationId().installationId, id)
        withPhoneDetail(testPhone(store)) {
            service.listDevicesHandler = { listOf(phoneRow(id)) }
            var enabled by mutableStateOf(true)
            lateinit var input: InputModeManager
            openPhone {
                input = LocalInputModeManager.current
                val listFocus = remember { PaneFocus() }
                Row {
                    BasicTextField(
                        state = rememberTextFieldState(),
                        modifier =
                            Modifier.width(344.dp).testTag("search").then(listFocus.observer),
                    )
                    CompositionLocalProvider(LocalPaneFocus provides listFocus) {
                        Detail(ThisPhoneId, actionsEnabled = enabled)
                    }
                }
            }
            val linkedNote =
                compose.onNodeWithText(
                    "This phone is still linked.",
                    substring = true,
                    useUnmergedTree = true,
                )
            compose.runOnIdle { assertTrue(input.requestInputMode(InputMode.Keyboard)) }
            val menu = compose.onNodeWithTag("computer-manage")
            val search = compose.onNodeWithTag("search")
            fun openLink() {
                linkedNote.performScrollTo().performFirstLinkClick()
            }
            fun openMenu() {
                menu.performClick()
                compose.onNodeWithText("Unlink").performClick()
            }
            fun cancelWhileDisabled(open: () -> Unit, behind: SemanticsNodeInteraction) {
                behind.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                open()
                compose.onNodeWithText("Unlink").assertIsEnabled()
                compose.runOnIdle { enabled = false }
                compose.onNodeWithText("Unlink").assertIsNotEnabled()
                compose.onNodeWithText("Cancel").performClick()
                linkedNote.assert(!hasAnyDescendant(isFocused()))
                behind.assertIsFocused()
            }

            cancelWhileDisabled(::openLink, search)
            compose.runOnIdle { enabled = true }
            linkedNote.assert(hasAnyDescendant(isFocused()))

            cancelWhileDisabled(::openMenu, search)
            compose.runOnIdle { enabled = true }
            menu.assertIsFocused()

            fun moveWhileDisabled(
                open: () -> Unit,
                from: SemanticsNodeInteraction,
                to: SemanticsNodeInteraction,
            ) {
                cancelWhileDisabled(open, from)
                to.assertIsNotFocused().performSemanticsAction(SemanticsActions.RequestFocus)
                to.assertIsFocused()
                compose.runOnIdle { enabled = true }
                menu.assertIsEnabled().assertIsNotFocused()
                linkedNote.assert(!hasAnyDescendant(isFocused()))
                to.assertIsFocused()
            }
            val back = compose.onNodeWithContentDescription("Back")
            for (open in listOf(::openLink, ::openMenu)) {
                moveWhileDisabled(open, back, search)
                moveWhileDisabled(open, search, back)
            }
            compose.runOnIdle { assertTrue(api.deleteCalls.isEmpty()) }
        }
    }

    @Test
    fun remoteRemovalRequiresConfirmationAndKeepsTheOpenPhoneControlsAfterRegistration() {
        val store = FileAndroidHostIdentityStore({ compose.activity.cacheDir }, "relink")
        val oldId = "removed-phone"
        val installation = store.getOrCreateInstallationId().installationId
        store.updateHostId(installation, oldId)
        val directory = ComputersDirectoryState(oldId)
        withPhoneDetail(testPhone(store)) {
            service.listDevicesHandler = { throw httpError(400, message = "Read failed") }
            compose.setOkouContent {
                ComputersVisibilityLifecycle(model, true, directory)
                Detail(directory.deviceId)
            }
            compose.runOnIdle { model.setOpen(true, catalogOpen = false) }
            val linkedNote = compose.onNodeWithText("This phone is still linked.", substring = true)
            linkedNote.assertExists()
            val menu = compose.onNodeWithTag("computer-manage")
            menu.performClick()
            compose.onNodeWithText("Unlink").performClick()
            val confirmation =
                compose.onNodeWithText("This will stop remote access", substring = true)
            confirmation.assertExists()
            compose.runOnIdle {
                assertEquals(ThisPhoneId, directory.deviceId)
                assertEquals(
                    RemoteDeviceReadFailure.Transient,
                    model.uiState.value.directoryFailure,
                )
                phone.notificationDenied()
                service.listDevicesHandler = { emptyList() }
                model.onExternalChange()
            }
            linkedNote.assertDoesNotExist()
            confirmation.assertDoesNotExist()
            menu.assertDoesNotExist()
            compose.runOnIdle {
                service.listDevicesHandler = { throw httpError(400, message = "Read failed") }
                model.onExternalChange()
            }
            linkedNote.assertDoesNotExist()
            menu.assertDoesNotExist()
            compose.onNodeWithText("Go online").performClick()
            compose.onNodeWithText("Bring this phone online").assertExists()
            val background =
                compose.onNodeWithText("Okou will run in the background", substring = true)
            background.assertExists()
            compose.onNodeWithText("Cancel").performClick()
            compose.runOnIdle {
                assertTrue(api.registerCalls.isEmpty())
                assertEquals(oldId, store.read()?.hostId)
            }
            compose.onNodeWithText("Stay online only in the app").performScrollTo().performClick()
            compose.onNodeWithText("Bring this phone online").assertExists()
            compose
                .onNodeWithText(
                    "Leaving the app or locking the screen will take this phone offline.",
                )
                .assertExists()
            background.assertDoesNotExist()
            compose.runOnIdle {
                assertTrue(api.registerCalls.isEmpty())
                service.listDevicesHandler = { listOf(phoneRow("host-1")) }
            }
            compose.onNode(hasText("Go online") and hasAnyAncestor(isDialog())).performClick()
            compose.runOnIdle { runBlocking { engine.sendEvent(EmbeddedHostEvent.Ready) } }
            revokeAccess()
            compose.onNodeWithText("Go offline").performScrollTo().performClick()
            linkedNote.assertExists()
            menu.performClick()
            compose.onNodeWithText("Rename phone").performClick()
            compose.onNodeWithTag("computer-rename-input").performTextReplacement("New Pixel")
            compose.onNodeWithText("Save").performClick()
            compose.runOnIdle {
                assertEquals(listOf(installation), api.registerCalls)
                assertEquals("host-1", store.read()?.hostId)
                assertEquals("host-1", service.policyCalls.single().first)
                assertEquals(RemoteDevicePolicyChoice.Ask, service.policyCalls.single().third)
                assertEquals(listOf("host-1" to "New Pixel"), service.renameCalls)
                assertEquals(ThisPhoneId, directory.deviceId)
                assertTrue(api.deleteCalls.isEmpty())
            }
            menu.performClick()
            compose.onNodeWithText("Unlink").performClick()
            compose.onNodeWithText("Unlink").performClick()
            compose.runOnIdle {
                assertEquals(listOf("host-1"), api.deleteCalls)
                assertEquals(ThisPhoneId, deleted)
                assertNull(store.read())
            }
        }
    }

    @Test
    fun removedPhoneRetainsOnlyLocalCleanupOnThePhoneRoute() {
        val file = FileAndroidHostIdentityStore({ compose.activity.cacheDir }, "cleanup")
        val id = "host-1"
        file.updateHostId(file.getOrCreateInstallationId().installationId, id)
        val store =
            object : AndroidHostIdentityStore by file {
                var readOnly = true

                override fun clear() {
                    if (readOnly) throw IOException("read-only storage")
                    file.clear()
                }
            }
        withPhoneDetail(testPhone(store)) {
            service.listDevicesHandler = { listOf(phoneRow(id)) }
            openPhone()
            compose.onNodeWithTag("computer-manage").performClick()
            compose.onNodeWithText("Unlink").performClick()
            compose.onNodeWithText("Unlink").performClick()
            compose
                .onNodeWithText("Couldn’t clear the saved link on this phone. Try again.")
                .assertExists()
            compose.onNodeWithTag("computer-manage").assertDoesNotExist()
            compose.onNodeWithTag("computer-agent-access-row").assertDoesNotExist()
            compose.onNodeWithText("Go online").assertDoesNotExist()
            compose.runOnIdle {
                assertNull(model.uiState.value.deviceById(id))
                assertNull(deleted)
                assertEquals(id, file.read()?.hostId)
                store.readOnly = false
            }
            compose.onNodeWithText("Try again").performScrollTo().performClick()
            compose.runOnIdle {
                assertEquals(listOf(id), api.deleteCalls)
                assertTrue(service.deleteCalls.isEmpty())
                assertNull(file.read())
                assertEquals(ThisPhoneId, deleted)
                assertEquals(PhoneLink.Unlinked, phone.link.value)
                assertTrue(api.registerCalls.isEmpty())
            }
        }
    }

    @Test
    fun catalogPromotesLocalGrantsAheadOfPersonalHistoryAndNumericNames() {
        fun computer(number: Int, access: String? = null) =
            RemoteDeviceItem(
                id = "dev-$number",
                displayName = "dev-$number",
                accessAllowed = false,
                lastAccessedAt = access?.let { Instant.parse(it) },
            )
        val devices =
            listOf(
                computer(11),
                computer(2),
                computer(3, "2026-12-22T12:00:00.000Z"),
                computer(4, "2026-12-23T12:00:00.000Z"),
                computer(5, "2026-12-24T12:00:00.000Z").copy(sharedWithMe = true),
            )
        val initial = RemoteDeviceDirectoryUiState(devices = devices)
        fun sections(state: RemoteDeviceDirectoryUiState) =
            checkNotNull(computersCatalogSections(state, ComputersDirectoryScope.All, ""))
        val expected = listOf("dev-4", "dev-3", "dev-2", "dev-11")
        assertEquals(expected, sections(initial).mine.map { it.id })
        val after = sections(initial.accessed("dev-2"))
        assertEquals(listOf("dev-2", "dev-4", "dev-3", "dev-11"), after.mine.map { it.id })
        assertEquals(listOf("dev-5"), after.shared.map { it.id })
    }

    @Test
    fun onlySelectableCaptureLimitsAppearInThePanel() {
        var selected: CaptureLimit? = null
        compose.setOkouContent {
            val supported = listOf(CaptureLimit.Auto, CaptureLimit.FullHd, CaptureLimit.Qhd)
            ResolutionSheet(CaptureLimit.FullHd, supported, {}) { selected = it }
        }
        compose.onNodeWithText("1080p").assertIsSelected()
        compose.onNodeWithText("4K").assertDoesNotExist()
        compose.onNodeWithText("1440p").performClick()
        compose.runOnIdle { assertEquals(CaptureLimit.Qhd, selected) }
    }

    @Test
    fun statisticsUseActualStreamDimensionsAndSelectedPath() {
        compose.setOkouContent(dark = true) {
            Column {
                val display = DisplaySpec(1640, 1080, Hevc)
                StatisticsRows(display, DesktopStatistics(33, 4096, 256, DesktopPath(false, 42)))
            }
        }
        compose.onNodeWithText("1640 × 1080 · HEVC").assertExists()
        compose.onNodeWithText("33").assertExists()
        compose.onNodeWithText("Relay").assertExists()
        compose.onNodeWithText("42 ms").assertExists()
    }

    @Test
    fun monitorCanRetryAfterTheNativeLibraryIsUnavailable() {
        var attempts = 0
        compose.setOkouContent {
            ComputerUsageSheet(onDismiss = {}) { publish ->
                if (++attempts == 1) {
                    // The host JVM has no Android shared library.
                    NodeTransport.install(compose.activity)
                }
                publish(ComputerUsage(42.0, null, null, null, null))
            }
        }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose
            .onNodeWithText("This computer can’t open this type of session.")
            .assertTextColor(colors.onSurfaceVariant)
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithText("42%").assertExists()
    }

    @Test
    fun monitorReleasesItsReaderOnPauseAndCloseAndStartsFreshOnResume() {
        val visible = mutableStateOf(true)
        val readers = mutableListOf<Job>()
        compose.setOkouContent {
            if (visible.value)
                ComputerUsageSheet(onDismiss = { visible.value = false }) { publish ->
                    readers += currentCoroutineContext().job
                    publish(ComputerUsage(readers.size.toDouble(), null, null, null, null))
                    awaitCancellation()
                }
        }
        compose.onNodeWithText("1%").assertExists()
        compose.runOnIdle { assertTrue(readers.single().isActive) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        compose.runOnUiThread { assertTrue(readers.single().isCancelled) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.onNodeWithText("2%").assertExists()
        compose.runOnIdle { assertTrue(readers[1].isActive) }
        compose.onNodeWithText("Close").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithText("2%").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(2, readers.size)
            assertTrue(readers.all { it.isCancelled })
        }
    }

    @Test
    fun absentDiskIsNotPresentedAsUnused() {
        compose.setOkouContent {
            Column { ComputerUsageRows(ComputerUsage(30.0, Capacity(300, 400), null, 32, 0)) }
        }
        compose.onNodeWithText("30%").assertExists()
        compose.onNodeWithText("—").assertExists()
        compose.onNodeWithText("Download").assertExists()
        compose.onNodeWithText("Upload").assertExists()
    }

    @Test
    fun anExplicitFileCopyRoundTripsUsingAContentUriAndItsOriginalDisplayName() = runTest {
        val phone = AndroidClipboardTransfer(compose.activity.window.decorView) { true }
        val content = "hello".encodeToByteArray()
        val name = "report.txt"
        phone.receive(ClipboardOffer.File(7, content.size, name), WireFixture(content))
        val wire = WireFixture()
        phone.send(wire)
        val label = name.encodeToByteArray()
        val expected =
            byteArrayOf(5, 0, 0, 0, (content.size + 1 + label.size).toByte(), label.size.toByte()) +
                label +
                content
        assertArrayEquals(expected, wire.sent)
    }

    @Test
    fun rejectsSensitiveOrMultipleItemsBeforeReadingTheirContents() {
        val clip = ClipData.newPlainText(null, "test")
        assertEquals("test", clip.singleClipboardItem().text)
        clip.description.extras =
            PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        assertTrue(runCatching { clip.singleClipboardItem() }.isFailure)
        val multiple = ClipData.newPlainText(null, "first")
        multiple.addItem(ClipData.Item("second"))
        assertTrue(runCatching { multiple.singleClipboardItem() }.isFailure)
    }

    @Test
    fun setupIllustrationsKeepLayoutDimensionsAcrossDensityScaling() {
        compose.setContent {
            OkouTheme(false) {
                Column(Modifier.width(300.dp)) {
                    ComputerSetupPicture(linux = false, modifier = Modifier.testTag("mac-setup"))
                    ComputerSetupPicture(linux = true, modifier = Modifier.testTag("linux-setup"))
                }
            }
        }
        compose
            .onNodeWithTag("mac-setup")
            .assertWidthIsEqualTo(208.dp)
            .assertHeightIsEqualTo(127.dp)
        compose
            .onNodeWithTag("linux-setup")
            .assertWidthIsEqualTo(138.dp)
            .assertHeightIsEqualTo(100.dp)
    }

    private fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
        val layouts = mutableListOf<TextLayoutResult>()
        performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
        val layout = layouts.single().layoutInput
        assertEquals(layout.text.text, expected, layout.style.color)
    }
}
