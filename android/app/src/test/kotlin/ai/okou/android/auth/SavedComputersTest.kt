package ai.okou.android.auth

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPage
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageUpsertsItem
import ai.okou.android.api.generated.remotedevices.RemoteDeviceSyncPageUpsertsItemHostKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SavedComputersTest {
    private val identity = WorkspaceIdentity("https://api.example.com", "user", "session", "org")
    private val studio =
        RemoteDeviceSyncPageUpsertsItem(
            "studio",
            "Studio",
            RemoteDeviceSyncPageUpsertsItemHostKind.DESKTOP,
            "2",
            "macOS",
            emptyList(),
        )
    private val initial =
        RemoteDeviceSyncPage("user", "org", true, 1, false, listOf(studio), emptyList())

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
