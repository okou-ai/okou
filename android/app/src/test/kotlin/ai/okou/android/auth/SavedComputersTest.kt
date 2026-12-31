package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItem
import ai.okou.android.api.generated.remotedevices.RemoteDeviceDirectoryDevicesItemConnectionsItemKind
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageLive
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageLiveOwnedItem
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageUpsertsItem
import ai.okou.android.remotedevices.SavedComputer
import ai.okou.android.remotedevices.devicesFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SavedComputersTest {
    private val identity = WorkspaceIdentity("https://api.example.com", "user", "session", "org")
    private val studio =
        RemoteDeviceSyncPageUpsertsItem(
            "studio",
            "Studio",
            RemoteDeviceDirectoryDevicesItemConnectionsItemKind.DESKTOP,
            "2",
            "macOS",
            emptyList(),
        )
    private val initial =
        RemoteDeviceSyncPage("user", "org", true, 1, false, listOf(studio), emptyList())

    @Test
    fun aRevokedConnectionCannotBeRestoredFromThePersonalSnapshot() {
        val live =
            RemoteDeviceSyncPageLive(
                listOf(RemoteDeviceSyncPageLiveOwnedItem(studio.id, true, null, emptyList())),
                emptyList(),
            )
        val restored = initial.copy(live = live).applyChanges(null, identity)
        assertEquals(null, restored.live)
        val rows = restored.upserts.map { SavedComputer(it.id, it.displayName, it.osVersion) }
        assertEquals("Studio", live.devicesFor(rows).single().displayName)
        val shared =
            RemoteDeviceDirectoryDevicesItem(
                "lab",
                "Lab",
                false,
                null,
                emptyList(),
                sharedWithMe = true,
            )
        assertEquals(
            listOf("Lab", "Studio"),
            live.copy(shared = listOf(shared)).devicesFor(rows).map { it.displayName },
        )
        val revoked = live.copy(owned = emptyList())
        assertEquals(0, revoked.devicesFor(rows).size)
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            initial.copy(reset = false, throughSeq = 0).applyChanges(restored, identity)
        }
    }

    @Test
    fun appliesRenamesDeletesAndFullReplacementWithoutCrossingWorkspaces() {
        val rename =
            initial.copy(
                reset = false,
                throughSeq = 2,
                upserts = listOf(studio.copy(displayName = "Office")),
            )
        val renamed = rename.applyChanges(initial, identity)
        assertEquals("Office", renamed.upserts.single().displayName)
        val deleted =
            rename
                .copy(throughSeq = 3, upserts = emptyList(), deletes = listOf(studio.id))
                .applyChanges(renamed, identity)
        assertEquals(emptyList<String>(), deleted.upserts.map { it.id })
        assertEquals(initial, initial.applyChanges(deleted, identity))
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            rename.applyChanges(initial, identity.copy(workspaceId = "another"))
        }
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            rename.copy(more = true).applyChanges(renamed, identity)
        }
    }
}
