package ai.okou.android.artifacts

import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactCatalogExpiryTest {
    @Test
    fun freshWorkspaceCatalogIsReusedAcrossHubReentryAndFilterSwitch() =
        runTest(timeout = 15.seconds) {
            withCatalogModel { api, model, clock ->
                val all = ArtifactQuery(ArtifactFilter.All)
                val files = ArtifactQuery(ArtifactFilter.Files)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        val kind = request.requestUrl?.queryParameter("kind")
                        artifactJsonResponse(
                            singleArtifactCatalog(if (kind == "file") "file-1" else "all-1"),
                        )
                    } else null
                }

                model.setActive(true, all)
                val confirmedAll =
                    model.observeCatalog(all).first { it.page != null && it.reading == null }
                assertEquals(listOf("all-1"), confirmedAll.page?.items?.map { it.id })

                model.setActive(false)
                clock += 9.minutes

                val started = Channel<String>(2)
                val release = CountDownLatch(1)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        check(
                            started
                                .trySend(request.requestUrl?.queryParameter("kind") ?: "ALL")
                                .isSuccess,
                        )
                        check(release.await(8, TimeUnit.SECONDS))
                        artifactJsonResponse(singleArtifactCatalog("all-2"))
                    } else null
                }
                try {
                    model.setActive(true, all)
                    assertEquals("ALL", started.receive())
                    // Forwarding the same query must leave the original refresh in flight.
                    model.query(all.copy(), debounce = false)
                    runCurrent()
                    val held = model.observeCatalog(all).value
                    assertEquals(listOf("all-1"), held.page?.items?.map { it.id })
                    assertNull(held.initialReadRound)
                    assertEquals(ArtifactCatalogRead.Refreshing, held.reading)
                } finally {
                    release.countDown()
                    api.commandResponse = { null }
                    started.close()
                }
                val refreshed = model.observeCatalog(all).first { it.reading == null }
                assertNull(started.tryReceive().getOrNull())
                assertEquals(listOf("all-2"), refreshed.page?.items?.map { it.id })

                // Load Files, then return to All within 10 minutes: All is still reused.
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        val kind = request.requestUrl?.queryParameter("kind")
                        artifactJsonResponse(
                            singleArtifactCatalog(if (kind == "file") "file-1" else "all-3"),
                        )
                    } else null
                }
                model.query(files, debounce = false)
                model.observeCatalog(files).first { it.page != null && it.reading == null }

                val backStarted = Channel<Unit>(1)
                val backRelease = CountDownLatch(1)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        check(backStarted.trySend(Unit).isSuccess)
                        check(backRelease.await(8, TimeUnit.SECONDS))
                        artifactJsonResponse(singleArtifactCatalog("all-3"))
                    } else null
                }
                try {
                    model.query(all, debounce = false)
                    backStarted.receive()
                    runCurrent()
                    assertEquals(
                        listOf("all-2"),
                        model.observeCatalog(all).value.page?.items?.map { it.id },
                    )
                    assertNull(model.observeCatalog(all).value.initialReadRound)
                } finally {
                    backRelease.countDown()
                    backStarted.close()
                }
            }
        }

    @Test
    fun expiredWorkspaceCatalogClearsOnHubReentryAndStartsFirstReadRound() =
        runTest(timeout = 15.seconds) {
            withCatalogModel { api, model, clock ->
                val all = ArtifactQuery(ArtifactFilter.All)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        artifactJsonResponse(singleArtifactCatalog("all-1"))
                    } else null
                }
                model.setActive(true, all)
                model.observeCatalog(all).first { it.page != null && it.reading == null }

                model.setActive(false)
                clock += 10.minutes

                val started = Channel<Unit>(1)
                val release = CountDownLatch(1)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        check(started.trySend(Unit).isSuccess)
                        check(release.await(8, TimeUnit.SECONDS))
                        artifactJsonResponse(singleArtifactCatalog("all-fresh"))
                    } else null
                }
                try {
                    model.setActive(true, all)
                    started.receive()
                    runCurrent()
                    val reentered = model.observeCatalog(all).value
                    assertNull(reentered.catalog)
                    assertNotNull(reentered.initialReadRound)
                    assertEquals(ArtifactCatalogRead.Refreshing, reentered.reading)
                } finally {
                    release.countDown()
                    started.close()
                }
                val reloaded =
                    model.observeCatalog(all).first { it.page != null && it.reading == null }
                assertEquals(listOf("all-fresh"), reloaded.page?.items?.map { it.id })
                assertNull(reloaded.initialReadRound)
            }
        }

    @Test
    fun expiredWorkspaceCatalogClearsOnFilterSwitchWhileRetainingActivePreviewQuery() =
        runTest(timeout = 15.seconds) {
            withCatalogModel { api, model, clock ->
                val all = ArtifactQuery(ArtifactFilter.All)
                val files = ArtifactQuery(ArtifactFilter.Files)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        val kind = request.requestUrl?.queryParameter("kind")
                        artifactJsonResponse(
                            singleArtifactCatalog(if (kind == "file") "file-1" else "all-1"),
                        )
                    } else null
                }
                model.setActive(true, all)
                val loadedAll =
                    model.observeCatalog(all).first { it.page != null && it.reading == null }
                model.query(files, debounce = false)
                model.observeCatalog(files).first { it.page != null && it.reading == null }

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
                            singleArtifactCatalog(if (kind == "file") "file-2" else "all-2"),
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
                    model.previewStore.finishSourceDetour(restore = false)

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
                    started.close()
                }
            }
        }

    @Test
    fun foregroundPauseAndResumeRetainsVisibleWorkspaceCatalogAfterExpiry() =
        runTest(timeout = 15.seconds) {
            withCatalogModel { api, model, clock ->
                val all = ArtifactQuery(ArtifactFilter.All)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        artifactJsonResponse(singleArtifactCatalog("all-1"))
                    } else null
                }
                model.setActive(true, all)
                model.observeCatalog(all).first { it.page != null && it.reading == null }

                model.pause()
                clock += 12.minutes

                val started = Channel<Unit>(1)
                val release = CountDownLatch(1)
                api.commandResponse = { request ->
                    if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                        check(started.trySend(Unit).isSuccess)
                        check(release.await(8, TimeUnit.SECONDS))
                        artifactJsonResponse(singleArtifactCatalog("all-resumed"))
                    } else null
                }
                try {
                    model.resume()
                    started.receive()
                    runCurrent()
                    val resumed = model.observeCatalog(all).value
                    assertEquals(listOf("all-1"), resumed.page?.items?.map { it.id })
                    assertNull(resumed.initialReadRound)
                    assertEquals(ArtifactCatalogRead.Refreshing, resumed.reading)
                } finally {
                    release.countDown()
                    started.close()
                }
                val confirmed = model.observeCatalog(all).first { it.reading == null }
                assertEquals(listOf("all-resumed"), confirmed.page?.items?.map { it.id })
            }
        }

    @Test
    fun diskBackedChatResourceCatalogDoesNotExpireInMemory() =
        runTest(timeout = 15.seconds) {
            var now = 1_000_000L
            withCatalogModel(wallMillis = { now }) { api, model, clock ->
                val chatQuery = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog" ->
                            artifactJsonResponse(singleArtifactCatalog("chat-art-1"))
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children",
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications" ->
                            artifactJsonResponse("""{"items":[]}""")
                        else -> null
                    }
                }
                model.setActive(true, chatQuery)
                model.observeCatalog(chatQuery).first { it.page != null && it.reading == null }

                model.setActive(false)
                clock += 15.minutes
                now += 15 * 60 * 1_000L

                val started = Channel<Unit>(1)
                val release = CountDownLatch(1)
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog" -> {
                            check(started.trySend(Unit).isSuccess)
                            check(release.await(8, TimeUnit.SECONDS))
                            artifactJsonResponse(singleArtifactCatalog("chat-art-2"))
                        }
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children",
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications" ->
                            artifactJsonResponse("""{"items":[]}""")
                        else -> null
                    }
                }
                try {
                    model.setActive(true, chatQuery)
                    started.receive()
                    runCurrent()
                    val held = model.observeCatalog(chatQuery).value
                    assertEquals(listOf("chat-art-1"), held.page?.items?.map { it.id })
                    assertNull(held.initialReadRound)
                    assertEquals(ArtifactCatalogRead.SyncingStale, held.reading)
                } finally {
                    release.countDown()
                    started.close()
                }
            }
        }

    @Test
    fun relatedChatsAndPreviewReadsRecordStartFromInjectedSnapshotClock() =
        runTest(timeout = 15.seconds) {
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
                            artifactJsonResponse(singleArtifactCatalog(previewId))
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children" -> {
                            relationsStarted.trySend(Unit)
                            check(releaseRelations.await(8, TimeUnit.SECONDS))
                            artifactJsonResponse("""{"items":[]}""")
                        }
                        "/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications" ->
                            artifactJsonResponse("""{"items":[]}""")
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
                    relationsStarted.close()
                    previewStarted.close()
                }
            }
        }

    private suspend fun kotlinx.coroutines.test.TestScope.withCatalogModel(
        wallMillis: () -> Long = { 1_000_000L },
        block: suspend (ArtifactsTestApi, ArtifactCatalogModel, TestTimeSource) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ArtifactsTestApi().use { api ->
                val clock = TestTimeSource()
                val model =
                    ArtifactCatalogModel(
                        service = api.artifacts,
                        wallMillis = wallMillis,
                        snapshotClock = clock,
                        sessionFailure = { throw AssertionError("Unexpected session failure", it) },
                    )
                owners.put("artifactCatalog", model)
                try {
                    block(api, model, clock)
                } finally {
                    model.setActive(false)
                    owners.clear()
                }
            }
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun singleArtifactCatalog(id: String): String =
        """{"artifacts":[{"id":"$id","title":"Artifact $id","kind":"file","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null}],"nextCursor":null}"""
}
