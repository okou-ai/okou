package ai.okou.android.artifacts

import android.graphics.Bitmap
import android.graphics.Color
import androidx.lifecycle.ViewModelStore
import coil3.imageLoader
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class ArtifactPreviewCacheTest {
    @Test
    fun reopeningAWebsiteUsesCoilForItsCoverAfterMemoryEviction() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ArtifactsTestApi().use { api ->
                val siteId = "10000000-1000-4000-8000-000000000010"
                val png = samplePng()
                val requestedSiteCovers = AtomicInteger()
                val coverUrl = api.server.url("/artifact-bytes/site-cover").toString()
                val siteGrant = api.server.url("/artifact-bytes/site").toString()
                api.commandResponse = { request ->
                    when (request.requestUrl?.encodedPath) {
                        "/api/artifacts/catalog/$siteId" ->
                            artifactJsonResponse(
                                """{"id":"$siteId","title":"Launch site","kind":"hosted-site","createdAt":"2026-04-01T12:00:00.000Z","updatedAt":"2026-04-01T12:00:00.000Z","thumbnail":null,"sourceChatThreadId":null,"site":{"id":"$siteId","slug":"fixture","publicSlug":"fixture","url":"https://fixture.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}}""",
                            )
                        "/api/host/sites/fixture/preview" ->
                            artifactJsonResponse(
                                """{"url":"$siteGrant","expiresAt":null,"previewImageUrl":"$coverUrl"}""",
                            )
                        "/artifact-bytes/site-cover" -> {
                            requestedSiteCovers.incrementAndGet()
                            MockResponse()
                                .setHeader("Content-Type", "image/png")
                                .setBody(Buffer().write(png))
                        }
                        else -> null
                    }
                }
                val model = ArtifactCatalogModel(api.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                val site = model.observePreview(siteId)
                fun cover(state: ArtifactPreviewState?) =
                    (state?.content as? ArtifactContent.WebsiteCover)?.bitmap

                model.select(siteId)
                val first = checkNotNull(cover(site.first { cover(it) != null }))
                model.select(null)
                model.select(siteId)
                assertSame(first, cover(site.value))

                model.select(null)
                checkNotNull(artifactsTestContext().imageLoader.memoryCache).clear()
                model.select(siteId)
                assertNull(cover(site.value))
                val restored = checkNotNull(cover(site.first { cover(it) != null }))
                assertNotSame(first, restored)
                assertEquals(1, requestedSiteCovers.get())
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    private fun samplePng(): ByteArray {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.parseColor("#8D4A35"))
        return ByteArrayOutputStream()
            .also {
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                bitmap.recycle()
            }
            .toByteArray()
    }
}
