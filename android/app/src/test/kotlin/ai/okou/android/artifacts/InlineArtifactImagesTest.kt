package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.TestOkouApplication
import androidx.lifecycle.ViewModelStore
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class InlineArtifactImagesTest {
    @Test
    fun metadataPressureKeepsVisibleCoversAndAllowsEvictedDenialsToBeRechecked() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = InlineImageFixture(api)
                    fixture.install(earlier = false)
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val visible =
                        InlineImageRequest(
                            CHAT_PERSONAL,
                            "/artifacts/${fixture.readyReference}",
                            80,
                        )
                    val denied =
                        InlineImageRequest(
                            CHAT_PERSONAL,
                            "/artifacts/${fixture.deniedReference}",
                            80,
                        )
                    val watched =
                        images
                            .observe(visible)
                            .stateIn(backgroundScope, SharingStarted.Eagerly, null)
                    watched.first { it?.bitmap != null }
                    images.observe(denied).first { it?.status == InlineImageStatus.Unavailable }

                    // Fill the metadata cache while reusing a single set of image bytes.
                    val url = api.server.url("/inline-thumbnail/other.png")
                    val other = checkNotNull(inlineImageSource(url.toString()))
                    repeat(256) { index ->
                        images.observe(InlineImageRequest("thread-$index", other, 80)).first {
                            it?.bitmap != null
                        }
                    }
                    assertNotNull(images.thumbnail(CHAT_PERSONAL, visible.source))
                    assertEquals(
                        listOf(fixture.readyReference, fixture.deniedReference),
                        fixture.references.toList(),
                    )

                    images.revisit(CHAT_PERSONAL)
                    images.observe(denied).first { it?.status == InlineImageStatus.Unavailable }
                    assertEquals(2, fixture.references.count { it == fixture.deniedReference })
                }
            } finally {
                backgroundScope.cancel()
                owners.clear()
                Dispatchers.resetMain()
            }
        }
}
