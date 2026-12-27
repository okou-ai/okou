package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.settings.CreditUsageKind as Kind
import ai.okou.android.settings.CreditUsagePagination as Pagination
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

internal class CreditUsageLayoutTest : SettingsLayoutFixture() {

    @Test
    fun breakdownReturnsToTheThreadOrMemberInTheModeWhenTheWindowRegainsFocus() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            val member = TeamMemberUsageItem("user-1", "alex@okou.ai", 120.5, listOf(sonnet(120.5)))
            val period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z")
            var state by mutableStateOf(sampleMineState())
            var focused by mutableStateOf(true)
            var mode by mutableStateOf(InputMode.Touch)
            val input = testInputModeManager({ mode })
            compose.setScaledContent {
                val window = LocalWindowInfo.current
                CompositionLocalProvider(
                    LocalInputModeManager provides input,
                    LocalWindowInfo provides
                        object : WindowInfo by window {
                            override val isWindowFocused: Boolean
                                get() = focused
                        },
                ) {
                    CreditUsageContent(
                        workspaceName = "Acme",
                        state = state,
                        showTeamTab = true,
                        orgMembers =
                            listOf(
                                WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen"),
                            ),
                        onSelectTab = {
                            state = teamState(TeamUsageSnapshot(period, listOf(member)))
                        },
                        onSelectRange = {},
                        onOpenChat = {},
                    )
                }
            }

