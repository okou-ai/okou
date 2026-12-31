package ai.okou.android.remotedevices

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.PaneReadAnnouncements
import ai.okou.android.state.ComputersDirectoryScope
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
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
}
