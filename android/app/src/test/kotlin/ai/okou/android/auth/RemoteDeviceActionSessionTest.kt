package ai.okou.android.auth

import ai.okou.android.TestAuthentication
import ai.okou.android.TestChatComposerService
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.AcceptedInput
import ai.okou.android.api.generated.Organization
import ai.okou.android.api.generated.OrganizationRole
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.chat.ApprovedRemoteDevice
import ai.okou.android.chat.ChatChanges
import ai.okou.android.chat.ChatComposerService
import ai.okou.android.chat.FollowupState
import ai.okou.android.chat.RealtimePhase
import ai.okou.android.chat.RealtimeSnapshot
import ai.okou.android.chat.RemoteDeviceAccessTarget
import ai.okou.android.chat.RemoteDeviceActionModel.Status
import ai.okou.android.chat.RemoteDeviceActionService
import ai.okou.android.chat.RemoteDeviceDirectoryEntry
import ai.okou.android.chat.RemoteDeviceDirectorySnapshot
import ai.okou.android.chat.RemoteDeviceRequest
import ai.okou.android.preferences.MemberColorTheme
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

            assertEquals(Status.Allowed, actions.currentState(request).status)
            assertEquals(FollowupState.Sent, actions.currentState(request).followup)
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

            original.preferences.selectColorTheme(MemberColorTheme.BLUE_HORIZON)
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

    @Test
    fun realtimeOrganizationAndBillingChangesRefreshWorkspaceOrganizationAndCancelOnSwitch() {
        val auth = TestAuthentication()
        var orgAReads = 0
        var orgAComputerLimit = 2L
        var orgARole = OrganizationRole.MEMBER
        var secondRefreshGate: CompletableDeferred<Organization>? = null
        check(
            auth,
            configure = { resource ->
                if (resource.identity.workspaceId == "org-a") {
                    resource.verifyOrganization = {
                        orgAReads++
                        val gate = secondRefreshGate
                        if (gate != null) {
                            gate.await()
                        } else {
                            Organization(
                                id = "org-a",
                                name = "Workspace A",
                                role = orgARole,
                                computerLimit = orgAComputerLimit,
                            )
                        }
                    }
                }
            },
        ) { model, resources ->
            model.foregroundChanged(true)
            runCurrent()
            val orgAResource = resources.single()
            assertEquals(1, orgAReads)
            // Initial realtime start emits Connecting resync; it must not duplicate the startup
            // organization fetch.
            model.readyWorkspace().chats.updates.foreground(true)
            runCurrent()
            assertEquals(2L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)
            assertEquals(1, orgAReads)

            // Intermediate Connecting-phase channel attaches also skip redundant organization
            // reads until realtime finishes connecting.
            orgAResource.realtime.snapshot.value =
                RealtimeSnapshot(
                    RealtimePhase.Connecting,
                    revision = 1,
                    changes = ChatChanges(resync = true),
                )
            runCurrent()
            assertEquals(1, orgAReads)

            // computerAccessLimitChanged -> ChatChanges(organization = true) refreshes
            // computerLimit
            orgAComputerLimit = 10L
            orgAResource.realtime.snapshot.value =
                RealtimeSnapshot(
                    RealtimePhase.Connected,
                    revision = 2,
                    changes = ChatChanges(remoteDevices = true, organization = true),
                )
            runCurrent()
            assertEquals(2, orgAReads)
            assertEquals(10L, model.readyWorkspace().organization.computerLimit)

            // billing:changed -> ChatChanges(billing = true) refreshes role/plan metadata
            orgAComputerLimit = 25L
            orgARole = OrganizationRole.ADMIN
            orgAResource.realtime.snapshot.value =
                RealtimeSnapshot(
                    RealtimePhase.Connected,
                    revision = 3,
                    changes = ChatChanges(billing = true),
                )
            runCurrent()
            assertEquals(3, orgAReads)
            assertEquals(25L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.ADMIN, model.readyWorkspace().organization.role)

            // Continuity gap / completed reconnect -> Connected ChatChanges(resync = true)
            // refreshes organization once
            orgAComputerLimit = 40L
            orgARole = OrganizationRole.MEMBER
            orgAResource.realtime.snapshot.value =
                RealtimeSnapshot(
                    RealtimePhase.Connected,
                    revision = 4,
                    changes = ChatChanges(resync = true),
                )
            runCurrent()
            assertEquals(4, orgAReads)
            assertEquals(40L, model.readyWorkspace().organization.computerLimit)
            assertEquals(OrganizationRole.MEMBER, model.readyWorkspace().organization.role)

            // In-flight organization refresh is cancelled and ignored when switching workspaces
            val staleRefresh = CompletableDeferred<Organization>()
            secondRefreshGate = staleRefresh
            orgAResource.realtime.snapshot.value =
                RealtimeSnapshot(
                    RealtimePhase.Connected,
                    revision = 5,
                    changes = ChatChanges(organization = true),
                )
            runCurrent()
            assertEquals(5, orgAReads)

            model.chooseWorkspace("org-b", model.uiState.value.generation)
            runCurrent()
            staleRefresh.complete(
                Organization(
                    id = "org-a",
                    name = "Stale Workspace A",
                    role = OrganizationRole.ADMIN,
                    computerLimit = 99L,
                ),
            )
            runCurrent()
            assertEquals("org-b", model.readyWorkspace().identity.workspaceId)
            assertEquals("org-b", model.readyWorkspace().organization.id)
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
        private var acceptsFollowup = false

        override suspend fun remoteDeviceDirectory() =
            RemoteDeviceDirectorySnapshot(
                listOf(
                    RemoteDeviceDirectoryEntry(
                        deviceId,
                        "Desktop",
                        accessAllowed,
                        null,
                    ),
                ),
            )

        override suspend fun approveRemoteConnection(
            threadId: String,
            deviceId: String,
        ): ApprovedRemoteDevice {
            grants += deviceId
            beforeGrantResponse()
            accessAllowed = true
            return ApprovedRemoteDevice(deviceId, "Desktop", true, null)
        }

        override suspend fun approveRemoteDeviceService(
            deviceId: String,
            target: RemoteDeviceAccessTarget,
            threadId: String,
            duration: String,
            batch: ai.okou.android.chat.RemoteDeviceRequest?,
        ) {
            error("Unexpected service grant")
        }

        override suspend fun sendInput(request: SendRequestVariant1): AcceptedInput {
            val eventId = requireNotNull(request.clientEventId)
            sends += eventId
            if (!acceptsFollowup) {
                throw ApiFailure.Http(401, null, null, null)
            }
            return AcceptedInput(requireNotNull(request.threadId))
        }

        fun recoverAuthorization() {
            acceptsFollowup = true
        }
    }
}
