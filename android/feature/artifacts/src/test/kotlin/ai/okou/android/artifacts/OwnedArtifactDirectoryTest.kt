package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Kind
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OwnedArtifactDirectoryTest {
    private fun row(id: String, thread: String) =
        ArtifactSyncPageUpsertsItem(
            thread,
            ArtifactCatalogArtifactsItemVariant2(
                id = id,
                title = "Photo $id",
                kind = ArtifactCatalogArtifactsItemVariant2Kind.IMAGE,
                thumbnail = null,
                createdAt = "2026-10-01T00:00:00.000000Z",
                updatedAt = "2026-10-01T00:00:00.000000Z",
            ),
        )

    private val first =
        ArtifactSyncPage(
            "me",
            "org",
            true,
            3,
            false,
            listOf(row("a", "thread"), row("b", "thread"), row("c", "other")),
            emptyList(),
        )

    @Test
    fun pageAndReplayOwnedRows() {
        val query = ArtifactQuery(ArtifactFilter.Images, "photo", "thread")
        val local = OwnedArtifactDirectory(first)
        val head = local.page(query, null, 1)
        assertEquals("b", head.items.single().id)
        assertEquals("a", local.page(query, head.nextCursor, 1).items.single().id)
        val delta =
            first.copy(
                reset = false,
                throughSeq = 5,
                upserts = listOf(row("a", "other")),
                deletes = listOf("b"),
            )
        val updated = delta.applyTo(first, "me", "org")
        assertEquals(0, OwnedArtifactDirectory(updated).page(query, null, 1).items.size)
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.applyTo(first, "peer", "org")
        }
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.applyTo(updated, "me", "org")
        }
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.applyTo(first.copy(orgId = "other"), "me", "org")
        }
    }
}
