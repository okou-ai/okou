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
        granted: Boolean = false,
    ) =
        RemoteDeviceItem(
            id = id,
            displayName = name,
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
            connections = listOf(RemoteDeviceConnectionInfo("host-$id", name, null)),
            software =
                RemoteDeviceSoftwareInfo(
                    product = RemoteDeviceSoftwareProduct.DESKTOP,
                    version = "1.2.0",
                    supportsRemoteUpdate = false,
                ),
        )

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
            runStep {
                model.setOpen(true)
                model.select(device.id)
            }
            var result: RemoteDeviceMutationResult? = null
            runStep {
                model.deleteDevice(checkNotNull(model.uiState.value.deleteTarget)) { result = it }
            }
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
