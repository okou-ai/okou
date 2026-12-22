package ai.okou.android.artifacts

import ai.okou.android.api.ApiFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactActionsTest {
    private val id = "12345678-1234-4234-8234-123456789012"
    private val saved = "2026-11-20T12:00:00.000Z"
    private val generated = "2026-03-01T09:00:00.000Z"
    private val summary =
        """{"id":"$id","kind":"file","title":"Notes","createdAt":"$generated","updatedAt":"$generated","thumbnail":null}"""
    private val relation = """{"artifactId":"$id","createdAt":"$saved","artifact":$summary}"""
    private val revokedRelation = """{"artifactId":"$id","createdAt":"$saved","artifact":null}"""
    private val otherId = "23456789-1234-4234-8234-123456789012"
    private val otherRelation =
        """{"artifactId":"$otherId","createdAt":"$generated","artifact":{"id":"$otherId","kind":"file","title":"Report","createdAt":"$generated","updatedAt":"$generated","thumbnail":null}}"""
    private val siteId = "43215678-1234-4234-8234-123456789012"
    private val previewUrl = "https://pv-temporary.okou.app/"

    private fun hostedFavorite(kind: String, owner: Boolean) =
        artifactJsonResponse(
            """{"id":"$id","title":"Launch","kind":"$kind","createdAt":"$generated","updatedAt":"$generated","thumbnail":null,"isOwner":$owner,"site":{"id":"$siteId","slug":"launch","publicSlug":"fixture","url":"$previewUrl","deploymentVersion":2,"entrypoint":"index.html","spaFallback":false}}""",
        )

    @Test
    fun viewerOpensSavedPresentationWithTheAuthorizedPreviewAddress() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites/$id") {
                hostedFavorite("presentation", owner = false)
            }
            val deck = ArtifactItem(id, "Launch", ArtifactKind.Presentation, 0L)
            model.setActive(true, showCatalog = false)
            model.showArtifactVisit(
                listOf(deck).artifactVisit(id, ArtifactQuery(ArtifactFilter.Favorites)),
            )
            model.select(id, deck)
            val state = checkNotNull(model.observePreview(id).first { it?.hasReadResult == true })
            assertNull(state.problem)
            assertEquals(
                previewUrl,
                (state.content as ArtifactContent.HostedPresentation).url.toString(),
            )
            assertEquals(previewUrl, state.info?.browserUrl?.toString())
            assertNull(state.linkSource)
        }

    @Test
    fun restoredOwnerWebsiteUsesTheConfirmedCustomDomainForSharing() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites/$id") {
                hostedFavorite("hosted-site", owner = true)
            }
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onVisibility(id) {
                sitePolicy(id, "organization", "viewer", "https://fixture.okou.app/")
            }
            model.setActive(true, showCatalog = false)
            model.previewStore.select(id, fromFavorites = true)
            val state = checkNotNull(model.observePreview(id).first { it?.hasReadResult == true })
            assertTrue(state.content is ArtifactContent.WebsiteCover)
            assertEquals(previewUrl, state.info?.browserUrl?.toString())
            val link = api.artifacts.links.read(checkNotNull(state.linkSource))
            assertEquals("https://launch.example.com/", link.address.toString())
            assertEquals(ArtifactLinkVersion.CurrentSite, link.version)
            assertTrue(link.canManage)
        }

    @Test
    fun keywordSkipsEmptyScansAndKeepsGenerationTimeSeparateFromFavoriteOrder() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites") { request ->
                val url = checkNotNull(request.requestUrl)
                assertEquals("Notes", url.queryParameter("keyword"))
                when (url.queryParameter("cursor")) {
                    null -> artifactJsonResponse("""{"favorites":[],"nextCursor":"page-2"}""")
                    "page-2" ->
                        artifactJsonResponse("""{"favorites":[$relation],"nextCursor":null}""")
                    else -> MockResponse().setResponseCode(400)
                }
            }
            val query = ArtifactQuery(ArtifactFilter.Favorites, "Notes")
            model.setActive(true, query)
            val result = model.observeCatalog(query).first { it.reading == null }
            val item = checkNotNull(result.page).items.single()
            assertEquals(parseArtifactTimestamp(saved), item.listedAt)
            assertEquals(parseArtifactTimestamp(generated), item.createdAt)
            assertNull(item.isOwner)
            assertEquals(true, model.actions.favorite(item))
        }

    @Test
    fun previewPagingClearsRevokedFavoritesFromRetainedSearchResults() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites") { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.queryParameter("keyword") == "Notes" ->
                        artifactJsonResponse("""{"favorites":[$relation],"nextCursor":null}""")
                    url.queryParameter("cursor") == "page-2" ->
                        artifactJsonResponse(
                            """{"favorites":[$revokedRelation],"nextCursor":null}""",
                        )
                    else ->
                        artifactJsonResponse(
                            """{"favorites":[$otherRelation],"nextCursor":"page-2"}""",
                        )
                }
            }
            val filtered = ArtifactQuery(ArtifactFilter.Favorites, "Notes")
            model.setActive(true, filtered)
            val search = model.observeCatalog(filtered)
            assertEquals("Notes", search.first { it.page != null }.page?.items?.single()?.title)

            val all = ArtifactQuery(ArtifactFilter.Favorites)
            model.query(all, debounce = false)
            val page = checkNotNull(model.observeCatalog(all).first { it.page != null }.page)
            val visit = checkNotNull(page.items.artifactVisit(otherId, all, page.nextCursor))
            model.showArtifactVisit(visit)
            model.previewStore.loadPreviewEdge(visit)
            search.first { it.page?.items?.isEmpty() == true }
            visit.applyAppend()
            assertNull(visit.nextCursor)
            assertEquals(otherId, visit.entries.single().source)
        }

    @Test
    fun failedRefreshKeepsTheRedactionConfirmedByTheFirstPage() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites") {
                artifactJsonResponse(
                    """{"favorites":[$relation,$otherRelation],"nextCursor":null}""",
                )
            }
            val favorites = ArtifactQuery(ArtifactFilter.Favorites)
            model.setActive(true, favorites)
            val catalog = model.observeCatalog(favorites)
            assertEquals("Notes", catalog.first { it.page != null }.page?.items?.first()?.title)

            model.pause()
            api.onPath("/api/artifact-favorites") { request ->
                if (request.requestUrl?.queryParameter("cursor") == null) {
                    artifactJsonResponse(
                        """{"favorites":[$revokedRelation],"nextCursor":"page-2"}""",
                    )
                } else MockResponse().setResponseCode(400)
            }
            model.resume()
            val failed = catalog.first { it.failedRead == ArtifactCatalogFailure.Refresh }
            val rows = checkNotNull(failed.page).items
            assertEquals(ArtifactKind.Unavailable, rows.first().kind)
            assertTrue(rows.first().title.isEmpty())
            assertEquals(otherId, rows.last().id)
        }

    @Test
    fun resolvedLinkUsesServerIdentityAndRollsBackARejectedFavorite() =
        withArtifactCatalogModel { api, model, _ ->
            val link = "https://okou.ai/artifacts/checklist1.md"
            api.onPath("/api/artifact-favorites/resolve") { request ->
                assertEquals(link, request.requestUrl?.queryParameter("url"))
                artifactJsonResponse("""{"artifactId":"$id","favorited":false}""")
            }
            api.onPath("/api/artifact-favorites/$id") {
                artifactJsonResponse(
                    """{"id":"$id","title":"Shared notes","createdAt":"$generated","updatedAt":"$generated","thumbnail":null,"isOwner":false,"kind":"file","file":{"id":"$id","filename":"notes.md","contentType":"text/markdown","size":12,"url":"/artifacts/checklist1.md","previewImageUrl":null}}""",
                )
            }
            api.onPath("/api/artifact-favorites") { request ->
                assertEquals("POST", request.method)
                assertEquals("""{"artifactId":"$id"}""", request.body.readUtf8())
                MockResponse().setResponseCode(403)
            }
            val actions = model.actions
            val target = actions.resolve(ArtifactItem(link, "Link", ArtifactKind.File, null), link)
            assertEquals(id, target.id)
            assertEquals(false, target.isOwner)
            val failure = CompletableDeferred<Unit>()
            actions.setFavorite(target, true) { failure.complete(Unit) }
            assertEquals(true, actions.favorite(target))
            assertTrue(actions.busy(id))
            failure.await()
            assertEquals(false, actions.favorite(target))
            assertFalse(actions.busy(id))
        }

    @Test
    fun accessLostAfterListingRedactsTheFavoriteAndStillAllowsRemovingIt() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites") {
                artifactJsonResponse("""{"favorites":[$relation],"nextCursor":null}""")
            }
            api.onPath("/api/artifact-favorites/$id") { request ->
                if (request.method == "DELETE")
                    artifactJsonResponse("""{"artifactId":"$id","favorited":false}""")
                else MockResponse().setResponseCode(404)
            }
            val favorites = ArtifactQuery(ArtifactFilter.Favorites)
            model.setActive(true, favorites)
            val catalog = model.observeCatalog(favorites)
            val item = checkNotNull(catalog.first { it.page != null }.page).items.single()
            val failure = runCatching { model.actions.resolve(item, null) }.exceptionOrNull()
            assertEquals(404, (failure as ApiFailure.Http).status)
            val unavailable = checkNotNull(catalog.value.page).items.single()
            assertTrue(unavailable.title.isEmpty())
            assertEquals(ArtifactKind.Unavailable, unavailable.kind)
            model.actions.setFavorite(unavailable, false) { error("Could not remove favorite") }
            catalog.first { it.page?.items?.isEmpty() == true }
        }

    @Test
    fun deletingFromTheDirectoryRechecksChatFileAccessWithoutRestoringTheShareLink() =
        withArtifactCatalogModel { api, chat, owners ->
            val reference = "abc1234567.txt"
            val link = "/artifacts/$reference"
            val fileId = "34215678-1234-4234-8234-123456789012"
            val url = api.server.url("/bytes/notes.txt")
            fun grant(inCatalog: Boolean): MockResponse {
                val identity = if (inCatalog) ""","artifactId":"$id"""" else ""
                return artifactJsonResponse(
                    """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"notes.txt","contentType":"text/plain","target":{"kind":"file","id":"$fileId"}$identity}""",
                )
            }
            api.onPath("/api/artifact-references/$reference") { grant(inCatalog = true) }
            api.onPath("/bytes/notes.txt") { MockResponse().setBody("My notes") }
            api.onPath("/api/artifacts/catalog") {
                artifactJsonResponse("""{"artifacts":[$summary],"nextCursor":null}""")
            }
            api.onPath("/api/artifacts/catalog/$id") {
                artifactJsonResponse("""{"deleted":true}""")
            }
            chat.setActive(true, showCatalog = false)
            chat.select(link)
            val preview = chat.observePreview(link)
            val initial = preview.first { it?.content is ArtifactContent.Text }
            assertEquals(ArtifactLinkSource.File(id), initial?.linkSource)
            chat.select(null)
            assertTrue(preview.value?.content is ArtifactContent.Text)

            val directory =
                ArtifactCatalogModel(
                    api.artifacts,
                    sharedLinkEditors = chat.linkEditors,
                    sharedActions = chat.actions,
                ) {
                    throw AssertionError("Unexpected session failure", it)
                }
            owners.put("directory", directory)
            directory.setActive(true)
            val catalog = directory.observeCatalog(ArtifactQuery())
            val item = checkNotNull(catalog.first { it.page != null }.page).items.single()
            directory.actions.delete(item, item.id) { error("Delete failed") }
            catalog.first { it.page?.items?.isEmpty() == true }
            assertNull(preview.value)

            api.onPath("/api/artifact-references/$reference") { grant(inCatalog = false) }
            chat.select(link)
            val reopened = checkNotNull(preview.first { it?.content is ArtifactContent.Text })
            assertEquals("My notes", (reopened.content as ArtifactContent.Text).text)
            assertNull(reopened.linkSource)
        }

    @Test
    fun unavailableFavoriteClearsTheConfirmedSiteAddressAndItsChatPreview() =
        withArtifactCatalogModel { api, model, _ ->
            val link = "https://fixture.okou.app/reports"
            api.onPath("/api/host/sites/fixture/preview") {
                artifactJsonResponse(
                    """{"url":"$previewUrl","expiresAt":"2099-01-01T00:00:00.000Z","previewImageUrl":null}""",
                )
            }
            api.onPath("/api/host/sites/fixture/url") {
                artifactJsonResponse(
                    """{"siteId":"$siteId","artifactId":"$id","publicSlug":"fixture","url":"https://fixture.okou.app/","isActive":true}""",
                )
            }
            api.onVisibility(id) { sitePolicy(id, "private", null, "https://fixture.okou.app/") }
            api.onPath("/api/artifact-favorites") {
                artifactJsonResponse(
                    """{"favorites":[$revokedRelation],"nextCursor":null}""",
                )
            }
            model.setActive(true, showCatalog = false)
            model.select(link)
            val preview = model.observePreview(link)
            val site = preview.first { it?.content is ArtifactContent.WebsiteCover }
            val editor = model.linkEditor(checkNotNull(site?.linkSource))
            editor.refresh()
            editor.state.first { it.usable?.artifactId == id }
            model.select(null)
            assertTrue(preview.value?.content is ArtifactContent.WebsiteCover)

            val favorites = ArtifactQuery(ArtifactFilter.Favorites)
            model.setActive(true, favorites)
            model.observeCatalog(favorites).first { it.page != null }
            assertNull(editor.state.value.usable)
            assertNull(preview.value)
        }

    @Test
    fun confirmedDeleteRedactsRetainedFavoritesAndPreservesTheOtherPreview() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites") {
                artifactJsonResponse("""{"favorites":[$relation],"nextCursor":null}""")
            }
            api.onPath("/api/artifacts/catalog") {
                artifactJsonResponse("""{"artifacts":[$summary],"nextCursor":null}""")
            }
            api.onPath("/api/artifacts/catalog/$id") { request ->
                assertEquals("DELETE", request.method)
                artifactJsonResponse("""{"deleted":true}""")
            }
            val favorites = ArtifactQuery(ArtifactFilter.Favorites)
            model.setActive(true, favorites)
            val savedPage = model.observeCatalog(favorites)
            savedPage.first { it.page != null }
            val all = ArtifactQuery()
            model.query(all, debounce = false)
            val directory = model.observeCatalog(all)
            val item = checkNotNull(directory.first { it.page != null }.page).items.single()
            val other = ArtifactItem("other", "Other", ArtifactKind.File, 0L)
            val visit = checkNotNull(listOf(item, other).artifactVisit(other.id, all))
            model.showArtifactVisit(visit)
            model.actions.delete(item, item.id) { error("Unexpected delete rejection") }
            assertEquals(item, directory.value.page?.items?.single())
            directory.first { it.page?.items?.isEmpty() == true }
            val unavailable = checkNotNull(savedPage.value.page).items.single()
            assertEquals(ArtifactKind.Unavailable, unavailable.kind)
            assertTrue(unavailable.title.isEmpty())
            assertNull(unavailable.thumbnail)
            assertNull(listOf(unavailable).artifactVisit(id))
            assertEquals(other.id, visit.entries[visit.selectedIndex].source)
            assertEquals(ArtifactPreviewEdge.Idle, visit.edge)
        }
}
