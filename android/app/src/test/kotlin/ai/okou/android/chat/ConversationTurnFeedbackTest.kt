package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.RecoveryApiFixture as RecoveryApi
import ai.okou.android.chat.HistoryMessage as Message
import ai.okou.android.chat.HistoryRole as Role
import ai.okou.android.chat.ReplyPhase as Phase
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.settings.*
import android.content.*
import android.content.res.Configuration
import android.os.LocaleList
import android.provider.Settings
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.*
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.time.Instant
import java.util.TimeZone
import java.util.UUID
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ConversationTurnFeedbackTest : ActivityComposeFixture() {
    private fun setScaledContent(fontScale: () -> Float, content: @Composable () -> Unit) =
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale())
            CompositionLocalProvider(LocalDensity provides density) { OkouTheme(content = content) }
        }

    @Composable
    private fun MessageRows(messages: List<Message>) = Column {
        for (entry in conversationTurns(messages, emptySet()).messages) key(entry.key) {
            ConversationMessageRow(entry)
        }
    }

    private fun assistantText(id: String, text: String) = testReply(text, id = id, runId = "run")

    private fun outputErrorWire(id: String, seq: Long, error: String, run: String = HISTORY_RUN) =
        historyEventWire(
            id,
            seq,
            type = "output.error",
            payload = """{"error":"$error"}""",
            run = run,
        )

    private fun assertScrolledTextDisplayed(label: String) = text(label).scrollAndAssertDisplayed()

    private fun RecoveryUiHarness.awaitReady(
        description: String,
        failureId: String,
        requireComposerLoaded: Boolean = false,
    ) =
        waitIdle(description) {
            recovery.uiState.value.phase == ChatReadPhase.Ready &&
                recovery.uiState.value.data?.selection?.failureId == failureId &&
                (!requireComposerLoaded ||
                    composer.uiState.value.persistence != ComposerPersistence.Loading)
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
        onOpenModelAccounts: () -> Unit = {},
    ) {
        val historyState = harness.history.uiState.collectAsStateWithLifecycle().value
        val turns =
            historyState.transcript
                ?.let { conversationTurns(it.messages, emptySet()).messages }
                .orEmpty()
        Column(Modifier.verticalScroll(rememberScrollState())) {
            for (entry in turns) key(entry.key) {
                ConversationMessageRow(entry) { failure ->
                    AssistantRecoveryPanel(
                        harness.recovery,
                        harness.composer.uiState.collectAsStateWithLifecycle(),
                        harness.composerLink,
                        harness.target,
                        failure = failure,
                        onOpenModelAccounts = onOpenModelAccounts,
                    )
                }
            }
        }
    }

    @Test
    fun historicalFailureShowsReasonAndGuidanceWithoutRecoveryNetworkReads() {
        fun history(wire: String): Message =
            projectEvents(HistoryEvent.decode(wire)).messages.single()
        fun failure(reason: String) = history(RecoveryApi.failure(reason))
        val legacy = history(outputErrorWire("legacy", 1, "Legacy error"))
        val displayed = mutableStateOf(listOf(legacy))
        fun show(vararg messages: Message): Unit = onIdle { displayed.value = messages.toList() }
        compose.setOkouContent { MessageRows(displayed.value) }
        val header = tag("conversation_reply_header")
        val avatar = tag("conversation_reply_avatar")
        val card = tag("conversation_failure_card")
        val summary = tag("conversation_reply_summary")
        val legacyTop = card.bounds().top
        text("Legacy error").assertExists()
        summary.assertDoesNotExist()
        show(legacy, failure("provider_request_timeout"))
        assertMissing("Legacy error")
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
        assertMissing("Legacy diagnostic", "Continue", "Try again")
        partialText("Bad request").assertDoesNotExist()
        show(history(historyEventWire(type = "run.cancelled", payload = "null")))
        header.assertExists()
        val stopped = tag("conversation_stopped").displayedBounds()
        assertMissing(card, summary)
        assertEquals(8.dp, stopped.top - header.bounds().bottom)
        // The paused card starts on the avatar's edge, not on the reply text's.
        assertEquals(header.bounds().left, stopped.left)
    }

    @Test
    fun terminalExpressionsAreTheSameWithOrWithoutAReplyBody() {
        val reply = assistantText("reply", "The reply so far")
        val completed =
            Message("complete", "run", Role.Assistant, emptyList(), status = "run.completed")
        val failed = completed.copy(id = "failed", role = Role.System, status = "run.failed")
        val stopped = completed.copy(id = "stopped", status = "run.cancelled")
        val messages = mutableStateOf(listOf(reply, completed))
        compose.setOkouContent { MessageRows(messages.value) }
        val avatar = tag("conversation_reply_avatar")
        val header = tag("conversation_reply_header")
        val bounds = avatar.bounds()
        val headerBounds = header.bounds()
        val idle = avatar.captureToImage().asAndroidBitmap()
        fun show(vararg rows: Message) {
            onIdle { messages.value = rows.toList() }
            assertEquals(bounds, avatar.bounds())
            assertEquals(headerBounds, header.bounds())
            // The avatar names the speaker for TalkBack; no visible name label sits beside it.
            avatar.assertContentDescriptionEquals(compose.activity.getString(UiR.string.app_name))
            text(compose.activity.getString(UiR.string.app_name)).assertDoesNotExist()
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
        setScaledContent({ fontScale.value }) {
            Box(Modifier.width(width.value)) {
                AssistantFailureCard("usage_limit") { RecoveryInformation(data) }
            }
        }
        val label = unmergedText("Model account")
        val value = unmergedText(account)
        val nextLabel = unmergedText("Resets available")
        val regularLabel = label.bounds()
        val regularValue = value.bounds()
        assertEquals(12.dp, regularValue.left - regularLabel.right)
        // iOS `OkouValueRow`: the label and its value share one vertical centre.
        val expected = (regularLabel.top + regularLabel.bottom).value / 2f
        assertEquals(expected, (regularValue.top + regularValue.bottom).value / 2f, 1f)
        assertEquals(8.dp, nextLabel.bounds().top - maxOf(regularLabel.bottom, regularValue.bottom))
        fun assertStacked() {
            val stackedLabel = label.bounds()
            val stackedValue = value.bounds()
            assertEquals(2.dp, stackedValue.top - stackedLabel.bottom)
            assertEquals(stackedLabel.left, stackedValue.left)
            assertEquals(8.dp, nextLabel.bounds().top - stackedValue.bottom)
        }
        for ((nextWidth, nextScale) in listOf(311.dp to 1f, 312.dp to 1.31f)) {
            onIdle {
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
        fun show(phase: Phase, duration: Long? = null, steps: Int = 0): Unit = onIdle {
            entry.value =
                ConversationMessage(
                    listOf(reply),
                    work = earlier.take(steps),
                    summary = ReplySummary(phase, 0L.takeIf { duration != null }, duration),
                )
        }
        compose.setOkouContent {
            val configurationOverride = LocalConfiguration provides configuration
            CompositionLocalProvider(configurationOverride, LocalResources provides resources) {
                ConversationMessageRow(entry.value)
            }
        }
        val summary = tag("conversation_reply_summary")
        for (phase in listOf(Phase.Replying, Phase.Unknown)) {
            show(phase)
            // Without a time or a step there is nothing to say beside the avatar.
            summary.assertDoesNotExist()
        }
        for (phase in listOf(Phase.Completed, Phase.Failed, Phase.Stopped, Phase.Continued)) {
            show(phase)
            summary.assertDoesNotExist()
        }
        show(Phase.Completed, duration = 46_000)
        text("共工作 46 秒").assertExists()
        summary.assertHasNoClickAction()
        show(Phase.Completed, steps = 1)
        text("1 个步骤").assertExists()
        val earlierReply = tag("message_first")
        earlierReply.assertDoesNotExist()
        summary.clickAndExpect { assertExists(earlierReply, tag("message_latest")) }
        summary.clickAndExpect { earlierReply.assertDoesNotExist() }
        show(Phase.Completed, duration = 83_500, steps = 2)
        text("共工作 1 分钟 · 2 个步骤").assertExists()
    }

    @Test
    fun summaryExtendsIntoTheGutterAndActivatesOnRelease() {
        var toggles = 0
        compose.setOkouContent {
            LazyColumn(Modifier.width(240.dp).padding(horizontal = 24.dp)) {
                item {
                    ConversationReplySummary(ReplySummary(Phase.Completed, null, null), 2, false) {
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
        onIdle { assertEquals(0, toggles) }
        summary.performTouchInput { cancel() }
        onIdle { assertEquals(0, toggles) }
        summary.performTouchInput {
            down(Offset(2f, centerY))
            up()
        }
        onIdle { assertEquals(1, toggles) }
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
        onIdle {
            val outer = checkNotNull(outerBounds)
            val surface = checkNotNull(surfaceBounds)
            val sideGap = with(compose.density) { FeedbackSideInset.roundToPx().toFloat() }
            val bottomGap = with(compose.density) { 4.dp.roundToPx().toFloat() }
            val expected =
                Rect(
                    outer.left + sideGap,
                    outer.top,
                    outer.right - sideGap,
                    outer.bottom - bottomGap,
                )
            assertEquals(expected, surface)
        }
    }

    @Test
    fun settingsFailureCardsShowOpenModelAccountsOnlyForLatestFailure() {
        compose.withRecoveryUiHarness(
            prefix = "recovery-panel",
            selectedModel = "gemini-4-neon",
            autoOpen = true,
            setup = { remote ->
                remote.set(RecoveryApi.input(1), RecoveryApi.failure("reconnect_required", seq = 2))
            },
        ) { harness ->
            val renderedFailureId = mutableStateOf(RecoveryApi.FAILURE)
            val renderedReason = mutableStateOf("reconnect_required")
            var opens = 0
            compose.setOkouContent {
                AssistantRecoveryPanel(
                    harness.recovery,
                    harness.composer.uiState.collectAsStateWithLifecycle(),
                    harness.composerLink,
                    harness.target,
                    failure =
                        Message(
                            id = renderedFailureId.value,
                            runId = HISTORY_RUN,
                            role = Role.System,
                            blocks = emptyList(),
                            status = "run.failed",
                            failureReason = renderedReason.value,
                        ),
                    onOpenModelAccounts = { opens++ },
                )
            }
            compose.waitUntil("Recovery selection settled", 10_000) {
                onIdle {
                    harness.recovery.uiState.value.selection?.failureId == RecoveryApi.FAILURE
                }
            }
            for (reason in
                listOf(
                    "reconnect_required",
                    "invalid_credentials",
                    "invalid_api_key",
                    "provider_insufficient_credits",
                )) {
                onIdle { renderedReason.value = reason }
                val cta = text("Open Subscriptions").assertIsDisplayed()
                if (reason != "provider_insufficient_credits")
                    text("Reconnect or update your account in Subscriptions, then try again.")
                        .assertIsDisplayed()
                assertMissing(
                    "Loading recovery options…",
                    "Continue",
                    "Try again",
                    "Reset usage and continue",
                )
                cta.performClick()
            }
            onIdle { assertEquals(4, opens) }
            onIdle {
                renderedReason.value = "reconnect_required"
                renderedFailureId.value = "historical-failure-id"
            }
            assertDisplayedWithout(text("Reconnect your model account"), text("Open Subscriptions"))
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
                beforeCleanup = { onIdle { activeHarness.value = null } },
                setup = { remote ->
                    remote.provider = providerName
                    remote.set(RecoveryApi.input(1), outputErrorWire(outputFailureId, 2, errorText))
                },
            ) { harness ->
                onIdle {
                    harness.open()
                    activeHarness.value = harness
                }
                val description = "Subscription recovery ready for $providerName"
                harness.awaitReady(description, outputFailureId, requireComposerLoaded = true)
                onIdle { harness.composer.edit(harness.target, "Preserve draft") }
                assertScrolledTextDisplayed(errorText)
                val continueButton = assertScrolledTextDisplayed("Try again").assertIsEnabled()
                assertMissing("Reset usage and continue", "Open Subscriptions", "Continue")
                continueButton.performClick()
                waitIdle("Continuation sent for $providerName") { harness.remote.inputs.size == 1 }
                assertEquals("continue", harness.remote.inputs.single().str("prompt"))
                onIdle {
                    val actualText = harness.composer.uiState.value.entry(harness.target).text
                    assertEquals("Preserve draft", actualText)
                }
            }
        }
    }

    @Test
    fun standaloneOutputErrorPreservesNonRecoverableCardsAndSupportsSettingsRecovery() {
        val builtInFailureId = UUID.randomUUID().toString()
        val builtInEvents =
            arrayOf(
                RecoveryApi.input(1),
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
            var modelAccountsOpens = 0
            compose.setOkouContent { RecoveryTranscript(harness) { modelAccountsOpens++ } }
            harness.awaitReady("Built-in output.error settled", builtInFailureId)
            text("Built-in legacy error").assertIsDisplayed()
            assertMissing(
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
                    RecoveryApi.input(3, run = secondRunId),
                    RecoveryApi.failure("provider_request_timeout", 4, runFailedId, secondRunId),
                )
            harness.invalidateAndAwait("Newer run.failed settled", runFailedId, *secondRunEvents)
            assertScrolledTextDisplayed("Built-in legacy error")
            assertScrolledTextDisplayed("The model response timed out")
            assertScrolledTextDisplayed("Try again").assertIsEnabled()
            text("Continue").assertDoesNotExist()
            // Latest standalone output.error classified as FailureKind.Settings surfaces
            // Open Subscriptions alongside the legacy error text.
            val thirdRunId = UUID.randomUUID().toString()
            val settingsErrorId = UUID.randomUUID().toString()
            harness.invalidateAndAwait(
                "Settings output.error settled",
                settingsErrorId,
                *secondRunEvents,
                RecoveryApi.input(5, run = thirdRunId),
                outputErrorWire(
                    settingsErrorId,
                    6,
                    "No model provider is available for this run",
                    run = thirdRunId,
                ),
            )
            assertScrolledTextDisplayed("No model provider is available for this run")
            assertMissing("Loading recovery options…", "Retry")
            assertScrolledTextDisplayed("Open Subscriptions").performClick()
            onIdle { assertEquals(1, modelAccountsOpens) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun claudeModelLimitDisplaysMatchingRenewalTimeFactAndOmitsUnmatchedOrAmbiguousTimes() {
        val opusReset = "2099-12-25T12:00:00Z"
        val sonnetReset = "2099-12-27T18:30:00Z"
        val weekReset = "2099-12-30T06:00:00Z"
        val locale = compose.activity.resources.configuration.locales[0]
        fun expectedDate(iso: String) =
            formatShortDateTime(
                compose.activity,
                locale,
                checkNotNull(parseQuotaResetAt(iso)).toEpochMilliseconds(),
            )
        val expectedOpus = expectedDate(opusReset)
        val expectedSonnet = expectedDate(sonnetReset)
        val expectedWeek = expectedDate(weekReset)
        assertNotEquals(expectedOpus, expectedSonnet)
        assertNotEquals(expectedOpus, expectedWeek)

        fun modelWindow(key: String, label: String, resetAt: String?): String {
            val reset = resetAt?.let { "\"$it\"" } ?: "null"
            return """{"key":"$key","label":"$label","usedPercent":100,"remainingPercent":0,"resetAt":$reset,"windowSeconds":604800}"""
        }

        fun claudeSubscriptions(weeklyReset: String?, vararg models: String): String {
            val weekly =
                weeklyReset?.let {
                    """{"usedPercent":100,"remainingPercent":0,"resetAt":"$it","windowSeconds":604800}"""
                } ?: "null"
            val list = models.joinToString(",", "[", "]")
            return """{"subscriptions":[{"id":"claude-active","type":"claude-code-oauth-token","framework":"claude-code","isActive":true,"createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","accountEmail":"claude@example.test","needsReconnect":false,"lastRefreshErrorCode":null,"subscriptionUsage":{"fiveHour":null,"weekly":$weekly,"modelWindows":$list}}]}"""
        }

        val activeHarness = mutableStateOf<RecoveryUiHarness?>(null)
        compose.setOkouContent { activeHarness.value?.let { RecoveryTranscript(it) } }
        val firstFailureId = UUID.randomUUID().toString()
        val firstRunId = UUID.randomUUID().toString()
        val firstEvents =
            arrayOf(
                RecoveryApi.input(1, run = firstRunId),
                outputErrorWire(firstFailureId, 2, "You’ve hit your Opus limit", run = firstRunId),
            )
        compose.withRecoveryUiHarness(
            prefix = "claude-model-reset",
            selectedModel = "claude-opus-4-5",
            beforeCleanup = { onIdle { activeHarness.value = null } },
            setup = { remote ->
                remote.provider = "claude-code-oauth-token"
                remote.model = "claude-opus-4-5"
                remote.subscriptions =
                    claudeSubscriptions(
                        null,
                        modelWindow("sonnet", "Sonnet", sonnetReset),
                        modelWindow("opus", "Opus", opusReset),
                    )
                remote.set(*firstEvents)
            },
        ) { harness ->
            onIdle {
                harness.open()
                activeHarness.value = harness
            }
            harness.awaitReady("Claude Opus recovery ready", firstFailureId)
            node(hasText("Usage resets") and hasText(expectedOpus)).scrollAndAssertDisplayed()
            assertMissing(expectedSonnet, expectedWeek, "Reset usage and continue")

            var events = firstEvents
            var nextSeq = 3L
            fun advanceTo(description: String, error: String, subscriptions: String) {
                harness.remote.subscriptions = subscriptions
                val runId = UUID.randomUUID().toString()
                val failureId = UUID.randomUUID().toString()
                events =
                    arrayOf(
                        *events,
                        RecoveryApi.input(nextSeq, run = runId),
                        outputErrorWire(failureId, nextSeq + 1, error, run = runId),
                    )
                nextSeq += 2L
                harness.invalidateAndAwait(description, failureId, *events)
            }

            advanceTo(
                "Claude Sonnet recovery ready",
                "You’ve hit your Sonnet limit",
                claudeSubscriptions(
                    weekReset,
                    modelWindow("sonnet", "Sonnet", sonnetReset),
                    modelWindow("opus", "Opus", opusReset),
                ),
            )
            node(hasText("Usage resets") and hasText(expectedSonnet)).scrollAndAssertDisplayed()
            assertMissing(expectedOpus, expectedWeek)

            advanceTo(
                "Claude missing match ready",
                "You’ve hit your Opus limit",
                claudeSubscriptions(weekReset, modelWindow("sonnet", "Sonnet", sonnetReset)),
            )
            assertMissing("Usage resets", expectedOpus, expectedSonnet, expectedWeek)

            advanceTo(
                "Claude missing time ready",
                "You’ve hit your Opus limit",
                claudeSubscriptions(
                    weekReset,
                    modelWindow("opus", "Opus", null),
                    modelWindow("sonnet", "Sonnet", sonnetReset),
                ),
            )
            assertMissing("Usage resets", expectedOpus, expectedSonnet, expectedWeek)

            advanceTo(
                "Claude ambiguous message ready",
                "Claude usage limit reached for Opus and Sonnet",
                claudeSubscriptions(
                    weekReset,
                    modelWindow("opus", "Opus", opusReset),
                    modelWindow("sonnet", "Sonnet", sonnetReset),
                ),
            )
            assertMissing("Usage resets", expectedOpus, expectedSonnet, expectedWeek)
        }
    }

    @Test
    fun completionTimeRefreshesOnTimeZoneAndHourCycleChanges() {
        val completedAt = Instant.parse("2026-02-02T18:30:00Z").toEpochMilli()
        checkTimestampRefresh(compose.activity.applicationContext) {
            compose.setOkouContent {
                ConversationCompletionRow(completedAtMillis = completedAt, phraseSeed = 0)
            }
        }
    }

    @Test
    fun completionEndsEightDpUnderItsFinishMark() {
        compose.setOkouContent { ConversationCompletionRow(null, phraseSeed = 0) }
        val mark = tag("conversation_finish_mark").bounds()
        assertEquals(8.dp, tag(ConversationCompletionKey).bounds().bottom - mark.bottom)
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
            onIdle { compact.value = isCompact }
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
            onIdle { dark.value = isDark }
            // Muted-foreground at 80 %, the lightest step that keeps 4.5:1 on the page.
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = isDark)
            val expected = colors.onSurfaceVariant.copy(alpha = 0.8f).compositeOver(colors.surface)
            val pixels = mark.pixels()
            val diagnostic = "dark=$isDark completion mark uses OnSurfaceVariant at 80 %"
            assertTrue(diagnostic, pixels.containsColor(expected, tolerance = 2f / 255f))
            val message = "dark=$isDark completion mark does not use full OnSurfaceVariant"
            assertFalse(message, pixels.containsColor(colors.onSurfaceVariant))
        }
    }
}

internal fun ComposeRuleFixture.checkTimestampRefresh(context: Context, mount: () -> Unit) {
    val setting = Settings.System.TIME_12_24
    val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
    val previousZone = TimeZone.getDefault()
    try {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Settings.System.putString(context.contentResolver, setting, "24")
        mount()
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
