package ai.okou.android.artifacts

import android.graphics.Color
import coil3.imageLoader
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ChatResourcesRefreshTest {
    @Test
    fun cachedSectionsKeepTheFreshnessDecisionOfTheirCurrentRead() {
        var now = 1_000_000L
        withArtifactCatalogModel(wallMillis = { now }) { api, model, _ ->
            val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf("referenced-workflow"))
            model.setActive(true, query)
            model.awaitConfirmedResources(query)

            for (stale in listOf(false, true)) {
                model.setActive(false)
                now += if (stale) 600_001L else 600_000L
                val started = Channel<String>(4)
                val release = CountDownLatch(1)
                val resourcePaths =
                    setOf(
                        "/api/artifacts/catalog",
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children",
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications",
                        "/api/workflows",
                    )
                api.commandResponse = { request ->
                    val path = request.requestUrl?.encodedPath
                    if (path in resourcePaths) {
                        check(started.trySend(checkNotNull(path)).isSuccess)
                        check(release.await(8, TimeUnit.SECONDS))
                    }
                    null
                }
                try {
                    model.setActive(true, query)
                    val actualPaths = List(resourcePaths.size) { started.receive() }
                    assertEquals(resourcePaths, actualPaths.toSet())
                    now += 1_000L
                    advanceTimeBy(1_000L)
                    runCurrent()

                    val held = model.observeCatalog(query).value
                    val expected =
                        if (stale) ArtifactCatalogRead.SyncingStale
                        else ArtifactCatalogRead.Refreshing
                    assertEquals(expected, held.reading)
                    assertEquals(stale, held.relatedChats.syncingStale)
                    assertEquals(stale, held.workflows.syncingStale)
                    assertNotNull(held.page)
                    assertNotNull(held.relatedChats.confirmed)
                    assertNotNull(held.workflows.confirmed)
                } finally {
                    release.countDown()
                    api.commandResponse = { null }
                    started.close()
                }
                val confirmed = model.awaitConfirmedResources(query)
                assertFalse(confirmed.relatedChats.syncingStale)
                assertFalse(confirmed.workflows.syncingStale)
            }
        }
    }

    @Test
    fun relatedChatInvalidationsKeepTheActiveRoundAndRunOneFollowUp() =
        withResources { api, model, changes ->
            val paths = relationPaths(TEST_CHAT_PERSONAL)
            val started = Channel<String>(Channel.UNLIMITED)
            val releaseFirst = CountDownLatch(1)
            val releaseFollowUp = CountDownLatch(1)
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                if (path in paths) {
                    val firstRound = releaseFirst.count != 0L
                    check(started.trySend(checkNotNull(path)).isSuccess)
                    val gate = if (firstRound) releaseFirst else releaseFollowUp
                    check(gate.await(8, TimeUnit.SECONDS))
                    if (firstRound || path.endsWith("/children"))
                        artifactJsonResponse(EmptyRelations)
                    else artifactJsonResponse(UpdatedCommunications)
                } else null
            }
            try {
                val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                val catalog = model.observeCatalog(query)
                model.setActive(true, query)
                started.awaitPaths(paths)
                val originalStart = checkNotNull(catalog.value.relatedChats.readStart)
                ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(300))
                repeat(3) {
                    changes.emit(ArtifactCatalogChange(list = true))
                    runCurrent()
                }
                assertEquals(originalStart, catalog.value.relatedChats.readStart)
                assertTrue(started.tryReceive().isFailure)

                releaseFirst.countDown()
                started.awaitPaths(paths)
                val followUp = catalog.value.relatedChats
                assertNotEquals(originalStart, followUp.readStart)
                assertEquals(emptyList<RelatedChatResource>(), followUp.confirmed?.rows())

                releaseFollowUp.countDown()
                val completed = catalog.first { !it.relatedChats.checking }.relatedChats
                assertEquals(
                    "Updated related chat",
                    completed.confirmed?.rows()?.single()?.title,
                )
                runCurrent()
                assertFalse(catalog.value.relatedChats.checking)
                assertTrue(started.tryReceive().isFailure)
            } finally {
                releaseFirst.countDown()
                releaseFollowUp.countDown()
            }
        }

    @Test
    fun changingConversationRetiresTheActiveAndPendingRelatedReads() =
        withResources { api, model, changes ->
            val originalPaths = relationPaths(TEST_CHAT_PERSONAL)
            val newPaths = relationPaths(TEST_CHAT_IN_PROJECT)
            val started = Channel<String>(Channel.UNLIMITED)
            val originalReleased = Channel<Unit>(originalPaths.size)
            val releaseOriginal = CountDownLatch(1)
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                when (path) {
                    in originalPaths -> {
                        check(started.trySend(checkNotNull(path)).isSuccess)
                        check(releaseOriginal.await(8, TimeUnit.SECONDS))
                        check(originalReleased.trySend(Unit).isSuccess)
                        if (path.endsWith("/children")) artifactJsonResponse(EmptyRelations)
                        else artifactJsonResponse(UpdatedCommunications)
                    }
                    in newPaths -> {
                        check(started.trySend(checkNotNull(path)).isSuccess)
                        artifactJsonResponse(EmptyRelations)
                    }
                    else -> null
                }
            }
            try {
                model.setActive(true, ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL))
                started.awaitPaths(originalPaths)
                changes.emit(ArtifactCatalogChange(messageThreads = setOf(TEST_CHAT_PERSONAL)))
                runCurrent()

                val next = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)
                model.query(next, debounce = false)
                started.awaitPaths(newPaths)
                val catalog = model.observeCatalog(next)
                val confirmed = catalog.first {
                    it.relatedChats.confirmed != null && !it.relatedChats.checking
                }
                releaseOriginal.countDown()
                repeat(originalPaths.size) { originalReleased.receive() }
                runCurrent()

                assertTrue(started.tryReceive().isFailure)
                assertEquals(confirmed.relatedChats, catalog.value.relatedChats)
                assertEquals(
                    emptyList<RelatedChatResource>(),
                    confirmed.relatedChats.confirmed?.rows(),
                )
            } finally {
                releaseOriginal.countDown()
            }
        }

    @Test
    fun deniedRelatedReadDropsPendingDemandAndAllowsANewRefresh() =
        withResources { api, model, changes ->
            val paths = relationPaths(TEST_CHAT_PERSONAL)
            val started = Channel<String>(Channel.UNLIMITED)
            val releaseDenial = CountDownLatch(1)
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                if (path in paths) {
                    val relation = checkNotNull(path)
                    val deny = releaseDenial.count != 0L && relation.endsWith("/communications")
                    check(started.trySend(relation).isSuccess)
                    if (deny) {
                        check(releaseDenial.await(8, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(403)
                    } else artifactJsonResponse(EmptyRelations)
                } else null
            }
            try {
                val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                val catalog = model.observeCatalog(query)
                model.setActive(true, query)
                started.awaitPaths(paths)
                changes.emit(ArtifactCatalogChange(list = true))
                runCurrent()

                releaseDenial.countDown()
                val denied = catalog.first {
                    it.relatedChats.failure == RelatedChatReadFailure.AccessLost
                }
                assertNull(denied.relatedChats.confirmed)
                runCurrent()
                assertEquals(denied.relatedChats, catalog.value.relatedChats)
                assertTrue(started.tryReceive().isFailure)

                changes.emit(ArtifactCatalogChange(list = true))
                started.awaitPaths(paths)
                val recovered = catalog.first {
                    !it.relatedChats.checking && it.relatedChats.confirmed != null
                }
                assertEquals(
                    emptyList<RelatedChatResource>(),
                    recovered.relatedChats.confirmed?.rows(),
                )
            } finally {
                releaseDenial.countDown()
            }
        }

    @Test
    fun workflowResources403ClearsMemoryAndPersistedCacheWithoutFabricatingEmptySnapshot() {
        val savedWorkflows = mutableListOf<ConfirmedWorkflowResources?>()
        val savedEvents = Channel<ConfirmedWorkflowResources?>(Channel.UNLIMITED)
        var storedWorkflows: ConfirmedWorkflowResources? = null
        val cache =
            object : ArtifactCatalogCache {
                override suspend fun loadArtifactCatalog(threadId: String) = null

                override suspend fun saveArtifactCatalog(
                    threadId: String,
                    snapshot: ConfirmedArtifactCatalog,
                    appendedTo: ConfirmedArtifactCatalog?,
                ) = Unit

                override suspend fun deleteArtifactCatalog(threadId: String?) = Unit

                override suspend fun invalidateArtifactCatalogs(ids: Set<String>) = Unit

                override suspend fun loadRelatedResources(threadId: String) = null

                override suspend fun saveRelatedResources(
                    threadId: String,
                    data: ConfirmedRelatedChats?,
                ) = Unit

                override suspend fun loadWorkflowResources(threadId: String) = storedWorkflows

                override suspend fun saveWorkflowResources(
                    threadId: String,
                    data: ConfirmedWorkflowResources?,
                ) {
                    savedWorkflows += data
                    storedWorkflows = data
                    check(savedEvents.trySend(data).isSuccess)
                }

                override suspend fun deleteRelatedResources(threadId: String?) = Unit
            }
        try {
            withArtifactCatalogModel(cache = cache) { api, model, _ ->
                val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf("referenced-workflow"))
                model.setActive(true, query)
                model.awaitConfirmedResources(query)
                assertNotNull(savedEvents.receive())
                runCurrent()
                assertNotNull(storedWorkflows)
                assertEquals(1, savedWorkflows.size)
                assertTrue(savedEvents.tryReceive().isFailure)

                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/workflows") {
                        MockResponse().setResponseCode(403)
                    } else null
                }
                model.setActive(false)
                model.setActive(true, query)
                val denied = model.observeCatalog(query).first { it.workflows.denied }
                assertNull(savedEvents.receive())
                runCurrent()
                assertNull(denied.workflows.confirmed)
                assertFalse(denied.workflows.failed)
                assertNull(storedWorkflows)
                assertEquals(2, savedWorkflows.size)
                assertNull(savedWorkflows.last())
                assertTrue(savedEvents.tryReceive().isFailure)
            }
        } finally {
            savedEvents.close()
        }
    }

    @Test
    fun unauthorizedArtifactCatalogStopsPaginatedReadAndBlocksSaveAndMediaRenewal() {
        var authorized = true
        withArtifactCatalogModel(authorized = { authorized }) { api, model, _ ->
            val startedSecond = Channel<Unit>(1)
            val releasedSecond = Channel<Unit>(1)
            val releaseSecond = CountDownLatch(1)
            var catalogRequests = 0
            var artifactDetailRequests = 0
            val twoItemPage =
                """{"artifacts":[{"id":"a1","title":"Artifact 1","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null},{"id":"a2","title":"Artifact 2","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":null}"""
            val partialPageWithCursor =
                """{"artifacts":[{"id":"a1","title":"Artifact 1","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":"cursor-page-2"}"""
            api.commandResponse = { request ->
                val path = request.requestUrl?.encodedPath
                when {
                    path == "/api/artifacts/catalog" -> {
                        catalogRequests++
                        when (catalogRequests) {
                            1 -> artifactJsonResponse(twoItemPage)
                            2 -> {
                                startedSecond.trySend(Unit)
                                check(releaseSecond.await(8, TimeUnit.SECONDS))
                                releasedSecond.trySend(Unit)
                                artifactJsonResponse(partialPageWithCursor)
                            }
                            else -> artifactJsonResponse(twoItemPage)
                        }
                    }
                    path != null && path.startsWith("/api/artifacts/") -> {
                        artifactDetailRequests++
                        null
                    }
                    else -> null
                }
            }
            try {
                val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                model.setActive(true, query)
                val initial =
                    model.observeCatalog(query).first {
                        it.page?.items?.size == 2 && it.reading == null
                    }
                assertEquals(1, catalogRequests)
                assertEquals(2, initial.page?.items?.size)

                model.setActive(false)
                model.setActive(true, query)
                startedSecond.receive()
                authorized = false
                releaseSecond.countDown()
                releasedSecond.receive()
                runCurrent()

                assertEquals(2, catalogRequests)
                assertEquals(2, model.observeCatalog(query).value.page?.items?.size)
                model.save("a1") { ByteArrayOutputStream() }
                runCurrent()
                assertNull(model.saveResult.value)
                model.select("a1")
                runCurrent()
                assertNull(model.previewStore.renewMediaAccess("a1"))
                assertEquals(0, artifactDetailRequests)
                model.setActive(false)
                model.setActive(true, query)
                runCurrent()
                assertEquals(2, catalogRequests)
            } finally {
                releaseSecond.countDown()
            }
        }
    }

    @Test
    fun workspaceChangesDuringAppendRefreshTheLoadedRangeOnce() =
        withResources { api, model, changes ->
            val query = ArtifactQuery()
            val catalog = model.observeCatalog(query)
            val pages = Channel<String>(Channel.UNLIMITED)
            val release = CountDownLatch(1)
            api.onPath("/api/artifacts/catalog") { request ->
                val cursor = request.requestUrl?.queryParameter("cursor")
                val version = if (release.count != 0L) "old" else "new"
                val id = "$version-${cursor ?: "first"}"
                check(pages.trySend(id).isSuccess)
                if (cursor == null) {
                    artifactJsonResponse(
                        singleArtifactCatalogJson(id)
                            .replace(
                                """"nextCursor":null""",
                                """"nextCursor":"second"""",
                            ),
                    )
                } else {
                    check(release.await(8, TimeUnit.SECONDS))
                    artifactJsonResponse(singleArtifactCatalogJson(id))
                }
            }
            try {
                model.setActive(true, query)
                model.awaitReadyCatalog(query)
                assertEquals("old-first", pages.receive())
                model.loadNext()
                assertEquals("old-second", pages.receive())
                repeat(3) {
                    changes.emit(
                        ArtifactCatalogChange(artifactThreads = setOf(TEST_CHAT_IN_PROJECT)),
                    )
                    runCurrent()
                }
                assertEquals(ArtifactCatalogRead.More, catalog.value.reading)
                assertEquals("old-first", catalog.value.page?.items?.single()?.id)
                release.countDown()
                val updated = catalog.first { it.page?.items?.firstOrNull()?.id == "new-first" }
                assertEquals(listOf("new-first", "new-second"), updated.page?.items?.map { it.id })
                assertEquals("new-first", pages.receive())
                assertEquals("new-second", pages.receive())
                runCurrent()
                assertNull(catalog.value.reading)
                assertTrue(pages.tryReceive().isFailure)
            } finally {
                release.countDown()
            }
        }

    @Test
    fun workspaceResyncRespectsVisibilityAndDoesNotFollowAReplacedQuery() =
        withResources { api, model, changes ->
            val all = ArtifactQuery()
            val files = ArtifactQuery(ArtifactFilter.Files)
            val resync = ArtifactCatalogChange(resync = true)
            model.setActive(true, showCatalog = false)
            runCurrent()
            changes.emit(resync)
            runCurrent()
            assertNull(model.observeCatalog(all).value.reading)
            model.setActive(true, all)
            model.awaitReadyCatalog(all)
            model.pause()
            changes.emit(resync)
            runCurrent()
            assertNull(model.observeCatalog(all).value.reading)
            withCatalogGate(api, "superseded") { started ->
                model.resume()
                assertEquals("ALL", started.receive())
                changes.emit(resync)
                runCurrent()
                api.setCatalogByKind { checkNotNull(it) }
                model.query(files, debounce = false)
                val result = model.awaitReadyCatalog(files)
                assertEquals("file", result.page?.items?.single()?.id)
            }
            runCurrent()
            assertNull(model.observeCatalog(files).value.reading)
        }

    @Test
    fun workspaceDenialClearsRowsAndDropsQueuedResync() = withResources { api, model, changes ->
        val query = ArtifactQuery()
        val catalog = model.observeCatalog(query)
        api.setCatalogByKind { "confirmed" }
        model.setActive(true, query)
        model.awaitReadyCatalog(query)
        val started = Channel<Unit>(Channel.UNLIMITED)
        val release = CountDownLatch(1)
        api.onPath("/api/artifacts/catalog") {
            check(started.trySend(Unit).isSuccess)
            check(release.await(8, TimeUnit.SECONDS))
            MockResponse().setResponseCode(403)
        }
        try {
            changes.emit(ArtifactCatalogChange(resync = true))
            started.receive()
            changes.emit(ArtifactCatalogChange(resync = true))
            runCurrent()
            assertEquals("confirmed", catalog.value.page?.items?.single()?.id)
            release.countDown()
            catalog.first { it.failedRead == ArtifactCatalogFailure.Denied }
            runCurrent()
            assertNull(catalog.value.page)
            assertNull(catalog.value.reading)
            assertTrue(started.tryReceive().isFailure)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun freshWorkspaceCatalogIsReusedAcrossHubReentryAndFilterSwitch() =
        withCatalogModel { api, model, clock ->
            val all = ArtifactQuery(ArtifactFilter.All)
            val files = ArtifactQuery(ArtifactFilter.Files)
            api.setCatalogByKind { if (it == "file") "file-1" else "all-1" }

            model.setActive(true, all)
            val confirmedAll = model.awaitReadyCatalog(all)
            assertEquals(listOf("all-1"), confirmedAll.page?.items?.map { it.id })

            model.setActive(false)
            clock += 9.minutes

            val started =
                withCatalogGate(api, "all-2", capacity = 2) { gateStarted ->
                    model.setActive(true, all)
                    assertEquals("ALL", gateStarted.receive())
                    // Forwarding the same query must leave the original refresh in flight.
                    model.query(all.copy(), debounce = false)
                    runCurrent()
                    val held = model.observeCatalog(all).value
                    assertEquals(listOf("all-1"), held.page?.items?.map { it.id })
                    assertNull(held.initialReadRound)
                    assertEquals(ArtifactCatalogRead.Refreshing, held.reading)
                }
            val refreshed = model.observeCatalog(all).first { it.reading == null }
            assertNull(started.tryReceive().getOrNull())
            assertEquals(listOf("all-2"), refreshed.page?.items?.map { it.id })

            // Load Files, then return to All within 10 minutes: All is still reused.
            api.setCatalogByKind { if (it == "file") "file-1" else "all-3" }
            model.query(files, debounce = false)
            model.awaitReadyCatalog(files)

            withCatalogGate(api, "all-3") { backStarted ->
                model.query(all, debounce = false)
                backStarted.receive()
                runCurrent()
                assertEquals(
                    listOf("all-2"),
                    model.observeCatalog(all).value.page?.items?.map { it.id },
                )
                assertNull(model.observeCatalog(all).value.initialReadRound)
            }
        }

    @Test
    fun expiredWorkspaceCatalogClearsOnHubReentryAndStartsFirstReadRound() =
        withCatalogModel { api, model, clock ->
            val all = ArtifactQuery(ArtifactFilter.All)
            api.setCatalogByKind { "all-1" }
            model.setActive(true, all)
            model.awaitReadyCatalog(all)

            model.setActive(false)
            clock += 10.minutes

            withCatalogGate(api, "all-fresh") { started ->
                model.setActive(true, all)
                started.receive()
                runCurrent()
                val reentered = model.observeCatalog(all).value
                assertNull(reentered.catalog)
                assertNotNull(reentered.initialReadRound)
                assertEquals(ArtifactCatalogRead.Refreshing, reentered.reading)
            }
            val reloaded = model.awaitReadyCatalog(all)
            assertEquals(listOf("all-fresh"), reloaded.page?.items?.map { it.id })
            assertNull(reloaded.initialReadRound)
        }

    @Test
    fun expiredWorkspaceCatalogClearsOnFilterSwitchWhileRetainingActivePreviewQuery() =
        withCatalogModel { api, model, clock ->
            val all = ArtifactQuery(ArtifactFilter.All)
            val files = ArtifactQuery(ArtifactFilter.Files)
            api.setCatalogByKind { if (it == "file") "file-1" else "all-1" }
            model.setActive(true, all)
            val loadedAll = model.awaitReadyCatalog(all)
            model.query(files, debounce = false)
            model.awaitReadyCatalog(files)

            // Pin All via an active preview visit while both entries age past 10 minutes.
            val visit = loadedAll.page!!.items.artifactVisit("all-1", all, null)
            model.showArtifactVisit(visit)
            clock += 10.minutes

            val started = Channel<String>(3)
            val releaseAll = CountDownLatch(1)
            val releaseFiles = CountDownLatch(1)
            val releaseDetour = CountDownLatch(1)
            var allRequests = 0
            api.commandResponse = { request ->
                if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                    val kind = request.requestUrl?.queryParameter("kind")
                    check(started.trySend(kind ?: "ALL").isSuccess)
                    val gate =
                        when {
                            kind == "file" -> releaseFiles
                            allRequests++ == 0 -> releaseAll
                            else -> releaseDetour
                        }
                    check(gate.await(8, TimeUnit.SECONDS))
                    artifactJsonResponse(
                        singleArtifactCatalogJson(if (kind == "file") "file-2" else "all-2"),
                    )
                } else null
            }
            try {
                // Switching to pinned All retains its catalog even past 10 minutes.
                model.query(all, debounce = false)
                assertEquals("ALL", started.receive())
                runCurrent()
                assertEquals(
                    listOf("all-1"),
                    model.observeCatalog(all).value.page?.items?.map { it.id },
                )
                assertNull(model.observeCatalog(all).value.initialReadRound)
                releaseAll.countDown()
                model.observeCatalog(all).first { it.reading == null }

                // Detouring with retainSourcePreview keeps All pinned across hub exit + 10m.
                model.previewStore.retainSourcePreview()
                model.showArtifactVisit(null)
                assertNull(model.previewVisit)
                model.setActive(false)
                clock += 10.minutes
                model.setActive(true, all)
                assertEquals("ALL", started.receive())
                runCurrent()
                assertEquals(
                    listOf("all-2"),
                    model.observeCatalog(all).value.page?.items?.map { it.id },
                )
                assertNull(model.observeCatalog(all).value.initialReadRound)
                releaseDetour.countDown()
                model.observeCatalog(all).first { it.reading == null }
                model.previewStore.finishSourceDetour(restore = true)
                assertEquals(visit, model.previewVisit)
                model.previewStore.retainSourcePreview()
                model.showArtifactVisit(null)
                model.previewStore.finishSourceDetour(restore = false)
                model.previewStore.finishSourceDetour(restore = true)
                assertNull(model.previewVisit)

                // Switching back to unpinned expired Files evicts it and starts a first read.
                model.query(files, debounce = false)
                assertEquals("file", started.receive())
                runCurrent()
                assertNull(model.observeCatalog(files).value.catalog)
                assertNotNull(model.observeCatalog(files).value.initialReadRound)
            } finally {
                releaseAll.countDown()
                releaseFiles.countDown()
                releaseDetour.countDown()
                api.commandResponse = { null }
                started.close()
            }
        }

    @Test
    fun foregroundPauseAndResumeRetainsVisibleWorkspaceCatalogAfterExpiry() =
        withCatalogModel { api, model, clock ->
            val all = ArtifactQuery(ArtifactFilter.All)
            api.setCatalogByKind { "all-1" }
            model.setActive(true, all)
            model.awaitReadyCatalog(all)

            model.pause()
            clock += 12.minutes

            withCatalogGate(api, "all-resumed") { started ->
                model.resume()
                started.receive()
                runCurrent()
                val resumed = model.observeCatalog(all).value
                assertEquals(listOf("all-1"), resumed.page?.items?.map { it.id })
                assertNull(resumed.initialReadRound)
                assertEquals(ArtifactCatalogRead.Refreshing, resumed.reading)
            }
            val confirmed = model.observeCatalog(all).first { it.reading == null }
            assertEquals(listOf("all-resumed"), confirmed.page?.items?.map { it.id })
        }

    @Test
    fun diskBackedChatResourceCatalogDoesNotExpireInMemory() {
        var now = 1_000_000L
        withCatalogModel(wallMillis = { now }) { api, model, clock ->
            val chatQuery = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            api.setCatalogByKind { "chat-art-1" }
            model.setActive(true, chatQuery)
            model.awaitReadyCatalog(chatQuery)

            model.setActive(false)
            clock += 15.minutes
            now += 15 * 60 * 1_000L

            withCatalogGate(api, "chat-art-2") { started ->
                model.setActive(true, chatQuery)
                started.receive()
                runCurrent()
                val held = model.observeCatalog(chatQuery).value
                assertEquals(listOf("chat-art-1"), held.page?.items?.map { it.id })
                assertNull(held.initialReadRound)
                assertEquals(ArtifactCatalogRead.SyncingStale, held.reading)
            }
        }
    }

    @Test
    fun relatedChatsAndPreviewReadsRecordStartFromInjectedSnapshotClock() =
        withCatalogModel { api, model, clock ->
            val chatQuery = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
            val previewId = "10000000-1000-4000-8000-000000000099"
            val relationsStarted = Channel<Unit>(2)
            val releaseRelations = CountDownLatch(1)
            val previewStarted = Channel<Unit>(1)
            val releasePreview = CountDownLatch(1)
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog" ->
                        artifactJsonResponse(singleArtifactCatalogJson(previewId))
                    "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children" -> {
                        relationsStarted.trySend(Unit)
                        check(releaseRelations.await(8, TimeUnit.SECONDS))
                        artifactJsonResponse(EmptyRelations)
                    }
                    "/api/artifacts/catalog/$previewId" -> {
                        previewStarted.trySend(Unit)
                        check(releasePreview.await(8, TimeUnit.SECONDS))
                        artifactJsonResponse(
                            """{"id":"$previewId","title":"Spec","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":null}""",
                        )
                    }
                    else -> null
                }
            }
            try {
                model.setActive(true, chatQuery)
                relationsStarted.receive()
                runCurrent()
                val relatedStart =
                    checkNotNull(model.observeCatalog(chatQuery).value.relatedChats.readStart)
                assertEquals(Duration.ZERO, relatedStart.elapsedNow())
                clock += 5.seconds
                assertEquals(5.seconds, relatedStart.elapsedNow())

                model.select(previewId)
                previewStarted.receive()
                runCurrent()
                val previewStart =
                    checkNotNull(model.observePreview(previewId).value?.readStartedAt)
                assertEquals(Duration.ZERO, previewStart.elapsedNow())
                clock += 7.seconds
                assertEquals(7.seconds, previewStart.elapsedNow())
            } finally {
                releaseRelations.countDown()
                releasePreview.countDown()
                api.commandResponse = { null }
                relationsStarted.close()
                previewStarted.close()
            }
        }

    @Test
    fun reopeningAWebsiteUsesCoilForItsCoverAfterMemoryEviction() =
        withArtifactCatalogModel { api, model, _ ->
            val siteId = "10000000-1000-4000-8000-000000000010"
            val png = samplePng(color = Color.parseColor("#8D4A35"))
            val requestedSiteCovers = AtomicInteger()
            val coverUrl = api.server.url("/artifact-bytes/site-cover").toString()
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/artifacts/catalog/$siteId" ->
                        websiteDetail(siteId, "Launch site", "fixture", thumbnailUrl = coverUrl)
                    "/api/host/sites/fixture/preview" ->
                        sitePreviewResponse("https://fixture.okou.app/", previewImageUrl = coverUrl)
                    "/artifact-bytes/site-cover" -> {
                        requestedSiteCovers.incrementAndGet()
                        pngResponse(png)
                    }
                    else -> null
                }
            }
            model.setActive(true, showCatalog = false)
            val site = model.observePreview(siteId)
            fun cover(state: ArtifactPreviewState?) =
                (state?.content as? ArtifactContent.WebsiteCover)?.bitmap

            model.select(siteId)
            val first = checkNotNull(cover(site.first { cover(it) != null }))
            model.select(null)
            model.select(siteId)
            assertSame(first, cover(site.value))

            model.select(null)
            checkNotNull(artifactsTestContext().imageLoader.memoryCache).clear()
            model.select(siteId)
            assertNull(cover(site.value))
            val restored = checkNotNull(cover(site.first { cover(it) != null }))
            assertNotSame(first, restored)
            assertEquals(1, requestedSiteCovers.get())
        }

    private fun ArtifactsTestApi.setCatalogByKind(idForKind: (String?) -> String) {
        commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                artifactJsonResponse(
                    singleArtifactCatalogJson(
                        idForKind(request.requestUrl?.queryParameter("kind")),
                    ),
                )
            } else null
        }
    }

    private suspend fun withCatalogGate(
        api: ArtifactsTestApi,
        artifactId: String,
        capacity: Int = 1,
        block: suspend (Channel<String>) -> Unit,
    ): Channel<String> {
        val started = Channel<String>(capacity)
        val release = CountDownLatch(1)
        api.commandResponse = { request ->
            if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                check(
                    started.trySend(request.requestUrl?.queryParameter("kind") ?: "ALL").isSuccess,
                )
                check(release.await(8, TimeUnit.SECONDS))
                artifactJsonResponse(singleArtifactCatalogJson(artifactId))
            } else null
        }
        try {
            block(started)
        } finally {
            release.countDown()
            api.commandResponse = { null }
            started.close()
        }
        return started
    }

    private suspend fun ArtifactCatalogModel.awaitReadyCatalog(query: ArtifactQuery) =
        observeCatalog(query).first { it.page != null && it.reading == null }

    private fun withCatalogModel(
        wallMillis: () -> Long = { 1_000_000L },
        block: suspend TestScope.(ArtifactsTestApi, ArtifactCatalogModel, TestTimeSource) -> Unit,
    ) {
        val clock = TestTimeSource()
        withArtifactCatalogModel(wallMillis = wallMillis, snapshotClock = clock) { api, model, _ ->
            block(api, model, clock)
        }
    }

    private fun withResources(
        verify:
            suspend TestScope.(
                ArtifactsTestApi,
                ArtifactCatalogModel,
                MutableSharedFlow<ArtifactCatalogChanges>,
            ) -> Unit,
    ) {
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes) { api, model, _ ->
            verify(api, model, changes)
        }
    }

    private fun relationPaths(threadId: String) =
        setOf(
            "/api/chat-threads/$threadId/relations/children",
            "/api/chat-threads/$threadId/relations/communications",
        )

    private suspend fun Channel<String>.awaitPaths(expected: Set<String>) {
        assertEquals(expected, List(expected.size) { receive() }.toSet())
    }

    private suspend fun ArtifactCatalogModel.awaitConfirmedResources(query: ArtifactQuery) =
        observeCatalog(query).first {
            it.page != null &&
                it.reading == null &&
                it.relatedChats.confirmed != null &&
                !it.relatedChats.checking &&
                it.workflows.confirmed != null &&
                !it.workflows.checking
        }
}

private const val EmptyRelations = """{"items":[]}"""

private const val UpdatedCommunications =
    """{"items":[{"threadId":"$TEST_CHAT_IN_PROJECT","title":"Updated related chat","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}"""
