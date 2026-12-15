package ai.okou.android

import android.os.Looper
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onAllNodesWithText
import java.util.concurrent.TimeUnit
import org.robolectric.Shadows.shadowOf

internal fun ComposeTestRule.waitThroughRetries(condition: () -> Boolean) {
    val mainLooper = shadowOf(Looper.getMainLooper())
    waitUntil(10_000) {
        // Advance main-looper backoff in steps so real network callbacks can run between retries.
        mainLooper.idleFor(250, TimeUnit.MILLISECONDS)
        condition()
    }
}

internal fun ComposeTestRule.waitForRetryError(message: String) {
    waitThroughRetries { onAllNodesWithText(message).fetchSemanticsNodes().isNotEmpty() }
}
