package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.assertColorClose
import ai.okou.android.bounds
import ai.okou.android.containsColor
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.resolvePalette
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h1600dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationReplyAlignmentTest : ActivityComposeFixture() {
    @Test
    fun assistantReplyAlignsCardsAndTablesSymmetricallyWhileProseAndTailKeepSixDpInset() {
        val pageWidth = 360.dp
        val threadId = "11111111-1111-4111-8111-111111111111"
        val artifactName = "ab12cd34ef.pdf"
        val actionUrl = "https://app.okou.ai/browsers/$threadId"
        val markdown =
            """
            Lead prose paragraph

            | Col One | Col Two | Col Three |
            | --- | --- | --- |
            | First table cell text goes here | Second table cell text goes here | Third table cell text goes here |

            ```kotlin
            val aligned = true
            ```

            Before card /artifacts/$artifactName After card

            $actionUrl
            """
                .trimIndent()
        val entry = ConversationMessage(testReply(markdown, id = "reply-1"))
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val links = ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {})
        val code =
            ConversationCodeActions(open = null, returning = null, restored = {}, feedback = {})
        val artifacts = ChatArtifactActions(open = { _, _ -> }, restoreKey = null, restored = {})

        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                OkouTheme {
                    Box(
                        Modifier.width(pageWidth)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = ConversationPageInset),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            ConversationMessageRow(
                                entry = entry,
                                artifactActions = artifacts,
                                links = links,
                                code = code,
                                actionContext = ConversationActionContext(threadId),
                                onQuoteSelection = { true },
                            )
                            ConversationReplyActions(
                                actions = ResolvedTurnActions(copyReply = entry.results),
                            )
                            ConversationCompletionRow(
                                completedAtMillis = 1_796_144_100_000L,
                                phraseSeed = 0,
                            )
                            ConversationActivity("Working…")
                        }
                    }
                }
            }
        }

        for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction.value = layoutDirection }
            compose.waitForIdle()
            val avatar = tag("conversation_reply_avatar").assertIsDisplayed().bounds()
            val table = tag("conversation_table").assertIsDisplayed().bounds()
            val codeCard = tag("conversation_code_card").assertIsDisplayed().bounds()
            val artifactCard =
                node(hasText(artifactName) and hasClickAction()).assertIsDisplayed().bounds()
            val actionCard = tag("browser-session-card").assertIsDisplayed().bounds()
            val leadProse = text("Lead prose paragraph").assertIsDisplayed().bounds()
            val beforeCard = partialText("Before card").assertIsDisplayed().bounds()
            val afterCard = partialText("After card").assertIsDisplayed().bounds()
            val replyActions = tag("conversation_reply_actions").assertIsDisplayed().bounds()
            val finishMark = tag("conversation_finish_mark").assertIsDisplayed().bounds()
            val activityLabel = text("Working…").assertIsDisplayed().bounds()

            for (surface in listOf(table, codeCard, artifactCard, actionCard)) {
                assertApproxDp(ConversationPageInset, surface.left)
                assertApproxDp(pageWidth - ConversationPageInset, surface.right)
            }
            if (layoutDirection == LayoutDirection.Ltr) {
                assertApproxDp(ConversationPageInset, avatar.left)
                val proseStart = avatar.left + ReplyBodyInset
                assertApproxDp(proseStart, leadProse.left)
                assertApproxDp(proseStart, beforeCard.left)
                assertApproxDp(proseStart, afterCard.left)
                assertApproxDp(proseStart, replyActions.left)
                assertApproxDp(proseStart, finishMark.left)
                assertApproxDp(proseStart + OkouIconSize.inline + 8.dp, activityLabel.left)
            } else {
                assertApproxDp(pageWidth - ConversationPageInset, avatar.right)
                val proseStart = avatar.right - ReplyBodyInset
                assertApproxDp(proseStart, leadProse.right)
                assertApproxDp(proseStart, beforeCard.right)
                assertApproxDp(proseStart, afterCard.right)
                assertApproxDp(proseStart, replyActions.right)
                assertApproxDp(proseStart, finishMark.right)
                assertApproxDp(proseStart - OkouIconSize.inline - 8.dp, activityLabel.right)
            }
        }
    }

    @Test
    fun workflowRecapAndRemainingReplyArtifactsAlignSymmetricallyToPageInset() {
        val pageWidth = 360.dp
        val recapTitle = "Daily Digest"
        val recapMessage =
            HistoryMessage(
                id = "recap-1",
                runId = "run-1",
                role = HistoryRole.Assistant,
                blocks =
                    listOf(
                        HistoryBlock(
                            kind = HistoryBlockKind.WorkflowRecap,
                            text = "",
                            workflowRecap =
                                HistoryWorkflowRecap(
                                    workflowId = "wf-1",
                                    title = recapTitle,
                                    subtitle = "digest.md",
                                    icon = null,
                                    steps = listOf(HistoryWorkflowRecap.Step("Collect updates")),
                                    outputs = emptyList(),
                                ),
                        ),
                    ),
            )
        val earlierWork =
            listOf(
                testReply("Saved /artifacts/ab12cd34ef.pdf", id = "work-1"),
                testReply("Saved /artifacts/cd34ef56ab.pdf", id = "work-2"),
            )
        val replyWithRemaining =
            ConversationMessage(
                results = listOf(testReply("Final answer text", id = "final-1")),
                work = earlierWork,
                summary = ReplySummary(ReplyPhase.Completed, 0L, 60_000L),
            )
        val links = ConversationLinkActions(open = { _, _ -> }, restoreKey = null, restored = {})
        val artifacts = ChatArtifactActions(open = { _, _ -> }, restoreKey = null, restored = {})
        val direction = mutableStateOf(LayoutDirection.Ltr)

        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                OkouTheme {
                    Box(
                        Modifier.width(pageWidth)
                            .verticalScroll(rememberScrollState())
                            .padding(horizontal = ConversationPageInset),
                    ) {
                        Column(Modifier.fillMaxWidth()) {
                            ConversationMessageRow(
                                entry = ConversationMessage(recapMessage),
                                links = links,
                            )
                            ConversationMessageRow(
                                entry = replyWithRemaining,
                                artifactActions = artifacts,
                                links = links,
                            )
                        }
                    }
                }
            }
        }

        for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle { direction.value = layoutDirection }
            compose.waitForIdle()
            val recapCard =
                node(hasText(recapTitle) and hasClickAction()).assertIsDisplayed().bounds()
            val remainingRail = tag("remaining-artifacts-rail").assertIsDisplayed().bounds()
            val finalProse = text("Final answer text").assertIsDisplayed().bounds()

            assertApproxDp(ConversationPageInset, recapCard.left)
            assertApproxDp(pageWidth - ConversationPageInset, recapCard.right)
            assertApproxDp(ConversationPageInset, remainingRail.left)
            assertApproxDp(pageWidth - ConversationPageInset, remainingRail.right)
            if (layoutDirection == LayoutDirection.Ltr) {
                assertApproxDp(ConversationPageInset + ReplyBodyInset, finalProse.left)
            } else {
                assertApproxDp(pageWidth - ConversationPageInset - ReplyBodyInset, finalProse.right)
            }
        }
    }

    @Test
    fun fallbackTextKeepsSixDpInsetWhileEarlierCompactUserAndShareRowsKeepZeroExtraInset() {
        val pageWidth = 360.dp
        val fallbackReply =
            ConversationMessage(
                HistoryMessage(
                    id = "fallback-1",
                    runId = "run-1",
                    role = HistoryRole.Assistant,
                    blocks =
                        listOf(
                            HistoryBlock(HistoryBlockKind.Error, "Fallback error copy"),
                            HistoryBlock(HistoryBlockKind.Unsupported, ""),
                        ),
                ),
            )
        val replyWithEarlier =
            ConversationMessage(
                results = listOf(testReply("Latest reply text", id = "latest-1")),
                work = listOf(testReply("Earlier step text", id = "earlier-1")),
                summary = ReplySummary(ReplyPhase.Completed, 0L, 30_000L),
            )
        val systemMessage =
            ConversationMessage(
                HistoryMessage(
                    id = "system-1",
                    runId = null,
                    role = HistoryRole.System,
                    blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "System notice text")),
                ),
            )
        val userMessage =
            ConversationMessage(
                HistoryMessage(
                    id = "user-1",
                    runId = null,
                    role = HistoryRole.User,
                    blocks = listOf(HistoryBlock(HistoryBlockKind.Text, "User prompt text")),
                ),
            )
        val shareMessage = testReply("Shared prose text", id = "share-1")

        compose.setContent {
            OkouTheme {
                Box(
                    Modifier.width(pageWidth)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = ConversationPageInset),
                ) {
                    Column(Modifier.fillMaxWidth()) {
                        ConversationMessageRow(fallbackReply)
                        ConversationMessageRow(replyWithEarlier)
                        ConversationMessageRow(systemMessage)
                        ConversationMessageRow(userMessage)
                        ConversationShareMessage(shareMessage)
                    }
                }
            }
        }

        tag("conversation_reply_summary").assertIsDisplayed().performClick()
        compose.waitForIdle()

        val fallbackError = text("Fallback error copy").assertIsDisplayed().bounds()
        val unsupportedLabel = compose.activity.getString(R.string.history_unsupported)
        val unsupported = text(unsupportedLabel).assertIsDisplayed().bounds()
        val earlierProse = text("Earlier step text").assertIsDisplayed().bounds()
        val systemProse = text("System notice text").assertIsDisplayed().bounds()
        val userBubble = tag("message_body_user-1").assertIsDisplayed().bounds()
        val shareProse = text("Shared prose text").assertIsDisplayed().bounds()

        assertApproxDp(ConversationPageInset + ReplyBodyInset, fallbackError.left)
        assertApproxDp(ConversationPageInset + ReplyBodyInset, unsupported.left)
        assertApproxDp(
            ConversationPageInset + ReplyAvatarSize + ReplyBodyInset,
            earlierProse.left,
        )
        assertApproxDp(ConversationPageInset, systemProse.left)
        assertApproxDp(pageWidth - ConversationPageInset, userBubble.right)
        assertApproxDp(ConversationPageInset, shareProse.left)
    }

    @Test
    fun findHighlightBoundsMatchProseEdgeAndFramedCardEdgeAcrossLtrAndRtl() {
        val pageWidth = 360.dp
        val message =
            testReply(
                """
                Highlighted prose block

                ```kotlin
                val card = 1
                ```
                """
                    .trimIndent(),
                id = "find-reply",
            )
        val targetPath = mutableStateOf<String?>("0")
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val code =
            ConversationCodeActions(open = null, returning = null, restored = {}, feedback = {})

        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                OkouTheme {
                    Box(
                        Modifier.width(pageWidth).padding(horizontal = ConversationPageInset),
                    ) {
                        ConversationMessageRow(
                            entry = ConversationMessage(message),
                            findHighlight =
                                ConversationFindHighlight(
                                    target =
                                        ConversationFindTarget(
                                            id = message.id,
                                            markdownBlockPath = targetPath.value,
                                            initiallyPositioned = true,
                                            initiallyHighlighted = true,
                                        ),
                                    reveal = null,
                                ),
                            code = code,
                        )
                    }
                }
            }
        }

        for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                direction.value = layoutDirection
                targetPath.value = "0"
            }
            compose.waitForIdle()
            val proseHit = tag("conversation_find_hit").assertIsDisplayed().bounds()
            if (layoutDirection == LayoutDirection.Ltr) {
                assertApproxDp(ConversationPageInset + ReplyBodyInset, proseHit.left)
            } else {
                assertApproxDp(pageWidth - ConversationPageInset - ReplyBodyInset, proseHit.right)
            }

            compose.runOnIdle { targetPath.value = "1" }
            compose.waitForIdle()
            val codeHit = tag("conversation_find_hit").assertIsDisplayed().bounds()
            assertApproxDp(ConversationPageInset, codeHit.left)
            assertApproxDp(pageWidth - ConversationPageInset, codeHit.right)
        }
    }

    @Test
    fun wholeMessageFindHighlightInsetsPureProseOnlyAcrossLtrAndRtl() {
        val pageWidth = 360.dp
        val pureProse = testReply("Highlighted reply copy\nSecond prose line", id = "whole-prose")
        val mixedReply =
            testReply(
                """
                Highlighted mixed copy

                ```kotlin
                val card = 1
                ```
                """
                    .trimIndent(),
                id = "whole-mixed",
            )
        val activeMessage = mutableStateOf(pureProse)
        val direction = mutableStateOf(LayoutDirection.Ltr)
        val code =
            ConversationCodeActions(open = null, returning = null, restored = {}, feedback = {})
        lateinit var density: Density

        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides direction.value) {
                OkouTheme(dark = false) {
                    density = LocalDensity.current
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Box(
                            Modifier.width(pageWidth).padding(horizontal = ConversationPageInset),
                        ) {
                            val current = activeMessage.value
                            ConversationMessageRow(
                                entry = ConversationMessage(current),
                                findHighlight =
                                    ConversationFindHighlight(
                                        target =
                                            ConversationFindTarget(
                                                id = current.id,
                                                markdownBlockPath = null,
                                                initiallyPositioned = true,
                                                initiallyHighlighted = true,
                                            ),
                                        reveal = null,
                                    ),
                                code = code,
                            )
                        }
                    }
                }
            }
        }

        compose.waitForIdle()
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val insetProbePx = with(density) { 1.dp.roundToPx() }
        val midLineY = with(density) { 12.dp.roundToPx() }

        for (layoutDirection in listOf(LayoutDirection.Ltr, LayoutDirection.Rtl)) {
            compose.runOnIdle {
                direction.value = layoutDirection
                activeMessage.value = pureProse
            }
            compose.waitForIdle()
            val prosePixels = tag("conversation_find_hit").captureToImage().toPixelMap()
            val proseEdgeX =
                if (layoutDirection == LayoutDirection.Ltr) insetProbePx
                else prosePixels.width - 1 - insetProbePx
            assertColorClose(prosePixels[proseEdgeX, midLineY], colors.surface)
            assertTrue(prosePixels.containsColor(colors.secondaryContainer))

            compose.runOnIdle { activeMessage.value = mixedReply }
            compose.waitForIdle()
            val mixedPixels = tag("conversation_find_hit").captureToImage().toPixelMap()
            val mixedEdgeX =
                if (layoutDirection == LayoutDirection.Ltr) insetProbePx
                else mixedPixels.width - 1 - insetProbePx
            assertColorClose(mixedPixels[mixedEdgeX, midLineY], colors.secondaryContainer)
        }
    }

    private fun assertApproxDp(expected: Dp, actual: Dp, tolerance: Float = 1f) =
        assertEquals(expected.value, actual.value, tolerance)
}
