package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
                    model.awaitConfirmedResources()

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

                            val held = model.state.value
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
                        val confirmed = model.awaitConfirmedResources()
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

    private suspend fun ArtifactCatalogModel.awaitConfirmedResources() = state.first {
        it.page != null &&
            it.reading == null &&
            it.relatedChats.confirmed != null &&
            !it.relatedChats.checking &&
            it.workflows.confirmed != null &&
            !it.workflows.checking
    }
}
