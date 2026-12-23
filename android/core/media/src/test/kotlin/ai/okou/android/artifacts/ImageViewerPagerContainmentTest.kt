package ai.okou.android.artifacts

import ai.okou.android.LocalPlatformAnimationScale
import ai.okou.android.PagerSettlement
import ai.okou.android.rememberPagerSettlement
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.PagerState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = MediaTestApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImageViewerPagerContainmentTest {
    @get:Rule val compose = createComposeRule()

    private fun testBitmap(): Bitmap =
        Bitmap.createBitmap(240, 180, Bitmap.Config.ARGB_8888).apply {
            eraseColor(android.graphics.Color.BLUE)
        }

    private fun hasCustomAction(label: String) =
        SemanticsMatcher("has custom action '$label'") { node ->
            node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == label } == true
        }

    private fun findPresentationWebView(view: View): PresentationWebView? {
        if (view is PresentationWebView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findPresentationWebView(view.getChildAt(i))?.let {
                    return it
                }
            }
        }
        return null
    }

    @Test
    fun asyncImageArrivalMidFlingDoesNotSnapBackToPreviousPage() {
        val pager = PagerState(currentPage = 0) { 2 }
        var page0Bitmap by mutableStateOf<Bitmap?>(null)
        val page1Bitmap = testBitmap()
        lateinit var latestSettlement: PagerSettlement

        compose.setContent {
            MaterialTheme {
                val settlement = rememberPagerSettlement(pager)
                latestSettlement = settlement
                Box(Modifier.size(360.dp, 500.dp)) {
                    ImageViewerGroup(
                        pager = pager,
                        wide = false,
                        activeUnavailable = false,
                        keepNeighbors = true,
                        settlement = settlement,
                        toolbar = { _, _ -> },
                    ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
                        val active = index == settlement.settledPage
                        ImageViewerPage(
                            source =
                                MediaImageSource(
                                    fallbackBitmap = if (index == 0) page0Bitmap else page1Bitmap,
                                ),
                            description = if (index == 0) "First image" else "Second image",
                            zoom = zoom,
                            viewer = viewer,
                            modifier = modifier,
                            animationScale = animationScale,
                            pagingFocus =
                                ViewerPagingFocus(actions = pagingActions, focusForPaging = active),
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.onNodeWithTag("artifact_preview_count").assertTextEquals("1 / 2")
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("image_viewer_pager").performTouchInput {
                swipeLeft(startX = width * 0.85f, endX = width * 0.45f, durationMillis = 60L)
            }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(16L)

            assertTrue("Expected pager to be mid-fling", pager.isScrollInProgress)
            assertTrue(
                "Expected non-zero offset mid-fling",
                kotlin.math.abs(pager.currentPageOffsetFraction) > 0.01f,
            )
            assertFalse(
                "Expected settlement to stay unsettled mid-fling",
                latestSettlement.isSettled,
            )
            assertEquals(0, latestSettlement.settledPage)

            // Deliver page 0's image mid-fling so ZoomableArtifactImage mounts on the departing
            // page.
            page0Bitmap = testBitmap()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(16L)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        assertEquals(1, pager.currentPage)
        assertEquals(1, pager.settledPage)
        compose.onNodeWithTag("artifact_preview_count").assertTextEquals("2 / 2")
        compose
            .onNode(
                hasTestTag("artifact_image_transform") and hasContentDescription("Second image"),
            )
            .assertIsDisplayed()
            .assertIsFocused()
    }

    @Test
    fun touchOpenImageViewerKeepsKeyboardZoomAndPagingImmediatelyAvailable() {
        val pager = PagerState(currentPage = 0) { 2 }
        val firstBitmap = testBitmap()
        val secondBitmap = testBitmap()
        val scale = mutableFloatStateOf(0f)

        compose.setContent {
            CompositionLocalProvider(LocalPlatformAnimationScale provides scale) {
                MaterialTheme {
                    val settlement = rememberPagerSettlement(pager)
                    Box(Modifier.size(360.dp, 500.dp)) {
                        ImageViewerGroup(
                            pager = pager,
                            wide = false,
                            activeUnavailable = false,
                            keepNeighbors = true,
                            settlement = settlement,
                            toolbar = { _, _ -> },
                        ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
                            val active = index == settlement.settledPage
                            ImageViewerPage(
                                source =
                                    MediaImageSource(
                                        fallbackBitmap =
                                            if (index == 0) firstBitmap else secondBitmap,
                                    ),
                                description = if (index == 0) "Photo 1" else "Photo 2",
                                zoom = zoom,
                                viewer = viewer,
                                modifier = modifier,
                                animationScale = animationScale,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions = pagingActions,
                                        focusForPaging = active,
                                    ),
                            )
                        }
                    }
                }
            }
        }

        val first = hasTestTag("artifact_image_transform") and hasContentDescription("Photo 1")
        val fitAction = hasCustomAction("Fit image")
        compose.waitUntil(5_000) {
            compose.onAllNodes(first and hasCustomAction("Zoom in")).fetchSemanticsNodes().size == 1
        }
        compose.onNode(first).assertIsFocused()

        compose.onNode(first).performKeyInput { pressKey(Key.Plus) }
        compose.waitUntil(5_000) {
            compose.onAllNodes(first and fitAction).fetchSemanticsNodes().size == 1
        }

        compose.onNode(first).performKeyInput { pressKey(Key.Zero) }
        compose.waitUntil(5_000) {
            compose.onAllNodes(first and fitAction).fetchSemanticsNodes().isEmpty()
        }

        compose.onNodeWithTag("image_viewer_pager").performKeyInput {
            pressKey(Key.DirectionRight)
        }
        compose.waitForIdle()
        assertEquals(1, pager.currentPage)
        compose
            .onNode(hasTestTag("artifact_image_transform") and hasContentDescription("Photo 2"))
            .assertIsDisplayed()
            .assertIsFocused()
    }

    @Test
    fun presentationWebViewDisablesAndClearsNativeFocusWhenInactiveAndRestoresWhenActive() {
        val pager = PagerState(currentPage = 0) { 2 }
        val secondBitmap = testBitmap()
        lateinit var rootView: View

        compose.setContent {
            rootView = LocalView.current
            MaterialTheme {
                val settlement = rememberPagerSettlement(pager)
                Box(Modifier.size(360.dp, 500.dp)) {
                    ImageViewerGroup(
                        pager = pager,
                        wide = false,
                        activeUnavailable = true,
                        mixedTypes = true,
                        keepNeighbors = true,
                        settlement = settlement,
                        toolbar = { _, _ -> },
                    ) { index, zoom, viewer, pagingActions, modifier, animationScale ->
                        val active = index == settlement.settledPage
                        if (index == 0) {
                            PresentationViewerPage(
                                source =
                                    MediaPresentationSource(
                                        presentation =
                                            HostedPresentation(
                                                "https://slides.example.test/deck".toHttpUrl(),
                                                remainingRetries = 0,
                                            ),
                                    ),
                                description = "Slides",
                                modifier = modifier,
                                active = active,
                                animationScale = animationScale,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions = pagingActions,
                                        focusForPaging = active,
                                    ),
                            )
                        } else {
                            ImageViewerPage(
                                source = MediaImageSource(fallbackBitmap = secondBitmap),
                                description = "Photo 2",
                                zoom = zoom,
                                viewer = viewer,
                                modifier = modifier,
                                animationScale = animationScale,
                                pagingFocus =
                                    ViewerPagingFocus(
                                        actions = pagingActions,
                                        focusForPaging = active,
                                    ),
                            )
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        val webView = compose.runOnIdle { findPresentationWebView(rootView) }
        assertNotNull("Expected PresentationWebView to mount on active page 0", webView)
        val view = checkNotNull(webView)
        val childView = compose.runOnIdle {
            assertTrue(view.isFocusable)
            assertTrue(view.isFocusableInTouchMode)
            assertEquals(ViewGroup.FOCUS_BEFORE_DESCENDANTS, view.descendantFocusability)
            View(view.context)
                .apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    view.addView(this, ViewGroup.LayoutParams(10, 10))
                }
                .also { child ->
                    assertTrue(child.requestFocus())
                    assertTrue(view.hasFocus())
                }
        }

        // Scroll to page 1; page 0's WebView stays retained via keepNeighbors = true.
        compose.runOnIdle { runBlocking { pager.scrollToPage(1) } }
        compose.waitForIdle()
        compose.runOnIdle {
            assertFalse(childView.hasFocus())
            assertFalse(view.hasFocus())
            assertFalse(view.isFocusable)
            assertFalse(view.isFocusableInTouchMode)
            assertEquals(ViewGroup.FOCUS_BLOCK_DESCENDANTS, view.descendantFocusability)
            assertFalse(childView.requestFocus())
            assertFalse(view.hasFocus())
        }

        // Scroll back to page 0; native focusability is restored.
        compose.runOnIdle { runBlocking { pager.scrollToPage(0) } }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(view.isFocusable)
            assertTrue(view.isFocusableInTouchMode)
            assertEquals(ViewGroup.FOCUS_BEFORE_DESCENDANTS, view.descendantFocusability)
            assertTrue(childView.requestFocus())
            assertTrue(view.hasFocus())
        }
    }

    @Test
    fun mediaPlaybackControlBarRejectsFocusEntryWhenInactive() {
        var active by mutableStateOf(false)
        val barFocus = FocusRequester()
        val opened = mutableStateOf(false)
        val position = mutableLongStateOf(0L)
        val speed = mutableFloatStateOf(1f)
        val muted = mutableStateOf(false)

        val keyboardMode =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) =
                    inputMode == InputMode.Keyboard
            }

        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboardMode) {
                MaterialTheme {
                    val controller =
                        rememberArtifactMediaPlayer(
                            content = null,
                            video = false,
                            active = active,
                            paging = false,
                            autoPlay = false,
                            localFile = null,
                            playerOpened = opened,
                            playbackPosition = position,
                            failed = false,
                            onRenewMediaAccess = null,
                            onPlaybackFailure = {},
                            playbackSpeed = speed,
                            muted = muted,
                        )
                    Box(Modifier.size(360.dp, 120.dp).testTag("control_host")) {
                        MediaPlaybackControlBar(
                            controller = controller,
                            active = active,
                            modifier = Modifier.focusRequester(barFocus),
                        )
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertFalse(barFocus.requestFocus()) }

        active = true
        compose.waitForIdle()
        compose.runOnIdle { assertTrue(barFocus.requestFocus()) }
    }
}
