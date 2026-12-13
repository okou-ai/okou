package ai.okou.android.artifacts

import ai.okou.android.ChatListApiFixture
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.state.ArtifactPageState
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.AnnotatedString
import androidx.lifecycle.ViewModelStore
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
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

    @Test
    fun inactiveSelectionPreviewRetainsItsItemWhenSharedPreviewSwitchesAndReflectsRevocation() {
        val owners = ViewModelStore()
        try {
            ChatListApiFixture().use { api ->
                val model =
                    ArtifactCatalogModel(api.service.artifacts) {
                        throw AssertionError("Unexpected session failure", it)
                    }
                owners.put("artifactCatalog", model)
                val firstItem = ArtifactItem("art-1", "First note", ArtifactKind.File, null)
                val secondItem = ArtifactItem("art-2", "Second note", ArtifactKind.File, null)
                var interactive by mutableStateOf(true)
                var catalogState by
                    mutableStateOf(
                        ArtifactCatalogState(
                            preview =
                                ArtifactPreviewState(
                                    id = firstItem.id,
                                    item = firstItem,
                                    content = ArtifactContent.Text(AnnotatedString("First body")),
                                ),
                        ),
                    )
                val page = ArtifactPageState()
                compose.setContent {
                    OkouTheme(dark = false) {
                        val saveLauncher = rememberArtifactSaveLauncher(model, page)
                        CompositionLocalProvider(LocalDestinationInteractive provides interactive) {
                            ArtifactSelectionPreview(
                                model = model,
                                state = catalogState,
                                page = page,
                                selectedId = firstItem.id,
                                wide = false,
                                saveLauncher = saveLauncher,
                                onBack = {},
                                backLabel = R.string.back,
                            )
                        }
                    }
                }
                compose.onNodeWithText("First body").assertIsDisplayed()

                compose.runOnIdle {
                    interactive = false
                    catalogState =
                        ArtifactCatalogState(
                            preview =
                                ArtifactPreviewState(
                                    id = secondItem.id,
                                    item = secondItem,
                                    content = ArtifactContent.Text(AnnotatedString("Second body")),
                                ),
                        )
                }
                compose.onNodeWithText("First body", useUnmergedTree = true).assertExists()
                compose.onNodeWithText("Second body", useUnmergedTree = true).assertDoesNotExist()

                compose.runOnIdle {
                    catalogState =
                        ArtifactCatalogState(
                            preview =
                                ArtifactPreviewState(
                                    id = firstItem.id,
                                    item = null,
                                    problem = ArtifactProblem.Denied,
                                ),
                        )
                }
                compose.onNodeWithText("First body", useUnmergedTree = true).assertDoesNotExist()
            }
        } finally {
            owners.clear()
        }
    }
}
