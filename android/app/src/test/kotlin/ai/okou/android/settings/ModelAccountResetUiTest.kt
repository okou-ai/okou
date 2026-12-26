package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.settings.ModelAccountFramework as SubFramework
import ai.okou.android.settings.ModelAccountSubscription as SubItem
import ai.okou.android.settings.ModelAccountType as SubType
import ai.okou.android.settings.SubscriptionCredits as SubCredits
import ai.okou.android.settings.SubscriptionQuotaWindow as SubFiveHour
import ai.okou.android.settings.SubscriptionQuotaWindow as SubWeekly
import ai.okou.android.settings.SubscriptionUsage as SubUsage
import ai.okou.android.state.SettingsDestination
import ai.okou.android.updates.*
import android.content.ActivityNotFoundException
import android.icu.util.Calendar
import android.os.Looper
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.input.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.testing.TestLifecycleOwner
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
internal class ModelAccountResetUiTest : ActivityFileFixture() {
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
            updateAndSettle { dark.value = isDark }
            val colors = requireNotNull(resolvedColors)
            seenSchemes += colors
            assertNotEquals("dark=$isDark", colors.error, colors.onSurfaceVariant)
            for ((name, value, expectations) in cases) {
                val (imminent, expectToday) = expectations
                val label = "dark=$isDark $name"
                compose.runOnIdle { expiry.value = value }
                val layout = partialText("Expires").textLayoutResult()
                if (expectToday != null)
                    assertEquals(label, expectToday, layout.layoutInput.text.text.contains("today"))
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

    private var creditNowMillis = fixedNowMillis

    private fun advanceCreditClock(seconds: Int) {
        creditNowMillis += seconds * 1_000L
        compose.mainClock.advanceTimeBy(seconds * 1_000L)
        compose.waitForIdle()
    }

    private fun showExpiringCredits(
        state: WorkspaceSettingsState,
        resetAccount: (SubItem) -> Unit = {},
        lifecycleOwner: LifecycleOwner? = null,
    ): ColorScheme {
        var colors: ColorScheme? = null
        setModelAccounts(
            state = { state },
            nowMillis = { creditNowMillis },
            resetAccount = resetAccount,
            onColors = { colors = it },
            lifecycleOwner = lifecycleOwner,
        )
        compose.waitForIdle()
        return requireNotNull(colors)
    }

    private fun assertExpiryStyle(colors: ColorScheme, warning: Boolean) {
        val style = partialText("Expires").textLayoutResult().layoutInput.style
        assertEquals(if (warning) colors.error else colors.onSurfaceVariant, style.color)
        assertEquals(if (warning) FontWeight.Medium else FontWeight.Normal, style.fontWeight)
    }

    @Test
    fun idleResetCreditTransitionsToWarningWithoutQuotaWindows() {
        val start = Instant.fromEpochMilliseconds(fixedNowMillis)
        val creditExpiry = start + 24.hours + 5.seconds
        val state = accountsState(account(resetCredits = 1L, resetExpiry = creditExpiry.toString()))
        val colors = showExpiringCredits(state)

        assertExpiryStyle(colors, warning = false)

        advanceCreditClock(4)
        assertExpiryStyle(colors, warning = false)

        advanceCreditClock(1)
        assertExpiryStyle(colors, warning = true)
        node(hasText("Resets available") and hasText("1")).assertExists()
        text("Reset usage").assertIsEnabled()
    }

    @Test
    fun resetCreditExpiryDisappearsAfterEarlierQuotaDeadlineWithoutDecrementingCredits() {
        val start = Instant.fromEpochMilliseconds(fixedNowMillis)
        val quotaReset = start + 3.seconds
        val creditExpiry = start + 10.seconds
        val usage = SubUsage(SubFiveHour(null, 75.0, quotaReset.toString(), 18_000.0), null)
        val base = account(resetCredits = 1L, resetExpiry = creditExpiry.toString())
        val codex = base.copy(subscriptionUsage = usage)
        val state = accountsState(codex)
        val resets = mutableListOf<String>()
        val colors = showExpiringCredits(state, resetAccount = { resets += it.id })

        text("5-hour limit").assertIsDisplayed()
        assertExpiryStyle(colors, warning = true)

        // Passing the earlier quota deadline keeps the clock ticking until credit expiry.
        advanceCreditClock(3)
        assertExpiryStyle(colors, warning = true)

        advanceCreditClock(6)
        partialText("Expires").assertExists()

        advanceCreditClock(1)
        partialText("Expires").assertDoesNotExist()
        node(hasText("Resets available") and hasText("1")).assertExists()
        text("Reset usage").assertEnabledAndClick()
        confirmResetDialog()
        assertEquals(listOf("codex-active"), resets)
    }

    @Test
    fun foregroundReturnRecomputesResetCreditWarningAndExpiryWithoutQuotaWindows() {
        val start = Instant.fromEpochMilliseconds(fixedNowMillis)
        val creditExpiry = start + 24.hours + 5.seconds
        val state = accountsState(account(resetCredits = 1L, resetExpiry = creditExpiry.toString()))
        val lifecycle = TestLifecycleOwner(Lifecycle.State.RESUMED)
        fun setLifecycle(next: Lifecycle.State) {
            compose.runOnIdle { lifecycle.currentState = next }
            compose.waitForIdle()
        }
        val colors = showExpiringCredits(state, lifecycleOwner = lifecycle)

        assertExpiryStyle(colors, warning = false)

        // Pause across the 24-hour warning boundary; update only after returning to foreground.
        setLifecycle(Lifecycle.State.STARTED)
        creditNowMillis += 6_000L
        compose.mainClock.advanceTimeBy(6_000L)
        compose.expectAfterIdle { assertExpiryStyle(colors, warning = false) }

        setLifecycle(Lifecycle.State.RESUMED)
        assertExpiryStyle(colors, warning = true)

        // Pause across the credit expiration boundary; hide timestamp on return without decrement.
        setLifecycle(Lifecycle.State.STARTED)
        creditNowMillis += 24.hours.inWholeMilliseconds
        compose.mainClock.advanceTimeBy(60_000L)
        compose.expectAfterIdle { partialText("Expires").assertExists() }

        setLifecycle(Lifecycle.State.RESUMED)
        partialText("Expires").assertDoesNotExist()
        node(hasText("Resets available") and hasText("1")).assertExists()
        text("Reset usage").assertIsEnabled()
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
            resetAccount = { reviewed ->
                resets += reviewed.id
                state.value = state.value.copy(resetting = state.value.resetting + reviewed.id)
            },
        )
        val resetButton = text("Reset usage")
        val dialogWarning = partialText("This can’t be undone.")
        val restingBounds = resetButton.bounds()
        resetButton.assertEnabledAndClick()
        text(
                "Use 1 reset credit to reset current usage windows for standby@example.test (2 remaining). This can’t be undone.",
            )
            .assertIsDisplayed()
        assertTrue(activated.isEmpty())
        text("Cancel").clickAndExpect { dialogWarning.assertDoesNotExist() }
        assertTrue(resets.isEmpty())
        // Losing eligibility while the dialog is open closes it and clears the armed target so a
        // later refresh restoring positive credits does not reopen the dialog unexpectedly.
        resetButton.clickAndExpect { dialogWarning.assertIsDisplayed() }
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
    fun resetDialogRequiresFreshConfirmationAfterIdentityChangeOrRemoval() {
        val original = account()
        val renamed = original.copy(accountEmail = "new@example.test")
        val state = mutableStateOf(accountsState(original))
        val resets = mutableListOf<SubItem>()
        setModelAccounts(state = { state.value }, resetAccount = { resets += it })
        val reset = text("Reset usage")
        val warning = partialText("This can’t be undone.")

        reset.clickAndExpect { warning.assertIsDisplayed() }
        compose.runOnIdle { state.value = accountsState(renamed) }
        warning.assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(original) }
        warning.assertDoesNotExist()

        reset.clickAndExpect { warning.assertIsDisplayed() }
        compose.runOnIdle { state.value = accountsState() }
        warning.assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(renamed) }
        warning.assertDoesNotExist()
        assertTrue(resets.isEmpty())

