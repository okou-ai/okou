package ai.okou.android.artifacts

import ai.okou.android.*
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ChatResourcesWorkflowInvalidationTest {
    private val chatA = ArtifactQuery(chatThreadId = TEST_CHAT_PERSONAL)
    private val chatB = ArtifactQuery(chatThreadId = TEST_CHAT_IN_PROJECT)

    @Test
    fun workflow403InChatBClearsChatAThroughReentryRetryExhaustionAndModelRecreation() {
        val cache = InMemoryResourcesCache()
        withArtifactCatalogModel(cache = cache) { api, model, owners ->
            api.onPath("/api/artifacts/catalog") { request ->
                val threadId = request.requestUrl?.queryParameter("chatThreadId") ?: "unknown"
                singleArtifactCatalogJson("art-$threadId").toJsonResponse()
            }
            api.onPath("/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children") {
                createdChatResponse(TEST_CHAT_IN_PROJECT, "Sibling chat")
            }
            api.onPath("/api/workflows") { workflowsJson(WORKFLOW_LAUNCH to "Launch") }

            model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_LAUNCH))
            model.relatedWorkflowIds(TEST_CHAT_IN_PROJECT, setOf(WORKFLOW_LAUNCH))
            model.setActive(true, chatA)
            val confirmedA = model.awaitSettledResources(chatA)
            assertEquals(listOf("Launch"), confirmedA.workflows.confirmed?.items?.map { it.title })
            assertEquals(listOf("art-$TEST_CHAT_PERSONAL"), confirmedA.page?.items?.map { it.id })
            assertEquals(
                listOf("Sibling chat"),
                confirmedA.relatedChats.confirmed?.rows()?.map { it.title },
            )
            assertEquals(1, cache.workflowWrites.size)
            assertEquals(listOf("Launch"), cache.storedWorkflows?.items?.map { it.title })

            val observedA = mutableListOf<ArtifactCatalogState>()
            val collectA =
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    model.observeCatalog(chatA).collect { observedA.add(it) }
                }
            try {
                api.onPath("/api/workflows") { MockResponse().setResponseCode(403) }
                model.query(chatB, debounce = false)
                val deniedB = model.observeCatalog(chatB).first { it.workflows.denied }
                assertNull(deniedB.workflows.confirmed)
                assertFalse(deniedB.workflows.failed)
                assertNull(cache.storedWorkflows)
                assertEquals(2, cache.workflowWrites.size)
                assertNull(cache.workflowWrites.last())

                // Mounted observer for chat A immediately loses the denied workflow while
                // preserving its unrelated artifact and related-chat sections.
                val inactiveA = observedA.last()
                assertTrue(inactiveA.workflows.denied)
                assertNull(inactiveA.workflows.confirmed)
                assertEquals(
                    listOf("art-$TEST_CHAT_PERSONAL"),
                    inactiveA.page?.items?.map { it.id },
                )
                assertEquals(
                    listOf("Sibling chat"),
                    inactiveA.relatedChats.confirmed?.rows()?.map { it.title },
                )

                val retryAttempts = AtomicInteger()
                api.onPath("/api/workflows") {
                    retryAttempts.incrementAndGet()
                    MockResponse().setResponseCode(503)
                }
                model.query(chatA, debounce = false)
                val failedA = model.observeCatalog(chatA).first { it.workflows.failed }
                assertFalse(failedA.workflows.checking)
                assertNull(failedA.workflows.confirmed)
                assertNull(failedA.workflows.refreshFailure)
                assertEquals(3, retryAttempts.get())
                assertEquals(listOf("art-$TEST_CHAT_PERSONAL"), failedA.page?.items?.map { it.id })
                assertEquals(
                    listOf("Sibling chat"),
                    failedA.relatedChats.confirmed?.rows()?.map { it.title },
                )
            } finally {
                collectA.cancel()
            }

            // Recreating the model with the same cache under 503 still keeps the row cleared.
            model.setActive(false)
            owners.close()
            val recreatedAttempts = AtomicInteger()
            api.onPath("/api/workflows") {
                recreatedAttempts.incrementAndGet()
                MockResponse().setResponseCode(503)
            }
            withRecreatedModel(api, cache) { recreated ->
                recreated.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_LAUNCH))
                recreated.setActive(true, chatA)
                val failedRecreated = recreated.observeCatalog(chatA).first { it.workflows.failed }
                assertFalse(failedRecreated.workflows.checking)
                assertNull(failedRecreated.workflows.confirmed)
                assertNull(failedRecreated.workflows.refreshFailure)
                assertEquals(3, recreatedAttempts.get())

                // A later successful workspace list restores access.
                api.onPath("/api/workflows") { workflowsJson(WORKFLOW_LAUNCH to "Launch") }
                recreated.setActive(false)
                recreated.setActive(true, chatA)
                val restored = recreated.awaitSettledResources(chatA)
                assertFalse(restored.workflows.failed)
                assertFalse(restored.workflows.denied)
                assertEquals(
                    listOf(WorkflowResource(WORKFLOW_LAUNCH, "Launch")),
                    restored.workflows.confirmed?.items,
                )
            }
        }
    }

    @Test
    fun olderInFlightReadAndDelayedCacheRestoreCannotRepublishRemovedWorkflowRows() {
        val cache = InMemoryResourcesCache()
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        withArtifactCatalogModel(catalogChanges = changes, cache = cache) { api, model, _ ->
            val startedOldRead = CompletableDeferred<Unit>()
            val oldReadReleased = Channel<Unit>(1)
            val releaseOldRead = CountDownLatch(1)
            val calls = AtomicInteger()
            api.onPath("/api/workflows") {
                when (calls.incrementAndGet()) {
                    1 -> workflowsJson(WORKFLOW_LAUNCH to "Launch")
                    2 -> {
                        startedOldRead.complete(Unit)
                        check(releaseOldRead.await(8, TimeUnit.SECONDS))
                        check(oldReadReleased.trySend(Unit).isSuccess)
                        workflowsJson(WORKFLOW_LAUNCH to "Launch")
                    }
                    else -> MockResponse().setResponseCode(403)
                }
            }
            try {
                releaseLatches(releaseOldRead) {
                    model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_LAUNCH))
                    model.relatedWorkflowIds(TEST_CHAT_IN_PROJECT, setOf(WORKFLOW_LAUNCH))
                    model.setActive(true, chatA)
                    model.awaitSettledResources(chatA)

                    // Start a second read on chat A and hold it while chat B receives 403.
                    changes.emit(ArtifactCatalogChange(workflowThreads = setOf(TEST_CHAT_PERSONAL)))
                    startedOldRead.await()
                    model.query(chatB, debounce = false)
                    val deniedB = model.observeCatalog(chatB).first { it.workflows.denied }
                    assertNull(deniedB.workflows.confirmed)
                    assertNull(cache.storedWorkflows)

                    // Releasing the older chat A 200 read must not republish the removed row.
                    releaseOldRead.countDown()
                    oldReadReleased.receive()
                    runCurrent()
                    assertTrue(model.observeCatalog(chatB).value.workflows.denied)
                    assertNull(model.observeCatalog(chatB).value.workflows.confirmed)
                    assertTrue(model.observeCatalog(chatA).value.workflows.denied)
                    assertNull(model.observeCatalog(chatA).value.workflows.confirmed)
                    assertNull(cache.storedWorkflows)
                }
            } finally {
                oldReadReleased.close()
            }
        }

        // A delayed cache restore returning stale data after workspace denial must not republish.
        val restoreStarted = CompletableDeferred<Unit>()
        val delayedRestore = CompletableDeferred<ConfirmedWorkflowResources?>()
        val delayedCache =
            InMemoryResourcesCache(
                onLoadWorkflows = {
                    withContext(NonCancellable) {
                        restoreStarted.complete(Unit)
                        delayedRestore.await()
                    }
                },
            )
        try {
            withArtifactCatalogModel(cache = delayedCache) { _, model, _ ->
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_LAUNCH))
                model.setActive(true, chatA)
                restoreStarted.await()

                model.evictDeniedCatalogs()
                delayedRestore.complete(
                    ConfirmedWorkflowResources(
                        listOf(WorkflowResource(WORKFLOW_LAUNCH, "Launch")),
                        1_000L,
                    ),
                )
                runCurrent()

                val state = model.observeCatalog(chatA).value
                assertEquals(ArtifactCatalogFailure.Denied, state.failedRead)
                assertNull(state.workflows.confirmed)
            }
        } finally {
            delayedRestore.complete(null)
        }
    }

    @Test
    fun leavingChatDuringWorkflow403PersistenceMarksDeniedAndFinishesCacheDelete() {
        val deleteStarted = CompletableDeferred<Unit>()
        val allowDelete = CompletableDeferred<Unit>()
        val cache =
            InMemoryResourcesCache(
                onSaveWorkflows = { data ->
                    if (data == null) {
                        deleteStarted.complete(Unit)
                        allowDelete.await()
                    }
                },
            )
        val changes = MutableSharedFlow<ArtifactCatalogChanges>()
        try {
            withArtifactCatalogModel(catalogChanges = changes, cache = cache) { api, model, _ ->
                api.onPath("/api/workflows") { workflowsJson(WORKFLOW_LAUNCH to "Launch") }
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_LAUNCH))
                model.setActive(true, chatA)
                model.awaitSettledResources(chatA)

                api.onPath("/api/workflows") { MockResponse().setResponseCode(403) }
                changes.emit(ArtifactCatalogChange(workflowThreads = setOf(TEST_CHAT_PERSONAL)))
                deleteStarted.await()

                // Leaving cancels workflowRefresh while 403 deletion is still in flight;
                // active state must report denied and the sibling delete must still finish.
                model.setActive(false)
                runCurrent()
                val stopped = model.observeCatalog(chatA).value.workflows
                assertTrue(stopped.denied)
                assertNull(stopped.confirmed)
                assertFalse(stopped.checking)

                allowDelete.complete(Unit)
                runCurrent()
                assertNull(cache.storedWorkflows)
                assertEquals(2, cache.workflowWrites.size)
                assertNull(cache.workflowWrites.last())
            }
        } finally {
            allowDelete.complete(Unit)
        }
    }

    @Test
    fun failedCatalogDeletionCannotRestoreDeniedResourcesAfterAnotherChatRecovers() {
        val cache =
            InMemoryResourcesCache(onDeleteArtifactCatalog = { throw IOException("disk full") })
        withArtifactCatalogModel(cache = cache) { api, model, owners ->
            val directory = model.directory().also { owners.put("directory", it) }
            val catalog = model.observeCatalog(chatA)
            api.onPath("/api/artifacts/catalog") {
                singleArtifactCatalogJson("old").toJsonResponse()
            }
            api.onPath("/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children") {
                createdChatResponse(TEST_CHAT_IN_PROJECT, "Sibling chat")
            }
            model.setActive(true, chatA)
            catalog.first { it.page != null && it.relatedChats.confirmed != null }
            runCurrent()
            assertNotNull(cache.loadRelatedResources(TEST_CHAT_PERSONAL))

            api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(403) }
            directory.setActive(true)
            catalog.first { it.failedRead == ArtifactCatalogFailure.Denied }
            runCurrent()
            assertNull(cache.loadRelatedResources(TEST_CHAT_PERSONAL))
            assertEquals(
                "old",
                cache.loadArtifactCatalog(TEST_CHAT_PERSONAL)?.page?.items?.single()?.id,
            )

            api.onPath("/api/artifacts/catalog") {
                singleArtifactCatalogJson("other").toJsonResponse()
            }
            model.query(chatB, debounce = false)
            model.observeCatalog(chatB).first { it.page != null }
            api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(503) }
            model.query(chatA, debounce = false)
            val failed = catalog.first { it.reading == null }
            assertNull(failed.page)
            assertEquals(ArtifactCatalogFailure.Initial, failed.failedRead)

            api.onPath("/api/artifacts/catalog") {
                singleArtifactCatalogJson("fresh").toJsonResponse()
            }
            model.pause()
            model.resume()
            val recovered = catalog.first { it.reading == null }
            assertEquals("fresh", recovered.page?.items?.single()?.id)

            model.visitOtherChats()
            assertNull(catalog.value.catalog)
            assertEquals(recovered.catalog, cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
            api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(503) }
            model.query(chatA, debounce = false)
            val offline = catalog.first { it.reading == null }
            assertNotNull(offline.refreshFailure)
            assertEquals(recovered.catalog, offline.catalog)
        }
    }

    @Test
    fun failedRelatedCacheDeletionKeepsOnlyTheUnavailableChatFromRestoringOldRows() {
        val cache =
            InMemoryResourcesCache(onDeleteRelatedResources = { throw IOException("disk full") })
        val unavailable = MutableStateFlow(setOf(TEST_CHAT_PERSONAL))
        withArtifactCatalogModel(cache = cache, unavailableThreads = unavailable) { api, model, _ ->
            val sibling = RelatedChatResource("sibling", "Sibling", "2026-01-02T00:00:00Z", true)
            val saved =
                ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(listOf(sibling), 1L))
            for (id in listOf(TEST_CHAT_PERSONAL, TEST_CHAT_IN_PROJECT)) {
                cache.saveRelatedResources(id, saved)
                for (path in listOf("children", "communications")) {
                    api.onPath("/api/chat-threads/$id/relations/$path") {
                        MockResponse().setResponseCode(503)
                    }
                }
            }
            runCurrent()
            assertEquals(
                ArtifactCatalogFailure.ChatUnavailable,
                model.observeCatalog(chatA).value.failedRead,
            )
            unavailable.value = emptySet()
            runCurrent()

            model.setActive(true, chatA)
            val lost =
                model.observeCatalog(chatA).first {
                    it.relatedChats.failure != null || it.relatedChats.refreshFailure != null
                }
            assertNull(lost.relatedChats.confirmed)
            assertEquals(RelatedChatReadFailure.Temporary, lost.relatedChats.failure)

            model.query(chatB, debounce = false)
            val retained =
                model.observeCatalog(chatB).first { it.relatedChats.refreshFailure != null }
            assertEquals(saved, retained.relatedChats.confirmed)
        }
    }

    @Test
    fun unavailableFavoriteCannotReturnFromDiskWhenInvalidatingItsChatPageFails() {
        val cache =
            InMemoryResourcesCache(
                onInvalidateArtifactCatalogs = { throw IOException("disk full") },
            )
        withArtifactCatalogModel(cache = cache) { api, chat, owners ->
            val id = "12345678-1234-4234-8234-123456789012"
            val old = ArtifactItem(id, "Old", ArtifactKind.File, 1L)
            val saved = ConfirmedArtifactCatalog(ArtifactPage(listOf(old), "next"), 1L)
            val other = saved.copy(page = ArtifactPage(listOf(old.copy(id = "other")), null))
            cache.saveArtifactCatalog(TEST_CHAT_PERSONAL, saved, null)
            cache.saveArtifactCatalog(TEST_CHAT_IN_PROJECT, other, null)
            api.onPath("/api/artifact-favorites") {
                """{"favorites":[{"artifactId":"$id","createdAt":"2026-01-02T00:00:00Z","artifact":null}],"nextCursor":null}"""
                    .toJsonResponse()
            }
            val directory = chat.directory().also { owners.put("directory", it) }
            val favorites = ArtifactQuery(ArtifactFilter.Favorites)
            directory.setActive(true, favorites)
            val listed = directory.observeCatalog(favorites).first { it.page != null }
            assertEquals(ArtifactKind.Unavailable, listed.page?.items?.single()?.kind)
            runCurrent()
            assertEquals(saved, cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))

            api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(503) }
            chat.setActive(true, chatA)
            val failed = chat.observeCatalog(chatA).first { it.reading == null }
            assertEquals(ArtifactCatalogFailure.Initial, failed.failedRead)
            assertNull(failed.page)

            chat.query(chatB, debounce = false)
            val retained = chat.observeCatalog(chatB).first { it.reading == null }
            assertEquals(other, retained.catalog)

            api.onPath("/api/artifacts/catalog") { singleArtifactCatalogJson(id).toJsonResponse() }
            chat.query(chatA, debounce = false)
            val fresh = chat.observeCatalog(chatA).first { it.reading == null }
            assertEquals("Artifact $id", fresh.page?.items?.single()?.title)
        }
    }

    @Test
    fun relatedDenialStaysScopedAndClearedOnReopenWhenDeletionFails() {
        val cache =
            InMemoryResourcesCache(onDeleteRelatedResources = { throw IOException("disk full") })
        withArtifactCatalogModel(cache = cache) { api, model, _ ->
            val sibling = RelatedChatResource("sibling", "Old", "2026-01-02T00:00:00Z", true)
            val saved =
                ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(listOf(sibling), 1L))
            cache.saveRelatedResources(TEST_CHAT_PERSONAL, saved)
            val path = "/api/chat-threads/$TEST_CHAT_PERSONAL/relations"
            api.onPath("$path/children") { MockResponse().setResponseCode(403) }
            api.onPath("/api/artifacts/catalog") {
                singleArtifactCatalogJson("file").toJsonResponse()
            }
            val catalog = model.observeCatalog(chatA)
            model.setActive(true, chatA)
            val denied = catalog.first {
                it.page != null && it.relatedChats.failure == RelatedChatReadFailure.AccessLost
            }
            assertNull(denied.relatedChats.confirmed)
            model.setActive(false)
            runCurrent()
            assertEquals(saved, cache.loadRelatedResources(TEST_CHAT_PERSONAL))

            api.onPath("$path/children") { MockResponse().setResponseCode(503) }
            api.onPath("$path/communications") { MockResponse().setResponseCode(503) }
            model.setActive(true, chatA)
            val reopened = catalog.first {
                it.relatedChats.failure == RelatedChatReadFailure.Temporary ||
                    it.relatedChats.refreshFailure != null
            }
            assertNull(reopened.relatedChats.confirmed)
            assertEquals("file", reopened.page?.items?.single()?.id)

            model.query(chatB, debounce = false)
            model.observeCatalog(chatB).first { it.relatedChats.confirmed != null }
            assertEquals(RelatedChatReadFailure.AccessLost, catalog.value.relatedChats.failure)

            api.onPath("$path/children") { createdChatResponse(TEST_CHAT_IN_PROJECT, "Fresh") }
            model.query(chatA, debounce = false)
            val partial = catalog.first { it.relatedChats.refreshFailure != null }
            assertEquals(RelatedChatReadFailure.AccessLost, partial.relatedChats.failure)
            assertNull(partial.relatedChats.confirmed)
            runCurrent()
            assertEquals(saved, cache.loadRelatedResources(TEST_CHAT_PERSONAL))

            api.onPath("$path/communications") { """{"items":[]}""".toJsonResponse() }
            model.pause()
            model.resume()
            val recovered = catalog.first { it.relatedChats.confirmed != null }
            assertEquals(
                listOf("Fresh"),
                recovered.relatedChats.confirmed?.rows()?.map { it.title },
            )

            model.visitOtherChats()
            assertNull(catalog.value.relatedChats.confirmed)
            assertEquals(
                recovered.relatedChats.confirmed,
                cache.loadRelatedResources(TEST_CHAT_PERSONAL),
            )
            api.onPath("$path/children") { MockResponse().setResponseCode(503) }
            api.onPath("$path/communications") { MockResponse().setResponseCode(503) }
            model.query(chatA, debounce = false)
            val offline = catalog.first {
                it.relatedChats.failure != null || it.relatedChats.refreshFailure != null
            }
            assertEquals(recovered.relatedChats.confirmed, offline.relatedChats.confirmed)
        }
    }

    @Test
    fun unavailableCommunicationPeerStaysExcludedAcrossEvictionFailureAndRecovery() =
        checkUnavailablePeerExclusion(fromCommunications = true)

    @Test
    fun unavailableChildPeerStaysExcludedAcrossEvictionFailureAndRecovery() =
        checkUnavailablePeerExclusion(fromCommunications = false)

    private fun checkUnavailablePeerExclusion(fromCommunications: Boolean) {
        val originId = TEST_CHAT_IN_PROJECT
        val eligibleId = "22222222-2222-4222-8222-222222222222"
        val path = "/api/chat-threads/$TEST_CHAT_PERSONAL/relations"
        val excludingPath = if (fromCommunications) "$path/communications" else "$path/children"
        val otherPath = if (fromCommunications) "$path/children" else "$path/communications"
        var loadHandler: suspend (ConfirmedRelatedChats?) -> ConfirmedRelatedChats? = { it }
        val cache =
            InMemoryResourcesCache(
                onLoadRelatedResources = { id, stored ->
                    if (id == TEST_CHAT_PERSONAL) loadHandler(stored) else stored
                },
            )
        withArtifactCatalogModel(cache = cache) { api, model, _ ->
            api.onPath(excludingPath) {
                relatedListResponse(fromCommunications, Triple(originId, "Origin", "unavailable"))
            }
            api.onPath(otherPath) {
                relatedListResponse(!fromCommunications, Triple(eligibleId, "Eligible", "idle"))
            }
            val catalog = model.observeCatalog(chatA)
            model.setActive(true, chatA)
            val initial = catalog.first {
                it.relatedChats.confirmed != null && !it.relatedChats.checking
            }
            assertTrue(initial.relatedChats.unavailable(originId))
            assertFalse(initial.relatedChats.unavailable(eligibleId))
            assertEquals(listOf(eligibleId), initial.relatedChats.rows().map { it.threadId })
            runCurrent()
            assertEquals(initial.relatedChats.confirmed, cache.peekRelated(TEST_CHAT_PERSONAL))

            model.visitOtherChats()
            assertNull(catalog.value.relatedChats.confirmed)
            assertTrue(catalog.value.relatedChats.unavailable(originId))
            assertFalse(catalog.value.relatedChats.unavailable(eligibleId))

            val restoreGate = SuspendGate()
            loadHandler = { stored ->
                restoreGate.hold()
                stored
            }
            completeOnExit(restoreGate.release) {
                model.query(chatA, debounce = false)
                restoreGate.started.await()
                assertNull(catalog.value.relatedChats.confirmed)
                assertTrue(catalog.value.relatedChats.unavailable(originId))
                assertFalse(catalog.value.relatedChats.unavailable(eligibleId))
                restoreGate.release.complete(Unit)
                val restored = catalog.first {
                    it.relatedChats.confirmed != null && !it.relatedChats.checking
                }
                assertTrue(restored.relatedChats.unavailable(originId))
                assertEquals(listOf(eligibleId), restored.relatedChats.rows().map { it.threadId })
                runCurrent()
                val persisted = cache.peekRelated(TEST_CHAT_PERSONAL)
                assertEquals(restored.relatedChats.confirmed, persisted)
            }
            val saved = checkNotNull(cache.peekRelated(TEST_CHAT_PERSONAL))

            loadHandler = { it }
            model.visitOtherChats()
            assertNull(catalog.value.relatedChats.confirmed)

            loadHandler = { throw IOException("disk read failed") }
            val readStarted = CompletableDeferred<Unit>()
            val releaseRead = CountDownLatch(1)
            api.onPath(excludingPath) {
                readStarted.complete(Unit)
                check(releaseRead.await(8, TimeUnit.SECONDS))
                MockResponse().setResponseCode(503)
            }
            api.onPath(otherPath) { MockResponse().setResponseCode(503) }
            releaseLatches(releaseRead) {
                model.query(chatA, debounce = false)
                readStarted.await()
                val inFlight = catalog.first { it.relatedChats.checking }
                assertNull(inFlight.relatedChats.confirmed)
                assertTrue(inFlight.relatedChats.unavailable(originId))
                releaseRead.countDown()
                val failed = catalog.first {
                    it.relatedChats.failure == RelatedChatReadFailure.Temporary
                }
                assertNull(failed.relatedChats.confirmed)
                assertTrue(failed.relatedChats.unavailable(originId))
                assertFalse(failed.relatedChats.unavailable(eligibleId))
            }

            // A partial refresh from the other list keeps the excluded peer hidden while keeping
            // unrelated eligible rows usable and preserving the persisted exclusion on disk.
            api.onPath(otherPath) {
                relatedListResponse(
                    !fromCommunications,
                    Triple(originId, "Origin", "idle"),
                    Triple(eligibleId, "Eligible", "idle"),
                )
            }
            api.onPath(excludingPath) { MockResponse().setResponseCode(503) }
            model.pause()
            model.resume()
            val partial = catalog.first {
                it.relatedChats.confirmed != null && !it.relatedChats.checking
            }
            assertNotNull(partial.relatedChats.refreshFailure)
            assertTrue(partial.relatedChats.unavailable(originId))
            assertEquals(listOf(eligibleId), partial.relatedChats.rows().map { it.threadId })
            runCurrent()
            assertEquals(saved, cache.peekRelated(TEST_CHAT_PERSONAL))

            api.onPath(excludingPath) { """{"items":[]}""".toJsonResponse() }
            model.pause()
            model.resume()
            val recovered = catalog.first {
                !it.relatedChats.checking && !it.relatedChats.unavailable(originId)
            }
            assertNull(recovered.relatedChats.failure)
            assertNull(recovered.relatedChats.refreshFailure)
            assertEquals(
                setOf(originId, eligibleId),
                recovered.relatedChats.rows().map { it.threadId }.toSet(),
            )
        }
    }

    @Test
    fun diskRestoredUnavailablePeerStaysExcludedAfterEviction() {
        val originId = TEST_CHAT_IN_PROJECT
        var failLoad = false
        val cache =
            InMemoryResourcesCache(
                onLoadRelatedResources = { id, stored ->
                    if (id == TEST_CHAT_PERSONAL && failLoad) throw IOException("disk read failed")
                    else stored
                },
            )
        withArtifactCatalogModel(cache = cache) { api, model, _ ->
            val excluded = RelatedChatResource(originId, "Origin", "2026-01-02T00:00:00Z", false)
            cache.saveRelatedResources(
                TEST_CHAT_PERSONAL,
                ConfirmedRelatedChats(
                    communicating = ConfirmedRelatedChatRead(listOf(excluded), 1L),
                ),
            )
            val path = "/api/chat-threads/$TEST_CHAT_PERSONAL/relations"
            api.onPath("$path/children") { MockResponse().setResponseCode(503) }
            api.onPath("$path/communications") { MockResponse().setResponseCode(503) }
            val catalog = model.observeCatalog(chatA)
            model.setActive(true, chatA)
            val restored = catalog.first {
                it.relatedChats.refreshFailure != null && !it.relatedChats.checking
            }
            assertTrue(restored.relatedChats.unavailable(originId))

            model.visitOtherChats()
            assertNull(catalog.value.relatedChats.confirmed)
            assertTrue(catalog.value.relatedChats.unavailable(originId))

            failLoad = true
            model.query(chatA, debounce = false)
            val failed = catalog.first {
                it.relatedChats.failure == RelatedChatReadFailure.Temporary
            }
            assertNull(failed.relatedChats.confirmed)
            assertTrue(failed.relatedChats.unavailable(originId))
        }
    }

    private suspend fun ArtifactCatalogModel.visitOtherChats() {
        // Fill both in-memory caches so reopening the original chat requires a disk read.
        repeat(8) { index ->
            val other = ArtifactQuery(chatThreadId = "10000000-1000-4000-8000-00000000000$index")
            query(other, debounce = false)
            observeCatalog(other).first {
                it.page != null && it.relatedChats.confirmed != null && !it.relatedChats.checking
            }
        }
    }

    @Test
    fun failedWriteAndAppendCannotRestoreAWithdrawnChatPrefix() = runTest {
        val failure = IOException("disk full")
        var failWrite = false
        val disk =
            InMemoryResourcesCache(
                onDeleteArtifactCatalog = { throw failure },
                onSaveArtifactCatalog = { if (failWrite) throw failure },
            )
        val cache = SessionArtifactCache(disk)
        val item = ArtifactItem("withdrawn", "Old", ArtifactKind.File, 1L)
        val old = ConfirmedArtifactCatalog(ArtifactPage(listOf(item), "next"), 1L)
        val fresh = ConfirmedArtifactCatalog(ArtifactPage(emptyList(), null), 2L)
        disk.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)
        assertSame(
            failure,
            runCatching { cache.deleteArtifactCatalog(TEST_CHAT_PERSONAL) }.exceptionOrNull(),
        )
        failWrite = true
        assertSame(
            failure,
            runCatching { cache.saveArtifactCatalog(TEST_CHAT_PERSONAL, fresh, null) }
                .exceptionOrNull(),
        )
        assertEquals(old, disk.loadArtifactCatalog(TEST_CHAT_PERSONAL))
        assertNull(cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
        failWrite = false
        cache.saveArtifactCatalog(
            TEST_CHAT_PERSONAL,
            old.copy(page = old.page.copy(nextCursor = null)),
            old,
        )
        assertNull(cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
        cache.saveArtifactCatalog(TEST_CHAT_PERSONAL, fresh, null)
        assertEquals(fresh, cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
    }

    @Test
    fun aRewrittenCatalogRecoversOnlyItsChatUntilTheFileIsRevokedAgain() = runTest {
        val failure = IOException("disk full")
        val disk = InMemoryResourcesCache(onInvalidateArtifactCatalogs = { throw failure })
        val cache = SessionArtifactCache(disk)
        val item = ArtifactItem("file", "Old", ArtifactKind.File, 1L)
        val old = ConfirmedArtifactCatalog(ArtifactPage(listOf(item), null), 1L)
        val fresh =
            ConfirmedArtifactCatalog(ArtifactPage(listOf(item.copy(title = "Fresh")), null), 2L)
        disk.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)
        disk.saveArtifactCatalog(TEST_CHAT_IN_PROJECT, old, null)
        suspend fun revoke(id: String) {
            assertSame(
                failure,
                runCatching { cache.invalidateArtifactCatalogs(setOf(id)) }.exceptionOrNull(),
            )
        }
        revoke(item.id)
        cache.saveArtifactCatalog(TEST_CHAT_PERSONAL, fresh, null)
        revoke("unrelated")
        assertEquals(fresh, cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
        assertNull(cache.loadArtifactCatalog(TEST_CHAT_IN_PROJECT))
        revoke(item.id)
        assertNull(cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
    }

    @Test
    fun evictDeniedCatalogsDeletesPersistedWorkflowsWhenArtifactCatalogDeletionFails() {
        for (failure in listOf(IOException("disk full"), CancellationException("owner retired"))) {
            val cache = InMemoryResourcesCache(onDeleteArtifactCatalog = { throw failure })
            withArtifactCatalogModel(cache = cache) { api, model, _ ->
                api.onPath("/api/workflows") { workflowsJson(WORKFLOW_LAUNCH to "Launch") }
                model.relatedWorkflowIds(TEST_CHAT_PERSONAL, setOf(WORKFLOW_LAUNCH))
                model.setActive(true, chatA)
                model.awaitSettledResources(chatA)
                assertNotNull(cache.storedWorkflows)

                model.evictDeniedCatalogs()
                runCurrent()
                assertNull(cache.storedWorkflows)
                assertEquals(2, cache.workflowWrites.size)
                assertNull(cache.workflowWrites.last())
            }
        }
    }

    @Test
    fun queuedWithdrawalAndSplitDeletionSurviveModelRetirementWhileOrdinaryWorkCancels() {
        val item = ArtifactItem("old", "Old", ArtifactKind.File, 1L)
        val old = ConfirmedArtifactCatalog(ArtifactPage(listOf(item), null), 1L)
        val sibling = RelatedChatResource("sibling", "Sibling", "2026-01-02T00:00:00Z", true)
        val savedRelated =
            ConfirmedRelatedChats(created = ConfirmedRelatedChatRead(listOf(sibling), 1L))
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val saveCancelled = CompletableDeferred<Unit>()
        val cache =
            InMemoryResourcesCache(
                onSaveArtifactCatalog = { threadId ->
                    if (threadId == TEST_CHAT_IN_PROJECT) {
                        saveStarted.complete(Unit)
                        try {
                            releaseSave.await()
                        } catch (cancelled: CancellationException) {
                            saveCancelled.complete(Unit)
                            throw cancelled
                        }
                    }
                },
            )
        val unavailable = MutableStateFlow(emptySet<String>())
        try {
            withArtifactCatalogModel(cache = cache, unavailableThreads = unavailable) {
                api,
                model,
                owners ->
                cache.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)
                cache.saveRelatedResources(TEST_CHAT_PERSONAL, savedRelated)
                api.onPath("/api/artifacts/catalog") {
                    singleArtifactCatalogJson("busy").toJsonResponse()
                }
                model.setActive(true, chatB)
                saveStarted.await()

                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                owners.close()
                saveCancelled.await()

                api.onPath("/api/artifacts/catalog") { MockResponse().setResponseCode(503) }
                api.onPath("/api/chat-threads/$TEST_CHAT_PERSONAL/relations/children") {
                    MockResponse().setResponseCode(503)
                }
                api.onPath("/api/chat-threads/$TEST_CHAT_PERSONAL/relations/communications") {
                    MockResponse().setResponseCode(503)
                }
                withRecreatedModel(api, cache) { recreated ->
                    recreated.setActive(true, chatA)
                    val failed =
                        recreated.observeCatalog(chatA).first {
                            it.failedRead == ArtifactCatalogFailure.Initial &&
                                it.relatedChats.failure == RelatedChatReadFailure.Temporary
                        }
                    assertNull(failed.page)
                    assertNull(failed.relatedChats.confirmed)
                }
            }
        } finally {
            releaseSave.complete(Unit)
        }

        val deleteStarted = CompletableDeferred<Unit>()
        val releaseDelete = CompletableDeferred<Unit>()
        val splitCache =
            InMemoryResourcesCache(
                onDeleteArtifactCatalog = { threadId ->
                    if (threadId == TEST_CHAT_PERSONAL) {
                        deleteStarted.complete(Unit)
                        releaseDelete.await()
                    }
                },
            )
        val splitUnavailable = MutableStateFlow(emptySet<String>())
        try {
            withArtifactCatalogModel(cache = splitCache, unavailableThreads = splitUnavailable) {
                _,
                model,
                owners ->
                splitCache.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)
                splitCache.saveRelatedResources(TEST_CHAT_PERSONAL, savedRelated)
                runCurrent()
                splitUnavailable.value = setOf(TEST_CHAT_PERSONAL)
                deleteStarted.await()

                owners.clear()
                releaseDelete.complete(Unit)
                owners.close()
                assertNull(splitCache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
                assertNull(splitCache.loadRelatedResources(TEST_CHAT_PERSONAL))

                // Post-clear eviction on the retired model cannot remove a replacement.
                splitCache.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)
                model.evictDeniedCatalogs()
                model.invalidateArtifacts(setOf(item.id))
                runCurrent()
                assertEquals(old, splitCache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
            }
        } finally {
            releaseDelete.complete(Unit)
        }
    }

    @Test
    fun withdrawalCancelsSameChatSaveAndPreservesOverlappingSessionRemovals() {
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val saveCancelled = CompletableDeferred<Unit>()
        val cache =
            InMemoryResourcesCache(
                onSaveArtifactCatalog = { threadId ->
                    if (threadId == TEST_CHAT_PERSONAL) {
                        saveStarted.complete(Unit)
                        try {
                            releaseSave.await()
                        } catch (cancelled: CancellationException) {
                            saveCancelled.complete(Unit)
                            throw cancelled
                        }
                    }
                },
            )
        val unavailable = MutableStateFlow(emptySet<String>())
        try {
            withArtifactCatalogModel(cache = cache, unavailableThreads = unavailable) {
                api,
                model,
                _ ->
                api.onPath("/api/artifacts/catalog") {
                    singleArtifactCatalogJson("stale").toJsonResponse()
                }
                model.setActive(true, chatA)
                saveStarted.await()

                unavailable.value = setOf(TEST_CHAT_PERSONAL)
                runCurrent()
                saveCancelled.await()
                releaseSave.complete(Unit)
                runCurrent()
                assertNull(cache.loadArtifactCatalog(TEST_CHAT_PERSONAL))
            }
        } finally {
            releaseSave.complete(Unit)
        }

        runTest {
            val firstDeleteStarted = CompletableDeferred<Unit>()
            val releaseFirstDelete = CompletableDeferred<Unit>()
            var deleteCalls = 0
            val firstInvalidateStarted = CompletableDeferred<Unit>()
            val releaseFirstInvalidate = CompletableDeferred<Unit>()
            var invalidateCalls = 0
            val disk =
                InMemoryResourcesCache(
                    onDeleteArtifactCatalog = {
                        if (++deleteCalls == 1) {
                            firstDeleteStarted.complete(Unit)
                            releaseFirstDelete.await()
                        } else {
                            throw IOException("disk full")
                        }
                    },
                    onInvalidateArtifactCatalogs = {
                        if (++invalidateCalls == 1) {
                            firstInvalidateStarted.complete(Unit)
                            releaseFirstInvalidate.await()
                        } else {
                            throw IOException("disk full")
                        }
                    },
                )
            val session = SessionArtifactCache(disk)
            val item = ArtifactItem("file", "Old", ArtifactKind.File, 1L)
            val old = ConfirmedArtifactCatalog(ArtifactPage(listOf(item), null), 1L)
            disk.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)

            try {
                val firstDelete = launch { session.deleteArtifactCatalog(TEST_CHAT_PERSONAL) }
                firstDeleteStarted.await()
                assertTrue(
                    runCatching { session.deleteArtifactCatalog(TEST_CHAT_PERSONAL) }.isFailure,
                )
                releaseFirstDelete.complete(Unit)
                firstDelete.join()
                disk.saveArtifactCatalog(TEST_CHAT_PERSONAL, old, null)
                assertNull(session.loadArtifactCatalog(TEST_CHAT_PERSONAL))

                val firstInvalidate = launch {
                    session.invalidateArtifactCatalogs(setOf(item.id))
                }
                firstInvalidateStarted.await()
                assertTrue(
                    runCatching { session.invalidateArtifactCatalogs(setOf(item.id)) }.isFailure,
                )
                releaseFirstInvalidate.complete(Unit)
                firstInvalidate.join()
                disk.saveArtifactCatalog(TEST_CHAT_IN_PROJECT, old, null)
                assertNull(session.loadArtifactCatalog(TEST_CHAT_IN_PROJECT))
            } finally {
                releaseFirstDelete.complete(Unit)
                releaseFirstInvalidate.complete(Unit)
            }
        }
    }

    private suspend fun TestScope.withRecreatedModel(
        api: ArtifactsTestApi,
        cache: ArtifactCatalogCache,
        block: suspend TestScope.(ArtifactCatalogModel) -> Unit,
    ) {
        val owners = ArtifactCatalogOwners()
        val recreated =
            ArtifactCatalogModel(
                service = api.artifacts,
                cache = cache,
                sessionFailure = { throw AssertionError("Unexpected session failure", it) },
            )
        owners.put("recreated", recreated)
        try {
            block(recreated)
        } finally {
            try {
                recreated.setActive(false)
            } finally {
                owners.close()
            }
        }
    }

    private suspend fun ArtifactCatalogModel.awaitSettledResources(query: ArtifactQuery) =
        observeCatalog(query).first {
            it.page != null &&
                it.reading == null &&
                it.relatedChats.confirmed != null &&
                !it.relatedChats.checking &&
                it.workflows.confirmed != null &&
                !it.workflows.checking
        }
}

