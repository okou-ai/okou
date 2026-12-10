package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SettledRunUsage
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w412dp-h780dp", application = TestOkouApplication::class)
class ConversationRunDebugActionTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun runDebugUrlBuildsProductionRunsPathAndEncodesPathSegment() {
        val runId = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        assertEquals(
            "https://debug.okou.ai/runs/$runId",
            runDebugUrl(runId).toString(),
        )
        val encoded = runDebugUrl("run/1?env=dev#frag")
        assertEquals(
            "https://debug.okou.ai/runs/run%2F1%3Fenv=dev%23frag",
            encoded.toString(),
        )
        assertEquals(listOf("runs", "run/1?env=dev#frag"), encoded.pathSegments)
        assertNull(encoded.query)
        assertNull(encoded.fragment)
    }

    @Test
    fun hasVisibleReplyActionsIncludesDebugRunIdWhenNoOtherActionExists() {
        assertFalse(
            hasVisibleReplyActions(
                reply = null,
                canShare = false,
                usageRunId = null,
                usageResult = null,
                debugRunId = null,
            ),
        )
        assertFalse(
            hasVisibleReplyActions(
                reply = null,
                canShare = false,
                usageRunId = null,
                usageResult = null,
                debugRunId = "   ",
            ),
        )
        assertTrue(
            hasVisibleReplyActions(
                reply = null,
                canShare = false,
                usageRunId = null,
                usageResult = null,
                debugRunId = SAMPLE_RUN_ID,
            ),
        )
    }

    @Test
    fun blankDebugRunIdHidesRunLogsActionInCompose() {
        compose.setContent {
            OkouTheme {
                ConversationReplyActions(
                    reply = null,
                    artifacts = null,
                    onCopyFeedback = {},
                    onShare = null,
                    shareOpened = false,
                    usageRunId = null,
                    usageResult = null,
                    onUsage = {},
                    usageOpened = false,
                    debugRunId = "  ",
                )
            }
        }

        compose.onNodeWithTag("conversation_reply_actions").assertDoesNotExist()
        compose.onNodeWithContentDescription("View run logs").assertDoesNotExist()
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun debugActionAppearsLeftmostBeforeCopyShareAndUsageWithCompactPitch() {
        val reply = sampleReply()
        val usage = sampleUsageResult()
        compose.setContent {
            OkouTheme {
                Column(Modifier.padding(horizontal = 24.dp)) {
                    ConversationMessageRow(ConversationMessage(reply))
                    ConversationReplyActions(
                        reply = reply,
                        artifacts = null,
                        onCopyFeedback = {},
                        onShare = { true },
                        shareOpened = false,
                        usageRunId = SAMPLE_RUN_ID,
                        usageResult = usage,
                        onUsage = {},
                        usageOpened = false,
                        debugRunId = SAMPLE_RUN_ID,
                    )
                }
            }
        }

        val replyBounds = compose.onNodeWithText(SAMPLE_TEXT).getUnclippedBoundsInRoot()
        val actionsBounds =
            compose.onNodeWithTag("conversation_reply_actions").getUnclippedBoundsInRoot()
        val debugButton =
            compose.onNode(hasContentDescription("View run logs") and hasClickAction())
        val debugGlyph =
            compose.onNode(
                hasContentDescription("View run logs") and !hasClickAction(),
                useUnmergedTree = true,
            )
        val copyButton = compose.onNode(hasContentDescription("Copy reply") and hasClickAction())
        val shareButton = compose.onNode(hasContentDescription("Share reply") and hasClickAction())
        val usageButton = compose.onNodeWithContentDescription("Credit usage")

        debugButton.assertTouchWidthIsEqualTo(48.dp).assertTouchHeightIsEqualTo(48.dp)
        val debugBounds = debugButton.getUnclippedBoundsInRoot()
        val debugGlyphBounds = debugGlyph.getUnclippedBoundsInRoot()
        val copyBounds = copyButton.getUnclippedBoundsInRoot()
        val shareBounds = shareButton.getUnclippedBoundsInRoot()
        val usageBounds = usageButton.getUnclippedBoundsInRoot()

        assertEquals(32.dp, debugBounds.right - debugBounds.left)
        assertEquals(32.dp, debugBounds.bottom - debugBounds.top)
        assertEquals(20.dp, debugGlyphBounds.right - debugGlyphBounds.left)
        assertEquals(20.dp, debugGlyphBounds.bottom - debugGlyphBounds.top)
        assertEquals(replyBounds.left.value, debugGlyphBounds.left.value, 1f)
        assertEquals(32f, (copyBounds.left - debugBounds.left).value, 1f)
        assertEquals(32f, (shareBounds.left - copyBounds.left).value, 1f)
        assertEquals(0f, (usageBounds.left - shareBounds.right).value, 1f)
        assertEquals(32.dp, actionsBounds.bottom - actionsBounds.top)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun debugActionAlignsFlushWithStartEdgeInRtl() {
        val reply = sampleReply()
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                OkouTheme {
                    Column(Modifier.padding(horizontal = 24.dp)) {
                        ConversationMessageRow(ConversationMessage(reply))
                        ConversationReplyActions(
                            reply = reply,
                            artifacts = null,
                            onCopyFeedback = {},
                            onShare = { true },
                            shareOpened = false,
                            usageRunId = null,
                            usageResult = null,
                            onUsage = {},
                            usageOpened = false,
                            debugRunId = SAMPLE_RUN_ID,
                        )
                    }
                }
            }
        }

        val replyBounds = compose.onNodeWithText(SAMPLE_TEXT).getUnclippedBoundsInRoot()
        val debugButton =
            compose
                .onNode(hasContentDescription("View run logs") and hasClickAction())
                .getUnclippedBoundsInRoot()
        val debugGlyph =
            compose
                .onNode(
                    hasContentDescription("View run logs") and !hasClickAction(),
                    useUnmergedTree = true,
                )
                .getUnclippedBoundsInRoot()
        val copyButton =
            compose
                .onNode(hasContentDescription("Copy reply") and hasClickAction())
                .getUnclippedBoundsInRoot()

        assertEquals(replyBounds.right.value, debugGlyph.right.value, 1f)
        assertEquals(32f, (debugButton.right - copyButton.right).value, 1f)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun debugActionWrapsCleanlyAt320dpAnd200PercentFontScale() {
        val reply = sampleReply()
        val usage = sampleUsageResult(totalCredits = 123_456L)
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                OkouTheme {
                    Column(Modifier.width(320.dp).padding(horizontal = 24.dp)) {
                        ConversationMessageRow(ConversationMessage(reply))
                        ConversationReplyActions(
                            reply = reply,
                            artifacts = null,
                            onCopyFeedback = {},
                            onShare = { true },
                            shareOpened = false,
                            usageRunId = SAMPLE_RUN_ID,
                            usageResult = usage,
                            onUsage = {},
                            usageOpened = false,
                            debugRunId = SAMPLE_RUN_ID,
                        )
                    }
                }
            }
        }

        val controls =
            listOf(
                compose
                    .onNode(hasContentDescription("View run logs") and hasClickAction())
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot(),
                compose
                    .onNode(hasContentDescription("Copy reply") and hasClickAction())
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot(),
                compose
                    .onNode(hasContentDescription("Share reply") and hasClickAction())
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot(),
                compose
                    .onNodeWithContentDescription("Credit usage")
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot(),
            )
        for (bounds in controls) {
            assertTrue("Control clipped at left edge: $bounds", bounds.left >= 0.dp)
            assertTrue("Control clipped past 320dp width: $bounds", bounds.right <= 320.dp)
        }
        for (i in controls.indices) {
            for (j in i + 1 until controls.size) {
                val a = controls[i]
                val b = controls[j]
                val overlaps =
                    a.left < b.right && b.left < a.right && a.top < b.bottom && b.top < a.bottom
                assertFalse("Controls $i and $j overlapped: $a vs $b", overlaps)
            }
        }
    }

    @Test
    fun tappingDebugActionOpensCustomTabsAndReportsBrowserUnavailableOnFailure() {
        val opened = mutableListOf<Intent>()
        var failure: RuntimeException? = null
        var unavailableCount = 0
        compose.setContent {
            val context = LocalContext.current
            val launcher =
                remember(context) {
                    object : ContextWrapper(context) {
                        override fun startActivity(intent: Intent, options: Bundle?) {
                            failure?.let { throw it }
                            opened += intent
                        }
                    }
                }
            CompositionLocalProvider(
                LocalContext provides launcher,
                LocalConversationBrowserUnavailable provides { unavailableCount += 1 },
            ) {
                OkouTheme {
                    ConversationReplyActions(
                        reply = null,
                        artifacts = null,
                        onCopyFeedback = {},
                        onShare = null,
                        shareOpened = false,
                        usageRunId = null,
                        usageResult = null,
                        onUsage = {},
                        usageOpened = false,
                        debugRunId = SAMPLE_RUN_ID,
                    )
                }
            }
        }

        val button = compose.onNode(hasContentDescription("View run logs") and hasClickAction())
        button.assertIsDisplayed().performClick()
        val intent = opened.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://debug.okou.ai/runs/$SAMPLE_RUN_ID", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
        assertEquals(0, unavailableCount)

        compose.runOnIdle { failure = ActivityNotFoundException("No browser") }
        button.performClick()
        assertEquals(1, unavailableCount)
    }

    private fun sampleReply() =
        HistoryMessage(
            id = "reply-1",
            runId = SAMPLE_RUN_ID,
            role = HistoryRole.Assistant,
            blocks = listOf(HistoryBlock(HistoryBlockKind.Text, SAMPLE_TEXT)),
        )

    private fun sampleUsageResult(totalCredits: Long = 148L) =
        RunUsageResult(
            revision = 0L,
            usage =
                SettledRunUsage(
                    version = CanonicalInteger1,
                    totalCredits = totalCredits,
                    settledAt = "2026-12-10T00:00:00.000Z",
                    breakdown = emptyList(),
                ),
        )

    private companion object {
        const val SAMPLE_RUN_ID = "4c4f797d-fe54-46b2-bf18-3e997647f7d0"
        const val SAMPLE_TEXT = "The release checklist is ready."
    }
}
