package ai.okou.android

import ai.okou.android.auth.SessionModel
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ActivityInfo
import android.view.ViewGroup
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
class MainActivityLaunchTest {
    private val app: TestOkouApplication
        get() = ApplicationProvider.getApplicationContext()

    private fun launcherIntent(): Intent =
        Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(app, MainActivity::class.java))

    @Test
    fun manifestDeclaresSingleTopMainActivity() {
        val info =
            app.packageManager.getActivityInfo(ComponentName(app, MainActivity::class.java), 0)
        assertEquals(ActivityInfo.LAUNCH_SINGLE_TOP, info.launchMode)
    }

    @Test
    fun nonRootLauncherLaunchFinishesBeforeInitializingSession() {
        val auth = app.authentication as TestAuthentication
        var refreshed = false
        auth.refreshAction = { refreshed = true }
        val controller = Robolectric.buildActivity(MainActivity::class.java, launcherIntent())
        try {
            shadowOf(controller.get()).setIsTaskRoot(false)
            controller.create()
            val activity = controller.get()
            assertTrue(activity.isFinishing)
            assertEquals(0, auth.state.subscriptionCount.value)
            assertFalse(refreshed)
            assertEquals(0, activity.findViewById<ViewGroup>(android.R.id.content).childCount)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun rootLauncherLaunchStaysOpenAndInitializesSession() {
        val auth = app.authentication as TestAuthentication
        val controller = Robolectric.buildActivity(MainActivity::class.java, launcherIntent())
        try {
            shadowOf(controller.get()).setIsTaskRoot(true)
            controller.create()
            val activity = controller.get()
            assertFalse(activity.isFinishing)
            assertEquals(1, auth.state.subscriptionCount.value)
            assertTrue(activity.findViewById<ViewGroup>(android.R.id.content).childCount > 0)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun nonRootNonLauncherLaunchesStayOpen() {
        val auth = app.authentication as TestAuthentication
        val intents =
            listOf(
                Intent(app, MainActivity::class.java),
                Intent(Intent.ACTION_MAIN)
                    .setComponent(ComponentName(app, MainActivity::class.java)),
            )
        for (intent in intents) {
            val controller = Robolectric.buildActivity(MainActivity::class.java, intent)
            try {
                shadowOf(controller.get()).setIsTaskRoot(false)
                controller.create()
                val activity = controller.get()
                assertFalse("Expected launch to stay open for intent=$intent", activity.isFinishing)
                assertEquals(1, auth.state.subscriptionCount.value)
                assertTrue(activity.findViewById<ViewGroup>(android.R.id.content).childCount > 0)
            } finally {
                controller.destroy()
            }
        }
    }

    @Test
    fun singleTopNewIntentUpdatesIntentAndRetainsSessionModel() {
        val auth = app.authentication as TestAuthentication
        val controller =
            Robolectric.buildActivity(
                MainActivity::class.java,
                Intent(app, MainActivity::class.java),
            )
        try {
            controller.setup()
            val activity = controller.get()
            val initialSession = ViewModelProvider(activity)[SessionModel::class.java]
            val relaunch = launcherIntent()
            controller.newIntent(relaunch)
            assertFalse(activity.isFinishing)
            assertEquals(Intent.ACTION_MAIN, activity.intent.action)
            assertTrue(activity.intent.hasCategory(Intent.CATEGORY_LAUNCHER))
            assertSame(initialSession, ViewModelProvider(activity)[SessionModel::class.java])
            assertEquals(1, auth.state.subscriptionCount.value)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
