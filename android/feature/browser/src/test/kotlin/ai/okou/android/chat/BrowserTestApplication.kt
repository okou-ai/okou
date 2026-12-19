package ai.okou.android.chat

import ai.okou.android.artifacts.ArtifactMediaHost
import android.app.Application
import android.content.Context
import androidx.media3.common.Player
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import coil3.serviceLoaderEnabled
import java.io.File
import java.util.UUID
import okio.Path.Companion.toOkioPath

/** Isolated Robolectric application host for `:feature:browser` tests. */
open class BrowserTestApplication : Application(), ArtifactMediaHost, SingletonImageLoader.Factory {
    private val imageReadDirectory by lazy {
        cacheDir.resolve("image_reads").apply { deleteRecursively() }
    }
    private val imageLoaderLazy = lazy {
        ImageLoader.Builder(this)
            .serviceLoaderEnabled(false)
            .imageDecoderEnabled(false)
            .allowHardware(false)
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("test-images-${UUID.randomUUID()}").toOkioPath())
                    .maxSizeBytes(256L * 1024 * 1024)
                    .build()
            }
            .build()
    }

    override val pdfDiskCache: DiskCache
        get() = error("Unused in :feature:browser tests")

    override val zipDiskCache: DiskCache
        get() = error("Unused in :feature:browser tests")

    override fun createMediaPlayer(context: Context, video: Boolean): Player =
        error("Unused in :feature:browser tests")

    override fun createImageReadFile(): File {
        imageReadDirectory.mkdirs()
        return File.createTempFile("read-", ".image", imageReadDirectory)
    }

    override fun createPdfReadFile(): File = error("Unused in :feature:browser tests")

    override fun createZipReadFile(): File = error("Unused in :feature:browser tests")

    override fun createZipExtractDir(layerId: Long): File =
        error("Unused in :feature:browser tests")

    override fun deleteZipExtractDirs(dirs: List<File>) = error("Unused in :feature:browser tests")

    @OptIn(DelicateCoilApi::class)
    override fun onCreate() {
        // Robolectric recreates applications within a JVM; Coil's singleton is process-global.
        SingletonImageLoader.reset()
        super.onCreate()
    }

    override fun newImageLoader(context: Context): ImageLoader = imageLoaderLazy.value

    @OptIn(DelicateCoilApi::class)
    override fun onTerminate() {
        if (imageLoaderLazy.isInitialized()) {
            imageLoaderLazy.value.shutdown()
            imageLoaderLazy.value.diskCache?.shutdown()
        }
        SingletonImageLoader.reset()
        super.onTerminate()
    }
}
