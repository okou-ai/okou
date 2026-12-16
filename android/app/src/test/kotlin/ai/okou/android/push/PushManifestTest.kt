package ai.okou.android.push

import ai.okou.android.TestOkouApplication
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = TestOkouApplication::class)
class PushManifestTest {
    @Test
    fun firebaseInitProviderIsRemovedAndMessagingServiceRemainsPrivate() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager

        val initProvider = runCatching {
            pm.getProviderInfo(
                ComponentName(context, "com.google.firebase.provider.FirebaseInitProvider"),
                PackageManager.MATCH_DISABLED_COMPONENTS,
            )
        }
            .getOrNull()
        assertEquals(null, initProvider)

        val serviceInfo =
            pm.getServiceInfo(
                ComponentName(context, "ai.okou.android.push.OkouFirebaseMessagingService"),
                0,
            )
        assertFalse(serviceInfo.exported)
    }
}
