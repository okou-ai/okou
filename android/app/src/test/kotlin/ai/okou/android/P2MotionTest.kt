package ai.okou.android

import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.state.ChatSearchState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class P2MotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

    @Test
    fun imageOpeningAndInterruptedCloseRemainCenteredInLtr() = checkImageMotion(LayoutDirection.Ltr)

    @Test
    fun imageOpeningAndInterruptedCloseRemainCenteredInRtl() = checkImageMotion(LayoutDirection.Rtl)

    private fun checkImageMotion(direction: LayoutDirection) {
        val preview = mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    OkouNavDisplay(
                        backStack = listOf(preview.value),
                        viewport = IntSize(240, 240),
                        modifier = Modifier.size(240.dp).testTag("viewport"),
                        transition = { _, opening ->
                            artifactPreviewTransition(
                                if (opening) WorkspacePageDirection.Push
                                else WorkspacePageDirection.Pop,
                                openingImage = true,
                            )
                        },
                    ) { image ->
                        Box(
                            Modifier.fillMaxSize()
                                .background(if (image) Color.Blue else Color.Red)
                                .testTag(if (image) "viewer" else "source")
                                .clickable {},
                        )
                    }
                }
            }
        }
        compose.mainClock.autoAdvance = false
        try {
            assertEquals(Color.Red, frame().center())
            compose.runOnIdle { preview.value = true }
            val opening = transitionFrame { it.blue in 0.05f..0.95f }
            assertEquals(Color.Red, opening[0, opening.height / 2])
            assertEquals(Color.Red, opening[opening.width - 1, opening.height / 2])
            compose.onNodeWithTag("source").assertDoesNotExist()

            compose.runOnIdle { preview.value = false }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("viewer").assertDoesNotExist()
            val reversing = frame().center().blue
            assertTrue(
                "Expected the live opening to reverse, saw $reversing",
                reversing in 0.05f..0.95f,
            )
            compose.mainClock.advanceTimeBy(48)
            assertTrue(frame().center().blue < reversing)
            compose.mainClock.advanceTimeBy(OkouMotion.Short4.toLong())
            assertEquals(Color.Red, frame().center())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun shareChromeCrossfadesOnlyItsPixelsAndSettlesAtZeroScale() {
        val sharing = mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.size(240.dp, 64.dp).background(Color.White).testTag("viewport")) {
                    ConversationShareChrome("chat", sharing.value, Alignment.TopStart) { active ->
                        Box(
                            Modifier.size(240.dp, 64.dp)
                                .background(if (active) Color.Blue else Color.Red)
                                .testTag(if (active) "share actions" else "chat actions")
                                .clickable {},
                        )
                    }
                }
            }
        }
        val actions = compose.onNodeWithTag("chat actions")
        val bounds = actions.getUnclippedBoundsInRoot()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { sharing.value = true }
            val blended = transitionFrame { it.blue in 0.05f..0.95f }.center()
            assertTrue(blended.red > blended.green)
            actions.assertDoesNotExist()
            assertEquals(bounds, compose.onNodeWithTag("share actions").getUnclippedBoundsInRoot())

            compose.runOnIdle {
                scale.floatValue = 0f
                sharing.value = false
            }
            compose.mainClock.advanceTimeBy(32)
            assertEquals(Color.Red, frame().center())
            assertEquals(bounds, actions.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("share actions").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun searchOnlyFadesCategoryResultsAndTypingSettlesThemWithoutRelayout() {
        val search = ChatSearchState(type = WorkspaceSearchType.Artifacts)
        var measurements = 0
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.fillMaxSize().background(Color.White).testTag("viewport")) {
                    WorkspaceSearchScreen(
                        ChatListUiState(confirmedAt = 1),
                        search,
                        onOpen = {},
                        artifactsTab = { _, _ ->
                            Box(Modifier.fillMaxSize().background(Color.Blue))
                        },
                        workflowsTab = { _, _ ->
                            LazyColumn(
                                Modifier.fillMaxSize().background(Color.Red).layout {
                                    child,
                                    constraints ->
                                    measurements++
                                    val placeable = child.measure(constraints)
                                    layout(placeable.width, placeable.height) {
                                        placeable.place(0, 0)
                                    }
                                },
                            ) {}
                        },
                    )
                }
            }
        }
        val field = compose.onNodeWithTag("chat_search_query")
        val fieldBounds = field.getUnclippedBoundsInRoot()
        val workflows = compose.onNodeWithTag("search_type_Workflows").performScrollTo()
        compose.mainClock.autoAdvance = false
        try {
            workflows.performClick()
            compose.mainClock.advanceTimeBy(32)
            workflows.assertIsSelected()
            assertTrue(frame().center().green in 0.02f..0.4f)
            val initialMeasurements = compose.runOnIdle { measurements }
            compose.mainClock.advanceTimeBy(48)
            frame()
            assertEquals(initialMeasurements, compose.runOnIdle { measurements })
            assertEquals(fieldBounds, field.getUnclippedBoundsInRoot())

            field.performTextReplacement("release")
            compose.mainClock.advanceTimeBy(32)
            assertEquals(Color.Red, frame().center())

            val artifacts = compose.onNodeWithTag("search_type_Artifacts")
            compose.runOnIdle {
                scale.floatValue = 0f
                search.selectType(WorkspaceSearchType.Artifacts)
            }
            compose.mainClock.advanceTimeBy(32)
            artifacts.assertIsSelected()
            assertEquals(Color.Blue, frame().center())
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun frame(): PixelMap = compose.onNodeWithTag("viewport").captureToImage().toPixelMap()

    private fun transitionFrame(expected: (Color) -> Boolean): PixelMap {
        val samples = mutableListOf<Color>()
        repeat(12) {
            compose.mainClock.advanceTimeByFrame()
            val frame = frame()
            val color = frame.center()
            if (expected(color)) return frame
            samples.add(color)
        }
        error("No blended frame in the animation interval. Sampled $samples")
    }

    private fun PixelMap.center(): Color = this[width / 2, height / 2]
}
