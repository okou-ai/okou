package ai.okou.android.chat

import ai.okou.android.CoreUiActivityFixture
import ai.okou.android.setOkouContent
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowTrace

@Config(sdk = [35])
class ChatScrollTraceTest : CoreUiActivityFixture() {
    @Test
    fun captureCanStartOnAnOpenTranscriptAndShowsMotionAfterRelease() {
        val state = showTranscript(profileable = true)
        ShadowTrace.setEnabled(false)
        try {
            fling()
            assertTrue(samples().isEmpty())
        } finally {
            ShadowTrace.setEnabled(true)
        }

        fling()
        val events = samples()
        val release = events.indexOfFirst { it.name == "okou:transcript:velocityY" && it.value > 0 }
        assertTrue("Expected a downward fling", release > 0)
        assertTrue(events.take(release).any { it.name == "okou:transcript:inputY" && it.value > 0 })
        val after = events.drop(release)
        assertTrue(after.any { it.name == "okou:transcript:sideEffectY" && it.value > 0 })
        val indices = after.filter { it.name == "okou:transcript:index" }
        assertTrue(indices.last().value > indices.first().value)
        assertEquals(state.firstVisibleItemIndex.toLong(), indices.last().value)
        assertEquals(
            state.firstVisibleItemScrollOffset.toLong(),
            after.last { it.name == "okou:transcript:offset" }.value,
        )
    }

    @Test
    fun ordinaryBuildScrollsWithoutPublishingCounters() {
        val state = showTranscript(profileable = false)
        fling()
        assertTrue(state.firstVisibleItemIndex > 0)
        assertTrue(samples().isEmpty())
    }

    private fun showTranscript(profileable: Boolean): LazyListState {
        val info =
            object : ApplicationInfo(compose.activity.applicationInfo) {
                override fun isProfileableByShell() = profileable
            }
        val context =
            object : ContextWrapper(compose.activity) {
                override fun getApplicationInfo(): ApplicationInfo = info
            }
        val state = LazyListState()
        compose.setOkouContent {
            CompositionLocalProvider(LocalContext provides context) {
                LazyColumn(
                    Modifier.size(240.dp)
                        .testTag("transcript")
                        .traceChatScroll(state, ChatScrollSurface.Transcript),
                    state = state,
                    reverseLayout = true,
                ) {
                    items(100) { Spacer(Modifier.height(48.dp)) }
                }
            }
        }
        return state
    }

    private fun fling() {
        compose.onNodeWithTag("transcript").performTouchInput { swipeDown(durationMillis = 150) }
        compose.waitForIdle()
    }

    private fun samples() = ShadowTrace.getCounters().filter { it.name.startsWith("okou:") }
}
