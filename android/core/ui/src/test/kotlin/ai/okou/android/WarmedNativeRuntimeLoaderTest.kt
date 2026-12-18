package ai.okou.android

import ai.okou.android.testing.WarmedNativeRuntimeLoader
import android.graphics.Bitmap
import java.nio.IntBuffer
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.nativeruntime.DefaultNativeRuntimeLoader

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WarmedNativeRuntimeLoaderTest {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun warmsJniConstantsAndAllowsConcurrentNativeBufferAccessOnApi35() {
        assertTrue(WarmedNativeRuntimeLoader.isJniConstantsWarmed)

        val workerCount = 4
        val workers = Executors.newFixedThreadPool(workerCount)
        val start = CyclicBarrier(workerCount)
        try {
            val tasks =
                List(workerCount) {
                    workers.submit {
                        start.await(5, TimeUnit.SECONDS)
                        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
                        try {
                            val buffer = IntBuffer.allocate(1)
                            bitmap.copyPixelsToBuffer(buffer)
                            assertEquals(1, buffer.position())
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
            tasks.forEach { it.get(5, TimeUnit.SECONDS) }
        } finally {
            workers.shutdownNow()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun skipsJniConstantsWarmupInLegacyGraphicsMode() {
        DefaultNativeRuntimeLoader.injectAndLoad()
        assertFalse(WarmedNativeRuntimeLoader.isJniConstantsWarmed)
    }

    @Test
    @Config(sdk = [28])
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun skipsJniConstantsWarmupBeforeApi35() {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        bitmap.recycle()
        assertFalse(WarmedNativeRuntimeLoader.isJniConstantsWarmed)
    }
}
