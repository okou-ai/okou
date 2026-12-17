package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsApiFixture
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem as SubItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework as SubFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionCredits as SubCredits
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsage as SubUsage
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour as SubFiveHour
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly as SubWeekly
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType as SubType
import ai.okou.android.state.SettingsDestination
import android.icu.util.Calendar
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelStore
import androidx.test.platform.app.InstrumentationRegistry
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class ModelAccountResetUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val temporary = TemporaryFolder()

    private val fixedNowMillis = 1_765_000_000_000L // 2025-12-06T05:46:40Z
    private val futureExpiry = "2025-12-08T12:00:00Z"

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
        compose.onNode(hasText("Resets available") and hasText("2")).assertExists()
        compose.onNode(hasText("Resets available") and hasText("1")).assertExists()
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
                val layouts = mutableListOf<TextLayoutResult>()
                compose.onNodeWithText("Expires", substring = true).performSemanticsAction(
                    SemanticsActions.GetTextLayoutResult,
                ) {
                    assertTrue(label, it(layouts))
                }
                val layout = layouts.single()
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

        val resetButton = compose.onNodeWithText("Reset usage")
        val dialogWarning = compose.onNodeWithText("This cannot be undone.", substring = true)
        val restingBounds = resetButton.getUnclippedBoundsInRoot()
        resetButton.assertIsEnabled().performClick()
        compose
            .onNodeWithText(
                "Use 1 reset credit to reset current usage windows for standby@example.test (2 remaining). This cannot be undone.",
            )
            .assertIsDisplayed()
        assertTrue(activated.isEmpty())

        compose.onNodeWithText("Cancel").performClick()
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

        val resettingNode =
            compose.onNodeWithText("Resetting…").assertIsDisplayed().assertIsNotEnabled()
        val resettingBounds = resettingNode.getUnclippedBoundsInRoot()
        assertEquals(
            restingBounds.right - restingBounds.left,
            resettingBounds.right - resettingBounds.left,
        )
        assertEquals(
            restingBounds.bottom - restingBounds.top,
            resettingBounds.bottom - resettingBounds.top,
        )
    }

    @Test
    fun modelAccountDetailsStackAtNarrowWidthAndLargeFontInBothThemes() {
        val width = mutableIntStateOf(360)
        val fontScale = mutableFloatStateOf(1.0f)
        val dark = mutableStateOf(false)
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

        compose.setContent {
            val window = LocalWindowInfo.current
            val density = Density(LocalDensity.current.density, fontScale.floatValue)
            val windowSize =
                with(density) { IntSize(width.intValue.dp.roundToPx(), 800.dp.roundToPx()) }
            CompositionLocalProvider(
                LocalDensity provides density,
                LocalWindowInfo provides
                    object : WindowInfo by window {
                        override val containerSize = windowSize
                    },
            ) {
                OkouTheme(dark = dark.value) {
                    Column(Modifier.width(width.intValue.dp).padding(horizontal = 24.dp)) {
                        TestModelAccounts(state.value)
                    }
                }
            }
        }

        fun textBounds(
            text: String,
            substring: Boolean = false,
            unmerged: Boolean = false,
            displayed: Boolean = false,
        ) =
            compose
                .onNodeWithText(text, substring = substring, useUnmergedTree = unmerged)
                .also { if (displayed) it.assertIsDisplayed() }
                .getUnclippedBoundsInRoot()

        val inlineMeta = textBounds("Resets available")
        val inlineAction = textBounds("Reset usage")
        val shortQuota = compose.onNodeWithContentDescription("5-hour quota")
        val weeklyQuota = compose.onNodeWithContentDescription("Weekly quota")
        assertTrue(
            shortQuota.getUnclippedBoundsInRoot().right <=
                weeklyQuota.getUnclippedBoundsInRoot().left,
        )
        assertTrue(inlineAction.top >= inlineMeta.bottom)
        assertTrue(inlineAction.bottom - inlineAction.top >= 48.dp)

        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val tag = "dark=$isDark"
            val email = textBounds("active@example.test", unmerged = true)
            val plan = textBounds("Pro", unmerged = true)
            val short = shortQuota.getUnclippedBoundsInRoot()
            val weekly = weeklyQuota.getUnclippedBoundsInRoot()
            val shortLabel = textBounds("5-hour quota")
            val weeklyLabel = textBounds("Weekly quota")
            val credits = textBounds("ChatGPT credits", substring = true, displayed = true)
            val stackedMeta = textBounds("Resets available")
            val stackedExpiry = textBounds("Expires", substring = true)
            val stackedAction = textBounds("Reset usage", displayed = true)
            assertTrue(tag, email.bottom <= plan.top)
            assertTrue(tag, plan.left >= email.left && plan.right <= short.right)
            assertEquals(tag, email.left, short.left)
            assertEquals(tag, short.left, weekly.left)
            assertEquals(tag, short.right, weekly.right)
            assertTrue(tag, shortLabel.bottom <= weeklyLabel.top)
            assertTrue(tag, weeklyLabel.bottom <= credits.top)
            assertTrue(tag, stackedExpiry.top >= stackedMeta.bottom)
            assertTrue(tag, stackedAction.top >= stackedExpiry.bottom)
            assertTrue(tag, stackedAction.right <= 296.dp)
            assertTrue(tag, stackedAction.bottom - stackedAction.top >= 48.dp)
        }

        val dualQuota = weeklyQuota.getUnclippedBoundsInRoot()
        compose.runOnIdle {
            state.value = accountsState(codex.copy(subscriptionUsage = usage.copy(fiveHour = null)))
        }
        shortQuota.assertDoesNotExist()
        val singleQuota = weeklyQuota.getUnclippedBoundsInRoot()
        assertEquals(dualQuota.left, singleQuota.left)
        assertEquals(dualQuota.right, singleQuota.right)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun keyboardFocusReturnsOnCancelAndTransfersToAccountRowWhenLastCreditExhausts() {
        val codex = account()
        val state = mutableStateOf(accountsState(codex))
        fun setCredits(credits: Long) = compose.runOnIdle {
            state.value = accountsState(codex.copy(subscriptionResetCredits = credits))
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            setModelAccounts(
                state = { state.value },
                resetAccount = { id -> state.value = state.value.copy(resetting = setOf(id)) },
            )

            val accountRow = compose.onNodeWithText("active@example.test")
            val resetButton = compose.onNodeWithText("Reset usage")

            // Focus the account row, then Tab onto the Reset usage button.
            accountRow.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
            accountRow.assertIsFocused().performKeyInput { pressKey(Key.Tab) }
            resetButton.assertIsFocused()

            // Open confirmation and cancel -> focus remains on Reset usage.
            resetButton.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithText("Cancel").performClick()
            resetButton.assertIsFocused()

            // Open confirmation and confirm (2 -> 1) -> focus returns to Reset usage.
            resetButton.performKeyInput { pressKey(Key.Enter) }
            confirmResetDialog()
            compose.onNodeWithText("Resetting…").assertExists()
            setCredits(1L)
            resetButton.assertIsEnabled().assertIsFocused()

            // Open confirmation and confirm (1 -> 0) -> focus transfers to the account row.
            resetButton.performKeyInput { pressKey(Key.Enter) }
            confirmResetDialog()
            compose.onNodeWithText("Resetting…").assertExists()
            setCredits(0L)
            resetButton.assertDoesNotExist()
            accountRow.assertIsFocused()

            // If Reset usage is focused directly (no dialog open) and a background refresh drops
            // credits to 0, focus still transfers cleanly to the account row on detach.
            setCredits(1L)
            accountRow.performKeyInput { pressKey(Key.Tab) }
            resetButton.assertIsFocused()
            setCredits(0L)
            resetButton.assertDoesNotExist()
            accountRow.assertIsFocused()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun settingsFeedbackShowsNoticesForNothingToResetNoCreditAndFailure() {
        val store = ViewModelStore()
        val dataScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        ChatListApiFixture().use { api ->
            val fixture = SettingsApiFixture(api)
            fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
            val file = temporary.newFolder().resolve("default-model.preferences_pb")
            val defaultModelStore =
                DefaultModelStore(
                    PreferenceDataStoreFactory.create(scope = dataScope) { file },
                    dataScope,
                )
            val model =
                WorkspaceSettingsModel(
                        api.service,
                        api.identity,
                        defaultModelStore,
                        false,
                        { false },
                        { true },
                        { throw it },
                    )
                    .also { store.put("settings", it) }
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
                compose.mainClock.advanceTimeBy(5_500)
                waitUntilMainIdle(label) {
                    model.uiState.value.actionFailures.isEmpty() &&
                        model.uiState.value.resetting.isEmpty() &&
                        extra()
                }
            }
            try {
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
            } finally {
                store.clear()
                dataScope.cancel()
            }
        }
    }

    @Test
    fun accountWithoutVisibleIdentityOmitsFallbackNameWhileKeepingControls() {
        val state = accountsState(account(id = "codex-hidden", email = null))
        setModelAccounts({ state })

        compose.onNodeWithText("Account 1").assertDoesNotExist()
        compose.onNodeWithText("codex-hidden").assertDoesNotExist()
        compose.onNodeWithContentDescription("Account 1").assertIsDisplayed()
        compose.onNodeWithText("Pro").assertIsDisplayed()
        compose.onNodeWithText("Reset usage").assertIsDisplayed().performClick()
        compose
            .onNodeWithText(
                "Use 1 reset credit to reset current usage windows for ChatGPT (2 remaining). This cannot be undone.",
            )
            .assertIsDisplayed()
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
            {},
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
    ) {
        compose.setContent {
            OkouTheme(dark = dark()) {
                onColors?.invoke(MaterialTheme.colorScheme)
                Column(Modifier.width(360.dp)) {
                    TestModelAccounts(state(), activateAccount, resetAccount, nowMillis)
                }
            }
        }
    }

    private fun confirmResetDialog() =
        compose
            .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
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
            planType = "pro",
            needsReconnect = needsReconnect,
            lastRefreshErrorCode = null,
            subscriptionResetSupported = resetSupported,
            subscriptionResetCredits = resetCredits,
            subscriptionResetCreditsNextExpiresAt = resetExpiry,
        )
}
