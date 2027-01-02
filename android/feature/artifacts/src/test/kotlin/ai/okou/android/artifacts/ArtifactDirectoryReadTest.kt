package ai.okou.android.artifacts

import ai.okou.android.RequestBarrier
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.OkouJson
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2
import ai.okou.android.api.generated.artifacts.ArtifactCatalogArtifactsItemVariant2Kind
import ai.okou.android.api.generated.artifacts.ArtifactSyncPage
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavorites
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageFavoritesUpsertsItem
import ai.okou.android.api.generated.artifacts.ArtifactSyncPageUpsertsItem
import ai.okou.android.cache.AuthorizedSnapshotFile
import ai.okou.android.cache.WorkspaceSnapshot
import ai.okou.android.requireRequest
import ai.okou.android.toJsonResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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
    private val checkpoint = ArtifactCheckpoint("me", "org", 1, photo.upserts)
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
    fun coldListsAndMentionsWaitForOneCompleteSync() =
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
                api.onPath(path) { request ->
                    if (request.requestUrl?.queryParameter("since") == null) {
                        photo.copy(more = true, favorites = favorites).response()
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
                    assertEquals(2, api.server.requestCount)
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
                    service.installDirectory(checkpoint.copy(favorites = prior)) { true }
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
                service.installDirectory(checkpoint.copy(favorites = favorites)) { true }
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
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=-1")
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
                        assertEquals(false, service.localFavorites?.contains(id))
                        assertTrue(service.page(query, null).items.isEmpty())
                        assertEquals(baseline, cache.read(serializer))
                        service.setFavorite(id, false)
                        api.syncDecision =
                            ArtifactSyncDecision(artifactsCurrent = true, favoritesCurrent = true)
                        api.onPath(path) {
                            followUp.hold()
                            delta
                                .copy(
                                    favorites =
                                        relations.copy(
                                            throughSeq = 3,
                                            upserts = listOf(shared),
                                            deletes = listOf(id),
                                        ),
                                )
                                .response()
                        }
                    }
                    followUp.run {
                        followUp.await()
                        assertEquals(false, service.localFavorites?.contains(id))
                        assertTrue(service.page(query, null).items.isEmpty())
                        assertEquals(baseline, cache.read(serializer))
                    }
                    published.receive()
                    assertTrue(service.page(query, null).items.isEmpty())
                    assertEquals(false, service.localFavorites?.contains(id))
                    val saved = favorites.copy(throughSeq = 3, upserts = listOf(shared))
                    assertEquals(photo.copy(favorites = saved), cache.read(serializer))
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=0")
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=1")
                    api.server.requireRequest("DELETE", "/api/artifact-favorites/$id")
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=0")
                    assertEquals(4, api.server.requestCount)
                }
            }
        }

    @Test
    fun confirmedDeleteRetiresMentionsAndSurvivesAnOlderReadAndFailedSync() =
        runTest(dispatcher) {
            val saved = favorites.copy(throughSeq = 2, upserts = listOf(star(id), star(otherId)))
            val both =
                photo.copy(upserts = photo.upserts + fileRow(otherId, "Notes"), favorites = saved)
            cache.write(serializer, both)
            val context = ArtifactMentionContext(setOf(TEST_CHAT_PERSONAL))
            suspend fun assertOnlyNotes(service: ArtifactService) {
                for (query in
                    listOf(
                        ArtifactQuery(),
                        ArtifactQuery(ArtifactFilter.Favorites),
                        ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL),
                    )) {
                    assertEquals(listOf(otherId), service.page(query, null).items.map { it.id })
                }
                assertTrue(service.page(ArtifactQuery(keyword = "Pho"), null).items.isEmpty())
                assertEquals(otherId, service.mentionCandidates("") { context }.single().id)
                assertEquals(1L to 2L, service.cachedDirectoryCursors("me", "org", cache))
                assertEquals(saved, cache.read(serializer)?.favorites)
            }
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val failure = CompletableDeferred<Exception>()
                val old = RequestBarrier()
                api.onPath(path) {
                    old.hold()
                    both.response()
                }
                api.onPath("/api/artifacts/catalog/$id") { """{"deleted":true}""".toJsonResponse() }
                withObserver(service, onFailure = { failure.complete(it) }) {
                    published.receive()
                    old.run {
                        old.await()
                        val before = service.mentionCandidates("") { context }.associateBy { it.id }
                        val change =
                            async(start = CoroutineStart.UNDISPATCHED) {
                                service.mentionInvalidations.first()
                            }
                        api.onPath(path) { MockResponse().setResponseCode(503) }
                        val lookup = RequestBarrier()
                        val pending = async {
                            service.mentionCandidates("Photo") {
                                lookup.hold()
                                context
                            }
                        }
                        lookup.run {
                            lookup.await()
                            service.delete(id)
                        }
                        assertTrue(pending.await().isEmpty())
                        change.await()
                        assertFalse(service.isCurrentMention(before.getValue(id)))
                        assertTrue(service.isCurrentMention(before.getValue(otherId)))
                        assertOnlyNotes(service)
                    }
                    assertEquals(503, (failure.await() as ApiFailure.Http).status)
                    assertOnlyNotes(service)
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=2")
                    api.server.requireRequest("DELETE", "/api/artifacts/catalog/$id")
                    repeat(api.server.requestCount - 2) {
                        api.server.requireRequest("GET", "$path?since=1&favoritesSince=2")
                    }
                }
            }
            foreground.value = false
            ArtifactsTestApi().use { api ->
                withObserver(api.artifacts) {
                    published.receive()
                    assertOnlyNotes(api.artifacts)
                    assertEquals(0, api.server.requestCount)
                }
            }
        }

    private fun star(artifactId: String) =
        ArtifactSyncPageFavoritesUpsertsItem(artifactId, "2026-12-01T00:00:00.000000Z")

    @Test
    fun confirmedFavoritesRestoreWithoutInventedTimesAndReconcileInServerOrder() =
        runTest(dispatcher) {
            val query = ArtifactQuery(ArtifactFilter.Favorites)
            val saved = favorites.copy(throughSeq = 1, upserts = listOf(star(otherId)))
            val both =
                photo.copy(upserts = photo.upserts + fileRow(otherId, "Notes"), favorites = saved)
            cache.write(serializer, both)
            foreground.value = false
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                api.onPath("/api/artifact-favorites") {
                    """{"artifactId":"$id","favorited":true}""".toJsonResponse()
                }
                withObserver(service) {
                    published.receive()
                    service.setFavorite(id, true)
                    val first = service.page(query, null, 1)
                    assertEquals(id, first.items.single().id)
                    assertNull(first.items.single().favoritedAt)
                    assertNull(first.items.single().isOwner)
                    assertEquals(otherId, service.page(query, first.nextCursor).items.single().id)
                    assertEquals(1L to 1L, service.cachedDirectoryCursors("me", "org", cache))
                }
            }
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                val time = "2026-11-30T23:59:59.999999Z"
                api.onPath(path) {
                    photo
                        .copy(
                            reset = false,
                            upserts = emptyList(),
                            favorites =
                                favorites.copy(
                                    reset = false,
                                    throughSeq = 2,
                                    upserts =
                                        listOf(ArtifactSyncPageFavoritesUpsertsItem(id, time)),
                                ),
                        )
                        .response()
                }
                api.onPath("/api/artifact-favorites/$id") {
                    """{"artifactId":"$id","favorited":false}""".toJsonResponse()
                }
                withObserver(service) {
                    published.receive()
                    assertEquals(listOf(id, otherId), service.page(query, null).items.map { it.id })
                    foreground.value = true
                    published.receive()
                    val fresh = service.page(query, null).items
                    assertEquals(listOf(otherId, id), fresh.map { it.id })
                    assertEquals(parseArtifactTimestamp(time), fresh.last().favoritedAt)
                    foreground.value = false
                    service.setFavorite(id, false)
                    assertEquals(otherId, service.page(query, null).items.single().id)
                    assertEquals(
                        id,
                        service.page(ArtifactQuery(keyword = "Photo"), null).items.single().id,
                    )
                    assertEquals(saved.copy(throughSeq = 2), cache.read(serializer)?.favorites)
                    api.server.requireRequest("GET", "$path?since=1&favoritesSince=1")
                    api.server.requireRequest("DELETE", "/api/artifact-favorites/$id")
                }
            }
        }

    @Test
    fun rejectedAndMismatchedReceiptsLeaveTheConfirmedDirectoryUntouched() =
        runTest(dispatcher) {
            foreground.value = false
            val baseline = photo.copy(favorites = favorites)
            cache.write(serializer, baseline)
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                api.onPath("/api/artifacts/catalog/$id") { MockResponse().setResponseCode(403) }
                api.onPath("/api/artifact-favorites") {
                    """{"artifactId":"$otherId","favorited":true}""".toJsonResponse()
                }
                withObserver(service) {
                    published.receive()
                    expectFailure<ApiFailure.Http> { service.delete(id) }
                    expectFailure<ApiFailure.IncompatibleResponse> { service.setFavorite(id, true) }
                    assertEquals(id, service.page(ArtifactQuery(), null).items.single().id)
                    assertTrue(checkNotNull(service.localFavorites).isEmpty())
                    assertEquals(baseline, cache.read(serializer))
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
                api.onPath(path) { MockResponse().setResponseCode(503) }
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
    fun losingAuthorizationDuringAReadKeepsThePreviousDirectory() =
        runTest(dispatcher) {
            ArtifactsTestApi().use { api ->
                val service = api.artifacts
                service.installDirectory(checkpoint) { true }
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
