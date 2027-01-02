package ai.okou.android.artifacts

import ai.okou.android.RequestBarrier
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.DirectorySyncFailure
import ai.okou.android.api.OkouJson
import ai.okou.android.api.SignedTransferHttpException
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Kind
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.requireRequest
import ai.okou.android.toJsonResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ArtifactDirectoryReadTest {
    @get:Rule val temporary = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val cache by lazy {
        WorkspaceSnapshot(
            AuthorizedSnapshotFile(temporary.root, "artifacts.json", "artifacts", "member") {},
            dispatcher,
            Mutex(),
        )
    }
    private val serializer = ArtifactSyncPage.serializer()
    private val path = "/api/artifacts/sync"
    private val id = "10000000-1000-4000-8000-000000000010"
    private val otherId = "10000000-1000-4000-8000-000000000011"
    private val favorites = ArtifactSyncPageFavorites(true, 0, false, emptyList(), emptyList())
    private val photo =
        ArtifactSyncPage("me", "org", true, 1, false, listOf(fileRow(id, "Photo")), emptyList())
    private val foreground = MutableStateFlow(true)
    private val invalidations = MutableSharedFlow<Unit>()
    private val published = Channel<Unit>(Channel.UNLIMITED)

    private fun fileRow(id: String, title: String) =
        ArtifactSyncPageUpsertsItem(
            TEST_CHAT_PERSONAL,
            ArtifactCatalogArtifactsItemVariant2(
                id = id,
                kind = ArtifactCatalogArtifactsItemVariant2Kind.FILE,
                title = title,
                thumbnail = null,
                createdAt = "2026-04-01T12:00:00.000Z",
                updatedAt = "2026-04-01T12:00:00.000Z",
            ),
        )

    private fun ArtifactSyncPage.response() =
        OkouJson.encodeToString(serializer, this).toJsonResponse()

    private fun archive(user: String = "me", org: String = "org", seq: Long = 5): MockResponse {
        val row =
            OkouJson.encodeToString(
                ArtifactSyncPageUpsertsItem.serializer(),
                fileRow(otherId, "Notes"),
            )
        return """{"userId":"$user","orgId":"$org","throughSeq":$seq,"rows":[$row]}"""
            .toJsonResponse()
    }

    private fun ArtifactsTestApi.snapshot(hasTail: Boolean?, favoritesCurrent: Boolean = true) =
        ArtifactSyncDecision(
            artifactsCurrent = false,
            favoritesCurrent = favoritesCurrent,
            snapshotUrl = server.url("/archive").toString(),
            snapshotHasTail = hasTail,
        )

    private suspend fun TestScope.withObserver(
        service: ArtifactService,
        onFailure: (Exception) -> Unit = { throw it },
        block: suspend () -> Unit,
    ) {
        val observer = launch {
            service.observeDirectory(
                "me",
                "org",
                cache,
                invalidations,
                foreground,
                { true },
                onFailure,
            ) {
                published.trySend(Unit)
            }
        }
        try {
            block()
        } finally {
            observer.cancelAndJoin()
        }
    }

    @Test
    fun coldListsAndMentionsWaitForTheFailedPageToRecoverWithBothCursors() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val list =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        service.page(ArtifactQuery(), null)
                    }
                val mentions =
                    async(start = CoroutineStart.UNDISPATCHED) {
                        service.mentionCandidates("photo") {
                            ArtifactMentionContext(setOf(TEST_CHAT_PERSONAL))
                        }
                    }
                val notes = fileRow(otherId, "Notes")
                val last = RequestBarrier()
                val dispatches = CopyOnWriteArrayList<Long>()
                api.onPath(path) { request ->
                    dispatches += testScheduler.currentTime
                    if (request.requestUrl?.queryParameter("since") == null) {
                        photo.copy(more = true, favorites = favorites).response()
                    } else if (dispatches.size == 2) {
                        MockResponse().setResponseCode(429).setHeader("Retry-After", "1")
                    } else {
                        last.hold()
                        photo
                            .copy(
                                reset = false,
                                throughSeq = 2,
                                upserts = listOf(notes),
                                favorites = favorites.copy(reset = false),
                            )
                            .response()
                    }
                }
                withObserver(service) {
                    last.run {
                        last.await()
                        assertFalse(list.isCompleted)
                        assertFalse(mentions.isCompleted)
                        assertNull(cache.read(serializer))
                    }
                    published.receive()
                    assertEquals(
                        listOf("Notes", "Photo"),
                        list.await().items.map { it.title }.sorted(),
                    )
                    assertEquals(TEST_CHAT_PERSONAL, mentions.await().single().sourceThreadId)
                    assertTrue(
                        service
                            .mentionCandidates("photo") { ArtifactMentionContext(emptySet()) }
                            .isEmpty(),
                    )
                    val stale = runCatching { service.page(ArtifactQuery(), "old-server-cursor") }
                    assertTrue(stale.exceptionOrNull() is ApiFailure.IncompatibleResponse)
                    assertEquals(
                        photo.copy(
                            throughSeq = 2,
                            upserts = photo.upserts + notes,
                            favorites = favorites,
                        ),
                        cache.read(serializer),
                    )
                    api.server.requireRequest("GET", "$path?favoritesSince=-1")
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=0")
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=0")
                    assertEquals(listOf(0L, 0L, 1_000L), dispatches)
                    assertEquals(3, api.server.requestCount)
                }
            }
        }

    @Test
    fun currentStreamsSkipOnlyWithACompleteLocalCatalog() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val current = ArtifactSyncDecision(artifactsCurrent = true, favoritesCurrent = true)
                api.onPath(path) { photo.copy(favorites = favorites).response() }
                api.syncDecision = current
                assertTrue(service.refreshDirectory("me", "org") { true })
                api.server.requireRequest("GET", "$path?favoritesSince=-1")

                api.syncDecision = current
                assertFalse(service.refreshDirectory("me", "org") { true })
                assertEquals(id, service.page(ArtifactQuery(), null).items.single().id)
                assertEquals(1, api.server.requestCount)

                api.syncDecision =
                    ArtifactSyncDecision(
                        artifactsCurrent = false,
                        favoritesCurrent = true,
                        snapshotHasTail = false,
                    )
                assertTrue(service.refreshDirectory("me", "org") { true })
                api.server.requireRequest("GET", "$path?since=1&favoritesSince=0")
            }
        }

    @Test
    fun completeSnapshotReplacesRowsAndKeepsIndependentFavorites() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val star =
                    ArtifactSyncPageFavoritesUpsertsItem(otherId, "2026-12-02T00:00:00.000000Z")
                val saved = favorites.copy(throughSeq = 3, upserts = listOf(star))
                cache.write(serializer, photo.copy(favorites = saved))
                api.syncDecision = api.snapshot(hasTail = false)
                api.onPath("/archive") { archive() }
                withObserver(api.artifacts) {
                    published.receive()
                    published.receive()
                    val query = ArtifactQuery(ArtifactFilter.Favorites)
                    assertEquals("Notes", api.artifacts.page(query, null).items.single().title)
                    val installed = checkNotNull(cache.read(serializer))
                    assertEquals(5L, installed.throughSeq)
                    assertEquals(listOf(fileRow(otherId, "Notes")), installed.upserts)
                    assertEquals(saved, installed.favorites)
                    api.server.requireRequest("GET", "/archive")
                    assertEquals(1, api.server.requestCount)
                }
            }
        }

    @Test
    fun snapshotReplaysPossibleTailsAndStaleOrMissingFavorites() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val star =
                    ArtifactSyncPageFavoritesUpsertsItem(otherId, "2026-12-02T00:00:00.000000Z")
                api.onPath("/archive") { archive() }
                api.onPath(path) {
                    photo
                        .copy(
                            reset = false,
                            throughSeq = 6,
                            upserts = emptyList(),
                            favorites = favorites.copy(throughSeq = 4, upserts = listOf(star)),
                        )
                        .response()
                }
                for ((decision, prior) in
                    listOf(
                        api.snapshot(hasTail = true) to favorites,
                        api.snapshot(hasTail = null) to favorites,
                        api.snapshot(hasTail = false, favoritesCurrent = false) to favorites,
                        api.snapshot(hasTail = false) to null,
                    )) {
                    service.installDirectory(photo.copy(favorites = prior)) { true }
                    api.syncDecision = decision
                    assertTrue(service.refreshDirectory("me", "org") { true })
                    api.server.requireRequest("GET", "/archive")
                    api.server.requireRequest(
                        "GET",
                        "$path?since=5&favoritesSince=${prior?.throughSeq ?: -1}",
                    )
                    val query = ArtifactQuery(ArtifactFilter.Favorites)
                    assertEquals(otherId, service.page(query, null).items.single().id)
                }
            }
        }

    @Test
    fun invalidOrUnauthorizedArchivesLeaveTheInstalledCatalogIntact() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                service.installDirectory(photo.copy(favorites = favorites)) { true }
                for (invalid in
                    listOf(archive(user = "other"), archive(org = "other"), archive(seq = -1))) {
                    api.syncDecision = api.snapshot(hasTail = false)
                    api.onPath("/archive") { invalid }
                    expectFailure<ApiFailure.IncompatibleResponse> {
                        service.refreshDirectory("me", "org") { true }
                    }
                    assertEquals(id, service.page(ArtifactQuery(), null).items.single().id)
                }
                api.syncDecision = api.snapshot(hasTail = false)
                api.onPath("/archive") { archive() }
                assertFalse(service.refreshDirectory("me", "org") { false })
                assertEquals(id, service.page(ArtifactQuery(), null).items.single().id)
            }
        }

    @Test
    fun restoresWithoutFavoritesOfflineAndKeepsItemsAfterForegroundFailure() =
        runTest(dispatcher) {
            cache.write(serializer, photo)
            foreground.value = false
            ArtifactsTestApi().use { api ->
                val failure = CompletableDeferred<Exception>()
                api.onPath(path) { MockResponse().setResponseCode(503) }
                withObserver(api.artifacts, onFailure = { failure.complete(it) }) {
                    published.receive()
                    assertEquals(id, api.artifacts.page(ArtifactQuery(), null).items.single().id)
                    assertNull(api.artifacts.localFavorites)
                    assertEquals(0, api.server.requestCount)
                    api.syncDecision =
                        ArtifactSyncDecision(artifactsCurrent = true, favoritesCurrent = true)
                    foreground.value = true
                    assertEquals(503, (failure.await() as ApiFailure.Http).status)
                    repeat(3) {
                        api.server.requireRequest("GET", "$path?since=1&favoritesSince=-1")
                    }
                    assertEquals(6_000L, testScheduler.currentTime)
                    assertEquals(id, api.artifacts.page(ArtifactQuery(), null).items.single().id)
                    assertEquals(photo, cache.read(serializer))

                    api.onPath(path) {
                        photo
                            .copy(reset = false, upserts = emptyList(), favorites = favorites)
                            .response()
                    }
                    invalidations.emit(Unit)
                    published.receive()
                    assertTrue(
                        api.artifacts
                            .page(ArtifactQuery(ArtifactFilter.Favorites), null)
                            .items
                            .isEmpty(),
                    )
                    assertEquals(photo.copy(favorites = favorites), cache.read(serializer))
                }
            }
        }

    @Test
    fun favoritesPageIndependentlyAndAWriteDuringSyncRequestsAnotherDelta() =
        runTest(dispatcher) {
            val baseline = photo.copy(favorites = favorites)
            cache.write(serializer, baseline)
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val query = ArtifactQuery(ArtifactFilter.Favorites, "photo")
                val last = RequestBarrier()
                val followUp = RequestBarrier()
                val delta = photo.copy(reset = false, upserts = emptyList())
                val relations = favorites.copy(reset = false)
                val shared =
                    ArtifactSyncPageFavoritesUpsertsItem(otherId, "2026-12-01T00:00:00.000000Z")
                val star = ArtifactSyncPageFavoritesUpsertsItem(id, "2026-12-02T00:00:00.000000Z")
                api.onPath(path) { request ->
                    val page =
                        when (request.requestUrl?.queryParameter("favoritesSince")) {
                            "0" ->
                                relations.copy(
                                    throughSeq = 1,
                                    more = true,
                                    upserts = listOf(shared),
                                )
                            "1" -> {
                                last.hold()
                                relations.copy(throughSeq = 2, upserts = listOf(star))
                            }
                            "2" -> {
                                followUp.hold()
                                relations.copy(throughSeq = 3, deletes = listOf(id))
                            }
                            else -> return@onPath MockResponse().setResponseCode(400)
                        }
                    delta.copy(favorites = page).response()
                }
                api.onPath("/api/artifact-favorites/$id") {
                    """{"artifactId":"$id","favorited":false}""".toJsonResponse()
                }
                withObserver(service) {
                    published.receive()
                    last.run {
                        last.await()
                        assertEquals(
                            "Photo",
                            service.page(ArtifactQuery(), null).items.single().title,
                        )
                        assertEquals(false, service.localFavorites?.containsKey(id))
                        assertTrue(service.page(query, null).items.isEmpty())
                        assertEquals(baseline, cache.read(serializer))
                        service.setFavorite(id, false)
                    }
                    followUp.run {
                        followUp.await()
                        published.receive()
                        assertEquals(true, service.localFavorites?.containsKey(id))
                        assertEquals(id, service.page(query, null).items.single().id)
                    }
                    published.receive()
                    assertTrue(service.page(query, null).items.isEmpty())
                    assertEquals(false, service.localFavorites?.containsKey(id))
                    val saved = favorites.copy(throughSeq = 3, upserts = listOf(shared))
                    assertEquals(photo.copy(favorites = saved), cache.read(serializer))
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=0")
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=1")
                    api.server.requireRequest("DELETE", "/api/artifact-favorites/$id")
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=2")
                    assertEquals(4, api.server.requestCount)
                }
            }
        }

    @Test
    fun invalidSnapshotsStartColdAndAReadFailureReachesListsAndMentions() =
        runTest(dispatcher) {
            val invalid =
                listOf(
                    photo.copy(userId = "other"),
                    photo.copy(orgId = "other"),
                    photo.copy(reset = false),
                    photo.copy(more = true),
                    photo.copy(favorites = favorites.copy(reset = false)),
                    photo.copy(favorites = favorites.copy(more = true)),
                )
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                api.onPath(path) { MockResponse().setResponseCode(400) }
                for (saved in invalid) {
                    cache.write(serializer, saved)
                    val failure = CompletableDeferred<Exception>()
                    withObserver(service, onFailure = { failure.complete(it) }) {
                        val offline = failure.await()
                        api.server.requireRequest("GET", "$path?favoritesSince=-1")
                        assertSame(
                            offline,
                            runCatching { service.page(ArtifactQuery(), null) }.exceptionOrNull(),
                        )
                        assertSame(
                            offline,
                            runCatching {
                                service.mentionCandidates("") {
                                    ArtifactMentionContext(emptySet())
                                }
                            }
                                .exceptionOrNull(),
                        )
                        // A pending startup draft must keep using the local directory.
                        assertTrue(
                            service
                                .mentionCandidates("photo", localOnly = true) {
                                    ArtifactMentionContext(emptySet())
                                }
                                .isEmpty(),
                        )
                    }
                }
                assertEquals(invalid.size, api.server.requestCount)
            }
        }

    @Test
    fun exhaustedSyncFailsColdReadersOnceAndALaterInvalidationRecovers() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val dispatches = CopyOnWriteArrayList<Long>()
                api.onPath(path) {
                    dispatches += testScheduler.currentTime
                    if (dispatches.size <= 3)
                        MockResponse().setResponseCode(429).setHeader("Retry-After", "9")
                    else photo.copy(favorites = favorites).response()
                }
                val failure = CompletableDeferred<Exception>()
                withObserver(service, onFailure = { failure.complete(it) }) {
                    val mentions = async {
                        expectFailure<DirectorySyncFailure> {
                            readWithBoundedRetry({ true }) {
                                service.mentionCandidates("") { ArtifactMentionContext(emptySet()) }
                            }
                        }
                    }
                    val list =
                        expectFailure<DirectorySyncFailure> {
                            retryArtifactOperation { service.page(ArtifactQuery(), null) }
                        }
                    val error = failure.await() as ApiFailure.Http
                    assertEquals(429, error.status)
                    assertSame(error, list.cause)
                    assertSame(error, mentions.await().cause)
                    assertEquals(listOf(0L, 9_000L, 18_000L), dispatches)
                    assertEquals(18_000L, testScheduler.currentTime)
                    repeat(3) { api.server.requireRequest("GET", "$path?favoritesSince=-1") }
                    assertNull(cache.read(serializer))

                    invalidations.emit(Unit)
                    published.receive()
                    assertEquals(id, service.page(ArtifactQuery(), null).items.single().id)
                    assertEquals(4, api.server.requestCount)
                }
            }
        }

    @Test
    fun accessDenialAndFailedSignedArchiveDoNotRetryTheDirectory() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                api.onPath(path) { MockResponse().setResponseCode(403) }
                api.onPath("/archive") { MockResponse().setResponseCode(503) }
                val failures = Channel<Exception>(Channel.UNLIMITED)
                withObserver(api.artifacts, onFailure = { failures.trySend(it) }) {
                    assertEquals(403, (failures.receive() as ApiFailure.Http).status)
                    api.server.requireRequest("GET", "$path?favoritesSince=-1")
                    api.syncDecision = api.snapshot(hasTail = true)
                    invalidations.emit(Unit)
                    assertEquals(503, (failures.receive() as SignedTransferHttpException).status)
                    api.server.requireRequest("GET", "/archive")
                    assertEquals(2, api.server.requestCount)
                    assertEquals(0L, testScheduler.currentTime)
                }
            }
        }

    @Test
    fun losingAuthorizationDuringAReadKeepsThePreviousDirectory() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                service.installDirectory(photo) { true }
                val held = RequestBarrier()
                api.onPath(path) {
                    held.hold()
                    photo
                        .copy(throughSeq = 2, upserts = emptyList(), favorites = favorites)
                        .response()
                }
                var authorized = true
                val refresh = async { service.refreshDirectory("me", "org") { authorized } }
                held.run {
                    held.await()
                    authorized = false
                }
                assertFalse(refresh.await())
                assertEquals(id, service.page(ArtifactQuery(), null).items.single().id)
            }
        }

    @Test
    fun retiringTheWorkspaceCancelsTheReadAndPreservesTheCheckpoint() =
        runTest(dispatcher) {
            cache.write(serializer, photo)
            ArtifactsTestApi().use { api ->
                val held = RequestBarrier()
                api.onPath(path) {
                    held.hold()
                    photo
                        .copy(throughSeq = 2, upserts = emptyList(), favorites = favorites)
                        .response()
                }
                held.run {
                    withObserver(api.artifacts) {
                        published.receive()
                        held.await()
                        api.artifacts.closeDirectory()
                    }
                }
                assertTrue(
                    runCatching { api.artifacts.page(ArtifactQuery(), null) }.exceptionOrNull()
                        is IllegalStateException,
                )
                assertEquals(photo, cache.read(serializer))
            }
        }
}
