package ai.okou.android.chat

import ai.okou.android.ContentComposeFixture
import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.displayedBounds
import ai.okou.android.setOkouContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationReplyActionsLayoutTest : ContentComposeFixture() {
    private val reply = testReply("Ready.", runId = "run")
    private val actions =
        ResolvedTurnActions(
            copyReply = listOf(reply),
            shareReplyId = reply.id,
            forkMessage = reply,
            usageRunId = reply.runId,
        )

    private fun settled(credits: Long) =
        RunUsageResult(1, SettledRunUsage(CanonicalInteger1, credits, "settled", emptyList()))

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h780dp-420dpi")
    fun usageKeepsOtherActionsInPlaceAtLargeFontScale() {
        val result = mutableStateOf<RunUsageResult?>(null)
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, fontScale = 2f),
            ) {
                OkouTheme { ConversationReplyActions(actions.withUsage(result.value)) }
            }
        }
        fun bounds() =
            listOf(
                    tag("conversation_reply_actions"),
                    desc("Copy reply"),
                    desc("Share reply"),
                    desc("More reply actions"),
                )
                .map { it.displayedBounds() }

        val pending = bounds()
        compose.runOnIdle { result.value = RunUsageResult(0, null) }
        desc("Credit usage").assertDoesNotExist()
        assertEquals(pending, bounds())

        compose.runOnIdle { result.value = settled(148) }
        desc("Credit usage").assertIsDisplayed()
        assertEquals(pending, bounds())
    }

    @Test
    fun wrappedReplyMenuStaysAtTheTrailingEdgeInRtl() {
        val loaded = actions.withUsage(settled(14))
        compose.setOkouContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                Box(Modifier.width(144.dp)) { ConversationReplyActions(loaded) }
            }
        }
        val row = tag("conversation_reply_actions").displayedBounds()
        val credits = desc("Credit usage").displayedBounds()
        val more = desc("More reply actions")
        val menu = more.displayedBounds()
        assertTrue(menu.top >= credits.bottom)
        assertEquals(row.left.value, menu.left.value, 1f)
        more.performClick()
        text("Fork from here").assertIsDisplayed()
    }
}
