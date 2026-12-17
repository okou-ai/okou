package ai.okou.android

import android.provider.Settings
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.Condition
import androidx.test.uiautomator.UiDevice
import java.io.Closeable

// The app process can still report its initial scale until it opens a window.
internal fun UiDevice.windowAnimatorScale(): Float =
    executeShellCommand("dumpsys window windows")
        .lineSequence()
        .single { it.trimStart().startsWith("Animation settings:") }
        .substringAfter(" animator=")
        .toFloat()

internal fun UiDevice.withAnimatorScale(scale: Float?, record: () -> Unit) {
    if (scale == null) return record()

    val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
    val key = Settings.Global.ANIMATOR_DURATION_SCALE
    fun stored() = Settings.Global.getString(resolver, key)

    fun set(expected: Float, raw: String? = null) {
        val value = raw ?: expected.toString()
        executeShellCommand("settings put global $key $value")
        val applied =
            object : Condition<UiDevice, Boolean> {
                override fun apply(device: UiDevice) =
                    stored() == value && device.windowAnimatorScale() == expected
            }
        check(wait(applied, 5_000) == true) {
            "Expected $key=$value, stored=${stored()}, WindowManager=${windowAnimatorScale()}"
        }
    }

    // Preserve the exact text (including "0"). With no row, WindowManager keeps its
    // last scale on deletion, so put that scale back before removing our temporary row.
    val original = stored()
    val previousScale = original?.toFloat() ?: windowAnimatorScale()
    val clearOverride = Closeable {
        if (original == null) {
            executeShellCommand("settings delete global $key")
            check(stored() == null) { "Failed to clear $key" }
        }
    }
    val restore = Closeable { clearOverride.use { set(previousScale, original) } }
    restore.use {
        set(scale)
        record()
    }
}
