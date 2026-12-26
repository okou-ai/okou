package ai.okou.android.artifacts

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactLinkSaveTest {
    private val siteId = "10000000-1000-4000-8000-000000000124"
    private val id = "10000000-1000-4000-8000-000000000125"
    private val address = "https://launch.example.com/"

    @Test
    fun failedRolePrecheckKeepsBothLinksUsableWithoutWriting() = runTest {
        withSiteRoleChange { api, favorite, catalog ->
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") patches.incrementAndGet()
                MockResponse().setResponseCode(500)
            }

            val failed = favorite.saveExpectingFailure()
            assertEquals(0, patches.get())
            assertEquals(ArtifactAudienceRole.VIEWER, failed.usable?.audienceRole)
            assertEquals(ArtifactAudienceRole.VIEWER, catalog.state.value.usable?.audienceRole)
        }
    }

    @Test
    fun rejectedRoleChangeKeepsBothLinksUsable() = runTest {
        withSiteRoleChange { api, favorite, catalog ->
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") MockResponse().setResponseCode(400)
                else sitePolicy(id, "public", "viewer", address)
            }

            val failed = favorite.saveExpectingFailure()
            assertEquals(ArtifactAudienceRole.VIEWER, failed.usable?.audienceRole)
            assertEquals(ArtifactAudienceRole.VIEWER, catalog.state.value.usable?.audienceRole)
        }
    }

    @Test
    fun failedPrecheckCannotRestoreSharingAfterAnUnconfirmedWrite() = runTest {
        withSiteRoleChange { api, favorite, catalog ->
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                when {
                    request.method == "PATCH" -> {
                        patches.incrementAndGet()
                        MockResponse().setResponseCode(500)
                    }
                    patches.get() > 0 -> MockResponse().setResponseCode(500)
                    else -> sitePolicy(id, "public", "viewer", address)
                }
            }

            repeat(2) {
                val failed = favorite.saveExpectingFailure()
                assertEquals(1, patches.get())
                assertTrue(failed.accessUnconfirmed)
                assertNull(failed.usable)
                assertTrue(catalog.state.value.accessUnconfirmed)
                assertNull(catalog.state.value.usable)
            }
        }
    }

    @Test
    fun failedFileRolePrecheckKeepsTheConfirmedLinkAndDraft() = runTest {
        ArtifactsTestApi().use { api ->
            api.onVisibility(id) { filePolicy(id, "public", "viewer") }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val file = cache.editor(ArtifactLinkSource.File(id))
            val initial = file.load()
            api.onVisibility(id) { MockResponse().setResponseCode(500) }
            file.selectRole(ArtifactAudienceRole.EDITOR)
            assertEquals(initial, file.saveExpectingFailure().usable)
        }
    }

    @Test
    fun unusableFileAddressAfterWriteWithholdsThePreviousLink() = runTest {
        ArtifactsTestApi().use { api ->
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") filePolicy(id, "public", shareAddress = "invalid")
                else filePolicy(id, "private")
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val file = cache.editor(ArtifactLinkSource.File(id))
            file.load()
            file.select(ArtifactAudience.PUBLIC)
            val failed = file.saveExpectingFailure()
            assertTrue(failed.accessUnconfirmed)
            assertNull(failed.usable)
        }
    }

    private suspend fun ArtifactLinkEditor.load(): ArtifactLink {
        refresh()
        return checkNotNull(state.first { it.phase != ArtifactLinkPhase.Loading }.usable)
    }

    private suspend fun ArtifactLinkEditor.saveExpectingFailure(): ArtifactLinkState {
        val draft = state.value.draft
        assertTrue(state.value.canSave)
        save()
        val failed = state.first { !it.busy }
        assertEquals(ArtifactLinkPhase.SaveFailed, failed.phase)
        assertEquals(draft, failed.draft)
        return failed
    }

    private suspend fun TestScope.withSiteRoleChange(
        block: suspend (ArtifactsTestApi, ArtifactLinkEditor, ArtifactLinkEditor) -> Unit,
    ) {
        ArtifactsTestApi().use { api ->
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val favorite = cache.editor(ArtifactLinkSource.SiteAlias("fixture", siteId, id))
            val catalog =
                cache.editor(
                    ArtifactLinkSource.Website(
                        "https://fixture.okou.app/".toHttpUrl(),
                        siteId,
                        artifactId = id,
                    ),
                )
            assertEquals(ArtifactAudienceRole.VIEWER, favorite.load().audienceRole)
            assertEquals(ArtifactAudienceRole.VIEWER, catalog.load().audienceRole)
            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            block(api, favorite, catalog)
        }
    }
}
