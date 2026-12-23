package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.settings.ImageToolVendor
import ai.okou.android.api.generated.settings.imageToolOptions
import ai.okou.android.api.generated.settings.publicImageToolOptions
import ai.okou.android.auth.WorkspaceIdentity
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.unit.Density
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
    fun modelListGroupsModelsUnderTheirCompanyAtEveryFontSize() {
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
                    page = ModelPickerPage.Models,
                    openPage = {},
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
            listOf("Okou", "GPT 5.6 Sol", "GPT Pro Restricted", "Claude Sonnet 5", "Gemini 4 Neon")
        for (label in labels) {
            val row = compose.onNode(hasText(label) and isSelectable())
            // The company's mark leads its section header, so a row is text alone on the row edge.
            val textLeft =
                compose
                    .onNodeWithText(label, useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
                    .left
            assertEquals(label, 16f, (textLeft - row.getUnclippedBoundsInRoot().left).value, 1f)
            assertFalse(SemanticsProperties.ContentDescription in row.fetchSemanticsNode().config)
        }
        for (company in listOf("ChatGPT / Codex", "Claude Code", "Google AI")) {
            compose.onNode(hasText(company) and isHeading()).assertExists()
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
    ) {
        val rowBounds = row.getUnclippedBoundsInRoot()
        val textBounds = textNode.getUnclippedBoundsInRoot()
        // 16dp start padding + 28dp leading slot (iOS rowLeadingSlot) + 12dp row gap = 56dp.
        assertEquals(label, 56f, (textBounds.left - rowBounds.left).value, 1f)
        assertFalse(SemanticsProperties.ContentDescription in row.fetchSemanticsNode().config)
    }

    @Composable
    private fun ScaledColumn(
        widthDp: Int,
        fontScale: Float,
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
                    Modifier.width(widthDp.dp).verticalScroll(rememberScrollState()),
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
        // 20dp ModelAccountProviderIcon (iOS providerMark) + 8dp heading gap = 28dp.
        assertEquals(title, 28f, (textBounds.left - headingBounds.left).value, 1f)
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
    ) =
        ModelAccountSubscription(
            id = id,
            isActive = true,
            type = type,
            framework = framework,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = "2026-01-01T00:00:00Z",
            accountEmail = email,
            needsReconnect = false,
            lastRefreshErrorCode = null,
        )
}
