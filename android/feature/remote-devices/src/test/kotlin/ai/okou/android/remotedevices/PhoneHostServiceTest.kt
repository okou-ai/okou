package ai.okou.android.remotedevices

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PhoneHostServiceTest {
    @Test
    fun blockingThePhoneChannelStopsTheBackgroundHost() {
        verifyBlock(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED) { manager
            ->
            val channel = checkNotNull(manager.getNotificationChannel("phone-host"))
            channel.importance = NotificationManager.IMPORTANCE_NONE
            manager.createNotificationChannel(channel)
        }
    }

    @Test
    fun blockingAppNotificationsStopsTheBackgroundHost() {
        verifyBlock(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED) { manager ->
            shadowOf(manager).setNotificationsEnabled(false)
        }
    }

    private fun verifyBlock(action: String, block: (NotificationManager) -> Unit) {
        withStartingPhone { service, phone, engine ->
            val app = service.application
            val manager = checkNotNull(service.getSystemService(NotificationManager::class.java))
            val main = shadowOf(Looper.getMainLooper())
            runBlocking { engine.sendEvent(EmbeddedHostEvent.Ready) }
            main.idle()
            phone.onBackgrounded()

            val change =
                Intent(action)
                    .setPackage(app.packageName)
                    .putExtra(NotificationManager.EXTRA_BLOCKED_STATE, true)
            if (action == NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED) {
                change.putExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID, "phone-host")
            }
            // A delayed broadcast from a previous session must not stop a visible one.
            app.sendBroadcast(change)
            main.idle()
            assertEquals(AndroidNodeHostStatus.Online, phone.state.value.status)

            block(manager)
            app.sendBroadcast(change)
            main.idle()
            assertEquals(AndroidNodeHostStatus.Idle, phone.state.value.status)
            assertEquals(PhoneNotice.Background, phone.notice)
            assertFalse(phone.inBackgroundMode)
            assertNull(phone.deadline)
            assertEquals("host-1", phone.state.value.hostId)
        }
    }

    private fun withStartingPhone(
        verify: (PhoneHostService, ThisPhone, AndroidNodeHostControllerTest.FakeHostEngine) -> Unit,
    ) {
        val controller = Robolectric.buildService(PhoneHostService::class.java).create()
        val service = controller.get()
        val app = service.application
        val bind = Intent(app, PhoneHostService::class.java)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(app)
            .setComponentNameAndServiceForBindServiceForIntent(
                bind,
                checkNotNull(bind.component),
                service.onBind(bind),
            )
        val main = shadowOf(Looper.getMainLooper())
        val engine = AndroidNodeHostControllerTest.FakeHostEngine()
        val host =
            AndroidNodeHostController(
                AndroidNodeHostControllerTest.FakeHostApi(),
                engine,
                FileAndroidHostIdentityStore({ app.cacheDir }, "test-phone"),
                { AndroidHostDeviceInfo("Pixel", "1.0.0", "Android 15") },
                dispatcher = Dispatchers.Unconfined,
            )
        val phone = ThisPhone(host)
        try {
            phone.prepare()
            main.idle()
            phone.start(PhoneServiceConnection(app))
            main.idle()
            verify(service, phone, engine)
        } finally {
            phone.close()
            main.idle()
            controller.destroy()
        }
    }
}
