package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.artifacts.ArtifactCatalogModel as CatalogModel
import ai.okou.android.artifacts.ArtifactContent as Content
import ai.okou.android.artifacts.ArtifactLinkSource as LinkSource
import java.util.concurrent.*
import kotlinx.coroutines.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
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
    private val siteRoot = "https://fixture.okou.app/"

    private val favorites = ArtifactQuery(ArtifactFilter.Favorites)

    private fun favoritesPage(vararg entries: String, next: String? = null): MockResponse {
        val cursor = next?.let { "\"$it\"" } ?: "null"
        return """{"favorites":[${entries.joinToString(",")}],"nextCursor":$cursor}"""
            .toJsonResponse()
    }

    private fun ArtifactsTestApi.serveFavorites(vararg entries: String): Unit =
        onPath("/api/artifact-favorites") { favoritesPage(*entries) }

    private fun ArtifactsTestApi.sitePreview(slug: String = "fixture"): Unit =
        onPath("/api/host/sites/$slug/preview") {
            sitePreviewResponse(previewUrl, expiresAt = "2099-01-01T00:00:00.000Z")
        }

    private fun ArtifactsTestApi.siteAddress(address: String = siteRoot): Unit =
        onPath("/api/host/sites/fixture/url") {
            """{"siteId":"$siteId","artifactId":"$id","publicSlug":"fixture","url":"$address","isActive":true}"""
                .toJsonResponse()
        }

    private suspend fun <T> ArtifactsTestApi.delayResolution(
        artifactId: String,
        resolve: suspend () -> T,
        whilePending: suspend () -> Unit,
    ): T = coroutineScope {
        val requested = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        onPath("/api/artifact-favorites/resolve") {
            requested.complete(Unit)
            check(release.await(5, TimeUnit.SECONDS))
            """{"artifactId":"$artifactId","favorited":true}""".toJsonResponse()
        }
        val result = async { resolve() }
        releaseLatches(release) {
            requested.await()
            whilePending()
        }
        result.await()
    }

    private suspend fun CatalogModel.openSite(link: String): ArtifactPreviewState {
        select(link)
        return checkNotNull(observePreview(link).first { it?.content is Content.HostedWeb })
    }

    private fun hostedFavorite(kind: String, owner: Boolean) =
        """{"id":"$id","title":"Launch","kind":"$kind","createdAt":"$generated","updatedAt":"$generated","thumbnail":null,"isOwner":$owner,"site":{"id":"$siteId","slug":"launch","publicSlug":"fixture","url":"$previewUrl","deploymentVersion":2,"entrypoint":"index.html","spaFallback":false}}"""
            .toJsonResponse()

    @Test
    fun viewerOpensSavedPresentationWithTheAuthorizedPreviewAddress() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites/$id") {
                hostedFavorite("presentation", owner = false)
            }
            val deck = ArtifactItem(id, "Launch", ArtifactKind.Presentation, 0L)
            model.setActive(true, showCatalog = false)
            val visit = listOf(deck).artifactVisit(id, ArtifactQuery(ArtifactFilter.Favorites))
            model.showArtifactVisit(visit)
            model.select(id, deck)
            val state = checkNotNull(model.observePreview(id).first { it?.hasReadResult == true })
            assertNull(state.problem)
            assertEquals(previewUrl, (state.content as Content.HostedWeb).url.toString())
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
            assertEquals(previewUrl, (state.content as Content.HostedWeb).url.toString())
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
                    null -> favoritesPage(next = "page-2")
                    "page-2" -> favoritesPage(relation)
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
    fun queuedRefreshStopsAtTheFailedCursorWhenFavoritesNoLongerMatch() {
        val query = ArtifactQuery(ArtifactFilter.Favorites, "Notes")
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes) { api, model, _ ->
            val catalog = model.observeCatalog(query)
            val requests = Channel<String>(Channel.UNLIMITED)
            val release = CountDownLatch(1)
            api.onPath("/api/artifact-favorites") { request ->
                val cursor = request.requestUrl?.queryParameter("cursor")
                check(requests.trySend(cursor ?: "first").isSuccess)
                if (cursor == null) {
                    val matches = if (release.count > 0) relation else ""
                    favoritesPage(matches, next = "second")
                } else {
                    check(release.await(8, TimeUnit.SECONDS))
                    MockResponse().setResponseCode(503)
                }
            }
            releaseLatches(release) {
                model.setActive(true, query)
                assertEquals("first", requests.receive())
                assertEquals(id, catalog.first { it.reading == null }.page?.items?.single()?.id)
                model.loadNext()
                assertEquals("second", requests.receive())
                changes.emit(ArtifactCatalogChange(resync = true))
                release.countDown()
                repeat(2) { assertEquals("second", requests.receive()) }
                assertEquals("first", requests.receive())

                val refreshed = catalog.first { it.reading == null }
                assertTrue(requests.tryReceive().isFailure)
                assertTrue(checkNotNull(refreshed.page).items.isEmpty())
                assertEquals("second", refreshed.page?.nextCursor)
                assertEquals(ArtifactCatalogFailure.More, refreshed.failedRead)
                assertNull(refreshed.refreshFailure)
            }
        }
    }

    @Test
    fun previewPagingClearsRevokedFavoritesFromRetainedSearchResults() =
        withArtifactCatalogModel { api, model, _ ->
            api.onPath("/api/artifact-favorites") { request ->
                val url = checkNotNull(request.requestUrl)
                when {
                    url.queryParameter("keyword") == "Notes" -> favoritesPage(relation)
                    url.queryParameter("cursor") == "page-2" -> favoritesPage(revokedRelation)
                    else -> favoritesPage(otherRelation, next = "page-2")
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
            api.serveFavorites(relation, otherRelation)
            model.setActive(true, favorites)
            val catalog = model.observeCatalog(favorites)
            assertEquals("Notes", catalog.first { it.page != null }.page?.items?.first()?.title)

            model.pause()
            api.onPath("/api/artifact-favorites") { request ->
                if (request.requestUrl?.queryParameter("cursor") == null) {
                    favoritesPage(revokedRelation, next = "page-2")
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
    fun chatDenialWithdrawsDirectoryFavoritesAndRejectsLateResolution() =
        withArtifactCatalogModel { api, chat, owners ->
            api.serveFavorites(relation)
            api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(403) }
            val directory = chat.directory().also { owners.put("directory", it) }
            directory.setActive(true, favorites)
            val savedPage = directory.observeCatalog(favorites)
            val items = checkNotNull(savedPage.first { it.page != null }.page).items
            val visit = checkNotNull(items.artifactVisit(id, favorites))
            directory.showArtifactVisit(visit)
            val item = items.single().copy(favoritedAt = null)
            assertEquals(true, chat.actions.favorite(item))

            val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            val chatPage = chat.observeCatalog(query)
            val result =
                api.delayResolution(
                    id,
                    { runCatching { directory.actions.resolve(item, siteRoot) } },
                ) {
                    chat.setActive(true, query)
                    chatPage.first { it.failedRead == ArtifactCatalogFailure.Denied }
                    assertEquals(ArtifactCatalogFailure.Denied, savedPage.value.failedRead)
                    assertNull(savedPage.value.page)
                    assertEquals(ArtifactPreviewEdge.Denied, visit.edge)
                    assertNull(chat.actions.favorite(item))
                }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertNull(directory.actions.favorite(item))

            directory.pause()
            directory.resume()
            savedPage.first { it.page != null }
            assertEquals(true, directory.actions.favorite(item))
            assertEquals(ArtifactCatalogFailure.Denied, chatPage.value.failedRead)
            assertNull(chatPage.value.page)
        }

    @Test
    fun resolvedLinkUsesServerIdentityAndRollsBackARejectedFavorite() =
        withArtifactCatalogModel { api, model, _ ->
            val link = "https://okou.ai/artifacts/checklist1.md"
            api.onPath("/api/artifact-favorites/resolve") { request ->
                assertEquals(link, request.requestUrl?.queryParameter("url"))
                """{"artifactId":"$id","favorited":false}""".toJsonResponse()
            }
            api.onPath("/api/artifact-favorites/$id") {
                """{"id":"$id","title":"Shared notes","createdAt":"$generated","updatedAt":"$generated","thumbnail":null,"isOwner":false,"kind":"file","file":{"id":"$id","filename":"notes.md","contentType":"text/markdown","size":12,"url":"/artifacts/checklist1.md","previewImageUrl":null}}"""
                    .toJsonResponse()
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
            api.serveFavorites(relation)
            api.onPath("/api/artifact-favorites/$id") { request ->
                if (request.method == "DELETE")
                    """{"artifactId":"$id","favorited":false}""".toJsonResponse()
                else MockResponse().setResponseCode(404)
            }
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
                return """{"url":"$url","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$url","filename":"notes.txt","contentType":"text/plain","target":{"kind":"file","id":"$fileId"}$identity}"""
                    .toJsonResponse()
            }
            api.onPath("/api/artifact-references/$reference") { grant(inCatalog = true) }
            api.onPath("/bytes/notes.txt") { MockResponse().setBody("My notes") }
            api.onPath("/api/artifacts/catalog") {
                """{"artifacts":[$summary],"nextCursor":null}""".toJsonResponse()
            }
            api.onPath("/api/artifacts/catalog/$id") {
                """{"deleted":true}""".toJsonResponse()
            }
            chat.setActive(true, showCatalog = false)
            chat.select(link)
            val preview = chat.observePreview(link)
            val initial = preview.first { it?.content is Content.Text }
            assertEquals(LinkSource.File(id), initial?.linkSource)
            chat.select(null)
            assertTrue(preview.value?.content is Content.Text)

            val directory = chat.directory().also { owners.put("directory", it) }
            directory.setActive(true)
            val catalog = directory.observeCatalog(ArtifactQuery())
            val item = checkNotNull(catalog.first { it.page != null }.page).items.single()
            directory.actions.delete(item) { error("Delete failed") }
            catalog.first { it.page?.items?.isEmpty() == true }
            assertNull(preview.value)

            api.onPath("/api/artifact-references/$reference") { grant(inCatalog = false) }
            chat.select(link)
            val reopened = checkNotNull(preview.first { it?.content is Content.Text })
            assertEquals("My notes", (reopened.content as Content.Text).text)
            assertNull(reopened.linkSource)
        }

    @Test
    fun revokedFavoriteClearsRetainedChatPreviewsWithoutShareAccess() =
        withArtifactCatalogModel { api, chat, owners ->
            val report = "${siteRoot}reports"
            val other = "https://other.okou.app/reports"
            api.sitePreview()
            api.sitePreview("other")
            api.onPath("/api/host/sites/fixture/url") { MockResponse().setResponseCode(404) }
            api.onPath("/api/artifact-favorites/resolve") { request ->
                assertEquals(siteRoot, request.requestUrl?.queryParameter("url"))
                """{"artifactId":"$id","favorited":true}""".toJsonResponse()
            }
            api.onPath("/api/artifact-favorites/$id") { request ->
                if (request.method == "DELETE")
                    """{"artifactId":"$id","favorited":false}""".toJsonResponse()
                else hostedFavorite("hosted-site", owner = false)
            }
            api.serveFavorites(revokedRelation)
            chat.setActive(true, showCatalog = false)
            chat.openSite(siteRoot)
            val site = chat.openSite(report)
            val editor = chat.linkEditor(checkNotNull(site.linkSource))
            editor.refresh()
            editor.state.first { it.phase == ArtifactLinkPhase.Unavailable }
            val target = chat.actions.resolve(checkNotNull(site.info).item, siteRoot)
            assertEquals(false, target.isOwner)
            assertNull(editor.state.value.usable)
            chat.openSite(other)
            val root = chat.observePreview(siteRoot)
            val preview = chat.observePreview(report)
            assertNotNull(root.value?.info)
            assertNull(root.value?.content)
            assertNotNull(preview.value?.info)
            assertNull(preview.value?.content)

            val directory = chat.directory().also { owners.put("directory", it) }
            directory.setActive(true, favorites)
            val catalog = directory.observeCatalog(favorites)
            val unavailable = checkNotNull(catalog.first { it.page != null }.page).items.single()
            assertEquals(ArtifactKind.Unavailable, unavailable.kind)
            assertAllNull(preview.value, root.value)
            assertTrue(chat.observePreview(other).value?.content is Content.HostedWeb)
            directory.actions.setFavorite(unavailable, false) { error("Could not remove favorite") }
            catalog.first { it.page?.items?.isEmpty() == true }
        }

    @Test
    fun deniedDetailImmediatelyClearsTheChatLinkThatJustResolved() =
        withArtifactCatalogModel { api, model, _ ->
            val link = "${siteRoot}report"
            api.sitePreview()
            api.onPath("/api/artifact-favorites/resolve") {
                """{"artifactId":"$id","favorited":false}""".toJsonResponse()
            }
            api.onPath("/api/artifact-favorites/$id") { MockResponse().setResponseCode(403) }
            model.setActive(true, showCatalog = false)
            val site = model.openSite(link)
            val failure = runCatching {
                model.actions.resolve(checkNotNull(site.info).item, siteRoot)
            }
                .exceptionOrNull()
            assertEquals(403, (failure as ApiFailure.Http).status)
            assertNull(model.observePreview(link).value)
            assertEquals(link, model.previewStore.removedSelection)
        }

    @Test
    fun lateResolutionCannotBindAReopenedUrlAfterCacheEviction() =
        withArtifactCatalogModel { api, model, _ ->
            api.sitePreview()
            api.onPath("/api/artifact-favorites/$id") {
                hostedFavorite("hosted-site", owner = false)
            }
            api.serveFavorites(revokedRelation)
            model.setActive(true, showCatalog = false)
            val original = checkNotNull(model.openSite(siteRoot).info).item
            val target =
                api.delayResolution(id, { model.actions.resolve(original, siteRoot) }) {
                    // Fill the 64 cached preview slots, then reopen the original URL.
                    repeat(64) { model.openSite("${siteRoot}page-$it") }
                    assertNull(model.observePreview(siteRoot).value)
                    model.openSite(siteRoot)
                }
            assertEquals(id, target.id)
            model.setActive(true, favorites)
            model.observeCatalog(favorites).first { it.page != null }
            assertTrue(model.observePreview(siteRoot).value?.content is Content.HostedWeb)
        }

    @Test
    fun newSiteIdentitySurvivesFailedPolicyReadAndOlderFavoriteResponse() =
        withArtifactCatalogModel { api, model, _ ->
            api.sitePreview()
            api.siteAddress()
            api.onVisibility(id) { MockResponse().setResponseCode(403) }
            api.onPath("/api/artifact-favorites/$otherId") { MockResponse().setResponseCode(404) }
            api.serveFavorites(revokedRelation)
            model.setActive(true, showCatalog = false)
            val site = model.openSite(siteRoot)
            val item = checkNotNull(site.info).item
            val older = runCatching {
                api.delayResolution(otherId, { model.actions.resolve(item, siteRoot) }) {
                    val editor = model.linkEditor(checkNotNull(site.linkSource))
                    editor.refresh()
                    editor.state.first { it.phase == ArtifactLinkPhase.Unavailable }
                    assertNull(editor.state.value.usable)
                }
            }
            assertEquals(404, (older.exceptionOrNull() as ApiFailure.Http).status)
            val preview = model.observePreview(siteRoot)
            assertTrue(preview.value?.content is Content.HostedWeb)
            model.setActive(true, favorites)
            model.observeCatalog(favorites).first { it.page != null }
            assertNull(preview.value)
        }

    @Test
    fun revocationClearsThePreviewIdentifiedByAReadOnlySiteLink() =
        withArtifactCatalogModel(webOrigin = "https://app.vm7.io") { api, model, _ ->
            val link = "https://fixture.sites.vm7.io/"
            api.onPath("/api/host/sites/fixture/preview") { sitePreviewResponse(link) }
            api.siteAddress(link)
            api.serveFavorites(revokedRelation)
            model.setActive(true, showCatalog = false)
            val editor = model.linkEditor(checkNotNull(model.openSite(link).linkSource))
            editor.refresh()
            assertFalse(editor.state.first { it.usable != null }.canEdit)
            model.select(null)
            val preview = model.observePreview(link)
            assertNotNull(preview.value?.info)
            assertNull(preview.value?.content)

            model.setActive(true, favorites)
            model.observeCatalog(favorites).first { it.page != null }
            assertAllNull(preview.value, editor.state.value.usable)
        }

    @Test
    fun unavailableFavoriteClearsTheConfirmedSiteAddressAndItsChatPreview() =
        checkOwnerRevocation(evictEditor = false)

    @Test
    fun confirmedSiteIdentitySurvivesLinkEditorEviction() = checkOwnerRevocation(evictEditor = true)

    private fun checkOwnerRevocation(evictEditor: Boolean) =
        withArtifactCatalogModel { api, model, _ ->
            val link = "https://fixture.okou.app/reports"
            api.sitePreview()
            api.siteAddress()
            api.onVisibility(id) { sitePolicy(id, "private", null, "https://fixture.okou.app/") }
            api.serveFavorites(revokedRelation)
            model.setActive(true, showCatalog = false)
            val source = checkNotNull(model.openSite(link).linkSource)
            val preview = model.observePreview(link)
            val editor = model.linkEditor(source)
            editor.refresh()
            editor.state.first { it.usable?.artifactId == id }
            model.select(null)
            assertNotNull(preview.value?.info)
            assertNull(preview.value?.content)
            if (evictEditor) {
                repeat(MaxCachedLinkEditors) { model.linkEditor(LinkSource.File("other-$it")) }
                assertNotSame(editor, model.linkEditor(source))
            }

            model.setActive(true, favorites)
            model.observeCatalog(favorites).first { it.page != null }
            if (!evictEditor) assertNull(editor.state.value.usable)
            assertNull(preview.value)
        }

    @Test
    fun removingAnEarlierSearchResultKeepsTheActiveFindQuery() {
        val first = ArtifactItem(id, "Notes", ArtifactKind.File, 0L)
        val second = ArtifactItem(otherId, "Report", ArtifactKind.File, 0L)
        val visit = checkNotNull(listOf(first, second).artifactVisit(otherId))
        val find = PreviewFindStore()
        fun current() = find.controllerFor(visit to visit.pageKey(visit.selectedIndex))

        current().commitQuery("release")
        visit.retire(setOf(id))

        assertEquals(otherId, visit.entries[visit.selectedIndex].source)
        assertEquals("release", current().committedQuery)
    }

    @Test
    fun repeatedChatLinksKeepTheirOwnPageAndInitialPlaybackAcrossRemovals() {
        val first = ArtifactItem("video.mp4", "First", ArtifactKind.Video, 0L).previewEntry()
        val second = first.copy(description = "Second")
        val entry = ArtifactPreviewEntry(id, "Notes")
        val entries = listOf(entry, first, ArtifactPreviewEntry(otherId, "Report"), second)
        val visit = ArtifactPreviewVisit("thread", entries, start = 3, autoPlayInitial = true)
        val key = visit.pageKey(3)

        visit.retire(setOf(id))
        visit.retire(setOf(otherId))

        assertEquals(second, visit.entries[visit.selectedIndex])
        assertEquals(key, visit.pageKey(visit.selectedIndex))
        assertFalse(visit.consumeInitialAutoPlay(0))
        assertTrue(visit.consumeInitialAutoPlay(visit.selectedIndex))
        assertFalse(visit.consumeInitialAutoPlay(visit.selectedIndex))
    }

    @Test
    fun confirmedDeleteRedactsRetainedFavoritesAndPreservesTheOtherPreview() =
        withArtifactCatalogModel { api, model, _ ->
            api.serveFavorites(relation)
            api.onPath("/api/artifacts/catalog") {
                """{"artifacts":[$summary],"nextCursor":null}""".toJsonResponse()
            }
            api.onPath("/api/artifacts/catalog/$id") { request ->
                assertEquals("DELETE", request.method)
                """{"deleted":true}""".toJsonResponse()
            }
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
            model.actions.delete(item) { error("Unexpected delete rejection") }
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
