package ai.okou.android.artifacts

import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.chat.ChatChanges
import ai.okou.android.jsonResponse
import androidx.lifecycle.ViewModelStore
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
@Config(sdk = [35], application = TestOkouApplication::class)
class ChatResourcesRefreshTest {
    @Test
    fun cachedSectionsKeepTheFreshnessDecisionOfTheirCurrentRead() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    var now = 1_000_000L
                    val model =
                        ArtifactCatalogModel(api.service.artifacts, wallMillis = { now }) {
                            throw AssertionError("Unexpected session failure", it)
                        }
                    owners.put("artifactCatalog", model)
                    val query = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    model.relatedWorkflowIds(CHAT_PERSONAL, setOf("referenced-workflow"))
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
                                "/api/chat-threads/$CHAT_PERSONAL/relations/children",
                                "/api/chat-threads/$CHAT_PERSONAL/relations/communications",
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
                val paths = relationPaths(CHAT_PERSONAL)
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
                        if (firstRound || path.endsWith("/children")) jsonResponse(EmptyRelations)
                        else jsonResponse(UpdatedCommunications)
                    } else null
                }
                try {
                    val query = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val catalog = model.observeCatalog(query)
                    model.setActive(true, query)
                    started.awaitPaths(paths)
                    val originalStart = checkNotNull(catalog.value.relatedChats.readStart)
                    ShadowSystemClock.advanceBy(Duration.ofMillis(300))
                    repeat(3) {
                        changes.emit(ChatChanges(list = true))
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
                val originalPaths = relationPaths(CHAT_PERSONAL)
                val newPaths = relationPaths(CHAT_IN_PROJECT)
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
                            if (path.endsWith("/children")) jsonResponse(EmptyRelations)
                            else jsonResponse(UpdatedCommunications)
                        }
                        in newPaths -> {
                            check(started.trySend(checkNotNull(path)).isSuccess)
                            jsonResponse(EmptyRelations)
                        }
                        else -> null
                    }
                }
                try {
                    model.setActive(true, ArtifactQuery(chatThreadId = CHAT_PERSONAL))
                    started.awaitPaths(originalPaths)
                    changes.emit(ChatChanges(messageThreads = setOf(CHAT_PERSONAL)))
                    runCurrent()

                    val next = ArtifactQuery(chatThreadId = CHAT_IN_PROJECT)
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
                val paths = relationPaths(CHAT_PERSONAL)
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
                        } else jsonResponse(EmptyRelations)
                    } else null
                }
                try {
                    val query = ArtifactQuery(chatThreadId = CHAT_PERSONAL)
                    val catalog = model.observeCatalog(query)
                    model.setActive(true, query)
                    started.awaitPaths(paths)
                    changes.emit(ChatChanges(list = true))
                    runCurrent()

                    releaseDenial.countDown()
                    val denied = catalog.first {
                        it.relatedChats.failure == RelatedChatReadFailure.AccessLost
                    }
                    assertNull(denied.relatedChats.confirmed)
                    runCurrent()
                    assertEquals(denied.relatedChats, catalog.value.relatedChats)
                    assertTrue(started.tryReceive().isFailure)

                    changes.emit(ChatChanges(list = true))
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

    private suspend fun TestScope.withResources(
        verify:
            suspend (
                ChatListApiFixture,
                ArtifactCatalogModel,
                MutableSharedFlow<ChatChanges>,
            ) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            ChatListApiFixture().use { api ->
                val changes = MutableSharedFlow<ChatChanges>()
                val model =
                    ArtifactCatalogModel(api.service.artifacts, catalogChanges = changes) {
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
    """{"items":[{"threadId":"$CHAT_IN_PROJECT","title":"Updated related chat","status":"idle","sentCount":1,"receivedCount":1,"lastMessageAt":"2026-01-02T00:00:00Z"}]}"""
