package ai.okou.android.artifacts

import ai.okou.android.LocalOkouPagePull
import ai.okou.android.OkouPagePull
import ai.okou.android.OkouPreviewWindowPage
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = MediaTestApplication::class,
)
class PreviewPullToDismissTest {
    @get:Rule val compose = createComposeRule()

    private class RecordingPull : OkouPagePull() {
        val fractions = mutableListOf<Float>()
        val releases = mutableListOf<Boolean>()

        override val canPull = true

        override fun pull(progress: Float) {
            fractions += progress
        }

        override fun release(dismiss: Boolean) {
            releases += dismiss
        }
    }

    private val page = RecordingPull()

    private fun setPreview(content: @Composable () -> Unit) {
        compose.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalOkouPagePull provides page) { Preview(content) }
            }
        }
    }

    @Composable
    private fun Preview(content: @Composable () -> Unit) {
        ImageViewerSurface(
            wide = false,
            expanded = false,
            setExpanded = {},
            toolbar = { _, _ -> },
        ) { modifier ->
            Box(modifier.fillMaxSize().testTag("preview")) { content() }
        }
    }

    /** Slow enough at the end that only the distance decides. */
    private fun drag(x: Float = 0f, y: Float = 0f) {
        compose.onNodeWithTag("preview").performTouchInput {
            down(Offset(width / 2f, height * 0.3f))
            repeat(10) { moveBy(Offset(x / 10f, y / 10f)) }
            advanceEventTime(200)
            moveBy(Offset.Zero)
            up()
        }
        compose.waitForIdle()
    }

    @Test
    fun aLongPullDismissesAndAShortOneReturns() {
        setPreview {}

        drag(y = 120f)
        assertEquals(listOf(false), page.releases)
        assertTrue(page.fractions.max() in 0.05f..0.25f)

        drag(y = 400f)
        assertEquals(listOf(false, true), page.releases)
    }

    @Test
    fun aDragThatScrollsTextStaysWithTheText() {
        lateinit var scroll: ScrollState
        setPreview {
            scroll = rememberScrollState()
            Spacer(Modifier.fillMaxWidth().verticalScroll(scroll).height(3_000.dp))
        }

        drag(y = -200f)
        val scrolled = scroll.value
        assertTrue(scrolled > 0)
        // It reaches the top on the way and goes on; the page must not follow.
        drag(y = scrolled + 150f)
        assertEquals(0, scroll.value)
        assertFalse(page.releases.contains(true))

        drag(y = 400f)
        assertEquals(true, page.releases.last())
    }

    @Test
    fun aPageThatNeedsTheDragKeepsIt() {
        var locked by mutableStateOf(true)
        setPreview { PreviewPullLock(locked) }

        drag(y = 400f)
        assertTrue(page.fractions.isEmpty())

        compose.runOnIdle { locked = false }
        drag(y = 400f)
        assertEquals(listOf(true), page.releases)
    }

    @Test
    fun aSidewaysDragBelongsToThePager() {
        val pager = PagerState { 3 }
        setPreview {
            HorizontalPager(pager, Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) }
        }

        drag(x = -300f, y = 60f)
        assertTrue(page.fractions.isEmpty())
        assertEquals(1, pager.currentPage)
    }

    @Test
    fun pullingAPreviewInItsOwnWindowClosesIt() {
        var dismissed = 0
        compose.setContent {
            MaterialTheme { OkouPreviewWindowPage(onDismissed = { dismissed++ }) { Preview {} } }
        }

        drag(y = 100f)
        assertEquals(0, dismissed)
        drag(y = 500f)
        assertEquals(1, dismissed)
    }
}
