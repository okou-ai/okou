package ai.okou.android

import android.provider.Settings
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CaptureAnimatorScaleTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val resolver = instrumentation.targetContext.contentResolver
    private val key = Settings.Global.ANIMATOR_DURATION_SCALE

    @Test
    fun restoresIntegerSettingAfterRecordingWithoutAnActivity() {
        device.withAnimatorScale(1f) {
            device.executeShellCommand("settings put global $key 0")
            device.withAnimatorScale(5f) {
                assertEquals(5f, device.windowAnimatorScale(), 0f)
            }
            assertEquals("0", Settings.Global.getString(resolver, key))
            assertEquals(0, Settings.Global.getInt(resolver, key))
            assertEquals(0f, device.windowAnimatorScale(), 0f)
        }
    }

    @Test
    fun restoresActiveScaleWithoutRecreatingMissingSettingOnFailure() {
        device.withAnimatorScale(3f) {
            device.executeShellCommand("settings delete global $key")
            assertNull(Settings.Global.getString(resolver, key))
            assertEquals(3f, device.windowAnimatorScale(), 0f)

            val failure = IllegalStateException("failed capture action")
            val thrown =
                assertThrows(IllegalStateException::class.java) {
                    device.withAnimatorScale(5f) {
                        assertEquals(5f, device.windowAnimatorScale(), 0f)
                        throw failure
                    }
                }
            assertSame(failure, thrown)
            assertTrue(thrown.suppressed.isEmpty())
            assertNull(Settings.Global.getString(resolver, key))
            assertEquals(3f, device.windowAnimatorScale(), 0f)
        }
    }
}
