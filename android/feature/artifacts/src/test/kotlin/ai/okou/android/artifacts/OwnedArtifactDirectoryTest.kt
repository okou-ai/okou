package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Category
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Kind
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import kotlinx.serialization.json.Json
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
        ArtifactCheckpoint(
            "me",
            "org",
            3,
            listOf(row("a", "thread"), row("b", "thread"), row("c", "other")),
        )

    private val deltaPage = ArtifactSyncPage("me", "org", false, 3, false, emptyList(), emptyList())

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
            directory.mentions("NOTES", ArtifactMentionContext(setOf("thread"))).map {
                it.id
            },
        )
        assertEquals(
            emptyList<ArtifactMentionItem>(),
            directory.mentions("Photo", ArtifactMentionContext(setOf("thread"))),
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
        val chats = setOf("here", "team", "other")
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
    fun favoriteCheckpointSurvivesRestartAndDoesNotGrantAccessToMissingRows() {
        fun favorite(id: String, micros: String) =
            ArtifactSyncPageFavoritesUpsertsItem(id, "2026-10-01T12:00:00.$micros" + "Z")
        val saved =
            deltaPage
                .copy(
                    reset = true,
                    upserts = first.upserts,
                    favorites =
                        ArtifactSyncPageFavorites(
                            true,
                            5,
                            false,
                            listOf(
                                favorite("c", "000000"),
                                favorite("a", "000001"),
                                favorite("b", "000000"),
                                favorite("shared", "000020"),
                                favorite("deleted", "000099"),
                            ),
                            emptyList(),
                        ),
                )
                .applyTo(null, "me", "org")
        val encoded = Json.encodeToString(ArtifactCheckpoint.serializer(), saved)
        val restored = Json.decodeFromString(ArtifactCheckpoint.serializer(), encoded)
        val local = OwnedArtifactDirectory(restored)
        val query = ArtifactQuery(ArtifactFilter.Favorites, "PHOTO")
        val page = local.page(query, null, 2)
        assertEquals(listOf("a", "c"), page.items.map { it.id })
        assertEquals("b", local.page(query, page.nextCursor, 2).items.single().id)
        assertEquals("b", local.page(query.copy(keyword = "photo b"), null, 2).items.single().id)
        assertEquals(3, local.page(ArtifactQuery(), null, 9).items.size)
        val delta =
            deltaPage.copy(
                favorites = ArtifactSyncPageFavorites(false, 6, false, emptyList(), listOf("a")),
            )
        val changed = delta.applyTo(restored, "me", "org")
        assertEquals(6L, changed.favorites?.throughSeq)
        assertEquals(
            listOf("c", "b"),
            OwnedArtifactDirectory(changed).page(query, null, 9).items.map { it.id },
        )
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.applyTo(changed, "me", "org")
        }
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.applyTo(restored, "me", "other")
        }
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.applyTo(restored, "peer", "org")
        }
        val replaced =
            delta
                .copy(
                    favorites =
                        ArtifactSyncPageFavorites(
                            true,
                            1,
                            false,
                            listOf(favorite("b", "000002")),
                            emptyList(),
                        ),
                )
                .applyTo(changed, "me", "org")
        assertEquals("b", OwnedArtifactDirectory(replaced).page(query, null, 9).items.single().id)
        val deleted =
            delta
                .copy(
                    throughSeq = 4,
                    deletes = listOf("b"),
                    favorites =
                        ArtifactSyncPageFavorites(false, 1, false, emptyList(), emptyList()),
                )
                .applyTo(replaced, "me", "org")
        assertEquals(0, OwnedArtifactDirectory(deleted).page(query, null, 9).items.size)
        assertEquals("b", deleted.favorites?.upserts?.single()?.artifactId)
    }

    @Test
    fun aLateAddReceiptKeepsTheSyncedTimeAndSharedIdsNeverGrantAccess() {
        val time = "2026-10-01T12:00:00.000001Z"
        val saved =
            first.copy(
                favorites =
                    ArtifactSyncPageFavorites(
                        true,
                        1,
                        false,
                        listOf(ArtifactSyncPageFavoritesUpsertsItem("b", time)),
                        emptyList(),
                    ),
            )
        val confirmed = saved.setFavorite("b", true).setFavorite("shared", true)
        val query = ArtifactQuery(ArtifactFilter.Favorites)
        val item = OwnedArtifactDirectory(confirmed).page(query, null, 3).items.single()
        assertEquals("b", item.id)
        assertEquals(parseArtifactTimestamp(time), item.favoritedAt)
        val removed = confirmed.setFavorite("shared", false).setFavorite("b", false)
        assertEquals(
            emptyList<ArtifactItem>(),
            OwnedArtifactDirectory(removed).page(query, null, 3).items,
        )
    }

    @Test
    fun removingBothSidesOfAPageBoundaryKeepsTheRemainingItemReachable() {
        val query = ArtifactQuery()
        val head = OwnedArtifactDirectory(first).page(query, null, 1)
        assertEquals("c", head.items.single().id)
        for (changed in listOf(first.delete("b"), first.delete("c").delete("b"))) {
            val next = OwnedArtifactDirectory(changed).page(query, head.nextCursor, 1)
            assertEquals(listOf("a"), next.items.map { it.id })
        }
    }

    @Test
    fun removingALoadedItemDoesNotSkipTheNextRowInAnOpenListOrPreview() {
        val query = ArtifactQuery(ArtifactFilter.Favorites, "photo")
        val saved =
            first
                .copy(
                    favorites =
                        ArtifactSyncPageFavorites(
                            true,
                            1,
                            false,
                            emptyList(),
                            emptyList(),
                        ),
                )
                .setFavorite("a", true)
                .setFavorite("b", true)
        val head = OwnedArtifactDirectory(saved).page(query, null, 1)
        assertEquals("b", head.items.single().id)
        for (changed in listOf(saved.delete("b"), saved.setFavorite("b", false))) {
            val tail = OwnedArtifactDirectory(changed).page(query, head.nextCursor, 1)
            assertEquals(listOf("a"), tail.items.map { it.id })
        }
    }

    @Test
    fun pageAndReplayOwnedRows() {
        val query = ArtifactQuery(ArtifactFilter.Images, "photo", "thread")
        val local = OwnedArtifactDirectory(first)
        val head = local.page(query, null, 1)
        assertEquals("b", head.items.single().id)
        assertEquals("a", local.page(query, head.nextCursor, 1).items.single().id)
        val delta =
            deltaPage.copy(
                throughSeq = 5,
                upserts = listOf(row("a", "other")),
                deletes = listOf("b"),
                favorites = ArtifactSyncPageFavorites(true, 0, false, emptyList(), emptyList()),
            )
        // A pre-upgrade checkpoint still serves owned rows but cannot assert an empty collection.
        val favorites = ArtifactQuery(ArtifactFilter.Favorites, "")
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            local.page(favorites, null, 1)
        }
        val updated = delta.applyTo(first, "me", "org")
        assertEquals(0, OwnedArtifactDirectory(updated).page(favorites, null, 1).items.size)
        assertThrows(ApiFailure.IncompatibleResponse::class.java) {
            delta.copy(throughSeq = 6, favorites = null).applyTo(updated, "me", "org")
        }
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
