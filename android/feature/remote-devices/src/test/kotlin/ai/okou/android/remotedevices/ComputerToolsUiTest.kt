package ai.okou.android.remotedevices

import ai.okou.android.*
import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.state.ComputersDirectoryScope
import ai.okou.android.state.ComputersDirectoryState
import android.content.ClipData
import android.os.PersistableBundle
import android.view.WindowManager.LayoutParams
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewModelScope
import kotlin.time.Instant
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

internal fun ComposeContentTestRule.setOkouContent(
    dark: Boolean = false,
    content: @Composable () -> Unit,
) = setContent { OkouTheme(dark = dark, content = content) }

internal fun ComposeContentTestRule.assertSessionWindowAllowsCapture() {
    runOnIdle {
        val window = checkNotNull(ShadowDialog.getLatestDialog()?.window)
        assertEquals(0, window.attributes.flags and LayoutParams.FLAG_SECURE)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class ComputerToolsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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

    private fun PhoneDetail.openComputer(device: RemoteDeviceItem) {
        service.listDevicesHandler = { listOf(device) }
        compose.runOnUiThread {
            model.setOpen(true, catalogOpen = false)
            model.select(device.id)
        }
        compose.setOkouContent { Detail(device.id) }
    }

    private fun PhoneDetail.refreshComputer(device: RemoteDeviceItem) = compose.runOnIdle {
        service.listDevicesHandler = { listOf(device) }
        model.onExternalChange()
    }

    private fun openDelete(device: RemoteDeviceItem) {
        compose.onNodeWithTag("computer-manage").performClick()
        compose.onNodeWithText("Delete computer").performClick()
        compose.onNodeWithText("Delete ${device.displayName}?").assertExists()
    }

    @Test
    fun computerDeletionRequiresFreshConfirmationAfterRenameOrLostAccess() = withPhoneDetail {
        val device = RemoteDeviceItem("mac", "Studio")
        val connected =
            device.copy(connections = listOf(RemoteDeviceConnectionInfo("host", "Mac", null)))
        val renamed = connected.copy(displayName = "Build Mac")
        openComputer(device)
        val confirm = compose.onNodeWithText("Delete")
        openDelete(device)
        refreshComputer(connected)
        confirm.assertIsEnabled()
        refreshComputer(renamed)
        confirm.assertDoesNotExist()
        openDelete(renamed)
        refreshComputer(renamed.copy(sharedWithMe = true))
        confirm.assertDoesNotExist()
        refreshComputer(renamed)
        confirm.assertDoesNotExist()
        assertTrue(service.deleteCalls.isEmpty())
        openDelete(renamed)
        confirm.performClick()
        compose.runOnIdle {
            assertEquals(listOf(device.id), service.deleteCalls)
            assertEquals(device.id, deleted)
        }
    }

    @Test
    fun failedDeleteStaysVisibleAfterARenameClosesTheDialog() = withPhoneDetail {
        val device = RemoteDeviceItem("mac", "Studio")
        val renamed = device.copy(displayName = "Build Mac")
        val response = CompletableDeferred<Unit>()
        service.deleteHandler = {
            response.await()
            throw httpError(409, "REVOCATION_PENDING", message = "Revocation pending")
        }
        openComputer(device)
        openDelete(device)
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Deleting…").assertExists()
        refreshComputer(renamed)
        compose.onNodeWithText("Deleting…").assertDoesNotExist()
        compose.runOnIdle { response.complete(Unit) }

        val message = "Still closing previous access. Try again shortly."
        compose.onNodeWithText(message).assertIsDisplayed()
        compose.onNodeWithText("Delete").assertDoesNotExist()
        openDelete(renamed)
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.onNodeWithText("Delete").performClick()
        compose.onNode(hasText(message) and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.runOnIdle {
            assertEquals(listOf(device.id, device.id), service.deleteCalls)
            assertNull(deleted)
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
    fun catalogPromotesLocalGrantsAheadOfPersonalHistoryAndNumericNames() {
        fun computer(number: Int, access: String? = null) =
            RemoteDeviceItem(
                id = "dev-$number",
                displayName = "dev-$number",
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
        val catalog = ComputersCatalog(initial)
        fun sections(state: RemoteDeviceDirectoryUiState) =
            checkNotNull(catalog.sections(ComputersDirectoryScope.All, "", state.recentAccess))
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
        compose.assertSessionWindowAllowsCapture()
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
}
