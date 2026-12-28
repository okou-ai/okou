package ai.okou.android.artifacts

import ai.okou.android.LatchGate
import ai.okou.android.jsonBody
import ai.okou.android.releaseLatches
import ai.okou.android.str
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactLinkSaveTest {
    private val siteId = "10000000-1000-4000-8000-000000000124"
    private val id = "10000000-1000-4000-8000-000000000125"
    private val address = "https://launch.example.com/"

    @Test
    fun queuedSaveAlreadyConfirmedByAnotherSourceDoesNotConflict() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                when {
                    request.method == "GET" -> sitePolicy(id, "private", "viewer", address)
                    patches.incrementAndGet() == 1 -> sitePolicy(id, "private", "viewer", address)
                    else -> MockResponse().setResponseCode(409)
                }
            }
            favorite.select(ArtifactAudience.PRIVATE)
            catalog.select(ArtifactAudience.PRIVATE)
            favorite.save(favorite.state.value)
            catalog.save(catalog.state.value)
            val saved = catalog.state.first { !it.busy }
            assertEquals(1, patches.get())
            assertEquals(ArtifactLinkPhase.Ready, saved.phase)
            assertEquals(ArtifactAudience.PRIVATE, saved.usable?.audience)
            assertEquals(ArtifactAudience.PRIVATE, favorite.state.value.usable?.audience)
            assertFalse(saved.canSave)
        }
    }

    @Test
    fun queuedAudienceChangeRequiresAnotherSaveAfterThePublicRoleChanges() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val requests = CopyOnWriteArrayList<String>()
            api.onVisibility(id) { request ->
                if (request.method == "GET") {
                    requests += "read"
                    sitePolicy(id, "public", "viewer", address)
                } else {
                    val body = request.jsonBody()
                    val audience = body.str("visibility")
                    requests += audience
                    sitePolicy(
                        id,
                        audience,
                        if (audience == "private") "viewer" else body.str("audienceRole"),
                        address,
                    )
                }
            }
            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            catalog.select(ArtifactAudience.PRIVATE)
            val reviewed = catalog.state.value
            favorite.save(favorite.state.value)
            catalog.save(reviewed)
            assertTrue(catalog.state.value.busy)

            val changed = catalog.state.first { !it.busy }
            assertEquals(listOf("read", "public"), requests)
            assertEquals(ArtifactLinkPhase.AccessChanged, changed.phase)
            assertEquals(ArtifactAudienceRole.EDITOR, changed.usable?.audienceRole)
            assertEquals(reviewed.draft, changed.draft)
            assertTrue(changed.canSave)

            catalog.save(reviewed)
            assertEquals(changed, catalog.state.value)
            catalog.save(changed)
            val saved = catalog.state.first { !it.busy }
            assertEquals(listOf("read", "public", "private"), requests)
            assertEquals(ArtifactAudience.PRIVATE, saved.usable?.audience)
            assertEquals(ArtifactAudience.PRIVATE, favorite.state.value.usable?.audience)
            assertFalse(saved.canSave)
        }
    }

    @Test
    fun lostRoleSaveResponseStopsAQueuedAudienceChangeUntilExplicitRetry() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                if (request.method == "GET") sitePolicy(id, "public", "viewer", address)
                else {
                    patches.incrementAndGet()
                    MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                }
            }
            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            catalog.select(ArtifactAudience.PRIVATE)
            val reviewed = catalog.state.value
            favorite.save(favorite.state.value)
            catalog.save(reviewed)

            val uncertain = catalog.state.first { !it.busy }
            assertEquals(1, patches.get())
            assertNull(favorite.state.value.usable)
            assertNull(uncertain.usable)
            assertTrue(uncertain.accessUnconfirmed)
            assertEquals(reviewed.draft, uncertain.draft)
            assertTrue(uncertain.canSave)

            catalog.save(reviewed)
            assertEquals(uncertain, catalog.state.value)
            api.makePrivate(catalog)
            assertEquals(ArtifactAudience.PRIVATE, favorite.state.value.usable?.audience)
        }
    }

    @Test
    fun matchingSiteUpdateClearsTheWarningAndRetiresTheDraft() = runTest {
        withSiteEditors { api, favorite, catalog ->
            api.onVisibility(id) { sitePolicy(id, "organization", "viewer", address) }
            favorite.select(ArtifactAudience.ORGANIZATION)
            favorite.selectRole(ArtifactAudienceRole.VIEWER)
            catalog.select(ArtifactAudience.PRIVATE)
            favorite.save(favorite.state.value)
            catalog.save(catalog.state.value)
            assertEquals(ArtifactLinkPhase.AccessChanged, catalog.state.first { !it.busy }.phase)

            api.makePrivate(favorite)
            val satisfied = catalog.state.value
            assertEquals(ArtifactLinkPhase.Ready, satisfied.phase)
            assertEquals(ArtifactAudience.PRIVATE, satisfied.usable?.audience)
            assertFalse(satisfied.canSave)

            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }
            assertEquals(ArtifactAudience.PUBLIC, favorite.load().audience)
            assertEquals(ArtifactAudience.PUBLIC, catalog.state.value.draft?.audience)
            assertFalse(catalog.state.value.canSave)
        }
    }

    @Test
    fun serverConflictWithholdsBothLinksUntilAFreshReadConfirmsTheSameAccess() = runTest {
        withSiteEditors { api, favorite, catalog ->
            api.onVisibility(id) { MockResponse().setResponseCode(409) }
            favorite.select(ArtifactAudience.PRIVATE)
            val failed = favorite.saveExpectingFailure()
            assertTrue(failed.accessUnconfirmed)
            assertNull(failed.usable)
            assertNull(catalog.state.value.usable)

            api.onVisibility(id) { sitePolicy(id, "public", "viewer", address) }
            assertEquals(ArtifactAudience.PUBLIC, catalog.load().audience)
            val recovered = favorite.state.value
            assertEquals(ArtifactAudience.PUBLIC, recovered.usable?.audience)
            assertEquals(failed.draft, recovered.draft)
            assertTrue(recovered.canSave)
        }
    }

    @Test
    fun rejectedScopeRetryReportsFailureWithoutRestoringUnconfirmedAccess() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val uncertain = api.failSiteSave(favorite)
            assertFalse(uncertain.statusIsError(actionFailed = false))
            for (status in listOf(400, 429)) {
                api.onVisibility(id) {
                    MockResponse().setResponseCode(status).setHeader("Retry-After", "0")
                }
                val rejected = favorite.saveExpectingFailure(ArtifactLinkPhase.SaveRejected)
                assertTrue(rejected.statusIsError(actionFailed = false))
                assertTrue(rejected.canSave)
                assertNull(rejected.usable)
                assertNull(catalog.state.value.usable)
            }
        }
    }

    @Test
    fun failedRolePrecheckKeepsBothLinksUsableWithoutWriting() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") patches.incrementAndGet()
                MockResponse().setResponseCode(500)
            }

            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            val failed = favorite.saveExpectingFailure(ArtifactLinkPhase.PrecheckFailed)
            assertFalse(failed.statusIsError(actionFailed = true))
            assertEquals(0, patches.get())
            assertEquals(ArtifactAudienceRole.VIEWER, failed.usable?.audienceRole)
            assertEquals(ArtifactAudienceRole.VIEWER, catalog.state.value.usable?.audienceRole)
        }
    }

    @Test
    fun visibilityRevokedOnSaveClearsBothSiteLinks() = runTest {
        withSiteEditors { api, favorite, catalog ->
            api.onVisibility(id) { MockResponse().setResponseCode(404) }
            favorite.select(ArtifactAudience.PRIVATE)
            favorite.save(favorite.state.value)
            val result = favorite.state.first { !it.busy }
            assertEquals(ArtifactLinkPhase.Unavailable, result.phase)
            assertNull(catalog.state.value.confirmed)
            assertFalse(catalog.state.value.canEdit)
        }
    }

    @Test
    fun rejectedRoleChangeKeepsBothLinksUsable() = runTest {
        withSiteEditors { api, favorite, catalog ->
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") MockResponse().setResponseCode(400)
                else sitePolicy(id, "public", "viewer", address)
            }

            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            val failed = favorite.saveExpectingFailure(ArtifactLinkPhase.SaveRejected)
            assertTrue(failed.statusIsError(actionFailed = false))
            assertEquals(ArtifactAudienceRole.VIEWER, failed.usable?.audienceRole)
            assertEquals(ArtifactAudienceRole.VIEWER, catalog.state.value.usable?.audienceRole)

            catalog.refresh()
            catalog.state.first { !it.refreshing }
            assertEquals(failed, favorite.state.value)
        }
    }

    @Test
    fun rateLimitedRoleRetryRestoresTheAccessConfirmedByItsPrecheck() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val patches = AtomicInteger()
            api.onVisibility(id) { request ->
                when {
                    request.method == "GET" -> sitePolicy(id, "public", "viewer", address)
                    patches.incrementAndGet() == 1 -> MockResponse().setResponseCode(500)
                    else -> MockResponse().setResponseCode(429).setHeader("Retry-After", "0")
                }
            }
            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            assertTrue(favorite.saveExpectingFailure().accessUnconfirmed)
            assertNull(catalog.state.value.usable)

            val rejected = favorite.saveExpectingFailure(ArtifactLinkPhase.SaveRejected)
            assertTrue(rejected.canSave)
            assertEquals(ArtifactAudienceRole.VIEWER, rejected.usable?.audienceRole)
            assertEquals(ArtifactAudienceRole.VIEWER, catalog.state.value.usable?.audienceRole)
        }
    }

    @Test
    fun cachedReaderKeepsTheNewPolicyWhenItsAddressRefreshFails() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val gate = LatchGate()
            api.onVisibility(id) { sitePolicy(id, "private", "viewer", address) }
            api.onPath("/api/host/sites/fixture/url") {
                gate.hold(5)
                MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
            }
            releaseLatches(gate.release) {
                favorite.refresh()
                catalog.state.first { it.usable?.audience == ArtifactAudience.PRIVATE }
                val pending = favorite.state.value
                assertTrue(pending.refreshing)
                assertEquals(ArtifactAudience.PRIVATE, pending.usable?.audience)
                gate.release.countDown()
                val settled = favorite.state.first { !it.refreshing }
                assertEquals(ArtifactAudience.PRIVATE, settled.usable?.audience)
            }
        }
    }

    @Test
    fun failedPrecheckCannotRestoreSharingAfterAnUnconfirmedWrite() = runTest {
        withSiteEditors { api, favorite, catalog ->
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

            favorite.selectRole(ArtifactAudienceRole.EDITOR)
            for (phase in
                listOf(ArtifactLinkPhase.SaveUnconfirmed, ArtifactLinkPhase.PrecheckFailed)) {
                val failed = favorite.saveExpectingFailure(phase)
                assertFalse(failed.statusIsError(actionFailed = false))
                assertEquals(1, patches.get())
                assertTrue(failed.accessUnconfirmed)
                assertNull(failed.usable)
                assertTrue(catalog.state.value.accessUnconfirmed)
                assertNull(catalog.state.value.usable)
            }
        }
    }

    @Test
    fun failedRefreshKeepsTheDraftEditableUntilAnotherPreviewConfirmsAccess() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val failed = api.failSiteSave(favorite)
            api.onVisibility(id) { MockResponse().setResponseCode(503) }
            favorite.refresh()
            val retry = favorite.state.first { it.phase != ArtifactLinkPhase.Loading }
            assertNull(retry.usable)
            assertTrue(retry.accessUnconfirmed)
            assertTrue(retry.canSave)
            assertEquals(failed.draft, retry.draft)

            api.makePrivate(catalog)
            assertEquals(ArtifactAudience.PRIVATE, favorite.state.value.usable?.audience)
            assertEquals(failed.draft, favorite.state.value.draft)
        }
    }

    @Test
    fun lateAddressFailureKeepsTheAccessConfirmedByAnotherPreview() = runTest {
        withSiteEditors { api, favorite, catalog ->
            val failed = api.failSiteSave(favorite)
            val gate = LatchGate()
            api.onPath("/api/host/sites/fixture/url") {
                gate.hold(5)
                MockResponse().setResponseCode(503)
            }
            releaseLatches(gate.release) {
                favorite.refresh()
                testScheduler.runCurrent()
                assertTrue(gate.started.await(5, TimeUnit.SECONDS))
                api.makePrivate(catalog)
                gate.release.countDown()
                val settled = favorite.state.first { it.phase != ArtifactLinkPhase.Loading }
                assertEquals(ArtifactAudience.PRIVATE, settled.usable?.audience)
                assertEquals(failed.draft, settled.draft)
            }
        }
    }

    @Test
    fun refreshKeepsTheRoleDraftAfterAnUnconfirmedFileOrSiteSave() = runTest {
        val site = ArtifactLinkSource.SiteAlias("fixture", siteId, id)
        val file = ArtifactLinkSource.File(id)
        for (source in listOf(site, file)) {
            ArtifactsTestApi().use { api ->
                val patches = AtomicInteger()
                api.onPath("/api/host/sites/fixture/url") { siteUrlResponse(siteId) }
                api.onVisibility(id) { request ->
                    when {
                        request.method == "PATCH" -> {
                            patches.incrementAndGet()
                            MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        }
                        source == file -> filePolicy(id, "public", "viewer")
                        else -> sitePolicy(id, "public", "viewer", address)
                    }
                }
                val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
                val editor = cache.editor(source)
                editor.load()
                editor.selectRole(ArtifactAudienceRole.EDITOR)
                val failed = editor.saveExpectingFailure()
                assertTrue(failed.accessUnconfirmed)

                assertEquals(ArtifactAudienceRole.VIEWER, editor.load().audienceRole)
                val recovered = editor.state.value
                assertEquals(failed.draft, recovered.draft)
                assertTrue(recovered.canSave)
                assertEquals(1, patches.get())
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
            val failed = file.saveExpectingFailure(ArtifactLinkPhase.PrecheckFailed)
            assertFalse(failed.statusIsError(actionFailed = false))
            assertEquals(initial, failed.usable)
        }
    }

    @Test
    fun rejectedFileRoleRetryKeepsTheRecheckedAddressAndDraft() = runTest {
        ArtifactsTestApi().use { api ->
            api.onVisibility(id) { filePolicy(id, "public", "viewer") }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {})
            val file = cache.editor(ArtifactLinkSource.File(id))
            file.load()
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") MockResponse().setResponseCode(500)
                else filePolicy(id, "public", "viewer")
            }
            file.selectRole(ArtifactAudienceRole.EDITOR)
            assertTrue(file.saveExpectingFailure().accessUnconfirmed)

            val rechecked = "https://app.okou.ai/artifacts/s2"
            api.onVisibility(id) { request ->
                if (request.method == "PATCH") MockResponse().setResponseCode(400)
                else filePolicy(id, "public", "viewer", shareAddress = rechecked)
            }
            val rejected = file.saveExpectingFailure(ArtifactLinkPhase.SaveRejected)
            assertTrue(rejected.canSave)
            assertEquals(rechecked, rejected.usable?.address.toString())
            assertEquals(ArtifactAudienceRole.VIEWER, rejected.usable?.audienceRole)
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

    private suspend fun ArtifactsTestApi.failSiteSave(
        editor: ArtifactLinkEditor,
    ): ArtifactLinkState {
        onVisibility(id) { request ->
            if (request.method == "PATCH") MockResponse().setResponseCode(500)
            else sitePolicy(id, "public", "viewer", address)
        }
        editor.select(ArtifactAudience.ORGANIZATION)
        editor.selectRole(ArtifactAudienceRole.EDITOR)
        val failed = editor.saveExpectingFailure()
        assertTrue(failed.accessUnconfirmed)
        return failed
    }

    private suspend fun ArtifactsTestApi.makePrivate(editor: ArtifactLinkEditor) {
        onVisibility(id) { sitePolicy(id, "private", "viewer", address) }
        editor.select(ArtifactAudience.PRIVATE)
        editor.save(editor.state.value)
        assertEquals(ArtifactAudience.PRIVATE, editor.state.first { !it.busy }.usable?.audience)
    }

    private suspend fun ArtifactLinkEditor.load(): ArtifactLink {
        refresh()
        val loaded = state.first { it.phase != ArtifactLinkPhase.Loading && !it.refreshing }
        return checkNotNull(loaded.usable)
    }

    private suspend fun ArtifactLinkEditor.saveExpectingFailure(
        phase: ArtifactLinkPhase = ArtifactLinkPhase.SaveUnconfirmed,
    ): ArtifactLinkState {
        val draft = state.value.draft
        assertTrue(state.value.canSave)
        save(state.value)
        val failed = state.first { !it.busy }
        assertEquals(phase, failed.phase)
        assertEquals(draft, failed.draft)
        return failed
    }

    private suspend fun TestScope.withSiteEditors(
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
            block(api, favorite, catalog)
        }
    }
}
