package ai.okou.android.artifacts

import ai.okou.android.LatchGate
import ai.okou.android.releaseLatches
import ai.okou.android.toJsonResponse
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactLinkRevocationTest {
    private val siteId = "10000000-1000-4000-8000-000000000126"
    private val id = "10000000-1000-4000-8000-000000000127"
    private val address = "https://launch.example.com/"
    private val catalogSource =
        ArtifactLinkSource.Website("https://fixture.okou.app/".toHttpUrl(), siteId, artifactId = id)
    private val chatSource = ArtifactLinkSource.Website("https://chat.okou.app/".toHttpUrl())

    private fun alias(slug: String) = ArtifactLinkSource.SiteAlias(slug, siteId, id)

    private fun ArtifactsTestApi.serveChatAddress() {
        onPath("/api/host/sites/chat/url") {
            """{"siteId":"$siteId","artifactId":"$id","publicSlug":"chat","url":"https://chat.okou.app/","isActive":true}"""
                .toJsonResponse()
        }
    }

    @Test
    fun freshChatReadReplacesPublicAccessWithoutChangingTheCatalogAddress() = runTest {
        ArtifactsTestApi().use { api ->
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.serveChatAddress()
            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val catalog = cache.editor(catalogSource)
            assertEquals(ArtifactAudience.PUBLIC, catalog.load().usable?.audience)

            api.onVisibility(id) { sitePolicy(id, "organization", "editor", address) }
            val chat = cache.editor(chatSource)
            assertEquals(ArtifactAudience.ORGANIZATION, chat.load().usable?.audience)
            val updated = catalog.state.value
            assertEquals(ArtifactAudience.ORGANIZATION, updated.usable?.audience)
            assertEquals(ArtifactAudienceRole.EDITOR, updated.usable?.audienceRole)
            assertEquals(address, updated.usable?.address.toString())
            assertFalse(updated.canSave)
        }
    }

    @Test
    fun missingChatAddressRetiresTheOwnerDraftBeforeCheckingRecipientAccess() = runTest {
        ArtifactsTestApi().use { api ->
            val patches = AtomicInteger()
            api.serveChatAddress()
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") patches.incrementAndGet()
                sitePolicy(id, "private", "viewer", address)
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val chat = cache.editor(chatSource)
            chat.load()
            chat.select(ArtifactAudience.PUBLIC)
            assertTrue(chat.state.value.canSave)

            // The site has moved. Its new address still identifies the same artifact.
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            val catalog = cache.editor(catalogSource)
            val current = catalog.load()
            val started = CompletableDeferred<Unit>()
            val release = CountDownLatch(1)
            api.onPath("/api/host/sites/chat/url") { MockResponse().setResponseCode(404) }
            api.onPath("/api/host/sites/chat/preview") {
                if (started.complete(Unit)) check(release.await(5, TimeUnit.SECONDS))
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            }
            releaseLatches(release) {
                chat.refresh()
                started.await()
                chat.save(chat.state.value)
                assertNull(chat.state.first { !it.busy }.confirmed)
            }
            val failed = chat.state.first { it.phase != ArtifactLinkPhase.Loading }
            assertNull(failed.usable)
            assertFalse(failed.canEdit)
            assertNull(failed.draft)
            assertEquals(0, patches.get())
            assertEquals(current, catalog.state.value)
        }
    }

    @Test
    fun publicRecipientKeepsTheReadOnlyChatLinkDuringATemporaryPreviewFailure() = runTest {
        ArtifactsTestApi().use { api ->
            api.onPath("/api/host/sites/chat/url") { MockResponse().setResponseCode(404) }
            api.onPath("/api/host/sites/chat/preview") {
                sitePreviewResponse(chatSource.address.toString())
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val chat = cache.editor(chatSource)
            val initial = chat.load()
            assertEquals(chatSource.address, initial.usable?.address)
            assertFalse(initial.canEdit)

            api.onPath("/api/host/sites/chat/preview") {
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            }
            chat.refresh()
            assertEquals(initial, chat.state.first { !it.refreshing })
        }
    }

    @Test
    fun visibilityRevocationClearsCachedAndPendingSiteLinks() = runTest {
        ArtifactsTestApi().use { api ->
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onPath("/api/host/sites/slow/url") {
                gate.hold(5)
                siteUrlResponse(siteId, "slow")
            }
            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val favorite = cache.editor(alias("fixture"))
            val pending = cache.editor(alias("slow"))
            val catalog = cache.editor(catalogSource)
            favorite.load()
            releaseLatches(gate.release) {
                startRefresh(pending, gate)
                // The catalog's policy read completes behind the pending alias's first read.
                catalog.load()
                api.onVisibility(id) { MockResponse().setResponseCode(404) }
                catalog.refresh()
                catalog.state.first { !it.refreshing }
                assertEquals(ArtifactLinkPhase.Unavailable, catalog.state.value.phase)
                assertNull(favorite.state.value.confirmed)
                assertFalse(favorite.state.value.canEdit)

                gate.release.countDown()
                val late = pending.state.first { it.phase != ArtifactLinkPhase.Loading }
                assertEquals(ArtifactLinkPhase.Unavailable, late.phase)
                assertNull(late.usable)
            }
        }
    }

    @Test
    fun missingSiteAddressDoesNotRevokeAnotherAlias() = runTest {
        ArtifactsTestApi().use { api ->
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onPath("/api/host/sites/missing/url") { MockResponse().setResponseCode(404) }
            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val catalog = cache.editor(catalogSource)
            val initial = catalog.load()
            val missing = cache.editor(alias("missing"))
            missing.refresh()
            val result = missing.state.first { it.phase != ArtifactLinkPhase.Loading }
            assertEquals(ArtifactLinkPhase.Unavailable, result.phase)
            assertEquals(initial, catalog.state.value)
        }
    }

    @Test
    fun visibilityRevocationStopsASaveQueuedBehindTheRead() = runTest {
        assertQueuedSaveDiscarded(recheck = false)
    }

    @Test
    fun restoringAccessDoesNotResubmitADiscardedDraft() = runTest {
        assertQueuedSaveDiscarded(recheck = true)
    }

    private suspend fun TestScope.assertQueuedSaveDiscarded(recheck: Boolean) {
        val (writer, reader) =
            saveBehindReads("private", MockResponse().setResponseCode(404), recheck) {
                select(ArtifactAudience.PUBLIC)
            }
        assertEquals(ArtifactLinkPhase.Unavailable, writer.state.value.phase)
        assertNull(writer.state.value.usable)
        assertNull(writer.state.value.draft)
        if (recheck) assertEquals(ArtifactAudience.PRIVATE, reader?.state?.value?.usable?.audience)
    }

    @Test
    fun returningToPublicDoesNotReviveAQueuedEditorGrant() = runTest {
        assertRoleEditDiscarded(sitePolicy(id, "private", "viewer", address))
    }

    @Test
    fun returningToViewerDoesNotRepeatAQueuedEditorGrant() = runTest {
        assertRoleEditDiscarded(sitePolicy(id, "public", "editor", address))
    }

    @Test
    fun returningToPublicKeepsAQueuedWorkspaceDraftForExplicitSave() = runTest {
        val (writer, _) =
            saveBehindReads(
                "public",
                sitePolicy(id, "private", "viewer", address),
                recheck = true,
            ) {
                select(ArtifactAudience.ORGANIZATION)
                selectRole(ArtifactAudienceRole.EDITOR)
            }
        val result = writer.state.value
        assertEquals(ArtifactAudience.PUBLIC, result.usable?.audience)
        assertEquals(ArtifactLinkPhase.AccessChanged, result.phase)
        assertEquals(
            ArtifactAccessDraft(ArtifactAudience.ORGANIZATION, ArtifactAudienceRole.EDITOR),
            result.draft,
        )
        assertTrue(result.canSave)
    }

    private suspend fun TestScope.assertRoleEditDiscarded(firstRead: MockResponse) {
        val (writer, reader) =
            saveBehindReads("public", firstRead, recheck = true) {
                selectRole(ArtifactAudienceRole.EDITOR)
            }
        val result = writer.state.value
        assertEquals(ArtifactAudience.PUBLIC, result.usable?.audience)
        assertEquals(ArtifactAudienceRole.VIEWER, result.usable?.audienceRole)
        assertEquals(ArtifactAudienceRole.VIEWER, reader?.state?.value?.usable?.audienceRole)
        assertFalse(result.canSave)
    }

    private suspend fun TestScope.saveBehindReads(
        initialAudience: String,
        firstRead: MockResponse,
        recheck: Boolean,
        edit: ArtifactLinkEditor.() -> Unit,
    ): Pair<ArtifactLinkEditor, ArtifactLinkEditor?> =
        ArtifactsTestApi().use { api ->
            val gate = LatchGate()
            val patches = AtomicInteger()
            val reads = AtomicInteger()
            api.onPath("/api/host/sites/second/url") { siteUrlResponse(siteId, "second") }
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onVisibility(id) { sitePolicy(id, initialAudience, "viewer", address) }

            // Join the queued operation even if the first observation settles its editor.
            val editors = coroutineScope {
                val cache = ArtifactLinkCache(api.artifacts.links, this, {})
                val catalog = cache.editor(catalogSource)
                val favorite = cache.editor(alias("fixture"))
                val second = if (recheck) cache.editor(alias("second")) else null
                catalog.load()
                favorite.load()
                api.onVisibility(id) { request ->
                    if (request.method == "PATCH") {
                        patches.incrementAndGet()
                        sitePolicy(id, "public", "viewer", address)
                    } else if (reads.incrementAndGet() == 1) {
                        gate.hold(5)
                        firstRead
                    } else sitePolicy(id, initialAudience, "viewer", address)
                }
                releaseLatches(gate.release) {
                    startRefresh(catalog, gate)
                    second?.refresh()
                    testScheduler.runCurrent()
                    favorite.edit()
                    favorite.save(favorite.state.value)
                    testScheduler.runCurrent()
                    assertTrue(favorite.state.value.busy)
                }
                favorite to second
            }
            assertEquals(0, patches.get())
            editors
        }

    private suspend fun ArtifactLinkEditor.load(): ArtifactLinkState {
        refresh()
        val loaded = state.first { it.phase != ArtifactLinkPhase.Loading }
        assertEquals(ArtifactLinkPhase.Ready, loaded.phase)
        return loaded
    }

    private fun TestScope.startRefresh(editor: ArtifactLinkEditor, gate: LatchGate) {
        editor.refresh()
        testScheduler.runCurrent()
        assertTrue(gate.started.await(5, TimeUnit.SECONDS))
    }
}
