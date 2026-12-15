package ai.okou.android.connectors

import ai.okou.android.ConnectorApiFixture
import ai.okou.android.TestOkouApplication
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
internal class ConnectorVisibilityLifecycleTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun directoryReadsOncePerOpeningAndForegroundReturn() =
        withDirectory(Lifecycle.State.RESUMED) { fixture, model, owner, open ->
            awaitOverview(fixture, model, 1)
            compose.runOnIdle { open.value = false }
            compose.waitForIdle()
            assertFalse(model.isForeground)
            compose.runOnIdle { open.value = true }
            awaitOverview(fixture, model, 2)

            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            assertFalse(model.isForeground)
            assertEquals(2, fixture.overviewRequests.get())
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            awaitOverview(fixture, model, 3)

            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.CREATED }
            assertFalse(model.isForeground)
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            awaitOverview(fixture, model, 4)
        }

    @Test
    fun directoryMountedBeforeResumeWaitsUntilResumed() =
        withDirectory(Lifecycle.State.CREATED) { fixture, model, owner, _ ->
            compose.waitForIdle()
            assertFalse(model.isForeground)
            assertEquals(0, fixture.overviewRequests.get())
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            compose.waitForIdle()
            assertFalse(model.isForeground)
            assertEquals(0, fixture.overviewRequests.get())
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
            awaitOverview(fixture, model, 1)
            compose.runOnIdle { owner.lifecycle.currentState = Lifecycle.State.STARTED }
            assertFalse(model.isForeground)
            assertEquals(1, fixture.overviewRequests.get())
        }

    private class Host : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private fun withDirectory(
        initialState: Lifecycle.State,
        exercise:
            (
                ConnectorApiFixture,
                ConnectorModel,
                Host,
                MutableState<Boolean>,
            ) -> Unit,
    ) {
        ConnectorApiFixture().use { fixture ->
            val owner = compose.runOnUiThread {
                Host().apply { lifecycle.currentState = initialState }
            }
            val open = mutableStateOf(true)
            val model = compose.runOnUiThread {
                ConnectorModel(fixture.service, { true }) { throw it }
            }
            val modelJob = model.viewModelScope.coroutineContext.job
            try {
                compose.setContent {
                    CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                        ConnectorVisibilityLifecycle(model, open.value)
                        if (open.value) {
                            DisposableEffect(model) {
                                model.setOpen(true, loadBrowse = false)
                                onDispose { model.setOpen(false) }
                            }
                        }
                    }
                }
                exercise(fixture, model, owner, open)
            } finally {
                try {
                    compose.activityRule.scenario.close()
                } finally {
                    compose.runOnUiThread { model.viewModelScope.cancel() }
                    compose.waitUntil("connector model cancellation to complete", 10_000) {
                        // Cancellation continuations can reach the main looper after close.
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }

    private fun awaitOverview(fixture: ConnectorApiFixture, model: ConnectorModel, count: Int) {
        compose.waitUntil("connector overview read $count to settle", 10_000) {
            compose.runOnIdle {
                val connected = model.uiState.value.connected
                fixture.overviewRequests.get() >= count &&
                    connected.data != null &&
                    connected.startedAt == null
            }
        }
        assertEquals(count, fixture.overviewRequests.get())
    }
}
