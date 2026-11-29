package ai.okou.android

import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
class WorkspaceFeedbackTimingTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun failureAndQueuedResultEachGetFiveSecondsOnScreen() {
        val snackbar = SnackbarHostState()
        val queueResult = mutableStateOf(false)
        compose.setContent {
            OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
            LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not refresh") }
            LaunchedEffect(queueResult.value) {
                if (queueResult.value) snackbar.showFeedbackResult("Saved")
            }
        }
        val failure = compose.onNodeWithText("Could not refresh")
        val result = compose.onNodeWithText("Saved")
        failure.assertIsDisplayed()
        compose.runOnIdle { queueResult.value = true }

        compose.mainClock.advanceTimeBy(4_700)
        failure.assertIsDisplayed()
        result.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(650)
        failure.assertDoesNotExist()
        result.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(4_400)
        result.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(600)
        result.assertDoesNotExist()
    }

    @Test
    fun oneTimeFailureHonorsAndroidAccessibilityTimeout() {
        val manager =
            checkNotNull(compose.activity.getSystemService(AccessibilityManager::class.java))
        val accessibility = shadowOf(manager)
        accessibility.setNonInteractiveUiTimeout(8_000)
        try {
            val snackbar = SnackbarHostState()
            compose.setContent {
                OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
                LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not refresh") }
            }
            val failure = compose.onNodeWithText("Could not refresh").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(7_700)
            failure.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(650)
            failure.assertDoesNotExist()
        } finally {
            accessibility.setNonInteractiveUiTimeout(0)
        }
    }
}
