package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_IN_PROJECT
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.testImageContext
import androidx.lifecycle.ViewModelStore
import coil3.imageLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
    fun backPeeksDoNotPromoteOldCatalogsOrDocuments() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api, extraFiles = 2).apply { install() }
                val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                owners.put("catalog", model)
                val queries = (1..9).map { ArtifactQuery(keyword = "reference $it") }
                model.setActive(true, queries.first())
                for (query in queries) {
                    if (query == queries.last()) {
                        assertNotNull(model.peekCachedCatalog(queries.first())?.page)
                    }
                    model.query(query, debounce = false)
                    model.state.first { it.query == query && it.reading == null }
                }
                assertNull(model.peekCachedCatalog(queries.first()))
                assertNotNull(model.peekCachedCatalog(queries[1])?.page)

                val files =
                    listOf(fixture.summary, fixture.checklist) + fixture.allItems.takeLast(2)
                for (file in files) {
                    if (file == files.last()) {
                        assertNotNull(model.peekCachedPreview(files.first().id)?.content)
                    }
                    model.select(file.id)
                    val loaded =
                        model.state.first {
                            val preview = it.preview
                            preview != null &&
                                preview.id == file.id &&
                                (preview.content != null || preview.problem != null)
                        }
                    assertNotNull(loaded.preview?.content)
                }
                assertNull(model.peekCachedPreview(files.first().id))
                assertNotNull(model.peekCachedPreview(files[1].id)?.content)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backgroundAccessLossKeepsPreviewsFromOtherChats() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val fixture = ArtifactApiFixture(api).apply { install() }
                val evictions = MutableSharedFlow<String>()
                val model =
                    ArtifactCatalogModel(api.service.artifacts, warmedChatEvictions = evictions) {
                        throw it
                    }
                owners.put("catalog", model)
                val id = fixture.summary.id
                model.setActive(true, showCatalog = false)
                model.select(id)
                val loaded = checkNotNull(model.state.first { it.preview?.content != null }.preview)
                assertEquals(CHAT_PERSONAL, loaded.info?.sourceChatId)
                model.setActive(false)
                model.select(null)

                evictions.emit(CHAT_IN_PROJECT)
                runCurrent()
                model.select(id)
                val cached = model.state.value.preview?.content as? ArtifactContent.Text
                assertEquals(fixture.summaryBody, cached?.rendered?.text)
                model.select(null)

                evictions.emit(CHAT_PERSONAL)
                runCurrent()
                model.select(id)
                assertNull(model.state.value.preview?.content)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }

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
                fun cover(state: ArtifactCatalogState) =
                    (state.preview?.content as? ArtifactContent.WebsiteCover)?.bitmap

                model.select(fixture.site.id)
                val first = checkNotNull(cover(model.state.first { cover(it) != null }))
                model.select(null)
                model.select(fixture.site.id)
                assertSame(first, cover(model.state.value))

                model.select(null)
                checkNotNull(testImageContext().imageLoader.memoryCache).clear()
                model.select(fixture.site.id)
                assertNull(cover(model.state.value))
                val restored = checkNotNull(cover(model.state.first { cover(it) != null }))
                assertNotSame(first, restored)
                assertEquals(1, fixture.requestedSiteCovers.size)
            }
        } finally {
            owners.clear()
            Dispatchers.resetMain()
        }
    }
}
