package ai.okou.android

import ai.okou.android.artifacts.*
import ai.okou.android.chat.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.test.*
import androidx.lifecycle.*
import androidx.lifecycle.compose.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

internal class OkouLiveTransitionEffectsTest : OkouLiveTransitionFixture() {
    @Test
    fun customLocalLifecycleOwnerOverridesOuterScopedEntryLifecycleState() {
        val startedOverride = lifecycleOwner(Lifecycle.State.STARTED)
        val resumedOverride = lifecycleOwner(Lifecycle.State.RESUMED)
        var insideResumedOuter = true
        var insideStartedOuter = false
        compose.setContent {
            ScopedEntryLifecycleOwner(Lifecycle.State.RESUMED) {
                CompositionLocalProvider(LocalLifecycleOwner provides startedOverride) {
                    insideResumedOuter = rememberDestinationResumed()
                }
            }
            ScopedEntryLifecycleOwner(Lifecycle.State.STARTED) {
                CompositionLocalProvider(LocalLifecycleOwner provides resumedOverride) {
                    insideStartedOuter = rememberDestinationResumed()
                }
            }
        }

        updateAndSettle {
            assertFalse(insideResumedOuter)
            assertTrue(insideStartedOuter)
            startedOverride.lifecycle.currentState = Lifecycle.State.RESUMED
            resumedOverride.lifecycle.currentState = Lifecycle.State.STARTED
        }
        compose.runOnIdle {
            assertTrue(insideResumedOuter)
            assertFalse(insideStartedOuter)
        }
    }

    private fun lifecycleOwner(state: Lifecycle.State) =
        object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this).apply { currentState = state }
        }
}
