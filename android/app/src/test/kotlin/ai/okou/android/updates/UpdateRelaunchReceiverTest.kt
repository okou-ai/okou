package ai.okou.android.updates

import ai.okou.android.MainActivity
import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateRelaunchReceiverTest {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun selfUpdateOpensTheLauncherOnceEvenIfTheInstallerOfRecordChanged() {
        shadowOf(app.packageManager)
            .setInstallSourceInfo(app.packageName, app.packageName, "another.installer")

        deliverReplacement()

        val launch = shadowOf(app).nextStartedActivity
        assertEquals(ComponentName(app, MainActivity::class.java), launch.component)
        assertEquals(Intent.ACTION_MAIN, launch.action)
        assertTrue(launch.hasCategory(Intent.CATEGORY_LAUNCHER))
        assertTrue(launch.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun externalUpdateStaysClosedEvenIfOkouIsTheInstallerOfRecord() {
        shadowOf(app.packageManager)
            .setInstallSourceInfo(app.packageName, "com.android.shell", app.packageName)

        deliverReplacement()

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun missingInstallSourceLeavesTheAppClosed() {
        deliverReplacement()

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    @Config(sdk = [28])
    fun legacyAndroidUsesTheInstallerOfRecord() {
        app.packageManager.setInstallerPackageName(app.packageName, "another.installer")
        deliverReplacement()
        assertNull(shadowOf(app).nextStartedActivity)

        app.packageManager.setInstallerPackageName(app.packageName, app.packageName)
        deliverReplacement()
        assertEquals(
            ComponentName(app, MainActivity::class.java),
            shadowOf(app).nextStartedActivity.component,
        )
    }

    @Test
    fun deniedBackgroundStartEndsTheAttempt() {
        shadowOf(app.packageManager)
            .setInstallSourceInfo(app.packageName, app.packageName, app.packageName)
        val restricted =
            object : ContextWrapper(app) {
                var attempts = 0

                override fun startActivity(intent: Intent) {
                    attempts++
                    throw SecurityException("Background start denied")
                }
            }

        UpdateRelaunchReceiver().onReceive(restricted, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertEquals(1, restricted.attempts)
    }

    private fun deliverReplacement() {
        app.sendBroadcast(Intent(Intent.ACTION_MY_PACKAGE_REPLACED).setPackage(app.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
