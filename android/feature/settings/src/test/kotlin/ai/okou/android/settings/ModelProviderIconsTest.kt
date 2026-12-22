package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.settings.ImageToolVendor
import ai.okou.android.api.generated.settings.imageToolOptions
import ai.okou.android.api.generated.settings.publicImageToolOptions
import ai.okou.android.auth.WorkspaceIdentity
import android.graphics.Insets
import android.view.WindowInsets as PlatformInsets
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
class ModelProviderIconsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @After
    fun closeOwner() {
        scope.cancel()
    }

    @Test
    fun imageToolCatalogCoversEveryVendorWithLoadableDrawables() {
        assertEquals(
            ImageToolVendor.entries.toSet(),
            publicImageToolOptions.mapNotNull { it.vendor }.toSet(),
        )
        for (option in imageToolOptions.filter { it.showWhenSaved }) {
            val vendor = checkNotNull(option.vendor) { "Missing vendor for ${option.id}" }
            assertNotNull(compose.activity.getDrawable(imageToolVendorIcon(vendor)))
        }
    }

    @Test
    fun modelPickerRowsRenderLeadingBrandIconsAcrossProvidersAndLargeFont() {
        val width = mutableIntStateOf(400)
        val fontScale = mutableFloatStateOf(1.0f)
        val choices =
            listOf(
                modelChoice("gpt-5.6-sol", "GPT 5.6 Sol", ModelProvider.CODEX),
                modelChoice("claude-sonnet-5", "Claude Sonnet 5", ModelProvider.CLAUDE),
                modelChoice(
                    "gemini-4-neon",
                    "Gemini 4 Neon",
                    ModelProvider.ANTIGRAVITY,
                    reconnectRequired = true,
                ),
                modelChoice(
                    "gpt-pro-restricted",
                    "GPT Pro Restricted",
                    ModelProvider.CODEX,
                    canSelect = false,
                ),
            )
        val selectedId = mutableStateOf<String?>("gpt-5.6-sol")
        compose.setContent {
            ScaledColumn(width.intValue, fontScale.floatValue) {
                val focused = remember { mutableStateOf<String?>(null) }
                val backFocus = remember { FocusRequester() }
                ModelPickerContent(
                    choices = choices,
                    selectedId = selectedId.value,
                    effort = null,
                    fast = false,
                    select = { selectedId.value = it },
                    selectEffort = {},
                    selectFast = {},
                    focusedModel = focused,
                    backFocus = backFocus,
                )
            }
        }

        val labels =
            listOf("Okou", "GPT 5.6 Sol", "Claude Sonnet 5", "Gemini 4 Neon", "GPT Pro Restricted")
        for (label in labels) {
            val row = compose.onNode(hasText(label) and isSelectable())
            assertLeadingIconRow(
                label = label,
                row = row,
                textNode = compose.onNodeWithText(label, useUnmergedTree = true),
                verifyNoContentDescription = true,
            )
        }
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
    fun imageModelPickerRendersLeadingVendorIconsForAllPublicAndLegacyModels() {
        renderBuiltInTools(currentImage = "fal-ai/flux-pro/v1.1", paidModels = true)
        compose.onNodeWithText("Image generation model").assertIsEnabled().performClick()
        val list = compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        val sampleByVendor =
            listOf(
                "openai/gpt-image-2.6-sunburst" to "GPT Image 2.6 Sunburst",
                "google/gemini-nano-banana-3" to "Nano Banana 3",
                "bytedance-seed/seedream-5-5" to "Seedream 5.5",
                "recraft/recraft-v4.1-vector" to "Recraft V4.1 Vector",
                "alibaba/qwen-image-3/text-to-image" to "Qwen Image 3",
                "black-forest-labs/flux-3-1-image" to "FLUX 3.1 Image",
                "fal-ai/flux-pro/v1.1" to "Flux Pro v1.1",
            )
        for ((id, title) in sampleByVendor) {
            list.performScrollToKey(id)
            val row = compose.onNode(dialogSelectable(title)).assertIsDisplayed()
            assertLeadingIconRow(
                label = title,
                row = row,
                textNode = compose.onNode(dialogSelectableText(title), useUnmergedTree = true),
                verifyNoContentDescription = true,
            )
        }
    }

    @Test
    fun freePlanImageModelPickerShowsEffectiveModelAndKeepsLeadingVendorIconsOnDisabledPaidRows() {
        renderBuiltInTools(currentImage = "fal-ai/flux-pro/v1.1", paidModels = false)
        compose.onNodeWithText("Nano Banana 3", substring = false).assertIsDisplayed()
        compose.onNodeWithText("Image generation model").assertIsEnabled().performClick()
        val enabledRow = compose.onNode(dialogSelectable("Nano Banana 3")).assertIsSelected()
        compose.onNode(dialogSelectable("Flux Pro v1.1")).assertDoesNotExist()
        val disabledMatcher =
            dialogSelectable("GPT Image 2.6 Sunburst") and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Requires a paid plan",
                )
        val disabledRow = compose.onNode(disabledMatcher).assertIsDisplayed().assertIsNotEnabled()
        val rows = listOf("Nano Banana 3" to enabledRow, "GPT Image 2.6 Sunburst" to disabledRow)
        for ((title, row) in rows) {
            assertLeadingIconRow(
                label = title,
                row = row,
                textNode = compose.onNode(dialogSelectableText(title), useUnmergedTree = true),
            )
        }
    }

    @Test
    fun modelAccountsHeadingsMergeLeadingProviderIconsAcrossSkeletonAndLoadedStates() {
        val width = mutableIntStateOf(400)
        val fontScale = mutableFloatStateOf(1.0f)
        val state = mutableStateOf(WorkspaceSettingsState())
        compose.setContent {
            ScaledColumn(width.intValue, fontScale.floatValue) {
                ModelAccounts(
                    workspace = "Test workspace",
                    state = state.value,
                    viewportHeight = 800.dp,
                    activateAccount = {},
                )
            }
        }

        for (title in listOf("ChatGPT", "Claude")) {
            assertMergedIconHeading(title)
        }

        val chatGpt =
            accountItem(
                id = "chatgpt-1",
                type = ModelAccountType.CODEX_OAUTH_TOKEN,
                framework = ModelAccountFramework.CODEX,
                email = "chatgpt@example.test",
            )
        val claude =
            accountItem(
                id = "claude-1",
                type = ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
                framework = ModelAccountFramework.CLAUDE_CODE,
                email = "claude@example.test",
            )
        val googleAi =
            accountItem(
                id = "google-1",
                type = ModelAccountType.ANTIGRAVITY,
                framework = ModelAccountFramework.CODEX,
                email = "google@example.test",
            )
        compose.runOnIdle {
            state.value =
                WorkspaceSettingsState(accounts = SettingsRead(listOf(chatGpt, claude, googleAi)))
        }
        val allProviders = listOf("ChatGPT", "Claude", "Google AI")
        for (title in allProviders) {
            assertMergedIconHeading(title)
        }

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

        listOf(
                "5-hour quota",
                "80% left",
                "Weekly quota",
                "60% left",
                "Fable weekly quota",
                "45% left",
            )
            .forEach { compose.onNodeWithText(it).assertIsDisplayed() }
        compose.onAllNodesWithText("Resets", substring = true).assertCountEquals(3)

        val shortBar =
            compose.onNodeWithContentDescription("5-hour quota").getUnclippedBoundsInRoot()
        val weeklyBar =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        val fableBar =
            compose.onNodeWithContentDescription("Fable weekly quota").getUnclippedBoundsInRoot()
        val fableLabel = compose.onNodeWithText("Fable weekly quota").getUnclippedBoundsInRoot()

        val updated = compose.onNodeWithText("Updated today at", substring = true)
        updated.assertIsDisplayed()
        assertTrue(updated.getUnclippedBoundsInRoot().top >= fableBar.bottom)
        assertTrue(shortBar.right <= weeklyBar.left)
        assertTrue(fableLabel.top >= shortBar.bottom)
        assertTrue(fableLabel.top >= weeklyBar.bottom)
        assertEquals(shortBar.left, fableBar.left)
        assertEquals(weeklyBar.right, fableBar.right)
    }

    @Test
    fun fourQuotaWindowsRenderInTwoByTwoGridAndStackAtNarrowLargeFont() {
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
            listOf("5-hour quota", "Weekly quota", "Fable weekly quota", "Sonnet weekly quota")
        val wideBars = labels.map {
            compose.onNodeWithContentDescription(it).getUnclippedBoundsInRoot()
        }
        val fableLabelWide = compose.onNodeWithText("Fable weekly quota").getUnclippedBoundsInRoot()
        assertTrue(wideBars[0].right <= wideBars[1].left)
        assertTrue(wideBars[2].right <= wideBars[3].left)
        assertTrue(fableLabelWide.top >= wideBars[0].bottom)
        assertEquals(wideBars[0].left, wideBars[2].left)
        assertEquals(wideBars[1].right, wideBars[3].right)

        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        val stackedBars = labels.map {
            compose.onNodeWithContentDescription(it).getUnclippedBoundsInRoot()
        }
        val stackedLabels = labels.map { compose.onNodeWithText(it).getUnclippedBoundsInRoot() }
        stackedBars.drop(1).forEach { bar ->
            assertEquals(stackedBars[0].left, bar.left)
            assertEquals(stackedBars[0].right, bar.right)
        }
        stackedLabels.zipWithNext().forEach { (prev, next) -> assertTrue(prev.bottom <= next.top) }
        labels.forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
        compose.onNodeWithText("30% left").performScrollTo().assertIsDisplayed()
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

        compose.onNodeWithText("80% left").assertIsDisplayed()
        compose.onNodeWithText("60% left").assertIsDisplayed()
        compose.onAllNodesWithText("0% left").assertCountEquals(1)

        compose.runOnIdle {
            state.value =
                claudeState(
                    fiveHour = fiveHour(20.0),
                    weekly = weekly(100.0),
                    modelWindows = listOf(modelWindow("fable", "Fable", 45.0)),
                )
        }
        compose.onAllNodesWithText("0% left").assertCountEquals(3)
        compose.onNodeWithText("80% left").assertDoesNotExist()
        compose.onNodeWithText("55% left").assertDoesNotExist()
    }

    @Test
    fun accountsWithoutModelWindowsKeepOneAndTwoWindowLayoutsUnchanged() {
        val state = mutableStateOf(claudeState(fiveHour = fiveHour(25.0), weekly = weekly(50.0)))
        setQuotaAccounts { state.value }

        val shortDual =
            compose.onNodeWithContentDescription("5-hour quota").getUnclippedBoundsInRoot()
        val weeklyDual =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        assertTrue(shortDual.right <= weeklyDual.left)
        compose.onNodeWithText("Fable weekly quota").assertDoesNotExist()

        compose.runOnIdle {
            state.value =
                claudeState(fiveHour = null, weekly = weekly(50.0), modelWindows = emptyList())
        }
        compose.onNodeWithContentDescription("5-hour quota").assertDoesNotExist()
        val weeklySingle =
            compose.onNodeWithContentDescription("Weekly quota").getUnclippedBoundsInRoot()
        assertEquals(shortDual.left, weeklySingle.left)
        assertEquals(weeklyDual.right, weeklySingle.right)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp-mdpi", fontScale = 2f)
    fun fullProviderExplainsLimitAndRestoresWholeConnectRowAfterDisconnect() {
        val template =
            accountItem(
                id = "claude-active",
                type = ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
                framework = ModelAccountFramework.CLAUDE_CODE,
                email = "claude@example.test",
                planType = "max",
            )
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
        compose
            .onNodeWithContentDescription("Connect account · ChatGPT")
            .assertTextEquals("Connect account")
            .assertIsEnabled()
        val claude = compose.onNodeWithContentDescription("Connect account · Claude")
        val reason = "You’ve reached the 10-account limit."
        claude
            .performScrollTo()
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assertTextEquals("Connect account", reason)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, reason))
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
                if (open.value) {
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
        val firstOption = compose.onNodeWithText("Okou", useUnmergedTree = true)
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

    private fun setQuotaAccounts(state: () -> WorkspaceSettingsState) {
        compose.setContent {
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
    }

    private fun fiveHour(used: Double = 20.0, resetAt: String? = null) =
        SubscriptionQuotaWindow(
            usedPercent = used,
            remainingPercent = 100.0 - used,
            resetAt = resetAt,
            windowSeconds = 18_000.0,
        )

    private fun weekly(used: Double = 40.0, resetAt: String? = null) =
        SubscriptionQuotaWindow(
            usedPercent = used,
            remainingPercent = 100.0 - used,
            resetAt = resetAt,
            windowSeconds = 604_800.0,
        )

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
                        accountItem(
                                id = "claude-active",
                                type = ModelAccountType.CLAUDE_CODE_OAUTH_TOKEN,
                                framework = ModelAccountFramework.CLAUDE_CODE,
                                email = "claude@example.test",
                                planType = "max",
                                subscriptionUsage =
                                    SubscriptionUsage(
                                        fiveHour = fiveHour,
                                        weekly = weekly,
                                        modelWindows = modelWindows,
                                    ),
                            )
                            .copy(subscriptionUsageCachedAt = cachedAt),
                    ),
                ),
        )

    private fun modelChoice(
        id: String,
        label: String,
        provider: ModelProvider,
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
        )

    private fun dialogSelectable(title: String) =
        hasText(title) and isSelectable() and hasAnyAncestor(isDialog())

    private fun dialogSelectableText(title: String) =
        hasText(title) and hasAnyAncestor(isSelectable() and hasAnyAncestor(isDialog()))

    private fun assertLeadingIconRow(
        label: String,
        row: SemanticsNodeInteraction,
        textNode: SemanticsNodeInteraction,
        verifyNoContentDescription: Boolean = false,
    ) {
        val rowBounds = row.getUnclippedBoundsInRoot()
        val textBounds = textNode.getUnclippedBoundsInRoot()
        // 16dp start padding + 20dp SettingsIcon + 12dp row gap = 48dp.
        assertEquals(label, 48f, (textBounds.left - rowBounds.left).value, 1f)
        if (verifyNoContentDescription) {
            assertFalse(SemanticsProperties.ContentDescription in row.fetchSemanticsNode().config)
        }
    }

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
                Column(
                    Modifier.width(widthDp.dp)
                        .padding(horizontal = horizontalPadding)
                        .verticalScroll(rememberScrollState()),
                    content = content,
                )
            }
        }
    }

    private fun assertNoOverlapAtNarrowLargeFont(
        width: MutableIntState,
        fontScale: MutableFloatState,
        labels: List<String>,
        overlapKind: String,
        tolerance: Float = 0f,
        matcherFor: (String) -> SemanticsMatcher,
        verifyNode: (SemanticsNodeInteraction, String) -> Unit = { _, _ -> },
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
            assertTrue(
                "$label overlapped prior $overlapKind",
                bounds.top.value >= previousBottom.value - tolerance,
            )
        }
        for (label in labels) {
            val node = compose.onNode(matcherFor(label)).performScrollTo().assertIsDisplayed()
            verifyNode(node, label)
        }
    }

    private fun assertMergedIconHeading(title: String) {
        val heading = compose.onNode(isHeading() and hasText(title))
        heading.performScrollTo().assertIsDisplayed().assertTextEquals(title)
        assertFalse(SemanticsProperties.ContentDescription in heading.fetchSemanticsNode().config)
        val headingBounds = heading.getUnclippedBoundsInRoot()
        val textBounds =
            compose.onNodeWithText(title, useUnmergedTree = true).getUnclippedBoundsInRoot()
        // 16dp ModelAccountProviderIcon + 8dp SettingsSection heading gap = 24dp.
        assertEquals(title, 24f, (textBounds.left - headingBounds.left).value, 1f)
    }

    private fun renderBuiltInTools(currentImage: String, paidModels: Boolean) {
        val service =
            object : BuiltInToolsService {
                override suspend fun catalog(): List<DataToolFamily> = emptyList()

                override suspend fun disabledTools(): Set<String> = emptySet()

                override suspend fun setEnabled(id: String, enabled: Boolean): Boolean = enabled

                override suspend fun imageModel(): String = currentImage

                override suspend fun selectImageModel(id: String): String = id

                override suspend fun paidImageModelsAvailable(): Boolean = paidModels
            }
        val model =
            BuiltInToolsSettings(
                scope,
                service,
                WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a"),
                cache = null,
                authorized = { true },
                onSessionFailure = { throw it },
                catalogClock = MemorySnapshotClock,
                notice = {},
            )
        compose.setContent {
            OkouTheme(dark = false) {
                val snackbar = remember { SnackbarHostState() }
                Column { BuiltInToolsPage("My Space", model, snackbar) {} }
            }
        }
    }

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
