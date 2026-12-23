package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.FeedbackSideInset
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouColorPalette
import ai.okou.android.OkouTheme
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.bounds
import ai.okou.android.containsColor
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
import ai.okou.android.setOkouContent
import ai.okou.android.settings.ModelAccountFramework
import ai.okou.android.settings.ModelAccountSubscription
import ai.okou.android.settings.ModelAccountType
import ai.okou.android.showFeedbackFailure
import ai.okou.android.tag
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.waitExists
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
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.util.TimeZone
import java.util.UUID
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

    private fun setScaledContent(fontScale: () -> Float, content: @Composable () -> Unit) =
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale())
            CompositionLocalProvider(LocalDensity provides density) { OkouTheme(content = content) }
        }

    @Composable
    private fun MessageRows(messages: List<HistoryMessage>) {
        Column {
            for (entry in conversationTurns(messages, emptySet()).messages) {
                key(entry.key) { ConversationMessageRow(entry) }
            }
        }
    }

    private fun assistantText(id: String, text: String) =
        HistoryMessage(
            id,
            "run",
            HistoryRole.Assistant,
            listOf(HistoryBlock(HistoryBlockKind.Text, text)),
        )

    private fun outputErrorWire(id: String, seq: Long, error: String, run: String = HISTORY_RUN) =
        historyEventWire(
            id,
            seq,
            type = "output.error",
            payload = """{"error":"$error"}""",
            run = run,
        )

    private fun assertApproxDp(expected: Dp, actual: Dp, tolerance: Float = 1f) =
        assertEquals(expected.value, actual.value, tolerance)

    private fun assertTextsAbsent(vararg labels: String) {
        for (label in labels) text(label).assertDoesNotExist()
    }

    private fun assertScrolledTextDisplayed(label: String) =
        text(label).performScrollTo().assertIsDisplayed()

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

    private fun RecoveryUiHarness.invalidateAndAwait(
        description: String,
        failureId: String,
        vararg events: String,
    ) {
        remote.set(*events)
        compose.runOnIdle { history.invalidate(CHAT_PERSONAL) }
        awaitReady(description, failureId)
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
        fun history(wire: String): HistoryMessage =
            projectEvents(HistoryEvent.decode(wire)).messages.single()
        fun failure(reason: String) = history(RecoveryApiFixture.failure(reason))
        val legacy = history(outputErrorWire("legacy", 1, "Legacy error"))
        val displayed = mutableStateOf(listOf(legacy))
        fun show(vararg messages: HistoryMessage) {
            compose.runOnIdle { displayed.value = messages.toList() }
        }
        compose.setOkouContent { MessageRows(displayed.value) }
        val header = tag("conversation_reply_header")
        val avatar = tag("conversation_reply_avatar")
        val card = tag("conversation_failure_card")
        val summary = tag("conversation_reply_summary")
        val legacyTop = card.bounds().top
        text("Legacy error").assertExists()
        summary.assertDoesNotExist()
        show(legacy, failure("provider_request_timeout"))
        text("Legacy error").assertDoesNotExist()
        assertEquals(legacyTop, card.bounds().top)
        val headerBounds = header.bounds()
        val avatarBounds = avatar.bounds()
        // iOS: the 28dp avatar alone on its line, 8dp over the card.
        assertEquals(28.dp, headerBounds.bottom - headerBounds.top)
        assertEquals(28.dp, avatarBounds.right - avatarBounds.left)
        assertEquals(8.dp, card.bounds().top - headerBounds.bottom)
        text("The model response timed out").assertExists()
        text("Try again in a moment, or choose another model to keep working.").assertExists()
        for ((reason, title, guidance) in
            listOf(
                Triple(
                    "future_reason",
                    "This run couldn’t finish",
                    "Send “continue” here to ask Okou to pick up where it left off.",
                ),
                Triple(
                    "provider_image_too_large",
                    "Image is too large",
                    "Remove the image or replace it with a smaller one.",
                ),
                Triple(
                    "guest_memory_oom_killed",
                    "This run ran out of memory",
                    "The content generated so far is still available.",
                ),
                Triple(
                    "safety_policy_refusal",
                    "Revise your request before sending it again.",
                    null,
                ),
                Triple("firewall_auth_failed", "This run couldn’t finish", null),
            )) {
            show(failure(reason))
            text(title).assertExists()
            guidance?.let { text(it).assertExists() }
        }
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
        assertTextsAbsent("Legacy diagnostic", "Continue", "Try again")
        text("Bad request", substring = true).assertDoesNotExist()
        show(history(historyEventWire(type = "run.cancelled", payload = "null")))
        header.assertExists()
        val stopped = tag("conversation_stopped").assertIsDisplayed().bounds()
        card.assertDoesNotExist()
        summary.assertDoesNotExist()
        assertEquals(8.dp, stopped.top - header.bounds().bottom)
        // The paused card starts on the avatar's edge, not on the reply text's.
        assertEquals(header.bounds().left, stopped.left)
    }

    @Test
    fun terminalExpressionsAreTheSameWithOrWithoutAReplyBody() {
        val reply = assistantText("reply", "The reply so far")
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
        compose.setOkouContent { MessageRows(messages.value) }
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        val header = compose.onNodeWithTag("conversation_reply_header")
        val bounds = avatar.bounds()
        val headerBounds = header.bounds()
        val idle = avatar.captureToImage().asAndroidBitmap()
        fun show(vararg rows: HistoryMessage) {
            compose.runOnIdle { messages.value = rows.toList() }
            assertEquals(bounds, avatar.bounds())
            assertEquals(headerBounds, header.bounds())
            // The avatar names the speaker for TalkBack; no visible name label sits beside it.
            avatar.assertContentDescriptionEquals(compose.activity.getString(UiR.string.app_name))
            compose
                .onNodeWithText(compose.activity.getString(UiR.string.app_name))
                .assertDoesNotExist()
        }
        show(reply, failed)
        val failure = avatar.captureToImage().asAndroidBitmap()
        assertFalse(idle.sameAs(failure))
        compose.onNodeWithTag("message_reply").assertExists()
        show(failed)
        assertTrue(failure.sameAs(avatar.captureToImage().asAndroidBitmap()))
        show(reply, stopped)
        val surprise = avatar.captureToImage().asAndroidBitmap()
        assertFalse(idle.sameAs(surprise))
        assertFalse(failure.sameAs(surprise))
        compose.onNodeWithTag("message_reply").assertExists()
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
        setScaledContent({ fontScale.value }) {
            Box(Modifier.width(width.value)) {
                AssistantFailureCard("usage_limit") { RecoveryInformation(data) }
            }
        }
        val label = text("Model account", useUnmergedTree = true)
        val value = text(account, useUnmergedTree = true)
        val nextLabel = text("Resets available", useUnmergedTree = true)
        val regularLabel = label.bounds()
        val regularValue = value.bounds()
        assertEquals(12.dp, regularValue.left - regularLabel.right)
        // iOS `OkouValueRow`: the label and its value share one vertical centre.
        assertEquals(
            (regularLabel.top + regularLabel.bottom).value / 2f,
            (regularValue.top + regularValue.bottom).value / 2f,
            1f,
        )
        assertEquals(8.dp, nextLabel.bounds().top - maxOf(regularLabel.bottom, regularValue.bottom))
        fun assertStacked() {
            val stackedLabel = label.bounds()
            val stackedValue = value.bounds()
            assertEquals(2.dp, stackedValue.top - stackedLabel.bottom)
            assertEquals(stackedLabel.left, stackedValue.left)
            assertEquals(8.dp, nextLabel.bounds().top - stackedValue.bottom)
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
        val reply = assistantText("latest", "The final checklist")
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
        compose.setOkouContent {
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalResources provides resources,
            ) {
                ConversationMessageRow(entry.value)
            }
        }
        val summary = compose.onNodeWithTag("conversation_reply_summary")
        for (phase in listOf(ReplyPhase.Replying, ReplyPhase.Unknown)) {
            show(phase)
            // Without a time or a step there is nothing to say beside the avatar.
            summary.assertDoesNotExist()
        }
        for (phase in
            listOf(
                ReplyPhase.Completed,
                ReplyPhase.Failed,
                ReplyPhase.Stopped,
                ReplyPhase.Continued,
            )) {
            show(phase)
            summary.assertDoesNotExist()
        }
        show(ReplyPhase.Completed, duration = 46_000)
        compose.onNodeWithText("共工作 46 秒").assertExists()
        summary.assertHasNoClickAction()
        show(ReplyPhase.Completed, steps = 1)
        compose.onNodeWithText("1 个步骤").assertExists()
        val earlierReply = compose.onNodeWithTag("message_first")
        earlierReply.assertDoesNotExist()
        summary.performClick()
        earlierReply.assertExists()
        compose.onNodeWithTag("message_latest").assertExists()
        summary.performClick()
        earlierReply.assertDoesNotExist()
        show(ReplyPhase.Completed, duration = 83_500, steps = 2)
        compose.onNodeWithText("共工作 1 分钟 · 2 个步骤").assertExists()
    }

    @Test
    fun summaryExtendsIntoTheGutterAndActivatesOnRelease() {
        var toggles = 0
        compose.setOkouContent {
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
        val summaryBounds = summary.bounds()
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
    fun activeSummaryUsesOneLineAndExposesItsFullLabelAtLargeFontScale() {
        val summary = "Checking the release schedule, checklist, dependencies, and rollout notes"
        var bodyMedium: TextStyle? = null
        setScaledContent({ 2f }) {
            bodyMedium = MaterialTheme.typography.bodyMedium
            ConversationActivity(summary, Modifier.width(240.dp))
        }
        val layout = text(summary).textLayoutResult()
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        // iOS activity line: Subheadline (bodyMedium).
        assertEquals(bodyMedium?.fontSize, layout.layoutInput.style.fontSize)
        assertEquals(bodyMedium?.lineHeight, layout.layoutInput.style.lineHeight)
    }

    @Test
    fun snackbarCollisionBoundsFollowTheSurfaceInsideItsMargins() {
        val message = "Could not stop the task"
        var outerBounds: Rect? = null
        var surfaceBounds: Rect? = null
        compose.setOkouContent {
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
            val sideGap = with(compose.density) { FeedbackSideInset.roundToPx().toFloat() }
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
    fun settingsFailureCardsShowOpenModelAccountsOnlyForLatestFailure() {
        compose.withRecoveryUiHarness(
            prefix = "recovery-panel",
            selectedModel = "gemini-4-neon",
            autoOpen = true,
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
            compose.setOkouContent {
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
            compose.waitUntil("Recovery selection settled", 10_000) {
                compose.runOnIdle {
                    harness.recovery.uiState.value.selection?.failureId ==
                        RecoveryApiFixture.FAILURE
                }
            }
            for (reason in
                listOf(
                    "reconnect_required",
                    "invalid_credentials",
                    "invalid_api_key",
                    "provider_insufficient_credits",
                )) {
                compose.runOnIdle { renderedReason.value = reason }
                val cta = compose.onNodeWithText("Open Subscriptions").assertIsDisplayed()
                if (reason != "provider_insufficient_credits")
                    compose
                        .onNodeWithText(
                            "Reconnect or update your account in Subscriptions, then try again.",
                        )
                        .assertIsDisplayed()
                assertTextsAbsent(
                    "Loading recovery options…",
                    "Continue",
                    "Try again",
                    "Reset usage and continue",
                )
                cta.performClick()
            }
            compose.runOnIdle { assertEquals(listOf(false, false, false, false), opens) }
            compose.runOnIdle {
                renderedReason.value = "reconnect_required"
                renderedFailureId.value = "historical-failure-id"
            }
            compose.onNodeWithText("Reconnect your model account").assertIsDisplayed()
            compose.onNodeWithText("Open Subscriptions").assertDoesNotExist()
        }
    }

    @Test
    fun standaloneOutputErrorShowsSubscriptionContinueIdenticallyAcrossProviders() {
        val activeHarness = mutableStateOf<RecoveryUiHarness?>(null)
        compose.setOkouContent { activeHarness.value?.let { RecoveryTranscript(it) } }
        for (providerName in
            listOf("antigravity", "codex-oauth-token", "claude-code-oauth-token")) {
            val outputFailureId = UUID.randomUUID().toString()
            val errorText = "Subscription failure on $providerName"
            compose.withRecoveryUiHarness(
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
        compose.withRecoveryUiHarness(
            prefix = "output-error-nonrec",
            autoOpen = true,
            setup = { remote ->
                remote.provider = "built-in"
                remote.set(*builtInEvents)
            },
        ) { harness ->
            val modelAccountsOpens = mutableListOf<Boolean>()
            compose.setOkouContent {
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
            harness.invalidateAndAwait("Newer run.failed settled", runFailedId, *secondRunEvents)
            assertScrolledTextDisplayed("Built-in legacy error")
            assertScrolledTextDisplayed("The model response timed out")
            assertScrolledTextDisplayed("Try again").assertIsEnabled()
            compose.onNodeWithText("Continue").assertDoesNotExist()
            // Latest standalone output.error classified as FailureKind.Settings surfaces
            // Open Subscriptions alongside the legacy error text.
            val thirdRunId = UUID.randomUUID().toString()
            val settingsErrorId = UUID.randomUUID().toString()
            harness.invalidateAndAwait(
                "Settings output.error settled",
                settingsErrorId,
                *secondRunEvents,
                RecoveryApiFixture.input(5, run = thirdRunId),
                outputErrorWire(
                    settingsErrorId,
                    6,
                    "No model provider is available for this run",
                    run = thirdRunId,
                ),
            )
            assertScrolledTextDisplayed("No model provider is available for this run")
            assertTextsAbsent("Loading recovery options…", "Retry")
            assertScrolledTextDisplayed("Open Subscriptions").performClick()
            compose.runOnIdle { assertEquals(listOf(false), modelAccountsOpens) }
        }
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
            compose.setOkouContent {
                ConversationCompletionRow(completedAtMillis = completedAt, phraseSeed = 0)
            }
            text("18:30", substring = true).assertIsDisplayed()
            compose.runOnIdle {
                TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
                context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
            }
            waitExists(hasText("10:30", substring = true), 3_000)
            compose.runOnIdle { Settings.System.putString(context.contentResolver, setting, "12") }
            waitExists(hasText("AM", substring = true), 3_000)
        } finally {
            Settings.System.putString(context.contentResolver, setting, previousHourCycle)
            TimeZone.setDefault(previousZone)
        }
    }

    @Test
    fun completionEndsEightDpUnderItsFinishMark() {
        compose.setOkouContent { ConversationCompletionRow(null, phraseSeed = 0) }
        val mark = tag("conversation_finish_mark").bounds()
        val footer = tag(ConversationCompletionKey).bounds()
        assertEquals(8.dp, footer.bottom - mark.bottom)
    }

    @Test
    fun finishRowLeadsWithItsPhraseOnTheReplyTextEdgeAtBothWidths() {
        val compact = mutableStateOf(false)
        setScaledContent({ if (compact.value) 2f else 1f }) {
            ConversationCompletionRow(
                modifier = Modifier.width(if (compact.value) 160.dp else 350.dp),
                completedAtMillis = 1_796_144_100_000L,
                phraseSeed = 0,
            )
        }
        val footer = tag(ConversationCompletionKey)
        val mark = tag("conversation_finish_mark")
        for (isCompact in listOf(false, true)) {
            compose.runOnIdle { compact.value = isCompact }
            val markBounds = mark.assertHasNoClickAction().bounds()
            val row = footer.bounds()
            assertApproxDp(8.dp, row.bottom - markBounds.bottom)
            // iOS `ConversationDivider`: the label leads on the reply's text edge.
            assertApproxDp(row.left + ReplyBodyInset, markBounds.left)
        }
    }

    @Test
    fun completionMarkIsMutedButReadableInLightAndDarkThemes() {
        val dark = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = dark.value) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    ConversationCompletionRow(
                        completedAtMillis = 1_796_144_100_000L,
                        phraseSeed = 0,
                    )
                }
            }
        }
        val mark = tag("conversation_finish_mark")
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            // Muted-foreground at 80 %, the lightest step that keeps 4.5:1 on the page.
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = isDark)
            val expected = colors.onSurfaceVariant.copy(alpha = 0.8f).compositeOver(colors.surface)
            val pixels = mark.captureToImage().toPixelMap()
            assertTrue(
                "dark=$isDark completion mark uses OnSurfaceVariant at 80 %",
                pixels.containsColor(expected, tolerance = 2f / 255f),
            )
            assertFalse(
                "dark=$isDark completion mark does not use full OnSurfaceVariant",
                pixels.containsColor(colors.onSurfaceVariant),
            )
        }
    }
}
