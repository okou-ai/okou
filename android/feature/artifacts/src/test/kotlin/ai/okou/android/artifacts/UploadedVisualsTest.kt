package ai.okou.android.artifacts

import ai.okou.android.chat.ChatAttachmentReference
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.imageLoader
import coil3.memory.MemoryCache
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ArtifactsTestApplication::class)
class UploadedVisualsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @OptIn(DelicateCoilApi::class)
    fun clearUploadedVisualsEvictsOnlySessionVariantsInOneScan() = runTest {
        ArtifactsTestApi().use { api ->
            val service = api.artifacts
            val files = service.images
            val loader = artifactsTestContext().imageLoader
            val cache = checkNotNull(loader.memoryCache)
            // Keep all three 720 px previews (~6 MiB) strongly cached until explicit eviction.
            cache.maxSize = 8L * 1024 * 1024
            val image = ChatAttachmentReference("photo", "photo.png", "image/png")
            val video = ChatAttachmentReference("video", "video.mp4", "video/mp4")
            val missing = image.copy(id = "evicted")
            val imageKey = uploadedAttachmentImageKey(image.id)
            val posterKey = uploadedAttachmentVideoPosterKey(video.id)
            val missingKey = uploadedAttachmentImageKey(missing.id)
            val png = temporary.newFile("photo.png").apply { writeBytes(samplePng()) }
            service.cacheUploadedVisual(image, png)
            // Reuse an already extracted poster so the test needs no video decoder.
            assertTrue(files.retainLocalFile(posterKey, png))
            service.cacheUploadedVisual(video, png)
            service.cacheUploadedVisual(missing, png)
            files.removeMemoryPreview(missingKey)

            val photo = checkNotNull(service.uploadedPreviewMemoryKey(image.attachmentPreviewId()))
            val poster = checkNotNull(service.uploadedPreviewMemoryKey(video.attachmentPreviewId()))
            assertNotNull(files.cachedBitmapFromDisk(imageKey, imageKey, 120))
            assertNotNull(files.cachedBitmapFromDisk(imageKey, imageKey, 240))
            assertNotNull(files.cachedBitmapFromDisk(imageKey, "authorized", 120))
            assertNotNull(cache[photo])
            assertNotNull(cache[poster])
            assertNull(cache[files.uploadedPreviewKey(missingKey)])
            assertNotNull(files.cachedBitmap(imageKey, 120))
            assertNotNull(files.cachedBitmap(imageKey, 240))
            assertNotNull(files.cachedBitmap("authorized", 120))

            var scans = 0
            val counted =
                object : MemoryCache by cache {
                    override val keys: Set<MemoryCache.Key>
                        get() {
                            scans++
                            return cache.keys
                        }
                }
            SingletonImageLoader.setUnsafe(
                object : ImageLoader by loader {
                    override val memoryCache = counted
                },
            )
            try {
                assertEquals(setOf(imageKey, posterKey, missingKey), service.clearUploadedVisuals())
                assertEquals(1, scans)
                assertTrue(service.clearUploadedVisuals().isEmpty())
                assertEquals(1, scans)
            } finally {
                SingletonImageLoader.setUnsafe(loader)
            }

            assertNull(cache[photo])
            assertNull(cache[poster])
            assertNull(files.cachedBitmap(imageKey, 120))
            assertNull(files.cachedBitmap(imageKey, 240))
            assertNotNull(files.cachedBitmap("authorized", 120))
            assertNotNull(files.cachedBitmapFromDisk(imageKey, "reauthorized", 240))
        }
    }
}
