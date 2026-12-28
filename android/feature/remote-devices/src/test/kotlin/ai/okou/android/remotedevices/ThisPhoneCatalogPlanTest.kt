package ai.okou.android.remotedevices

import ai.okou.android.api.httpError
import ai.okou.android.chat.RemoteDevicePolicyAction
import ai.okou.android.chat.RemoteDevicePolicyService
import ai.okou.android.chat.RemoteDeviceServicePolicy
import androidx.lifecycle.viewModelScope
import kotlin.time.TestTimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal class ThisPhoneCatalogPlanTest {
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

    private fun TestScope.testPhone(
        identity: StoredAndroidHostIdentity?,
        dispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler),
    ): ThisPhone {
        val host =
            AndroidNodeHostController(
                AndroidNodeHostControllerTest.FakeHostApi(),
                AndroidNodeHostControllerTest.FakeHostEngine(),
                MemoryIdentityStore(identity),
                { AndroidHostDeviceInfo("Pixel 9", "1.0.0", "Android 15") },
                dispatcher = dispatcher,
            )
        return ThisPhone(host) { testScheduler.currentTime }
    }

    private fun phoneDevice(
        id: String,
        name: String,
        connected: Boolean = true,
        granted: Boolean = false,
    ) =
        RemoteDeviceItem(
            id = id,
            displayName = name,
            accessAllowed = granted,
            isAndroidHost = true,
            connections =
                if (connected) listOf(RemoteDeviceConnectionInfo(id, name, null)) else emptyList(),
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
    fun catalogPlannerSeparatesThisPhonePreservesOtherPhonesAndTracksQuota() {
        val thisPhone = phoneDevice("phone-1", "Pixel 9")
        val otherPhone = phoneDevice("phone-2", "Xiaomi 15")
        val mac = macDevice()
        val directory = RemoteDeviceDirectoryUiState(devices = listOf(mac, thisPhone, otherPhone))
        val all =
            ComputersCatalogSections(
                mine = listOf(mac, thisPhone, otherPhone),
                shared = emptyList(),
            )

        val loading =
            planComputersCatalog(
                directory = directory,
                sections = all,
                link = PhoneLink.Loading,
                showConnect = true,
                hasStartupRecovery = false,
            )
        assertTrue(loading.preparingPhone)
        assertFalse(loading.showPhone)

        val linked =
            planComputersCatalog(
                directory = directory,
                sections = all,
                link = PhoneLink.Linked(thisPhone.id),
                showConnect = true,
                hasStartupRecovery = false,
            )
        assertFalse(linked.preparingPhone)
        assertTrue(linked.showPhone)
        assertEquals(thisPhone, linked.matchedPhone)
        assertEquals(listOf("mac-1", "phone-2"), linked.remoteSections?.mine?.map { it.id })
        assertTrue(linked.quotaIncludesThisPhone)

        val unlinkedConnection = phoneDevice("phone-1", "Pixel 9", connected = false)
        val uncountedDir = RemoteDeviceDirectoryUiState(devices = listOf(mac, unlinkedConnection))
        val uncounted =
            planComputersCatalog(
                directory = uncountedDir,
                sections =
                    ComputersCatalogSections(
                        mine = listOf(mac, unlinkedConnection),
                        shared = emptyList(),
                    ),
                link = PhoneLink.Linked(thisPhone.id),
                showConnect = true,
                hasStartupRecovery = false,
            )
        assertFalse(uncounted.quotaIncludesThisPhone)

        val searching =
            planComputersCatalog(
                directory = directory,
                sections = ComputersCatalogSections(mine = listOf(thisPhone), shared = emptyList()),
                link = PhoneLink.Linked(thisPhone.id),
                showConnect = false,
                hasStartupRecovery = false,
            )
        assertFalse(searching.showPhone)
        assertFalse(searching.preparingPhone)
        assertFalse(searching.quotaIncludesThisPhone)
        assertEquals(listOf("phone-1"), searching.remoteSections?.mine?.map { it.id })

        val noPhone =
            planComputersCatalog(
                directory = directory,
                sections = all,
                link = null,
                showConnect = true,
                hasStartupRecovery = false,
            )
        assertFalse(noPhone.preparingPhone)
        assertFalse(noPhone.showPhone)
        assertEquals(3, noPhone.remoteSections?.mine?.size)

        assertEquals("Pixel 9", defaultPhoneDisplayName("This phone", "  Pixel 9  "))
        assertEquals("This phone", defaultPhoneDisplayName("This phone", "   "))
        assertEquals("This phone", defaultPhoneDisplayName("This phone", null))
    }

    @Test
    fun remoteDeleteCannotRetryAfterTheDeviceBecomesThisPhone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val phone = testPhone(identity = null)
        val device = phoneDevice("host-1", "Pixel 9")
        val service = RemoteDeviceDirectoryFixture.FakeService()
        service.listDevicesHandler = { listOf(device) }
        service.deleteHandler = { throw httpError(429, retryAfter = 9) }
        val model =
            RemoteDeviceDirectoryModel(
                service,
                { true },
                snapshotClock = testScheduler.timeSource,
                phone = phone,
                onSessionFailure = { throw it },
            )
        try {
            runStep { model.setOpen(true) }
            var result: RemoteDeviceMutationResult? = null
            runStep { model.deleteDevice(device.id) { result = it } }
            assertEquals(listOf(device.id), service.deleteCalls)
            runStep { phone.start(null) }
            assertEquals(device.id, phone.link.value.linkedId)
            advanceTimeBy(9_000)
            runCurrent()
            assertEquals(listOf(device.id), service.deleteCalls)
            assertEquals(RemoteDeviceMutationResult.Cancelled, result)
            assertTrue(model.uiState.value.pendingDeleteDeviceIds.isEmpty())
        } finally {
            model.viewModelScope.cancel()
            runStep { phone.close() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun directoryModelSkipsHostPresenceForThisPhoneWhileProbingOtherDevices() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val phone = testPhone(StoredAndroidHostIdentity("install-1", "phone-1"))
            val service = RemoteDeviceDirectoryFixture.FakeService()
            val mac = macDevice()
            val thisPhone = phoneDevice("phone-1", "Pixel 9")
            val otherPhone = phoneDevice("phone-2", "Xiaomi 15")
            val directoryGate = CompletableDeferred<List<RemoteDeviceItem>>()
            service.listDevicesHandler = { directoryGate.await() }
            val model =
                RemoteDeviceDirectoryModel(
                    service = service,
                    authorized = { true },
                    snapshotClock = TestTimeSource(),
                    realtimeInvalidations = MutableSharedFlow(extraBufferCapacity = 4),
                    phone = phone,
                    onSessionFailure = { throw it },
                )

            // Local identity resolves before the network directory completes, matching real
            // startup.
            model.setOpen(true)
            runCurrent()
            assertEquals(PhoneLink.Linked("phone-1"), phone.link.value)

            directoryGate.complete(listOf(mac, thisPhone, otherPhone))
            runCurrent()
            assertEquals(listOf("host-mac-1", "phone-2"), service.hostCalls)

            // Selecting this phone, checking connection, or returning to foreground keeps skipping
            // the local phone's own hostId while still probing other devices.
            service.listDevicesHandler = { listOf(mac, thisPhone, otherPhone) }
            model.select(ThisPhoneId)
            model.checkConnection("phone-1")
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            runCurrent()
            assertFalse("phone-1" in service.hostCalls)
            assertTrue("host-mac-1" in service.hostCalls)
            assertTrue("phone-2" in service.hostCalls)

            phone.close()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun latePhoneLinkCancelsInFlightLocalPhonePresenceProbe() = runTest {
        val mainDispatcher = StandardTestDispatcher(testScheduler)
        val phoneDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val phone =
                testPhone(StoredAndroidHostIdentity("install-1", "phone-1"), phoneDispatcher)
            val service = RemoteDeviceDirectoryFixture.FakeService()
            val mac = macDevice()
            val thisPhone = phoneDevice("phone-1", "Pixel 9")
            val phoneProbeGate = CompletableDeferred<Unit>()
            var phoneProbeCancelled = false
            service.listDevicesHandler = { listOf(mac, thisPhone) }
            service.hostStatusHandler = { hostId ->
                if (hostId == "phone-1") {
                    try {
                        phoneProbeGate.await()
                    } catch (cancelled: CancellationException) {
                        phoneProbeCancelled = true
                        throw cancelled
                    }
                }
                RemoteDeviceHostPresence(RemoteDeviceHostLiveState.Online, "2026-12-26T00:00:00Z")
            }
            val model =
                RemoteDeviceDirectoryModel(
                    service = service,
                    authorized = { true },
                    snapshotClock = TestTimeSource(),
                    realtimeInvalidations = MutableSharedFlow(extraBufferCapacity = 4),
                    phone = phone,
                    onSessionFailure = { throw it },
                )

            // Directory finishes while local phone identity is still loading; an in-flight probe
            // starts for phone-1 alongside host-mac-1.
            model.setOpen(true)
            runCurrent()
            assertEquals(PhoneLink.Loading, phone.link.value)
            assertTrue("phone-1" in model.uiState.value.presenceByHostId)
            assertTrue("host-mac-1" in model.uiState.value.presenceByHostId)

            // Once local identity resolves to Linked("phone-1"), the in-flight probe is cancelled
            // and its presence entry is removed while host-mac-1 stays intact.
            phoneDispatcher.scheduler.runCurrent()
            runCurrent()
            assertEquals(PhoneLink.Linked("phone-1"), phone.link.value)
            assertTrue(phoneProbeCancelled)
            assertFalse("phone-1" in model.uiState.value.presenceByHostId)
            assertTrue("host-mac-1" in model.uiState.value.presenceByHostId)

            phone.close()
        } finally {
            Dispatchers.resetMain()
        }
    }
}
