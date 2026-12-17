package ai.okou.android.settings

import ai.okou.android.ChatListApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.SettingsApiFixture
import ai.okou.android.WorkspaceFeedbackTimeout
import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionCredits
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsage
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.state.SettingsDestination
import android.icu.util.Calendar
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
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

    @Test
    fun eligibilityMatrixAndExpirationVisibilityInModelAccounts() {
        val activeCodex =
            account(
                id = "codex-active",
                email = "active@example.test",
                active = true,
                resetSupported = true,
                resetCredits = 2L,
                resetExpiry = "2025-12-08T12:00:00Z",
            )
        val standbyCodexPastExpiry =
            account(
                id = "codex-standby",
                email = "standby@example.test",
                active = false,
                resetSupported = true,
                resetCredits = 1L,
                resetExpiry = "2025-12-05T12:00:00Z",
            )
        val zeroCodex =
            account(
                id = "codex-zero",
                email = "zero@example.test",
                active = false,
                resetSupported = true,
                resetCredits = 0L,
                resetExpiry = "2025-12-08T12:00:00Z",
            )
        val reconnectCodex =
            account(
                id = "codex-reconnect",
                email = "reconnect@example.test",
                active = false,
                needsReconnect = true,
                resetSupported = true,
                resetCredits = 3L,
                resetExpiry = "2025-12-08T12:00:00Z",
            )
        val claude =
            account(
                id = "claude",
                email = "claude@example.test",
                type = RecoverySubscriptionsSubscriptionsItemType.CLAUDE_CODE_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CLAUDE_CODE,
                active = true,
                resetSupported = false,
                resetCredits = 5L,
            )
        val googleAi =
            account(
                id = "google",
                email = "google@example.test",
                type = RecoverySubscriptionsSubscriptionsItemType.ANTIGRAVITY,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                active = true,
                resetSupported = false,
                resetCredits = 5L,
            )
        val state =
            WorkspaceSettingsState(
                accounts =
                    SettingsRead(
                        listOf(
                            activeCodex,
                            standbyCodexPastExpiry,
                            zeroCodex,
                            reconnectCodex,
                            claude,
                            googleAi,
                        ),
                    ),
            )

        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = state,
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        openOnWeb = {},
                        nowMillis = { fixedNowMillis },
                    )
                }
            }
        }

        compose.onAllNodesWithText("Resets available").assertCountEquals(2)
        compose.onNode(hasText("Resets available") and hasText("2")).assertExists()
        compose.onNode(hasText("Resets available") and hasText("1")).assertExists()
        compose.onAllNodesWithText("Reset usage").assertCountEquals(2)
        compose.onAllNodesWithText("Expires", substring = true).assertCountEquals(1)
    }

    @Test
    fun expirationWithin24HoursUsesErrorMediumTextInLightAndDarkThemes() {
        val localAnchor =
            Calendar.getInstance(Locale.US).apply {
                set(2025, Calendar.DECEMBER, 6, 23, 0, 0)
                set(Calendar.MILLISECOND, 0)
            }
        val anchorNowMillis = localAnchor.timeInMillis
        val anchorInstant = Instant.fromEpochMilliseconds(anchorNowMillis)
        val sameDayImminent = (anchorInstant + 30.minutes).toString()
        val crossMidnightImminent = (anchorInstant + 2.hours).toString()
        val exact24hImminent = (anchorInstant + 24.hours).toString()
        val beyond24h = (anchorInstant + 24.hours + 1.minutes).toString()

        val dark = mutableStateOf(false)
        val expiry = mutableStateOf(sameDayImminent)
        var resolvedColors: ColorScheme? = null

        compose.setContent {
            OkouTheme(dark = dark.value) {
                resolvedColors = MaterialTheme.colorScheme
                val codex =
                    account(
                        id = "codex-active",
                        email = "active@example.test",
                        active = true,
                        resetSupported = true,
                        resetCredits = 2L,
                        resetExpiry = expiry.value,
                    )
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = WorkspaceSettingsState(accounts = SettingsRead(listOf(codex))),
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        openOnWeb = {},
                        nowMillis = { anchorNowMillis },
                    )
                }
            }
        }

        fun expiryLayout(): TextLayoutResult {
            val layouts = mutableListOf<TextLayoutResult>()
            compose.onNodeWithText("Expires", substring = true).performSemanticsAction(
                SemanticsActions.GetTextLayoutResult,
            ) {
                assertTrue(it(layouts))
            }
            return layouts.single()
        }

        val seenSchemes = mutableListOf<ColorScheme>()
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            compose.waitForIdle()
            val colors = requireNotNull(resolvedColors)
            seenSchemes += colors
            assertNotEquals(colors.error, colors.onSurfaceVariant)

            compose.runOnIdle { expiry.value = sameDayImminent }
            val sameDayLayout = expiryLayout()
            assertTrue(sameDayLayout.layoutInput.text.text.contains("today"))
            assertEquals(colors.error, sameDayLayout.layoutInput.style.color)
            assertEquals(FontWeight.Medium, sameDayLayout.layoutInput.style.fontWeight)
            assertEquals("tnum", sameDayLayout.layoutInput.style.fontFeatureSettings)

            compose.runOnIdle { expiry.value = crossMidnightImminent }
            val crossMidnightLayout = expiryLayout()
            assertFalse(crossMidnightLayout.layoutInput.text.text.contains("today"))
            assertEquals(colors.error, crossMidnightLayout.layoutInput.style.color)
            assertEquals(FontWeight.Medium, crossMidnightLayout.layoutInput.style.fontWeight)
            assertEquals("tnum", crossMidnightLayout.layoutInput.style.fontFeatureSettings)

            compose.runOnIdle { expiry.value = exact24hImminent }
            val exact24hLayout = expiryLayout()
            assertEquals(colors.error, exact24hLayout.layoutInput.style.color)
            assertEquals(FontWeight.Medium, exact24hLayout.layoutInput.style.fontWeight)
            assertEquals("tnum", exact24hLayout.layoutInput.style.fontFeatureSettings)

            compose.runOnIdle { expiry.value = beyond24h }
            val beyond24hLayout = expiryLayout()
            assertEquals(colors.onSurfaceVariant, beyond24hLayout.layoutInput.style.color)
            assertEquals(FontWeight.Normal, beyond24hLayout.layoutInput.style.fontWeight)
            assertEquals("tnum", beyond24hLayout.layoutInput.style.fontFeatureSettings)
        }
        assertNotEquals(seenSchemes[0].error, seenSchemes[1].error)
    }

    @Test
    fun confirmationDialogCancelAndConfirmDoNotSwitchAccountAndKeepSlotSizeStable() {
        val activeCodex =
            account(
                id = "codex-active",
                email = "active@example.test",
                active = true,
                resetSupported = true,
                resetCredits = 0L,
            )
        val standbyCodex =
            account(
                id = "codex-standby",
                email = "standby@example.test",
                active = false,
                resetSupported = true,
                resetCredits = 2L,
                resetExpiry = "2025-12-08T12:00:00Z",
            )
        val state =
            mutableStateOf(
                WorkspaceSettingsState(accounts = SettingsRead(listOf(activeCodex, standbyCodex))),
            )
        val activated = mutableListOf<String>()
        val resets = mutableListOf<String>()

        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = state.value,
                        viewportHeight = 800.dp,
                        activateAccount = { activated += it },
                        openOnWeb = {},
                        resetAccount = { id ->
                            resets += id
                            state.value = state.value.copy(resetting = state.value.resetting + id)
                        },
                        nowMillis = { fixedNowMillis },
                    )
                }
            }
        }

        val restingBounds = compose.onNodeWithText("Reset usage").getUnclippedBoundsInRoot()
        compose.onNodeWithText("Reset usage").assertIsEnabled().performClick()
        compose
            .onNodeWithText(
                "Use 1 reset credit to reset current usage windows for standby@example.test (2 remaining). This cannot be undone.",
            )
            .assertIsDisplayed()
        assertTrue(activated.isEmpty())

        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("This cannot be undone.", substring = true).assertDoesNotExist()
        assertTrue(resets.isEmpty())

        // Losing eligibility while the dialog is open closes it and clears the armed target so a
        // later refresh restoring positive credits does not reopen the dialog unexpectedly.
        compose.onNodeWithText("Reset usage").performClick()
        compose.onNodeWithText("This cannot be undone.", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            state.value =
                WorkspaceSettingsState(
                    accounts =
                        SettingsRead(
                            listOf(activeCodex, standbyCodex.copy(subscriptionResetCredits = 0L)),
                        ),
                )
        }
        compose.onNodeWithText("This cannot be undone.", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            state.value =
                WorkspaceSettingsState(accounts = SettingsRead(listOf(activeCodex, standbyCodex)))
        }
        compose.onNodeWithText("This cannot be undone.", substring = true).assertDoesNotExist()

        compose.onNodeWithText("Reset usage").performClick()
        compose
            .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
            .performClick()
        compose.onNodeWithText("This cannot be undone.", substring = true).assertDoesNotExist()
        assertEquals(listOf("codex-standby"), resets)
        assertTrue(activated.isEmpty())

        val resettingNode = compose.onNodeWithText("Resetting…")
        resettingNode.assertIsDisplayed().assertIsNotEnabled()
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
            RecoverySubscriptionsSubscriptionsItemSubscriptionUsage(
                fiveHour =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsageFiveHour(
                        usedPercent = null,
                        remainingPercent = 75.0,
                        resetAt = null,
                        windowSeconds = 18_000.0,
                    ),
                weekly =
                    RecoverySubscriptionsSubscriptionsItemSubscriptionUsageWeekly(
                        usedPercent = null,
                        remainingPercent = 60.0,
                        resetAt = null,
                        windowSeconds = 604_800.0,
                    ),
            )
        val codex =
            account(
                    id = "codex-active",
                    email = "active@example.test",
                    active = true,
                    resetSupported = true,
                    resetCredits = 2L,
                    resetExpiry = "2025-12-08T12:00:00Z",
                )
                .copy(
                    subscriptionUsage = usage,
                    subscriptionCredits =
                        CanonicalOptional.Present(
                            RecoverySubscriptionsSubscriptionsItemSubscriptionCredits(
                                balance = 12.5,
                                unlimited = false,
                            ),
                        ),
                )
        val state = mutableStateOf(WorkspaceSettingsState(accounts = SettingsRead(listOf(codex))))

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
                        ModelAccounts(
                            workspace = "Test workspace",
                            state = state.value,
                            viewportHeight = 800.dp,
                            activateAccount = {},
                            openOnWeb = {},
                            nowMillis = { fixedNowMillis },
                        )
                    }
                }
            }
        }

        val inlineMeta = compose.onNodeWithText("Resets available").getUnclippedBoundsInRoot()
        val inlineAction = compose.onNodeWithText("Reset usage").getUnclippedBoundsInRoot()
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
            val email =
                compose
                    .onNodeWithText("active@example.test", useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            val plan =
                compose.onNodeWithText("Pro", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val short = shortQuota.getUnclippedBoundsInRoot()
            val weekly = weeklyQuota.getUnclippedBoundsInRoot()
            val shortLabel = compose.onNodeWithText("5-hour quota").getUnclippedBoundsInRoot()
            val weeklyLabel = compose.onNodeWithText("Weekly quota").getUnclippedBoundsInRoot()
            val credits =
                compose
                    .onNodeWithText("ChatGPT credits", substring = true)
                    .assertIsDisplayed()
                    .getUnclippedBoundsInRoot()
            val stackedMeta = compose.onNodeWithText("Resets available").getUnclippedBoundsInRoot()
            val stackedExpiry =
                compose.onNodeWithText("Expires", substring = true).getUnclippedBoundsInRoot()
            val stackedAction =
                compose.onNodeWithText("Reset usage").assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue(email.bottom <= plan.top)
            assertTrue(plan.left >= email.left && plan.right <= short.right)
            assertEquals(email.left, short.left)
            assertEquals(short.left, weekly.left)
            assertEquals(short.right, weekly.right)
            assertTrue(shortLabel.bottom <= weeklyLabel.top)
            assertTrue(weeklyLabel.bottom <= credits.top)
            assertTrue(stackedExpiry.top >= stackedMeta.bottom)
            assertTrue(stackedAction.top >= stackedExpiry.bottom)
            assertTrue(stackedAction.right <= 296.dp)
            assertTrue(stackedAction.bottom - stackedAction.top >= 48.dp)
        }

        val dualQuota = weeklyQuota.getUnclippedBoundsInRoot()
        compose.runOnIdle {
            val weeklyOnly = codex.copy(subscriptionUsage = usage.copy(fiveHour = null))
            state.value = WorkspaceSettingsState(accounts = SettingsRead(listOf(weeklyOnly)))
        }
        shortQuota.assertDoesNotExist()
        val singleQuota = weeklyQuota.getUnclippedBoundsInRoot()
        assertEquals(dualQuota.left, singleQuota.left)
        assertEquals(dualQuota.right, singleQuota.right)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun keyboardFocusReturnsOnCancelAndTransfersToAccountRowWhenLastCreditExhausts() {
        val codex =
            account(
                id = "codex-active",
                email = "active@example.test",
                active = true,
                resetSupported = true,
                resetCredits = 2L,
            )
        val state = mutableStateOf(WorkspaceSettingsState(accounts = SettingsRead(listOf(codex))))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            compose.activityRule.scenario.recreate()
            compose.setContent {
                OkouTheme(dark = false) {
                    Column(Modifier.width(360.dp)) {
                        ModelAccounts(
                            workspace = "Test workspace",
                            state = state.value,
                            viewportHeight = 800.dp,
                            activateAccount = {},
                            openOnWeb = {},
                            resetAccount = { id ->
                                state.value = state.value.copy(resetting = setOf(id))
                            },
                            nowMillis = { fixedNowMillis },
                        )
                    }
                }
            }

            // Focus the account row, then Tab onto the Reset usage button.
            compose.onNodeWithText("active@example.test").performSemanticsAction(
                SemanticsActions.RequestFocus,
            ) {
                assertTrue(it())
            }
            compose.onNodeWithText("active@example.test").assertIsFocused().performKeyInput {
                pressKey(Key.Tab)
            }
            compose.onNodeWithText("Reset usage").assertIsFocused()

            // Open confirmation and cancel -> focus remains on Reset usage.
            compose.onNodeWithText("Reset usage").performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Reset usage").assertIsFocused()

            // Open confirmation and confirm (2 -> 1) -> focus returns to Reset usage.
            compose.onNodeWithText("Reset usage").performKeyInput { pressKey(Key.Enter) }
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .performClick()
            compose.onNodeWithText("Resetting…").assertExists()

            compose.runOnIdle {
                state.value =
                    WorkspaceSettingsState(
                        accounts = SettingsRead(listOf(codex.copy(subscriptionResetCredits = 1L))),
                    )
            }
            compose.onNodeWithText("Reset usage").assertIsEnabled().assertIsFocused()

            // Open confirmation and confirm (1 -> 0) -> focus transfers to the account row.
            compose.onNodeWithText("Reset usage").performKeyInput { pressKey(Key.Enter) }
            compose
                .onNode(hasText("Reset usage") and hasClickAction() and hasAnyAncestor(isDialog()))
                .performClick()
            compose.onNodeWithText("Resetting…").assertExists()

            compose.runOnIdle {
                state.value =
                    WorkspaceSettingsState(
                        accounts = SettingsRead(listOf(codex.copy(subscriptionResetCredits = 0L))),
                    )
            }
            compose.onNodeWithText("Reset usage").assertDoesNotExist()
            compose.onNodeWithText("active@example.test").assertIsFocused()

            // If Reset usage is focused directly (no dialog open) and a background refresh drops
            // credits to 0, focus still transfers cleanly to the account row on detach.
            compose.runOnIdle {
                state.value =
                    WorkspaceSettingsState(
                        accounts = SettingsRead(listOf(codex.copy(subscriptionResetCredits = 1L))),
                    )
            }
            compose.onNodeWithText("active@example.test").performKeyInput { pressKey(Key.Tab) }
            compose.onNodeWithText("Reset usage").assertIsFocused()
            compose.runOnIdle {
                state.value =
                    WorkspaceSettingsState(
                        accounts = SettingsRead(listOf(codex.copy(subscriptionResetCredits = 0L))),
                    )
            }
            compose.onNodeWithText("Reset usage").assertDoesNotExist()
            compose.onNodeWithText("active@example.test").assertIsFocused()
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
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            WorkspaceSettingsModel(
                                api.service,
                                api.identity,
                                defaultModelStore,
                                false,
                                { false },
                                { true },
                                { throw it },
                            )
                        }
                    },
                )[WorkspaceSettingsModel::class.java]
            val observedOutcomes = CopyOnWriteArrayList<String>()
            try {
                compose.setContent {
                    val snackbar = remember { SnackbarHostState() }
                    WorkspaceFeedbackTimeout(snackbar)
                    OkouTheme(dark = false) {
                        Box {
                            SnackbarHost(snackbar)
                            WorkspaceSettingsVisibility(model, SettingsDestination.ModelAccounts)
                            WorkspaceSettingsFeedback(
                                model = model,
                                preferences = null,
                                snackbar = snackbar,
                                destination = SettingsDestination.ModelAccounts,
                            )
                        }
                    }
                }
                waitUntilMainIdle("Accounts load", 10_000) {
                    model.uiState.value.accounts.value != null
                }

                fixture.resetOutcome = "nothingToReset"
                compose.runOnIdle { model.reset(SettingsApiFixture.primaryAccount) }
                waitUntilMainIdle("Nothing to reset snackbar", 10_000) {
                    compose
                        .onAllNodesWithText("Usage doesn’t need resetting right now.")
                        .fetchSemanticsNodes()
                        .size == 1
                }
                observedOutcomes += "nothingToReset"
                compose.mainClock.advanceTimeBy(5_500)
                waitUntilMainIdle("Nothing to reset settled", 10_000) {
                    model.uiState.value.actionFailures.isEmpty() &&
                        model.uiState.value.resetting.isEmpty()
                }

                fixture.resetOutcome = "noCredit"
                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 0L
                compose.runOnIdle { model.reset(SettingsApiFixture.primaryAccount) }
                waitUntilMainIdle("No credit snackbar", 10_000) {
                    compose
                        .onAllNodesWithText("No reset credits available.")
                        .fetchSemanticsNodes()
                        .size == 1
                }
                observedOutcomes += "noCredit"
                compose.mainClock.advanceTimeBy(5_500)
                waitUntilMainIdle("No credit settled", 10_000) {
                    model.uiState.value.actionFailures.isEmpty() &&
                        model.uiState.value.resetting.isEmpty() &&
                        model.uiState.value.accounts.value
                            .orEmpty()
                            .single { it.id == SettingsApiFixture.primaryAccount }
                            .subscriptionResetCredits == 0L
                }

                fixture.resetCreditsByAccount[SettingsApiFixture.primaryAccount] = 2L
                compose.runOnIdle {
                    model.visible(null)
                    model.visible(SettingsDestination.ModelAccounts)
                }
                waitUntilMainIdle("Accounts reloaded with credits", 10_000) {
                    model.uiState.value.accounts.value
                        .orEmpty()
                        .single { it.id == SettingsApiFixture.primaryAccount }
                        .subscriptionResetCredits == 2L
                }
                fixture.resetStatus = 500
                compose.runOnIdle { model.reset(SettingsApiFixture.primaryAccount) }
                waitUntilMainIdle("Failed reset snackbar", 10_000) {
                    compose
                        .onAllNodesWithText("Couldn’t reset usage.")
                        .fetchSemanticsNodes()
                        .size == 1
                }
                observedOutcomes += "failed"
                assertEquals(listOf("nothingToReset", "noCredit", "failed"), observedOutcomes)
            } finally {
                store.clear()
                dataScope.cancel()
            }
        }
    }

    @Test
    fun accountWithoutVisibleIdentityOmitsFallbackNameWhileKeepingControls() {
        val hiddenCodex =
            account(
                id = "codex-hidden",
                email = null,
                active = true,
                resetSupported = true,
                resetCredits = 2L,
            )
        val state = WorkspaceSettingsState(accounts = SettingsRead(listOf(hiddenCodex)))

        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(360.dp)) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = state,
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        openOnWeb = {},
                        nowMillis = { fixedNowMillis },
                    )
                }
            }
        }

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

    private fun waitUntilMainIdle(
        conditionDescription: String,
        timeoutMillis: Long,
        condition: () -> Boolean,
    ) {
        compose.waitUntil(conditionDescription, timeoutMillis) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }

    private fun account(
        id: String,
        email: String?,
        type: RecoverySubscriptionsSubscriptionsItemType =
            RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
        framework: RecoverySubscriptionsSubscriptionsItemFramework =
            RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
        active: Boolean = false,
        needsReconnect: Boolean = false,
        resetSupported: Boolean? = null,
        resetCredits: Long? = null,
        resetExpiry: String? = null,
    ) =
        RecoverySubscriptionsSubscriptionsItem(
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