            fun checkReturn(tab: String, title: String, returnMode: InputMode) {
                text(tab).performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
                val row = text(title)
                row.performScrollTo().performClick()
                compose.runOnIdle { focused = false }
                text("Close").performClick()
                row.assertIsNotFocused()
                compose.runOnIdle {
                    mode = returnMode
                    focused = true
                }
                if (returnMode == InputMode.Keyboard) row.assertIsFocused()
                else {
                    row.assertIsNotFocused()
                    compose.runOnIdle { mode = InputMode.Keyboard }
                    row.assertIsNotFocused()
                }
            }
            checkReturn("My usage", "Quarterly forecast", InputMode.Keyboard)
            text("Team usage").performClick()
            checkReturn("Team usage", "Alex Chen", InputMode.Touch)
            checkReturn("Team usage", "Alex Chen", InputMode.Keyboard)
        }

    @Test
    fun memberViewOmitsTabsOpensBreakdownSheetAndShowsLoadMoreTailFailure() {
        var openedChatId: String? = null
        val mineState = sampleMineState(loadMoreFailed = true)
        renderUsage(state = mineState, showTeamTab = false, onOpenChat = { openedChatId = it })

        text("My usage").assertDoesNotExist()
        text("Team usage").assertDoesNotExist()
        text("Total credits", useUnmergedTree = true).assertIsDisplayed()
        text("Couldn’t load more").performScrollTo().assertIsDisplayed()

        // Navigable thread shows breakdown sheet with Open chat button.
        text("Quarterly forecast", substring = true).performScrollTo().performClick()
        assertModelsBreakdown(stacked = false)
        text("Claude Sonnet 4", useUnmergedTree = true).assertIsDisplayed()
        text("Data Search", useUnmergedTree = true).assertIsDisplayed()
        text("Open chat").performClick()
        assertEquals("thread-1", openedChatId)

        // Unavailable thread opens breakdown sheet without Open chat button.
        text("Unavailable thread", substring = true).performScrollTo().performClick()
        text("GPT Image 2", useUnmergedTree = true).assertIsDisplayed()
        text("Open chat").assertDoesNotExist()
        text("Close").performClick()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-392dpi")
    fun stackedBreakdownAmountAlignsWithItsLabelAtFractionalDensity() {
        renderUsage(sampleMineState(), showTeamTab = false)
        text("Quarterly forecast").performScrollTo().performClick()

        assertModelsBreakdown(stacked = true)
    }

    private fun assertModelsBreakdown(stacked: Boolean) {
        compose.onNode(hasText("Models") and hasText("100.5")).assertTextEquals("Models", "100.5")

        // The legend repeats the label and the provider row repeats the amount.
        fun bounds(text: String, sibling: String) =
            compose
                .onNode(hasText(text) and hasAnySibling(hasText(sibling)), useUnmergedTree = true)
                .getUnclippedBoundsInRoot()

        val label = bounds("Models", "100.5")
        val amount = bounds("100.5", "Models")
        if (stacked) {
            assertTrue(amount.top >= label.bottom)
            assertEquals(label.left, amount.left)
        } else {
            assertTrue(amount.left >= label.right)
            assertEquals(label.top, amount.top)
        }
    }

    @Test
    fun adminTeamTabShowsNoBillingPeriodEmptyState() {
        renderUsage(teamState(TeamUsageSnapshot(null, emptyList())), showTeamTab = true)

        text("My usage").assertIsDisplayed()
        text("Team usage").assertIsDisplayed()
        text("No active billing period.").assertIsDisplayed()
        text("Team usage appears once a billing period starts.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "de-w400dp-h800dp-mdpi")
    fun unavailableThreadUsesLocalizedCopyEvenWhenServerSendsEnglishLiteral() {
        renderUsage(sampleMineState(unavailableTitle = "Unavailable thread"), showTeamTab = false)

        text("Nicht verfügbarer Thread", substring = true).performScrollTo().assertIsDisplayed()
        text("Unavailable thread", substring = true).assertDoesNotExist()
    }

    @Test
    fun clampedMemberTabSelectsMyRange() {
        renderUsage(CreditUsageState(CreditUsageTab.Team, timezone = "UTC"), showTeamTab = false)

        text("Today").assertIsSelected()
        text("Billing period").assertIsNotSelected()
    }

    @Composable
    private fun UsagePage(model: CreditUsageSettings?) {
        val scroll = rememberScrollState()
        Column(Modifier.verticalScroll(scroll).padding(24.dp)) {
            CreditUsagePage(
                workspaceName = "Acme",
                model = model,
                timezone = "UTC",
                showTeamTab = false,
                orgMembers = emptyList(),
                scroll = scroll,
                onOpenChat = {},
            )
        }
    }

    @Test
    fun nullModelCreditUsagePageShowsWaitingChrome() {
        compose.setContent {
            OkouTheme {
                UsagePage(null)
            }
        }
        text("Credit usage in “Acme”").assertIsDisplayed()
        text("Today").assertIsSelected()
    }

    @Test
    fun exitingCreditUsagePageRetainsLoadedRowsOnHideAndRecoversAfterMidExitRewind() {
        val samplePage = samplePage(total = 2)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val service = UsageRecords().apply { respond = { _, _, _, _ -> samplePage } }
        val model =
            CreditUsageSettings(
                scope = scope,
                service = service,
                authorized = { true },
                onSessionFailure = {},
                onAdminAccessRevoked = {},
            )
        val interactive = mutableStateOf(true)
        try {
            compose.setContent {
                OkouTheme {
                    CompositionLocalProvider(
                        LocalDestinationInteractive provides interactive.value,
                    ) {
                        UsagePage(model)
                    }
                }
            }
            val matcher = hasText("Quarterly forecast", substring = true)
            compose.waitUntilExactlyOneExists(matcher, 5_000)
            assertEquals(listOf(1), service.requests)

            // Begin Settings exit: host stops active reads via hide() while keeping leaveSettings()
            // deferred until the exiting scene unmounts, so loaded rows stay visible mid-exit.
            compose.runOnIdle {
                interactive.value = false
                model.hide()
            }
            compose.waitForIdle()
            text("Quarterly forecast", substring = true).performScrollTo().assertIsDisplayed()

            // Rapid re-entry mid-exit flushes leaveSettings() before the rewound page becomes
            // interactive again; CreditUsagePage must re-enter show() and reload instead of
            // staying blank.
            compose.runOnIdle {
                model.leaveSettings()
                interactive.value = true
            }
            compose.waitUntilExactlyOneExists(matcher, 5_000)
            assertEquals(listOf(1, 1), service.requests)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextStackUsageRowsCleanly() {
        renderUsage(sampleMineState(), showTeamTab = true, fontScale = 2f, widthDp = 320)
        compose.assertNoVisualOverflow("Total credits", "Models", "Quarterly forecast")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextStackTeamUsageRowsCleanly() {
        val member = TeamMemberUsageItem("user-1", "alex@okou.ai", 120.5, listOf(sonnet(120.5)))
        val period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z")
        renderUsage(
            teamState(TeamUsageSnapshot(period, listOf(member))),
            showTeamTab = true,
            fontScale = 2f,
            widthDp = 320,
        )
        text("Alex Chen")
            .assertHasClickAction()
            .assertTextEquals("Alex Chen", "alex@okou.ai", "120.5")
        compose.assertNoVisualOverflow("Total credits", "Alex Chen", "alex@okou.ai")
        compose.assertMonogramInsideCircle("A")
    }

    private fun renderUsage(
        state: CreditUsageState,
        showTeamTab: Boolean,
        fontScale: Float? = null,
        widthDp: Int? = null,
        onOpenChat: (String) -> Unit = {},
    ) =
        compose.setScaledContent(widthDp = widthDp, fontScale = fontScale) {
            CreditUsageContent(
                workspaceName = "Acme",
                state = state,
                showTeamTab = showTeamTab,
                orgMembers =
                    listOf(WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen")),
                onSelectTab = {},
                onSelectRange = {},
                onOpenChat = onOpenChat,
            )
        }

    private fun teamState(snapshot: TeamUsageSnapshot) =
        CreditUsageState(CreditUsageTab.Team, timezone = "UTC", teamData = SettingsRead(snapshot))

    private fun breakdown(kind: Kind, provider: CreditUsageProviderBreakdown) =
        CreditUsageKindBreakdown(kind, provider.credits, listOf(provider))

    private fun sonnet(credits: Double) =
        breakdown(Kind.MODEL, usageProvider("claude-sonnet-4", credits, "model", "Claude Sonnet 4"))

    private fun sampleMineState(loadMoreFailed: Boolean = false, unavailableTitle: String? = null) =
        CreditUsageState(
            timezone = "UTC",
            myData = SettingsRead(samplePage(unavailableTitle)),
            loadMoreFailed = loadMoreFailed,
        )

    private fun samplePage(
        unavailableTitle: String? = null,
        total: Int = 25,
    ): CreditUsageRecordPage {
        val search = breakdown(Kind.OTHER, usageProvider("exa", 20.0, "web-search"))
        val image = breakdown(Kind.IMAGE, usageProvider("gpt-image-2", 30.0, "image"))
        val forecast =
            CreditUsageRecordRow(
                "thread-1",
                "Quarterly forecast",
                credits = 120.5,
                tokens = 45_000.0,
                breakdown = listOf(sonnet(100.5), search),
                lastActivityAt = "2026-12-13T10:00:00Z",
            )
        val unavailable =
            CreditUsageRecordRow(
                null,
                unavailableTitle,
                credits = 30.0,
                tokens = 8_000.0,
                breakdown = listOf(image),
                lastActivityAt = "2026-12-13T09:00:00Z",
            )
        return CreditUsageRecordPage(
            ModelUsagePeriod("2026-12-13T00:00:00Z", "2026-12-13T23:59:59Z"),
            listOf(forecast, unavailable),
            totalCredits = 150.5,
            pagination = Pagination(page = 1, pageSize = 20, total = total),
        )
    }
}
