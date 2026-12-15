package ai.okou.android.artifacts

import ai.okou.android.BuildConfig
import ai.okou.android.api.closeTransport
import ai.okou.android.api.validateTransportUrl
import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.File
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import okhttp3.OkHttpClient

internal const val MEDIA_CACHE_MAX_BYTES = 512L * 1024 * 1024
internal const val MEDIA_CACHE_FRAGMENT_BYTES = 2L * 1024 * 1024

/** Credential-free streaming HTTP client for remote video and audio byte-range reads. */
internal fun mediaHttpClient(): OkHttpClient =
    OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .followSslRedirects(false)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            validateTransportUrl(request.url, allowLoopbackCleartext = BuildConfig.DEBUG)
            val sanitized =
                request
                    .newBuilder()
                    .removeHeader("Authorization")
                    .removeHeader("Proxy-Authorization")
                    .removeHeader("Cookie")
                    .apply {
                        for (name in request.headers.names()) {
                            if (name.startsWith("x-client-", ignoreCase = true)) {
                                removeHeader(name)
                            }
                        }
                    }
                    .build()
            chain.proceed(sanitized)
        }
        .build()

/**
 * Application-owned persistent Media3 byte-range cache.
 *
 * Remote `https://` streams read/write 2 MiB fragments in [directory] through [CacheDataSource] and
 * a credential-free [OkHttpDataSource]; local `file://` attachments bypass [SimpleCache] through
 * [DefaultDataSource].
 */
@OptIn(UnstableApi::class)
internal class ArtifactMediaCache(
    context: Context,
    val directory: File,
    val maxBytes: Long = MEDIA_CACHE_MAX_BYTES,
    val fragmentBytes: Long = MEDIA_CACHE_FRAGMENT_BYTES,
    private val http: OkHttpClient = mediaHttpClient(),
) {
    private val appContext = context.applicationContext
    private val databaseProvider = StandaloneDatabaseProvider(appContext)
    val cache: SimpleCache =
        SimpleCache(
            directory.apply { mkdirs() },
            LeastRecentlyUsedCacheEvictor(maxBytes),
            databaseProvider,
        )
    val cacheDataSourceFactory: CacheDataSource.Factory =
        CacheDataSource.Factory()
            .setCache(cache)
            .setUpstreamDataSourceFactory(OkHttpDataSource.Factory(http))
            .setCacheWriteDataSinkFactory(
                CacheDataSink.Factory().setCache(cache).setFragmentSize(fragmentBytes),
            )
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    val dataSourceFactory: DataSource.Factory =
        DefaultDataSource.Factory(appContext, cacheDataSourceFactory)

    fun createPlayer(context: Context, video: Boolean): Player =
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(
                        if (video) C.AUDIO_CONTENT_TYPE_MOVIE else C.AUDIO_CONTENT_TYPE_MUSIC,
                    )
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()

    fun release() {
        try {
            cache.release()
        } finally {
            try {
                databaseProvider.close()
            } finally {
                http.closeTransport()
            }
        }
    }
}
