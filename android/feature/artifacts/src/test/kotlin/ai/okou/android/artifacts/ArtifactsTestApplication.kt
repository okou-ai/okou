package ai.okou.android.artifacts

import android.app.Application
import android.content.Context
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.disk.DiskCache
import coil3.imageDecoderEnabled
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.allowHardware
import coil3.serviceLoaderEnabled
import coil3.svg.SvgDecoder
import coil3.video.VideoFrameDecoder
import java.io.File
import java.util.UUID
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

internal fun artifactsTestContext(): Context = ApplicationProvider.getApplicationContext()

/** Isolated Robolectric application host for `:feature:artifacts` unit tests. */
open class ArtifactsTestApplication :
    Application(), ArtifactMediaHost, SingletonImageLoader.Factory {
    private val imageHttp by lazy { OkHttpClient.Builder().cookieJar(CookieJar.NO_COOKIES).build() }

    private fun readDirectory(kind: String) = lazy {
        cacheDir.resolve("${kind}_reads").apply { deleteRecursively() }
    }

    private val imageReadDirectory by readDirectory("image")
    private val pdfReadDirectory by readDirectory("pdf")
    private val zipReadDirectory by readDirectory("zip")

    private fun testDiskCache(name: String, sizeMiB: Long) =
        DiskCache.Builder()
            .directory(cacheDir.resolve("test-$name-${UUID.randomUUID()}").toOkioPath())
            .maxSizeBytes(sizeMiB * 1024 * 1024)
            .build()

    private val pdfDiskCacheLazy = lazy { testDiskCache("pdfs", 128) }
    private val zipDiskCacheLazy = lazy { testDiskCache("zips", 128) }
    override val pdfDiskCache by pdfDiskCacheLazy
    override val zipDiskCache by zipDiskCacheLazy

    private val mediaCacheLazy = lazy {
        ArtifactMediaCache(
            this,
            cacheDir.resolve("test-media-${UUID.randomUUID()}"),
            allowLoopbackCleartext = true,
        )
    }
    private val imageLoaderLazy = lazy {
        ImageLoader.Builder(this)
            .serviceLoaderEnabled(false)
            .components {
                add(OkHttpNetworkFetcherFactory(callFactory = { imageHttp }))
                add(SvgDecoder.Factory())
                add(VideoFrameDecoder.Factory())
            }
            .imageDecoderEnabled(false)
            .allowHardware(false)
            .diskCache { testDiskCache("images", 256) }
            .build()
    }

    var mediaPlayerFactory: ((Context, Boolean) -> Player)? = null

    override fun createMediaPlayer(context: Context, video: Boolean): Player =
        mediaPlayerFactory?.invoke(context, video)
            ?: mediaCacheLazy.value.createPlayer(context, video)

    private fun File.newReadFile(suffix: String): File {
        mkdirs()
        return File.createTempFile("read-", suffix, this)
    }

    override fun createImageReadFile() = imageReadDirectory.newReadFile(".image")

    override fun createPdfReadFile() = pdfReadDirectory.newReadFile(".pdf")

    override fun createZipReadFile() = zipReadDirectory.newReadFile(".zip")

    override fun createZipExtractDir(layerId: Long): File = File(zipReadDirectory, "layer-$layerId")

    override fun deleteZipExtractDirs(dirs: List<File>) {
        dirs.forEach { it.deleteRecursively() }
    }

    @OptIn(DelicateCoilApi::class)
    override fun onCreate() {
        // Robolectric recreates applications within a JVM; Coil's singleton is process-global.
        SingletonImageLoader.reset()
        super.onCreate()
        // FileProvider caches paths statically across Robolectric tests despite fresh cacheDirs.
        checkNotNull(
                contentResolver.acquireContentProviderClient("$packageName.artifact-shares"),
            )
            .close()
    }

    override fun newImageLoader(context: Context): ImageLoader = imageLoaderLazy.value

    @OptIn(DelicateCoilApi::class)
    override fun onTerminate() {
        if (mediaCacheLazy.isInitialized()) mediaCacheLazy.value.release()
        if (pdfDiskCacheLazy.isInitialized()) pdfDiskCacheLazy.value.shutdown()
        if (zipDiskCacheLazy.isInitialized()) zipDiskCacheLazy.value.shutdown()
        if (imageLoaderLazy.isInitialized()) {
            imageLoaderLazy.value.shutdown()
            imageLoaderLazy.value.diskCache?.shutdown()
        }
        SingletonImageLoader.reset()
        super.onTerminate()
    }
}
