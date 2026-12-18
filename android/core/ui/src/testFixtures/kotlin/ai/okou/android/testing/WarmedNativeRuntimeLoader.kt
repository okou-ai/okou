package ai.okou.android.testing

import android.graphics.Bitmap
import android.os.Build
import java.nio.IntBuffer
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.GraphicsMode
import org.robolectric.config.ConfigurationRegistry
import org.robolectric.nativeruntime.DefaultNativeRuntimeLoader

/**
 * Warms AOSP `libnativehelper_jvm` `JniConstants` on the loading thread right after Robolectric
 * loads `libandroid_runtime` on API 35+ native-graphics sandboxes.
 *
 * AOSP's `libs/nativehelper_jvm/JniConstants.c` writes the caller's `JNIEnv*` to an unsynchronized
 * file-scope `g_init_env` before `pthread_once(&g_initialized, InitializeConstants)`. When worker
 * threads concurrently run the first `FileDescriptor` or `java.nio.Buffer` JNI call (such as
 * `ImageDecoder.createSource(file)` on `Dispatchers.IO`), another thread can overwrite `g_init_env`
 * mid-initialization and abort the JVM on `java/nio/FloatBuffer` (`SIGABRT`). Running one
 * `Bitmap.copyPixelsToBuffer` call under `ensureLoaded()`'s monitor finishes `pthread_once`
 * single-threadedly before any test worker starts.
 */
class WarmedNativeRuntimeLoader : DefaultNativeRuntimeLoader() {
    private var jniConstantsWarmed = false
    private var warming = false

    @Synchronized
    override fun ensureLoaded() {
        super.ensureLoaded()
        if (jniConstantsWarmed || warming) return
        if (RuntimeEnvironment.getApiLevel() < Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            jniConstantsWarmed = true
            return
        }
        if (ConfigurationRegistry.instance == null) return
        val mode = ConfigurationRegistry.get(GraphicsMode.Mode::class.java)
        if (mode != GraphicsMode.Mode.NATIVE) return
        warming = true
        try {
            val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            try {
                bitmap.copyPixelsToBuffer(IntBuffer.allocate(1))
            } finally {
                bitmap.recycle()
            }
            jniConstantsWarmed = true
            isJniConstantsWarmed = true
        } finally {
            warming = false
        }
    }

    companion object {
        @Volatile
        var isJniConstantsWarmed: Boolean = false
            private set
    }
}
