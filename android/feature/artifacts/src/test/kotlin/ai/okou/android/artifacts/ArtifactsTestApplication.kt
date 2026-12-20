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
    private val imageReadDirectory by lazy {
        cacheDir.resolve("image_reads").apply { deleteRecursively() }
    }
    private val pdfReadDirectory by lazy {
        cacheDir.resolve("pdf_reads").apply { deleteRecursively() }
    }
    private val zipReadDirectory by lazy {
        cacheDir.resolve("zip_reads").apply { deleteRecursively() }
    }
    private val pdfDiskCacheLazy = lazy {
        DiskCache.Builder()
            .directory(cacheDir.resolve("test-pdfs-${UUID.randomUUID()}").toOkioPath())
            .maxSizeBytes(128L * 1024 * 1024)
            .build()
    }
    override val pdfDiskCache: DiskCache
        get() = pdfDiskCacheLazy.value

    private val zipDiskCacheLazy = lazy {
        DiskCache.Builder()
            .directory(cacheDir.resolve("test-zips-${UUID.randomUUID()}").toOkioPath())
            .maxSizeBytes(128L * 1024 * 1024)
            .build()
    }
    override val zipDiskCache: DiskCache
        get() = zipDiskCacheLazy.value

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
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("test-images-${UUID.randomUUID()}").toOkioPath())
                    .maxSizeBytes(256L * 1024 * 1024)
                    .build()
            }
            .build()
    }

    var mediaPlayerFactory: ((Context, Boolean) -> Player)? = null

    override fun createMediaPlayer(context: Context, video: Boolean): Player =
        mediaPlayerFactory?.invoke(context, video)
            ?: mediaCacheLazy.value.createPlayer(context, video)

    override fun createImageReadFile(): File {
        imageReadDirectory.mkdirs()
        return File.createTempFile("read-", ".image", imageReadDirectory)
    }

    override fun createPdfReadFile(): File {
        pdfReadDirectory.mkdirs()
        return File.createTempFile("read-", ".pdf", pdfReadDirectory)
    }

    override fun createZipReadFile(): File {
        zipReadDirectory.mkdirs()
        return File.createTempFile("read-", ".zip", zipReadDirectory)
    }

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
