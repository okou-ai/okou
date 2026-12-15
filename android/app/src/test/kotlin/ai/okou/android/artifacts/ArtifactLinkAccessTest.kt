package ai.okou.android.artifacts

import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.ArtifactVisibilityAudienceRole
import ai.okou.android.jsonResponse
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
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactLinkAccessTest {
    @Test
    fun backgroundRefreshKeepsConfirmedAccessUsableAndUpdatesSilently() = runTest {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000101"
            val secondStarted = CountDownLatch(1)
            val releaseSecond = CountDownLatch(1)
            val reads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$id/visibility") {
                    when (reads.incrementAndGet()) {
                        1 -> filePolicy(id, "private")
                        else -> {
                            secondStarted.countDown()
                            check(releaseSecond.await(10, TimeUnit.SECONDS))
                            filePolicy(id, "public", "viewer")
                        }
                    }
                } else previous(request)
            }
            val editor = editor(api, ArtifactLinkSource.File(id))
            try {
                editor.refresh()
                val first = editor.state.first { it.phase == ArtifactLinkPhase.Ready }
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
            } finally {
                releaseSecond.countDown()
            }
        }
    }

    @Test
    fun transientBackgroundRefreshFailureKeepsConfirmedAccessUsable() = runTest {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000102"
            val reads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$id/visibility") {
                    if (reads.incrementAndGet() == 1) filePolicy(id, "organization", "viewer")
                    else MockResponse().setResponseCode(503).setHeader("Retry-After", "0")
                } else previous(request)
            }
            val editor = editor(api, ArtifactLinkSource.File(id))
            editor.refresh()
            val initial = editor.state.first { it.phase == ArtifactLinkPhase.Ready }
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
            ChatListApiFixture().use { api ->
                val id = "10000000-1000-4000-8000-000000000$status"
                val reads = AtomicInteger()
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.path == "/api/artifacts/$id/visibility") {
                        if (reads.incrementAndGet() == 1) filePolicy(id, "public")
                        else MockResponse().setResponseCode(status)
                    } else previous(request)
                }
                val editor = editor(api, ArtifactLinkSource.File(id))
                editor.refresh()
                editor.state.first { it.phase == ArtifactLinkPhase.Ready }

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
        ChatListApiFixture().use { api ->
            val siteId = "10000000-1000-4000-8000-000000000104"
            val otherSiteId = "10000000-1000-4000-8000-000000000199"
            val reads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/host/sites/fixture/url" -> {
                        val returnedId = if (reads.incrementAndGet() == 1) siteId else otherSiteId
                        jsonResponse(
                            """{"siteId":"$returnedId","publicSlug":"fixture","url":"https://fixture.okou.app/","isActive":true,"effectiveUrl":"https://launch.example.com/"}""",
                        )
                    }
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
            editor.refresh()
            val initial = editor.state.first { it.phase == ArtifactLinkPhase.Ready }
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
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000105"
            val secondReadStarted = CountDownLatch(1)
            val releaseSecondRead = CountDownLatch(1)
            val reads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$id/visibility") {
                    if (request.method == "PATCH") {
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    } else if (reads.incrementAndGet() == 1) {
                        filePolicy(id, "private")
                    } else {
                        secondReadStarted.countDown()
                        check(releaseSecondRead.await(10, TimeUnit.SECONDS))
                        filePolicy(id, "public")
                    }
                } else previous(request)
            }
            val editor = editor(api, ArtifactLinkSource.File(id))
            try {
                editor.refresh()
                editor.state.first { it.phase == ArtifactLinkPhase.Ready }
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
            } finally {
                releaseSecondRead.countDown()
            }
        }
    }

    @Test
    fun saveCancelsInFlightBackgroundRefreshAndIgnoresStaleResult() = runTest {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000106"
            val refreshStarted = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val reads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$id/visibility") {
                    if (request.method == "PATCH") {
                        filePolicy(id, "public")
                    } else if (reads.incrementAndGet() == 1) {
                        filePolicy(id, "private")
                    } else {
                        refreshStarted.countDown()
                        check(releaseRefresh.await(10, TimeUnit.SECONDS))
                        filePolicy(id, "private")
                    }
                } else previous(request)
            }
            val editor = editor(api, ArtifactLinkSource.File(id))
            try {
                editor.refresh()
                editor.state.first { it.phase == ArtifactLinkPhase.Ready }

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
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun backgroundRefreshPreservesActiveDraftAndNormalizesIncompatibleRole() = runTest {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000107"
            val refreshStarted = CountDownLatch(1)
            val releaseRefresh = CountDownLatch(1)
            val reads = AtomicInteger()
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$id/visibility") {
                    when (reads.incrementAndGet()) {
                        1 -> filePolicy(id, "public", "viewer")
                        2 -> {
                            refreshStarted.countDown()
                            check(releaseRefresh.await(10, TimeUnit.SECONDS))
                            filePolicy(id, "public", "viewer")
                        }
                        else -> filePolicy(id, "private", "viewer")
                    }
                } else previous(request)
            }
            val editor = editor(api, ArtifactLinkSource.File(id))
            try {
                editor.refresh()
                editor.state.first { it.phase == ArtifactLinkPhase.Ready }

                // Same server state preserves active draft edit.
                editor.refresh()
                testScheduler.runCurrent()
                assertTrue(refreshStarted.await(10, TimeUnit.SECONDS))
                editor.selectRole(ArtifactVisibilityAudienceRole.EDITOR)
                assertEquals(
                    ArtifactAccessDraft(
                        ArtifactAudience.PUBLIC,
                        ArtifactVisibilityAudienceRole.EDITOR,
                    ),
                    editor.state.value.draft,
                )
                releaseRefresh.countDown()
                val sameServer = editor.state.first { !it.refreshing }
                assertEquals(
                    ArtifactAccessDraft(
                        ArtifactAudience.PUBLIC,
                        ArtifactVisibilityAudienceRole.EDITOR,
                    ),
                    sameServer.draft,
                )

                // Server switching to private normalizes PUBLIC/EDITOR to PUBLIC/VIEWER.
                editor.refresh()
                val changedServer = editor.state.first { !it.refreshing && reads.get() == 3 }
                assertEquals(ArtifactAudience.PRIVATE, changedServer.confirmed?.audience)
                assertEquals(
                    ArtifactAccessDraft(
                        ArtifactAudience.PUBLIC,
                        ArtifactVisibilityAudienceRole.VIEWER,
                    ),
                    changedServer.draft,
                )
            } finally {
                releaseRefresh.countDown()
            }
        }
    }

    @Test
    fun catalogWebsiteLookupRunsUrlAndVisibilityInParallel() = runTest {
        ChatListApiFixture().use { api ->
            val siteId = "10000000-1000-4000-8000-000000000108"
            val bothArrived = CountDownLatch(2)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                when (request.requestUrl?.encodedPath) {
                    "/api/host/sites/fixture/url" -> {
                        bothArrived.countDown()
                        check(bothArrived.await(5, TimeUnit.SECONDS))
                        jsonResponse(
                            """{"siteId":"$siteId","publicSlug":"fixture","url":"https://fixture.okou.app/","isActive":true,"effectiveUrl":"https://launch.example.com/"}""",
                        )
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
            val link = api.service.artifacts.links.read(source)
            assertEquals("https://launch.example.com/", link.address.toString())
            assertEquals(ArtifactAudience.ORGANIZATION, link.audience)
            assertEquals("Launch team", link.organization)
            assertEquals(ArtifactLinkVersion.CurrentSite, link.version)
            assertEquals(ArtifactVisibilityAudienceRole.VIEWER, link.audienceRole)
        }
    }

    @Test
    fun linkEditorCacheReusesEvictsLeastRecentlyUsedAndInvalidatesOnDenial() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        val blockedRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        try {
            ChatListApiFixture().use { api ->
                try {
                    val evictedSource =
                        ArtifactLinkSource.File("10000000-1000-4000-8000-000000000000")
                    val previous = api.commandResponse
                    api.commandResponse = { request ->
                        if (request.path == "/api/artifacts/${evictedSource.id}/visibility") {
                            blockedRead.countDown()
                            check(releaseRead.await(10, TimeUnit.SECONDS))
                            filePolicy(evictedSource.id, "private")
                        } else previous(request)
                    }
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)

                    val first = model.linkEditor(evictedSource)
                    assertSame(first, model.linkEditor(evictedSource))
                    first.refresh()
                    testScheduler.runCurrent()
                    assertTrue(blockedRead.await(10, TimeUnit.SECONDS))
                    assertEquals(ArtifactLinkPhase.Loading, first.state.value.phase)

                    val kept = ArtifactLinkSource.File("10000000-1000-4000-8000-000000000001")
                    val previousHandler = api.commandResponse
                    api.commandResponse = { request ->
                        if (request.path == "/api/artifacts/${kept.id}/visibility")
                            filePolicy(kept.id, "public")
                        else previousHandler(request)
                    }
                    val keptEditor = model.linkEditor(kept)
                    keptEditor.refresh()
                    assertEquals(
                        ArtifactAudience.PUBLIC,
                        keptEditor.state
                            .first { it.phase == ArtifactLinkPhase.Ready }
                            .usable
                            ?.audience,
                    )
                    for (index in 2..MaxCachedLinkEditors) {
                        model.linkEditor(
                            ArtifactLinkSource.File(
                                "10000000-1000-4000-8000-" + index.toString().padStart(12, '0'),
                            ),
                        )
                    }

                    // Evicting the oldest entry cancels its in-flight read and returns a fresh
                    // editor.
                    assertEquals(ArtifactLinkPhase.Idle, first.state.value.phase)
                    assertSame(keptEditor, model.linkEditor(kept))
                    assertNotSame(first, model.linkEditor(evictedSource))

                    // Denial invalidation clears confirmed access even on an already-held editor.
                    model.evictDeniedCatalogs()
                    assertEquals(ArtifactLinkPhase.Idle, keptEditor.state.value.phase)
                    assertNull(keptEditor.state.value.usable)
                    assertNotSame(keptEditor, model.linkEditor(kept))
                } finally {
                    releaseRead.countDown()
                }
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun resetDraftClearsAbandonedEditWithoutClearingUnconfirmedSave() = runTest {
        ChatListApiFixture().use { api ->
            val id = "10000000-1000-4000-8000-000000000110"
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$id/visibility") {
                    if (request.method == "PATCH")
                        MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                    else filePolicy(id, "private")
                } else previous(request)
            }
            val editor = editor(api, ArtifactLinkSource.File(id))
            editor.refresh()
            editor.state.first { it.phase == ArtifactLinkPhase.Ready }

            editor.select(ArtifactAudience.PUBLIC)
            assertEquals(ArtifactAudience.PUBLIC, editor.state.value.draft?.audience)
            editor.resetDraft()
            assertEquals(ArtifactAudience.PRIVATE, editor.state.value.draft?.audience)

            editor.select(ArtifactAudience.PUBLIC)
            editor.save()
            val failed = editor.state.first { it.phase == ArtifactLinkPhase.SaveFailed }
            assertTrue(failed.accessUnconfirmed)
            editor.resetDraft()
            assertEquals(ArtifactLinkPhase.SaveFailed, editor.state.value.phase)
            assertTrue(editor.state.value.accessUnconfirmed)
            assertEquals(ArtifactAudience.PUBLIC, editor.state.value.draft?.audience)
            assertNotNull(editor.state.value.confirmed)
        }
    }

    @Test
    fun sharedLinkCacheSharesConfirmedAccessAndInvalidationAcrossModels() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val id = "10000000-1000-4000-8000-000000000111"
                val source = ArtifactLinkSource.File(id)
                val previous = api.commandResponse
                api.commandResponse = { request ->
                    if (request.path == "/api/artifacts/$id/visibility") {
                        filePolicy(id, "public", "viewer")
                    } else previous(request)
                }
                val chatArtifacts = ArtifactCatalogModel(api.service.artifacts) { throw it }
                val workspaceArtifacts =
                    ArtifactCatalogModel(
                        api.service.artifacts,
                        sharedInlineImages = chatArtifacts.inlineImages,
                        sharedLinkEditors = chatArtifacts.linkEditors,
                    ) {
                        throw it
                    }
                val documentOverlay =
                    workspaceArtifacts.documentOverlayModel(
                        ArtifactPreviewVisit(
                            threadId = null,
                            entries =
                                listOf(ArtifactPreviewEntry(source = id, description = "Image")),
                            start = 0,
                        ),
                    )
                owners.put("chat-artifacts", chatArtifacts)
                owners.put("artifacts", workspaceArtifacts)
                owners.put("document-overlay", documentOverlay)

                val chatEditor = chatArtifacts.linkEditor(source)
                assertSame(chatEditor, workspaceArtifacts.linkEditor(source))
                assertSame(chatEditor, documentOverlay.linkEditor(source))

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
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun linkCacheTrimRetainsNewlyCreatedEntryWhenExistingEntriesAreBusy() = runTest {
        ChatListApiFixture().use { api ->
            val firstId = "10000000-1000-4000-8000-000000000112"
            val secondId = "10000000-1000-4000-8000-000000000113"
            val releaseSave = CountDownLatch(1)
            val saveStarted = CountDownLatch(1)
            val previous = api.commandResponse
            api.commandResponse = { request ->
                if (request.path == "/api/artifacts/$firstId/visibility") {
                    if (request.method == "PATCH") {
                        saveStarted.countDown()
                        check(releaseSave.await(5, TimeUnit.SECONDS))
                        filePolicy(firstId, "public", "viewer")
                    } else filePolicy(firstId, "private")
                } else previous(request)
            }
            val cache =
                ArtifactLinkCache(api.service.artifacts.links, backgroundScope, {}, maxEntries = 1)
            try {
                val first = ArtifactLinkSource.File(firstId)
                val second = ArtifactLinkSource.File(secondId)
                val firstEditor = cache.editor(first)
                firstEditor.refresh()
                firstEditor.state.first { it.phase == ArtifactLinkPhase.Ready }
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

    private fun TestScope.editor(api: ChatListApiFixture, source: ArtifactLinkSource) =
        ArtifactLinkEditor(source, api.service.artifacts.links, backgroundScope) {}

    private fun filePolicy(id: String, audience: String, role: String? = null): MockResponse {
        val share = if (audience == "private") "null" else "\"https://app.okou.ai/artifacts/s1\""
        val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
        return jsonResponse(
            """{"artifactId":"$id","kind":"file","visibility":"$audience"$grant,"ownerUrl":"https://app.okou.ai/artifacts/o1","shareUrl":$share,"shortUrl":$share,"organization":{"id":"org","name":"Launch team"}}""",
        )
    }

    private fun sitePolicy(
        id: String,
        audience: String,
        role: String?,
        address: String,
    ): MockResponse {
        val share = if (audience == "private") "null" else "\"$address\""
        val grant = role?.let { ""","audienceRole":"$it"""" }.orEmpty()
        return jsonResponse(
            """{"artifactId":"$id","kind":"hosted-site","visibility":"$audience"$grant,"ownerUrl":"$address","shareUrl":$share,"shortUrl":$share,"organization":{"id":"org","name":"Launch team"}}""",
        )
    }
}
