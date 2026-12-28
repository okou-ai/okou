package ai.okou.android.settings

import ai.okou.android.*
import ai.okou.android.api.generated.settings.*
import android.graphics.Insets
import android.view.WindowInsets as PlatformInsets
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsMatcher as Matcher
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

internal class ModelProviderIconsTest : SettingsLayoutFixture() {
    @Test
    fun modelListShowsVersionedGroupsAndKeepsUnversionedProvidersAtEveryFontSize() {
        val width = mutableIntStateOf(400)
        val fontScale = mutableFloatStateOf(1.0f)
        val choices =
            listOf(
                modelChoice("gpt-5.6-sol", "GPT 5.6 Sol", ModelProvider.CODEX, "Codex 1.4.0"),
                modelChoice("claude-sonnet-5", "Claude Sonnet 5", ModelProvider.CLAUDE),
                modelChoice(
                    "gemini-4-neon",
                    "Gemini 4 Neon",
                    ModelProvider.ANTIGRAVITY,
                    "Antigravity 1.6.2",
                    reconnectRequired = true,
                ),
                modelChoice(
                    "gpt-pro-restricted",
                    "GPT Pro Restricted",
                    ModelProvider.CODEX,
                    "Codex 1.4.0",
                    canSelect = false,
                ),
            )
        val selectedId = mutableStateOf<String?>("gpt-5.6-sol")
        compose.setContent {
            ScaledColumn(width.intValue, fontScale.floatValue) {
                val focused = remember { mutableStateOf<String?>(null) }
                val backFocus = remember { FocusRequester() }
                ModelPickerContent(
                    page = ModelPickerPage.Models,
                    openPage = {},
                    choices = choices,
                    selectedId = selectedId.value,
                    effort = null,
                    speed = ModelSpeed.Standard,
                    select = { selectedId.value = it },
                    selectEffort = {},
                    selectFast = {},
                    focusedModel = focused,
                    backFocus = backFocus,
                )
            }
        }
        val labels =
            listOf("Okou", "GPT 5.6 Sol", "GPT Pro Restricted", "Claude Sonnet 5", "Gemini 4 Neon")
        for (company in listOf("Codex 1.4.0", "Claude Code", "Antigravity 1.6.2")) compose
            .onNode(hasText(company) and isHeading())
            .assertExists()
        compose
            .onNode(hasText("GPT 5.6 Sol") and isSelectable())
            .assertIsSelected()
            .assertTextEquals("GPT 5.6 Sol")
        compose
            .onNode(hasText("Claude Sonnet 5") and isSelectable())
            .performClick()
            .assertIsSelected()
        compose.onNode(hasText("GPT Pro Restricted") and isSelectable()).assertIsNotEnabled()
        assertNoOverlapAtNarrowLargeFont(
            width = width,
            fontScale = fontScale,
            labels = labels,
            overlapKind = "row",
            tolerance = 0.5f,
            matcherFor = { label -> hasText(label) and isSelectable() },
        )
    }

    @Test
    fun imageModelsHaveVendorMetadata() {
        val vendors = ImageToolVendor.entries.toSet()
        assertEquals(vendors, publicImageToolOptions.mapNotNull { it.vendor }.toSet())
        for (option in imageToolOptions.filter { it.showWhenSaved }) {
            assertNotNull("Missing vendor for ${option.id}", option.vendor)
        }
    }

    @Test
    fun accountProviderHeadingsStayAccessibleFromLoadingThroughLargeText() {
        val width = mutableIntStateOf(400)
        val fontScale = mutableFloatStateOf(1.0f)
        val state = mutableStateOf(WorkspaceSettingsState())
        compose.setContent {
            ScaledColumn(width.intValue, fontScale.floatValue) {
                ModelAccounts("Test workspace", state.value, 800.dp, {})
            }
        }
        for (title in listOf("ChatGPT", "Claude")) assertProviderHeading(title)
        val chatGpt =
            accountItem(
                "chatgpt-1",
                ModelAccountType.CODEX_OAUTH_TOKEN,
                ModelAccountFramework.CODEX,
                "chatgpt@example.test",
            )
        val claude = claudeAccount("claude-1")
        val codex = ModelAccountFramework.CODEX
        val googleAi =
            accountItem("google-1", ModelAccountType.ANTIGRAVITY, codex, "google@example.test")
        compose.runOnIdle {
            state.value =
                WorkspaceSettingsState(accounts = SettingsRead(listOf(chatGpt, claude, googleAi)))
        }
        val allProviders = listOf("ChatGPT", "Claude", "Google AI")
        for (title in allProviders) assertProviderHeading(title)
        assertNoOverlapAtNarrowLargeFont(
            width = width,
            fontScale = fontScale,
            labels = allProviders,
            overlapKind = "section",
            matcherFor = { title -> isHeading() and hasText(title) },
            verifyNode = { heading, title -> heading.assertTextEquals(title) },
        )
    }

