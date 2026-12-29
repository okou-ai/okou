package ai.okou.android.artifacts

import ai.okou.android.LatchGate
import ai.okou.android.releaseLatches
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactLinkEvictionTest {
    private val siteId = "10000000-1000-4000-8000-000000000122"
    private val artifactId = "10000000-1000-4000-8000-000000000123"
    private val address = "https://launch.example.com/"

    @Test
    fun confirmedSaveUpdatesTheCatalogAfterTheSavingFavoriteIsEvicted() = runTest {
        val (favorite, catalog) =
            evictDuringSave(sitePolicy(artifactId, "public", "viewer", address))
        assertEquals(ArtifactAudience.PUBLIC, catalog.usable?.audience)
        assertEquals(ArtifactLinkState(), favorite)
    }

    @Test
    fun lostResponseBlocksTheCatalogAfterTheSavingFavoriteIsEvicted() = runTest {
        val (favorite, catalog) =
            evictDuringSave(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        assertNull(catalog.usable)
        assertTrue(catalog.accessUnconfirmed)
        assertEquals(ArtifactLinkState(), favorite)
    }

    @Test
    fun evictionDuringRolePrecheckDiscardsThePendingRoleChange() = runTest {
        val patches = AtomicInteger()
        val (favorite, catalog) =
            evictDuringSave(ArtifactAudience.PUBLIC) { api, writer, gate ->
                api.onVisibility(artifactId) { request ->
                    if (request.method == "PATCH") {
                        patches.incrementAndGet()
                        sitePolicy(artifactId, "public", "editor", address)
                    } else {
                        gate.hold(5)
                        sitePolicy(artifactId, "public", "viewer", address)
                    }
                }
                writer.selectRole(ArtifactAudienceRole.EDITOR)
            }
        assertEquals(0, patches.get())
        assertEquals(ArtifactAudienceRole.VIEWER, catalog.usable?.audienceRole)
        assertEquals(ArtifactLinkState(), favorite)
    }

    @Test
    fun rateLimitedSaveIsNotRetriedAfterEviction() = runTest {
        val patches = AtomicInteger()
        val (favorite, catalog) =
            evictDuringSave(ArtifactAudience.PRIVATE) { api, writer, gate ->
                api.onVisibility(artifactId) { request ->
                    if (request.method != "PATCH")
                        sitePolicy(artifactId, "private", "viewer", address)
                    else if (patches.incrementAndGet() == 1) {
                        gate.hold(5)
                        MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                    } else sitePolicy(artifactId, "public", "viewer", address)
                }
                writer.select(ArtifactAudience.PUBLIC)
            }
        assertEquals(1, patches.get())
        assertEquals(ArtifactAudience.PRIVATE, catalog.usable?.audience)
        assertEquals(ArtifactLinkState(), favorite)
    }

    private suspend fun TestScope.evictDuringSave(response: MockResponse) =
        evictDuringSave(ArtifactAudience.PRIVATE) { api, writer, gate ->
            api.onVisibility(artifactId) { request ->
                if (request.method == "PATCH") {
                    gate.hold(5)
                    response
                } else sitePolicy(artifactId, "private", "viewer", address)
            }
            writer.select(ArtifactAudience.PUBLIC)
        }

    private suspend fun TestScope.evictDuringSave(
        initial: ArtifactAudience,
        prepare: (ArtifactsTestApi, ArtifactLinkEditor, LatchGate) -> Unit,
    ): Pair<ArtifactLinkState, ArtifactLinkState> =
        ArtifactsTestApi().use { api ->
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onVisibility(artifactId) {
                sitePolicy(artifactId, initial.name.lowercase(), "viewer", address)
            }
            // Wait for the write to finish even when its editor no longer reports a busy state.
            val (favorite, catalog) =
                coroutineScope {
                    val cache = ArtifactLinkCache(api.artifacts.links, this, {})
                    val source = ArtifactLinkSource.SiteAlias("fixture", siteId, artifactId)
                    val writer = cache.editor(source)
                    val peer =
                        cache.editor(
                            ArtifactLinkSource.Website(
                                "https://fixture.okou.app/".toHttpUrl(),
                                siteId,
                                artifactId = artifactId,
                            ),
                        )
                    for (editor in listOf(writer, peer)) {
                        editor.refresh()
                        val ready = editor.state.first { it.phase != ArtifactLinkPhase.Loading }
                        assertEquals(initial, ready.usable?.audience)
                    }
                    releaseLatches(gate.release) {
                        prepare(api, writer, gate)
                        writer.save(writer.state.value)
                        testScheduler.runCurrent()
                        assertTrue(gate.started.await(5, TimeUnit.SECONDS))
                        cache.evict(source)
                        assertNull(writer.state.value.confirmed)
                    }
                    writer to peer
                }
            favorite.state.value to catalog.state.value
        }
}
