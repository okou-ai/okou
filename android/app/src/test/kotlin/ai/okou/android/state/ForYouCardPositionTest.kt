package ai.okou.android.state

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ForYouCardPositionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun cardsComposedDuringUncommittedSwipesDoNotFillSavedState() {
        var neighbors by mutableStateOf(1..240)
        compose.setContent {
            val positions = rememberForYouCardPositions()
            SideEffect { positions.open("selected") }
            positions.Content("selected") { rememberScrollState() }
            // Batch the adjacent pages that would be composed and discarded across deck refreshes.
            for (page in neighbors) {
                val id = "00000000-0000-4000-8000-${page.toString().padStart(12, '0')}"
                key(id) {
                    positions.Content(id) {
                        rememberScrollState()
                        rememberForYouFocusReturn()
                    }
                }
            }
        }
        compose.runOnIdle { neighbors = IntRange.EMPTY }
        compose.runOnIdle {
            val saved = Bundle()
            InstrumentationRegistry.getInstrumentation()
                .callActivityOnSaveInstanceState(compose.activity, saved)
            SavedStatePolicy.verify(saved)
        }
    }
}
