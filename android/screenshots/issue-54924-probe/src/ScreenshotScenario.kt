package ai.okou.android.screenshots

import ai.okou.android.NativeRealtimeTest
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    private fun scenario(mode: Int) {
        NativeRealtimeTest.probeAttempt = mode
        NativeRealtimeTest().foregroundReconnectRefreshesCanonicalConversationWithoutLosingNativeDraft()
    }

    @Test fun delayedIme1() = scenario(40)
    @Test fun delayedIme2() = scenario(41)
    @Test fun delayedIme3() = scenario(42)
    @Test fun delayedIme4() = scenario(43)
    @Test fun delayedIme5() = scenario(44)
    @Test fun fullReconnect1() = scenario(50)
    @Test fun fullReconnect2() = scenario(51)
    @Test fun fullReconnect3() = scenario(52)
    @Test fun fullReconnect4() = scenario(53)
    @Test fun fullReconnect5() = scenario(54)
}
