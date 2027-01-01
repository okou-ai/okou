package ai.okou.android.remotedevices

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItemKind.ANDROID
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageUpsertsItem
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.height
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-mdpi")
internal class ThisPhoneCatalogUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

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

        showCatalog(model, listState)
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
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi")
    fun savedRowsUseTheSameKeysAndOnlyTheLinkedPhoneMovesToThisPhone() {
        val dispatcher = StandardTestDispatcher()
        val phone =
            ThisPhone(
                AndroidNodeHostController(
                    AndroidNodeHostControllerTest.FakeHostApi(),
                    AndroidNodeHostControllerTest.FakeHostEngine(),
                    MemoryIdentityStore(StoredAndroidHostIdentity("install-1", "phone-1")),
                    { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                    dispatcher = dispatcher,
                ),
            )
        val cache =
            WorkspaceSnapshot(
                AuthorizedSnapshotFile(temporary.root, "computers.json", "computers", "member") {},
                Dispatchers.Unconfined,
                Mutex(),
            )
        val saved =
            listOf("phone-1", "phone-2").map { id ->
                RemoteDeviceSyncPageUpsertsItem(
                    id = id,
                    displayName = "Pixel 9",
                    hostKind = ANDROID,
                    appVersion = "1.0.0",
                    osVersion = "Android 15",
                    supportedCapabilities = emptyList(),
                )
            }
        runBlocking {
            cache.write(
                RemoteDeviceSyncPage.serializer(),
                RemoteDeviceSyncPage("user-1", "org", true, 1, false, saved, emptyList()),
            )
        }
        val gate = CompletableDeferred<List<RemoteDeviceItem>>()
        val service = RemoteDeviceDirectoryFixture.FakeService()
        service.listDevicesHandler = { gate.await() }
        val model =
            RemoteDeviceDirectoryModel(
                service = service,
                authorized = { true },
                phone = phone,
                savedComputers = SavedComputers("user-1", "org", cache),
                onSessionFailure = { throw it },
            )
        model.setOpen(true)
        dispatcher.scheduler.runCurrent()
        showCatalog(model, LazyListState(), fontScale = 1.5f)
        compose.onNodeWithTag(computerRowKey(ThisPhoneId)).assertIsDisplayed()
        compose.onNodeWithTag(computerRowKey("phone-1")).assertDoesNotExist()
        val remote = compose.onNodeWithTag(computerRowKey("phone-2"))
        remote.assertIsDisplayed().assertHasNoClickAction()
        val savedHeight = remote.getUnclippedBoundsInRoot().height
        compose.onAllNodesWithText("Pixel 9").assertCountEquals(2)
        compose.onNodeWithText("Status unavailable").assertDoesNotExist()
        assertEquals(emptyList<String>(), service.hostCalls)

        compose.runOnIdle {
            gate.complete(
                listOf(
                    RemoteDeviceItem("phone-1", "Pixel 9", isAndroidHost = true),
                    RemoteDeviceItem("phone-2", "Lab phone", isAndroidHost = true),
                ),
            )
        }
        remote.assertHasClickAction().assertHeightIsEqualTo(savedHeight)
        compose.onNodeWithText("Lab phone").assertIsDisplayed()
        compose.onNodeWithTag(computerRowKey("phone-1")).assertDoesNotExist()
        phone.close()
    }

    private fun showCatalog(
        model: RemoteDeviceDirectoryModel,
        listState: LazyListState,
        fontScale: Float = 1f,
    ) {
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale),
            ) {
                val ui by model.uiState.collectAsState()
                ComputersCatalogBody(
                    model = model,
                    state = ui,
                    scope = ComputersDirectoryScope.All,
                    query = "",
                    hasPendingInput = false,
                    currentUserId = "user-1",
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
        }
        compose.waitForIdle()
    }
}
