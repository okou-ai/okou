package ai.okou.android.remotedevices

import ai.okou.android.*
import ai.okou.android.chat.*
import ai.okou.android.chat.RemoteDevicePolicyAction.ALLOW
import ai.okou.android.chat.RemoteDevicePolicyAction.ASK
import ai.okou.android.chat.RemoteDevicePolicyAction.DENY
import ai.okou.android.chat.RemoteDevicePolicyService.DESKTOP
import ai.okou.android.chat.RemoteDevicePolicyService.EXEC
import ai.okou.android.chat.RemoteDevicePolicyService.FORWARD
import ai.okou.android.chat.RemoteDevicePolicyService.FS
import ai.okou.android.chat.RemoteDeviceServicePolicy as ServicePolicy
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

internal class RemoteDeviceDirectoryPolicyTest {
    @Test
    fun directoryAndApprovalsAgreeOnPoliciesAndKeepTheirOwnHostRules() = runTest {
        val owned = "11111111-1111-4111-8111-111111111111"
        val shared = "22222222-2222-4222-8222-222222222222"
        val withoutPolicies = "33333333-3333-4333-8333-333333333333"
        val phone = "44444444-4444-4444-8444-444444444444"
        val host = "55555555-5555-4555-8555-555555555555"
        val execExpiry = "2027-01-01T12:00:00.000Z"
        val resourceExpiry = "2027-01-02T12:00:00.000Z"
        val response =
            """
            {"devices":[
              {"id":"$owned","displayName":"Mac","accessAllowed":true,"accessExpiresAt":null,
               "connections":[{"id":"$host","kind":"desktop","displayName":"Mac","lastSeenAt":null}],
               "batchAccess":true,"services":[
                 {"service":"exec","action":"allow","expiresAt":"$execExpiry"},
                 {"service":"fs","action":"ask","expiresAt":null},
                 {"service":"forward","action":"deny","expiresAt":null},
                 {"service":"desktop","action":"allow","expiresAt":null}],
               "resourcePolicy":{"action":"allow","expiresAt":"$resourceExpiry"}},
              {"id":"$shared","displayName":"Team","accessAllowed":true,"accessExpiresAt":null,
               "sharedWithMe":true,
               "connections":[{"id":"$shared","kind":"standalone",
                 "displayName":"Team host","lastSeenAt":null}],
               "services":[{"service":"fs","action":"allow","expiresAt":null}],
               "resourcePolicy":{"action":"deny","expiresAt":null}},
              {"id":"$withoutPolicies","displayName":"Build","accessAllowed":true,"accessExpiresAt":"$execExpiry",
               "connections":[]},
              {"id":"$phone","displayName":"Pixel","accessAllowed":false,"accessExpiresAt":null,
               "services":[],"connections":[{"id":"$phone","kind":"android",
                 "displayName":"Pixel","lastSeenAt":null}]}
            ]}
            """
                .trimIndent()
        withMockApiTransport { server, transport ->
            repeat(2) { server.enqueueJson(response) }
            val directory = CanonicalRemoteDeviceDirectoryService(transport, {}, workspaceResources)
            val actions = CanonicalRemoteDeviceActionService(transport) {}
            val devices = directory.listDevices().associateBy { it.id }
            val approvals = actions.remoteDeviceDirectory().devices.associateBy { it.id }

            assertTrue(devices.getValue(phone).isAndroidHost)
            assertTrue(devices.getValue(shared).sharedWithMe)
            assertEquals("Team host", devices.getValue(shared).connections.single().displayName)
            assertEquals(setOf(owned, shared, withoutPolicies, phone), approvals.keys)
            assertEquals(listOf(host), approvals.getValue(owned).ownedDesktopHostIds)
            assertTrue(approvals.getValue(shared).ownedDesktopHostIds.isEmpty())
            assertEquals(listOf(phone), approvals.getValue(phone).ownedDesktopHostIds)

            val expectedValue =
                listOf(
                    ServicePolicy(EXEC, ALLOW, execExpiry),
                    ServicePolicy(FS, ASK),
                    ServicePolicy(FORWARD, DENY),
                    ServicePolicy(DESKTOP, ALLOW),
                )
            assertEquals(expectedValue, devices.getValue(owned).services)
            val expected = RemoteDeviceResourcePolicy(ALLOW, resourceExpiry)
            assertEquals(expected, devices.getValue(owned).resourcePolicy)
            assertEquals(listOf(ServicePolicy(FS, ALLOW)), devices.getValue(shared).services)
            assertEquals(RemoteDeviceResourcePolicy(DENY), devices.getValue(shared).resourcePolicy)
            assertEquals(
                setOf(Instant.parse(execExpiry), Instant.parse(resourceExpiry)),
                devices.getValue(owned).timedExpiries().toSet(),
            )
            assertTrue(devices.getValue(withoutPolicies).timedExpiries().isEmpty())
            assertNull(devices.getValue(withoutPolicies).services)
            assertNull(devices.getValue(withoutPolicies).resourcePolicy)
            for ((id, entry) in approvals) {
                val device = devices.getValue(id)
                assertEquals(device.batchAccess, entry.batchAccess)
                assertEquals(device.unifiedAccess, entry.unifiedAccess)
                assertEquals(device.services, entry.services)
                assertEquals(device.resourcePolicy, entry.resourcePolicy)
            }
        }
    }

    private val workspaceResources =
        object : RemoteDeviceWorkspaceResources {
            override suspend fun orgMembers(): List<WorkspaceMemberSummary> = emptyList()

            override suspend fun cloudComputersUsage(): CloudComputersUsage = error("Unused")
        }
}
