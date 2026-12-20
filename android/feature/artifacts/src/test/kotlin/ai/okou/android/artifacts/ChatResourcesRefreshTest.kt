package ai.okou.android.artifacts

import androidx.lifecycle.ViewModelStore
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun cachedSectionsKeepTheFreshnessDecisionOfTheirCurrentRead() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ArtifactsTestApi().use { api ->
                    var now = 1_000_000L
                    val model =
                        ArtifactCatalogModel(api.artifacts, wallMillis = { now }) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("artifactCatalog", model)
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
                    model.setActive(false)
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun relatedChatInvalidationsKeepTheActiveRoundAndRunOneFollowUp() =
        runTest(timeout = 15.seconds) {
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
                    ShadowSystemClock.advanceBy(Duration.ofMillis(300))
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
        }

    @Test
    fun changingConversationRetiresTheActiveAndPendingRelatedReads() =
        runTest(timeout = 15.seconds) {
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
        }

    @Test
    fun deniedRelatedReadDropsPendingDemandAndAllowsANewRefresh() =
        runTest(timeout = 15.seconds) {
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
        }

    @Test
    fun workflowResources403ClearsMemoryAndPersistedCacheWithoutFabricatingEmptySnapshot() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                ArtifactsTestApi().use { api ->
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

                            override suspend fun loadRelatedResources(threadId: String) = null

                            override suspend fun saveRelatedResources(
                                threadId: String,
                                data: ConfirmedRelatedChats?,
                            ) = Unit

                            override suspend fun loadWorkflowResources(threadId: String) =
                                storedWorkflows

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
                    val model =
                        ArtifactCatalogModel(api.artifacts, cache = cache) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    val owners = ViewModelStore().apply { put("artifactCatalog", model) }
                    try {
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
                    } finally {
                        owners.clear()
                        savedEvents.close()
                    }
                }
            } finally {
                Dispatchers.resetMain()
            }
        }

    @Test
    fun unauthorizedArtifactCatalogBlocksNewReadsAndIgnoresLateResponses() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ArtifactsTestApi().use { api ->
                    var authorized = true
                    val started = Channel<Unit>(1)
                    val released = Channel<Unit>(1)
                    val release = CountDownLatch(1)
                    var catalogRequests = 0
                    api.commandResponse = { request ->
                        if (request.requestUrl?.encodedPath == "/api/artifacts/catalog") {
                            catalogRequests++
                            started.trySend(Unit)
                            check(release.await(8, TimeUnit.SECONDS))
                            released.trySend(Unit)
                        }
                        null
                    }
                    try {
                        val model =
                            ArtifactCatalogModel(api.artifacts, authorized = { authorized }) {
                                throw AssertionError("Unexpected session failure", it)
                            }
                        owners.put("artifactCatalog", model)
                        val query = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
                        model.setActive(true, query)
                        started.receive()
                        authorized = false
                        release.countDown()
                        released.receive()
                        runCurrent()
                        assertNull(model.observeCatalog(query).value.page)
                        model.setActive(false)
                        model.setActive(true, query)
                        runCurrent()
                        assertEquals(1, catalogRequests)
                    } finally {
                        release.countDown()
                    }
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun unauthorizedArtifactCatalogStopsPaginatedReadAndBlocksSaveAndMediaRenewal() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ArtifactsTestApi().use { api ->
                    var authorized = true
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
                        val model =
                            ArtifactCatalogModel(api.artifacts, authorized = { authorized }) {
                                throw AssertionError("Unexpected session failure", it)
                            }
                        owners.put("artifactCatalog", model)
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
                        model.save("a1") { ByteArrayOutputStream() }
                        runCurrent()
                        assertNull(model.saveResult.value)
                        model.select("a1")
                        runCurrent()
                        assertNull(model.previewStore.renewMediaAccess("a1"))
                        assertEquals(0, artifactDetailRequests)
                    } finally {
                        releaseSecond.countDown()
                    }
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    private suspend fun TestScope.withResources(
        verify:
            suspend (
                ArtifactsTestApi,
                ArtifactCatalogModel,
                MutableSharedFlow<ArtifactCatalogChanges>,
            ) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            ArtifactsTestApi().use { api ->
                val changes = MutableSharedFlow<ArtifactCatalogChanges>()
                val model =
                    ArtifactCatalogModel(api.artifacts, catalogChanges = changes) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                val owners = ViewModelStore().apply { put("artifactCatalog", model) }
                try {
                    verify(api, model, changes)
                } finally {
                    owners.clear()
                }
            }
        } finally {
            Dispatchers.resetMain()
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
