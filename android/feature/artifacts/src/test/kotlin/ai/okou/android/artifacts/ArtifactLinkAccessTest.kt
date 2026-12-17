package ai.okou.android.artifacts

import ai.okou.android.api.generated.ArtifactVisibilityAudienceRole
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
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
        val secondStarted = CountDownLatch(1)
        val releaseSecond = CountDownLatch(1)
        val reads = AtomicInteger()
        withFileEditor(
            id = id,
            onFinally = { releaseSecond.countDown() },
            visibility = {
                when (reads.incrementAndGet()) {
                    1 -> filePolicy(id, "private")
                    else -> {
                        secondStarted.countDown()
                        check(releaseSecond.await(10, TimeUnit.SECONDS))
                        filePolicy(id, "public", "viewer")
                    }
                }
            },
        ) { editor ->
            val first = editor.refreshReady()
            assertEquals(ArtifactAudience.PRIVATE, first.usable?.audience)
            assertFalse(first.refreshing)

            editor.refresh()
            testScheduler.runCurrent()
            assertTrue(secondStarted.await(10, TimeUnit.SECONDS))
            val inFlight = editor.state.value
            assertEquals(ArtifactLinkPhase.Ready, inFlight.phase)
            assertTrue(inFlight.refreshing)
            assertEquals(ArtifactAudience.PRIVATE, inFlight.usable?.audience)

            releaseSecond.countDown()
            val updated = editor.state.first { !it.refreshing }
            assertEquals(ArtifactLinkPhase.Ready, updated.phase)
            assertEquals(ArtifactAudience.PUBLIC, updated.usable?.audience)
            assertEquals(ArtifactVisibilityAudienceRole.VIEWER, updated.usable?.audienceRole)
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
                assertNull(revoked.confirmed)
                assertNull(revoked.usable)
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
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/host/sites/fixture/url" ->
                        siteUrlResponse(if (reads.incrementAndGet() == 1) siteId else otherSiteId)
                    "/api/artifacts/$siteId/visibility" ->
                        sitePolicy(siteId, "public", "viewer", "https://launch.example.com/")
                    else -> previous(request)
                }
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
            assertNull(failed.confirmed)
            assertNull(failed.usable)
            assertFalse(failed.refreshing)
        }
    }

    @Test
    fun unconfirmedSaveForcesBlockingReloadOnNextRefresh() = runTest {
        val id = artifactId(105)
        val secondReadStarted = CountDownLatch(1)
        val releaseSecondRead = CountDownLatch(1)
        val reads = AtomicInteger()
        withFileEditor(
            id = id,
            onFinally = { releaseSecondRead.countDown() },
            visibility = { request ->
                when {
                    request.method == "PATCH" ->
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    reads.incrementAndGet() == 1 -> filePolicy(id, "private")
                    else -> {
                        secondReadStarted.countDown()
                        check(releaseSecondRead.await(10, TimeUnit.SECONDS))
                        filePolicy(id, "public")
                    }
                }
            },
        ) { editor ->
            editor.refreshReady()
            editor.select(ArtifactAudience.PUBLIC)
            editor.save()
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.SaveFailed }
            assertTrue(failed.accessUnconfirmed)
            assertNull(failed.usable)

            editor.refresh()
            testScheduler.runCurrent()
            assertTrue(secondReadStarted.await(10, TimeUnit.SECONDS))
            val reloading = editor.state.value
            assertEquals(ArtifactLinkPhase.Loading, reloading.phase)
            assertFalse(reloading.refreshing)
            assertNull(reloading.usable)

            releaseSecondRead.countDown()
            val recovered = editor.state.first { it.phase == ArtifactLinkPhase.Ready }
            assertFalse(recovered.accessUnconfirmed)
            assertEquals(ArtifactAudience.PUBLIC, recovered.usable?.audience)
        }
    }

    @Test
    fun saveCancelsInFlightBackgroundRefreshAndIgnoresStaleResult() = runTest {
        val id = artifactId(106)
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val reads = AtomicInteger()
        withFileEditor(
            id = id,
            onFinally = { releaseRefresh.countDown() },
            visibility = { request ->
                when {
                    request.method == "PATCH" -> filePolicy(id, "public")
                    reads.incrementAndGet() == 1 -> filePolicy(id, "private")
                    else -> {
                        refreshStarted.countDown()
                        check(releaseRefresh.await(10, TimeUnit.SECONDS))
                        filePolicy(id, "private")
                    }
                }
            },
        ) { editor ->
            editor.refreshReady()

            editor.refresh()
            testScheduler.runCurrent()
            assertTrue(refreshStarted.await(10, TimeUnit.SECONDS))
            assertTrue(editor.state.value.refreshing)

            editor.select(ArtifactAudience.PUBLIC)
            editor.save()
            val saved = editor.state.first { it.confirmed?.audience == ArtifactAudience.PUBLIC }
            assertEquals(ArtifactLinkPhase.Ready, saved.phase)
            assertFalse(saved.refreshing)

            releaseRefresh.countDown()
            testScheduler.advanceUntilIdle()
            assertEquals(ArtifactAudience.PUBLIC, editor.state.value.confirmed?.audience)
            assertEquals(ArtifactLinkPhase.Ready, editor.state.value.phase)
        }
    }

    @Test
    fun backgroundRefreshPreservesActiveDraftAndNormalizesIncompatibleRole() = runTest {
        val id = artifactId(107)
        val refreshStarted = CountDownLatch(1)
        val releaseRefresh = CountDownLatch(1)
        val reads = AtomicInteger()
        withFileEditor(
            id = id,
            onFinally = { releaseRefresh.countDown() },
            visibility = {
                when (reads.incrementAndGet()) {
                    1 -> filePolicy(id, "public", "viewer")
                    2 -> {
                        refreshStarted.countDown()
                        check(releaseRefresh.await(10, TimeUnit.SECONDS))
                        filePolicy(id, "public", "viewer")
                    }
                    else -> filePolicy(id, "private", "viewer")
                }
            },
        ) { editor ->
            editor.refreshReady()

            // Same server state preserves active draft edit.
            editor.refresh()
            testScheduler.runCurrent()
            assertTrue(refreshStarted.await(10, TimeUnit.SECONDS))
            editor.selectRole(ArtifactVisibilityAudienceRole.EDITOR)
            val editorDraft =
                ArtifactAccessDraft(ArtifactAudience.PUBLIC, ArtifactVisibilityAudienceRole.EDITOR)
            assertEquals(editorDraft, editor.state.value.draft)
            releaseRefresh.countDown()
            assertEquals(editorDraft, editor.state.first { !it.refreshing }.draft)

            // Server switching to private normalizes PUBLIC/EDITOR to PUBLIC/VIEWER.
            editor.refresh()
            val changedServer = editor.state.first { !it.refreshing && reads.get() == 3 }
            assertEquals(ArtifactAudience.PRIVATE, changedServer.confirmed?.audience)
            assertEquals(
                ArtifactAccessDraft(ArtifactAudience.PUBLIC, ArtifactVisibilityAudienceRole.VIEWER),
                changedServer.draft,
            )
        }
    }

    @Test
    fun catalogWebsiteLookupRunsUrlAndVisibilityInParallel() = runTest {
        ArtifactsTestApi().use { api ->
            val siteId = artifactId(108)
            val bothArrived = CountDownLatch(2)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/host/sites/fixture/url" -> {
                        bothArrived.countDown()
                        check(bothArrived.await(5, TimeUnit.SECONDS))
                        siteUrlResponse(siteId)
                    }
                    "/api/artifacts/$siteId/visibility" -> {
                        bothArrived.countDown()
                        check(bothArrived.await(5, TimeUnit.SECONDS))
                        sitePolicy(siteId, "organization", "viewer", "https://launch.example.com/")
                    }
                    else -> previous(request)
                }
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
            assertEquals(ArtifactVisibilityAudienceRole.VIEWER, link.audienceRole)
        }
    }

    @Test
    fun linkEditorCacheReusesEvictsLeastRecentlyUsedAndInvalidatesOnDenial() = runTest {
        val blockedRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        withMainViewModels(onFinally = { releaseRead.countDown() }) { api, owners ->
            val evictedSource = ArtifactLinkSource.File(artifactId(0))
            val kept = ArtifactLinkSource.File(artifactId(1))
            api.onVisibility(evictedSource.id) {
                blockedRead.countDown()
                check(releaseRead.await(10, TimeUnit.SECONDS))
                filePolicy(evictedSource.id, "private")
            }
            api.onVisibility(kept.id) { filePolicy(kept.id, "public") }
            val model = ArtifactCatalogModel(api.artifacts) { throw it }
            owners.put("catalog", model)

            val first = model.linkEditor(evictedSource)
            assertSame(first, model.linkEditor(evictedSource))
            first.refresh()
            testScheduler.runCurrent()
            assertTrue(blockedRead.await(10, TimeUnit.SECONDS))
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
    fun sharedLinkCacheSharesConfirmedAccessAndInvalidationAcrossModels() = runTest {
        withMainViewModels { api, owners ->
            val id = artifactId(111)
            val source = ArtifactLinkSource.File(id)
            api.onVisibility(id) { filePolicy(id, "public", "viewer") }
            val chatArtifacts = ArtifactCatalogModel(api.artifacts) { throw it }
            val workspaceArtifacts =
                ArtifactCatalogModel(
                    api.artifacts,
                    sharedInlineImages = chatArtifacts.inlineImages,
                    sharedLinkEditors = chatArtifacts.linkEditors,
                ) {
                    throw it
                }
            owners.put("chat-artifacts", chatArtifacts)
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
    }

    @Test
    fun linkCacheTrimRetainsNewlyCreatedEntryWhenExistingEntriesAreBusy() = runTest {
        val firstId = artifactId(112)
        val secondId = artifactId(113)
        val releaseSave = CountDownLatch(1)
        val saveStarted = CountDownLatch(1)
        ArtifactsTestApi().use { api ->
            api.onVisibility(firstId) { request ->
                if (request.method == "PATCH") {
                    saveStarted.countDown()
                    check(releaseSave.await(5, TimeUnit.SECONDS))
                    filePolicy(firstId, "public", "viewer")
                } else filePolicy(firstId, "private")
            }
            val cache = ArtifactLinkCache(api.artifacts.links, backgroundScope, {}, maxEntries = 1)
            try {
                val first = ArtifactLinkSource.File(firstId)
                val second = ArtifactLinkSource.File(secondId)
                val firstEditor = cache.editor(first)
                firstEditor.refreshReady()
                firstEditor.select(ArtifactAudience.PUBLIC)
                firstEditor.save()
                testScheduler.runCurrent()
                assertTrue(saveStarted.await(5, TimeUnit.SECONDS))
                assertTrue(firstEditor.state.value.busy)

                val secondEditor = cache.editor(second)
                assertSame(firstEditor, cache.editor(first))
                assertSame(secondEditor, cache.editor(second))

                releaseSave.countDown()
                firstEditor.state.first { it.phase == ArtifactLinkPhase.Ready }
            } finally {
                releaseSave.countDown()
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

    private fun artifactId(suffix: Int) =
        "10000000-1000-4000-8000-${suffix.toString().padStart(12, '0')}"

    private fun ArtifactsTestApi.onVisibility(
        id: String,
        handler: (RecordedRequest) -> MockResponse,
    ) {
        val previous = commandResponse
        commandResponse = { request ->
            if (request.path == "/api/artifacts/$id/visibility") handler(request)
            else previous(request)
        }
    }

    private suspend fun TestScope.withFileEditor(
        id: String,
        onFinally: () -> Unit = {},
        visibility: (RecordedRequest) -> MockResponse,
        block: suspend (ArtifactLinkEditor) -> Unit,
    ) {
        ArtifactsTestApi().use { api ->
            api.onVisibility(id, visibility)
            try {
                block(editor(api, ArtifactLinkSource.File(id)))
            } finally {
                onFinally()
            }
        }
    }

    private suspend fun TestScope.withMainViewModels(
        onFinally: () -> Unit = {},
        block: suspend (ArtifactsTestApi, ViewModelStore) -> Unit,
    ) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ArtifactsTestApi().use { api ->
                try {
                    block(api, owners)
                } finally {
                    onFinally()
                }
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    private suspend fun ArtifactLinkEditor.refreshReady(): ArtifactLinkState {
        refresh()
        return state.first { it.phase == ArtifactLinkPhase.Ready }
    }

    private fun TestScope.editor(api: ArtifactsTestApi, source: ArtifactLinkSource) =
        ArtifactLinkEditor(source, api.artifacts.links, backgroundScope) {}

    private fun siteUrlResponse(siteId: String) =
        artifactJsonResponse(
            """{"siteId":"$siteId","publicSlug":"fixture","url":"https://fixture.okou.app/","isActive":true,"effectiveUrl":"https://launch.example.com/"}""",
        )

    private fun filePolicy(id: String, audience: String, role: String? = null) =
        visibilityPolicy(
            id,
            "file",
            audience,
            role,
            "https://app.okou.ai/artifacts/o1",
            "https://app.okou.ai/artifacts/s1",
        )

    private fun sitePolicy(id: String, audience: String, role: String?, address: String) =
        visibilityPolicy(id, "hosted-site", audience, role, address, address)

    private fun visibilityPolicy(
        id: String,
        kind: String,
        audience: String,
        role: String?,
        ownerUrl: String,
        shareAddress: String,
    ): MockResponse {
        val share = if (audience == "private") "null" else "\"$shareAddress\""
        val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
        return artifactJsonResponse(
            """{"artifactId":"$id","kind":"$kind","visibility":"$audience"$grant,"ownerUrl":"$ownerUrl","shareUrl":$share,"shortUrl":$share,"organization":{"id":"org","name":"Launch team"}}""",
        )
    }
}
