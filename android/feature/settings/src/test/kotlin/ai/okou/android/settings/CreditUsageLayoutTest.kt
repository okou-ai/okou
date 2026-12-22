package ai.okou.android.settings

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class CreditUsageLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun memberViewOmitsTabsOpensBreakdownSheetAndShowsLoadMoreTailFailure() {
        var openedChatId: String? = null
        renderUsage(
            state = sampleMineState(loadMoreFailed = true),
            showTeamTab = false,
            onOpenChat = { openedChatId = it },
        )

        compose.onNodeWithText("My usage").assertDoesNotExist()
        compose.onNodeWithText("Team usage").assertDoesNotExist()
        compose.onNodeWithText("Total credits", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Couldn’t load more").performScrollTo().assertIsDisplayed()

        // Navigable thread shows breakdown sheet with Open chat button.
        compose
            .onNodeWithText("Quarterly forecast", substring = true)
            .performScrollTo()
            .performClick()
        assertModelsBreakdown(stacked = false)
        compose.onNodeWithText("Claude Sonnet 4", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Data Search", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Open chat").performClick()
        assertEquals("thread-1", openedChatId)

        // Unavailable thread opens breakdown sheet without Open chat button.
        compose
            .onNodeWithText("Unavailable thread", substring = true)
            .performScrollTo()
            .performClick()
        compose.onNodeWithText("GPT Image 2", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Open chat").assertDoesNotExist()
        compose.onNodeWithText("Close").performClick()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-392dpi")
    fun stackedBreakdownAmountAlignsWithItsLabelAtFractionalDensity() {
        renderUsage(state = sampleMineState(loadMoreFailed = false), showTeamTab = false)
        compose.onNodeWithText("Quarterly forecast").performScrollTo().performClick()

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
        renderUsage(
            state =
                CreditUsageState(
                    selectedTab = CreditUsageTab.Team,
                    teamRange = ModelUsageRange.BillingPeriod,
                    timezone = "UTC",
                    teamData =
                        SettingsRead(TeamUsageSnapshot(period = null, members = emptyList())),
                ),
            showTeamTab = true,
        )

        compose.onNodeWithText("My usage").assertIsDisplayed()
        compose.onNodeWithText("Team usage").assertIsDisplayed()
        compose.onNodeWithText("No active billing period.").assertIsDisplayed()
        compose
            .onNodeWithText("Team usage appears once a billing period starts.")
            .assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "de-w400dp-h800dp-mdpi")
    fun unavailableThreadUsesLocalizedCopyEvenWhenServerSendsEnglishLiteral() {
        val state =
            sampleMineState(loadMoreFailed = false).let { current ->
                val page = current.myData.value!!
                current.copy(
                    myData =
                        SettingsRead(
                            page.copy(
                                rows =
                                    page.rows.map { row ->
                                        if (row.threadId == null) {
                                            row.copy(title = "Unavailable thread")
                                        } else row
                                    },
                            ),
                        ),
                )
            }
        renderUsage(state = state, showTeamTab = false)

        compose
            .onNodeWithText("Nicht verfügbarer Thread", substring = true)
            .performScrollTo()
            .assertIsDisplayed()
        compose.onNodeWithText("Unavailable thread", substring = true).assertDoesNotExist()
    }

    @Test
    fun clampedMemberTabSelectsMyRange() {
        renderUsage(
            state =
                CreditUsageState(
                    selectedTab = CreditUsageTab.Team,
                    myRange = ModelUsageRange.Today,
                    teamRange = ModelUsageRange.BillingPeriod,
                    timezone = "UTC",
                    myData = SettingsRead(),
                ),
            showTeamTab = false,
        )

        compose.onNodeWithText("Today").assertIsSelected()
        compose.onNodeWithText("Billing period").assertIsNotSelected()
    }

    @Test
    fun nullModelCreditUsagePageShowsWaitingChrome() {
        compose.setContent {
            OkouTheme {
                val scroll = rememberScrollState()
                Column(Modifier.verticalScroll(scroll).padding(24.dp)) {
                    CreditUsagePage(
                        workspaceName = "Acme",
                        model = null,
                        timezone = "UTC",
                        showTeamTab = false,
                        orgMembers = emptyList(),
                        scroll = scroll,
                        onOpenChat = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Credit usage in “Acme”").assertIsDisplayed()
        compose.onNodeWithText("Today").assertIsSelected()
    }

    @Test
    fun exitingCreditUsagePageRetainsLoadedRowsOnHideAndRecoversAfterMidExitRewind() {
        val samplePage =
            checkNotNull(sampleMineState(loadMoreFailed = false).myData.value)
                .copy(
                    pagination = CreditUsagePagination(page = 1, pageSize = 20, total = 2),
                    hasMore = false,
                )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var usageReads = 0
        val service =
            object : CreditUsageService {
                override suspend fun usageRecord(
                    range: ModelUsageRange,
                    timezone: String,
                    page: Int,
                    pageSize: Int,
                ): CreditUsageRecordPage {
                    usageReads++
                    return samplePage
                }

                override suspend fun usageMembers(
                    range: ModelUsageRange,
                    timezone: String,
                ): TeamUsageSnapshot = TeamUsageSnapshot(period = null, members = emptyList())
            }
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
                }
            }
            compose.waitUntilExactlyOneExists(
                hasText("Quarterly forecast", substring = true),
                5_000,
            )
            assertEquals(1, usageReads)

            // Begin Settings exit: host stops active reads via hide() while keeping leaveSettings()
            // deferred until the exiting scene unmounts, so loaded rows stay visible mid-exit.
            compose.runOnIdle {
                interactive.value = false
                model.hide()
            }
            compose.waitForIdle()
            compose
                .onNodeWithText("Quarterly forecast", substring = true)
                .performScrollTo()
                .assertIsDisplayed()

            // Rapid re-entry mid-exit flushes leaveSettings() before the rewound page becomes
            // interactive again; CreditUsagePage must re-enter show() and reload instead of
            // staying blank.
            compose.runOnIdle {
                model.leaveSettings()
                interactive.value = true
            }
            compose.waitUntilExactlyOneExists(
                hasText("Quarterly forecast", substring = true),
                5_000,
            )
            assertEquals(2, usageReads)
        } finally {
            scope.cancel()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextStackUsageRowsCleanly() {
        renderUsage(
            state = sampleMineState(loadMoreFailed = false),
            showTeamTab = true,
            fontScale = 2f,
            widthDp = 320,
        )
        compose.assertNoVisualOverflow("Total credits", "Models", "Quarterly forecast")
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextStackTeamUsageRowsCleanly() {
        renderUsage(state = sampleTeamState(), showTeamTab = true, fontScale = 2f, widthDp = 320)
        compose
            .onNodeWithText("Alex Chen")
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
    ) {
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
    }

    private fun kindBreakdown(
        kind: CreditUsageKind,
        provider: String,
        credits: Double,
        usageKind: String,
        displayName: String? = null,
    ) =
        CreditUsageKindBreakdown(
            kind = kind,
            credits = credits,
            providers =
                listOf(
                    CreditUsageProviderBreakdown(
                        provider = provider,
                        displayName = displayName,
                        credits = credits,
                        usageKinds = listOf(CreditUsageKindCount(usageKind, credits)),
                    ),
                ),
        )

    private fun sampleMineState(loadMoreFailed: Boolean): CreditUsageState =
        CreditUsageState(
            selectedTab = CreditUsageTab.Mine,
            myRange = ModelUsageRange.Today,
            timezone = "UTC",
            myData =
                SettingsRead(
                    CreditUsageRecordPage(
                        period = ModelUsagePeriod("2026-12-13T00:00:00Z", "2026-12-13T23:59:59Z"),
                        rows =
                            listOf(
                                CreditUsageRecordRow(
                                    threadId = "thread-1",
                                    title = "Quarterly forecast",
                                    credits = 120.5,
                                    tokens = 45_000.0,
                                    breakdown =
                                        listOf(
                                            kindBreakdown(
                                                CreditUsageKind.MODEL,
                                                "claude-sonnet-4",
                                                100.5,
                                                "model",
                                                displayName = "Claude Sonnet 4",
                                            ),
                                            kindBreakdown(
                                                CreditUsageKind.OTHER,
                                                "exa",
                                                20.0,
                                                "web-search",
                                            ),
                                        ),
                                    lastActivityAt = "2026-12-13T10:00:00Z",
                                ),
                                CreditUsageRecordRow(
                                    threadId = null,
                                    title = null,
                                    credits = 30.0,
                                    tokens = 8_000.0,
                                    breakdown =
                                        listOf(
                                            kindBreakdown(
                                                CreditUsageKind.IMAGE,
                                                "gpt-image-2",
                                                30.0,
                                                "image",
                                            ),
                                        ),
                                    lastActivityAt = "2026-12-13T09:00:00Z",
                                ),
                            ),
                        totalCredits = 150.5,
                        pagination = CreditUsagePagination(page = 1, pageSize = 20, total = 25),
                        hasMore = true,
                    ),
                ),
            loadMoreFailed = loadMoreFailed,
        )

    private fun sampleTeamState(): CreditUsageState =
        CreditUsageState(
            selectedTab = CreditUsageTab.Team,
            teamRange = ModelUsageRange.BillingPeriod,
            timezone = "UTC",
            teamData =
                SettingsRead(
                    TeamUsageSnapshot(
                        period = ModelUsagePeriod("2026-12-01T00:00:00Z", "2026-12-31T23:59:59Z"),
                        members =
                            listOf(
                                TeamMemberUsageItem(
                                    userId = "user-1",
                                    email = "alex@okou.ai",
                                    creditsCharged = 120.5,
                                    breakdown =
                                        listOf(
                                            kindBreakdown(
                                                CreditUsageKind.MODEL,
                                                "claude-sonnet-4",
                                                120.5,
                                                "model",
                                                displayName = "Claude Sonnet 4",
                                            ),
                                        ),
                                ),
                            ),
                    ),
                ),
        )
}
