package ai.okou.android

import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class LivePagerPageTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun departingPageFocusAndBringIntoViewDuringFlingDoNotReversePager() {
        val pager = PagerState(currentPage = 0) { 2 }
        val page0Focus = FocusRequester()
        val page0BringIntoView = BringIntoViewRequester()
        lateinit var latestSettlement: PagerSettlement
        var triggerBringIntoView by mutableStateOf(false)

        compose.setContent {
            MaterialTheme {
                val settlement = rememberPagerSettlement(pager)
                latestSettlement = settlement
                val scope = rememberCoroutineScope()
                LaunchedEffect(triggerBringIntoView) {
                    if (triggerBringIntoView) {
                        scope.launch { page0BringIntoView.bringIntoView() }
                    }
                }
                HorizontalPager(
                    state = pager,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.size(360.dp, 400.dp).testTag("test_pager"),
                ) { page ->
                    LivePagerPage(
                        active = page == settlement.settledPage,
                        settled = settlement.isSettled,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (page == 0) {
                            Box(
                                Modifier.fillMaxSize()
                                    .bringIntoViewRequester(page0BringIntoView)
                                    .focusRequester(page0Focus)
                                    .focusable()
                                    .testTag("page_0"),
                            )
                        } else {
                            Box(Modifier.fillMaxSize().focusable().testTag("page_1"))
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            // Fast swipe left to initiate a forward fling from page 0 toward page 1.
            compose.onNodeWithTag("test_pager").performTouchInput {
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

            // Mid-fling, trigger both focus acquisition and BringIntoView on the departing page 0.
            compose.runOnUiThread {
                page0Focus.requestFocus()
                triggerBringIntoView = true
            }
            compose.mainClock.advanceTimeBy(16L)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        assertEquals(1, pager.currentPage)
        assertEquals(1, latestSettlement.settledPage)
        assertTrue(latestSettlement.isSettled)
    }

    @Test
    fun innerVerticalAndHorizontalScrollablesStillRespondToBringIntoView() {
        val pager = PagerState(currentPage = 0) { 2 }
        val bottomFocus = FocusRequester()
        val endFocus = FocusRequester()
        val verticalScroll = androidx.compose.foundation.ScrollState(0)
        val horizontalScroll = androidx.compose.foundation.ScrollState(0)

        compose.setContent {
            MaterialTheme {
                val settlement = rememberPagerSettlement(pager)
                HorizontalPager(
                    state = pager,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.size(320.dp, 240.dp).testTag("test_pager"),
                ) { page ->
                    LivePagerPage(
                        active = page == settlement.settledPage,
                        settled = settlement.isSettled,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (page == 0) {
                            Column(Modifier.fillMaxSize().verticalScroll(verticalScroll)) {
                                Row(Modifier.fillMaxWidth().horizontalScroll(horizontalScroll)) {
                                    Spacer(Modifier.width(500.dp))
                                    Box(
                                        Modifier.size(80.dp, 48.dp)
                                            .focusRequester(endFocus)
                                            .focusable()
                                            .testTag("inner_end"),
                                    )
                                }
                                Spacer(Modifier.height(500.dp))
                                Box(
                                    Modifier.size(80.dp, 48.dp)
                                        .focusRequester(bottomFocus)
                                        .focusable()
                                        .testTag("inner_bottom"),
                                )
                            }
                        } else {
                            Box(Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        compose.runOnIdle { assertTrue(bottomFocus.requestFocus()) }
        compose.waitForIdle()
        assertTrue("Expected inner vertical scroll to advance", verticalScroll.value > 0)
        assertEquals(0, pager.currentPage)
        assertEquals(0f, pager.currentPageOffsetFraction, 1e-4f)

        compose.runOnIdle { assertTrue(endFocus.requestFocus()) }
        compose.waitForIdle()
        assertTrue("Expected inner horizontal scroll to advance", horizontalScroll.value > 0)
        assertEquals(0, pager.currentPage)
        assertEquals(0f, pager.currentPageOffsetFraction, 1e-4f)
    }

    @Test
    fun rememberPagerSettlementHoldsPreviousPageAcrossPastHalfReleaseUntilSnapFinishes() {
        val pager = PagerState(currentPage = 0) { 2 }
        lateinit var latestSettlement: PagerSettlement

        compose.setContent {
            MaterialTheme {
                latestSettlement = rememberPagerSettlement(pager)
                HorizontalPager(
                    state = pager,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.size(360.dp, 400.dp).testTag("test_pager"),
                ) { page ->
                    LivePagerPage(
                        active = page == latestSettlement.settledPage,
                        settled = latestSettlement.isSettled,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        Box(Modifier.fillMaxSize()) { Text("Page $page") }
                    }
                }
            }
        }

        compose.waitForIdle()
        assertEquals(PagerSettlement(settledPage = 0, isSettled = true), latestSettlement)

        compose.mainClock.autoAdvance = false
        try {
            // Drag slowly past 50% so currentPage flips to 1 while offsetFraction stays non-zero.
            compose.onNodeWithTag("test_pager").performTouchInput {
                down(center)
                moveBy(Offset(-width * 0.35f, 0f), delayMillis = 100L)
                moveBy(Offset(-width * 0.30f, 0f), delayMillis = 100L)
            }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(1, pager.currentPage)
            assertEquals(0, latestSettlement.settledPage)
            assertFalse(latestSettlement.isSettled)

            // Release: raw pager.settledPage can advance immediately at snap handoff, while
            // rememberPagerSettlement must keep page 0 active until the snap reaches rest.
            compose.onNodeWithTag("test_pager").performTouchInput { up() }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(1, pager.currentPage)
            assertTrue(
                "Expected non-zero offset during snap",
                kotlin.math.abs(pager.currentPageOffsetFraction) >= 0.005f,
            )
            assertEquals(0, latestSettlement.settledPage)
            assertFalse(latestSettlement.isSettled)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitForIdle()

        assertEquals(1, pager.currentPage)
        assertEquals(PagerSettlement(settledPage = 1, isSettled = true), latestSettlement)
    }

    @Test
    fun livePagerPageFencesInactiveFocusAndClearsDepartingFocusWithoutWipingNewPage() {
        val pager = PagerState(currentPage = 0) { 3 }
        val focus0 = FocusRequester()
        val focus1 = FocusRequester()
        val focus2 = FocusRequester()
        var page0Focused by mutableStateOf(false)
        var page1Focused by mutableStateOf(false)

        compose.setContent {
            MaterialTheme {
                val settlement = rememberPagerSettlement(pager)
                HorizontalPager(
                    state = pager,
                    beyondViewportPageCount = 1,
                    modifier = Modifier.size(360.dp, 400.dp).testTag("test_pager"),
                ) { page ->
                    LivePagerPage(
                        active = page == settlement.settledPage,
                        settled = settlement.isSettled,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        when (page) {
                            0 ->
                                Box(
                                    Modifier.fillMaxSize()
                                        .focusRequester(focus0)
                                        .onFocusChanged { page0Focused = it.isFocused }
                                        .focusable()
                                        .testTag("page_0"),
                                )
                            1 -> {
                                LaunchedWhenInteractive(
                                    focus1,
                                    enabled = LocalPagerSettled.current,
                                ) {
                                    focus1.requestFocus()
                                }
                                Box(
                                    Modifier.fillMaxSize()
                                        .focusRequester(focus1)
                                        .onFocusChanged { page1Focused = it.isFocused }
                                        .focusable()
                                        .testTag("page_1"),
                                )
                            }
                            else ->
                                Box(
                                    Modifier.fillMaxSize()
                                        .focusRequester(focus2)
                                        .focusable()
                                        .testTag("page_2"),
                                )
                        }
                    }
                }
            }
        }

        compose.runOnIdle { assertTrue(focus0.requestFocus()) }
        compose.onNodeWithTag("page_0").assertIsFocused()

        // Inactive adjacent page 1 must reject programmatic focus entry.
        compose.runOnIdle { assertFalse(focus1.requestFocus()) }
        compose.onNodeWithTag("page_0").assertIsFocused()

        // Moving to page 1 lets page 1 claim focus without page 0's clearFocus wiping it.
        compose.runOnIdle { runBlocking { pager.scrollToPage(1) } }
        compose.waitForIdle()
        compose.onNodeWithTag("page_1").assertIsFocused()
        assertFalse(page0Focused)
        compose.runOnIdle { assertFalse(focus0.requestFocus()) }

        // Moving to page 2 (which does not request focus) clears page 1's lingering focus.
        compose.runOnIdle { runBlocking { pager.scrollToPage(2) } }
        compose.waitForIdle()
        assertFalse(page1Focused)
        compose.onNodeWithTag("page_2").assertIsNotFocused()
    }

    @Test
    fun launchedWhenInteractiveEnabledPreservesCompletionAndDefersPendingEffects() {
        var enabled by mutableStateOf(true)
        var mountSecond by mutableStateOf(false)
        var firstRuns by mutableIntStateOf(0)
        var secondRuns by mutableIntStateOf(0)

        compose.setContent {
            MaterialTheme {
                LaunchedWhenInteractive("first", enabled = enabled) { firstRuns++ }
                if (mountSecond) {
                    LaunchedWhenInteractive("second", enabled = enabled) { secondRuns++ }
                }
                Button(onClick = {}) { Text("Anchor") }
            }
        }

        compose.waitForIdle()
        assertEquals(1, firstRuns)
        assertEquals(0, secondRuns)

        compose.runOnIdle {
            enabled = false
            mountSecond = true
        }
        compose.waitForIdle()
        assertEquals(1, firstRuns)
        assertEquals(0, secondRuns)

        compose.runOnIdle { enabled = true }
        compose.waitForIdle()
        assertEquals(1, firstRuns)
        assertEquals(1, secondRuns)
    }
}
