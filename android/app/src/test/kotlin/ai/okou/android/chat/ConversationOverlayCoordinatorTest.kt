package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.OkouTheme
import ai.okou.android.runStep
import ai.okou.android.withKeyboardInput
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
    private open class FakeOverlay(
        private val suspendFor: (ConversationOverlay) -> Boolean = { false },
    ) : ConversationOverlay {
        override val countsAsOpenPanel
            get() = true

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
        private val canOpen: Boolean = true,
        suspendFor: (ConversationOverlay) -> Boolean = { false },
        private val invalidation: CompletableDeferred<Boolean>? = null,
    ) : FakeOverlay(suspendFor), ConversationReviewOverlay {
        override val countsAsOpenPanel
            get() = super<ConversationReviewOverlay>.countsAsOpenPanel

        var openCount = 0
        var invalidationStarted = false
        var invalidationCancelled = false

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

        @Composable
        override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) {
            Button(onClick = onDismiss, modifier = Modifier.testTag("overlay-close")) {
                Text("Close")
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
        val first = FakeReviewOverlay(invalidation = firstGate)
        val second = FakeReviewOverlay()
        runStep { assertTrue(coordinator.showOverlay(first)) }
        assertSame(first, coordinator.activeOverlay)
        assertTrue(coordinator.hasOpenPanel)
        assertTrue(first.invalidationStarted)

        assertFalse(coordinator.showOverlay(second))
        assertEquals(0, second.openCount)
        assertSame(first, coordinator.activeOverlay)

        runStep { assertTrue(coordinator.closeOverlay(first)) }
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
        coordinator.assertCleared()
        assertEquals(1, parent.dismissedCount)
        assertEquals(1, child.dismissedCount)
        assertEquals(1, extraDismissed)
    }

    @Test
    fun realtimeInvalidationClosesOnlyWhenWatcherSignalsTrue() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)

        val passive = FakeReviewOverlay()
        runStep { assertTrue(coordinator.showOverlay(passive)) }
        assertSame(passive, coordinator.activeOverlay)
        runStep { assertTrue(coordinator.closeOverlay(passive)) }

        val stayOpenGate = CompletableDeferred<Boolean>()
        val stayOpen = FakeReviewOverlay(invalidation = stayOpenGate)
        runStep { assertTrue(coordinator.showOverlay(stayOpen)) }
        runStep { stayOpenGate.complete(false) }
        assertSame(stayOpen, coordinator.activeOverlay)
        runStep { assertTrue(coordinator.closeOverlay(stayOpen)) }

        val closeGate = CompletableDeferred<Boolean>()
        val autoClose = FakeReviewOverlay(invalidation = closeGate)
        runStep { assertTrue(coordinator.showOverlay(autoClose)) }
        runStep { closeGate.complete(true) }
        assertNull(coordinator.activeOverlay)
        assertEquals(1, autoClose.closedCount)
        assertSame(autoClose, coordinator.overlayState.value.focusReturnTarget)
    }

    @Test
    fun stackedReviewOverlayResumesParentInvalidationAfterChildCloses() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)
        val childGate = CompletableDeferred<Boolean>()
        val child = FakeReviewOverlay(invalidation = childGate)
        val parentGate = CompletableDeferred<Boolean>()
        val parent =
            FakeReviewOverlay(
                suspendFor = { it === child },
                invalidation = parentGate,
            )

        runStep { assertTrue(coordinator.showOverlay(parent)) }
        assertTrue(parent.invalidationStarted)

        runStep { assertTrue(coordinator.showOverlay(child)) }
        assertSame(child, coordinator.activeOverlay)
        assertSame(parent, coordinator.overlayState.value.suspended)
        assertTrue(child.invalidationStarted)

        runStep { assertTrue(coordinator.closeOverlay(child)) }
        assertSame(parent, coordinator.activeOverlay)
        assertNull(coordinator.overlayState.value.suspended)

        runStep { parentGate.complete(true) }
        assertNull(coordinator.activeOverlay)
        assertEquals(1, parent.closedCount)
    }

    private fun ConversationOverlayCoordinator.assertCleared() {
        assertNull(activeOverlay)
        assertNull(overlayState.value.suspended)
        assertNull(overlayState.value.focusReturnTarget)
        assertFalse(hasOpenPanel)
    }

    @Test
    fun clearRetiresActiveAndSuspendedOverlaysWithoutStaleFocusTarget() = runTest {
        val coordinator = ConversationOverlayCoordinator(backgroundScope)
        val child = FakeOverlay()
        val parent = FakeOverlay(suspendFor = { it === child })

        assertTrue(coordinator.show(parent))
        assertTrue(coordinator.show(child))
        coordinator.clear()
        coordinator.assertCleared()
    }

    @Test
    fun keyboardFocusReturnsToTriggerButtonWhenOverlayCloses() = compose.withKeyboardInput {
        val overlay = FakeReviewOverlay()
        compose.setContent {
            val scope = rememberCoroutineScope()
            val coordinator = remember(scope) { ConversationOverlayCoordinator(scope) }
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
                        modifier = focus.modifier.testTag("overlay-trigger"),
                    ) {
                        Text("Open overlay")
                    }
                    ConversationOverlayContentHost(coordinator)
                }
            }
        }
        tag("overlay-trigger").performClick()
        tag("overlay-close").assertIsDisplayed().performClick()
        tag("overlay-close").assertDoesNotExist()
        tag("overlay-trigger").assertIsFocused()
    }
}
