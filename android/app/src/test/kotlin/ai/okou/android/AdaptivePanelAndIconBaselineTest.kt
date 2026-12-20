package ai.okou.android

import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.auth.SessionEntryScreen
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.SessionUiState
import ai.okou.android.auth.WorkspaceChooser
import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.ConnectorOptionRow
import ai.okou.android.chat.MessageArtifactCard
import ai.okou.android.chat.ReplyArtifact
import ai.okou.android.connectors.ConnectorAccountPolicyRow
import ai.okou.android.connectors.ConnectorChevron
import ai.okou.android.connectors.ConnectorMemberPolicy
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.settings.R as SettingsR
import ai.okou.android.preferences.MemberColorTheme
import ai.okou.android.preferences.PaletteSelectionSheet
import ai.okou.android.updates.UpdateCheck
import ai.okou.android.updates.UpdateSheet
import ai.okou.android.updates.UpdateTransfer
import ai.okou.android.updates.UpdateUiState
import ai.okou.android.updates.updateRelease
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.sp
import coil3.EventListener
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AdaptivePanelAndIconBaselineTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun updateSheetUsesSharedSettingsSheetChromeAndTitleLarge() {
        setUpdateSheetContent()
        val sheet = tag("update-sheet").assertIsDisplayed().bounds()
        tag("compact-panel-top-app-bar").assertDoesNotExist()
        val heading = text("App updates").assertIsDisplayed()
        assertEquals(16f, (heading.bounds().left - sheet.left).value, 1f)
        assertUpdateSheetActions(sheet, bottomInset = 22f)
        assertTextStyle(heading, 22.sp, 28.sp, FontWeight.Normal)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h440dp")
    fun updateSheetShortWindowUsesFullWidthChromeAndCompactMetadata() {
        setUpdateSheetContent()
        val sheet = tag("update-sheet").assertIsDisplayed().bounds()
        val bar = tag("compact-panel-top-app-bar").assertIsDisplayed().bounds()
        val divider =
            tag("compact-panel-divider").assertIsDisplayed().assertHeightIsEqualTo(1.dp).bounds()
        assertEquals(sheet.left, bar.left)
        assertEquals(sheet.right, bar.right)
        assertEquals(sheet.top, bar.top)
        assertEquals(bar.bottom, divider.top)
        assertEquals(bar.left, divider.left)
        assertEquals(bar.right, divider.right)
        text("App updates").assertIsDisplayed()
        val installed = text("Current version: 0.12.0").assertIsDisplayed().bounds()
        assertEquals(16f, (installed.left - sheet.left).value, 1f)
        assertUpdateSheetActions(sheet, bottomInset = 12f)
        compose.onNode(hasContentDescription("Package: ", substring = true)).assertIsDisplayed()
    }

    @Test
    fun settingsChoiceAndRadioRowsUseUnifiedMaterial3ListGeometry() {
        var expectedOnSurface = Color.Unspecified
        var expectedOnSurfaceVariant = Color.Unspecified
        var expectedDisabled = Color.Unspecified
        setOkouContent {
            expectedOnSurface = MaterialTheme.colorScheme.onSurface
            expectedOnSurfaceVariant = MaterialTheme.colorScheme.onSurfaceVariant
            expectedDisabled = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
            Column(Modifier.width(360.dp)) {
                SettingsChoiceRow(
                    "Selectable choice",
                    selected = true,
                    enabled = true,
                    onClick = {},
                    modifier = Modifier.testTag("choice-selectable"),
                    leading = { Icon(painterResource(UiR.drawable.okou_ic_folder), null) },
                )
                SettingsChoiceRow(
                    "Action choice",
                    selected = false,
                    enabled = true,
                    onClick = {},
                    modifier = Modifier.testTag("choice-action"),
                    leading = { Icon(painterResource(R.drawable.ic_create_new_folder), null) },
                    selectable = false,
                )
                SettingsRadioRow(
                    "Single-line model",
                    selected = true,
                    enabled = true,
                    supportingText = null,
                    modifier = Modifier.testTag("radio-single"),
                    onClick = {},
                )
                SettingsRadioRow(
                    "Two-line model",
                    selected = false,
                    enabled = true,
                    supportingText = "Balances quality and speed",
                    modifier = Modifier.testTag("radio-two-line"),
                    onClick = {},
                )
                ConnectorOptionRow(
                    "Enabled option with a long wrapping headline to span full width",
                    onClick = {},
                    modifier = Modifier.testTag("option-enabled"),
                    supportingText = "Ready",
                )
                ConnectorOptionRow(
                    "Disabled option",
                    onClick = {},
                    modifier = Modifier.testTag("option-disabled"),
                    enabled = false,
                    supportingText = "Preparing",
                )
            }
        }

        val selectableRow =
            tag("choice-selectable")
                .assertIsDisplayed()
                .assertIsSelected()
                .assertRole(Role.RadioButton)
                .bounds()
        val selectableLabel = unmergedText("Selectable choice")
        assertRowGeometry(selectableRow, selectableLabel.bounds(), 56f, 52f, 52f)
        assertTextStyle(selectableLabel, 16.sp, 24.sp, FontWeight.Normal)

        val actionRow = tag("choice-action").assertIsDisplayed().assertRole(Role.Button).bounds()
        assertRowGeometry(actionRow, unmergedText("Action choice").bounds(), 56f, 52f, 16f)

        val radioSingleLabel = unmergedText("Single-line model")
        assertRowGeometry(tag("radio-single").bounds(), radioSingleLabel.bounds(), 56f, 16f)
        assertTextStyle(radioSingleLabel, 16.sp, 24.sp, FontWeight.Normal)

        assertTrue(tag("radio-two-line").bounds().height >= 72.dp)
        assertTextStyle(unmergedText("Balances quality and speed"), 14.sp, 20.sp)

        val enabledOption = tag("option-enabled").bounds()
        val enabledTitle = "Enabled option with a long wrapping headline to span full width"
        assertTrue(enabledOption.height >= 72.dp)
        assertRowGeometry(enabledOption, unmergedText(enabledTitle).bounds(), null, 52f, 52f)
        assertTextColors(expectedOnSurface, enabledTitle)
        assertTextColors(expectedOnSurfaceVariant, "Ready")
        assertTextColors(expectedDisabled, "Disabled option", "Preparing")
    }

    @Test
    fun workspaceEntryAndChooserShareFortyDpAvatarRowBaseline() {
        val workspaces =
            listOf(
                WorkspaceMembership("org-a", "Acme Workspace", "org:member"),
                WorkspaceMembership("org-b", "Beta Workspace", "org:member"),
            )
        var groupSurfaceColor = 0
        val showChooser = mutableStateOf(false)
        setOkouContent {
            groupSurfaceColor = MaterialTheme.colorScheme.surfaceContainerLow.toArgb()
            if (!showChooser.value) {
                SessionEntryScreen(
                    SessionUiState(1L, SessionStage.ChooseWorkspace, memberships = workspaces),
                    retry = {},
                    chooseWorkspace = {},
                    signOut = {},
                )
            } else {
                WorkspaceChooser(
                    "org-a",
                    workspaces,
                    null,
                    canSwitch = true,
                    chooseWorkspace = {},
                    dismiss = {},
                )
            }
        }

        fun assertWorkspaceRow(selected: Boolean): SemanticsNodeInteraction {
            val row = text("Acme Workspace").assertIsDisplayed()
            if (selected) row.assertIsSelected()
            val labelNode = unmergedText("Acme Workspace")
            assertRowGeometry(row.bounds(), labelNode.bounds(), 60f, 68f, 52f)
            assertTextStyle(
                labelNode,
                size = 16.sp,
                lineHeight = if (selected) null else 24.sp,
                weight = if (selected) null else FontWeight.Normal,
            )
            return row
        }

        val rowPixels = assertWorkspaceRow(selected = false).pixels()
        assertEquals(
            groupSurfaceColor,
            rowPixels[rowPixels.width / 2, rowPixels.height - 2].toArgb(),
        )

        compose.runOnIdle { showChooser.value = true }
        assertWorkspaceRow(selected = true)
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun workspaceLogoFailureRendersSixteenSpInitialAtListAndToolbarSizes() {
        val app = compose.activity.application
        val originalLoader = SingletonImageLoader.get(app)
        val errors = AtomicInteger(0)
        SingletonImageLoader.setUnsafe(
            originalLoader
                .newBuilder()
                .memoryCache(null)
                .diskCache(null)
                .eventListener(
                    object : EventListener() {
                        override fun onError(request: ImageRequest, result: ErrorResult) {
                            errors.incrementAndGet()
                        }
                    },
                )
                .build(),
        )
        try {
            MockWebServer().use { server ->
                repeat(6) { server.enqueue(httpStatusResponse(404)) }
                server.start()
                val standard =
                    listOf(
                        LogoCase("logo-list-named", "org-1", "/named-list.png", name = "Acme"),
                        LogoCase("logo-list-blank", "org-2", "/blank-list.png"),
                        LogoCase(
                            "logo-toolbar-named",
                            "org-3",
                            "/named-toolbar.png",
                            "Acme",
                            48.dp,
                        ),
                        LogoCase("logo-toolbar-blank", "org-4", "/blank-toolbar.png", size = 48.dp),
                    )
                val scaled =
                    listOf(
                        LogoCase("logo-scaled-named", "org-5", "/scaled-named.png", name = "Élan"),
                        LogoCase("logo-scaled-blank", "org-6", "/scaled-blank.png"),
                    )
                val urls =
                    (standard + scaled).associate { it.tag to server.url(it.path).toString() }

                setOkouContent {
                    Column {
                        RenderLogos(standard, urls)
                        val largeFont = Density(LocalDensity.current.density, fontScale = 2f)
                        CompositionLocalProvider(LocalDensity provides largeFont) {
                            RenderLogos(scaled, urls)
                        }
                    }
                }

                // Coil reports errors before AsyncImage delivers them to the logo. The initials
                // are only exposed in the unmerged tree because the parent announces the name.
                val acmeInitials = compose.onAllNodesWithText("A", useUnmergedTree = true)
                val elanInitial = compose.onAllNodesWithText("É", useUnmergedTree = true)
                compose.waitUntil("six logo failures and the three fallback initials", 5_000) {
                    shadowOf(Looper.getMainLooper()).idle()
                    errors.get() >= 6 &&
                        acmeInitials.fetchSemanticsNodes().size == 2 &&
                        elanInitial.fetchSemanticsNodes().size == 1
                }
                compose.waitForIdle()

                for ((named, blank) in
                    listOf(
                        "logo-list-named" to "logo-list-blank",
                        "logo-toolbar-named" to "logo-toolbar-blank",
                    )) {
                    assertTrue(pixelDiffCount(tag(named).pixels(), tag(blank).pixels()) > 10)
                }
                val scaledNamed = tag("logo-scaled-named").pixels()
                val scaledBlank = tag("logo-scaled-blank").pixels()
                assertTrue(pixelDiffCount(scaledNamed, scaledBlank) > 10)
                // Capped fallback glyph stays clear of the top and bottom 2px border of the circle.
                val midX = scaledBlank.width / 2
                assertEquals(scaledBlank[midX, 1].toArgb(), scaledNamed[midX, 1].toArgb())
                assertEquals(
                    scaledBlank[midX, scaledBlank.height - 2].toArgb(),
                    scaledNamed[midX, scaledNamed.height - 2].toArgb(),
                )
            }
        } finally {
            SingletonImageLoader.setUnsafe(originalLoader)
        }
    }

    @Test
    fun trailingDisclosureIconsMatchThreeMaterial3HostTiers() {
        val policy = ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)
        val policyTitle = "Connector account with a long wrapping headline for bounds"
        val directoryHeading = "Workspace directory row with a long wrapping headline for bounds"
        val wrappingArtifactTitle = "Quarterly release notes document with wrapping headline text"
        val artifactTitle = mutableStateOf(wrappingArtifactTitle)
        setOkouContent {
            Column(Modifier.width(360.dp)) {
                Box(Modifier.testTag("connector-chevron")) { ConnectorChevron() }
                SettingsRow(
                    "Appearance",
                    leading = { SettingsIcon(SettingsR.drawable.ic_palette) },
                    modifier = Modifier.testTag("settings-row"),
                    value = "System",
                    onClick = {},
                )
                WorkspaceToolDirectoryRow(
                    directoryHeading,
                    selected = false,
                    onClick = {},
                    modifier = Modifier.testTag("directory-row"),
                    leading = { Box(Modifier.size(20.dp)) },
                )
                WorkspaceToolDirectoryRowSkeleton(
                    Modifier.testTag("directory-skeleton"),
                    supportingContent = {},
                ) {
                    Box(Modifier.fillMaxWidth().height(14.dp).testTag("directory-skeleton-line"))
                }
                OkouOutlinedSelectionField(
                    "Provider",
                    "GitHub",
                    Modifier.testTag("outlined-selection"),
                    onClick = {},
                )
                ConnectorAccountPolicyRow(
                    policyTitle,
                    policy,
                    enabled = true,
                    update = {},
                    modifier = Modifier.testTag("connector-policy-row"),
                )
                Box(Modifier.fillMaxWidth().testTag("artifact-card-host")) {
                    MessageArtifactCard(
                        ReplyArtifact("/artifacts/report.md", artifactTitle.value),
                        turnKey = "turn-1",
                        actions =
                            ChatArtifactActions(
                                open = { _, _ -> },
                                restoreKey = null,
                                restored = {},
                            ),
                    )
                }
            }
        }

        tag("connector-chevron").assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
        for ((rowTag, content, endInset) in
            listOf(
                Triple("settings-row", unmergedText("System"), 52f),
                Triple("directory-row", unmergedText(directoryHeading), 52f),
                Triple("directory-skeleton", tag("directory-skeleton-line", true), 52f),
                Triple("outlined-selection", unmergedText("GitHub"), 48f),
                Triple("artifact-card-host", unmergedText(wrappingArtifactTitle), 44f),
            )) {
            assertRowGeometry(tag(rowTag).bounds(), content.bounds(), end = endInset)
        }

        val policyRow =
            tag("connector-policy-row").assert(hasText(policyTitle)).assert(hasText("Allow always"))
        assertRowGeometry(policyRow.bounds(), unmergedText(policyTitle).bounds(), null, 16f, 52f)

        compose.runOnIdle { artifactTitle.value = "Release notes" }
        tag("artifact-card-host").assertWidthIsEqualTo(360.dp).assertHeightIsEqualTo(60.dp)
        assertTextStyle(unmergedText("Release notes"), size = 14.sp, weight = FontWeight.SemiBold)
        val chevron =
            tag("resource-card-trailing-icon", useUnmergedTree = true)
                .assertWidthIsEqualTo(24.dp)
                .assertHeightIsEqualTo(24.dp)
        val tint = resolvePalette(OkouColorPalette.DEFAULT, false).onSurfaceVariant
        assertTrue(
            "Artifact chevron should render in OnSurfaceVariant",
            tint.toArgb() in chevron.pixels().buffer,
        )
    }

    @Test
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun paletteSelectionSheetUsesSingleColumnWhenChoiceRowChromeConstrainsWords() =
        assertPaletteLayout(twoColumns = false)

    @Test
    @Config(qualifiers = "en-rUS-w420dp-h800dp")
    fun paletteSelectionSheetKeepsTwoColumnsWithoutMidWordWrappingWhenUnconstrained() =
        assertPaletteLayout(twoColumns = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun illustratedGroupFitsTheResultViewportOrFallsBackToText() {
        val height = mutableStateOf(360.dp)
        setOkouContent {
            ContentEmpty(
                R.string.chat_empty_unread,
                viewportHeight = height.value,
                modifier = Modifier.width(300.dp).height(height.value).testTag("empty_viewport"),
                horizontalInset = 16.dp,
            )
        }
        val viewport = tag("empty_viewport")
        val image = tag("content-empty-illustration")
        val label = text("No unread chats")

        val frame = viewport.bounds()
        val art = image.assertIsDisplayed().bounds()
        assertEquals(130f, (art.bottom - art.top).value, 1f)
        assertTrue(art.right - art.left <= 160.dp)
        val textBounds = label.bounds()
        assertEquals(16.dp, textBounds.top - art.bottom)
        val illustratedStyle = label.textLayoutResult().layoutInput.style
        assertEquals(OkouTypography.titleMedium.fontSize, illustratedStyle.fontSize)
        assertEquals(OkouTypography.titleMedium.lineHeight, illustratedStyle.lineHeight)
        assertEquals(OkouTypography.titleMedium.letterSpacing, illustratedStyle.letterSpacing)
        assertEquals(FontWeight.Medium, illustratedStyle.fontWeight)
        val spareTop = art.top - frame.top - 16.dp
        val spareBottom = frame.bottom - textBounds.bottom - 16.dp
        assertEquals((spareTop * 1.5f).value, spareBottom.value, 1.dp.value)

        compose.runOnIdle { height.value = 178.dp }
        val compactArt = image.assertIsDisplayed().bounds()
        assertEquals(91f, (compactArt.bottom - compactArt.top).value, 1f)
        assertTrue(compactArt.right - compactArt.left <= 112.dp)
        assertEquals(12.dp, label.bounds().top - compactArt.bottom)

        compose.runOnIdle { height.value = 122.dp }
        image.assertDoesNotExist()
        val fallback = label.assertIsDisplayed().bounds()
        val shortFrame = viewport.bounds()
        assertEquals(16.dp, fallback.left - shortFrame.left)
        assertEquals(24.dp, fallback.top - shortFrame.top)
        assertEquals(
            illustratedStyle.copy(textAlign = TextAlign.Start),
            label.textLayoutResult().layoutInput.style,
        )
    }

    private fun setOkouContent(content: @Composable () -> Unit) {
        compose.setContent { OkouTheme(false, content = content) }
    }

    private fun tag(name: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithTag(name, useUnmergedTree = useUnmergedTree)

    private fun text(label: String) = compose.onNodeWithText(label)

    private fun unmergedText(label: String) = compose.onNodeWithText(label, useUnmergedTree = true)

    private fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    private fun SemanticsNodeInteraction.pixels() = captureToImage().toPixelMap()

    private fun SemanticsNodeInteraction.assertRole(role: Role) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, role))

    private fun setUpdateSheetContent() {
        val state =
            UpdateUiState(
                installedVersion = "0.12.0",
                info = AndroidUpdates(null, updateRelease("0.13.0")),
                check = UpdateCheck.Checked,
                transfer = UpdateTransfer.Idle,
                sdk = 35,
            )
        setOkouContent { UpdateSheet(state, {}, {}, {}, installProgress = null, close = {}) }
    }

    private fun assertUpdateSheetActions(sheet: DpRect, bottomInset: Float) {
        val closeBounds = text("Close").assertIsDisplayed().bounds()
        val primaryBounds = text("Download update").assertIsDisplayed().bounds()
        assertEquals(16f, (closeBounds.left - sheet.left).value, 1f)
        assertEquals(16f, (sheet.right - primaryBounds.right).value, 1f)
        assertEquals(bottomInset, (sheet.bottom - closeBounds.bottom).value, 1f)
    }

    private fun assertPaletteLayout(twoColumns: Boolean) {
        setOkouContent {
            PaletteSelectionSheet("Color theme", {}, MemberColorTheme.DEFAULT, dark = false) {}
        }
        val defaultBounds = text("Default").assertIsDisplayed().bounds()
        val goldenBounds = text("Golden hour").assertIsDisplayed().bounds()
        if (twoColumns) {
            assertEquals(defaultBounds.top.value, goldenBounds.top.value, 1f)
            assertTrue(goldenBounds.left > defaultBounds.right)
        } else {
            assertEquals(defaultBounds.left.value, goldenBounds.left.value, 1f)
            assertTrue(goldenBounds.top >= defaultBounds.bottom)
        }
        assertEquals(1, unmergedText("Daydream").textLayoutResult().lineCount)
    }

    private fun assertRowGeometry(
        row: DpRect,
        content: DpRect,
        height: Float? = null,
        start: Float? = null,
        end: Float? = null,
    ) {
        if (height != null) assertEquals(height, row.height.value, 1f)
        if (start != null) assertEquals(start, (content.left - row.left).value, 1f)
        if (end != null) assertEquals(end, (row.right - content.right).value, 1f)
    }

    private fun assertTextStyle(
        node: SemanticsNodeInteraction,
        size: TextUnit,
        lineHeight: TextUnit? = null,
        weight: FontWeight? = null,
    ) {
        val style = node.textLayoutResult().layoutInput.style
        assertEquals(size, style.fontSize)
        if (lineHeight != null) assertEquals(lineHeight, style.lineHeight)
        if (weight != null) assertEquals(weight, style.fontWeight)
    }

    private fun assertTextColors(expected: Color, vararg labels: String) {
        for (label in labels) {
            assertEquals(
                label,
                expected,
                unmergedText(label).textLayoutResult().layoutInput.style.color,
            )
        }
    }

    private data class LogoCase(
        val tag: String,
        val orgId: String,
        val path: String,
        val name: String = "workspace-1234abcd",
        val size: Dp = 40.dp,
    )

    @Composable
    private fun RenderLogos(cases: List<LogoCase>, urls: Map<String, String>) {
        cases.forEach { logo ->
            Box(Modifier.testTag(logo.tag)) {
                WorkspaceLogo(logo.orgId, logo.name, urls.getValue(logo.tag), logo.size)
            }
        }
    }

    private fun pixelDiffCount(first: PixelMap, second: PixelMap): Int {
        var diffs = 0
        for (y in 0 until minOf(first.height, second.height)) {
            for (x in 0 until minOf(first.width, second.width)) {
                if (first[x, y].toArgb() != second[x, y].toArgb()) diffs++
            }
        }
        return diffs
    }
}
