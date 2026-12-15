package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.RemoteDeviceAccessTarget
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.RemoteDevice
import ai.okou.android.api.generated.RemoteDeviceDirectory
import ai.okou.android.api.generated.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.InputObservation
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.chat.RemoteDeviceActionService
import ai.okou.android.chat.RemoteDeviceRequest
import ai.okou.android.chat.TextDisposition
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class RemoteDeviceActionSessionTest : SessionModelTestFixture() {
    private val request =
        RemoteDeviceRequest(
            "11111111-1111-4111-8111-111111111111",
            "22222222-2222-4222-8222-222222222222",
            "33333333-3333-4333-8333-333333333333",
            "Check the desktop",
            "Continue checking the desktop",
        )

    @Test
    fun foregroundWorkspaceReauthorizationResumesTheConfirmedGrant() {
        val auth = TestAuthentication()
        val backend = DeviceBackend(request.deviceId)
        check(auth, configure = { it.remoteDevices = backend }, composerService = backend) {
            model,
            resources ->
            val original = confirmGrantAndLoseSession(model)
            assertTrue(resources.single().closed)
            assertEquals(listOf(request.deviceId), backend.grants)

            auth.refreshAction = { throw ApiFailure.Http(503, null, null, null) }
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)

            auth.refreshAction = {}
            backend.recoverAuthorization()
            model.foregroundChanged(false)
            model.foregroundChanged(true)
            runCurrent()
            val ready = requireNotNull(model.uiState.value.ready)
            val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
            assertEquals(original.identity, ready.identity)
            assertNotSame(original.actionCards?.remoteDeviceActions, actions)

            actions.activate(request)
            runCurrent()

            assertEquals(Status.Allowed, actions.currentState(request).status)
            actions.continueAccess(request)
            runCurrent()

            assertEquals(Status.Continued, actions.currentState(request).status)
            assertEquals(listOf(request.deviceId), backend.grants)
            assertEquals(listOf(request.actionId, request.actionId), backend.sends)
        }
    }

    @Test
    fun reauthorizationRecoversCanonicalGrantStateFromServer() {
        val grantResponse = CompletableDeferred<Unit>()
        val backend =
            DeviceBackend(request.deviceId).apply {
                beforeGrantResponse = { grantResponse.await() }
            }
        check(
            configure = {
                it.remoteDevices = backend
                it.update = { throw ApiFailure.Http(401, null, null, null) }
            },
            composerService = backend,
        ) { model, resources ->
            runCurrent()
            val original = requireNotNull(model.uiState.value.ready)
            val actions = requireNotNull(original.actionCards?.remoteDeviceActions)
            actions.activate(request)
            runCurrent()
            actions.allow(request)
            runCurrent()
            assertEquals(Status.Approving, actions.currentState(request).status)

            original.preferences.selectColorTheme(UserPreferencesColorTheme.BLUE_HORIZON)
            runCurrent()
            assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
            assertTrue(resources.single().closed)
            grantResponse.complete(Unit)
            backend.accessAllowed = true
            model.retry(model.uiState.value.generation)
            runCurrent()

            val ready = requireNotNull(model.uiState.value.ready)
            val recovered = requireNotNull(ready.actionCards?.remoteDeviceActions)
            assertEquals(original.identity, ready.identity)
            recovered.activate(request)
            runCurrent()
            assertEquals(Status.Allowed, recovered.currentState(request).status)
            assertEquals(listOf(request.deviceId), backend.grants)
            assertTrue(backend.sends.isEmpty())
        }
    }

    @Test
    fun authorizationScopeChangeDiscardsTheOldGrantOutcome() {
        val auth = TestAuthentication()
        val backend = DeviceBackend(request.deviceId)
        check(auth, configure = { it.remoteDevices = backend }, composerService = backend) {
            model,
            _ ->
            val original = confirmGrantAndLoseSession(model)
            backend.recoverAuthorization()
            backend.accessAllowed = false
            auth.state.value =
                auth.state.value.copy(
                    membershipAccess = listOf(MembershipAccess("org-a", "org:member", emptyList())),
                )
            runCurrent()

            val ready = requireNotNull(model.uiState.value.ready)
            val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
            assertNotEquals(original.identity.authorizationScope, ready.identity.authorizationScope)
            actions.activate(request)
            runCurrent()

            assertEquals(Status.Ready, actions.currentState(request).status)
            assertEquals(listOf(request.actionId), backend.sends)
        }
    }

    private fun TestScope.confirmGrantAndLoseSession(model: SessionModel): ReadyWorkspace {
        runCurrent()
        val ready = requireNotNull(model.uiState.value.ready)
        val actions = requireNotNull(ready.actionCards?.remoteDeviceActions)
        actions.activate(request)
        runCurrent()
        actions.allow(request)
        runCurrent()
        assertEquals(SessionStage.Unavailable, model.uiState.value.stage)
        return ready
    }

    private class DeviceBackend(private val deviceId: String) :
        RemoteDeviceActionService, ChatComposerService by TestChatComposerService() {
        val grants = mutableListOf<String>()
        val sends = mutableListOf<String>()
        var beforeGrantResponse: suspend () -> Unit = {}
        var accessAllowed = false
        private var rejectsStatus = false
        private var acceptsFollowup = false
        private var recordedEvent: String? = null

        override suspend fun remoteDeviceDirectory() =
            RemoteDeviceDirectory(
                listOf(
                    RemoteDeviceDirectoryDevicesItem(
                        deviceId,
                        "Desktop",
                        accessAllowed,
                        null,
                        emptyList(),
                    ),
                ),
            )

        override suspend fun approveRemoteConnection(
            threadId: String,
            deviceId: String,
        ): RemoteDevice {
            grants += deviceId
            beforeGrantResponse()
            accessAllowed = true
            return RemoteDevice(deviceId, "Desktop", true, null)
        }

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            threadId: String,
        ) {
            error("Unexpected service grant")
        }

        override suspend fun observeInput(threadId: String, eventId: String): InputObservation {
            if (rejectsStatus) throw ApiFailure.Http(401, null, null, null)
            return InputObservation(
                threadId,
                eventId,
                TextDisposition.Queued.takeIf { eventId == recordedEvent },
            )
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            val eventId = requireNotNull(request.clientEventId)
            sends += eventId
            if (!acceptsFollowup) {
                rejectsStatus = true
                throw ApiFailure.Network(IOException("Follow-up transport interrupted"))
            }
            recordedEvent = eventId
            return AcceptedInput(requireNotNull(request.threadId))
        }

        fun recoverAuthorization() {
            rejectsStatus = false
            acceptsFollowup = true
        }
    }
}
