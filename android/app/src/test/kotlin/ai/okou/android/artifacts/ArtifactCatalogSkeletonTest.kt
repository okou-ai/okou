package ai.okou.android.artifacts

import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ArtifactCatalogSkeletonTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun lateMountWaitsOnlyForTheRemainingReadTime() {
        val clock = TestTimeSource()
        val state =
            ArtifactCatalogState(initialReadRound = ArtifactCatalogReadRound(clock.markNow()))
        clock += 160.milliseconds
        compose.setContent {
            OkouTheme(dark = false) {
                if (rememberArtifactCatalogSkeleton(state)) Text("Loading artifacts")
            }
        }
        val skeleton = compose.onNodeWithText("Loading artifacts")

        compose.mainClock.autoAdvance = false
        try {
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(48)
            skeleton.assertDoesNotExist()
            compose.mainClock.advanceTimeBy(100)
            skeleton.assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
