package ai.okou.android.chat

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WorkspaceRealtimeLifecycleTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun reportsStartedStateTransitionsAndHandlesStartedOrStoppedDispose() {
        val lifecycle = TestLifecycleOwner(Lifecycle.State.CREATED)
        val stoppedLifecycle = TestLifecycleOwner(Lifecycle.State.CREATED)
        val events = mutableListOf<Boolean>()
        val stoppedEvents = mutableListOf<Boolean>()
        var mounted by mutableStateOf(true)
        var stoppedMounted by mutableStateOf(true)
        val controller = RealtimeForegroundController { events += it }
        val stoppedController = RealtimeForegroundController { stoppedEvents += it }

        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                if (mounted) WorkspaceRealtimeLifecycle(controller)
            }
            CompositionLocalProvider(LocalLifecycleOwner provides stoppedLifecycle) {
                if (stoppedMounted) WorkspaceRealtimeLifecycle(stoppedController)
            }
        }
        compose.runOnIdle {
            assertEquals(listOf(false), events)
            assertEquals(listOf(false), stoppedEvents)
        }

        // Disposing while stopped must not emit a duplicate background signal.
        compose.runOnIdle { stoppedMounted = false }
        compose.runOnIdle { assertEquals(listOf(false), stoppedEvents) }

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
        compose.runOnIdle { assertEquals(listOf(false, true), events) }

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.RESUMED }
        compose.runOnIdle { assertEquals(listOf(false, true), events) }

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
        compose.runOnIdle { assertEquals(listOf(false, true), events) }

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { assertEquals(listOf(false, true, false), events) }

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
        compose.runOnIdle { assertEquals(listOf(false, true, false, true), events) }

        compose.runOnIdle { mounted = false }
        compose.runOnIdle { assertEquals(listOf(false, true, false, true, false), events) }

        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.CREATED }
        compose.runOnIdle { lifecycle.currentState = Lifecycle.State.STARTED }
        compose.runOnIdle { assertEquals(listOf(false, true, false, true, false), events) }
    }

    @Test
    fun switchingControllerStopsRetiredOwnerAndStartsReplacement() {
        val lifecycle = TestLifecycleOwner(Lifecycle.State.STARTED)
        val firstEvents = mutableListOf<Boolean>()
        val secondEvents = mutableListOf<Boolean>()
        val first = RealtimeForegroundController { firstEvents += it }
        val second = RealtimeForegroundController { secondEvents += it }
        var active by mutableStateOf(first)

        compose.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycle) {
                WorkspaceRealtimeLifecycle(active)
            }
        }
        compose.runOnIdle {
            assertEquals(listOf(true), firstEvents)
            assertEquals(emptyList<Boolean>(), secondEvents)
        }

        compose.runOnIdle { active = second }
        compose.runOnIdle {
            assertEquals(listOf(true, false), firstEvents)
            assertEquals(listOf(true), secondEvents)
        }
    }
}
