package ai.okou.android

import ai.okou.android.artifacts.ImageViewerSurface
import ai.okou.android.chat.ComposerSuggestionPopup
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.navigationevent.DirectNavigationEventInput
import androidx.navigationevent.NavigationEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class OkouLiveTransitionTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val input = DirectNavigationEventInput()
    private val owners = mutableMapOf<Boolean, LifecycleOwner>()
    private val homeFocus = FocusRequester()
    private var showingDetail by mutableStateOf(true)
    private var clicks = 0
    private var homeBacks = 0

    @Test
    fun revealIsInertAndCommitPromotesTheSameComposition() {
        render()
        compose.runOnIdle {
            assertEquals(setOf(true), owners.keys)
            assertEquals(Lifecycle.State.RESUMED, owners.getValue(true).lifecycle.currentState)
        }

        drag()
        compose.onNodeWithTag("home").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(Lifecycle.State.STARTED, owners.getValue(false).lifecycle.currentState)
            assertFalse(homeFocus.requestFocus())
        }
        compose.onNodeWithTag("viewport").performTouchInput { click(center) }
        compose.runOnIdle { assertEquals(0, clicks) }
        val homeOwner = compose.runOnIdle { owners.getValue(false) }
        val detailOwner = compose.runOnIdle { owners.getValue(true) }

        compose.runOnIdle { input.backCompleted() }
        compose.onNodeWithTag("home").assertIsDisplayed()
        compose.runOnIdle {
            assertSame("Back remounted the revealed page", homeOwner, owners.getValue(false))
            assertEquals(Lifecycle.State.RESUMED, homeOwner.lifecycle.currentState)
            assertEquals(0, homeBacks)
            assertEquals(Lifecycle.State.DESTROYED, detailOwner.lifecycle.currentState)
        }
    }

    @Test
    fun cancellingDisposesOnlyTheRevealedPage() {
        render()
        drag()
        val homeOwner = compose.runOnIdle { owners.getValue(false) }
        val detailOwner = compose.runOnIdle { owners.getValue(true) }
        compose.runOnIdle { input.backCancelled() }

        compose.onNodeWithTag("detail").assertIsDisplayed()
        compose.runOnIdle {
            assertSame(detailOwner, owners.getValue(true))
            assertEquals(Lifecycle.State.RESUMED, detailOwner.lifecycle.currentState)
            assertEquals(Lifecycle.State.DESTROYED, homeOwner.lifecycle.currentState)
            assertEquals(setOf(true), owners.keys)
        }
    }

    @Test
    fun predictiveBackAtZeroProgressDoesNotBleedUnderlayThroughTransparentPage() {
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Box(Modifier.size(240.dp).background(Color.White).testTag("viewport")) {
                    LivePageHost(
                        showingDetail,
                        IntSize(240, 240),
                        Modifier.fillMaxSize(),
                        predictiveBack =
                            if (showingDetail) {
                                LivePredictiveBackSpec(false) { showingDetail = false }
                            } else null,
                        transition = { _, to ->
                            WorkspacePageTransition(
                                if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                            )
                        },
                    ) { detail ->
                        if (detail) {
                            // Transparent root matching OkouApp's Scaffold-backed screens.
                            Box(Modifier.fillMaxSize().testTag("detail"))
                        } else {
                            Box(Modifier.fillMaxSize().background(Color.Red).testTag("home"))
                        }
                    }
                }
            }
        }

        val viewport = compose.onNodeWithTag("viewport")
        val idle = viewport.captureToImage().toPixelMap()
        assertEquals(Color.White, idle[8, 8])

        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
        }
        compose.waitForIdle()
        val zeroProgress = viewport.captureToImage().toPixelMap()
        assertEquals(
            "Underlay bled through transparent active page at progress=0",
            Color.White,
            zeroProgress[8, 8],
        )

        compose.runOnIdle {
            input.backProgressed(
                NavigationEvent(progress = 0.72f, swipeEdge = NavigationEvent.EDGE_LEFT),
            )
        }
        compose.waitForIdle()
        val dragged = viewport.captureToImage().toPixelMap()
        assertTrue(
            "Expected red underlay to appear on the revealed edge during drag, saw ${dragged[8, 8]}",
            dragged[8, 8].red > 0.7f && dragged[8, 8].green < 0.2f && dragged[8, 8].blue < 0.2f,
        )

        compose.runOnIdle { input.backCancelled() }
        compose.waitForIdle()
        assertEquals(Color.White, viewport.captureToImage().toPixelMap()[8, 8])
    }

    @Test
    fun nonPredictivePushAndPopCapExitingLifecycleAtCreatedAndAllowReversal() {
        showingDetail = false
        render()
        compose.runOnIdle {
            assertEquals(setOf(false), owners.keys)
            assertEquals(Lifecycle.State.RESUMED, owners.getValue(false).lifecycle.currentState)
        }

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { showingDetail = true }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.onNodeWithTag("home").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(Lifecycle.State.RESUMED, owners.getValue(true).lifecycle.currentState)
                assertEquals(Lifecycle.State.CREATED, owners.getValue(false).lifecycle.currentState)
                assertFalse(homeFocus.requestFocus())
            }
            compose.onNodeWithTag("viewport").performTouchInput { click(center) }
            compose.runOnIdle { assertEquals(0, clicks) }

            val homeOwner = compose.runOnIdle { owners.getValue(false) }
            val detailOwner = compose.runOnIdle { owners.getValue(true) }
            compose.runOnIdle { showingDetail = false }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(80)
            compose.waitForIdle()
            compose.runOnIdle {
                assertSame(homeOwner, owners.getValue(false))
                assertEquals(Lifecycle.State.RESUMED, homeOwner.lifecycle.currentState)
                assertEquals(Lifecycle.State.CREATED, detailOwner.lifecycle.currentState)
            }

            compose.mainClock.advanceTimeBy(300)
            compose.waitForIdle()
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(setOf(false), owners.keys)
                assertEquals(Lifecycle.State.DESTROYED, detailOwner.lifecycle.currentState)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun reducedMotionDisablesPredictiveUnderlayAndCommitsCleanly() {
        val resolver = RuntimeEnvironment.getApplication().contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val original = Settings.Global.getString(resolver, setting)
        Settings.Global.putFloat(resolver, setting, 0f)
        try {
            render()
            drag()
            compose.runOnIdle { assertEquals(setOf(true), owners.keys) }
            compose.runOnIdle { input.backCompleted() }
            compose.onNodeWithTag("home").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(setOf(false), owners.keys)
                assertEquals(Lifecycle.State.RESUMED, owners.getValue(false).lifecycle.currentState)
            }
        } finally {
            Settings.Global.putString(resolver, setting, original)
        }
    }

    @Test
    fun inactiveLayerSuppressesSeparateWindowsForImageViewerAndSuggestionPopup() {
        compose.setContent {
            CompositionLocalProvider(LocalDestinationInteractive provides false) {
                Box(Modifier.size(240.dp)) {
                    ImageViewerSurface(
                        wide = true,
                        expanded = true,
                        setExpanded = {},
                        onBack = {},
                        toolbar = { _, _ -> },
                        content = { modifier -> Box(modifier.testTag("expanded_inline_body")) },
                    )
                    ImageViewerSurface(
                        wide = false,
                        expanded = false,
                        setExpanded = {},
                        onBack = {},
                        overlayStart = 0.dp,
                        toolbar = { _, _ -> },
                        content = { modifier -> Box(modifier.testTag("draft_modal_body")) },
                    )
                    ComposerSuggestionPopup(
                        anchor = IntRect(0, 120, 200, 160),
                        heightLimit = 100,
                        tag = "suggestion_popup",
                    ) {
                        Box(Modifier.size(40.dp))
                    }
                }
            }
        }

        assertTrue(compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("expanded_inline_body").assertExists()
        compose.onNodeWithTag("draft_modal_body").assertDoesNotExist()
        compose.onNodeWithTag("suggestion_popup").assertDoesNotExist()
    }

    private fun render() {
        compose.runOnIdle { compose.activity.navigationEventDispatcher.addInput(input) }
        compose.setContent {
            LivePageHost(
                showingDetail,
                IntSize(240, 240),
                Modifier.size(240.dp).testTag("viewport"),
                predictiveBack =
                    if (showingDetail) {
                        LivePredictiveBackSpec(false) { showingDetail = false }
                    } else null,
                transition = { _, to ->
                    WorkspacePageTransition(
                        if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                    )
                },
            ) { detail ->
                val owner = LocalLifecycleOwner.current
                DisposableEffect(owner) {
                    owners[detail] = owner
                    onDispose { owners.remove(detail) }
                }
                if (detail) {
                    Box(Modifier.fillMaxSize().background(Color.Blue).testTag("detail"))
                } else {
                    LiveDestinationBackHandler { homeBacks++ }
                    Box(
                        Modifier.fillMaxSize().background(Color.Red),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier.size(96.dp)
                                .testTag("home")
                                .focusRequester(homeFocus)
                                .clickable { clicks++ }
                                .focusable(),
                        )
                    }
                }
            }
        }
    }

    private fun drag() {
        compose.runOnIdle {
            input.backStarted(NavigationEvent(swipeEdge = NavigationEvent.EDGE_LEFT))
            input.backProgressed(
                NavigationEvent(progress = 0.72f, swipeEdge = NavigationEvent.EDGE_LEFT),
            )
        }
        compose.waitForIdle()
    }
}
