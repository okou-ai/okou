package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.containsColor
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.OkouLineHeightRatio
import ai.okou.android.historyEventWire
import ai.okou.android.node
import ai.okou.android.resolvePalette
import ai.okou.android.runWithCleanups
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.showFeedbackFailure
import ai.okou.android.tag
import ai.okou.android.testInputModeManager
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitIdle
import android.content.Intent
import android.content.res.Configuration
import android.os.LocaleList
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.nio.file.Files
import java.time.Instant
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationTurnFeedbackTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()

    private fun withRecoveryHarness(
        prefix: String,
        selectedModel: String = "gpt-recovery",
        beforeCleanup: () -> Unit = {},
        setup: (RecoveryApiFixture) -> Unit,
        body: (RecoveryUiHarness) -> Unit,
    ) =
        compose.withRecoveryUiHarness(
            prefix = prefix,
            selectedModel = selectedModel,
            beforeCleanup = beforeCleanup,
            setup = setup,
            block = body,
        )

    private fun setThemedContent(content: @Composable () -> Unit) {
        compose.setContent { OkouTheme { content() } }
    }

    @Composable
    private fun ScaledTheme(fontScale: Float, content: @Composable () -> Unit) {
        val density = Density(LocalDensity.current.density, fontScale)
        CompositionLocalProvider(LocalDensity provides density) { OkouTheme { content() } }
    }

    @Composable
    private fun MessageRows(messages: List<HistoryMessage>) {
        Column {
            for (entry in conversationTurns(messages, emptySet()).messages) {
                key(entry.key) { ConversationMessageRow(entry) }
            }
        }
    }

    private fun outputErrorWire(
        id: String,
        seq: Long,
        error: String,
        run: String? = null,
    ) =
        if (run == null) {
            historyEventWire(id, seq, type = "output.error", payload = """{"error":"$error"}""")
        } else {
            historyEventWire(
                id,
                seq,
                type = "output.error",
                payload = """{"error":"$error"}""",
                run = run,
            )
        }

    private fun assertTextsAbsent(vararg labels: String) {
        for (label in labels) text(label).assertDoesNotExist()
    }

    private fun assertScrolledTextDisplayed(label: String) =
        text(label).performScrollTo().assertIsDisplayed()

    private fun assertUsesOnlyOnSurfaceVariant(
        node: SemanticsNodeInteraction,
        dark: Boolean,
        label: String,
    ) {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = dark)
        val pixels = node.captureToImage().toPixelMap()
        assertTrue(
            "dark=$dark $label uses OnSurfaceVariant",
            pixels.containsColor(colors.onSurfaceVariant, tolerance = 0f),
        )
        assertFalse(
            "dark=$dark $label does not use full OnSurface",
            pixels.containsColor(colors.onSurface, tolerance = 0f),
        )
    }

    private fun RecoveryUiHarness.awaitReady(
        description: String,
        failureId: String,
        requireComposerLoaded: Boolean = false,
    ) {
        waitIdle(description) {
            recovery.uiState.value.phase == ChatReadPhase.Ready &&
                recovery.uiState.value.data?.selection?.failureId == failureId &&
                (!requireComposerLoaded ||
                    composer.uiState.value.persistence != ComposerPersistence.Loading)
        }
    }

    @Composable
    private fun RecoveryTranscript(
        harness: RecoveryUiHarness,
        onOpenModelAccounts: (Boolean) -> Unit = {},
    ) {
        val historyState = harness.history.uiState.collectAsStateWithLifecycle().value
        val turns =
            historyState.transcript
                ?.let { conversationTurns(it.messages, emptySet()).messages }
                .orEmpty()
        Column(Modifier.verticalScroll(rememberScrollState())) {
            for (entry in turns) {
                key(entry.key) {
                    ConversationMessageRow(entry) { failure ->
                        AssistantRecoveryPanel(
                            harness.recovery,
                            harness.composer,
                            harness.target,
                            failure = failure,
                            onOpenModelAccounts = onOpenModelAccounts,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun historicalFailureShowsReasonAndGuidanceWithoutRecoveryNetworkReads() {
        fun history(wire: String): HistoryMessage {
            val row = HistoryEvent.decode(wire)
            return projectHistory(
                    HistoryCheckpoint(CHAT_PERSONAL, listOf(row), HistoryCursor(row.id, row.seqId)),
                )
                .messages
                .single()
        }
        fun failure(reason: String) = history(RecoveryApiFixture.failure(reason))
        val legacy = history(outputErrorWire("legacy", 1, "Legacy error"))
        val displayed = mutableStateOf(listOf(legacy))
        fun show(vararg messages: HistoryMessage) {
            compose.runOnIdle { displayed.value = messages.toList() }
        }
        fun assertFailureCopy(reason: String, vararg expected: String) {
            show(failure(reason))
            for (label in expected) text(label).assertExists()
        }
        setThemedContent { MessageRows(displayed.value) }
        val header = tag("conversation_reply_header")
        val avatar = tag("conversation_reply_avatar")
        val card = tag("conversation_failure_card")
        val summary = tag("conversation_reply_summary")
        val legacyTop = card.getUnclippedBoundsInRoot().top
        text("Legacy error").assertExists()
        summary.assertDoesNotExist()

        show(legacy, failure("provider_request_timeout"))
        text("Legacy error").assertDoesNotExist()
        assertEquals(legacyTop, card.getUnclippedBoundsInRoot().top)
        val headerBounds = header.getUnclippedBoundsInRoot()
        val avatarBounds = avatar.getUnclippedBoundsInRoot()
        assertEquals(48.dp, headerBounds.bottom - headerBounds.top)
        assertEquals(32.dp, avatarBounds.right - avatarBounds.left)
        assertEquals(8.dp, card.getUnclippedBoundsInRoot().top - headerBounds.bottom)
        text("The model response timed out").assertExists()
        text("Try again in a moment, or choose another model to keep working.").assertExists()

        assertFailureCopy(
            "future_reason",
            "This run couldn’t finish",
            "Send “continue” here to ask Okou to pick up where it left off.",
        )
        assertFailureCopy(
            "provider_image_too_large",
            "Image is too large",
            "Remove the image or replace it with a smaller one.",
        )
        assertFailureCopy(
            "guest_memory_oom_killed",
            "This run ran out of memory",
            "The content generated so far is still available.",
        )
        assertFailureCopy("safety_policy_refusal", "Revise your request before sending it again.")

        val legacySafety =
            history(
                historyEventWire(
                    "legacy-safety",
                    1,
                    type = "output.error",
                    payload =
                        """{"content":"Legacy diagnostic","error":"Bad request: {\"error\":{\"code\":\"content_policy_violation\"}}"}""",
                ),
            )
        show(legacySafety)
        text("Revise your request before sending it again.").assertExists()
        assertTextsAbsent("Legacy diagnostic", "Continue")
        text("Bad request", substring = true).assertDoesNotExist()

        assertFailureCopy("firewall_auth_failed", "This run couldn’t finish")

        show(history(historyEventWire(type = "run.cancelled", payload = "null")))
        header.assertExists()
        text("Stopped").assertExists()
        card.assertDoesNotExist()
        summary.assertDoesNotExist()
        val stopped = tag("conversation_stopped").getUnclippedBoundsInRoot()
        assertEquals(8.dp, stopped.top - header.getUnclippedBoundsInRoot().bottom)
        assertEquals(24.dp, stopped.bottom - stopped.top)
    }

    @Test
    fun terminalExpressionsAreTheSameWithOrWithoutAReplyBody() {
        val reply =
            HistoryMessage(
                "reply",
                "run",
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "The reply so far")),
            )
        val completed =
            HistoryMessage(
                "complete",
                "run",
                HistoryRole.Assistant,
                emptyList(),
                status = "run.completed",
            )
        val failed = completed.copy(id = "failed", role = HistoryRole.System, status = "run.failed")
        val stopped = completed.copy(id = "stopped", status = "run.cancelled")
        val messages = mutableStateOf(listOf(reply, completed))
        setThemedContent { MessageRows(messages.value) }
        val avatar = tag("conversation_reply_avatar")
        val header = tag("conversation_reply_header")
        val bounds = avatar.getUnclippedBoundsInRoot()
        val headerBounds = header.getUnclippedBoundsInRoot()
        val idle = avatar.captureToImage().asAndroidBitmap()
        fun show(vararg rows: HistoryMessage) {
            compose.runOnIdle { messages.value = rows.toList() }
            assertEquals(bounds, avatar.getUnclippedBoundsInRoot())
            assertEquals(headerBounds, header.getUnclippedBoundsInRoot())
            text(compose.activity.getString(UiR.string.app_name)).assertExists()
        }

        show(reply, failed)
        val failure = avatar.captureToImage().asAndroidBitmap()
        assertFalse(idle.sameAs(failure))
        tag("message_reply").assertExists()
        show(failed)
        assertTrue(failure.sameAs(avatar.captureToImage().asAndroidBitmap()))

        show(reply, stopped)
        val surprise = avatar.captureToImage().asAndroidBitmap()
        assertFalse(idle.sameAs(surprise))
        assertFalse(failure.sameAs(surprise))
        tag("message_reply").assertExists()
        show(stopped)
        assertTrue(surprise.sameAs(avatar.captureToImage().asAndroidBitmap()))
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun recoveryDetailsStackBelow312DpOrAboveFontScale13() {
        // Keep the pair short enough to fit inline at the threshold.
        val account = "a@b.test"
        val data =
            FailureRecoveryData(
                RecoverySelection(CHAT_PERSONAL, "failed", "gpt-recovery", false),
                AssistantFailure.Run("failed", "usage_limit"),
                FailureClassification(FailureKind.Usage, RecoveryFramework.Codex),
                account =
                    ModelAccountSubscription(
                        id = "account",
                        type = ModelAccountType.CODEX_OAUTH_TOKEN,
                        framework = ModelAccountFramework.CODEX,
                        createdAt = CHAT_DATE,
                        updatedAt = CHAT_DATE,
                        accountEmail = account,
                        subscriptionResetCredits = 2,
                        needsReconnect = false,
                        lastRefreshErrorCode = null,
                    ),
            )
        val width = mutableStateOf(312.dp)
        val fontScale = mutableStateOf(1.3f)
        compose.setContent {
            ScaledTheme(fontScale.value) {
                Box(Modifier.width(width.value)) {
                    AssistantFailureCard("usage_limit") { RecoveryInformation(data) }
                }
            }
        }
        val label = text("Model account", useUnmergedTree = true)
        val value = text(account, useUnmergedTree = true)
        val nextLabel = text("Resets available", useUnmergedTree = true)
        val regularLabel = label.getUnclippedBoundsInRoot()
        val regularValue = value.getUnclippedBoundsInRoot()
        assertEquals(12.dp, regularValue.left - regularLabel.right)
        // iOS `OkouValueRow`: the label and its value share one vertical centre.
        assertEquals(
            (regularLabel.top + regularLabel.bottom).value / 2f,
            (regularValue.top + regularValue.bottom).value / 2f,
            1f,
        )
        assertEquals(
            8.dp,
            nextLabel.getUnclippedBoundsInRoot().top -
                maxOf(regularLabel.bottom, regularValue.bottom),
        )

        fun assertStacked() {
            val stackedLabel = label.getUnclippedBoundsInRoot()
            val stackedValue = value.getUnclippedBoundsInRoot()
            assertEquals(2.dp, stackedValue.top - stackedLabel.bottom)
            assertEquals(stackedLabel.left, stackedValue.left)
            assertEquals(8.dp, nextLabel.getUnclippedBoundsInRoot().top - stackedValue.bottom)
        }

        for ((nextWidth, nextScale) in listOf(311.dp to 1f, 312.dp to 1.31f)) {
            compose.runOnIdle {
                width.value = nextWidth
                fontScale.value = nextScale
            }
            assertStacked()
        }
    }

    @Test
    fun replySummaryUsesLocalizedCopyAndOnlyDisclosesEarlierReplies() {
        val activity = compose.activity
        val configuration =
            Configuration(activity.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags("zh-Hans"))
            }
        val resources = activity.createConfigurationContext(configuration).resources
        val reply =
            HistoryMessage(
                "latest",
                "run",
                HistoryRole.Assistant,
                listOf(HistoryBlock(HistoryBlockKind.Text, "The final checklist")),
            )
        val earlier = listOf(reply.copy(id = "first"), reply.copy(id = "second"))
        val entry = mutableStateOf(ConversationMessage(reply))
        fun show(phase: ReplyPhase, duration: Long? = null, steps: Int = 0) {
            compose.runOnIdle {
                entry.value =
                    ConversationMessage(
                        listOf(reply),
                        work = earlier.take(steps),
                        summary = ReplySummary(phase, 0L.takeIf { duration != null }, duration),
                    )
            }
        }
        setThemedContent {
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalResources provides resources,
            ) {
                ConversationMessageRow(entry.value)
            }
        }

        val summary = tag("conversation_reply_summary")
        for (phase in listOf(ReplyPhase.Replying, ReplyPhase.Unknown)) {
            show(phase)
            text("正在工作").assertExists()
            summary.assertHasNoClickAction()
        }
        for (phase in
            listOf(
                ReplyPhase.Completed,
                ReplyPhase.Failed,
                ReplyPhase.Stopped,
                ReplyPhase.Continued,
            )) {
            show(phase)
            text("已完成").assertExists()
            summary.assertHasNoClickAction()
        }
        show(ReplyPhase.Completed, duration = 46_000)
        text("共工作 46 秒").assertExists()
        summary.assertHasNoClickAction()

        show(ReplyPhase.Completed, steps = 1)
        text("1 个步骤").assertExists()
        val earlierReply = tag("message_first")
        earlierReply.assertDoesNotExist()
        summary.performClick()
        earlierReply.assertExists()
        tag("message_latest").assertExists()
        summary.performClick()
        earlierReply.assertDoesNotExist()

        show(ReplyPhase.Completed, duration = 83_500, steps = 2)
        text("共工作 1 分钟 24 秒 · 2 个步骤").assertExists()
    }

    @Test
    fun summaryExtendsIntoTheGutterAndActivatesOnRelease() {
        var toggles = 0
        setThemedContent {
            LazyColumn(Modifier.width(240.dp).padding(horizontal = 24.dp)) {
                item {
                    ConversationReplySummary(
                        ReplySummary(ReplyPhase.Completed, null, null),
                        2,
                        false,
                    ) {
                        toggles++
                    }
                }
            }
        }

        val summary = tag("conversation_reply_summary")
        val summaryBounds = summary.getUnclippedBoundsInRoot()
        assertEquals(16.dp, summaryBounds.left)
        assertTrue(summaryBounds.right < 216.dp)
        summary.assertHeightIsEqualTo(48.dp)
        summary.performTouchInput { down(Offset(2f, centerY)) }
        compose.runOnIdle { assertEquals(0, toggles) }
        summary.performTouchInput { cancel() }
        compose.runOnIdle { assertEquals(0, toggles) }
        summary.performTouchInput {
            down(Offset(2f, centerY))
            up()
        }
        compose.runOnIdle { assertEquals(1, toggles) }
    }

    @Test
    fun completionWithoutASuggestionShowsOnlyTheFinishMark() {
        setThemedContent { ConversationCompletionRow(null, onFollowup = {}) }
        val mark = tag("conversation_finish_mark").getUnclippedBoundsInRoot()
        val footer = tag(ConversationCompletionKey).getUnclippedBoundsInRoot()
        assertEquals(8.dp, footer.bottom - mark.bottom)
        tag("conversation_finish_time").assertDoesNotExist()
        tag("conversation_followup").assertDoesNotExist()
    }

    @Test
    fun finishRowCentersTheMarkAndCompletionTimeTogetherAtBothWidths() {
        val compact = mutableStateOf(false)
        compose.setContent {
            ScaledTheme(if (compact.value) 2f else 1f) {
                ConversationCompletionRow(
                    followup = null,
                    modifier = Modifier.width(if (compact.value) 160.dp else 350.dp),
                    completedAtMillis = 1_796_144_100_000L,
                    onFollowup = null,
                )
            }
        }
        val row = tag("conversation_finish_row")
        val footer = tag(ConversationCompletionKey)
        val mark = tag("conversation_finish_mark")
        val timestamp = tag("conversation_finish_time").assertHasNoClickAction()
        for (isCompact in listOf(false, true)) {
            compose.runOnIdle { compact.value = isCompact }
            val rowBounds = row.getUnclippedBoundsInRoot()
            val markBounds = mark.getUnclippedBoundsInRoot()
            val timeBounds = timestamp.getUnclippedBoundsInRoot()
            val footerBottom = footer.getUnclippedBoundsInRoot().bottom
            assertEquals(8f, (footerBottom - maxOf(markBounds.bottom, timeBounds.bottom)).value, 1f)
            assertTrue(timeBounds.left > markBounds.right)
            assertEquals(
                ((rowBounds.left + rowBounds.right) / 2).value,
                ((markBounds.left + timeBounds.right) / 2).value,
                1f,
            )
            assertEquals(
                ((markBounds.top + markBounds.bottom) / 2).value,
                ((timeBounds.top + timeBounds.bottom) / 2).value,
                1f,
            )
        }
    }

    @Test
    fun suggestionChipKeepsItsMinimumHeightAndPadsWrappedAndScaledText() {
        val prompt = mutableStateOf("Review release")
        val fontScale = mutableStateOf(1f)
        compose.setContent {
            ScaledTheme(fontScale.value) {
                ConversationCompletionRow(
                    ConversationFollowup(prompt.value, ConversationFollowupKind.Talk),
                    Modifier.width(350.dp),
                    onFollowup = {},
                )
            }
        }

        val footer = tag(ConversationCompletionKey)
        val chip = tag("conversation_followup")
        val finish = tag("conversation_finish_row")
        chip.assertTouchHeightIsEqualTo(48.dp, tolerance = 1.dp)
        val singleLineBounds = chip.getBoundsInRoot()
        assertEquals(32f, (singleLineBounds.bottom - singleLineBounds.top).value, 1f)

        for (scale in listOf(1f, 2f)) {
            for ((label, lines) in listOf("Review release" to 1, "Review\nrelease" to 2)) {
                compose.runOnIdle {
                    prompt.value = label
                    fontScale.value = scale
                }
                val visibleChip = chip.getBoundsInRoot()
                assertEquals(
                    24f,
                    (visibleChip.top - finish.getUnclippedBoundsInRoot().bottom).value,
                    1f,
                )
                assertEquals(
                    8f,
                    (footer.getUnclippedBoundsInRoot().bottom - visibleChip.bottom).value,
                    1f,
                )
                val layout = text(label, useUnmergedTree = true).textLayoutResult()
                assertEquals(lines, layout.lineCount)
                assertFalse(layout.didOverflowHeight)
                val textHeight = with(layout.layoutInput.density) { layout.size.height.toDp() }
                assertEquals(
                    maxOf(32.dp, textHeight + 8.dp).value,
                    (visibleChip.bottom - visibleChip.top).value,
                    1f,
                )
            }
        }
    }

    @Test
    fun anEllipsizedSuggestionStillProvidesItsFullTextAndAction() {
        val prompt =
            "Summarize the release notes, include the deployment dates and flag follow-up tasks."
        var selected: String? = null
        setThemedContent {
            ConversationCompletionRow(
                ConversationFollowup(prompt, ConversationFollowupKind.Talk),
                Modifier.width(160.dp),
            ) {
                selected = it
            }
        }

        val layout = text(prompt, useUnmergedTree = true).textLayoutResult()
        assertEquals(2, layout.lineCount)
        assertTrue(layout.isLineEllipsized(1))
        node(hasText(prompt) and hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(prompt, selected) }
    }

    @Test
    fun activeSummaryUsesOneLineAndExposesItsFullLabelAtLargeFontScale() {
        val summary = "Checking the release schedule, checklist, dependencies, and rollout notes"
        compose.setContent {
            ScaledTheme(2f) { ConversationActivity(summary, Modifier.width(240.dp)) }
        }

        val layout = text(summary).textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        assertEquals(13.sp, layout.layoutInput.style.fontSize)
        assertEquals((13 * OkouLineHeightRatio).sp, layout.layoutInput.style.lineHeight)
    }

    @Test
    fun snackbarCollisionBoundsFollowTheSurfaceInsideItsMargins() {
        val message = "Could not stop the task"
        var outerBounds: Rect? = null
        var surfaceBounds: Rect? = null
        setThemedContent {
            val host = remember { SnackbarHostState() }
            LaunchedEffect(host) { host.showFeedbackFailure(message) }
            WorkspaceFeedbackHost(
                host,
                Modifier.width(240.dp)
                    .onGloballyPositioned { outerBounds = it.boundsInRoot() }
                    .padding(bottom = 4.dp),
                surfaceModifier =
                    Modifier.onGloballyPositioned { surfaceBounds = it.boundsInRoot() },
            )
        }

        text(message).assertExists()
        compose.runOnIdle {
            val outer = checkNotNull(outerBounds)
            val surface = checkNotNull(surfaceBounds)
            val sideGap = with(compose.density) { 16.dp.roundToPx().toFloat() }
            val bottomGap = with(compose.density) { 4.dp.roundToPx().toFloat() }
            assertEquals(
                Rect(
                    outer.left + sideGap,
                    outer.top,
                    outer.right - sideGap,
                    outer.bottom - bottomGap,
                ),
                surface,
            )
        }
    }

    @Test
    fun completionMarkUsesOnSurfaceVariantInLightAndDarkThemes() {
        val dark = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = dark.value) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConversationCompletionRow(
                        followup = null,
                        completedAtMillis = 1_796_144_100_000L,
                        onFollowup = null,
                    )
                }
            }
        }
        val mark = tag("conversation_finish_mark")
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            assertUsesOnlyOnSurfaceVariant(mark, isDark, "completion mark")
        }
    }

    @Test
    fun inlineStopUsesOnSurfaceVariantAndKeepsItsSlotWhileStopping() {
        val cacheDir = Files.createTempDirectory("stop-tint-test").toFile()
        val cacheStore = ChatCacheStore(compose.activity, cacheDir)
        val identity = WorkspaceIdentity("https://api.example.test", "user", "session", "workspace")
        var lease: ChatCacheStore.Lease? = null
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val viewModelStore = ViewModelStore()
        runWithCleanups(
            { viewModelStore.clear() },
            { scope.cancel() },
            { lease?.close() },
            { runBlocking { cacheStore.close() } },
            { cacheDir.deleteRecursively() },
        ) {
            val activeLease = cacheStore.open(identity) { true }.also { lease = it }
            val service =
                object : RunControlService {
                    override suspend fun historySnapshot(threadId: String) =
                        error("Unexpected read")

                    override suspend fun historyArchive(url: String) = error("Unexpected read")

                    override suspend fun historyRows(threadId: String, cursor: HistoryCursor) =
                        error("Unexpected read")

                    override suspend fun threadDetail(threadId: String) = error("Unexpected read")

                    override suspend fun markRead(threadId: String, throughEventId: String?) =
                        error("Unexpected write")

                    override suspend fun sendControl(request: SendRequest) =
                        error("Unexpected write")
                }
            val history = ConversationHistoryModel(service, activeLease, scope, { true }, {}, {})
            val runControlsModel =
                ViewModelProvider(
                    viewModelStore,
                    viewModelFactory {
                        initializer {
                            RunControlsModel(
                                service,
                                RunControlOwners(),
                                identity,
                                history,
                                { true },
                                {},
                            )
                        }
                    },
                )[RunControlsModel::class.java]
            val stop =
                RunControlIntent("stop", CHAT_PERSONAL, RunControlKind.Interrupt, HISTORY_RUN)
            fun controls(state: RunControlsState) =
                ConversationRunControls(
                    runControlsModel,
                    CHAT_PERSONAL,
                    state,
                    history = ConversationUiState(),
                    displayedRunId = HISTORY_RUN,
                    pending = state.pending,
                    presentation = ConversationContent(emptyList(), emptyList(), null, false),
                    output = RunOutputState(),
                )
            val ready = controls(RunControlsState())
            val pending =
                controls(RunControlsState(listOf(stop), mapOf(stop.id to RunControlPhase.Sending)))
            val dark = mutableStateOf(false)
            val stopPending = mutableStateOf(false)
            compose.setContent {
                OkouTheme(dark = dark.value) {
                    Surface(color = MaterialTheme.colorScheme.surface) {
                        Box(Modifier.testTag("stop_inline")) {
                            ConversationStopButton(if (stopPending.value) pending else ready)
                        }
                    }
                }
            }
            val stopLabel = compose.activity.getString(R.string.controls_stop)
            val slot = tag("stop_inline")
            for (isDark in listOf(false, true)) {
                val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = isDark)
                compose.runOnIdle {
                    dark.value = isDark
                    stopPending.value = false
                }
                desc(stopLabel)
                    .assertHasClickAction()
                    .assertWidthIsEqualTo(48.dp)
                    .assertHeightIsEqualTo(48.dp)
                assertUsesOnlyOnSurfaceVariant(slot, isDark, "enabled inline Stop")

                compose.runOnIdle { stopPending.value = true }
                desc(stopLabel).assertDoesNotExist()
                slot.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
                assertFalse(
                    "dark=$isDark pending Stop has no visible glyph",
                    slot
                        .captureToImage()
                        .toPixelMap()
                        .containsColor(colors.onSurfaceVariant, tolerance = 0f),
                )
            }
        }
    }

    @Test
    fun settingsFailureCardsShowOpenModelAccountsOnlyForLatestFailure() {
        withRecoveryHarness(
            prefix = "recovery-panel",
            selectedModel = "gemini-4-neon",
            setup = { remote ->
                remote.set(
                    RecoveryApiFixture.input(1),
                    RecoveryApiFixture.failure("reconnect_required", seq = 2),
                )
            },
        ) { harness ->
            val renderedFailureId = mutableStateOf(RecoveryApiFixture.FAILURE)
            val renderedReason = mutableStateOf("reconnect_required")
            val opens = mutableListOf<Boolean>()
            compose.runOnUiThread { harness.open() }
            setThemedContent {
                AssistantRecoveryPanel(
                    harness.recovery,
                    harness.composer,
                    harness.target,
                    failure =
                        HistoryMessage(
                            id = renderedFailureId.value,
                            runId = HISTORY_RUN,
                            role = HistoryRole.System,
                            blocks = emptyList(),
                            status = "run.failed",
                            failureReason = renderedReason.value,
                        ),
                    onOpenModelAccounts = { restore -> opens += restore },
                )
            }
            waitIdle("Recovery selection settled") {
                harness.recovery.uiState.value.selection?.failureId == RecoveryApiFixture.FAILURE
            }
            for (reason in
                listOf(
                    "reconnect_required",
                    "invalid_credentials",
                    "invalid_api_key",
                    "provider_insufficient_credits",
                )) {
                compose.runOnIdle { renderedReason.value = reason }
                val cta = text("Open Subscriptions").assertIsDisplayed()
                if (reason != "provider_insufficient_credits")
                    text("Reconnect or update your account in Subscriptions, then try again.")
                        .assertIsDisplayed()
                assertTextsAbsent(
                    "Loading recovery options…",
                    "Continue",
                    "Retry",
                    "Reset usage and continue",
                )
                cta.performClick()
            }
            compose.runOnIdle { assertEquals(listOf(false, false, false, false), opens) }

            compose.runOnIdle {
                renderedReason.value = "reconnect_required"
                renderedFailureId.value = "historical-failure-id"
            }
            text("Reconnect your model account").assertIsDisplayed()
            text("Open Subscriptions").assertDoesNotExist()
        }
    }

    @Test
    fun standaloneOutputErrorShowsSubscriptionContinueIdenticallyAcrossProviders() {
        val activeHarness = mutableStateOf<RecoveryUiHarness?>(null)
        setThemedContent { activeHarness.value?.let { RecoveryTranscript(it) } }
        for (providerName in
            listOf("antigravity", "codex-oauth-token", "claude-code-oauth-token")) {
            val outputFailureId = UUID.randomUUID().toString()
            val errorText = "Subscription failure on $providerName"
            withRecoveryHarness(
                prefix = "output-error-sub",
                beforeCleanup = { compose.runOnIdle { activeHarness.value = null } },
                setup = { remote ->
                    remote.provider = providerName
                    remote.set(
                        RecoveryApiFixture.input(1),
                        outputErrorWire(outputFailureId, 2, errorText),
                    )
                },
            ) { harness ->
                compose.runOnIdle {
                    harness.open()
                    activeHarness.value = harness
                }
                harness.awaitReady(
                    "Subscription recovery ready for $providerName",
                    outputFailureId,
                    requireComposerLoaded = true,
                )
                compose.runOnIdle { harness.composer.edit(harness.target, "Preserve draft") }
                assertScrolledTextDisplayed(errorText)
                val continueButton = assertScrolledTextDisplayed("Try again").assertIsEnabled()
                assertTextsAbsent("Reset usage and continue", "Open Subscriptions", "Continue")

                continueButton.performClick()
                waitIdle("Continuation sent for $providerName") { harness.remote.inputs.size == 1 }
                assertEquals(
                    "continue",
                    harness.remote.inputs.single().getValue("prompt").jsonPrimitive.content,
                )
                compose.runOnIdle {
                    assertEquals(
                        "Preserve draft",
                        harness.composer.uiState.value.entry(harness.target).text,
                    )
                }
            }
        }
    }

    @Test
    fun standaloneOutputErrorPreservesNonRecoverableCardsAndSupportsSettingsRecovery() {
        val builtInFailureId = UUID.randomUUID().toString()
        val builtInEvents =
            arrayOf(
                RecoveryApiFixture.input(1),
                outputErrorWire(builtInFailureId, 2, "Built-in legacy error"),
            )
        withRecoveryHarness(
            prefix = "output-error-nonrec",
            setup = { remote ->
                remote.provider = "built-in"
                remote.set(*builtInEvents)
            },
        ) { harness ->
            val modelAccountsOpens = mutableListOf<Boolean>()
            compose.runOnUiThread { harness.open() }
            setThemedContent {
                RecoveryTranscript(harness) { restore -> modelAccountsOpens += restore }
            }
            harness.awaitReady("Built-in output.error settled", builtInFailureId)
            compose.onNodeWithText("Built-in legacy error").assertIsDisplayed()
            assertTextsAbsent(
                "Continue",
                "Try again",
                "Open Subscriptions",
                "Loading recovery options…",
            )

            // Historical standalone output.error remains plain LegacyFailureCard while a
            // newer run.failed turn keeps its Retry recovery action unchanged.
            val secondRunId = UUID.randomUUID().toString()
            val runFailedId = UUID.randomUUID().toString()
            val secondRunEvents =
                arrayOf(
                    *builtInEvents,
                    RecoveryApiFixture.input(3, run = secondRunId),
                    RecoveryApiFixture.failure(
                        "provider_request_timeout",
                        seq = 4,
                        id = runFailedId,
                        run = secondRunId,
                    ),
                )
            harness.remote.set(*secondRunEvents)
            compose.runOnIdle { harness.history.invalidate(CHAT_PERSONAL) }
            harness.awaitReady("Newer run.failed settled", runFailedId)
            assertScrolledTextDisplayed("Built-in legacy error")
            assertScrolledTextDisplayed("The model response timed out")
            assertScrolledTextDisplayed("Try again").assertIsEnabled()
            compose.onNodeWithText("Continue").assertDoesNotExist()

            // Latest standalone output.error classified as FailureKind.Settings surfaces
            // Open Subscriptions alongside the legacy error text.
            val thirdRunId = UUID.randomUUID().toString()
            val settingsErrorId = UUID.randomUUID().toString()
            harness.remote.set(
                *secondRunEvents,
                RecoveryApiFixture.input(5, run = thirdRunId),
                outputErrorWire(
                    settingsErrorId,
                    6,
                    "No model provider is available for this run",
                    run = thirdRunId,
                ),
            )
            compose.runOnIdle { harness.history.invalidate(CHAT_PERSONAL) }
            harness.awaitReady("Settings output.error settled", settingsErrorId)
            assertScrolledTextDisplayed("No model provider is available for this run")
            assertTextsAbsent("Loading recovery options…", "Retry")
            assertScrolledTextDisplayed("Open Subscriptions").performClick()
            compose.runOnIdle { assertEquals(listOf(false), modelAccountsOpens) }
        }
    }

    @Test
    fun suggestionChipDrawsOnSurfaceKeyboardFocusOutline() {
        val keyboard = testInputModeManager({ InputMode.Keyboard }) { true }
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides keyboard) {
                OkouTheme(dark = false) {
                    Surface {
                        ConversationCompletionRow(
                            ConversationFollowup("Review release", ConversationFollowupKind.Talk),
                            Modifier.width(350.dp),
                            onFollowup = {},
                        )
                    }
                }
            }
        }
        val chip = tag("conversation_followup")
        val before = chip.assertIsDisplayed().captureToImage().toPixelMap()
        chip.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = chip.captureToImage().toPixelMap()
        var added = false
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (
                    after[x, y].toArgb() == colors.onSurface.toArgb() &&
                        before[x, y].toArgb() != colors.onSurface.toArgb()
                ) {
                    added = true
                    break
                }
            }
            if (added) break
        }
        assertTrue(
            "SuggestionChip should draw an onSurface keyboard focus outline when focused",
            added,
        )
    }

    @Test
    fun completionTimeRefreshesOnTimeZoneAndHourCycleChanges() {
        val context = compose.activity.applicationContext
        val setting = Settings.System.TIME_12_24
        val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
        val previousZone = TimeZone.getDefault()
        val completedAt = Instant.parse("2026-02-02T18:30:00Z").toEpochMilli()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            Settings.System.putString(context.contentResolver, setting, "24")
            setThemedContent {
                ConversationCompletionRow(
                    followup = null,
                    completedAtMillis = completedAt,
                    onFollowup = null,
                )
            }
            text("18:30", substring = true).assertIsDisplayed()

            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            compose.waitUntil(3_000) {
                runCatching {
                        text("10:30", substring = true).assertExists()
                        true
                    }
                    .getOrDefault(false)
            }

            compose.runOnIdle { Settings.System.putString(context.contentResolver, setting, "12") }
            compose.waitUntil(3_000) {
                runCatching {
                        text("AM", substring = true).assertExists()
                        true
                    }
                    .getOrDefault(false)
            }
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }
}