private const val WORKFLOW_LAUNCH = "wf-launch"

private fun workflowsJson(vararg rows: Pair<String, String>): MockResponse =
    rows
        .joinToString(prefix = "[", postfix = "]") { (id, title) ->
            """{"id":"$id","name":"$id","displayName":"$title"}"""
        }
        .toJsonResponse()

private fun createdChatResponse(threadId: String, title: String): MockResponse =
    """{"items":[{"threadId":"$threadId","title":"$title","createdAt":"2026-01-02T00:00:00Z","status":"idle"}]}"""
        .toJsonResponse()

private fun relatedListResponse(
    communicating: Boolean,
    vararg rows: Triple<String, String, String>,
): MockResponse {
    val dateField = if (communicating) "lastMessageAt" else "createdAt"
    val items =
        rows.joinToString(",") { (threadId, title, status) ->
            """{"threadId":"$threadId","title":"$title","$dateField":"2026-01-02T00:00:00Z","status":"$status"}"""
        }
    return """{"items":[$items]}""".toJsonResponse()
}

private typealias RelatedLoadHook =
    suspend (String, ConfirmedRelatedChats?) -> ConfirmedRelatedChats?

private class InMemoryResourcesCache(
    private val onLoadWorkflows: (suspend () -> ConfirmedWorkflowResources?)? = null,
    private val onSaveWorkflows: (suspend (ConfirmedWorkflowResources?) -> Unit)? = null,
    private val onDeleteArtifactCatalog: (suspend (String?) -> Unit)? = null,
    private val onSaveArtifactCatalog: (suspend (String) -> Unit)? = null,
    private val onLoadRelatedResources: RelatedLoadHook? = null,
    private val onDeleteRelatedResources: (suspend (String?) -> Unit)? = null,
    private val onInvalidateArtifactCatalogs: (suspend (Set<String>) -> Unit)? = null,
) : ArtifactCatalogCache {
    private val catalogs = mutableMapOf<String, ConfirmedArtifactCatalog>()
    private val related = mutableMapOf<String, ConfirmedRelatedChats>()
    var storedWorkflows: ConfirmedWorkflowResources? = null
        private set

    val workflowWrites = mutableListOf<ConfirmedWorkflowResources?>()

    fun peekRelated(threadId: String): ConfirmedRelatedChats? = related[threadId]

    override suspend fun loadArtifactCatalog(threadId: String) = catalogs[threadId]

    override suspend fun saveArtifactCatalog(
        threadId: String,
        snapshot: ConfirmedArtifactCatalog,
        appendedTo: ConfirmedArtifactCatalog?,
    ) {
        onSaveArtifactCatalog?.invoke(threadId)
        catalogs[threadId] = snapshot
    }

    override suspend fun deleteArtifactCatalog(threadId: String?) {
        onDeleteArtifactCatalog?.invoke(threadId)
        if (threadId == null) catalogs.clear() else catalogs.remove(threadId)
    }

    override suspend fun invalidateArtifactCatalogs(ids: Set<String>) {
        onInvalidateArtifactCatalogs?.invoke(ids)
        catalogs.entries.removeAll { (_, catalog) -> catalog.page.items.any { it.id in ids } }
    }

    override suspend fun loadRelatedResources(threadId: String): ConfirmedRelatedChats? {
        val stored = related[threadId]
        return if (onLoadRelatedResources != null) onLoadRelatedResources.invoke(threadId, stored)
        else stored
    }

    override suspend fun saveRelatedResources(threadId: String, data: ConfirmedRelatedChats) {
        related[threadId] = data
    }

    override suspend fun loadWorkflowResources(): ConfirmedWorkflowResources? =
        onLoadWorkflows?.invoke() ?: storedWorkflows

    override suspend fun saveWorkflowResources(data: ConfirmedWorkflowResources?) {
        onSaveWorkflows?.invoke(data)
        storedWorkflows = data
        workflowWrites += data
    }

    override suspend fun deleteRelatedResources(threadId: String?) {
        onDeleteRelatedResources?.invoke(threadId)
        if (threadId == null) related.clear() else related.remove(threadId)
    }
}
