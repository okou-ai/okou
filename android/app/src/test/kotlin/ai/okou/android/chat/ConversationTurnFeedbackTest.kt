package ai.okou.android.chat

import ai.okou.android.CHAT_DATE
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.HISTORY_RUN
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.RecoveryApiFixture
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.SendRequest
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.historyEventWire
import ai.okou.android.resolvePalette
import ai.okou.android.showFeedbackFailure
import android.content.res.Configuration
import android.os.LocaleList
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
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import java.nio.file.Files
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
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
class ConversationTurnFeedbackTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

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
        val legacy =
            history(
                historyEventWire(
                    "legacy",
                    1,
                    type = "output.error",
                    payload = """{"error":"Legacy error"}""",
                ),
            )
        val displayed = mutableStateOf(listOf(legacy))
        fun show(vararg messages: HistoryMessage) {
            compose.runOnIdle { displayed.value = messages.toList() }
        }
        compose.setContent {
            OkouTheme {
                Column {
                    for (entry in conversationTurns(displayed.value, emptySet()).messages) {
                        key(entry.key) { ConversationMessageRow(entry) }
                    }
                }
            }
        }
        val header = compose.onNodeWithTag("conversation_reply_header")
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        val card = compose.onNodeWithTag("conversation_failure_card")
        val summary = compose.onNodeWithTag("conversation_reply_summary")
        val legacyTop = card.getUnclippedBoundsInRoot().top
        compose.onNodeWithText("Legacy error").assertExists()
        summary.assertDoesNotExist()

        show(legacy, failure("provider_request_timeout"))
        compose.onNodeWithText("Legacy error").assertDoesNotExist()
        assertEquals(legacyTop, card.getUnclippedBoundsInRoot().top)
        val headerBounds = header.getUnclippedBoundsInRoot()
        val avatarBounds = avatar.getUnclippedBoundsInRoot()
        assertEquals(48.dp, headerBounds.bottom - headerBounds.top)
        assertEquals(32.dp, avatarBounds.right - avatarBounds.left)
        assertEquals(
            8.dp,
            card.getUnclippedBoundsInRoot().top - header.getUnclippedBoundsInRoot().bottom,
        )
        compose.onNodeWithText("The model response timed out").assertExists()
        compose
            .onNodeWithText("Try again in a moment, or choose another model to keep working.")
            .assertExists()

        show(failure("future_reason"))
        compose.onNodeWithText("This run couldn’t finish").assertExists()
        compose.onNodeWithText("Open the chat on the Okou website for details.").assertExists()

        show(failure("provider_image_too_large"))
        compose.onNodeWithText("Image is too large").assertExists()
        compose.onNodeWithText("Remove the image or replace it with a smaller one.").assertExists()

        show(failure("guest_memory_oom_killed"))
        compose.onNodeWithText("This run ran out of memory").assertExists()
        compose.onNodeWithText("The content generated so far is still available.").assertExists()

        show(failure("safety_policy_refusal"))
        compose.onNodeWithText("Revise your request before sending it again.").assertExists()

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
        compose.onNodeWithText("Revise your request before sending it again.").assertExists()
        compose.onNodeWithText("Legacy diagnostic").assertDoesNotExist()
        compose.onNodeWithText("Bad request", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Continue").assertDoesNotExist()

        show(failure("firewall_auth_failed"))
        compose.onNodeWithText("This run couldn’t finish").assertExists()

        show(history(historyEventWire(type = "run.cancelled", payload = "null")))
        header.assertExists()
        compose.onNodeWithText("Stopped").assertExists()
        card.assertDoesNotExist()
        summary.assertDoesNotExist()
        val stopped = compose.onNodeWithTag("conversation_stopped").getUnclippedBoundsInRoot()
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
        compose.setContent {
            OkouTheme {
                Column {
                    for (entry in conversationTurns(messages.value, emptySet()).messages) {
                        key(entry.key) { ConversationMessageRow(entry) }
                    }
                }
            }
        }
        val avatar = compose.onNodeWithTag("conversation_reply_avatar")
        val header = compose.onNodeWithTag("conversation_reply_header")
        val bounds = avatar.getUnclippedBoundsInRoot()
        val headerBounds = header.getUnclippedBoundsInRoot()
        val idle = avatar.captureToImage().asAndroidBitmap()
        fun show(vararg rows: HistoryMessage) {
            compose.runOnIdle { messages.value = rows.toList() }
            assertEquals(bounds, avatar.getUnclippedBoundsInRoot())
            assertEquals(headerBounds, header.getUnclippedBoundsInRoot())
            compose.onNodeWithText(compose.activity.getString(R.string.app_name)).assertExists()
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
                    RecoverySubscriptionsSubscriptionsItem(
                        id = "account",
                        type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                        framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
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
            val density = Density(LocalDensity.current.density, fontScale.value)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme {
                    Box(Modifier.width(width.value)) {
                        AssistantFailureCard("usage_limit") { RecoveryInformation(data) }
                    }
                }
            }
        }
        val label = compose.onNodeWithText("Model account")
        val value = compose.onNodeWithText(account)
        val nextLabel = compose.onNodeWithText("Resets available")
        val regularLabel = label.getUnclippedBoundsInRoot()
        val regularValue = value.getUnclippedBoundsInRoot()
        assertEquals(8.dp, regularValue.left - regularLabel.right)
        assertEquals(regularLabel.top, regularValue.top)
        val regularBottom = maxOf(regularLabel.bottom, regularValue.bottom)
        assertEquals(4.dp, nextLabel.getUnclippedBoundsInRoot().top - regularBottom)

        fun assertStacked() {
            val stackedLabel = label.getUnclippedBoundsInRoot()
            val stackedValue = value.getUnclippedBoundsInRoot()
            assertEquals(4.dp, stackedValue.top - stackedLabel.bottom)
            assertEquals(stackedLabel.left, stackedValue.left)
            assertEquals(8.dp, nextLabel.getUnclippedBoundsInRoot().top - stackedValue.bottom)
        }

        compose.runOnIdle {
            width.value = 311.dp
            fontScale.value = 1f
        }
        assertStacked()

        compose.runOnIdle {
            width.value = 312.dp
            fontScale.value = 1.31f
        }
        assertStacked()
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
                        reply,
                        earlier.take(steps),
                        summary = ReplySummary(phase, 0L.takeIf { duration != null }, duration),
                    )
            }
        }
        compose.setContent {
            CompositionLocalProvider(
                LocalConfiguration provides configuration,
                LocalResources provides resources,
            ) {
                OkouTheme { ConversationMessageRow(entry.value) }
            }
        }

        val summary = compose.onNodeWithTag("conversation_reply_summary")
        for (phase in listOf(ReplyPhase.Replying, ReplyPhase.Unknown)) {
            show(phase)
            compose.onNodeWithText("正在工作").assertExists()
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
            compose.onNodeWithText("已完成").assertExists()
            summary.assertHasNoClickAction()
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
        compose.onNodeWithText("共工作 1 分钟 24 秒 · 2 个步骤").assertExists()
    }

    @Test
    fun summaryExtendsIntoTheGutterAndActivatesOnRelease() {
        var toggles = 0
        compose.setContent {
            OkouTheme {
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
        }

        val summary = compose.onNodeWithTag("conversation_reply_summary")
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
        compose.setContent {
            OkouTheme { ConversationCompletionRow(null, onFollowup = {}) }
        }
        val mark = compose.onNodeWithTag("conversation_finish_mark").getUnclippedBoundsInRoot()
        val footer = compose.onNodeWithTag(ConversationCompletionKey).getUnclippedBoundsInRoot()
        assertEquals(8.dp, footer.bottom - mark.bottom)
        compose.onNodeWithTag("conversation_finish_time").assertDoesNotExist()
        compose.onNodeWithTag("conversation_followup").assertDoesNotExist()
    }

    @Test
    fun finishRowCentersTheMarkAndCompletionTimeTogetherAtBothWidths() {
        val compact = mutableStateOf(false)
        compose.setContent {
            OkouTheme {
                val density = Density(LocalDensity.current.density, if (compact.value) 2f else 1f)
                CompositionLocalProvider(LocalDensity provides density) {
                    ConversationCompletionRow(
                        followup = null,
                        modifier = Modifier.width(if (compact.value) 160.dp else 350.dp),
                        completedAtMillis = 1_796_144_100_000L,
                        onFollowup = null,
                    )
                }
            }
        }
        val row = compose.onNodeWithTag("conversation_finish_row")
        val footer = compose.onNodeWithTag(ConversationCompletionKey)
        val mark = compose.onNodeWithTag("conversation_finish_mark")
        val timestamp = compose.onNodeWithTag("conversation_finish_time").assertHasNoClickAction()
        for (isCompact in listOf(false, true)) {
            compose.runOnIdle { compact.value = isCompact }
            val rowBounds = row.getUnclippedBoundsInRoot()
            val markBounds = mark.getUnclippedBoundsInRoot()
            val timeBounds = timestamp.getUnclippedBoundsInRoot()
            val footerBottom = footer.getUnclippedBoundsInRoot().bottom
            assertEquals(
                8f,
                (footerBottom - maxOf(markBounds.bottom, timeBounds.bottom)).value,
                1f,
            )
            assertTrue(timeBounds.left > markBounds.right)
            val rowCenter = (rowBounds.left + rowBounds.right) / 2
            val groupCenter = (markBounds.left + timeBounds.right) / 2
            assertEquals(rowCenter.value, groupCenter.value, 1f)
            val markCenterY = (markBounds.top + markBounds.bottom) / 2
            val timeCenterY = (timeBounds.top + timeBounds.bottom) / 2
            assertEquals(markCenterY.value, timeCenterY.value, 1f)
        }
    }

    @Test
    fun suggestionChipKeepsItsMinimumHeightAndPadsWrappedAndScaledText() {
        val prompt = mutableStateOf("Review release")
        val fontScale = mutableStateOf(1f)
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale.value)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme {
                    ConversationCompletionRow(
                        ConversationFollowup(prompt.value, ConversationFollowupKind.Talk),
                        Modifier.width(350.dp),
                        onFollowup = {},
                    )
                }
            }
        }

        val footer = compose.onNodeWithTag(ConversationCompletionKey)
        val chip = compose.onNodeWithTag("conversation_followup")
        val finish = compose.onNodeWithTag("conversation_finish_row")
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
                val finishBottom = finish.getUnclippedBoundsInRoot().bottom
                val footerBottom = footer.getUnclippedBoundsInRoot().bottom
                assertEquals(24f, (visibleChip.top - finishBottom).value, 1f)
                assertEquals(8f, (footerBottom - visibleChip.bottom).value, 1f)
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText(label, useUnmergedTree = true).performSemanticsAction(
                    SemanticsActions.GetTextLayoutResult,
                ) {
                    assertTrue(it(layouts))
                }
                val layout = layouts.single()
                assertEquals(lines, layout.lineCount)
                assertFalse(layout.didOverflowHeight)
                val textHeight = with(layout.layoutInput.density) { layout.size.height.toDp() }
                val visibleHeight = visibleChip.bottom - visibleChip.top
                assertEquals(maxOf(32.dp, textHeight + 8.dp).value, visibleHeight.value, 1f)
            }
        }
    }

    @Test
    fun anEllipsizedSuggestionStillProvidesItsFullTextAndAction() {
        val prompt =
            "Summarize the release notes, include the deployment dates and flag follow-up tasks."
        val followup = ConversationFollowup(prompt, ConversationFollowupKind.Talk)
        var selected: String? = null
        compose.setContent {
            OkouTheme {
                ConversationCompletionRow(followup, Modifier.width(160.dp)) {
                    selected = it
                }
            }
        }

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(prompt, useUnmergedTree = true).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals(2, layout.lineCount)
        assertTrue(layout.isLineEllipsized(1))
        compose.onNode(hasText(prompt) and hasClickAction()).performClick()
        compose.runOnIdle { assertEquals(prompt, selected) }
    }

    @Test
    fun activeSummaryUsesOneLineAndExposesItsFullLabelAtLargeFontScale() {
        val summary = "Checking the release schedule, checklist, dependencies, and rollout notes"
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme { ConversationActivity(summary, Modifier.width(240.dp)) }
            }
        }

        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(summary).performSemanticsAction(
            SemanticsActions.GetTextLayoutResult,
        ) {
            assertTrue(it(layouts))
        }
        val layout = layouts.single()
        assertEquals(1, layout.lineCount)
        assertTrue(layout.isLineEllipsized(0))
        assertEquals(12.sp, layout.layoutInput.style.fontSize)
        assertEquals(16.sp, layout.layoutInput.style.lineHeight)
    }

    @Test
    fun snackbarCollisionBoundsFollowTheSurfaceInsideItsMargins() {
        val message = "Could not stop the task"
        var outerBounds: Rect? = null
        var surfaceBounds: Rect? = null
        compose.setContent {
            val host = remember { SnackbarHostState() }
            LaunchedEffect(host) { host.showFeedbackFailure(message) }
            OkouTheme {
                WorkspaceFeedbackHost(
                    host,
                    Modifier.width(240.dp)
                        .onGloballyPositioned { outerBounds = it.boundsInRoot() }
                        .padding(bottom = 4.dp),
                    surfaceModifier =
                        Modifier.onGloballyPositioned { surfaceBounds = it.boundsInRoot() },
                )
            }
        }

        compose.onNodeWithText(message).assertExists()
        compose.runOnIdle {
            val outer = checkNotNull(outerBounds)
            val surface = checkNotNull(surfaceBounds)
            val sideGap = with(compose.density) { 12.dp.roundToPx().toFloat() }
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
        val mark = compose.onNodeWithTag("conversation_finish_mark")
        for (isDark in listOf(false, true)) {
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = isDark)
            compose.runOnIdle { dark.value = isDark }
            val pixels = mark.captureToImage().toPixelMap()
            assertTrue(
                "dark=$isDark completion mark uses OnSurfaceVariant",
                pixels.containsColor(colors.onSurfaceVariant),
            )
            assertFalse(
                "dark=$isDark completion mark does not use full OnSurface",
                pixels.containsColor(colors.onSurface),
            )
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
        var testError: Throwable? = null
        try {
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
            val slot = compose.onNodeWithTag("stop_inline")
            for (isDark in listOf(false, true)) {
                val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = isDark)
                compose.runOnIdle {
                    dark.value = isDark
                    stopPending.value = false
                }
                compose
                    .onNodeWithContentDescription(stopLabel)
                    .assertHasClickAction()
                    .assertWidthIsEqualTo(48.dp)
                    .assertHeightIsEqualTo(48.dp)
                val enabledPixels = slot.captureToImage().toPixelMap()
                assertTrue(
                    "dark=$isDark enabled inline Stop uses OnSurfaceVariant",
                    enabledPixels.containsColor(colors.onSurfaceVariant),
                )
                assertFalse(
                    "dark=$isDark enabled inline Stop does not use full OnSurface",
                    enabledPixels.containsColor(colors.onSurface),
                )

                compose.runOnIdle { stopPending.value = true }
                compose.onNodeWithContentDescription(stopLabel).assertDoesNotExist()
                slot.assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
                assertFalse(
                    "dark=$isDark pending Stop has no visible glyph",
                    slot.captureToImage().toPixelMap().containsColor(colors.onSurfaceVariant),
                )
            }
        } catch (error: Throwable) {
            testError = error
            throw error
        } finally {
            var cleanupError: Throwable? = null
            fun cleanup(step: () -> Unit) {
                try {
                    step()
                } catch (error: Throwable) {
                    if (cleanupError == null) cleanupError = error
                    else cleanupError.addSuppressed(error)
                }
            }
            cleanup { viewModelStore.clear() }
            cleanup { scope.cancel() }
            cleanup { lease?.close() }
            cleanup { runBlocking { cacheStore.close() } }
            cleanup { cacheDir.deleteRecursively() }
            val primary = testError
            if (primary != null) {
                cleanupError?.let(primary::addSuppressed)
            } else {
                cleanupError?.let { throw it }
            }
        }
    }

    private fun PixelMap.containsColor(expected: Color): Boolean =
        (0 until height).any { y -> (0 until width).any { x -> this[x, y] == expected } }

    @Test
    fun settingsFailureCardsShowOpenModelAccountsOnlyForLatestFailure() {
        val cacheDir = Files.createTempDirectory("recovery-panel-cache").toFile()
        val journalDir = Files.createTempDirectory("recovery-panel-journal").toFile()
        val cacheStore = ChatCacheStore(compose.activity, cacheDir)
        val journalStore = ComposerJournalStore(compose.activity, journalDir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val owners = ViewModelStore()
        var lease: ChatCacheStore.Lease? = null
        var history: ConversationHistoryModel? = null
        var testError: Throwable? = null
        try {
            ChatListApiFixture().use { api ->
                val remote = RecoveryApiFixture(api)
                remote.set(
                    RecoveryApiFixture.input(1),
                    RecoveryApiFixture.failure("reconnect_required", seq = 2),
                )
                val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                val activeHistory =
                    ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                        .also { history = it }
                var controlsRef: RunControlsModel? = null
                var recoveryRef: AssistantRecoveryModel? = null
                val provider =
                    ViewModelProvider(
                        owners,
                        viewModelFactory {
                            initializer {
                                RunControlsModel(
                                    api.service,
                                    RunControlOwners(),
                                    api.identity,
                                    activeHistory,
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                AssistantRecoveryModel(
                                    api.service,
                                    activeHistory,
                                    checkNotNull(controlsRef),
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                ChatComposerModel(
                                    api.service,
                                    journalStore,
                                    api.identity,
                                    { true },
                                    {},
                                    {},
                                    checkNotNull(recoveryRef),
                                )
                            }
                        },
                    )
                controlsRef = provider[RunControlsModel::class.java]
                val recovery =
                    provider[AssistantRecoveryModel::class.java].also {
                        recoveryRef = it
                    }
                val composer = provider[ChatComposerModel::class.java]
                val thread =
                    Json.decodeFromString<ChatArchive>(
                            """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gemini-4-neon","serviceTier":null}]}""",
                        )
                        .chatThreads
                        .single()
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                val renderedFailureId = mutableStateOf(RecoveryApiFixture.FAILURE)
                val renderedReason = mutableStateOf("reconnect_required")
                val opens = mutableListOf<Boolean>()
                compose.runOnUiThread {
                    activeHistory.open(thread)
                    composer.open(target)
                }
                compose.setContent {
                    OkouTheme {
                        AssistantRecoveryPanel(
                            recovery,
                            composer,
                            target,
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
                }
                compose.waitUntil("Recovery selection settled", 10_000) {
                    compose.runOnIdle {
                        recovery.uiState.value.selection?.failureId == RecoveryApiFixture.FAILURE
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
                    val cta = compose.onNodeWithText("Open Model accounts").assertIsDisplayed()
                    if (reason != "provider_insufficient_credits")
                        compose
                            .onNodeWithText(
                                "Reconnect or update your account in Model accounts, then try again.",
                            )
                            .assertIsDisplayed()
                    compose.onNodeWithText("Loading recovery options…").assertDoesNotExist()
                    compose.onNodeWithText("Continue").assertDoesNotExist()
                    compose.onNodeWithText("Retry").assertDoesNotExist()
                    compose.onNodeWithText("Reset usage and continue").assertDoesNotExist()
                    cta.performClick()
                }
                compose.runOnIdle { assertEquals(listOf(false, false, false, false), opens) }

                compose.runOnIdle {
                    renderedReason.value = "reconnect_required"
                    renderedFailureId.value = "historical-failure-id"
                }
                compose.onNodeWithText("Reconnect your model account").assertIsDisplayed()
                compose.onNodeWithText("Open Model accounts").assertDoesNotExist()
            }
        } catch (error: Throwable) {
            testError = error
            throw error
        } finally {
            var cleanupError: Throwable? = null
            fun cleanup(step: () -> Unit) {
                try {
                    step()
                } catch (error: Throwable) {
                    if (cleanupError == null) cleanupError = error
                    else cleanupError.addSuppressed(error)
                }
            }
            cleanup { history?.close() }
            cleanup { owners.clear() }
            cleanup { scope.cancel() }
            cleanup { lease?.close() }
            cleanup { runBlocking { journalStore.close() } }
            cleanup { runBlocking { cacheStore.close() } }
            cleanup { cacheDir.deleteRecursively() }
            cleanup { journalDir.deleteRecursively() }
            val primary = testError
            if (primary != null) {
                cleanupError?.let(primary::addSuppressed)
            } else {
                cleanupError?.let { throw it }
            }
        }
    }

    @Test
    fun standaloneOutputErrorShowsSubscriptionContinueIdenticallyAcrossProviders() {
        class ProviderHarness(
            val history: ConversationHistoryModel,
            val recovery: AssistantRecoveryModel,
            val composer: ChatComposerModel,
            val target: ComposerTarget,
        )
        val activeHarness = mutableStateOf<ProviderHarness?>(null)
        compose.setContent {
            OkouTheme {
                val current = activeHarness.value
                if (current != null) {
                    val historyState = current.history.uiState.collectAsStateWithLifecycle().value
                    val turns =
                        historyState.transcript
                            ?.let { conversationTurns(it.messages, emptySet()).messages }
                            .orEmpty()
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        for (entry in turns) {
                            key(entry.key) {
                                ConversationMessageRow(entry) { failure ->
                                    AssistantRecoveryPanel(
                                        current.recovery,
                                        current.composer,
                                        current.target,
                                        failure = failure,
                                        onOpenModelAccounts = {},
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        for (providerName in
            listOf("antigravity", "codex-oauth-token", "claude-code-oauth-token")) {
            val cacheDir = Files.createTempDirectory("output-error-sub-cache").toFile()
            val journalDir = Files.createTempDirectory("output-error-sub-journal").toFile()
            val cacheStore = ChatCacheStore(compose.activity, cacheDir)
            val journalStore = ComposerJournalStore(compose.activity, journalDir)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            val owners = ViewModelStore()
            var lease: ChatCacheStore.Lease? = null
            var history: ConversationHistoryModel? = null
            var testError: Throwable? = null
            try {
                ChatListApiFixture().use { api ->
                    val remote = RecoveryApiFixture(api)
                    remote.provider = providerName
                    val outputFailureId = UUID.randomUUID().toString()
                    val errorText = "Subscription failure on $providerName"
                    remote.set(
                        RecoveryApiFixture.input(1),
                        historyEventWire(
                            outputFailureId,
                            2,
                            type = "output.error",
                            payload = """{"error":"$errorText"}""",
                        ),
                    )
                    val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                    val activeHistory =
                        ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                            .also { history = it }
                    var controlsRef: RunControlsModel? = null
                    var recoveryRef: AssistantRecoveryModel? = null
                    val provider =
                        ViewModelProvider(
                            owners,
                            viewModelFactory {
                                initializer {
                                    RunControlsModel(
                                        api.service,
                                        RunControlOwners(),
                                        api.identity,
                                        activeHistory,
                                        { true },
                                        {},
                                    )
                                }
                                initializer {
                                    AssistantRecoveryModel(
                                        api.service,
                                        activeHistory,
                                        checkNotNull(controlsRef),
                                        { true },
                                        {},
                                    )
                                }
                                initializer {
                                    ChatComposerModel(
                                        api.service,
                                        journalStore,
                                        api.identity,
                                        { true },
                                        {},
                                        {},
                                        checkNotNull(recoveryRef),
                                    )
                                }
                            },
                        )
                    controlsRef = provider[RunControlsModel::class.java]
                    val recovery =
                        provider[AssistantRecoveryModel::class.java].also { recoveryRef = it }
                    val composer = provider[ChatComposerModel::class.java]
                    val thread =
                        Json.decodeFromString<ChatArchive>(
                                """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":null}]}""",
                            )
                            .chatThreads
                            .single()
                    val target = ComposerTarget(threadId = CHAT_PERSONAL)
                    compose.runOnIdle {
                        activeHistory.open(thread)
                        composer.open(target)
                        activeHarness.value =
                            ProviderHarness(activeHistory, recovery, composer, target)
                    }
                    compose.waitUntil("Subscription recovery ready for $providerName", 10_000) {
                        compose.runOnIdle {
                            recovery.uiState.value.phase == ChatReadPhase.Ready &&
                                recovery.uiState.value.data?.selection?.failureId ==
                                    outputFailureId &&
                                composer.uiState.value.persistence != ComposerPersistence.Loading
                        }
                    }
                    compose.runOnIdle { composer.edit(target, "Preserve draft") }
                    compose.onNodeWithText(errorText).performScrollTo().assertIsDisplayed()
                    val continueButton =
                        compose
                            .onNodeWithText("Continue")
                            .performScrollTo()
                            .assertIsDisplayed()
                            .assertIsEnabled()
                    compose.onNodeWithText("Reset usage and continue").assertDoesNotExist()
                    compose.onNodeWithText("Open Model accounts").assertDoesNotExist()
                    compose.onNodeWithText("Retry").assertDoesNotExist()

                    continueButton.performClick()
                    compose.waitUntil("Continuation sent for $providerName", 10_000) {
                        compose.runOnIdle { remote.inputs.size == 1 }
                    }
                    assertEquals(
                        "continue",
                        remote.inputs.single().getValue("prompt").jsonPrimitive.content,
                    )
                    compose.runOnIdle {
                        assertEquals("Preserve draft", composer.uiState.value.entry(target).text)
                    }
                }
            } catch (error: Throwable) {
                testError = error
                throw error
            } finally {
                var cleanupError: Throwable? = null
                fun cleanup(step: () -> Unit) {
                    try {
                        step()
                    } catch (error: Throwable) {
                        if (cleanupError == null) cleanupError = error
                        else cleanupError.addSuppressed(error)
                    }
                }
                cleanup { compose.runOnIdle { activeHarness.value = null } }
                cleanup { history?.close() }
                cleanup { owners.clear() }
                cleanup { scope.cancel() }
                cleanup { lease?.close() }
                cleanup { runBlocking { journalStore.close() } }
                cleanup { runBlocking { cacheStore.close() } }
                cleanup { cacheDir.deleteRecursively() }
                cleanup { journalDir.deleteRecursively() }
                val primary = testError
                if (primary != null) {
                    cleanupError?.let(primary::addSuppressed)
                } else {
                    cleanupError?.let { throw it }
                }
            }
        }
    }

    @Test
    fun standaloneOutputErrorPreservesNonRecoverableCardsAndSupportsSettingsRecovery() {
        val cacheDir = Files.createTempDirectory("output-error-nonrec-cache").toFile()
        val journalDir = Files.createTempDirectory("output-error-nonrec-journal").toFile()
        val cacheStore = ChatCacheStore(compose.activity, cacheDir)
        val journalStore = ComposerJournalStore(compose.activity, journalDir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val owners = ViewModelStore()
        var lease: ChatCacheStore.Lease? = null
        var history: ConversationHistoryModel? = null
        var testError: Throwable? = null
        try {
            ChatListApiFixture().use { api ->
                val remote = RecoveryApiFixture(api)
                remote.provider = "built-in"
                val builtInFailureId = UUID.randomUUID().toString()
                remote.set(
                    RecoveryApiFixture.input(1),
                    historyEventWire(
                        builtInFailureId,
                        2,
                        type = "output.error",
                        payload = """{"error":"Built-in legacy error"}""",
                    ),
                )
                val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                val activeHistory =
                    ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                        .also { history = it }
                var controlsRef: RunControlsModel? = null
                var recoveryRef: AssistantRecoveryModel? = null
                val provider =
                    ViewModelProvider(
                        owners,
                        viewModelFactory {
                            initializer {
                                RunControlsModel(
                                    api.service,
                                    RunControlOwners(),
                                    api.identity,
                                    activeHistory,
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                AssistantRecoveryModel(
                                    api.service,
                                    activeHistory,
                                    checkNotNull(controlsRef),
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                ChatComposerModel(
                                    api.service,
                                    journalStore,
                                    api.identity,
                                    { true },
                                    {},
                                    {},
                                    checkNotNull(recoveryRef),
                                )
                            }
                        },
                    )
                controlsRef = provider[RunControlsModel::class.java]
                val recovery =
                    provider[AssistantRecoveryModel::class.java].also { recoveryRef = it }
                val composer = provider[ChatComposerModel::class.java]
                val thread =
                    Json.decodeFromString<ChatArchive>(
                            """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":null}]}""",
                        )
                        .chatThreads
                        .single()
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                val modelAccountsOpens = mutableListOf<Boolean>()
                compose.runOnUiThread {
                    activeHistory.open(thread)
                    composer.open(target)
                }
                compose.setContent {
                    val historyState = activeHistory.uiState.collectAsStateWithLifecycle().value
                    val turns =
                        historyState.transcript
                            ?.let { conversationTurns(it.messages, emptySet()).messages }
                            .orEmpty()
                    OkouTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            for (entry in turns) {
                                key(entry.key) {
                                    ConversationMessageRow(entry) { failure ->
                                        AssistantRecoveryPanel(
                                            recovery,
                                            composer,
                                            target,
                                            failure = failure,
                                            onOpenModelAccounts = { restore ->
                                                modelAccountsOpens += restore
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                compose.waitUntil("Built-in output.error settled", 10_000) {
                    compose.runOnIdle {
                        recovery.uiState.value.phase == ChatReadPhase.Ready &&
                            recovery.uiState.value.data?.selection?.failureId == builtInFailureId
                    }
                }
                compose.onNodeWithText("Built-in legacy error").assertIsDisplayed()
                compose.onNodeWithText("Continue").assertDoesNotExist()
                compose.onNodeWithText("Retry").assertDoesNotExist()
                compose.onNodeWithText("Open Model accounts").assertDoesNotExist()
                compose.onNodeWithText("Loading recovery options…").assertDoesNotExist()

                // Historical standalone output.error remains plain LegacyFailureCard while a
                // newer run.failed turn keeps its Retry recovery action unchanged.
                val secondRunId = UUID.randomUUID().toString()
                val runFailedId = UUID.randomUUID().toString()
                remote.set(
                    RecoveryApiFixture.input(1),
                    historyEventWire(
                        builtInFailureId,
                        2,
                        type = "output.error",
                        payload = """{"error":"Built-in legacy error"}""",
                    ),
                    RecoveryApiFixture.input(3, run = secondRunId),
                    RecoveryApiFixture.failure(
                        "provider_request_timeout",
                        seq = 4,
                        id = runFailedId,
                        run = secondRunId,
                    ),
                )
                compose.runOnIdle { activeHistory.invalidate(CHAT_PERSONAL) }
                compose.waitUntil("Newer run.failed settled", 10_000) {
                    compose.runOnIdle {
                        recovery.uiState.value.phase == ChatReadPhase.Ready &&
                            recovery.uiState.value.data?.selection?.failureId == runFailedId
                    }
                }
                compose
                    .onNodeWithText("Built-in legacy error")
                    .performScrollTo()
                    .assertIsDisplayed()
                compose
                    .onNodeWithText("The model response timed out")
                    .performScrollTo()
                    .assertIsDisplayed()
                compose
                    .onNodeWithText("Retry")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .assertIsEnabled()
                compose.onNodeWithText("Continue").assertDoesNotExist()

                // Latest standalone output.error classified as FailureKind.Settings surfaces
                // Open Model accounts alongside the legacy error text.
                val thirdRunId = UUID.randomUUID().toString()
                val settingsErrorId = UUID.randomUUID().toString()
                remote.set(
                    RecoveryApiFixture.input(1),
                    historyEventWire(
                        builtInFailureId,
                        2,
                        type = "output.error",
                        payload = """{"error":"Built-in legacy error"}""",
                    ),
                    RecoveryApiFixture.input(3, run = secondRunId),
                    RecoveryApiFixture.failure(
                        "provider_request_timeout",
                        seq = 4,
                        id = runFailedId,
                        run = secondRunId,
                    ),
                    RecoveryApiFixture.input(5, run = thirdRunId),
                    historyEventWire(
                        settingsErrorId,
                        6,
                        type = "output.error",
                        payload = """{"error":"No model provider is available for this run"}""",
                        run = thirdRunId,
                    ),
                )
                compose.runOnIdle { activeHistory.invalidate(CHAT_PERSONAL) }
                compose.waitUntil("Settings output.error settled", 10_000) {
                    compose.runOnIdle {
                        recovery.uiState.value.phase == ChatReadPhase.Ready &&
                            recovery.uiState.value.data?.selection?.failureId == settingsErrorId
                    }
                }
                compose
                    .onNodeWithText("No model provider is available for this run")
                    .performScrollTo()
                    .assertIsDisplayed()
                compose.onNodeWithText("Loading recovery options…").assertDoesNotExist()
                compose.onNodeWithText("Retry").assertDoesNotExist()
                compose
                    .onNodeWithText("Open Model accounts")
                    .performScrollTo()
                    .assertIsDisplayed()
                    .performClick()
                compose.runOnIdle { assertEquals(listOf(false), modelAccountsOpens) }
            }
        } catch (error: Throwable) {
            testError = error
            throw error
        } finally {
            var cleanupError: Throwable? = null
            fun cleanup(step: () -> Unit) {
                try {
                    step()
                } catch (error: Throwable) {
                    if (cleanupError == null) cleanupError = error
                    else cleanupError.addSuppressed(error)
                }
            }
            cleanup { history?.close() }
            cleanup { owners.clear() }
            cleanup { scope.cancel() }
            cleanup { lease?.close() }
            cleanup { runBlocking { journalStore.close() } }
            cleanup { runBlocking { cacheStore.close() } }
            cleanup { cacheDir.deleteRecursively() }
            cleanup { journalDir.deleteRecursively() }
            val primary = testError
            if (primary != null) {
                cleanupError?.let(primary::addSuppressed)
            } else {
                cleanupError?.let { throw it }
            }
        }
    }

    @Test
    fun keyboardRecoveryResetDismissRestoresFocusAndConfirmSkipsUnmountedFocus() {
        val cacheDir = Files.createTempDirectory("recovery-reset-focus-cache").toFile()
        val journalDir = Files.createTempDirectory("recovery-reset-focus-journal").toFile()
        val cacheStore = ChatCacheStore(compose.activity, cacheDir)
        val journalStore = ComposerJournalStore(compose.activity, journalDir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val owners = ViewModelStore()
        var lease: ChatCacheStore.Lease? = null
        var history: ConversationHistoryModel? = null
        var testError: Throwable? = null
        val keyboardInput =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
            }
        try {
            ChatListApiFixture().use { api ->
                val remote = RecoveryApiFixture(api)
                remote.set(RecoveryApiFixture.input(), RecoveryApiFixture.failure())
                val activeLease = cacheStore.open(api.identity) { true }.also { lease = it }
                val activeHistory =
                    ConversationHistoryModel(api.service, activeLease, scope, { true }, {}, {})
                        .also { history = it }
                var controlsRef: RunControlsModel? = null
                var recoveryRef: AssistantRecoveryModel? = null
                val cards = ConversationActionCards.forTesting(ConversationActionCardStores())
                owners.put("cards", cards)
                val provider =
                    ViewModelProvider(
                        owners,
                        viewModelFactory {
                            initializer {
                                RunControlsModel(
                                    api.service,
                                    RunControlOwners(),
                                    api.identity,
                                    activeHistory,
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                AssistantRecoveryModel(
                                    api.service,
                                    activeHistory,
                                    checkNotNull(controlsRef),
                                    { true },
                                    {},
                                )
                            }
                            initializer {
                                ChatComposerModel(
                                    api.service,
                                    journalStore,
                                    api.identity,
                                    { true },
                                    {},
                                    {},
                                    checkNotNull(recoveryRef),
                                )
                            }
                        },
                    )
                controlsRef = provider[RunControlsModel::class.java]
                val recovery =
                    provider[AssistantRecoveryModel::class.java].also { recoveryRef = it }
                val composer = provider[ChatComposerModel::class.java]
                val thread =
                    Json.decodeFromString<ChatArchive>(
                            """{"chatThreads":[{"id":"$CHAT_PERSONAL","projectId":null,"title":"Thread","sortAt":"$CHAT_DATE","createdAt":"$CHAT_DATE","updatedAt":"$CHAT_DATE","pinnedAt":null,"archived":false,"renamedAt":null,"selectedModel":"gpt-recovery","serviceTier":null}]}""",
                        )
                        .chatThreads
                        .single()
                val target = ComposerTarget(threadId = CHAT_PERSONAL)
                compose.runOnUiThread {
                    activeHistory.open(thread)
                    composer.open(target)
                }
                compose.setContent {
                    OkouTheme {
                        CompositionLocalProvider(
                            LocalConversationActionCards provides cards,
                            LocalInputModeManager provides keyboardInput,
                        ) {
                            AssistantRecoveryPanel(
                                recovery,
                                composer,
                                target,
                                failure =
                                    HistoryMessage(
                                        id = RecoveryApiFixture.FAILURE,
                                        runId = HISTORY_RUN,
                                        role = HistoryRole.System,
                                        blocks = emptyList(),
                                        status = "run.failed",
                                        failureReason = "usage_limit",
                                    ),
                            )
                        }
                    }
                }
                compose.waitUntil("Recovery reset ready", 10_000) {
                    compose.runOnIdle {
                        recovery.uiState.value.phase == ChatReadPhase.Ready &&
                            recovery.uiState.value.data?.resetAccount != null &&
                            composer.uiState.value.journal != null
                    }
                }
                compose
                    .onNodeWithText("Reset usage and continue")
                    .assertIsDisplayed()
                    .assertIsEnabled()
                    .performClick()
                compose.onNodeWithText("Reset usage").assertIsDisplayed()
                compose.onNodeWithText("Cancel").performClick()
                compose.onNodeWithText("Reset usage").assertDoesNotExist()
                compose
                    .onNodeWithText("Reset usage and continue")
                    .assertIsDisplayed()
                    .assertIsFocused()

                compose.onNodeWithText("Reset usage and continue").performClick()
                compose.onNodeWithText("Reset usage").assertIsDisplayed()
                compose
                    .onNode(hasAnyAncestor(isDialog()) and hasText("Reset usage and continue"))
                    .assertIsEnabled()
                    .performClick()
                compose.waitUntil("Recovery reset finished without focus crash", 10_000) {
                    compose.runOnIdle {
                        remote.resets.size == 1 &&
                            remote.inputs.size == 1 &&
                            target.key !in composer.uiState.value.busy
                    }
                }
                compose.waitForIdle()
                compose.onNodeWithText("Reset usage and continue").assertDoesNotExist()
                compose.onNodeWithText("Reset usage").assertDoesNotExist()
            }
        } catch (error: Throwable) {
            testError = error
            throw error
        } finally {
            var cleanupError: Throwable? = null
            fun cleanup(step: () -> Unit) {
                try {
                    step()
                } catch (error: Throwable) {
                    if (cleanupError == null) cleanupError = error
                    else cleanupError.addSuppressed(error)
                }
            }
            cleanup { history?.close() }
            cleanup { owners.clear() }
            cleanup { scope.cancel() }
            cleanup { lease?.close() }
            cleanup { runBlocking { journalStore.close() } }
            cleanup { runBlocking { cacheStore.close() } }
            cleanup { cacheDir.deleteRecursively() }
            cleanup { journalDir.deleteRecursively() }
            val primary = testError
            if (primary != null) {
                cleanupError?.let(primary::addSuppressed)
            } else {
                cleanupError?.let { throw it }
            }
        }
    }
}
