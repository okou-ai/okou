package ai.okou.android.updates

import ai.okou.android.BuildConfig
import ai.okou.android.MainActivity
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.AndroidUpdates
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class UpdateWindowLifecycleTest {
    @Test
    fun pausedVisibleActivityChecksOnTimeAndRecreationKeepsTheInFlightRound() {
        val app = ApplicationProvider.getApplicationContext<TestOkouApplication>()
        val scheduler = TestCoroutineScheduler()
        val service =
            ControlledUpdates().apply {
                response =
                    AndroidUpdates(
                        null,
                        updateRelease(
                            checkNotNull(
                                canonicalInstalledAndroidVersion(BuildConfig.VERSION_NAME),
                            ),
                        ),
                    )
            }
        AppUpdates(
                service,
                MemoryUpdateStore(),
                BuildConfig.VERSION_NAME,
                35,
                StandardTestDispatcher(scheduler),
                clock = scheduler.timeSource,
            )
            .use { owner ->
                app.updateOwner = owner
                ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                    scenario.onActivity {
                        scheduler.runCurrent()
                        assertEquals(1, service.checks)
                    }

                    scenario.moveToState(Lifecycle.State.STARTED)
                    val discovery = CompletableDeferred<Unit>()
                    scenario.onActivity {
                        service.heldCheck = discovery
                        scheduler.advanceTimeBy(599_999)
                        scheduler.runCurrent()
                        assertEquals(1, service.checks)
                        scheduler.advanceTimeBy(1)
                        scheduler.runCurrent()
                        assertEquals(2, service.checks)
                        assertEquals(UpdateCheck.Checking, owner.state.value.check)
                    }

                    scenario.moveToState(Lifecycle.State.RESUMED)
                    scenario.recreate()
                    scenario.onActivity {
                        scheduler.runCurrent()
                        assertEquals(2, service.checks)
                        assertEquals(UpdateCheck.Checking, owner.state.value.check)
                        discovery.complete(Unit)
                        scheduler.runCurrent()
                        assertEquals(2, service.checks)
                        assertEquals(UpdateCheck.Checked, owner.state.value.check)
                    }
                }
            }
    }
}
