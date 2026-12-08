package ai.okou.android.screenshots

import ai.okou.android.NativeRealtimeTest
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.services.storage.TestStorage
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScreenshotScenario {
    @Test
    fun compareInputAfterImeVisibilityAndAfterLayout() {
        val results = StringBuilder()
        repeat(10) { attempt ->
            NativeRealtimeTest.probeAttempt = 40 + attempt
            try {
                NativeRealtimeTest()
                    .foregroundReconnectRefreshesCanonicalConversationWithoutLosingNativeDraft()
                results.appendLine("attempt=$attempt PASS")
            } catch (error: Throwable) {
                results.appendLine("attempt=$attempt FAIL $error")
            }
        }
        TestStorage().openOutputFile("followup-probe-results.txt").use {
            it.write(results.toString().toByteArray())
        }
    }
}
