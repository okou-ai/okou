package ai.okou.android.updates

import ai.okou.android.MainActivity
import ai.okou.android.readInstalledVersion
import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    @Config(sdk = [28, 35])
    fun manifestReceiverHandlesSuccessWithoutALiveUpdater() {
        deliver(result())

        assertEquals(
            ComponentName(app, MainActivity::class.java),
            shadowOf(app).nextStartedActivity.component,
        )
        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun packageReplacementAloneStaysClosedEvenWhenOkouUpdatedInAnotherProfile() {
        shadowOf(app.packageManager)
            .setInstallSourceInfo(app.packageName, app.packageName, app.packageName)

        deliver(Intent(Intent.ACTION_MY_PACKAGE_REPLACED))

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun pendingCanceledAndFailedResultsStayClosed() {
        deliver(result(PackageInstaller.STATUS_PENDING_USER_ACTION))
        deliver(result(PackageInstaller.STATUS_FAILURE_ABORTED))
        deliver(result(PackageInstaller.STATUS_FAILURE_STORAGE))

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun successForAnotherPackageOrVersionStaysClosed() {
        deliver(result().putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, "other.app"))
        deliver(result().putExtra(EXTRA_UPDATE_VERSION, "0.0.0-stale"))

        assertNull(shadowOf(app).nextStartedActivity)
    }

    @Test
    fun deniedBackgroundStartEndsTheAttempt() {
        val restricted =
            object : ContextWrapper(app) {
                var attempts = 0

                override fun startActivity(intent: Intent) {
                    attempts++
                    throw SecurityException("Background start denied")
                }
            }

        UpdateRelaunchReceiver().onReceive(restricted, result())

        assertEquals(1, restricted.attempts)
    }

    private fun result(status: Int = PackageInstaller.STATUS_SUCCESS) =
        Intent(updateResultAction(app.packageName))
            .putExtra(PackageInstaller.EXTRA_STATUS, status)
            .putExtra(PackageInstaller.EXTRA_PACKAGE_NAME, app.packageName)
            .putExtra(EXTRA_UPDATE_VERSION, readInstalledVersion(app).name)

    private fun deliver(intent: Intent) {
        app.sendBroadcast(intent.setPackage(app.packageName))
        shadowOf(Looper.getMainLooper()).idle()
    }
}
