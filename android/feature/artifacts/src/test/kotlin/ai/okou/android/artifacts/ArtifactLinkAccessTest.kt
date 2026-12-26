package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.chat.ChatAttachmentReference
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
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
    fun backgroundRefreshKeepsConfirmedAccessUsableAndUpdatesSilently() = runTest {
        val id = artifactId(101)
        withBlockedReload(id, reload = { filePolicy(id, "public", "viewer") }) { editor, secondGate
            ->
            val first = editor.refreshReady()
            assertEquals(ArtifactAudience.PRIVATE, first.usable?.audience)
            assertFalse(first.refreshing)

            startRefresh(editor, secondGate)
            val inFlight = editor.state.value
            assertEquals(ArtifactLinkPhase.Ready, inFlight.phase)
            assertTrue(inFlight.refreshing)
            assertEquals(ArtifactAudience.PRIVATE, inFlight.usable?.audience)

            secondGate.release.countDown()
            val updated = editor.state.first { !it.refreshing }
            assertEquals(ArtifactLinkPhase.Ready, updated.phase)
            assertEquals(ArtifactAudience.PUBLIC, updated.usable?.audience)
            assertEquals(ArtifactAudienceRole.VIEWER, updated.usable?.audienceRole)
        }
    }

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
                editor.refresh()
                val revoked = editor.state.first { it.phase == ArtifactLinkPhase.Unavailable }
                assertAllNull(revoked.confirmed, revoked.usable)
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

            editor.refresh()
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.ReadFailed }
            assertAllNull(failed.confirmed, failed.usable)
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
            editor.save()
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.SaveFailed }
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
    fun saveCancelsInFlightBackgroundRefreshAndIgnoresStaleResult() = runTest {
        val id = artifactId(106)
        withBlockedReload(
            id,
            reload = { filePolicy(id, "private") },
            save = { filePolicy(id, "public") },
        ) { editor, refreshGate ->
            editor.refreshReady()

            startRefresh(editor, refreshGate)
            assertTrue(editor.state.value.refreshing)

            editor.select(ArtifactAudience.PUBLIC)
            editor.save()
            val saved = editor.state.first { it.confirmed?.audience == ArtifactAudience.PUBLIC }
            assertEquals(ArtifactLinkPhase.Ready, saved.phase)
            assertFalse(saved.refreshing)

            refreshGate.release.countDown()
            testScheduler.advanceUntilIdle()
            assertEquals(ArtifactAudience.PUBLIC, editor.state.value.confirmed?.audience)
            assertEquals(ArtifactLinkPhase.Ready, editor.state.value.phase)
        }
    }

    @Test
    fun backgroundRefreshPreservesActiveDraftAndNormalizesIncompatibleRole() = runTest {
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

            // Server switching to private normalizes PUBLIC/EDITOR to PUBLIC/VIEWER.
            editor.refresh()
            val changedServer = editor.state.first { !it.refreshing && reads.get() == 3 }
            assertEquals(ArtifactAudience.PRIVATE, changedServer.confirmed?.audience)
            val expected = ArtifactAccessDraft(ArtifactAudience.PUBLIC, ArtifactAudienceRole.VIEWER)
            assertEquals(expected, changedServer.draft)
        }
    }

    @Test
    fun websiteLinksDistinguishFixedDeploymentsFromUuidShapedAliases() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(109)
            val alias = "dpl-11111111-2222-7333-8444-555555555555"
            val deployment = "dpl-11111111-2222-4333-8444-555555555555"
            for (label in listOf(alias, deployment)) {
                api.onPath("/api/host/sites/$label/url") { siteUrlResponse(siteId, alias) }
            }

            suspend fun read(label: String): ArtifactLink {
                val site = knownMessageSiteInfo("https://$label.okou.app/")
                return api.artifacts.links.read(checkNotNull(site?.linkSource))
            }

            val current = read(alias)
            assertEquals(ArtifactLinkVersion.CurrentSite, current.version)
            assertEquals("https://launch.example.com/", current.address.toString())

            val fixed = read(deployment)
            assertEquals(ArtifactLinkVersion.Deployment(null), fixed.version)
            assertEquals("https://$deployment.okou.app/", fixed.address.toString())
        }
    }

    @Test
    fun catalogWebsiteLookupRunsUrlAndVisibilityInParallel() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(108)
            val bothArrived = CountDownLatch(2)
            api.onPath("/api/host/sites/fixture/url") {
                bothArrived.countDown()
                check(bothArrived.await(5, TimeUnit.SECONDS))
                siteUrlResponse(siteId)
            }
            api.onVisibility(siteId) {
                bothArrived.countDown()
                check(bothArrived.await(5, TimeUnit.SECONDS))
                sitePolicy(siteId, "organization", "viewer", "https://launch.example.com/")
            }
            val source =
                ArtifactLinkSource.Website(
                    "https://fixture.okou.app/".toHttpUrl(),
                    siteId = siteId,
                    version = 3,
                    artifactId = siteId,
                )
            val link = api.artifacts.links.read(source)
            assertEquals("https://launch.example.com/", link.address.toString())
            assertEquals(ArtifactAudience.ORGANIZATION, link.audience)
            assertEquals("Launch team", link.organization)
            assertEquals(ArtifactLinkVersion.CurrentSite, link.version)
            assertEquals(ArtifactAudienceRole.VIEWER, link.audienceRole)
        }
    }

    @Test
    fun visibilityRevocationClearsCachedAndPendingSiteLinks() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(126)
            val id = artifactId(127)
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onPath("/api/host/sites/slow/url") {
                gate.hold(5)
                siteUrlResponse(siteId, "slow")
            }
            api.onVisibility(id) {
                sitePolicy(id, "public", "viewer", "https://launch.example.com/")
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val favorite = cache.editor(ArtifactLinkSource.SiteAlias("fixture", siteId, id))
            val pending = cache.editor(ArtifactLinkSource.SiteAlias("slow", siteId, id))
            val catalog = cache.catalogSite(siteId, id)
            favorite.refreshReady()
            releaseLatches(gate.release) {
                startRefresh(pending, gate)
                // The catalog's policy read completes behind the pending alias's first read.
                catalog.refreshReady()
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
            val siteId = artifactId(128)
            val id = artifactId(129)
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onPath("/api/host/sites/missing/url") { MockResponse().setResponseCode(404) }
            api.onVisibility(id) {
                sitePolicy(id, "public", "viewer", "https://launch.example.com/")
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val catalog = cache.catalogSite(siteId, id)
            val initial = catalog.refreshReady()
            val alias = cache.editor(ArtifactLinkSource.SiteAlias("missing", siteId, id))
            alias.refresh()
            val missing = alias.state.first { it.phase != ArtifactLinkPhase.Loading }
            assertEquals(ArtifactLinkPhase.Unavailable, missing.phase)
            assertEquals(initial, catalog.state.value)
        }
    }

    @Test
    fun visibilityRevocationStopsASaveQueuedBehindTheRead() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(130)
            val id = artifactId(131)
            val address = "https://launch.example.com/"
            val gate = LatchGate()
            val patches = AtomicInteger()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }

            // Wait for the queued operation even if the denial clears its editor first.
            val writer = coroutineScope {
                val cache = ArtifactLinkCache(api.artifacts.links, this, {})
                val catalog = cache.catalogSite(siteId, id)
                val favorite = cache.editor(ArtifactLinkSource.SiteAlias("fixture", siteId, id))
                catalog.refreshReady()
                favorite.refreshReady()
                api.onVisibility(id) { request ->
                    if (request.method == "PATCH") {
                        patches.incrementAndGet()
                        sitePolicy(id, "private", "viewer", address)
                    } else {
                        gate.hold(5)
                        MockResponse().setResponseCode(404)
                    }
                }
                releaseLatches(gate.release) {
                    startRefresh(catalog, gate)
                    favorite.select(ArtifactAudience.PRIVATE)
                    favorite.save()
                    testScheduler.runCurrent()
                    assertTrue(favorite.state.value.busy)
                }
                favorite
            }
            assertEquals(0, patches.get())
            assertEquals(ArtifactLinkPhase.Unavailable, writer.state.value.phase)
            assertNull(writer.state.value.usable)
        }
    }

    @Test
    fun delayedCatalogAndFavoriteAddressesUseThePolicySavedFromChat() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(115)
            val id = artifactId(116)
            val address = LatchGate()
            val published = AtomicBoolean()
            api.onPath("/api/host/sites/fixture/url") {
                address.hold(5)
                siteUrlResponse(siteId)
            }
            api.onPath("/api/host/sites/chat/url") {
                """{"siteId":"$siteId","artifactId":"$id","publicSlug":"chat","url":"https://chat.okou.app/","isActive":true}"""
                    .toJsonResponse()
            }
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") published.set(true)
                if (published.get()) sitePolicy(id, "public", "viewer", "https://chat.okou.app/")
                else sitePolicy(id, "private", "editor", "https://chat.okou.app/")
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val favorite = ArtifactLinkSource.SiteAlias("fixture", siteId, id)
            val waiting = listOf(cache.catalogSite(siteId, id), cache.editor(favorite))
            val chat =
                cache.editor(ArtifactLinkSource.Website("https://chat.okou.app/".toHttpUrl()))
            releaseLatches(address.release) {
                // Start both lookups before chat resolves to the same site.
                waiting.forEach { it.refresh() }
                testScheduler.runCurrent()
                assertEquals(ArtifactAudience.PRIVATE, chat.refreshReady().usable?.audience)
                chat.select(ArtifactAudience.PUBLIC)
                chat.save()
                val saved = chat.state.first { !it.busy }
                assertEquals(ArtifactAudience.PUBLIC, saved.usable?.audience)

                waiting.forEach {
                    it.refresh()
                    assertNull(it.state.value.usable)
                }
                address.release.countDown()
                for (editor in waiting) {
                    val result = editor.state.first { it.phase != ArtifactLinkPhase.Loading }
                    assertEquals(ArtifactAudience.PUBLIC, result.usable?.audience)
                    assertEquals(ArtifactAudienceRole.VIEWER, result.usable?.audienceRole)
                    assertEquals("https://launch.example.com/", result.usable?.address.toString())
                }
            }
        }
    }

    @Test
    fun confirmedRoleChangeKeepsThePinnedAddressAndOpenDraft() = runTest {
        ArtifactsTestApi().use { api ->
            val id = artifactId(117)
            val other = artifactId(118)
            val deployment = "dpl-11111111-2222-4333-8444-555555555555"
            val pinnedAddress = "https://$deployment.okou.app/".toHttpUrl()
            val address = "https://launch.example.com/"
            val promoted = AtomicBoolean()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onPath("/api/host/sites/$deployment/url") { siteUrlResponse(id) }
            api.onPath("/api/host/sites/other/url") { siteUrlResponse(other, "other") }
            api.onVisibility(other) { sitePolicy(other, "private", "viewer", address) }
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") promoted.set(true)
                sitePolicy(id, "public", if (promoted.get()) "editor" else "viewer", address)
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val alias = cache.editor(ArtifactLinkSource.SiteAlias("fixture", id, id))
            val catalog = cache.catalogSite(id, id)
            val pinned = cache.editor(ArtifactLinkSource.Website(pinnedAddress, id, 7, id))
            val unrelated = cache.editor(ArtifactLinkSource.SiteAlias("other", other, other))
            alias.refreshReady()
            catalog.refreshReady()
            pinned.refreshReady()
            pinned.select(ArtifactAudience.ORGANIZATION)
            pinned.selectRole(ArtifactAudienceRole.VIEWER)
            val draft = pinned.state.value.draft
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") {
                gate.hold(5)
                siteUrlResponse(id)
            }
            releaseLatches(gate.release) {
                startRefresh(alias, gate)
                val independent = unrelated.refreshReady()
                catalog.selectRole(ArtifactAudienceRole.EDITOR)
                catalog.save()
                assertEquals(
                    ArtifactAudienceRole.EDITOR,
                    catalog.state.first { !it.busy }.usable?.audienceRole,
                )
                assertTrue(alias.state.value.refreshing)
                assertEquals(ArtifactAudienceRole.EDITOR, alias.state.value.usable?.audienceRole)
                val result = pinned.state.value
                assertEquals(ArtifactAudienceRole.EDITOR, result.usable?.audienceRole)
                assertEquals(pinnedAddress, result.usable?.address)
                assertEquals(ArtifactLinkVersion.Deployment(7), result.usable?.version)
                assertEquals(draft, result.draft)
                assertEquals(independent, unrelated.state.value)
                gate.release.countDown()
                assertEquals(
                    ArtifactAudienceRole.EDITOR,
                    alias.state.first { !it.refreshing }.usable?.audienceRole,
                )
                pinned.refresh()
                val revalidated = pinned.state.first { !it.refreshing }
                assertEquals(result.usable, revalidated.usable)
                assertEquals(draft, revalidated.draft)
            }
        }
    }

    @Test
    fun rejectedQueuedSaveKeepsTheOtherEditorsConfirmedAudience() = runTest {
        ArtifactsTestApi().use { api ->
            val id = artifactId(119)
            val address = "https://launch.example.com/"
            val published = AtomicBoolean()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onVisibility(id) { request ->
                when {
                    request.method == "GET" -> sitePolicy(id, "private", "viewer", address)
                    published.getAndSet(true) -> MockResponse().setResponseCode(400)
                    else -> sitePolicy(id, "public", "viewer", address)
                }
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val catalog = cache.catalogSite(id, id)
            val favorite = cache.editor(ArtifactLinkSource.SiteAlias("fixture", id, id))
            catalog.refreshReady()
            favorite.refreshReady()
            catalog.select(ArtifactAudience.PUBLIC)
            favorite.select(ArtifactAudience.ORGANIZATION)
            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            val draft = favorite.state.value.draft
            catalog.save()
            favorite.save()
            assertTrue(favorite.state.value.busy)
            val result = favorite.state.first { !it.busy }
            assertEquals(ArtifactLinkPhase.SaveFailed, result.phase)
            assertEquals(ArtifactAudience.PUBLIC, result.usable?.audience)
            assertEquals(draft, result.draft)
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
            favorite.save()
            val failed = favorite.state.first { !it.busy }
            assertEquals(ArtifactLinkPhase.SaveFailed, failed.phase)
            assertTrue(failed.accessUnconfirmed)
            assertNull(failed.usable)

            catalog.select(ArtifactAudience.PUBLIC)
            catalog.save()
            val saved = catalog.state.first { !it.busy }
            assertEquals(ArtifactAudience.PUBLIC, saved.usable?.audience)
            val recovered = favorite.state.value
            assertEquals(ArtifactAudience.PUBLIC, recovered.usable?.audience)
            assertEquals(ArtifactLinkPhase.Ready, recovered.phase)
            assertFalse(recovered.canSave)
        }
    }

    @Test
    fun lostSiteSaveResponseBlocksCachedAndPendingLinksUntilFreshVisibility() = runTest {
        ArtifactsTestApi().use { api ->
            val id = artifactId(121)
            val address = "https://launch.example.com/"
            val published = AtomicBoolean()
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(id) }
            api.onPath("/api/host/sites/alias/url") {
                gate.hold(5)
                siteUrlResponse(id, "alias")
            }
            api.onVisibility(id) { request ->
                when {
                    request.method == "PATCH" -> {
                        published.set(true)
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    }
                    published.get() -> sitePolicy(id, "public", "viewer", address)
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
                catalog.save()
                assertTrue(catalog.state.first { !it.busy }.accessUnconfirmed)
                assertNull(favorite.state.value.usable)
                assertEquals(draft, favorite.state.value.draft)

                gate.release.countDown()
                val resolved = pending.state.first { it.phase != ArtifactLinkPhase.Loading }
                assertEquals(ArtifactAudience.PUBLIC, resolved.usable?.audience)
                val refreshed = favorite.refreshReady()
                assertEquals(ArtifactAudience.PUBLIC, refreshed.usable?.audience)
                assertEquals(draft, refreshed.draft)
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
            editor.save()
            assertTrue(
                editor.state.first { it.phase == ArtifactLinkPhase.SaveFailed }.accessUnconfirmed,
            )
            editor.resetDraft()
            assertEquals(ArtifactLinkPhase.SaveFailed, editor.state.value.phase)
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
            val workspaceArtifacts =
                ArtifactCatalogModel(
                    api.artifacts,
                    sharedInlineImages = chatArtifacts.inlineImages,
                    sharedLinkEditors = chatArtifacts.linkEditors,
                ) {
                    throw it
                }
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

    @Test
    fun linkCacheTrimRetainsNewlyCreatedEntryWhenExistingEntriesAreBusy() = runTest {
        val firstId = artifactId(112)
        val secondId = artifactId(113)
        val saveGate = LatchGate()
        ArtifactsTestApi().use { api ->
            api.onVisibility(firstId) { request ->
                if (request.method == "PATCH") {
                    saveGate.hold(5)
                    filePolicy(firstId, "public", "viewer")
                } else filePolicy(firstId, "private")
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {}, maxEntries = 1)
            releaseLatches(saveGate.release) {
                val first = ArtifactLinkSource.File(firstId)
                val second = ArtifactLinkSource.File(secondId)
                val firstEditor = cache.editor(first)
                firstEditor.refreshReady()
                firstEditor.select(ArtifactAudience.PUBLIC)
                firstEditor.save()
                testScheduler.runCurrent()
                assertTrue(saveGate.started.await(5, TimeUnit.SECONDS))
                assertTrue(firstEditor.state.value.busy)

                val secondEditor = cache.editor(second)
                assertSame(firstEditor, cache.editor(first))
                assertSame(secondEditor, cache.editor(second))

                saveGate.release.countDown()
                firstEditor.state.first { it.phase == ArtifactLinkPhase.Ready }
            }
        }
    }

    @Test
    fun exhaustedRateLimitedSaveKeepsConfirmedAccessUsable() = runTest {
        val id = artifactId(114)
        val patches = AtomicInteger()
        withFileEditor(
            id = id,
            visibility = { request ->
                if (request.method == "PATCH") {
                    patches.incrementAndGet()
                    MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                } else filePolicy(id, "private")
            },
        ) { editor ->
            val initial = editor.refreshReady()
            editor.select(ArtifactAudience.PUBLIC)
            editor.save()
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.SaveFailed }
            assertEquals(3, patches.get())
            assertFalse(failed.accessUnconfirmed)
            assertEquals(initial.confirmed, failed.usable)
            assertEquals(ArtifactAudience.PUBLIC, failed.draft?.audience)
        }
    }

    @Test
    fun resolveQuoteMetadataSupportsChatAttachmentAndAuthenticatedFileWithoutArtifactId() {
        fun check(id: String, name: String, type: String, fileId: String) {
            val preview =
                previewWithAccess(
                    id,
                    name,
                    url = "https://cdn.okou.io/$name",
                    type = type,
                    fileId = fileId,
                )
            assertEquals(id, ArtifactQuoteMetadata(fileId, name), preview.resolveQuoteMetadata())
        }
        val attachment = ChatAttachmentReference("file-att-1", "notes.txt", "text/plain")
        check(attachment.attachmentPreviewId(), "notes.txt", "text/plain", "file-att-1")
        val link = "https://app.okou.ai/api/web/file-url?file_id=file-auth-1&filename=report.json"
        check(link, "report.json", "application/json", "file-auth-1")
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
