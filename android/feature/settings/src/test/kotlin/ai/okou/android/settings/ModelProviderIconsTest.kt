package ai.okou.android.settings

import ai.okou.android.MemorySnapshotClock
import ai.okou.android.OkouTheme
import ai.okou.android.api.generated.ImageToolVendor
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemFramework
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItemType
import ai.okou.android.api.generated.UserModelsModelsItemProvider
import ai.okou.android.api.generated.imageToolOptions
import ai.okou.android.api.generated.publicImageToolOptions
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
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
    fun providerAndVendorMappersCoverEveryCatalogEntryWithLoadableDrawables() {
        assertEquals(
            UiR.drawable.okou_logomark,
            modelProviderIcon(UserModelsModelsItemProvider.BUILT_IN),
        )
        assertEquals(
            R.drawable.ic_brand_anthropic,
            modelProviderIcon(UserModelsModelsItemProvider.CLAUDE),
        )
        assertEquals(
            R.drawable.ic_brand_openai,
            modelProviderIcon(UserModelsModelsItemProvider.CODEX),
        )
        assertEquals(
            R.drawable.ic_brand_gemini,
            modelProviderIcon(UserModelsModelsItemProvider.ANTIGRAVITY),
        )
        for (provider in UserModelsModelsItemProvider.entries) {
            assertNotNull(compose.activity.getDrawable(modelProviderIcon(provider)))
        }

        assertEquals(R.drawable.ic_brand_openai, imageToolVendorIcon(ImageToolVendor.OPEN_AI))
        assertEquals(R.drawable.ic_brand_gemini, imageToolVendorIcon(ImageToolVendor.GOOGLE))
        assertEquals(
            R.drawable.ic_brand_bytedance,
            imageToolVendorIcon(ImageToolVendor.BYTE_DANCE),
        )
        assertEquals(R.drawable.ic_brand_recraft, imageToolVendorIcon(ImageToolVendor.RECRAFT))
        assertEquals(R.drawable.ic_brand_qwen, imageToolVendorIcon(ImageToolVendor.ALIBABA))
        assertEquals(
            R.drawable.ic_brand_flux,
            imageToolVendorIcon(ImageToolVendor.BLACK_FOREST_LABS),
        )
        for (vendor in ImageToolVendor.entries) {
            assertNotNull(compose.activity.getDrawable(imageToolVendorIcon(vendor)))
        }

        assertEquals(
            R.drawable.ic_brand_openai,
            modelAccountProviderIcon(ModelAccountProvider.ChatGPT),
        )
        assertEquals(
            R.drawable.ic_brand_anthropic,
            modelAccountProviderIcon(ModelAccountProvider.Claude),
        )
        assertEquals(
            R.drawable.ic_brand_gemini,
            modelAccountProviderIcon(ModelAccountProvider.GoogleAi),
        )
        for (provider in ModelAccountProvider.entries) {
            assertNotNull(compose.activity.getDrawable(modelAccountProviderIcon(provider)))
        }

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
    fun modelPickerRowsRenderLeadingBrandIconsAcrossProvidersThemesAndLargeFont() {
        val width = mutableIntStateOf(400)
        val fontScale = mutableFloatStateOf(1.0f)
        val dark = mutableStateOf(false)
        val choices =
            listOf(
                DefaultModelChoice(
                    id = "gpt-5.6-sol",
                    label = "GPT 5.6 Sol",
                    canSelect = true,
                    efforts = emptyList(),
                    defaultEffort = null,
                    fastMultiplier = null,
                    provider = UserModelsModelsItemProvider.CODEX,
                ),
                DefaultModelChoice(
                    id = "claude-sonnet-5",
                    label = "Claude Sonnet 5",
                    canSelect = true,
                    efforts = emptyList(),
                    defaultEffort = null,
                    fastMultiplier = null,
                    provider = UserModelsModelsItemProvider.CLAUDE,
                ),
                DefaultModelChoice(
                    id = "gemini-4-neon",
                    label = "Gemini 4 Neon",
                    canSelect = true,
                    efforts = emptyList(),
                    defaultEffort = null,
                    fastMultiplier = null,
                    reconnectRequired = true,
                    provider = UserModelsModelsItemProvider.ANTIGRAVITY,
                ),
                DefaultModelChoice(
                    id = "gpt-pro-restricted",
                    label = "GPT Pro Restricted",
                    canSelect = false,
                    efforts = emptyList(),
                    defaultEffort = null,
                    fastMultiplier = null,
                    provider = UserModelsModelsItemProvider.CODEX,
                ),
            )
        val selectedId = mutableStateOf<String?>("gpt-5.6-sol")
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
                    val focused = remember { mutableStateOf<String?>(null) }
                    val backFocus = remember { FocusRequester() }
                    Column(
                        Modifier.width(width.intValue.dp).verticalScroll(rememberScrollState()),
                    ) {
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
            }
        }

        val labels =
            listOf("Okou", "GPT 5.6 Sol", "Claude Sonnet 5", "Gemini 4 Neon", "GPT Pro Restricted")
        for (label in labels) {
            val row = compose.onNode(hasText(label) and isSelectable())
            val rowBounds = row.getUnclippedBoundsInRoot()
            val textBounds =
                compose.onNodeWithText(label, useUnmergedTree = true).getUnclippedBoundsInRoot()
            // 16dp start padding + 20dp SettingsIcon + 12dp row gap = 48dp.
            assertEquals(label, 48f, (textBounds.left - rowBounds.left).value, 1f)
            assertFalse(SemanticsProperties.ContentDescription in row.fetchSemanticsNode().config)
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

        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val boundsByLabel = labels.map { label ->
                val node = compose.onNode(hasText(label) and isSelectable())
                label to node.getUnclippedBoundsInRoot()
            }
            for (index in 1 until boundsByLabel.size) {
                val (label, bounds) = boundsByLabel[index]
                val previousBottom = boundsByLabel[index - 1].second.bottom
                assertTrue(
                    "$label overlapped prior row",
                    bounds.top.value >= previousBottom.value - 0.5f,
                )
            }
            for (label in labels) {
                val node = compose.onNode(hasText(label) and isSelectable())
                node.performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Test
    fun imageModelPickerRendersLeadingVendorIconsForAllPublicAndLegacyModels() {
        renderBuiltInTools(currentImage = "fal-ai/flux-pro/v1.1", paidModels = true)
        compose.onNodeWithText("Image generation model").assertIsEnabled().performClick()
        val list = compose.onNode(hasScrollToIndexAction() and hasAnyAncestor(isDialog()))
        val sampleByVendor =
            listOf(
                "gpt-image-2" to "GPT Image 2",
                "google/nano-banana-2-lite" to "Nano Banana 2 Lite",
                "bytedance-seed/seedream-5-5" to "Seedream 5.5",
                "recraft/recraft-v4.1-vector" to "Recraft V4.1 Vector",
                "alibaba/qwen-image-3/text-to-image" to "Qwen Image 3",
                "black-forest-labs/flux-3-1-image" to "FLUX 3.1 Image",
                "fal-ai/flux-pro/v1.1" to "Flux Pro v1.1",
            )
        for ((id, title) in sampleByVendor) {
            list.performScrollToKey(id)
            val row =
                compose.onNode(hasText(title) and isSelectable() and hasAnyAncestor(isDialog()))
            row.assertIsDisplayed()
            val rowBounds = row.getUnclippedBoundsInRoot()
            val textMatcher =
                hasText(title) and hasAnyAncestor(isSelectable() and hasAnyAncestor(isDialog()))
            val textBounds =
                compose.onNode(textMatcher, useUnmergedTree = true).getUnclippedBoundsInRoot()
            // 16dp start padding + 20dp SettingsIcon + 12dp row gap = 48dp.
            assertEquals(title, 48f, (textBounds.left - rowBounds.left).value, 1f)
            assertFalse(SemanticsProperties.ContentDescription in row.fetchSemanticsNode().config)
        }
    }

    @Test
    fun freePlanImageModelPickerKeepsLeadingVendorIconsOnDisabledPaidRows() {
        renderBuiltInTools(currentImage = "gpt-image-2", paidModels = false)
        compose.onNodeWithText("Image generation model").assertIsEnabled().performClick()
        val enabledRow =
            compose.onNode(hasText("GPT Image 2") and isSelectable() and hasAnyAncestor(isDialog()))
        enabledRow.assertIsSelected()
        val disabledMatcher =
            hasText("GPT Image 2.5 Flare") and
                isSelectable() and
                hasAnyAncestor(isDialog()) and
                SemanticsMatcher.expectValue(
                    SemanticsProperties.StateDescription,
                    "Requires a paid plan",
                )
        val disabledRow = compose.onNode(disabledMatcher).assertIsNotEnabled()
        val rows = listOf("GPT Image 2" to enabledRow, "GPT Image 2.5 Flare" to disabledRow)
        for ((title, row) in rows) {
            val rowBounds = row.getUnclippedBoundsInRoot()
            val textMatcher =
                hasText(title) and hasAnyAncestor(isSelectable() and hasAnyAncestor(isDialog()))
            val textBounds =
                compose.onNode(textMatcher, useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals(title, 48f, (textBounds.left - rowBounds.left).value, 1f)
        }
    }

    @Test
    fun modelAccountsHeadingsMergeLeadingProviderIconsAcrossSkeletonAndLoadedStates() {
        val width = mutableIntStateOf(400)
        val fontScale = mutableFloatStateOf(1.0f)
        val dark = mutableStateOf(false)
        val state = mutableStateOf(WorkspaceSettingsState())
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
                    Column(
                        Modifier.width(width.intValue.dp).verticalScroll(rememberScrollState()),
                    ) {
                        ModelAccounts(
                            workspace = "Test workspace",
                            state = state.value,
                            viewportHeight = 800.dp,
                            activateAccount = {},
                            openOnWeb = {},
                        )
                    }
                }
            }
        }

        for (title in listOf("ChatGPT", "Claude")) {
            assertMergedIconHeading(title)
        }

        val chatGpt =
            accountItem(
                id = "chatgpt-1",
                type = RecoverySubscriptionsSubscriptionsItemType.CODEX_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
                email = "chatgpt@example.test",
            )
        val claude =
            accountItem(
                id = "claude-1",
                type = RecoverySubscriptionsSubscriptionsItemType.CLAUDE_CODE_OAUTH_TOKEN,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CLAUDE_CODE,
                email = "claude@example.test",
            )
        val googleAi =
            accountItem(
                id = "google-1",
                type = RecoverySubscriptionsSubscriptionsItemType.ANTIGRAVITY,
                framework = RecoverySubscriptionsSubscriptionsItemFramework.CODEX,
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

        compose.runOnIdle {
            width.intValue = 320
            fontScale.floatValue = 2.0f
        }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val boundsByTitle = allProviders.map { title ->
                val node = compose.onNode(isHeading() and hasText(title))
                title to node.getUnclippedBoundsInRoot()
            }
            for (index in 1 until boundsByTitle.size) {
                val (title, bounds) = boundsByTitle[index]
                val previousBottom = boundsByTitle[index - 1].second.bottom
                assertTrue(
                    "$title overlapped prior section",
                    bounds.top.value >= previousBottom.value,
                )
            }
            for (title in allProviders) {
                val heading = compose.onNode(isHeading() and hasText(title))
                heading.performScrollTo().assertIsDisplayed().assertTextEquals(title)
            }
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
        type: RecoverySubscriptionsSubscriptionsItemType,
        framework: RecoverySubscriptionsSubscriptionsItemFramework,
        email: String,
    ) =
        RecoverySubscriptionsSubscriptionsItem(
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
