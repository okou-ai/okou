package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.OkouTheme
import ai.okou.android.withKeyboardInput
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@Config(qualifiers = "en-rUS-w412dp-h892dp")
internal class ConversationOverlayCoordinatorTest : ActivityComposeFixture() {
    private class FakeOverlay(
        private val suspendFor: (ConversationOverlay) -> Boolean = { false },
        override val countsAsOpenPanel: Boolean = true,
    ) : ConversationOverlay {
        var closedCount = 0
        var dismissedCount = 0

        override fun canSuspendFor(next: ConversationOverlay): Boolean = suspendFor(next)

        override fun onClosed() {
            closedCount++
        }

        override fun onDismissed() {
            dismissedCount++
        }
    }

    private class FakeReviewOverlay(
        private val label: String = "fake-review",
        private val canOpen: Boolean = true,
        private val suspendFor: (ConversationOverlay) -> Boolean = { false },
        private val invalidation: CompletableDeferred<Boolean>? = null,
    ) : ConversationReviewOverlay {
        var openCount = 0
        var closedCount = 0
        var dismissedCount = 0
        var invalidationStarted = false
        var invalidationCancelled = false

        override fun canSuspendFor(next: ConversationOverlay): Boolean = suspendFor(next)

        override fun open(): Boolean {
            openCount++
            return canOpen
        }

        override suspend fun awaitInvalidation(): Boolean {
            val gate = invalidation ?: return false
            invalidationStarted = true
            return try {
                gate.await()
            } catch (cancelled: CancellationException) {
                invalidationCancelled = true
                throw cancelled
            }
        }

        override fun onClosed() {
            closedCount++
        }

        override fun onDismissed() {
            dismissedCount++
        }

        @Composable
        override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) {
            Button(onClick = onDismiss, modifier = Modifier.testTag("overlay-close-$label")) {
                Text("Close $label")
            }
        }
    }

    @Test
    fun singleOwnerEnforcesMutualExclusionAndRejectsFailedOpen() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)
        val failed = FakeReviewOverlay(canOpen = false)
        assertFalse(coordinator.showOverlay(failed))
        assertEquals(1, failed.openCount)
        assertNull(coordinator.activeOverlay)
        assertFalse(coordinator.hasOpenPanel)

        val firstGate = CompletableDeferred<Boolean>()
        val first = FakeReviewOverlay(label = "first", invalidation = firstGate)
        val second = FakeReviewOverlay(label = "second")
        assertTrue(coordinator.showOverlay(first))
        runCurrent()
        assertSame(first, coordinator.activeOverlay)
        assertTrue(coordinator.hasOpenPanel)
        assertTrue(first.invalidationStarted)

        assertFalse(coordinator.showOverlay(second))
        assertEquals(0, second.openCount)
        assertSame(first, coordinator.activeOverlay)

        assertTrue(coordinator.closeOverlay(first))
        runCurrent()
        assertNull(coordinator.activeOverlay)
        assertFalse(coordinator.hasOpenPanel)
        assertEquals(1, first.closedCount)
        assertEquals(0, first.dismissedCount)
        assertTrue(first.invalidationCancelled)
        assertSame(first, coordinator.overlayState.value.focusReturnTarget)

        assertTrue(coordinator.showOverlay(second))
        assertSame(second, coordinator.activeOverlay)
    }

    @Test
    fun suspendableOverlayStacksRestoresAndDismissesBothLayersOnThreadSwitch() = runTest {
        var extraDismissed = 0
        val coordinator =
            ConversationOverlayCoordinator(
                backgroundScope,
                onDismissExtra = { extraDismissed++ },
            )
        val child = FakeOverlay()
        val parent = FakeOverlay(suspendFor = { it === child })

        assertTrue(coordinator.show(parent))
        assertSame(parent, coordinator.activeOverlay)
        assertTrue(coordinator.isActiveOrSuspended(parent))

        assertTrue(coordinator.show(child))
        assertSame(child, coordinator.activeOverlay)
        assertSame(parent, coordinator.overlayState.value.suspended)
        assertTrue(coordinator.isActiveOrSuspended(parent))
        assertTrue(coordinator.isActiveOrSuspended(child))

        assertTrue(coordinator.close(child, returnFocus = true))
        assertSame(parent, coordinator.activeOverlay)
        assertNull(coordinator.overlayState.value.suspended)
        assertSame(child, coordinator.overlayState.value.focusReturnTarget)
        assertEquals(1, child.closedCount)

        // Stack again and verify thread switch dismisses both layers cleanly.
        assertTrue(coordinator.show(child))
        coordinator.onConversationChanged("thread-a")
        assertSame(child, coordinator.activeOverlay)
        coordinator.onConversationChanged("thread-a")
        assertSame(child, coordinator.activeOverlay)

        coordinator.onConversationChanged("thread-b")
        assertNull(coordinator.activeOverlay)
        assertNull(coordinator.overlayState.value.suspended)
        assertNull(coordinator.overlayState.value.focusReturnTarget)
        assertFalse(coordinator.hasOpenPanel)
        assertEquals(1, parent.dismissedCount)
        assertEquals(1, child.dismissedCount)
        assertEquals(1, extraDismissed)
    }

    @Test
    fun realtimeInvalidationClosesOnlyWhenWatcherSignalsTrue() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)

        val passive = FakeReviewOverlay(label = "passive", invalidation = null)
        assertTrue(coordinator.showOverlay(passive))
        runCurrent()
        assertSame(passive, coordinator.activeOverlay)
        assertTrue(coordinator.closeOverlay(passive))
        runCurrent()

        val stayOpenGate = CompletableDeferred<Boolean>()
        val stayOpen = FakeReviewOverlay(label = "stay", invalidation = stayOpenGate)
        assertTrue(coordinator.showOverlay(stayOpen))
        runCurrent()
        stayOpenGate.complete(false)
        runCurrent()
        assertSame(stayOpen, coordinator.activeOverlay)
        assertTrue(coordinator.closeOverlay(stayOpen))
        runCurrent()

        val closeGate = CompletableDeferred<Boolean>()
        val autoClose = FakeReviewOverlay(label = "auto", invalidation = closeGate)
        assertTrue(coordinator.showOverlay(autoClose))
        runCurrent()
        closeGate.complete(true)
        runCurrent()
        assertNull(coordinator.activeOverlay)
        assertEquals(1, autoClose.closedCount)
        assertSame(autoClose, coordinator.overlayState.value.focusReturnTarget)
    }

    @Test
    fun stackedReviewOverlayResumesParentInvalidationAfterChildCloses() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)
        val childGate = CompletableDeferred<Boolean>()
        val child = FakeReviewOverlay(label = "child", invalidation = childGate)
        val parentGate = CompletableDeferred<Boolean>()
        val parent =
            FakeReviewOverlay(
                label = "parent",
                suspendFor = { it === child },
                invalidation = parentGate,
            )

        assertTrue(coordinator.showOverlay(parent))
        runCurrent()
        assertTrue(parent.invalidationStarted)

        assertTrue(coordinator.showOverlay(child))
        runCurrent()
        assertSame(child, coordinator.activeOverlay)
        assertSame(parent, coordinator.overlayState.value.suspended)
        assertTrue(child.invalidationStarted)

        assertTrue(coordinator.closeOverlay(child))
        runCurrent()
        assertSame(parent, coordinator.activeOverlay)
        assertNull(coordinator.overlayState.value.suspended)

        parentGate.complete(true)
        runCurrent()
        assertNull(coordinator.activeOverlay)
        assertEquals(1, parent.closedCount)
    }

    @Test
    fun clearRetiresActiveAndSuspendedOverlaysWithoutStaleFocusTarget() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)
        val child = FakeOverlay()
        val parent = FakeOverlay(suspendFor = { it === child })

        assertTrue(coordinator.show(parent))
        assertTrue(coordinator.show(child))
        coordinator.clear()
        assertNull(coordinator.activeOverlay)
        assertNull(coordinator.overlayState.value.suspended)
        assertNull(coordinator.overlayState.value.focusReturnTarget)
        assertFalse(coordinator.hasOpenPanel)
    }

    @Test
    fun keyboardFocusReturnsToTriggerButtonWhenOverlayCloses() = compose.withKeyboardInput {
        lateinit var coordinator: ConversationOverlayCoordinator
        val overlay = FakeReviewOverlay(label = "focus")
        compose.setContent {
            val scope = rememberCoroutineScope()
            coordinator = remember(scope) { ConversationOverlayCoordinator(scope) }
            val builtIn = remember(coordinator) { ConversationBuiltInCards(overlays = coordinator) }
            CompositionLocalProvider(LocalConversationBuiltInCards provides builtIn) {
                OkouTheme {
                    val focus =
                        rememberCardOverlayFocus(
                            overlays = coordinator,
                            key = "trigger",
                            busy = false,
                            enabled = true,
                        )
                    Button(
                        onClick = { focus.open(overlay) },
                        modifier =
                            Modifier.testTag("overlay-trigger").focusRequester(focus.requester),
                    ) {
                        Text("Open overlay")
                    }
                    ConversationOverlayContentHost(coordinator)
                }
            }
        }
        compose.onNodeWithTag("overlay-trigger").performClick()
        compose.onNodeWithTag("overlay-close-focus").assertIsDisplayed().performClick()
        compose.onNodeWithTag("overlay-close-focus").assertDoesNotExist()
        compose.onNodeWithTag("overlay-trigger").assertIsFocused()
    }
}
