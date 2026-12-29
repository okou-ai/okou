package ai.okou.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.relocation.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.Config

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class LivePagerPageTest : CoreUiContentFixture() {

    private fun renderLivePager(
        pager: PagerState,
        width: Dp = 360.dp,
        height: Dp = 400.dp,
        onSettlement: (PagerSettlement) -> Unit = {},
        setup: @Composable () -> Unit = {},
        pageContent: @Composable (Int) -> Unit,
    ) = compose.setContent {
        MaterialTheme {
            val settlement = rememberPagerSettlement(pager)
            onSettlement(settlement)
            setup()
            HorizontalPager(
                state = pager,
                beyondViewportPageCount = 1,
                modifier = Modifier.size(width, height).testTag("test_pager"),
            ) { page ->
                LivePagerPage(
                    active = page == settlement.settledPage,
                    settled = settlement.isSettled,
                    modifier = Modifier.fillMaxSize(),
                ) {
                    pageContent(page)
                }
            }
        }
    }

    @Test
    fun innerVerticalAndHorizontalScrollablesStillRespondToBringIntoView() {
        val pager = PagerState(currentPage = 0) { 2 }
        val bottomFocus = FocusRequester()
        val endFocus = FocusRequester()
        val verticalScroll = ScrollState(0)
        val horizontalScroll = ScrollState(0)

        renderLivePager(pager = pager, width = 320.dp, height = 240.dp) { page ->
            if (page == 0)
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
            else Box(Modifier.fillMaxSize())
        }

        compose.waitForIdle()
        compose.updateAndSettle { assertTrue(bottomFocus.requestFocus()) }
        assertTrue("Expected inner vertical scroll to advance", verticalScroll.value > 0)
        assertEquals(0, pager.currentPage)
        assertEquals(0f, pager.currentPageOffsetFraction, 1e-4f)

        compose.updateAndSettle { assertTrue(endFocus.requestFocus()) }
        assertTrue("Expected inner horizontal scroll to advance", horizontalScroll.value > 0)
        assertEquals(0, pager.currentPage)
        assertEquals(0f, pager.currentPageOffsetFraction, 1e-4f)
    }
}
