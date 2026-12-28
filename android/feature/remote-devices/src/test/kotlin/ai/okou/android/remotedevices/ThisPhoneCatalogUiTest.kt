package ai.okou.android.remotedevices

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceServicePolicy
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class ThisPhoneCatalogUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class MemoryIdentityStore(private var stored: StoredAndroidHostIdentity?) :
        AndroidHostIdentityStore {
        override fun read(): StoredAndroidHostIdentity? = stored

        override fun getOrCreateInstallationId(): StoredAndroidHostIdentity =
            stored ?: StoredAndroidHostIdentity("install-1").also { stored = it }

        override fun updateHostId(installationId: String, hostId: String) {
            stored = StoredAndroidHostIdentity(installationId, hostId)
        }

        override fun clear() {
            stored = null
        }
    }

    private fun phoneDevice(id: String, name: String, granted: Boolean = false) =
        RemoteDeviceItem(
            id = id,
            displayName = name,
            accessAllowed = granted,
            isAndroidHost = true,
            connections = listOf(RemoteDeviceConnectionInfo(id, name, null)),
            services =
                listOf(
                    RemoteDeviceServicePolicy(
                        RemoteDevicePolicyService.FS,
                        if (granted) RemoteDevicePolicyAction.ALLOW
                        else RemoteDevicePolicyAction.ASK,
                    ),
                ),
        )

    private fun macDevice(id: String = "mac-1", name: String = "Mac Studio") =
        RemoteDeviceItem(
            id = id,
            displayName = name,
            accessAllowed = false,
            connections = listOf(RemoteDeviceConnectionInfo("host-$id", name, null)),
            software =
                RemoteDeviceSoftwareInfo(
                    product = RemoteDeviceSoftwareProduct.DESKTOP,
                    version = "1.2.0",
                    supportsRemoteUpdate = false,
                ),
        )

    @Test
    fun coldStartShowsThisPhoneImmediatelyWithoutWaitingForWorkspaceReadyOrAnchoringOffscreen() {
        val phoneDispatcher = StandardTestDispatcher()
        val api = AndroidNodeHostControllerTest.FakeHostApi()
        val engine = AndroidNodeHostControllerTest.FakeHostEngine()
        val store = MemoryIdentityStore(null)
        val host =
            AndroidNodeHostController(
                api,
                engine,
                store,
                { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                dispatcher = phoneDispatcher,
            )
        val phone = ThisPhone(host)
        val service = RemoteDeviceDirectoryFixture.FakeService()
        val directoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
        service.listDevicesHandler = { directoryGate.await() }
        val model =
            RemoteDeviceDirectoryModel(
                service = service,
                authorized = { true },
                phone = phone,
                onSessionFailure = { throw it },
            )
        model.setOpen(true)
        val listState = LazyListState()

        compose.setOkouContent {
            val ui by model.uiState.collectAsState()
            ComputersCatalogBody(
                model = model,
                state = ui,
                scope = ComputersDirectoryScope.All,
                query = "",
                hasPendingInput = false,
                currentUserId = "user-1",
                computerLimit = 5,
                isWorkspaceAdmin = false,
                activeChats = emptyList(),
                runningIndicator = {},
                position = listState,
                announcements = remember { PaneReadAnnouncements() },
                selectedId = null,
                returnFocus = remember { DirectoryReturnFocus() },
                fallbackFocus = remember { FocusRequester() },
                filterFocus = remember { FocusRequester() },
                rowStillPresent = { true },
                workspaceReady = false,
                onClearQuery = {},
                onScope = {},
                onSelectDevice = {},
                onOpenChat = {},
                onManageLimit = null,
            )
        }
        compose.waitForIdle()
        // While PhoneLink.Loading, PreparingKey holds index 0 so computers-skeleton is not
        // anchored above This phone.
        assertEquals(PhoneLink.Loading, phone.link.value)
        assertEquals(0, listState.firstVisibleItemIndex)

        compose.runOnIdle { phoneDispatcher.scheduler.runCurrent() }
        compose.waitForIdle()
        // Even with workspaceReady = false and directory still pending, This phone renders at
        // the top of the viewport without being pushed offscreen.
        assertEquals(PhoneLink.Unlinked, phone.link.value)
        assertEquals(0, listState.firstVisibleItemIndex)
        compose.onNodeWithText("This phone").assertIsDisplayed()
        compose.onNodeWithTag(computerRowKey(ThisPhoneId)).assertIsDisplayed()
        compose.onNodeWithText("Go online from this phone").assertIsDisplayed()

        phone.close()
    }

    @Test
    fun linkedPhoneRendersInTopSectionWithQuotaMineScopeAndSearch() {
        val api = AndroidNodeHostControllerTest.FakeHostApi()
        val engine = AndroidNodeHostControllerTest.FakeHostEngine()
        val store = MemoryIdentityStore(StoredAndroidHostIdentity("install-1", "phone-1"))
        val host =
            AndroidNodeHostController(
                api,
                engine,
                store,
                { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                dispatcher = Dispatchers.Unconfined,
            )
        val phone = ThisPhone(host)
        val service = RemoteDeviceDirectoryFixture.FakeService()
        val linkedPhone = phoneDevice("phone-1", "Pixel 9", granted = true)
        val otherPhone = phoneDevice("phone-2", "Xiaomi 15", granted = false)
        val mac = macDevice()
        service.listDevicesHandler = { listOf(mac, linkedPhone, otherPhone) }
        val model =
            RemoteDeviceDirectoryModel(
                service = service,
                authorized = { true },
                phone = phone,
                onSessionFailure = { throw it },
            )
        model.setOpen(true)

        val queryState = mutableStateOf("")
        val scopeState = mutableStateOf(ComputersDirectoryScope.All)

        compose.setOkouContent {
            val ui by model.uiState.collectAsState()
            ComputersCatalogBody(
                model = model,
                state = ui,
                scope = scopeState.value,
                query = queryState.value,
                hasPendingInput = false,
                currentUserId = "user-1",
                computerLimit = 5,
                isWorkspaceAdmin = false,
                activeChats = emptyList(),
                runningIndicator = {},
                position = remember { LazyListState() },
                announcements = remember { PaneReadAnnouncements() },
                selectedId = null,
                returnFocus = remember { DirectoryReturnFocus() },
                fallbackFocus = remember { FocusRequester() },
                filterFocus = remember { FocusRequester() },
                rowStillPresent = { true },
                workspaceReady = true,
                onClearQuery = { queryState.value = "" },
                onScope = { scopeState.value = it },
                onSelectDevice = {},
                onOpenChat = {},
                onManageLimit = null,
            )
        }
        compose.waitForIdle()

        // Top section displays linked phone name without duplicate suffix, plus active Agent
        // access summary; My computers includes quota note and keeps the other Android phone.
        compose.onNodeWithText("This phone").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("Pixel 9").fetchSemanticsNodes().size)
        compose.onNodeWithText("Agent access · Always allowed").assertIsDisplayed()
        compose.onNodeWithText("3 / 5 · includes this phone").assertIsDisplayed()
        compose.onNodeWithText("Mac Studio").assertIsDisplayed()
        compose.onNodeWithText("Xiaomi 15").assertIsDisplayed()
        assertTrue(
            compose.onAllNodesWithText("Pixel 9 · This phone").fetchSemanticsNodes().isEmpty(),
        )

        // My computers scope keeps This phone + annotated quota and hides Cloud Computers.
        compose.runOnIdle { scopeState.value = ComputersDirectoryScope.Mine }
        compose.waitForIdle()
        compose.onNodeWithText("This phone").assertIsDisplayed()
        compose.onNodeWithText("3 / 5 · includes this phone").assertIsDisplayed()
        assertTrue(
            compose.onAllNodesWithText("Okou Cloud Computers").fetchSemanticsNodes().isEmpty(),
        )

        // Search collapses top section and keeps this phone searchable with its local suffix.
        compose.runOnIdle {
            scopeState.value = ComputersDirectoryScope.All
            queryState.value = "Pixel"
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("This phone").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("Pixel 9 · This phone").assertIsDisplayed()

        // Shared with me hides This phone.
        compose.runOnIdle {
            queryState.value = ""
            scopeState.value = ComputersDirectoryScope.SharedWithMe
        }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithText("This phone").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithText("No shared computers").assertIsDisplayed()
        assertNull(
            compose
                .onAllNodesWithText("3 / 5 · includes this phone")
                .fetchSemanticsNodes()
                .firstOrNull(),
        )

        phone.close()
    }

    @Test
    fun onlyThisPhoneLinkedKeepsTopCardAndShowsEmptyConnectBelow() {
        val api = AndroidNodeHostControllerTest.FakeHostApi()
        val engine = AndroidNodeHostControllerTest.FakeHostEngine()
        val store = MemoryIdentityStore(StoredAndroidHostIdentity("install-1", "phone-1"))
        val host =
            AndroidNodeHostController(
                api,
                engine,
                store,
                { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                dispatcher = Dispatchers.Unconfined,
            )
        val phone = ThisPhone(host)
        val service = RemoteDeviceDirectoryFixture.FakeService()
        val linkedPhone = phoneDevice("phone-1", "Pixel 9", granted = true)
        service.listDevicesHandler = { listOf(linkedPhone) }
        val model =
            RemoteDeviceDirectoryModel(
                service = service,
                authorized = { true },
                phone = phone,
                onSessionFailure = { throw it },
            )
        model.setOpen(true)

        compose.setOkouContent {
            val ui by model.uiState.collectAsState()
            ComputersCatalogBody(
                model = model,
                state = ui,
                scope = ComputersDirectoryScope.Mine,
                query = "",
                hasPendingInput = false,
                currentUserId = "user-1",
                computerLimit = 5,
                isWorkspaceAdmin = false,
                activeChats = emptyList(),
                runningIndicator = {},
                position = remember { LazyListState() },
                announcements = remember { PaneReadAnnouncements() },
                selectedId = null,
                returnFocus = remember { DirectoryReturnFocus() },
                fallbackFocus = remember { FocusRequester() },
                filterFocus = remember { FocusRequester() },
                rowStillPresent = { true },
                workspaceReady = true,
                onClearQuery = {},
                onScope = {},
                onSelectDevice = {},
                onOpenChat = {},
                onManageLimit = null,
            )
        }
        compose.waitForIdle()

        compose.onNodeWithText("This phone").assertIsDisplayed()
        assertEquals(1, compose.onAllNodesWithText("Pixel 9").fetchSemanticsNodes().size)
        compose.onNodeWithText("Agent access · Always allowed").assertIsDisplayed()
        compose.onNodeWithText("Connect your first computer").assertIsDisplayed()
        compose.onNodeWithText("Connect a computer").assertIsDisplayed()

        phone.close()
    }
}