    @Test
    fun claudeAccountDisplaysModelWeeklyWindowFullWidthBelowOverallRow() {
        val state =
            claudeState(
                cachedAt = "2025-12-06T05:46:40Z",
                fiveHour = fiveHour(20.0, "2025-12-06T08:46:40Z"),
                weekly = weekly(40.0, "2025-12-09T12:00:00Z"),
                modelWindows = listOf(modelWindow("fable", "Fable", 55.0, "2025-12-10T10:00:00Z")),
            )
        setQuotaAccounts { state }
        // Each allowance reads as one element: its name, what is left, and when it resets.
        listOf(
                Triple("5-hour limit", "80% remaining", 0.8f),
                Triple("Weekly limit", "60% remaining", 0.6f),
                Triple("Fable weekly limit", "45% remaining", 0.45f),
            )
            .forEach { (label, left, fraction) ->
                compose
                    .onNode(hasText(label) and hasText(left) and hasText("Resets", true))
                    .assertIsDisplayed()
                    .assertRangeInfoEquals(ProgressBarRangeInfo(fraction, 0f..1f))
            }
    }

    @Test
    fun fourQuotaWindowsStackFullWidthRowsAtEveryWidth() {
        val width = mutableIntStateOf(360)
        val fontScale = mutableFloatStateOf(1.0f)
        val state =
            claudeState(
                fiveHour = fiveHour(20.0, "2025-12-06T08:46:40Z"),
                weekly = weekly(40.0, "2025-12-09T12:00:00Z"),
                modelWindows =
                    listOf(
                        modelWindow("fable", "Fable", 55.0, "2025-12-10T10:00:00Z"),
                        modelWindow("sonnet", "Sonnet", 70.0, "2025-12-11T10:00:00Z"),
                    ),
            )
        compose.setContent {
            ScaledColumn(width.intValue, fontScale.floatValue, horizontalPadding = 24.dp) {
                ModelAccounts(
                    workspace = "Test workspace",
                    state = state,
                    viewportHeight = 800.dp,
                    activateAccount = {},
                    nowMillis = { fixedQuotaNowMillis },
                )
            }
        }
        val labels =
            listOf("5-hour limit", "Weekly limit", "Fable weekly limit", "Sonnet weekly limit")
        fun assertStacked() {
            val rows = labels.map { text(it).getUnclippedBoundsInRoot() }
            rows.drop(1).forEach { assertEquals(rows[0].left, it.left) }
            rows.zipWithNext().forEach { (prev, next) -> assertTrue(prev.bottom <= next.top) }
            labels.forEach { text(it).performScrollTo().assertIsDisplayed() }
        }
        assertStacked()
        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        assertStacked()
        text("30% remaining").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun sharedWeeklyPoolClampingUpdatesRenderedPercentagesWithoutClampingOverallWindows() {
        val state =
            mutableStateOf(
                claudeState(
                    fiveHour = fiveHour(20.0),
                    weekly = weekly(40.0),
                    modelWindows = listOf(modelWindow("fable", "Fable", 100.0)),
                ),
            )
        setQuotaAccounts { state.value }
        text("80% remaining").assertIsDisplayed()
        text("60% remaining").assertIsDisplayed()
        compose.onAllNodesWithText("Limit reached").assertCountEquals(1)
        compose.runOnIdle {
            state.value =
                claudeState(
                    fiveHour = fiveHour(20.0),
                    weekly = weekly(100.0),
                    modelWindows = listOf(modelWindow("fable", "Fable", 45.0)),
                )
        }
        compose.onAllNodesWithText("Limit reached").assertCountEquals(3)
        text("80% remaining").assertDoesNotExist()
        text("55% remaining").assertDoesNotExist()
    }

    @Test
    fun accountsWithoutModelWindowsKeepOneAndTwoWindowLayoutsUnchanged() {
        val state = mutableStateOf(claudeState(fiveHour = fiveHour(25.0), weekly = weekly(50.0)))
        setQuotaAccounts { state.value }
        val shortDual = text("5-hour limit").getUnclippedBoundsInRoot()
        val weeklyDual = text("Weekly limit").getUnclippedBoundsInRoot()
        assertTrue(shortDual.bottom <= weeklyDual.top)
        text("Fable weekly limit").assertDoesNotExist()
        compose.runOnIdle {
            state.value =
                claudeState(fiveHour = null, weekly = weekly(50.0), modelWindows = emptyList())
        }
        text("5-hour limit").assertDoesNotExist()
        val weeklySingle = text("Weekly limit").getUnclippedBoundsInRoot()
        assertEquals(shortDual.left, weeklySingle.left)
        assertEquals(weeklyDual.right, weeklySingle.right)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 2f)
    fun fullProviderExplainsLimitAndRestoresWholeConnectRowAfterDisconnect() {
        val template = claudeAccount("claude-active", planType = "max")
        val accounts =
            List(10) { index ->
                template.copy(
                    id = "claude-$index",
                    accountEmail = "user$index@example.test",
                    isActive = index == 0,
                )
            }
        val linked = mutableStateOf(accounts)
        val connections = mutableListOf<Pair<ModelAccountProvider, String?>>()
        compose.setContent {
            OkouTheme(dark = false) {
                Column(Modifier.width(288.dp).verticalScroll(rememberScrollState())) {
                    ModelAccounts(
                        workspace = "Test workspace",
                        state = WorkspaceSettingsState(accounts = SettingsRead(linked.value)),
                        viewportHeight = 800.dp,
                        activateAccount = {},
                        connectAccount = { provider, id -> connections.add(provider to id) },
                    )
                }
            }
        }
        desc("Connect account · ChatGPT").assertTextEquals("Connect account").assertIsEnabled()
        val claude = desc("Connect account · Claude")
        val reason = "You’ve reached the 10-account limit."
        claude
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertTextEquals("Connect account", reason)
            .assert(Matcher.expectValue(SemanticsProperties.StateDescription, reason))
            .performTouchInput { click(center) }
        compose.runOnIdle {
            assertTrue(connections.isEmpty())
            linked.value = accounts.dropLast(1)
        }
        claude
            .performScrollTo()
            .assertIsEnabled()
            .assertTextEquals("Connect account")
            .assertWidthIsEqualTo(288.dp)
            .performTouchInput { click(Offset(width - 12.dp.toPx(), centerY)) }
        compose.runOnIdle { assertEquals(listOf(ModelAccountProvider.Claude to null), connections) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun draggingFromTheTopOfALongModelListMovesTheSheetAndDismissesIt() {
        val open = mutableStateOf(true)
        val choices =
            List(40) { DefaultModelChoice("model-$it", "Model $it", true, emptyList(), null, null) }
        compose.setContent {
            OkouTheme(false) {
                if (open.value)
                    ModelPickerSheet(
                        title = "Model",
                        choices = choices,
                        selectedId = null,
                        effort = null,
                        fast = false,
                        select = {},
                        selectEffort = {},
                        selectFast = {},
                        dismiss = { open.value = false },
                    )
            }
        }
        val statusBarHeight = with(compose.density) { 24.dp.roundToPx() }
        compose.runOnIdle {
            val statusBars = PlatformInsets.Type.statusBars()
            val insets =
                PlatformInsets.Builder()
                    .setInsets(statusBars, Insets.of(0, statusBarHeight, 0, 0))
                    .setVisible(statusBars, true)
                    .build()
            // The modal reads the outer inset in the activity and the content inset in the dialog.
            compose.activity.window.decorView.dispatchApplyWindowInsets(insets)
            checkNotNull(ShadowDialog.getLatestDialog().window)
                .decorView
                .dispatchApplyWindowInsets(insets)
        }
        val firstOption = text("Okou", useUnmergedTree = true)
        val sheet = compose.onNodeWithTag("model-picker")
        assertTrue(sheet.getUnclippedBoundsInRoot().top >= 24.dp)
        firstOption.performTouchInput { down(center) }
        repeat(2) { firstOption.performTouchInput { moveBy(Offset(0f, 12.dp.toPx())) } }
        val before = sheet.getUnclippedBoundsInRoot()
        firstOption.performTouchInput { moveBy(Offset(0f, 12.dp.toPx())) }
        val after = sheet.getUnclippedBoundsInRoot()
        assertEquals(12f, (after.top - before.top).value, 1f)
        assertEquals((before.bottom - before.top).value, (after.bottom - after.top).value, 1f)
        firstOption.performTouchInput {
            repeat(16) { moveBy(Offset(0f, 24.dp.toPx())) }
            up()
        }
        sheet.assertDoesNotExist()
    }

    private val fixedQuotaNowMillis = 1_765_000_000_000L // 2025-12-06T05:46:40Z

    private fun setQuotaAccounts(state: () -> WorkspaceSettingsState) = compose.setContent {
        OkouTheme(dark = false) {
            Column(Modifier.width(360.dp)) {
                ModelAccounts(
                    workspace = "Test workspace",
                    state = state(),
                    viewportHeight = 800.dp,
                    activateAccount = {},
                    nowMillis = { fixedQuotaNowMillis },
                )
            }
        }
    }

    private fun window(used: Double, resetAt: String?, seconds: Double) =
        SubscriptionQuotaWindow(used, 100.0 - used, resetAt, windowSeconds = seconds)

    private fun fiveHour(used: Double = 20.0, resetAt: String? = null) =
        window(used, resetAt, seconds = 18_000.0)

    private fun weekly(used: Double = 40.0, resetAt: String? = null) =
        window(used, resetAt, seconds = 604_800.0)

    private fun modelWindow(key: String, label: String, used: Double, resetAt: String? = null) =
        SubscriptionModelWindow(
            usedPercent = used,
            remainingPercent = 100.0 - used,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
            key = key,
            label = label,
        )

    private fun claudeState(
        cachedAt: String? = null,
        fiveHour: SubscriptionQuotaWindow? = fiveHour(),
        weekly: SubscriptionQuotaWindow? = weekly(),
        modelWindows: List<SubscriptionModelWindow>? = null,
    ) =
        WorkspaceSettingsState(
            accounts =
                SettingsRead(
                    listOf(
                        claudeAccount(
                                "claude-active",
                                planType = "max",
                                usage = SubscriptionUsage(fiveHour, weekly, modelWindows),
                            )
                            .copy(subscriptionUsageCachedAt = cachedAt),
                    ),
                ),
        )

    private fun modelChoice(
        id: String,
        label: String,
        provider: ModelProvider,
        providerLabel: String? = null,
        canSelect: Boolean = true,
        reconnectRequired: Boolean = false,
    ) =
        DefaultModelChoice(
            id = id,
            label = label,
            canSelect = canSelect,
            efforts = emptyList(),
            defaultEffort = null,
            fastMultiplier = null,
            reconnectRequired = reconnectRequired,
            provider = provider,
            providerLabel = providerLabel,
        )

    @Composable
    private fun ScaledColumn(
        widthDp: Int,
        fontScale: Float,
        horizontalPadding: Dp = 0.dp,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        val window = LocalWindowInfo.current
        val density = Density(LocalDensity.current.density, fontScale)
        val windowSize = with(density) { IntSize(widthDp.dp.roundToPx(), 800.dp.roundToPx()) }
        CompositionLocalProvider(
            LocalDensity provides density,
            LocalWindowInfo provides
                object : WindowInfo by window {
                    override val containerSize = windowSize
                },
        ) {
            OkouTheme(dark = false) {
                val modifier =
                    Modifier.width(widthDp.dp)
                        .padding(horizontal = horizontalPadding)
                        .verticalScroll(rememberScrollState())
                Column(modifier, content = content)
            }
        }
    }

    private fun assertNoOverlapAtNarrowLargeFont(
        width: MutableIntState,
        fontScale: MutableFloatState,
        labels: List<String>,
        overlapKind: String,
        tolerance: Float = 0f,
        matcherFor: (String) -> Matcher,
        verifyNode: (Node, String) -> Unit = { _, _ -> },
    ) {
        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        val boundsByLabel = labels.map { label ->
            label to compose.onNode(matcherFor(label)).getUnclippedBoundsInRoot()
        }
        for (index in 1 until boundsByLabel.size) {
            val (label, bounds) = boundsByLabel[index]
            val previousBottom = boundsByLabel[index - 1].second.bottom
            val diagnostic = "$label overlapped prior $overlapKind"
            assertTrue(diagnostic, bounds.top.value >= previousBottom.value - tolerance)
        }
        for (label in labels) {
            val node = compose.onNode(matcherFor(label)).performScrollTo().assertIsDisplayed()
            verifyNode(node, label)
        }
    }

    private fun assertProviderHeading(title: String) {
        val heading = compose.onNode(isHeading() and hasText(title))
        heading.performScrollTo().assertIsDisplayed().assertTextEquals(title)
        assertFalse(SemanticsProperties.ContentDescription in heading.fetchSemanticsNode().config)
    }

    private fun claudeAccount(
        id: String,
        planType: String? = null,
        usage: SubscriptionUsage? = null,
    ) =
        accountItem(
            id,
            ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
            ModelAccountFramework.CLAUDE_CODE,
            "claude@example.test",
            planType,
            usage,
        )

    private fun accountItem(
        id: String,
        type: ModelAccountType,
        framework: ModelAccountFramework,
        email: String,
        planType: String? = null,
        subscriptionUsage: SubscriptionUsage? = null,
    ) =
        ModelAccountSubscription(
            id = id,
            isActive = true,
            type = type,
            framework = framework,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            accountEmail = email,
            planType = planType,
            subscriptionUsage = subscriptionUsage,
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )
}
