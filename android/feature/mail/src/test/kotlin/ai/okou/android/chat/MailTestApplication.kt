package ai.okou.android.chat

import android.app.Application
import android.content.Context
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.imageDecoderEnabled
import coil3.request.allowHardware
import coil3.serviceLoaderEnabled

/** Isolated Robolectric application host for `:feature:mail` Compose tests. */
open class MailTestApplication : Application(), SingletonImageLoader.Factory {
    private val imageLoaderLazy = lazy {
        ImageLoader.Builder(this)
            .serviceLoaderEnabled(false)
            .imageDecoderEnabled(false)
            .allowHardware(false)
            .build()
    }

    @OptIn(DelicateCoilApi::class)
    override fun onCreate() {
        SingletonImageLoader.reset()
        super.onCreate()
    }

    override fun newImageLoader(context: Context): ImageLoader = imageLoaderLazy.value

    @OptIn(DelicateCoilApi::class)
    override fun onTerminate() {
        if (imageLoaderLazy.isInitialized()) {
            imageLoaderLazy.value.shutdown()
        }
        SingletonImageLoader.reset()
        super.onTerminate()
    }
}
