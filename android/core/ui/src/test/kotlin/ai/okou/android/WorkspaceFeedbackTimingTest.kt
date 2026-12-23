package ai.okou.android

import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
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
    fun aDirectPanelFailurePreemptsAResultAndWaitsBehindAnEarlierFailure() {
        val snackbar = SnackbarHostState()
        val fail = mutableStateOf(false)
        compose.setContent {
            OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
            LaunchedEffect(snackbar) { snackbar.showFeedbackResult("Saved") }
            if (fail.value) {
                LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not open") }
                LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not refresh") }
            }
        }
        val result = compose.onNodeWithText("Saved").assertIsDisplayed()
        compose.runOnIdle { fail.value = true }
        val first = compose.onNodeWithText("Could not open").assertIsDisplayed()
        val second = compose.onNodeWithText("Could not refresh")
        result.assertDoesNotExist()
        second.assertDoesNotExist()
        compose.mainClock.advanceTimeBy(5_300)
        first.assertDoesNotExist()
        second.assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_300)
        second.assertDoesNotExist()
        result.assertDoesNotExist()
    }

    @Test
    fun failureInterruptsTheForkActionAndPrecedesAWaitingResult() {
        val snackbar = SnackbarHostState()
        val fail = mutableStateOf(false)
        var outcome: SnackbarResult? = null
        compose.setContent {
            OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
            LaunchedEffect(snackbar) {
                outcome = snackbar.showFeedbackAction("New chat created", "Open")
            }
            LaunchedEffect(snackbar) { snackbar.showFeedbackResult("Copied") }
            if (fail.value) {
                LaunchedEffect(snackbar) { snackbar.showFeedbackFailure("Could not switch") }
            }
        }
        val open = compose.onNodeWithText("Open").assertIsDisplayed()
        val copied = compose.onNodeWithText("Copied")
        copied.assertDoesNotExist()
        compose.runOnIdle { fail.value = true }
        val failure = compose.onNodeWithText("Could not switch").assertIsDisplayed()
        open.assertDoesNotExist()
        copied.assertDoesNotExist()
        compose.runOnIdle { assertEquals(SnackbarResult.Dismissed, outcome) }

        compose.mainClock.advanceTimeBy(5_300)
        failure.assertDoesNotExist()
        copied.assertIsDisplayed()
        open.assertDoesNotExist()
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
    fun actionSnackbarHonorsInteractiveAccessibilityTimeoutAndReturnsAction() {
        val manager =
            checkNotNull(compose.activity.getSystemService(AccessibilityManager::class.java))
        val accessibility = shadowOf(manager)
        accessibility.setInteractiveUiTimeout(8_000)
        try {
            val snackbar = SnackbarHostState()
            val round = mutableStateOf(1)
            val outcomes = mutableListOf<SnackbarResult>()
            compose.setContent {
                OkouTheme { WorkspaceFeedbackHost(snackbar, Modifier) }
                LaunchedEffect(snackbar, round.value) {
                    outcomes += snackbar.showFeedbackAction("New chat created", "Open")
                }
            }
            val notice = compose.onNodeWithText("New chat created").assertIsDisplayed()
            compose.mainClock.advanceTimeBy(4_700)
            notice.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(3_000)
            notice.assertIsDisplayed()
            compose.mainClock.advanceTimeBy(650)
            notice.assertDoesNotExist()
            compose.runOnIdle { assertEquals(listOf(SnackbarResult.Dismissed), outcomes) }

            compose.runOnIdle { round.value = 2 }
            compose.onNodeWithText("Open").assertIsDisplayed().performClick()
            compose.runOnIdle {
                assertEquals(
                    listOf(SnackbarResult.Dismissed, SnackbarResult.ActionPerformed),
                    outcomes,
                )
            }
        } finally {
            accessibility.setInteractiveUiTimeout(0)
        }
    }

    @Test
    fun focusedDismissibleSnackbarRestoresPaneFocusOnTimeout() =
        testFocusedUndoSnackbar { dismiss, restored ->
            compose.mainClock.advanceTimeBy(5_500)
            dismiss.assertDoesNotExist()
            compose.onNodeWithTag("pane_target").assertIsFocused()
            assertEquals(listOf("thread-1"), restored)
        }

    @Test
    fun focusedDismissibleSnackbarRestoresPaneFocusOnDismissActivation() =
        testFocusedUndoSnackbar { dismiss, restored ->
            dismiss.performKeyInput { pressKey(Key.Enter) }
            dismiss.assertDoesNotExist()
            compose.onNodeWithTag("pane_target").assertIsFocused()
            assertEquals(listOf("thread-1"), restored)
        }

    @Test
    fun movingFocusOutOfSnackbarBeforeTimeoutPreservesManualFocus() =
        testFocusedUndoSnackbar(includeOtherTarget = true) { dismiss, restored ->
            val other = compose.onNodeWithTag("other_target")
            other.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            compose.mainClock.advanceTimeBy(5_500)
            dismiss.assertDoesNotExist()
            other.assertIsFocused()
            assertEquals(emptyList<String?>(), restored)
        }

    @Test
    fun snackbarResizeKeepsBottomAnchoredAndMessageBetweenRestingOffsets() {
        val snackbar = SnackbarHostState()
        val scale = mutableFloatStateOf(1f)
        val longMessage = "Could not refresh this workspace.\nCheck your connection.\nTry again."
        val shortMessage = "Saved"
        val content =
            mutableStateOf(
                ChatFeedbackContent(
                    message = longMessage,
                    actionLabel = "Undo",
                    enabled = true,
                    showDismiss = true,
                ),
            )
        compose.setContent {
            OkouTheme {
                CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                        WorkspaceFeedbackHost(
                            snackbar,
                            Modifier,
                            manageTimeout = false,
                            surfaceModifier = Modifier.testTag("feedback-surface"),
                        )
                    }
                }
            }
            LaunchedEffect(snackbar) {
                snackbar.showSnackbar(
                    ChatFeedbackSnackbar(content, UndoSnackbarTime(), undoThreadId = "thread-1"),
                )
            }
        }

        val surface = compose.onNodeWithTag("feedback-surface")
        val longText = compose.onNodeWithText(longMessage).assertIsDisplayed()
        val shortText = compose.onNodeWithText(shortMessage)
        val tallBounds = surface.getUnclippedBoundsInRoot()
        val tallHeight = tallBounds.bottom - tallBounds.top
        val restingBottom = tallBounds.bottom
        val restingTopOffset = longText.getUnclippedBoundsInRoot().top - tallBounds.top
        // iOS centres a one-line message in the 48 dp row and insets taller text by 2 dp, so each
        // message has its own resting offset; while resizing, the message stays between the two.
        var startTopOffset = restingTopOffset

        compose.withManualClock {
            fun sampleTransition(
                message: String,
                textNode: SemanticsNodeInteraction,
                phase: String,
                requireNonNegativeTop: Boolean = false,
            ): List<Dp> {
                compose.runOnIdle { content.value = content.value.copy(message = message) }
                compose.waitForIdle()
                val offsets = mutableListOf<Dp>()
                return buildList {
                    repeat(6) {
                        compose.mainClock.advanceTimeByFrame()
                        compose.waitForIdle()
                        val bounds = surface.getUnclippedBoundsInRoot()
                        add(bounds.bottom - bounds.top)
                        assertTrue(
                            "Snackbar bottom should remain anchored while $phase: $restingBottom vs ${bounds.bottom}",
                            abs(restingBottom.value - bounds.bottom.value) <= 1f,
                        )
                        val offset = textNode.getUnclippedBoundsInRoot().top - bounds.top
                        assertTrue(
                            "Message should not move above the surface while $phase: saw $offset",
                            !requireNonNegativeTop || offset >= 0.dp,
                        )
                        offsets += offset
                    }
                }
                    .also {
                        compose.mainClock.advanceTimeBy(300)
                        compose.waitForIdle()
                        val settled = surface.getUnclippedBoundsInRoot()
                        val endTopOffset = textNode.getUnclippedBoundsInRoot().top - settled.top
                        val low = minOf(startTopOffset, endTopOffset).value - 2f
                        val high = maxOf(startTopOffset, endTopOffset).value + 2f
                        assertTrue(
                            "Message should stay between its resting offsets while $phase: " +
                                "$startTopOffset -> $endTopOffset, saw $offsets",
                            offsets.all { it.value in low..high },
                        )
                        startTopOffset = endTopOffset
                    }
            }

            val shrinkHeights = sampleTransition(shortMessage, shortText, "shrinking")
            val shortBounds = surface.getUnclippedBoundsInRoot()
            val shortHeight = shortBounds.bottom - shortBounds.top
            assertTrue(
                "Expected snackbar to shrink: $tallHeight -> $shortHeight",
                shortHeight < tallHeight,
            )
            assertTrue(
                "Expected intermediate shrinking height between $shortHeight and $tallHeight, saw $shrinkHeights",
                shrinkHeights.any { it < tallHeight - 2.dp && it > shortHeight + 2.dp },
            )

            val growHeights =
                sampleTransition(longMessage, longText, "growing", requireNonNegativeTop = true)
            assertTrue(
                "Expected intermediate growing height between $shortHeight and $tallHeight, saw $growHeights",
                growHeights.any { it > shortHeight + 2.dp && it < tallHeight - 2.dp },
            )
        }
    }

    private fun testFocusedUndoSnackbar(
        includeOtherTarget: Boolean = false,
        verify: (dismiss: SemanticsNodeInteraction, restored: List<String?>) -> Unit,
    ) =
        compose.withKeyboardInput(recreate = true) {
            val snackbar = SnackbarHostState()
            val restored = mutableListOf<String?>()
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
                        if (includeOtherTarget) {
                            Button(onClick = {}, modifier = Modifier.testTag("other_target")) {
                                Text("Other")
                            }
                        }
                        WorkspaceFeedbackHost(
                            snackbar,
                            Modifier,
                            restorePaneFocus = { threadId ->
                                restored += threadId
                                paneFocus.requestFocus()
                            },
                        )
                    }
                }
                LaunchedEffect(snackbar) { snackbar.showSnackbar(undoSnackbar("thread-1")) }
            }

            val dismiss = compose.onNodeWithContentDescription("Dismiss")
            dismiss.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            verify(dismiss, restored)
        }

    private fun undoSnackbar(threadId: String): ChatFeedbackSnackbar =
        ChatFeedbackSnackbar(
            mutableStateOf(
                ChatFeedbackContent(
                    message = "Chat archived",
                    actionLabel = "Undo",
                    enabled = true,
                    showDismiss = true,
                ),
            ),
            UndoSnackbarTime(),
            undoThreadId = threadId,
        )
}
