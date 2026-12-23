package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.ComposeRuleFixture
import ai.okou.android.OkouNavDisplay
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsApiFixture
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsRow
import ai.okou.android.TestOkouApplication
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.advance
import ai.okou.android.advanceFrame
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.bounds
import ai.okou.android.desc
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.focus
import ai.okou.android.node
import ai.okou.android.press
import ai.okou.android.setOkouContent
import ai.okou.android.settings.ModelAccountFramework as SubFramework
import ai.okou.android.settings.ModelAccountSubscription as SubItem
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.settings.SubscriptionCredits as SubCredits
import ai.okou.android.settings.SubscriptionQuotaWindow as SubFiveHour
import ai.okou.android.settings.SubscriptionQuotaWindow as SubWeekly
import ai.okou.android.settings.SubscriptionUsage as SubUsage
import ai.okou.android.state.SettingsDestination
import ai.okou.android.tag
import ai.okou.android.testInputModeManager
import ai.okou.android.text
import ai.okou.android.textLayoutResult
import ai.okou.android.updates.AppUpdateSettings
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.UpdateTransfer
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.withKeyboardInput
import android.content.ActivityNotFoundException
import android.content.ContextWrapper
import android.content.Intent
import android.icu.util.Calendar
import android.os.Bundle
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ModelAccountResetUiTest : ComposeRuleFixture {
    @get:Rule override val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()
    private val fixedNowMillis = 1_765_000_000_000L // 2025-12-06T05:46:40Z
    private val futureExpiry = "2025-12-08T12:00:00Z"
    private val sampleSha = "0123456789abcdef0123456789abcdef01234567"

    private sealed interface HostRoute {
        data object Workspace : HostRoute

        data class Settings(val destination: SettingsDestination) : HostRoute
    }

    @Test
    fun eligibilityMatrixAndExpirationVisibilityInModelAccounts() {
        val state =
            accountsState(
                account(resetExpiry = futureExpiry),
                account(
                    "codex-standby",
                    active = false,
                    resetCredits = 1L,
                    resetExpiry = "2025-12-05T12:00:00Z",
                ),
                account(
                    "codex-zero",
                    active = false,
                    resetCredits = 0L,
                    resetExpiry = futureExpiry,
                ),
                account(
                    "codex-reconnect",
                    active = false,
                    needsReconnect = true,
                    resetCredits = 3L,
                    resetExpiry = futureExpiry,
                ),
                account(
                    "claude",
                    type = SubType.CLAUDE_CODE_OAUTH_TOKEN,
                    framework = SubFramework.CLAUDE_CODE,
                    resetSupported = false,
                    resetCredits = 5L,
                ),
                account(
                    "google",
                    type = SubType.ANTIGRAVITY,
                    resetSupported = false,
                    resetCredits = 5L,
                ),
            )
        setModelAccounts({ state })
        compose.onAllNodesWithText("Resets available").assertCountEquals(2)
        node(hasText("Resets available") and hasText("2")).assertExists()
        node(hasText("Resets available") and hasText("1")).assertExists()
        compose.onAllNodesWithText("Reset usage").assertCountEquals(2)
        compose.onAllNodesWithText("Expires", substring = true).assertCountEquals(1)
    }

    @Test
    fun expirationWithin24HoursUsesErrorMediumTextInLightAndDarkThemes() {
        val anchorNowMillis =
            Calendar.getInstance(Locale.US)
                .apply {
                    set(2025, Calendar.DECEMBER, 6, 23, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                .timeInMillis
        val anchor = Instant.fromEpochMilliseconds(anchorNowMillis)
        val cases =
            listOf(
                Triple("sameDay", (anchor + 30.minutes).toString(), true to true),
                Triple("crossMidnight", (anchor + 2.hours).toString(), true to false),
                Triple("exact24h", (anchor + 24.hours).toString(), true to null),
                Triple("beyond24h", (anchor + 24.hours + 1.minutes).toString(), false to null),
            )
        val dark = mutableStateOf(false)
        val expiry = mutableStateOf(cases.first().second)
        var resolvedColors: ColorScheme? = null
        setModelAccounts(
            state = { accountsState(account(resetExpiry = expiry.value)) },
            dark = { dark.value },
            nowMillis = { anchorNowMillis },
            onColors = { resolvedColors = it },
        )
        val seenSchemes = mutableListOf<ColorScheme>()
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            compose.waitForIdle()
            val colors = requireNotNull(resolvedColors)
            seenSchemes += colors
            assertNotEquals("dark=$isDark", colors.error, colors.onSurfaceVariant)
            for ((name, value, expectations) in cases) {
                val (imminent, expectToday) = expectations
                val label = "dark=$isDark $name"
                compose.runOnIdle { expiry.value = value }
                val layout = text("Expires", substring = true).textLayoutResult()
                if (expectToday != null) {
                    assertEquals(label, expectToday, layout.layoutInput.text.text.contains("today"))
                }
                assertEquals(
                    label,
                    if (imminent) colors.error else colors.onSurfaceVariant,
                    layout.layoutInput.style.color,
                )
                assertEquals(
                    label,
                    if (imminent) FontWeight.Medium else FontWeight.Normal,
                    layout.layoutInput.style.fontWeight,
                )
                assertEquals(label, "tnum", layout.layoutInput.style.fontFeatureSettings)
            }
        }
        assertNotEquals(seenSchemes[0].error, seenSchemes[1].error)
    }

    @Test
    fun confirmationDialogCancelAndConfirmDoNotSwitchAccountAndKeepSlotSizeStable() {
        val activeCodex = account(resetCredits = 0L)
        val standbyCodex = account("codex-standby", active = false, resetExpiry = futureExpiry)
        val state = mutableStateOf(accountsState(activeCodex, standbyCodex))
        val activated = mutableListOf<String>()
        val resets = mutableListOf<String>()
        setModelAccounts(
            state = { state.value },
            activateAccount = { activated += it },
            resetAccount = { id ->
                resets += id
                state.value = state.value.copy(resetting = state.value.resetting + id)
            },
        )
        val resetButton = text("Reset usage")
        val dialogWarning = text("This can’t be undone.", substring = true)
        val restingBounds = resetButton.bounds()
        resetButton.assertIsEnabled().performClick()
        text(
                "Use 1 reset credit to reset current usage windows for standby@example.test (2 remaining). This can’t be undone.",
            )
            .assertIsDisplayed()
        assertTrue(activated.isEmpty())
        text("Cancel").performClick()
        dialogWarning.assertDoesNotExist()
        assertTrue(resets.isEmpty())
        // Losing eligibility while the dialog is open closes it and clears the armed target so a
        // later refresh restoring positive credits does not reopen the dialog unexpectedly.
        resetButton.performClick()
        dialogWarning.assertIsDisplayed()
        compose.runOnIdle {
            state.value =
                accountsState(activeCodex, standbyCodex.copy(subscriptionResetCredits = 0L))
        }
        dialogWarning.assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(activeCodex, standbyCodex) }
        dialogWarning.assertDoesNotExist()
        resetButton.performClick()
        confirmResetDialog()
        dialogWarning.assertDoesNotExist()
        assertEquals(listOf("codex-standby"), resets)
        assertTrue(activated.isEmpty())
        val resettingBounds = text("Resetting…").assertIsDisplayed().assertIsNotEnabled().bounds()
        assertEquals(restingBounds.width, resettingBounds.width)
        assertEquals(restingBounds.height, resettingBounds.height)
    }

    @Test
    fun modelAccountDetailsStackAtNarrowWidthAndLargeFont() {
        val width = mutableIntStateOf(360)
        val fontScale = mutableFloatStateOf(1.0f)
        val usage =
            SubUsage(
                SubFiveHour(null, 75.0, null, 18_000.0),
                SubWeekly(null, 60.0, null, 604_800.0),
            )
        val codex =
            account(resetExpiry = futureExpiry)
                .copy(
                    subscriptionUsage = usage,
                    subscriptionCredits = CanonicalOptional.Present(SubCredits(12.5, false)),
                )
        val state = mutableStateOf(accountsState(codex))
        setConstrainedContent(
            windowWidth = { width.intValue },
            fontScale = { fontScale.floatValue },
        ) {
            Column(Modifier.width(width.intValue.dp).padding(horizontal = 24.dp)) {
                TestModelAccounts(state.value)
            }
        }
        fun textBounds(
            label: String,
            substring: Boolean = false,
            unmerged: Boolean = false,
            displayed: Boolean = false,
        ) =
            text(label, substring = substring, useUnmergedTree = unmerged)
                .also { if (displayed) it.assertIsDisplayed() }
                .bounds()
        val inlineMeta = textBounds("Resets available")
        val inlineAction = textBounds("Reset usage")
        val shortQuota = text("5-hour limit")
        val weeklyQuota = text("Weekly limit")
        assertTrue(shortQuota.bounds().bottom <= weeklyQuota.bounds().top)
        assertTrue(inlineAction.top >= inlineMeta.bottom)
        assertTrue(inlineAction.height >= 48.dp)
        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        val email = textBounds("active@example.test", unmerged = true)
        val plan = textBounds("Pro", unmerged = true)
        val short = shortQuota.bounds()
        val weekly = weeklyQuota.bounds()
        val shortLabel = textBounds("5-hour limit")
        val weeklyLabel = textBounds("Weekly limit")
        val credits = textBounds("ChatGPT credits", substring = true, displayed = true)
        val stackedMeta = textBounds("Resets available")
        val stackedExpiry = textBounds("Expires", substring = true)
        val stackedAction = textBounds("Reset usage", displayed = true)
        assertTrue(email.bottom <= plan.top)
        assertTrue(plan.left >= email.left)
        assertEquals(email.left, short.left)
        assertEquals(short.left, weekly.left)
        assertTrue(shortLabel.bottom <= weeklyLabel.top)
        assertTrue(weeklyLabel.bottom <= credits.top)
        assertTrue(stackedExpiry.top >= stackedMeta.bottom)
        assertTrue(stackedAction.top >= stackedExpiry.bottom)
        assertTrue(stackedAction.right <= 296.dp)
        assertTrue(stackedAction.height >= 48.dp)
        val dualQuota = weeklyQuota.bounds()
        compose.runOnIdle {
            state.value = accountsState(codex.copy(subscriptionUsage = usage.copy(fiveHour = null)))
        }
        shortQuota.assertDoesNotExist()
        val singleQuota = weeklyQuota.bounds()
        assertEquals(dualQuota.left, singleQuota.left)
    }

    @Test
    fun keyboardFocusReturnsOnCancelAndTransfersToAccountRowWhenLastCreditExhausts() {
        val codex = account()
        val state = mutableStateOf(accountsState(codex))
        fun setCredits(credits: Long) = compose.runOnIdle {
            state.value = accountsState(codex.copy(subscriptionResetCredits = credits))
        }
        compose.withKeyboardInput {
            setModelAccounts(
                state = { state.value },
                resetAccount = { id -> state.value = state.value.copy(resetting = setOf(id)) },
            )
            val accountRow = text("active@example.test")
            val resetButton = text("Reset usage")
            fun tabFromAccountToReset() {
                accountRow.assertIsFocused().press(Key.Tab)
                desc("More actions for ChatGPT, active@example.test")
                    .assertIsFocused()
                    .press(Key.Tab)
                resetButton.assertIsFocused()
            }
            accountRow.focus()
            tabFromAccountToReset()
            // Open confirmation and cancel -> focus remains on Reset usage.
            resetButton.press(Key.Enter)
            text("Cancel").performClick()
            resetButton.assertIsFocused()
            // Open confirmation and confirm (2 -> 1) -> focus returns to Reset usage.
            resetButton.press(Key.Enter)
            confirmResetDialog()
            text("Resetting…").assertExists()
            setCredits(1L)
            resetButton.assertIsEnabled().assertIsFocused()
            // Open confirmation and confirm (1 -> 0) -> focus transfers to the account row.
            resetButton.press(Key.Enter)
            confirmResetDialog()
            text("Resetting…").assertExists()
            setCredits(0L)
            resetButton.assertDoesNotExist()
            accountRow.assertIsFocused()
            // If Reset usage is focused directly (no dialog open) and a background refresh drops
            // credits to 0, focus still transfers cleanly to the account row on detach.
            setCredits(1L)
            tabFromAccountToReset()
            setCredits(0L)
            resetButton.assertDoesNotExist()
            accountRow.assertIsFocused()
        }
    }

    @Test
    fun switchingToTouchDuringResetSkipsTheFallbackWhenTheLastCreditIsUsed() =
        compose.withKeyboardInput {
            val account = account(resetCredits = 1L)
            val state = mutableStateOf(accountsState(account))
            var inputMode = InputMode.Keyboard
            setModelAccounts(
                state = { state.value },
                resetAccount = { id -> state.value = state.value.copy(resetting = setOf(id)) },
                inputModeManager = testInputModeManager({ inputMode }),
            )
            val reset = text("Reset usage")
            reset.focus().press(Key.Enter)
            confirmResetDialog()
            text("Resetting…").assertExists()
            compose.runOnIdle {
                inputMode = InputMode.Touch
                state.value = accountsState(account.copy(subscriptionResetCredits = 0L))
            }
            reset.assertDoesNotExist()
            text("active@example.test").assertIsNotFocused()
        }

    @Test
    fun settingsFeedbackShowsNoticesForNothingToResetNoCreditAndFailure() =
        withSettingsModelEnv(
            key = "settings",
            admin = false,
            configure = { it.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L },
        ) { fixture, model ->
            val observedOutcomes = CopyOnWriteArrayList<String>()
            fun primaryCredits() =
                model.uiState.value.accounts.value
                    .orEmpty()
                    .single { it.id == SettingsApiFixture.primaryAccount }
                    .subscriptionResetCredits
            fun triggerReset(label: String, notice: String, outcome: String) {
                compose.runOnIdle { model.reset(SettingsApiFixture.primaryAccount) }
                waitUntilMainIdle(label) {
                    compose.onAllNodesWithText(notice).fetchSemanticsNodes().size == 1
                }
                observedOutcomes += outcome
            }
            fun awaitSettled(label: String, extra: () -> Boolean = { true }) {
                advance(5_500)
                waitUntilMainIdle(label) {
                    model.uiState.value.actionFailures.isEmpty() &&
                        model.uiState.value.resetting.isEmpty() &&
                        extra()
                }
            }
            compose.setContent {
                val snackbar = remember { SnackbarHostState() }
                WorkspaceFeedbackTimeout(snackbar)
                OkouTheme(dark = false) {
                    Box {
                        SnackbarHost(snackbar)
                        WorkspaceSettingsVisibility(model, SettingsDestination.ModelAccounts)
                        WorkspaceSettingsFeedback(
                            model,
                            preferences = null,
                            snackbar = snackbar,
                            destination = SettingsDestination.ModelAccounts,
                        )
                    }
                }
            }
            waitUntilMainIdle("Accounts load") { model.uiState.value.accounts.value != null }
            fixture.resetOutcome = "nothingToReset"
            triggerReset(
                "Nothing to reset snackbar",
                "Usage doesn’t need resetting right now.",
                "nothingToReset",
            )
            awaitSettled("Nothing to reset settled")
            fixture.resetOutcome = "noCredit"
            fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 0L
            triggerReset("No credit snackbar", "No reset credits available.", "noCredit")
            awaitSettled("No credit settled") { primaryCredits() == 0L }
            fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
            compose.runOnIdle {
                model.visible(null)
                model.visible(SettingsDestination.ModelAccounts)
            }
            waitUntilMainIdle("Accounts reloaded with credits") { primaryCredits() == 2L }
            fixture.resetStatus = 500
            triggerReset("Failed reset snackbar", "Couldn’t reset usage.", "failed")
            assertEquals(listOf("nothingToReset", "noCredit", "failed"), observedOutcomes)
        }

    @Test
    fun accountWithoutVisibleIdentityOmitsFallbackNameWhileKeepingControls() {
        val state = accountsState(account(id = "codex-hidden", email = null))
        setModelAccounts({ state })
        text("Account 1").assertDoesNotExist()
        text("codex-hidden").assertDoesNotExist()
        desc("Account 1").assertIsDisplayed()
        text("Pro").assertIsDisplayed()
        text("Reset usage").assertIsDisplayed().performClick()
        text(
                "Use 1 reset credit to reset current usage windows for ChatGPT (2 remaining). This can’t be undone.",
            )
            .assertIsDisplayed()
    }

    @Test
    fun googleAiSectionAppearsWheneverLinkedWithoutPilotGate() {
        val chatGpt =
            account(
                id = "chatgpt",
                email = null,
                planType = null,
                resetSupported = null,
                resetCredits = null,
            )
        val googleAi =
            chatGpt.copy(
                id = "google",
                type = SubType.ANTIGRAVITY,
                accountEmail = "google@example.test",
                needsReconnect = true,
            )
        val state = mutableStateOf(WorkspaceSettingsState())
        val connections = mutableListOf<Pair<ModelAccountProvider, String?>>()
        compose.setOkouContent {
            Column {
                ModelAccounts(
                    "Test workspace",
                    state.value,
                    560.dp,
                    activateAccount = {},
                    connectAccount = { provider, id -> connections.add(provider to id) },
                )
            }
        }
        text("ChatGPT").assertExists()
        text("Claude").assertExists()
        text("Google AI").assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(googleAi) }
        text("No model accounts connected").assertDoesNotExist()
        assertTrue(text("Google AI").bounds().top >= text("Claude").bounds().bottom)
        text("google@example.test").assertExists()
        text("Reconnect").performClick()
        assertEquals(listOf(ModelAccountProvider.GoogleAi to googleAi.id), connections)
        desc("Connect account · Google AI").assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(chatGpt, googleAi) }
        assertTrue(text("Google AI").bounds().top >= text("Claude").bounds().bottom)
        text("google@example.test").assertExists()
        compose.runOnIdle {
            state.value = state.value.copy(accounts = SettingsRead(listOf(chatGpt)))
        }
        text("Google AI").assertDoesNotExist()
        desc("Connect account · ChatGPT").assertExists()
        desc("Connect account · Claude").assertExists()
        compose.runOnIdle {
            state.value =
                state.value.copy(
                    conversationOptions = SettingsRead(ConversationSwitches(googleAi = true)),
                )
        }
        desc("Connect account · Google AI").performClick()
        assertEquals(ModelAccountProvider.GoogleAi to null, connections.last())
    }

    @Test
    fun settingsValuesAdaptWhileModelAccountStatusStaysBelowTheName() {
        val width = mutableIntStateOf(311)
        val fontScale = mutableFloatStateOf(1.3f)
        val state =
            accountsState(
                account(
                    id = "test-account",
                    email = "test@example.com",
                    planType = "plus",
                    resetSupported = null,
                    resetCredits = null,
                ),
            )
        setConstrainedContent(windowWidth = { 400 }, fontScale = { fontScale.floatValue }) {
            Column(Modifier.width(width.intValue.dp)) {
                SettingsGroup {
                    SettingsRow("Language", leading = {}, value = "English")
                    SettingsDetailRow("Purchased credits", "1,234,567.89")
                    AppUpdateSettings(
                        UpdateUiState(
                            installedVersion = "1.0.0",
                            check = UpdateCheck.Checked,
                            transfer = UpdateTransfer.Idle,
                            sdk = 35,
                        ),
                        open = {},
                    )
                    SettingsRow(
                        "Inline override",
                        leading = {},
                        value = "Inline",
                        valueBelowTitle = false,
                    )
                    SettingsRow(
                        "Stacked override",
                        leading = {},
                        value = "Below",
                        valueBelowTitle = true,
                    )
                }
                ModelAccounts("Test workspace", state, 560.dp, activateAccount = {})
            }
        }
        assertStandardRowsPlacement(stacked = true)
        assertPlacement("Inline override", "Inline", stacked = false)
        tag("content-empty-illustration").assertDoesNotExist()
        compose.runOnIdle { width.intValue = 312 }
        assertStandardRowsPlacement(stacked = false)
        assertPlacement("Stacked override", "Below", stacked = true)
        compose.runOnIdle { fontScale.floatValue = 1.31f }
        assertStandardRowsPlacement(stacked = true)
    }

    @Test
    fun animatedExitStopsReadsImmediatelyRetainsCreditAndModelUsageThenResetsAfterUnmount() =
        withSettingsNavHarness(
            key = "animated-exit",
            configure = { it.enabledFeatureSwitches = listOf("usageSubscriptionTokens") },
        ) { fixture, model, activeDestination, mountedCount ->
            fun creditState() = model.creditUsage.state.value
            fun modelState() = model.modelUsage.state.value
            fun assertMidExitThenReset(
                label: String,
                expectedText: String,
                substring: Boolean = false,
                readCount: () -> Int,
                range: () -> ModelUsageRange,
                read: () -> SettingsRead<*>,
            ) {
                val callsBeforeExit = readCount()
                stepMidExit(activeDestination)
                assertEquals(1, mountedCount())
                assertEquals(ModelUsageRange.Last7Days, range())
                assertNotNull(read().value)
                assertFalse(read().refreshing)
                compose
                    .onAllNodesWithText(expectedText, substring = substring, useUnmergedTree = true)
                    .assertCountEquals(1)
                assertEquals(callsBeforeExit, readCount())
                finishExit("$label exit unmounts and resets") {
                    mountedCount() == 0 && range() == ModelUsageRange.Today && read().value == null
                }
            }
            awaitSnapshotCondition("CreditUsage loads") { creditState().myData.value != null }
            applyOnIdle { model.creditUsage.selectRange(ModelUsageRange.Last7Days) }
            awaitSnapshotCondition("CreditUsage Last7Days loads") {
                creditState().myRange == ModelUsageRange.Last7Days &&
                    creditState().myData.value != null &&
                    !creditState().myData.refreshing
            }
            // Begin animated exit out of Settings. Mid-transition the exiting scene is still
            // mounted, active reads stop immediately, and loaded rows stay intact without
            // page-local retainLivePageContent; once unmounted, leaveSettings() resets state.
            assertMidExitThenReset(
                "CreditUsage",
                "Quarterly forecast",
                substring = true,
                readCount = { fixture.creditUsageRecordReads.size },
                range = { creditState().myRange },
                read = { creditState().myData },
            )
            // Verify ModelUsagePage also stays intact mid-exit and resets only after unmount.
            applyOnIdle { activeDestination.value = SettingsDestination.ModelUsage }
            awaitSnapshotCondition("ModelUsage loads") { modelState().data.value != null }
            applyOnIdle { model.modelUsage.selectRange(ModelUsageRange.Last7Days) }
            awaitSnapshotCondition("ModelUsage Last7Days loads") {
                modelState().selectedRange == ModelUsageRange.Last7Days &&
                    modelState().data.value != null &&
                    !modelState().data.refreshing
            }
            // Fast responses can leave the push in flight. Settle it before timing the pop.
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { assertEquals(1, mountedCount()) }
            compose.mainClock.autoAdvance = false
            assertMidExitThenReset(
                "ModelUsage",
                "170K",
                readCount = { fixture.modelUsageReads.size },
                range = { modelState().selectedRange },
                read = { modelState().data },
            )
        }

    @Test
    fun rapidReentryMidExitFlushesPriorResetBeforeShowAndDoesNotResetNewVisit() =
        withSettingsNavHarness(key = "rapid-reentry") { _, model, activeDestination, mountedCount ->
            fun creditState() = model.creditUsage.state.value
            awaitSnapshotCondition("Initial CreditUsage loads") {
                creditState().myData.value != null
            }
            applyOnIdle { model.creditUsage.selectRange(ModelUsageRange.Last7Days) }
            awaitSnapshotCondition("Last7Days loads") {
                creditState().myRange == ModelUsageRange.Last7Days &&
                    creditState().myData.value != null
            }
            // Start exit, then immediately re-enter the SAME destination mid-exit (rewinding
            // OkouNavDisplay without disposing CreditUsagePage). The prior visit must reset to
            // Today before CreditUsagePage re-enters show(), and settling must not wipe the
            // new visit.
            stepMidExit(activeDestination)
            assertEquals(1, mountedCount())
            applyOnIdle { activeDestination.value = SettingsDestination.CreditUsage }
            finishExit("Rewound CreditUsage resets to Today and reloads") {
                creditState().myRange == ModelUsageRange.Today && creditState().myData.value != null
            }
            // Select BillingPeriod on the new visit, start exit again, and rapidly re-enter a
            // DIFFERENT Settings page (Overview): old CreditUsage scene supersedes and unmounts
            // without clearing the new visit or leaving CreditUsage stuck on BillingPeriod.
            applyOnIdle { model.creditUsage.selectRange(ModelUsageRange.BillingPeriod) }
            awaitSnapshotCondition("BillingPeriod loads") {
                creditState().myRange == ModelUsageRange.BillingPeriod
            }
            stepMidExit(activeDestination)
            applyOnIdle { activeDestination.value = SettingsDestination.Overview }
            finishExit("Overview re-entry resets prior CreditUsage cleanly") {
                mountedCount() == 1 &&
                    creditState().myRange == ModelUsageRange.Today &&
                    creditState().myData.value == null
            }
        }

    @Test
    fun modelSwapDuringInFlightExitFinalizesLeaveSettingsOnDepartingModel() =
        withSettingsEnv { _, createModel ->
            val firstModel = createModel("workspace-a", true)
            val secondModel = createModel("workspace-b", true)
            val currentModel = mutableStateOf<WorkspaceSettingsModel?>(firstModel)
            val destination = mutableStateOf<SettingsDestination?>(SettingsDestination.CreditUsage)
            val mounted = mutableStateOf(true)
            compose.setOkouContent {
                WorkspaceSettingsVisibility(
                    model = currentModel.value,
                    destination = destination.value,
                    settingsMounted = { mounted.value },
                )
            }
            applyOnIdle {
                firstModel.creditUsage.show(timezone = "UTC", isAdmin = true, foreground = true)
                firstModel.creditUsage.selectRange(ModelUsageRange.Last7Days)
            }
            awaitSnapshotCondition("First model loads Last7Days") {
                firstModel.creditUsage.state.value.myRange == ModelUsageRange.Last7Days &&
                    firstModel.creditUsage.state.value.myData.value != null
            }
            // Exit Settings while scene is still mounted (deferred reset pending).
            applyOnIdle { destination.value = null }
            compose.waitForIdle()
            assertEquals(ModelUsageRange.Last7Days, firstModel.creditUsage.state.value.myRange)
            assertNotNull(firstModel.creditUsage.state.value.myData.value)
            // Swap model (workspace switch / sign-out) before the exit animation finishes:
            // outer DisposableEffect must still finalize leaveSettings() on firstModel.
            applyOnIdle { currentModel.value = secondModel }
            compose.waitForIdle()
            assertEquals(ModelUsageRange.Today, firstModel.creditUsage.state.value.myRange)
            assertNull(firstModel.creditUsage.state.value.myData.value)
            assertTrue(mounted.value)
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", application = TestOkouApplication::class)
    fun buildCommitRowRequestsCustomTabsAndShowsTheSettingsSnackbarOnFailure() {
        val opened = mutableListOf<Intent>()
        var failure: RuntimeException? = null
        val snackbar = SnackbarHostState()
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
            CompositionLocalProvider(LocalContext provides launcher) {
                OkouTheme {
                    Box(Modifier.fillMaxSize()) {
                        DeveloperOptionsPage(snackbar, commitSha = sampleSha)
                        WorkspaceFeedbackHost(snackbar, Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }
        text("Build commit").assertIsDisplayed().performClick()
        val intent = opened.single()
        assertEquals(Intent.ACTION_VIEW, intent.action)
        assertEquals("https://github.com/okou-ai/okou/commit/$sampleSha", intent.dataString)
        assertTrue(intent.hasExtra(CustomTabsIntent.EXTRA_SESSION))
        assertNull(intent.`package`)
        compose.runOnIdle { failure = ActivityNotFoundException("No browser") }
        text("Build commit").performClick()
        text("Couldn’t open a browser.").assertIsDisplayed()
        text("Build commit").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", application = TestOkouApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun buildCommitShaWrapsWithoutClippingAt320dpAnd200PercentFontScale() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                OkouTheme {
                    Box(Modifier.width(320.dp)) {
                        DeveloperOptionsPage(
                            remember { SnackbarHostState() },
                            commitSha = sampleSha,
                        )
                    }
                }
            }
        }
        val shaLayout =
            text(sampleSha, useUnmergedTree = true).assertIsDisplayed().textLayoutResult()
        assertEquals(sampleSha, shaLayout.layoutInput.text.text)
        assertTrue(
            "Expected 40-char commit SHA to wrap across multiple lines at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount})",
            shaLayout.lineCount > 1,
        )
        assertFalse(
            "Commit SHA should wrap rather than clip or ellipsize at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount}, size=${shaLayout.size}, " +
                "overflowW=${shaLayout.didOverflowWidth}, overflowH=${shaLayout.didOverflowHeight})",
            shaLayout.hasVisualOverflow,
        )
    }

    private fun accountsState(vararg items: SubItem) =
        WorkspaceSettingsState(accounts = SettingsRead(items.toList()))

    @Composable
    private fun TestModelAccounts(
        state: WorkspaceSettingsState,
        activateAccount: (String) -> Unit = {},
        resetAccount: (String) -> Unit = {},
        nowMillis: () -> Long = { fixedNowMillis },
    ) {
        ModelAccounts(
            "Test workspace",
            state,
            800.dp,
            activateAccount,
            resetAccount = resetAccount,
            nowMillis = nowMillis,
        )
    }

    private fun setModelAccounts(
        state: () -> WorkspaceSettingsState,
        dark: () -> Boolean = { false },
        nowMillis: () -> Long = { fixedNowMillis },
        activateAccount: (String) -> Unit = {},
        resetAccount: (String) -> Unit = {},
        onColors: ((ColorScheme) -> Unit)? = null,
        inputModeManager: InputModeManager? = null,
    ) {
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides (inputModeManager ?: LocalInputModeManager.current),
            ) {
                OkouTheme(dark = dark()) {
                    onColors?.invoke(MaterialTheme.colorScheme)
                    Column(Modifier.width(360.dp)) {
                        TestModelAccounts(state(), activateAccount, resetAccount, nowMillis)
                    }
                }
            }
        }
    }

    private fun setConstrainedContent(
        windowWidth: () -> Int,
        fontScale: () -> Float,
        content: @Composable () -> Unit,
    ) {
        compose.setContent {
            val window = LocalWindowInfo.current
            val density = Density(LocalDensity.current.density, fontScale())
            val windowSize =
                with(density) { IntSize(windowWidth().dp.roundToPx(), 800.dp.roundToPx()) }
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize = windowSize
                    },
            ) {
                OkouTheme(dark = false, content = content)
            }
        }
    }

    private fun assertStandardRowsPlacement(stacked: Boolean) {
        assertPlacement("Language", "English", stacked = stacked)
        assertPlacement("Purchased credits", "1,234,567.89", stacked = stacked)
        assertPlacement("App updates", "Up to date", stacked = stacked)
        // The plan sits under the name, inset by the badge that holds it.
        assertPlacement("test@example.com", "Plus", stacked = true, valueInset = OkouSpace.six)
    }

    private fun assertPlacement(
        title: String,
        value: String,
        stacked: Boolean,
        valueInset: Dp = 0.dp,
    ) {
        val titleBounds = text(title, useUnmergedTree = true).bounds()
        val valueBounds = text(value, useUnmergedTree = true).bounds()
        if (stacked) {
            assertEquals(titleBounds.left + valueInset, valueBounds.left)
            assertTrue("$value belongs below $title", valueBounds.top >= titleBounds.bottom)
        } else {
            assertTrue("$value belongs beside $title", valueBounds.left >= titleBounds.right)
            assertTrue(
                "$value belongs on the same row as $title",
                valueBounds.top < titleBounds.bottom,
            )
        }
    }

    private fun newSettingsModel(
        api: ChatListApiFixture,
        store: ViewModelStore,
        dataScope: CoroutineScope,
        key: String,
        admin: Boolean,
    ): WorkspaceSettingsModel {
        val file = temporary.newFolder().resolve("$key.preferences_pb")
        val defaultModelStore =
            DefaultModelStore(
                PreferenceDataStoreFactory.create(scope = dataScope) { file },
                dataScope,
            )
        return WorkspaceSettingsModel(
                service = api.service,
                identity = api.identity,
                defaultModelStore = defaultModelStore,
                initialWorkspaceAdmin = admin,
                readWorkspaceAdmin = { admin },
                authorized = { true },
                onSessionFailure = { throw it },
            )
            .also { store.put(key, it) }
    }

    private fun withSettingsEnv(
        configure: (SettingsApiFixture) -> Unit = {},
        block:
            (SettingsApiFixture, (key: String, admin: Boolean) -> WorkspaceSettingsModel) -> Unit,
    ) {
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api).apply(configure)
            val store = ViewModelStore()
            val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                block(fixture) { key, admin ->
                    newSettingsModel(api, store, dataScope, key, admin)
                }
            } finally {
                compose.mainClock.autoAdvance = true
                store.clear()
                dataScope.cancel()
            }
        }
    }

    private fun withSettingsModelEnv(
        key: String,
        admin: Boolean = true,
        configure: (SettingsApiFixture) -> Unit = {},
        block: (SettingsApiFixture, WorkspaceSettingsModel) -> Unit,
    ) =
        withSettingsEnv(configure) { fixture, createModel ->
            block(fixture, createModel(key, admin))
        }

    private fun withSettingsNavHarness(
        key: String,
        configure: (SettingsApiFixture) -> Unit = {},
        block:
            (
                SettingsApiFixture,
                WorkspaceSettingsModel,
                MutableState<SettingsDestination?>,
                () -> Int,
            ) -> Unit,
    ) =
        withSettingsModelEnv(key = key, admin = true, configure = configure) { fixture, model ->
            val activeDestination =
                mutableStateOf<SettingsDestination?>(SettingsDestination.CreditUsage)
            var mountedCount = 0
            compose.mainClock.autoAdvance = false
            compose.setContent {
                var mountedSettingsScenes by remember { mutableIntStateOf(0) }
                val settingsMounted = remember { { mountedSettingsScenes > 0 } }
                val destination = activeDestination.value
                val backStack =
                    if (destination != null) {
                        listOf(HostRoute.Workspace, HostRoute.Settings(destination))
                    } else {
                        listOf(HostRoute.Workspace)
                    }
                OkouTheme(dark = false) {
                    WorkspaceSettingsVisibility(model, destination, settingsMounted)
                    OkouNavDisplay(
                        backStack = backStack,
                        modifier = Modifier.fillMaxSize(),
                        enabled = true,
                    ) { route ->
                        when (route) {
                            HostRoute.Workspace -> Box(Modifier.fillMaxSize()) { Text("Home") }
                            is HostRoute.Settings -> {
                                DisposableEffect(Unit) {
                                    mountedSettingsScenes++
                                    mountedCount = mountedSettingsScenes
                                    onDispose {
                                        mountedSettingsScenes--
                                        mountedCount = mountedSettingsScenes
                                    }
                                }
                                val scroll = rememberScrollState()
                                Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
                                    when (route.destination) {
                                        SettingsDestination.CreditUsage ->
                                            CreditUsagePage(
                                                workspaceName = "Acme",
                                                model = model.creditUsage,
                                                timezone = "UTC",
                                                showTeamTab = true,
                                                orgMembers = emptyList(),
                                                scroll = scroll,
                                                onOpenChat = {},
                                            )
                                        SettingsDestination.ModelUsage ->
                                            ModelUsagePage(
                                                workspaceName = "Acme",
                                                model = model.modelUsage,
                                                timezone = "UTC",
                                            )
                                        else -> Text(route.destination.name)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            block(fixture, model, activeDestination) { mountedCount }
        }

    private fun stepMidExit(activeDestination: MutableState<SettingsDestination?>) {
        applyOnIdle { activeDestination.value = null }
        advance(OkouMotion.transitionMillis / 3L)
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun finishExit(label: String, check: () -> Boolean) {
        advance(OkouMotion.transitionMillis.toLong() + 100L)
        awaitSnapshotCondition(label, check = check)
    }

    private fun applyOnIdle(block: () -> Unit) = compose.runOnIdle {
        block()
        Snapshot.sendApplyNotifications()
    }

    private fun awaitSnapshotCondition(
        label: String,
        timeoutMillis: Long = 5_000,
        check: () -> Boolean,
    ) {
        compose.waitUntil(conditionDescription = label, timeoutMillis = timeoutMillis) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            if (!compose.mainClock.autoAdvance) {
                advanceFrame()
            }
            check()
        }
    }

    private fun confirmResetDialog() =
        node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
            .performClick()

    private fun waitUntilMainIdle(
        conditionDescription: String,
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean,
    ) {
        compose.waitUntil(conditionDescription, timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun account(
        id: String = "codex-active",
        email: String? = "${id.removePrefix("codex-")}@example.test",
        type: SubType = SubType.CODEX_OAUTH_TOKEN,
        framework: SubFramework = SubFramework.CODEX,
        active: Boolean = true,
        planType: String? = "pro",
        needsReconnect: Boolean = false,
        resetSupported: Boolean? = true,
        resetCredits: Long? = 2L,
        resetExpiry: String? = null,
    ) =
        SubItem(
            id = id,
            isActive = active,
            type = type,
            framework = framework,
            createdAt = "2025-12-01T00:00:00Z",
            updatedAt = "2025-12-01T00:00:00Z",
            accountEmail = email,
            planType = planType,
            needsReconnect = needsReconnect,
            lastRefreshErrorCode = null,
            subscriptionResetSupported = resetSupported,
            subscriptionResetCredits = resetCredits,
            subscriptionResetCreditsNextExpiresAt = resetExpiry,
        )
}
