package ai.okou.android

import ai.okou.android.remotedevices.NodeProbe
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NativeNodeTest {
    @Test
    fun viewerCancellationAndHostRestartKeepTheNativeTransportUsable() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        withTimeout(60_000) {
            repeat(2) { assertEquals("protocol_error", NodeProbe.roundTrip(context)) }
        }
    }
}
