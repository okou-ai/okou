package ai.okou.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w412dp-h780dp",
    application = ChatListApplication::class,
)
internal class ConversationUsageRootTest : ArtifactCatalogRootTestFixture() {
    @Test
    fun aColdUsageReadReservesItsSlotAndUsesTheSettledBreakdown() {
        val usage = ConversationUsageApiFixture(app.fixture)
        val release = CountDownLatch(1)
        usage.beforeUsage = { check(release.await(15, TimeUnit.SECONDS)) }
        val actions = compose.onNodeWithTag("conversation_reply_actions")
        val initialBounds =
            try {
                app.responseGate.countDown()
                awaitText("Personal chat")
                compose.onNodeWithText("Personal chat").performClick()
                awaitText(USAGE_REPLY)
                waitUntilMainIdle(8_000) { usage.reads.isNotEmpty() }
                compose.waitUntilExactlyOneExists(hasTestTag("conversation_usage_loading"), 8_000)
                actions.getUnclippedBoundsInRoot()
            } finally {
                release.countDown()
            }

        awaitText("148")
        assertEquals(initialBounds, actions.getUnclippedBoundsInRoot())
        assertEquals(listOf(HISTORY_RUN), usage.reads.single().runIds)
        compose.onNodeWithContentDescription("Credit usage").performClick()
        awaitText("Total credits")
        compose.onNodeWithText("Recorded model name").assertIsDisplayed()
        compose.onNodeWithText("Data Search").assertIsDisplayed()
        compose.onNodeWithText("Nano Banana 2 Lite").assertIsDisplayed()
    }
}
