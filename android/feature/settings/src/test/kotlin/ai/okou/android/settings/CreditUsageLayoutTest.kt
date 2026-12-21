package ai.okou.android.settings

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouTheme
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    fun narrowWidthAndLargeTextStackUsageRowsCleanlyInBothThemes() {
        val dark = mutableStateOf(false)
        renderUsage(
            state = sampleMineState(loadMoreFailed = false),
            showTeamTab = true,
            dark = { dark.value },
            fontScale = 2f,
            widthDp = 320,
        )

        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            for (text in listOf("Total credits", "Models", "Quarterly forecast")) {
                val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
                val count = nodes.fetchSemanticsNodes().size
                assertTrue("Expected node for '$text'", count >= 1)
                for (index in 0 until count) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    nodes[index].performScrollTo().assertIsDisplayed().performSemanticsAction(
                        SemanticsActions.GetTextLayoutResult,
                    ) {
                        assertTrue(it(layouts))
                    }
                    val layout = layouts.single()
                    assertFalse(
                        "Text '$text'[$index] overflowed (dark=$isDark, w=${layout.didOverflowWidth}, h=${layout.didOverflowHeight}, lines=${layout.lineCount}, size=${layout.size})",
                        layout.hasVisualOverflow,
                    )
                }
            }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun narrowWidthAndLargeTextStackTeamUsageRowsCleanlyInBothThemes() {
        val dark = mutableStateOf(false)
        renderUsage(
            state = sampleTeamState(),
            showTeamTab = true,
            dark = { dark.value },
            fontScale = 2f,
            widthDp = 320,
        )

        val maxAvatarPx = (40f * compose.activity.resources.displayMetrics.density).toInt()
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            compose
                .onNodeWithText("Alex Chen")
                .assertHasClickAction()
                .assertTextEquals("Alex Chen", "alex@okou.ai", "120.5")
            for (text in listOf("Total credits", "Alex Chen", "alex@okou.ai", "A")) {
                val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
                val count = nodes.fetchSemanticsNodes().size
                assertTrue("Expected node for '$text'", count >= 1)
                for (index in 0 until count) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    nodes[index].performScrollTo().assertIsDisplayed().performSemanticsAction(
                        SemanticsActions.GetTextLayoutResult,
                    ) {
                        assertTrue(it(layouts))
                    }
                    val layout = layouts.single()
                    if (text == "A") {
                        assertFalse(
                            "Monogram overflowed vertically (dark=$isDark, size=${layout.size})",
                            layout.didOverflowHeight,
                        )
                        val glyphWidth = layout.getLineRight(0) - layout.getLineLeft(0)
                        assertTrue(
                            "Monogram exceeded 40dp circle (dark=$isDark, glyphWidth=$glyphWidth, size=${layout.size}, max=$maxAvatarPx)",
                            glyphWidth < maxAvatarPx &&
                                layout.size.width < maxAvatarPx &&
                                layout.size.height < maxAvatarPx,
                        )
                    } else {
                        assertFalse(
                            "Text '$text'[$index] overflowed (dark=$isDark, w=${layout.didOverflowWidth}, h=${layout.didOverflowHeight}, lines=${layout.lineCount}, size=${layout.size})",
                            layout.hasVisualOverflow,
                        )
                    }
                }
            }
        }
    }

    private fun renderUsage(
        state: CreditUsageState,
        showTeamTab: Boolean,
        dark: (() -> Boolean)? = null,
        fontScale: Float? = null,
        widthDp: Int? = null,
        onOpenChat: (String) -> Unit = {},
    ) {
        compose.setContent {
            val columnModifier =
                Modifier.let { if (widthDp != null) it.width(widthDp.dp) else it }
                    .verticalScroll(rememberScrollState())
                    .padding(24.dp)
            val content: @Composable () -> Unit = {
                Column(columnModifier, verticalArrangement = Arrangement.spacedBy(24.dp)) {
                    CreditUsageContent(
                        workspaceName = "Acme",
                        state = state,
                        showTeamTab = showTeamTab,
                        orgMembers =
                            listOf(
                                WorkspaceMemberProfile("user-1", "alex@okou.ai", "Alex", "Chen"),
                            ),
                        onSelectTab = {},
                        onSelectRange = {},
                        onOpenChat = onOpenChat,
                    )
                }
            }
            val themed: @Composable () -> Unit = {
                if (dark != null) OkouTheme(dark = dark(), content = content)
                else OkouTheme(content = content)
            }
            if (fontScale != null) {
                CompositionLocalProvider(
                    LocalDensity provides Density(LocalDensity.current.density, fontScale),
                    content = themed,
                )
            } else {
                themed()
            }
        }
    }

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
                                            CreditUsageKindBreakdown(
                                                kind = CreditUsageKind.MODEL,
                                                credits = 100.5,
                                                providers =
                                                    listOf(
                                                        CreditUsageProviderBreakdown(
                                                            provider = "claude-sonnet-4",
                                                            displayName = "Claude Sonnet 4",
                                                            credits = 100.5,
                                                            usageKinds =
                                                                listOf(
                                                                    CreditUsageKindCount(
                                                                        "model",
                                                                        100.5,
                                                                    ),
                                                                ),
                                                        ),
                                                    ),
                                            ),
                                            CreditUsageKindBreakdown(
                                                kind = CreditUsageKind.OTHER,
                                                credits = 20.0,
                                                providers =
                                                    listOf(
                                                        CreditUsageProviderBreakdown(
                                                            provider = "exa",
                                                            credits = 20.0,
                                                            usageKinds =
                                                                listOf(
                                                                    CreditUsageKindCount(
                                                                        "web-search",
                                                                        20.0,
                                                                    ),
                                                                ),
                                                        ),
                                                    ),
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
                                            CreditUsageKindBreakdown(
                                                kind = CreditUsageKind.IMAGE,
                                                credits = 30.0,
                                                providers =
                                                    listOf(
                                                        CreditUsageProviderBreakdown(
                                                            provider = "gpt-image-2",
                                                            credits = 30.0,
                                                            usageKinds =
                                                                listOf(
                                                                    CreditUsageKindCount(
                                                                        "image",
                                                                        30.0,
                                                                    ),
                                                                ),
                                                        ),
                                                    ),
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
                                            CreditUsageKindBreakdown(
                                                kind = CreditUsageKind.MODEL,
                                                credits = 120.5,
                                                providers =
                                                    listOf(
                                                        CreditUsageProviderBreakdown(
                                                            provider = "claude-sonnet-4",
                                                            displayName = "Claude Sonnet 4",
                                                            credits = 120.5,
                                                            usageKinds =
                                                                listOf(
                                                                    CreditUsageKindCount(
                                                                        "model",
                                                                        120.5,
                                                                    ),
                                                                ),
                                                        ),
                                                    ),
                                            ),
                                        ),
                                ),
                            ),
                    ),
                ),
        )
}
