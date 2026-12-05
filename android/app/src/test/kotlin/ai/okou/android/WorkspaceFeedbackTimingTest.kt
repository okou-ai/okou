package ai.okou.android

import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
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
    fun aSuccessThatYieldsToAnErrorDoesNotAppearAgain() {
        val snackbar = SnackbarHostState()
        val result = mutableStateOf<FeedbackReceipt<String>?>(FeedbackReceipt("Copied"))
        val error = mutableStateOf<FeedbackReceipt<String>?>(null)
        compose.setContent {
            OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
            PaneFeedback(
                errors =
                    listOf(
                        error.value?.let { receipt ->
                            PaneFeedbackError(receipt.order) {
                                PaneFeedbackFailure(snackbar, receipt, receipt.value) {
                                    error.value = null
                                }
                            }
                        },
                    ),
                result = {
                    result.value?.let { receipt ->
                        PaneFeedbackResult(snackbar, receipt, receipt.value) { result.value = null }
                    }
                },
            )
        }
        val copied = compose.onNodeWithText("Copied").assertIsDisplayed()
        compose.runOnIdle { error.value = FeedbackReceipt("Could not refresh") }
        val failure = compose.onNodeWithText("Could not refresh").assertIsDisplayed()
        copied.assertDoesNotExist()

        compose.mainClock.advanceTimeBy(5_400)
        failure.assertDoesNotExist()
        copied.assertDoesNotExist()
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

    @Test
    fun focusedDismissibleSnackbarRestoresPaneFocusOnTimeout() = withKeyboard {
        val snackbar = SnackbarHostState()
        val restores = AtomicInteger()
        compose.setContent {
            val paneFocus = remember { FocusRequester() }
            OkouTheme {
                Column {
                    Button(
                        onClick = {},
                        modifier = Modifier.focusRequester(paneFocus).testTag("pane_target"),
                    ) {
                        Text("Pane")
                    }
                    WorkspaceFeedbackHost(
                        snackbar,
                        Modifier,
                        showDismissAction = true,
                        restorePaneFocus = {
                            restores.incrementAndGet()
                            paneFocus.requestFocus()
                        },
                    )
                }
            }
            LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Chat archived") }
        }

        val dismiss = compose.onNodeWithContentDescription("Dismiss")
        dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

        compose.mainClock.advanceTimeBy(5_500)
        dismiss.assertDoesNotExist()
        compose.onNodeWithTag("pane_target").assertIsFocused()
        assertEquals(1, restores.get())
    }

    @Test
    fun focusedDismissibleSnackbarRestoresPaneFocusOnDismissActivation() = withKeyboard {
        val snackbar = SnackbarHostState()
        val restores = AtomicInteger()
        compose.setContent {
            val paneFocus = remember { FocusRequester() }
            OkouTheme {
                Column {
                    Button(
                        onClick = {},
                        modifier = Modifier.focusRequester(paneFocus).testTag("pane_target"),
                    ) {
                        Text("Pane")
                    }
                    WorkspaceFeedbackHost(
                        snackbar,
                        Modifier,
                        restorePaneFocus = {
                            restores.incrementAndGet()
                            paneFocus.requestFocus()
                        },
                    )
                }
            }
            LaunchedEffect(snackbar) {
                snackbar.showSnackbar(
                    object : SnackbarVisuals {
                        override val actionLabel = "Undo"
                        override val duration = SnackbarDuration.Indefinite
                        override val message = "Chat archived"
                        override val withDismissAction = true
                    },
                )
            }
        }

        val dismiss = compose.onNodeWithContentDescription("Dismiss")
        dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        dismiss.performKeyInput { pressKey(Key.Enter) }

        dismiss.assertDoesNotExist()
        compose.onNodeWithTag("pane_target").assertIsFocused()
        assertEquals(1, restores.get())
    }

    @Test
    fun movingFocusOutOfSnackbarBeforeTimeoutPreservesManualFocus() = withKeyboard {
        val snackbar = SnackbarHostState()
        val restores = AtomicInteger()
        compose.setContent {
            val paneFocus = remember { FocusRequester() }
            OkouTheme {
                Column {
                    Button(
                        onClick = {},
                        modifier = Modifier.focusRequester(paneFocus).testTag("pane_target"),
                    ) {
                        Text("Pane")
                    }
                    Button(onClick = {}, modifier = Modifier.testTag("other_target")) {
                        Text("Other")
                    }
                    WorkspaceFeedbackHost(
                        snackbar,
                        Modifier,
                        showDismissAction = true,
                        restorePaneFocus = {
                            restores.incrementAndGet()
                            paneFocus.requestFocus()
                        },
                    )
                }
            }
            LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Chat archived") }
        }

        val dismiss = compose.onNodeWithContentDescription("Dismiss")
        dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val other = compose.onNodeWithTag("other_target")
        other.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()

        compose.mainClock.advanceTimeBy(5_500)
        dismiss.assertDoesNotExist()
        other.assertIsFocused()
        assertEquals(0, restores.get())
    }

    private fun withKeyboard(test: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            test()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}