        reset.clickAndExpect { partialText("new@example.test (2 remaining)").assertIsDisplayed() }
        compose.runOnIdle {
            state.value = accountsState(renamed.copy(subscriptionResetCredits = 1L))
        }
        partialText("new@example.test (1 remaining)").assertIsDisplayed()
        confirmResetDialog()
        warning.assertDoesNotExist()
        assertEquals(listOf(renamed), resets)
    }

    @Test
    fun modelAccountDetailsStackAtNarrowWidthAndLargeFont() {
        val width = mutableIntStateOf(360)
        val fontScale = mutableFloatStateOf(1.0f)
        val subFiveHour = SubFiveHour(null, 75.0, null, 18_000.0)
        val usage = SubUsage(subFiveHour, SubWeekly(null, 60.0, null, 604_800.0))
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
        assertAllTrue(inlineAction.top >= inlineMeta.bottom, inlineAction.height >= 48.dp)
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
        assertAllTrue(email.bottom <= plan.top, plan.left >= email.left)
        assertEquals(email.left, short.left)
        assertEquals(short.left, weekly.left)
        assertAllTrue(shortLabel.bottom <= weeklyLabel.top, weeklyLabel.bottom <= credits.top)
        assertTrue(stackedExpiry.top >= stackedMeta.bottom)
        assertAllTrue(stackedAction.top >= stackedExpiry.bottom, stackedAction.right <= 296.dp)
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
        fun setCredits(credits: Long) = onIdle {
            state.value = accountsState(codex.copy(subscriptionResetCredits = credits))
        }
        compose.withKeyboardInput {
            setModelAccounts(
                state = { state.value },
                resetAccount = { state.value = state.value.copy(resetting = setOf(it.id)) },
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
            text("Cancel").clickAndExpect { resetButton.assertIsFocused() }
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
    fun resetUsesCurrentInputModeAfterCancelAndAfterSpendingTheLastCredit() =
        compose.withKeyboardInput {
            val account = account(resetCredits = 1L)
            var state by mutableStateOf(accountsState(account))
            var mode by mutableStateOf(InputMode.Touch)
            var windowFocused by mutableStateOf(true)
            val input = testInputModeManager({ mode })
            compose.setOkouContent {
                val window = LocalWindowInfo.current
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalWindowInfo provides
                        object : WindowInfo by window {
                            override val isWindowFocused: Boolean
                                get() = windowFocused
                        },
                ) {
                    Column {
                        BasicTextField(rememberTextFieldState("Draft"), Modifier.testTag("editor"))
                        TestModelAccounts(
                            state,
                            resetAccount = { state = state.copy(resetting = setOf(it.id)) },
                        )
                    }
                }
            }
            val editor = tag("editor")
            val reset = text("Reset usage")
            val row = text("active@example.test")
            fun open(openMode: InputMode) {
                onIdle { mode = openMode }
                if (openMode == InputMode.Keyboard) {
                    reset.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
                } else {
                    editor.focus(assertSuccess = false).assertIsFocused()
                    reset.assertIsNotFocused().performClick()
                }
                text("Cancel").assertIsDisplayed()
            }
            fun assertReturn(target: SemanticsNodeInteraction, returnMode: InputMode) {
                if (returnMode == InputMode.Keyboard) {
                    target.assertIsFocused()
                } else {
                    target.assertIsNotFocused()
                    onIdle { mode = InputMode.Keyboard }
                    target.assertIsNotFocused()
                }
            }
            val modes = listOf(InputMode.Touch, InputMode.Keyboard)
            for (openMode in modes) {
                for (returnMode in modes) {
                    open(openMode)
                    onIdle { windowFocused = false }
                    text("Cancel").performClick()
                    text("Cancel").assertDoesNotExist()
                    reset.assertIsNotFocused()
                    onIdle {
                        mode = returnMode
                        windowFocused = true
                    }
                    assertReturn(reset, returnMode)
                    if (openMode == InputMode.Touch && returnMode == InputMode.Touch) {
                        editor.assertIsFocused()
                    }

                    open(openMode)
                    confirmResetDialog()
                    text("Resetting…").assertIsNotFocused()
                    onIdle { mode = returnMode }
                    row.assertIsNotFocused()
                    onIdle { state = accountsState(account.copy(subscriptionResetCredits = 0L)) }
                    reset.assertDoesNotExist()
                    assertReturn(row, returnMode)
                    onIdle { state = accountsState(account) }
                    reset.assertIsNotFocused()
                }
            }
        }

    @Test
    fun resetReturnFollowsReconnectButRetiresOnAccountRemovalOrSettingsExit() =
        compose.withKeyboardInput {
            val account = account()
            var state by mutableStateOf(accountsState(account))
            var interactive by mutableStateOf(true)
            setModelAccounts(
                state = { state },
                interactive = { interactive },
                resetAccount = { state = state.copy(resetting = setOf(it.id)) },
            )
            val reset = text("Reset usage")
            reset.focus().press(Key.Enter)
            text("Cancel").assertIsDisplayed()
            onIdle { state = accountsState() }
            text("Cancel").assertDoesNotExist()
            onIdle { state = accountsState(account) }
            reset.assertIsNotFocused()

            reset.focus().press(Key.Enter)
            confirmResetDialog()
            text("Resetting…").assertExists()
            onIdle { interactive = false }
            onIdle { state = accountsState(account) }
            reset.assertIsNotFocused()
            onIdle { interactive = true }
            reset.assertIsNotFocused()

            reset.focus().press(Key.Enter)
            text("Cancel").assertIsDisplayed()
            onIdle { state = accountsState(account.copy(needsReconnect = true)) }
            text("Cancel").assertDoesNotExist()
            text("Reconnect").assertIsFocused()
        }

    @Test
    fun settingsFeedbackShowsNoticesForNothingToResetNoCreditAndFailure() =
        withSettingsModelEnv(
            "settings",
            admin = false,
            configure = { it.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L },
        ) { fixture, model ->
            val observedOutcomes = CopyOnWriteArrayList<String>()
            fun primaryAccount() =
                model.uiState.value.accounts.value.orEmpty().single {
                    it.id == SettingsApiFixture.primaryAccount
                }
            fun triggerReset(label: String, notice: String, outcome: String) {
                compose.runOnIdle { model.reset(primaryAccount()) }
                waitMainIdle(label) { nodeCount(hasText(notice)) == 1 }
                observedOutcomes += outcome
            }
            fun awaitSettled(label: String, extra: () -> Boolean = { true }) {
                advance(5_500)
                waitMainIdle(label) {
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
            waitMainIdle("Accounts load") { model.uiState.value.accounts.value != null }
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
            awaitSettled("No credit settled") { primaryAccount().subscriptionResetCredits == 0L }
            fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
            compose.runOnIdle {
                model.visible(null)
                model.visible(SettingsDestination.ModelAccounts)
            }
            waitMainIdle("Accounts reloaded with credits") {
                primaryAccount().subscriptionResetCredits == 2L
            }
            fixture.resetStatus = 500
            triggerReset("Failed reset snackbar", "Couldn’t reset usage.", "failed")
            assertEquals(listOf("nothingToReset", "noCredit", "failed"), observedOutcomes)
        }

    @Test
    fun accountWithoutVisibleIdentityOmitsFallbackNameWhileKeepingControls() {
        val state = accountsState(account(id = "codex-hidden", email = null))
        setModelAccounts({ state })
        assertMissing("Account 1", "codex-hidden")
        assertDisplayed(desc("Account 1"), text("Pro"))
        text("Reset usage").assertDisplayedAndClick()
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
        assertExists(text("ChatGPT"), text("Claude"))
        assertMissing("Google AI")
        compose.runOnIdle { state.value = accountsState(googleAi) }
        assertMissing("No model accounts connected")
        assertTrue(text("Google AI").bounds().top >= text("Claude").bounds().bottom)
        text("google@example.test").assertExists()
        text("Reconnect").performClick()
        assertEquals(listOf(ModelAccountProvider.GoogleAi to googleAi.id), connections)
        desc("Connect account · Google AI").assertDoesNotExist()
        compose.runOnIdle { state.value = accountsState(chatGpt, googleAi) }
        assertTrue(text("Google AI").bounds().top >= text("Claude").bounds().bottom)
        text("google@example.test").assertExists()
        onIdle { state.value = state.value.copy(accounts = SettingsRead(listOf(chatGpt))) }
        assertMissing("Google AI")
        assertExists(desc("Connect account · ChatGPT"), desc("Connect account · Claude"))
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
                    val updateUiState =
                        UpdateUiState(
                            installedVersion = "1.0.0",
                            check = UpdateCheck.Checked,
                            transfer = UpdateTransfer.Idle,
                            sdk = 35,
                        )
                    AppUpdateSettings(updateUiState, open = {})
                    SettingsRow("Inline override", {}, value = "Inline", valueBelowTitle = false)
                    SettingsRow("Stacked override", {}, value = "Below", valueBelowTitle = true)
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
            "animated-exit",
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
        val browser = TestBrowser()
        val snackbar = SnackbarHostState()
        compose.setContent {
            CompositionLocalProvider(LocalContext provides browser.launcher()) {
                OkouTheme {
                    Box(Modifier.fillMaxSize()) {
                        Column { DeveloperOptionsPage(snackbar, commitSha = sampleSha) }
                        WorkspaceFeedbackHost(snackbar, Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }
        text("Build commit").assertDisplayedAndClick()
        browser.assertCustomTab("https://github.com/okou-ai/okou/commit/$sampleSha")
        compose.runOnIdle { browser.failure = ActivityNotFoundException("No browser") }
        text("Build commit").performClick()
        assertDisplayed("Couldn’t open a browser.", "Build commit")
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h640dp", application = TestOkouApplication::class)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun developerOptionsWrapWithoutClippingAt320dpAnd200PercentFontScale() {
        compose.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                OkouTheme {
                    Column(Modifier.width(320.dp).verticalScroll(rememberScrollState())) {
                        DeveloperOptionsPage(remember { SnackbarHostState() }, sampleSha)
                    }
                }
            }
        }

        val shaLayout = unmergedText(sampleSha).assertIsDisplayed().textLayoutResult()
        assertEquals(sampleSha, shaLayout.layoutInput.text.text)
        val message =
            "Expected 40-char commit SHA to wrap across multiple lines at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount})"
        assertTrue(message, shaLayout.lineCount > 1)
        val reason =
            "Commit SHA should wrap rather than clip or ellipsize at 320dp / 200% font scale " +
                "(lines=${shaLayout.lineCount}, size=${shaLayout.size}, " +
                "overflowW=${shaLayout.didOverflowWidth}, overflowH=${shaLayout.didOverflowHeight})"
        assertFalse(reason, shaLayout.hasVisualOverflow)
        text("1min").scrollAndAssertDisplayed()
        assertTrue(text("1min").bounds().bottom <= text("7d").bounds().top)
        for (label in listOf("1min", "5min", "1h", "24h", "7d")) {
            text(label).scrollAndAssertDisplayed().assertIsNotEnabled()
            val node = text(label, useUnmergedTree = true).assertIsDisplayed()
            val layout = node.textLayoutResult()
            assertEquals(label, 1, layout.lineCount)
            assertFalse(label, layout.didOverflowHeight || layout.isLineEllipsized(0))
            // String semantics can rebuild a wider paragraph. Check the visible line itself.
            val visible = node.fetchSemanticsNode().boundsInRoot
            val fits = layout.getLineLeft(0) >= -1f && layout.getLineRight(0) <= visible.width + 1f
            assertTrue(label, fits)
            assertEquals(label, layout.size.height.toFloat(), visible.height, 1f)
        }
    }

    private fun accountsState(vararg items: SubItem) =
        WorkspaceSettingsState(accounts = SettingsRead(items.toList()))

    @Composable
    private fun ColumnScope.TestModelAccounts(
        state: WorkspaceSettingsState,
        activateAccount: (String) -> Unit = {},
        resetAccount: (SubItem) -> Unit = {},
        nowMillis: () -> Long = { fixedNowMillis },
    ) =
        ModelAccounts(
            "Test workspace",
            state,
            800.dp,
            activateAccount,
            resetAccount = resetAccount,
            nowMillis = nowMillis,
        )

    private fun setModelAccounts(
        state: () -> WorkspaceSettingsState,
        dark: () -> Boolean = { false },
        nowMillis: () -> Long = { fixedNowMillis },
        activateAccount: (String) -> Unit = {},
        resetAccount: (SubItem) -> Unit = {},
        onColors: ((ColorScheme) -> Unit)? = null,
        interactive: () -> Boolean = { true },
        lifecycleOwner: LifecycleOwner? = null,
    ) = compose.setContent {
        CompositionLocalProvider(
            LocalDestinationInteractive provides interactive(),
            LocalLifecycleOwner provides (lifecycleOwner ?: LocalLifecycleOwner.current),
        ) {
            OkouTheme(dark = dark()) {
                onColors?.invoke(MaterialTheme.colorScheme)
                Column(Modifier.width(360.dp)) {
                    TestModelAccounts(state(), activateAccount, resetAccount, nowMillis)
                }
            }
        }
    }

    private fun setConstrainedContent(
        windowWidth: () -> Int,
        fontScale: () -> Float,
        content: @Composable () -> Unit,
    ) = compose.setContent {
        val window = LocalWindowInfo.current
        val density = Density(LocalDensity.current.density, fontScale())
        val windowSize = with(density) { IntSize(windowWidth().dp.roundToPx(), 800.dp.roundToPx()) }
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

    private fun assertStandardRowsPlacement(stacked: Boolean) {
        assertPlacement("Language", "English", stacked = stacked)
        assertPlacement("Purchased credits", "1,234,567.89", stacked = stacked)
        val version = unmergedText("Current version: 1.0.0").bounds()
        val title = unmergedText("App updates").bounds()
        val status = unmergedText("Up to date").bounds()
        assertTrue(version.top >= title.bottom)
        if (stacked) {
            assertTrue(status.top >= version.bottom)
            assertEquals(title.left, status.left)
        } else {
            assertTrue(status.left >= title.right)
            assertTrue(status.top >= title.top && status.bottom <= version.bottom)
        }
        // The plan sits under the name, inset by the badge that holds it.
        assertPlacement("test@example.com", "Plus", stacked = true, valueInset = OkouSpace.six)
    }

    private fun assertPlacement(
        title: String,
        value: String,
        stacked: Boolean,
        valueInset: Dp = 0.dp,
    ) {
        val titleBounds = unmergedText(title).bounds()
        val valueBounds = unmergedText(value).bounds()
        if (stacked) {
            assertEquals(titleBounds.left + valueInset, valueBounds.left)
            assertTrue("$value belongs below $title", valueBounds.top >= titleBounds.bottom)
        } else {
            assertTrue("$value belongs beside $title", valueBounds.left >= titleBounds.right)
            val diagnostic = "$value belongs on the same row as $title"
            assertTrue(diagnostic, valueBounds.top < titleBounds.bottom)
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
        val preferences = PreferenceDataStoreFactory.create(scope = dataScope) { file }
        val defaultModelStore = DefaultModelStore(preferences, dataScope)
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
    ): Unit =
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api).apply(configure)
            val store = ViewModelStore()
            val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                block(fixture) { key, admin -> newSettingsModel(api, store, dataScope, key, admin) }
            } finally {
                compose.mainClock.autoAdvance = true
                store.clear()
                dataScope.cancel()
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
        withSettingsModelEnv(key = key, configure = configure) { fixture, model ->
            val activeDestination =
                mutableStateOf<SettingsDestination?>(SettingsDestination.CreditUsage)
            var mountedCount = 0
            compose.mainClock.autoAdvance = false
            compose.setContent {
                var mountedSettingsScenes by remember { mutableIntStateOf(0) }
                val settingsMounted = remember { { mountedSettingsScenes > 0 } }
                val destination = activeDestination.value
                val backStack =
                    if (destination != null)
                        listOf(HostRoute.Workspace, HostRoute.Settings(destination))
                    else listOf(HostRoute.Workspace)
                OkouTheme(dark = false) {
                    WorkspaceSettingsVisibility(model, destination, settingsMounted)
                    OkouNavDisplay(backStack, modifier = Modifier.fillMaxSize()) { route ->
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
                                            ModelUsagePage("Acme", model.modelUsage, "UTC")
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
        check: () -> Boolean,
    ) =
        compose.waitUntil(conditionDescription = label, timeoutMillis = 5_000) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idle()
            if (!compose.mainClock.autoAdvance) advanceFrame()
            check()
        }

    private fun confirmResetDialog() =
        node(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
            .performClick()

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
