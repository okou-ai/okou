package ai.okou.android.artifacts

import ai.okou.android.*
import ai.okou.android.artifacts.ArtifactContent as Content
import ai.okou.android.artifacts.ArtifactKind as Kind
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactPdfPreviewCatalogTest {
    private val createdAt = "2026-12-10T10:00:00.000Z"

    private fun ArtifactsTestApi.catalogFile(
        id: String,
        title: String,
        filename: String,
        fileId: String = "file-$filename",
        url: String = server.url("/artifact-bytes/$filename").toString(),
        contentType: String = "application/pdf",
        size: Long = 64,
        updatedAt: String = createdAt,
        previewImageUrl: String? = null,
    ) =
        server.fileDetailResponse(
            id,
            title,
            TEST_CHAT_PERSONAL,
            filename = filename,
            fileId = fileId,
            fileUrl = url,
            contentType = contentType,
            size = size,
            createdAt = createdAt,
            updatedAt = updatedAt,
            previewImageUrl = previewImageUrl,
        )

    private suspend fun ArtifactCatalogModel.awaitPdfSource(id: String): ArtifactPdfFile =
        (awaitContent<Content.Pdf>(id).content as Content.Pdf).source

    private fun ArtifactsTestApi.versionedPdf(
        id: String,
        version: Int,
        request: Int = 1,
    ): MockResponse {
        fun signed(path: String) =
            server.url("/artifact-bytes/$path?X-Amz-Signature=sig$request").toString()
        return catalogFile(
            id,
            "Version $version read $request",
            "spec.pdf",
            "file-v$version",
            signed("spec-v$version.pdf"),
            updatedAt = if (version == 1) createdAt else "2026-12-10T10:05:00.000Z",
            previewImageUrl = signed("cover.png"),
        )
    }

    @Test
    fun closedPdfReopensCleanlyAfterReplacementOrTypeChange() = withPreviewCatalog { api, model ->
        val artifactId = "10000000-1000-4000-8000-000000000104"
        fun reopen(detail: () -> MockResponse) {
            model.select(null)
            api.onPath("/api/artifacts/catalog/$artifactId") { detail() }
            model.select(artifactId)
        }
        api.onPath("/artifact-bytes/spec-v1.pdf") { MockResponse().setBody("%PDF-v1") }
        api.onPath("/artifact-bytes/spec-v2.pdf") { MockResponse().setBody("%PDF-v2") }
        reopen { api.versionedPdf(artifactId, 1) }
        val original = model.awaitPdfSource(artifactId)
        assertEquals("%PDF-v1", original.file.readText())
        reopen { api.versionedPdf(artifactId, 2) }
        val replaced = model.awaitPdfSource(artifactId)
        assertNotEquals(original.cacheKey, replaced.cacheKey)
        assertEquals("%PDF-v2", replaced.file.readText())

        api.onPath("/artifact-bytes/closed.png") { MockResponse().setBody("PNG") }
        reopen {
            """{"id":"$artifactId","title":"Doc Image","kind":"image","createdAt":"$createdAt","updatedAt":"2026-12-10T10:08:00.000Z","sourceChatThreadId":"$TEST_CHAT_PERSONAL","thumbnail":null,"model":null,"provider":null,"file":{"id":"file-closed-img","filename":"doc.png","contentType":"image/png","size":16,"url":"${api.server.url("/artifact-bytes/closed.png")}","previewImageUrl":null}}"""
                .toJsonResponse()
        }
        assertEquals(Kind.Image, model.awaitContent<Content.OriginalImage>(artifactId).item?.kind)

        reopen { api.versionedPdf(artifactId, 2) }
        model.awaitPdfSource(artifactId)
        api.onPath("/api/host/sites/fixture/preview") {
            sitePreviewResponse("https://fixture.okou.app/")
        }
        reopen { websiteDetail(artifactId, "Deck Site", "fixture") }
        assertEquals(Kind.Website, model.awaitContent<Content.HostedWeb>(artifactId).item?.kind)
    }

    @Test fun queuedRefreshKeepsTheNewPdfAvailableToTheViewer() = checkPdfRefresh(duringLoad = true)

    @Test
    fun refreshAfterPdfLoadKeepsTheFileUntilTheViewerMounts() = checkPdfRefresh(duringLoad = false)

    private fun checkPdfRefresh(duringLoad: Boolean) =
        checkRefreshBeforeViewerPin(
            duringLoad,
            "queued.pdf",
            "application/pdf",
            "%PDF-1.7 queued",
        ) {
            (it as Content.Pdf).source
        }

    @Test
    fun queuedRefreshKeepsTheNewImageAvailableToTheViewer() = checkImageRefresh(duringLoad = true)

    @Test
    fun refreshAfterImageLoadKeepsTheFileUntilTheViewerMounts() =
        checkImageRefresh(duringLoad = false)

    private fun checkImageRefresh(duringLoad: Boolean) =
        checkRefreshBeforeViewerPin(duringLoad, "queued.png", "image/png", "PNG") {
            (it as Content.OriginalImage).source
        }

    private fun checkRefreshBeforeViewerPin(
        duringLoad: Boolean,
        filename: String,
        contentType: String,
        body: String,
        sourceOf: (Content) -> PinnedDiskFile,
    ) {
        val id = "10000000-1000-4000-8000-000000000110"
        val attempts = AtomicInteger()
        val started = Channel<Int>(Channel.UNLIMITED)
        val first = CountDownLatch(1)
        val followUp = CountDownLatch(1)
        withPreviewCatalog { api, model ->
            api.onPath("/api/artifacts/catalog/$id") {
                val attempt = attempts.incrementAndGet()
                check(started.trySend(attempt).isSuccess)
                when (attempt) {
                    1 -> {
                        check(first.await(8, TimeUnit.SECONDS))
                        api.catalogFile(id, filename, filename, contentType = contentType)
                    }
                    in 2..4 -> {
                        check(followUp.await(8, TimeUnit.SECONDS))
                        MockResponse().setResponseCode(503)
                    }
                    else -> MockResponse().setResponseCode(403)
                }
            }
            api.onPath("/artifact-bytes/$filename") {
                MockResponse().setBody(body)
            }

            releaseLatches(first, followUp) {
                val preview = model.observePreview(id)
                model.select(id)
                assertEquals(1, started.receive())
                if (duringLoad) model.previewStore.refreshActivePreviews()
                first.countDown()
                val content = checkNotNull(preview.first { it?.content != null }?.content)
                if (!duringLoad) {
                    runCurrent()
                    model.previewStore.refreshActivePreviews()
                }
                assertEquals(2, started.receive())

                // The viewer has not mounted yet. Its first pin must still succeed.
                assertSame(content, preview.value?.content)
                val source = sourceOf(content)
                checkNotNull(source.pin()).use { assertEquals(body, source.file.readText()) }
                followUp.countDown()
                assertSame(content, model.awaitProblem(id, ArtifactProblem.Temporary).content)
                assertEquals(4, attempts.get())
                checkNotNull(source.pin()).close()

                model.previewStore.refreshActivePreviews()
                val denied = model.awaitProblem(id, ArtifactProblem.Denied)
                assertAllNull(denied.content, denied.access)
                runCurrent()
                assertNull(source.pin())
                assertEquals(5, attempts.get())
            }
        }
    }
}
