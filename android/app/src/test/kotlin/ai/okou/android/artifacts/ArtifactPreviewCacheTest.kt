package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.testImageContext
import androidx.lifecycle.ViewModelStore
import coil3.imageLoader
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
@Config(sdk = [35], application = TestOkouApplication::class)
class ArtifactPreviewCacheTest {
    @Test
    fun reopeningAWebsiteUsesCoilForItsCoverAfterMemoryEviction() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api)
                val png = fixture.sampleImage()
                fixture.siteCoverUrl = api.server.url("/artifact-bytes/site-cover").toString()
                fixture.siteCoverResponse = {
                    MockResponse()
                        .setHeader("Content-Type", "image/png")
                        .setBody(Buffer().write(png))
                }
                fixture.install()
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                model.setActive(true, showCatalog = false)
                val site = model.observePreview(fixture.site.id)
                fun cover(state: ArtifactPreviewState?) =
                    (state?.content as? ArtifactContent.WebsiteCover)?.bitmap

                model.select(fixture.site.id)
                val first = checkNotNull(cover(site.first { cover(it) != null }))
                model.select(null)
                model.select(fixture.site.id)
                assertSame(first, cover(site.value))

                model.select(null)
                checkNotNull(testImageContext().imageLoader.memoryCache).clear()
                model.select(fixture.site.id)
                assertNull(cover(site.value))
                val restored = checkNotNull(cover(site.first { cover(it) != null }))
                assertNotSame(first, restored)
                assertEquals(1, fixture.requestedSiteCovers.size)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }
}
