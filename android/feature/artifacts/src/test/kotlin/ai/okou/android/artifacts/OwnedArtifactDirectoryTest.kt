package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Category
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
    fun mentionsUseVisibleThreadsAndPrioritizePrefixesBeforeLimiting() {
        val rows =
            listOf("z", "y", "x", "w", "v").map { id ->
                val row = row(id, "thread")
                val artifact = row.artifact as ArtifactCatalogArtifactsItemVariant2
                row.copy(
                    artifact = artifact.copy(title = if (id == "v") "Notes" else "My notes $id"),
                )
            }
        val directory = OwnedArtifactDirectory(first.copy(upserts = rows + row("other", "hidden")))
        assertEquals(
            listOf("v", "z", "y"),
            directory.mentions("NOTES", ArtifactMentionContext(mapOf("thread" to null))).map {
                it.id
            },
        )
        assertEquals(
            emptyList<ArtifactMentionItem>(),
            directory.mentions("Photo", ArtifactMentionContext(mapOf("thread" to null))),
        )
    }

    @Test
    fun rankedMentionsPreferPrefixThenChatThenProjectAndRecentEdits() {
        fun file(
            id: String,
            thread: String,
            category: ArtifactCatalogArtifactsItemVariant2Category,
            updatedDay: Int,
        ): ArtifactSyncPageUpsertsItem {
            val row = row(id, thread)
            val artifact = row.artifact as ArtifactCatalogArtifactsItemVariant2
            return row.copy(
                artifact =
                    artifact.copy(
                        kind = ArtifactCatalogArtifactsItemVariant2Kind.FILE,
                        category = category,
                        title = id,
                        updatedAt = "2026-10-0${updatedDay}T00:00:00.000000Z",
                    ),
            )
        }
        val rows =
            listOf(
                file(
                    "Report brief.md",
                    "here",
                    ArtifactCatalogArtifactsItemVariant2Category.DOCUMENT,
                    3,
                ),
                file(
                    "Report slides",
                    "here",
                    ArtifactCatalogArtifactsItemVariant2Category.PRESENTATION,
                    1,
                ),
                file(
                    "Report.xlsx",
                    "team",
                    ArtifactCatalogArtifactsItemVariant2Category.SPREADSHEET,
                    4,
                ),
                file(
                    "Brief site",
                    "other",
                    ArtifactCatalogArtifactsItemVariant2Category.WEBSITE,
                    5,
                ),
                file("Report.png", "here", ArtifactCatalogArtifactsItemVariant2Category.IMAGE, 6),
                file(
                    "Brief private",
                    "hidden",
                    ArtifactCatalogArtifactsItemVariant2Category.DOCUMENT,
                    7,
                ),
            )
        val directory = OwnedArtifactDirectory(first.copy(upserts = rows))
        val chats = mapOf("here" to "Current", "team" to "Team", "other" to null)
        val ranking =
            ArtifactMentionContext(
                chats,
                ranked = true,
                threadId = "here",
                projectThreads = setOf("here", "team"),
            )
        assertEquals(
            listOf("Report brief.md", "Report slides", "Report.xlsx"),
            directory.mentions("", ranking).map { it.title },
        )
        assertEquals(
            listOf("Brief site", "Report brief.md"),
            directory.mentions("BRIEF", ranking).map { it.title },
        )
        assertEquals(
            listOf("Report.xlsx", "Report brief.md", "Report slides"),
            directory.mentions("", ranking.copy(threadId = null)).map { it.title },
        )
        assertEquals(
            "Report.png",
            directory.mentions("png", ArtifactMentionContext(chats)).single().title,
        )
    }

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
