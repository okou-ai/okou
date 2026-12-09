package ai.okou.android.artifacts

import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.InlineImageFixture
import ai.okou.android.TestOkouApplication
import androidx.lifecycle.ViewModelStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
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
    fun reopeningADocumentRechecksAnImageDeniedInAnotherChat() =
        runTest(timeout = 15.seconds) {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val owners = ViewModelStore()
            try {
                ChatListApiFixture().use { api ->
                    val fixture = InlineImageFixture(api).apply { readyReferenceDenied = true }
                    fixture.install(earlier = false)
                    val model = ArtifactCatalogModel(api.service.artifacts) { throw it }
                    owners.put("catalog", model)
                    val images = model.inlineImages
                    val source = "/artifacts/${fixture.readyReference}"
                    val chat = InlineImageRequest(CHAT_PERSONAL, source, 80)
                    val document = chat.copy(threadId = artifactDocumentImageScope("document"))

                    images.observe(chat).first { it?.status == InlineImageStatus.Unavailable }
                    assertEquals(setOf(source), images.unavailableSources(document.threadId))
                    images.observe(document).first { it?.status == InlineImageStatus.Unavailable }
                    assertEquals(listOf(fixture.readyReference), fixture.references.toList())

                    fixture.readyReferenceDenied = false
                    images.revisit(document.threadId)
                    val resized = document.copy(width = 160)
                    val restored = images.observe(resized).first { it?.bitmap != null }
                    assertEquals(fixture.filename, restored?.grant?.filename)
                    assertEquals(emptySet<String>(), images.unavailableSources(document.threadId))
                    assertEquals(emptySet<String>(), images.unavailableSources(chat.threadId))
                    assertEquals(2, fixture.references.size)
                    assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
                }
            } finally {
                owners.clear()
                Dispatchers.resetMain()
            }
        }

    @Test
    fun aRestoredGrantKeepsAnInFlightLookupForAnotherWidth() =
        runTest(timeout = 15.seconds) {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api)
                fixture.install(earlier = false)
                val images =
                    InlineArtifactImages(api.service.artifacts, backgroundScope) { throw it }
                val narrow =
                    InlineImageRequest(CHAT_PERSONAL, "/artifacts/${fixture.readyReference}", 80)
                images.revoke(narrow.source)
                val visible =
                    images.observe(narrow).stateIn(backgroundScope, SharingStarted.Eagerly, null)
                visible.first { it?.status == InlineImageStatus.Unavailable }

                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                fixture.beforeReadyReference = {
                    if (started.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
                }
                try {
                    images.revisit(narrow.threadId)
                    started.await()
                    images.observe(narrow.copy(width = 160)).first { it?.bitmap != null }
                    assertEquals(emptySet<String>(), images.unavailableSources(narrow.threadId))
                } finally {
                    release.countDown()
                }
                visible.first { it?.bitmap != null }
                assertEquals(2, fixture.references.size)
                assertEquals(listOf(fixture.readyReference), fixture.thumbnails.toList())
            }
        }

    @Test
    fun aDocumentChangeLeavesAnInFlightChatImageReadAlone() =
        runTest(timeout = 15.seconds) {
            ChatListApiFixture().use { api ->
                val fixture = InlineImageFixture(api)
                fixture.install(earlier = false)
                val images =
                    InlineArtifactImages(api.service.artifacts, backgroundScope) { throw it }
                val document =
                    InlineImageRequest(
                        artifactDocumentImageScope("document"),
                        "/artifacts/${fixture.earlierReference}",
                        80,
                    )
                val documentState =
                    images.observe(document).stateIn(backgroundScope, SharingStarted.Eagerly, null)
                documentState.first { it?.bitmap != null }

                val started = CompletableDeferred<Unit>()
                val release = CountDownLatch(1)
                fixture.beforeReadyReference = {
                    started.complete(Unit)
                    check(release.await(10, TimeUnit.SECONDS))
                }
                val chat =
                    InlineImageRequest(
                        CHAT_PERSONAL,
                        "/artifacts/${fixture.readyReference}",
                        80,
                    )
                val chatState =
                    images.observe(chat).stateIn(backgroundScope, SharingStarted.Eagerly, null)
                try {
                    started.await()
                    images.invalidate(setOf(document.threadId))
                    testScheduler.runCurrent()
                    documentState.first { it?.bitmap != null }
                } finally {
                    release.countDown()
                }
                chatState.first { it?.bitmap != null }
                assertEquals(2, fixture.references.count { it == fixture.earlierReference })
                assertEquals(1, fixture.references.count { it == fixture.readyReference })

                fixture.filename = "renamed.png"
                images.revisit(CHAT_PERSONAL)
                chatState.first { it?.grant?.filename == "renamed.png" }
                assertEquals(2, fixture.references.count { it == fixture.earlierReference })

                fixture.filename = "after-reconnect.png"
                val changed = setOf(document.threadId)
                images.invalidate(changed)
                images.revalidate(excluding = changed)
                testScheduler.runCurrent()
                documentState.first { it?.bitmap != null }
                chatState.first { it?.grant?.filename == "after-reconnect.png" }
                assertEquals(3, fixture.references.count { it == fixture.earlierReference })
                assertEquals(3, fixture.references.count { it == fixture.readyReference })
            }
        }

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
