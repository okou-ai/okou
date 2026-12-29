package ai.okou.android.artifacts

import ai.okou.android.*
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactLinkAccessTest {
    @Test
    fun transientBackgroundRefreshFailureKeepsConfirmedAccessUsable() = runTest {
        val id = artifactId(102)
        val reads = AtomicInteger()
        withFileEditor(
            id = id,
            visibility = {
                if (reads.incrementAndGet() == 1) filePolicy(id, "organization", "viewer")
                else MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            },
        ) { editor ->
            val initial = editor.refreshReady()
            assertEquals(ArtifactAudience.ORGANIZATION, initial.usable?.audience)

            editor.refresh()
            val settled = editor.state.first { !it.refreshing && reads.get() > 1 }
            assertEquals(ArtifactLinkPhase.Ready, settled.phase)
            assertFalse(settled.refreshing)
            assertEquals(initial.confirmed, settled.usable)
        }
    }

    @Test
    fun backgroundRefreshRevocationClearsConfirmedAccess() = runTest {
        for (status in listOf(403, 404, 410)) {
            val id = artifactId(status)
            val reads = AtomicInteger()
            withFileEditor(
                id = id,
                visibility = {
                    if (reads.incrementAndGet() == 1) filePolicy(id, "public")
                    else MockResponse().setResponseCode(status)
                },
            ) { editor ->
                editor.refreshReady()
                editor.select(ArtifactAudience.PRIVATE)
                assertTrue(editor.state.value.canSave)
                editor.refresh()
                val revoked = editor.state.first { it.phase == ArtifactLinkPhase.Unavailable }
                assertAllNull(revoked.confirmed, revoked.usable, revoked.draft)
                assertFalse(revoked.refreshing)
            }
        }
    }

    @Test
    fun backgroundRefreshSiteReassignmentClearsConfirmedAccess() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(104)
            val otherSiteId = artifactId(199)
            val reads = AtomicInteger()
            api.onPath("/api/host/sites/fixture/url") {
                siteUrlResponse(if (reads.incrementAndGet() == 1) siteId else otherSiteId)
            }
            api.onVisibility(siteId) {
                sitePolicy(siteId, "public", "viewer", "https://launch.example.com/")
            }
            val source =
                ArtifactLinkSource.Website(
                    "https://fixture.okou.app/".toHttpUrl(),
                    siteId = siteId,
                    artifactId = siteId,
                )
            val editor = editor(api, source)
            val initial = editor.refreshReady()
            assertEquals("https://launch.example.com/", initial.usable?.address?.toString())
            editor.selectRole(ArtifactAudienceRole.EDITOR)
            assertTrue(editor.state.value.canSave)

            editor.refresh()
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.ReadFailed }
            assertAllNull(failed.confirmed, failed.usable, failed.draft)
            assertFalse(failed.refreshing)
        }
    }

    @Test
    fun unconfirmedSaveForcesBlockingReloadOnNextRefresh() = runTest {
        val id = artifactId(105)
        withBlockedReload(
            id,
            reload = { filePolicy(id, "public") },
            save = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) },
        ) { editor, secondReadGate ->
            editor.refreshReady()
            editor.select(ArtifactAudience.PUBLIC)
            editor.save(editor.state.value)
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.SaveUnconfirmed }
            assertTrue(failed.accessUnconfirmed)
            assertNull(failed.usable)

            startRefresh(editor, secondReadGate)
            val reloading = editor.state.value
            assertEquals(ArtifactLinkPhase.Loading, reloading.phase)
            assertFalse(reloading.refreshing)
            assertNull(reloading.usable)

            secondReadGate.release.countDown()
            val recovered = editor.state.first { it.phase == ArtifactLinkPhase.Ready }
            assertFalse(recovered.accessUnconfirmed)
            assertEquals(ArtifactAudience.PUBLIC, recovered.usable?.audience)
        }
    }

    @Test
    fun refreshKeepsAnAvailableRoleButRequiresReselectionAfterAccessIsRestricted() = runTest {
        val id = artifactId(107)
        val refreshGate = LatchGate()
        val reads = AtomicInteger()
        withFileEditor(
            id = id,
            onFinally = { refreshGate.release.countDown() },
            visibility = {
                when (reads.incrementAndGet()) {
                    1 -> filePolicy(id, "public", "viewer")
                    2 -> {
                        refreshGate.hold(10)
                        filePolicy(id, "public", "viewer")
                    }
                    else -> filePolicy(id, "private", "viewer")
                }
            },
        ) { editor ->
            editor.refreshReady()

            // Same server state preserves active draft edit.
            startRefresh(editor, refreshGate)
            editor.selectRole(ArtifactAudienceRole.EDITOR)
            val editorDraft =
                ArtifactAccessDraft(ArtifactAudience.PUBLIC, ArtifactAudienceRole.EDITOR)
            assertEquals(editorDraft, editor.state.value.draft)
            refreshGate.release.countDown()
            assertEquals(editorDraft, editor.state.first { !it.refreshing }.draft)

            // A public role edit must not become a request to reopen the link.
            editor.refresh()
            val changedServer = editor.state.first { !it.refreshing && reads.get() == 3 }
            assertEquals(ArtifactAudience.PRIVATE, changedServer.confirmed?.audience)
            assertEquals(ArtifactAudience.PRIVATE, changedServer.draft?.audience)
            assertFalse(changedServer.canSave)

            editor.select(ArtifactAudience.PUBLIC)
            val expected = ArtifactAccessDraft(ArtifactAudience.PUBLIC, ArtifactAudienceRole.VIEWER)
            assertEquals(expected, editor.state.value.draft)
            assertTrue(editor.state.value.canSave)
        }
    }

    @Test
    fun confirmedSiteSaveRestoresSharingAfterAnotherSourceLostItsSaveResponse() = runTest {
        ArtifactsTestApi().use { api ->
            val id = artifactId(120)
            val address = "https://launch.example.com/"
            val firstSave = AtomicBoolean(true)
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onVisibility(id) { request ->
                when {
                    request.method == "GET" -> sitePolicy(id, "private", "viewer", address)
                    firstSave.getAndSet(false) ->
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    else -> sitePolicy(id, "public", "viewer", address)
                }
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val catalog = cache.catalogSite(id, id)
            val favorite = cache.editor(ArtifactLinkSource.SiteAlias("fixture", id, id))
            catalog.refreshReady()
            favorite.refreshReady()
            favorite.select(ArtifactAudience.PUBLIC)
            favorite.save(favorite.state.value)
            val failed = favorite.state.first { !it.busy }
            assertEquals(ArtifactLinkPhase.SaveUnconfirmed, failed.phase)
            assertTrue(failed.accessUnconfirmed)
            assertNull(failed.usable)

            catalog.select(ArtifactAudience.PUBLIC)
            catalog.save(catalog.state.value)
            val saved = catalog.state.first { !it.busy }
            assertEquals(ArtifactAudience.PUBLIC, saved.usable?.audience)
            val recovered = favorite.state.value
            assertEquals(ArtifactAudience.PUBLIC, recovered.usable?.audience)
            assertEquals(ArtifactLinkPhase.Ready, recovered.phase)
            assertFalse(recovered.canSave)
        }
    }

    @Test
    fun pendingLookupRestoresAllMatchingLinksAfterALostSaveResponse() = runTest {
        ArtifactsTestApi().use { api ->
            val id = artifactId(121)
            val address = "https://launch.example.com/"
            val aliasAddress = "https://alias.okou.app/"
            val patches = AtomicInteger()
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onPath("/api/host/sites/alias/url") {
                gate.hold(5)
                siteUrlResponse(id, "alias", aliasAddress)
            }
            api.onVisibility(id) { request ->
                when {
                    request.method == "PATCH" -> {
                        patches.incrementAndGet()
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    }
                    patches.get() > 0 -> sitePolicy(id, "public", "viewer", address)
                    else -> sitePolicy(id, "private", "viewer", address)
                }
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val catalog = cache.catalogSite(id, id)
            val favorite = cache.editor(ArtifactLinkSource.SiteAlias("fixture", id, id))
            val pending = cache.editor(ArtifactLinkSource.SiteAlias("alias", id, id))
            favorite.refreshReady()
            favorite.select(ArtifactAudience.ORGANIZATION)
            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            val draft = favorite.state.value.draft
            releaseLatches(gate.release) {
                startRefresh(pending, gate)
                assertEquals(ArtifactAudience.PRIVATE, catalog.refreshReady().usable?.audience)
                catalog.select(ArtifactAudience.PUBLIC)
                catalog.save(catalog.state.value)
                assertTrue(catalog.state.first { !it.busy }.accessUnconfirmed)
                assertNull(favorite.state.value.usable)
                assertEquals(draft, favorite.state.value.draft)

                gate.release.countDown()
                val resolved = pending.state.first { it.phase != ArtifactLinkPhase.Loading }
                assertEquals(ArtifactAudience.PUBLIC, resolved.usable?.audience)
                assertEquals(aliasAddress, resolved.usable?.address.toString())
                val saved = catalog.state.value
                assertEquals(ArtifactAudience.PUBLIC, saved.usable?.audience)
                assertFalse(saved.canSave)
                assertEquals(ArtifactAudience.PUBLIC, favorite.state.value.usable?.audience)
                assertEquals(address, favorite.state.value.usable?.address.toString())
                assertEquals(draft, favorite.state.value.draft)
                assertEquals(1, patches.get())
            }
        }
    }

    @Test
    fun linkEditorCacheReusesEvictsLeastRecentlyUsedAndInvalidatesOnDenial() =
        withArtifactCatalogModel { api, model, _ ->
            val blockedReadGate = LatchGate()
            val evictedSource = ArtifactLinkSource.File(artifactId(0))
            val kept = ArtifactLinkSource.File(artifactId(1))
            api.onVisibility(evictedSource.id) {
                blockedReadGate.hold(10)
                filePolicy(evictedSource.id, "private")
            }
            api.onVisibility(kept.id) { filePolicy(kept.id, "public") }
            releaseLatches(blockedReadGate.release) {
                val first = model.linkEditor(evictedSource)
                assertSame(first, model.linkEditor(evictedSource))
                first.refresh()
                testScheduler.runCurrent()
                assertTrue(blockedReadGate.started.await(10, TimeUnit.SECONDS))
                assertEquals(ArtifactLinkPhase.Loading, first.state.value.phase)

                val keptEditor = model.linkEditor(kept)
                assertEquals(ArtifactAudience.PUBLIC, keptEditor.refreshReady().usable?.audience)
                for (index in 2..MaxCachedLinkEditors) {
                    model.linkEditor(ArtifactLinkSource.File(artifactId(index)))
                }

                // Evicting the oldest entry cancels its in-flight read and returns a fresh editor.
                assertEquals(ArtifactLinkPhase.Idle, first.state.value.phase)
                assertSame(keptEditor, model.linkEditor(kept))
                assertNotSame(first, model.linkEditor(evictedSource))

                // Denial invalidation clears confirmed access even on an already-held editor.
                model.evictDeniedCatalogs()
                assertEquals(ArtifactLinkPhase.Idle, keptEditor.state.value.phase)
                assertNull(keptEditor.state.value.usable)
                assertNotSame(keptEditor, model.linkEditor(kept))
            }
        }

    @Test
    fun resetDraftClearsAbandonedEditWithoutClearingUnconfirmedSave() = runTest {
        val id = artifactId(110)
        withFileEditor(
            id = id,
            visibility = { request ->
                if (request.method == "PATCH")
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                else filePolicy(id, "private")
            },
        ) { editor ->
            editor.refreshReady()
            editor.select(ArtifactAudience.PUBLIC)
            assertEquals(ArtifactAudience.PUBLIC, editor.state.value.draft?.audience)
            editor.resetDraft()
            assertEquals(ArtifactAudience.PRIVATE, editor.state.value.draft?.audience)

            editor.select(ArtifactAudience.PUBLIC)
            editor.save(editor.state.value)
            assertTrue(
                editor.state
                    .first { it.phase == ArtifactLinkPhase.SaveUnconfirmed }
                    .accessUnconfirmed,
            )
            editor.resetDraft()
            assertEquals(ArtifactLinkPhase.SaveUnconfirmed, editor.state.value.phase)
            assertTrue(editor.state.value.accessUnconfirmed)
            assertEquals(ArtifactAudience.PUBLIC, editor.state.value.draft?.audience)
            assertNotNull(editor.state.value.confirmed)
        }
    }

    @Test
    fun sharedLinkCacheSharesConfirmedAccessAndInvalidationAcrossModels() =
        withArtifactCatalogModel { api, chatArtifacts, owners ->
            val id = artifactId(111)
            val source = ArtifactLinkSource.File(id)
            api.onVisibility(id) { filePolicy(id, "public", "viewer") }
            val workspaceArtifacts = chatArtifacts.directory()
            owners.put("artifacts", workspaceArtifacts)

            val chatEditor = chatArtifacts.linkEditor(source)
            assertSame(chatEditor, workspaceArtifacts.linkEditor(source))

            chatEditor.refresh()
            val ready =
                workspaceArtifacts.linkEditor(source).state.first {
                    it.phase == ArtifactLinkPhase.Ready
                }
            assertEquals(ArtifactAudience.PUBLIC, ready.usable?.audience)

            chatArtifacts.evictDeniedCatalogs()
            assertEquals(ArtifactLinkPhase.Idle, chatEditor.state.value.phase)
            assertNull(chatEditor.state.value.usable)
            assertNotSame(chatEditor, workspaceArtifacts.linkEditor(source))
        }

    private fun artifactId(suffix: Int) =
        "10000000-1000-4000-8000-${suffix.toString().padStart(12, '0')}"

    private fun ArtifactLinkCache.catalogSite(siteId: String, id: String) =
        editor(
            ArtifactLinkSource.Website(
                "https://fixture.okou.app/".toHttpUrl(),
                siteId,
                artifactId = id,
            ),
        )

    private fun TestScope.startRefresh(editor: ArtifactLinkEditor, gate: LatchGate) {
        editor.refresh()
        testScheduler.runCurrent()
        assertTrue(gate.started.await(10, TimeUnit.SECONDS))
    }

    private suspend fun TestScope.withBlockedReload(
        id: String,
        reload: () -> MockResponse,
        save: (() -> MockResponse)? = null,
        block: suspend (ArtifactLinkEditor, LatchGate) -> Unit,
    ) {
        val gate = LatchGate()
        val reads = AtomicInteger()
        withFileEditor(
            id,
            onFinally = { gate.release.countDown() },
            visibility = { request ->
                when {
                    save != null && request.method == "PATCH" -> save()
                    reads.incrementAndGet() == 1 -> filePolicy(id, "private")
                    else -> {
                        gate.hold(10)
                        reload()
                    }
                }
            },
        ) { editor ->
            block(editor, gate)
        }
    }

    private suspend fun TestScope.withFileEditor(
        id: String,
        onFinally: () -> Unit = {},
        visibility: (RecordedRequest) -> MockResponse,
        block: suspend (ArtifactLinkEditor) -> Unit,
    ): Unit =
        ArtifactsTestApi().use { api ->
            api.onVisibility(id, visibility)
            try {
                block(editor(api, ArtifactLinkSource.File(id)))
            } finally {
                onFinally()
            }
        }

    private suspend fun ArtifactLinkEditor.refreshReady(): ArtifactLinkState {
        refresh()
        return state.first { it.phase == ArtifactLinkPhase.Ready }
    }

    private fun TestScope.editor(api: ArtifactsTestApi, source: ArtifactLinkSource) =
        ArtifactLinkCache(api.artifacts.links, backgroundScope, {}).editor(source)
}

class ArtifactLinkStatusTest {
    @Test
    fun linkStatusPrioritizesReadbackOverEarlierActionFailures() {
        val ready = ArtifactLinkState(phase = ArtifactLinkPhase.Ready)
        assertFalse(ready.statusIsError(actionFailed = false))
        assertTrue(ready.statusIsError(actionFailed = true))
        for (phase in
            listOf(
                ArtifactLinkPhase.ReadFailed,
                ArtifactLinkPhase.Unavailable,
                ArtifactLinkPhase.PrecheckFailed,
                ArtifactLinkPhase.SaveUnconfirmed,
                ArtifactLinkPhase.AccessChanged,
            )) {
            assertFalse(ready.copy(phase = phase).statusIsError(actionFailed = true))
        }
        val rejected = ready.copy(phase = ArtifactLinkPhase.SaveRejected)
        assertTrue(rejected.statusIsError(actionFailed = false))
    }
}
