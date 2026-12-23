package ai.okou.android.chat

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MarkdownLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun tableColumnsKeepTheirNaturalWidthUntilThePageIsTooNarrow() {
        val natural = listOf(80.dp, 120.dp)
        val floors = listOf(60.dp, 70.dp)
        assertEquals(natural, sharedColumnWidths(natural, floors, available = 300.dp))
    }

    @Test
    fun aWideTableSharesItsSlackAndNeverGoesBelowTheLongestWords() {
        val natural = listOf(100.dp, 900.dp)
        val floors = listOf(60.dp, 100.dp)
        val widths = sharedColumnWidths(natural, floors, available = 300.dp)
        assertEquals(450f, widths.sumOf { it.value.toDouble() }.toFloat(), 0.5f)
        assertTrue(widths.zip(floors).all { (width, floor) -> width >= floor })
        assertTrue(widths[1] > widths[0])
        val words = listOf(400.dp, 400.dp)
        assertEquals(words, sharedColumnWidths(natural.map { it + 400.dp }, words, 300.dp))
    }

    @Test
    fun aStartedParseLandsWhileTheTextKeepsGrowingAndTheNewestTextFollows() {
        val input = mutableStateOf(0)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val firstShown = CountDownLatch(1)
        val shown = mutableListOf<Int>()
        compose.setContent {
            val layout =
                rememberMarkdownLayout(input.value) { text ->
                    if (text == 1) {
                        started.countDown()
                        check(finish.await(30, TimeUnit.SECONDS))
                    } else if (text > 1) check(firstShown.await(30, TimeUnit.SECONDS))
                    text
                }
            if (shown.lastOrNull() != layout) shown += layout
            if (layout == 1) firstShown.countDown()
        }
        compose.runOnIdle { input.value = 1 }
        compose.waitUntil(20_000) { compose.runOnIdle { started.count == 0L } }
        for (next in 2..5) compose.runOnIdle { input.value = next }
        finish.countDown()
        compose.waitUntil(20_000) { compose.runOnIdle { shown.last() == 5 } }

        assertEquals(listOf(0, 1), shown.take(2))
        // Whatever arrived during the parse is skipped, not worked through.
        assertTrue("shown $shown", shown.size <= 4)
    }
}
