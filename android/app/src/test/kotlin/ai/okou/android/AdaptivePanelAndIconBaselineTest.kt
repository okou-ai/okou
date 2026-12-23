package ai.okou.android

import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.auth.AccountAvatar
import ai.okou.android.auth.NativeAccount
import ai.okou.android.auth.SessionEntryScreen
import ai.okou.android.auth.SessionStage
import ai.okou.android.auth.SessionUiState
import ai.okou.android.auth.WorkspaceChooser
import ai.okou.android.auth.WorkspaceHeaderLabel
import ai.okou.android.auth.WorkspaceLogo
import ai.okou.android.auth.WorkspaceMembership
import ai.okou.android.chat.ChatArtifactActions
import ai.okou.android.chat.MessageArtifactCard
import ai.okou.android.chat.ReplyArtifact
import ai.okou.android.connectors.ConnectorAccountPolicyRow
import ai.okou.android.connectors.ConnectorMemberPolicy
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouActionRow
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.okouTypography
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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextStyle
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
        // The title starts on the row text's edge, 16 dp inside the sheet's 16 dp content edge.
        assertEquals(32f, (heading.bounds().left - sheet.left).value, 1f)
        assertUpdateSheetActions(sheet, bottomInset = 22f)
        // The sheet heading takes the shared top bar's titleMedium (iOS inline title).
        val title = okouTypography(GeistFontFamily).titleMedium
        assertTextStyle(heading, title.fontSize, title.lineHeight, title.fontWeight)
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
        // The facts are a card's rows: 16 dp inside the card, which sits 16 dp inside the sheet.
        val installed = unmergedText("Installed").assertIsDisplayed().bounds()
        assertEquals(32f, (installed.left - sheet.left).value, 1f)
        assertUpdateSheetActions(sheet, bottomInset = 12f)
        unmergedText("Available").assertIsDisplayed()
    }

    @Test
    fun settingsChoiceAndCheckRowsUseUnifiedMaterial3ListGeometry() {
        var expectedOnSurface = Color.Unspecified
        var expectedDisabled = Color.Unspecified
        setOkouContent {
            expectedOnSurface = MaterialTheme.colorScheme.onSurface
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
                OkouCheckRow(
                    "Single-line model",
                    selected = true,
                    onClick = {},
                    modifier = Modifier.testTag("check-single"),
                )
                OkouCheckRow(
                    "Two-line model",
                    selected = false,
                    onClick = {},
                    modifier = Modifier.testTag("check-two-line"),
                    detail = "Balances quality and speed",
                )
                OkouActionRow(
                    "Enabled option with a long wrapping headline to span full width",
                    UiR.drawable.okou_ic_images,
                    onClick = {},
                    modifier = Modifier.testTag("option-enabled"),
                )
                OkouActionRow(
                    "Disabled option",
                    UiR.drawable.okou_ic_folder,
                    onClick = {},
                    modifier = Modifier.testTag("option-disabled"),
                    enabled = false,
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
        // 15 dp above and below the 28 dp leading slot; the title 12 dp after it.
        assertRowGeometry(selectableRow, selectableLabel.bounds(), 58f, 56f, 52f)
        val body = OkouTypography.bodyLarge
        assertTextStyle(selectableLabel, body.fontSize, body.lineHeight, FontWeight.Normal)

        val actionRow = tag("choice-action").assertIsDisplayed().assertRole(Role.Button).bounds()
        assertRowGeometry(actionRow, unmergedText("Action choice").bounds(), 58f, 56f, 16f)

        val checkSingleLabel = unmergedText("Single-line model")
        assertRowGeometry(tag("check-single").bounds(), checkSingleLabel.bounds(), 56f, 16f)
        assertTextStyle(checkSingleLabel, body.fontSize, body.lineHeight, FontWeight.Normal)

        assertTrue(tag("check-two-line").bounds().height >= 72.dp)
        val supporting = OkouTypography.bodySmall
        assertTextStyle(
            unmergedText("Balances quality and speed"),
            supporting.fontSize,
            supporting.lineHeight,
        )

        val enabledOption = tag("option-enabled").bounds()
        val enabledTitle = "Enabled option with a long wrapping headline to span full width"
        val enabledLabel = unmergedText(enabledTitle).bounds()
        // As on iOS, 48 dp is the row's only vertical inset: two lines of text fit inside it.
        // Text that wraps keeps the icon's 28 dp slot and the 12 dp gap after it.
        assertTrue(enabledLabel.height > 40.dp)
        assertTrue(enabledOption.height >= 48.dp)
        assertTrue(enabledLabel.top >= enabledOption.top)
        assertTrue(enabledLabel.bottom <= enabledOption.bottom)
        assertRowGeometry(enabledOption, enabledLabel, null, 56f)
        assertTextColors(expectedOnSurface, enabledTitle)
        assertTextColors(expectedDisabled, "Disabled option")
    }

    @Test
    fun workspaceEntryProviderRowsAndChooserAvatarRowBaseline() {
        val workspaces =
            listOf(
                WorkspaceMembership("org-a", "Acme Workspace", "org:member"),
                WorkspaceMembership("org-b", "Beta Workspace", "org:member"),
            )
        var providerFillColor = 0
        var body = TextStyle.Default
        val showChooser = mutableStateOf(false)
        setOkouContent {
            providerFillColor = LocalOkouColors.current.tokens.card.toArgb()
            body = MaterialTheme.typography.bodyLarge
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

        // Sign-in lists each workspace as an iOS provider row: its own 56 dp button on the card
        // fill, a 32 dp logo 16 dp in, the name 12 dp after it in medium Body, and a chevron.
        val entryRow = text("Acme Workspace").assertIsDisplayed().assertRole(Role.Button)
        val entryLabel = unmergedText("Acme Workspace")
        assertRowGeometry(entryRow.bounds(), entryLabel.bounds(), 56f, 60f, 44f)
        assertTextStyle(entryLabel, body.fontSize, body.lineHeight, FontWeight.Medium)
        assertTextStyle(unmergedText("A"), size = 16.sp)
        val betaRow = text("Beta Workspace").assertIsDisplayed().bounds()
        assertEquals(12f, (betaRow.top - entryRow.bounds().bottom).value, 1f)
        val entryPixels = entryRow.pixels()
        assertEquals(
            providerFillColor,
            entryPixels[entryPixels.width / 2, entryPixels.height - 4].toArgb(),
        )

        // The switcher is a menu, as on iOS: 48 dp rows with the 28 dp logo, the name in the menus'
        // label style 12 dp after it, and the check at the end.
        compose.runOnIdle { showChooser.value = true }
        val chooserRow = text("Acme Workspace").assertIsDisplayed().assertIsSelected()
        val chooserLabel = unmergedText("Acme Workspace")
        assertRowGeometry(chooserRow.bounds(), chooserLabel.bounds(), 48f, 52f)
        assertTrue((chooserRow.bounds().right - chooserLabel.bounds().right).value >= 36f)
        assertTextStyle(chooserLabel, OkouTypography.labelLarge.fontSize)
    }

    @Test
    fun theHeaderHoldsTheWorkspaceNamesPlaceAndAFailedPhotoLeavesTheInitial() {
        val name = mutableStateOf<String?>(null)
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(httpStatusResponse(404)) }
            server.start()
            val account =
                NativeAccount(
                    "user-a",
                    "ada@okou.test",
                    "Ada",
                    server.url("/photo.png").toString(),
                )
            setOkouContent {
                Column {
                    Row { WorkspaceHeaderLabel("org-a", name.value, null, 48.dp) }
                    AccountAvatar(account, 48.dp)
                }
            }
            val placeholder = tag("workspace_name_placeholder").assertIsDisplayed().bounds()
            assertEquals(112f, (placeholder.right - placeholder.left).value, 1f)
            compose.waitUntil(10_000) {
                compose
                    .onAllNodesWithText("A", useUnmergedTree = true)
                    .fetchSemanticsNodes()
                    .isNotEmpty()
            }
            compose.runOnIdle { name.value = "Beta Workspace" }
            tag("workspace_name_placeholder").assertDoesNotExist()
        }
    }

    @OptIn(DelicateCoilApi::class)
    @Test
    fun workspaceLogoFailureFallsBackToTheWorkspacesOwnMark() {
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
                        LogoCase("logo-list-blank", "org-1", "/blank-list.png"),
                        LogoCase(
                            "logo-toolbar-named",
                            "org-3",
                            "/named-toolbar.png",
                            "Acme",
                            48.dp,
                        ),
                        LogoCase("logo-toolbar-blank", "org-3", "/blank-toolbar.png", size = 48.dp),
                    )
                val scaled =
                    listOf(
                        LogoCase("logo-scaled-named", "org-5", "/scaled-named.png", name = "Élan"),
                        LogoCase("logo-scaled-blank", "org-5", "/scaled-blank.png"),
                    )
                val urls =
                    (standard + scaled).associate { it.tag to server.url(it.path).toString() }

                var neutralTile = Color.Unspecified
                setOkouContent {
                    neutralTile = LocalOkouColors.current.fillHover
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

                // The mark is the workspace's texture, as iOS falls back, not the neutral tile.
                val mark = tag("logo-list-blank").pixels()
                assertTrue(
                    mark[mark.width / 2, mark.height / 2].toArgb() != neutralTile.toArgb(),
                )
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
                // The initial keeps its size at a large font scale, clear of the tile's top and
                // bottom.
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
    fun workspaceLogoWaitsOnTheNeutralTileUntilTheWorkspaceIsKnown() {
        var neutralTile = Color.Unspecified
        setOkouContent {
            neutralTile = LocalOkouColors.current.fillHover
            Column {
                Box(Modifier.testTag("unknown")) { WorkspaceLogo("org-1", null, null, 40.dp) }
                Box(Modifier.testTag("known")) {
                    WorkspaceLogo("org-1", "workspace-1234abcd", null, 40.dp)
                }
                Box(Modifier.testTag("round")) {
                    WorkspaceLogo("org-1", "workspace-1234abcd", null, 40.dp, CircleShape)
                }
            }
        }
        val unknown = tag("unknown").pixels()
        val known = tag("known").pixels()
        val round = tag("round").pixels()
        val middle = unknown.width / 2
        assertEquals(neutralTile.toArgb(), unknown[middle, middle].toArgb())
        assertTrue(known[middle, middle].toArgb() != neutralTile.toArgb())
        // Round marks keep the same artwork and only lose the rounded square's corners.
        assertEquals(known[middle, middle].toArgb(), round[middle, middle].toArgb())
        val corner = unknown.width / 9
        assertTrue(known[corner, corner].toArgb() != round[corner, corner].toArgb())
    }

    @Test
    fun trailingDisclosureIconsMatchThreeMaterial3HostTiers() {
        val policy = ConnectorMemberPolicy(allowed = true, enabled = true, expiresAt = null)
        val policyTitle = "Connector account with a long wrapping headline for bounds"
        val directoryHeading = "Workspace directory row with a long wrapping headline for bounds"
        val wrappingArtifactTitle = "Quarterly release notes document with wrapping headline text"
        val artifactTitle = mutableStateOf(wrappingArtifactTitle)
        var trailingValue = Color.Unspecified
        setOkouContent {
            trailingValue = LocalOkouColors.current.trailingValue
            Column(Modifier.width(360.dp)) {
                Box(Modifier.testTag("row-chevron")) { OkouRowChevron() }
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

        tag("row-chevron")
            .assertWidthIsEqualTo(OkouIconSize.inline)
            .assertHeightIsEqualTo(OkouIconSize.inline)
        for ((rowTag, content, endInset) in
            listOf(
                Triple("settings-row", unmergedText("System"), 36f),
                Triple("directory-row", unmergedText(directoryHeading), 44f),
                Triple("directory-skeleton", tag("directory-skeleton-line", true), 44f),
                Triple("outlined-selection", unmergedText("GitHub"), 44f),
                // A result opens like a link: no chevron, only the card's own padding.
                Triple("artifact-card-host", unmergedText(wrappingArtifactTitle), 16f),
            )) {
            assertRowGeometry(tag(rowTag).bounds(), content.bounds(), end = endInset)
        }

        val policyRow =
            tag("connector-policy-row").assert(hasText(policyTitle)).assert(hasText("Allow always"))
        assertRowGeometry(policyRow.bounds(), unmergedText(policyTitle).bounds(), null, 16f, 44f)

        compose.runOnIdle { artifactTitle.value = "Release notes" }
        tag("artifact-card-host").assertWidthIsEqualTo(360.dp).assertHeightIsAtLeast(48.dp)
        assertTextStyle(unmergedText("Release notes"), size = 16.sp, weight = FontWeight.Medium)
        assertTrue(trailingValue.toArgb() in tag("row-chevron").pixels().buffer)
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
        // iOS's empty state: a 24 dp glyph on a 52 dp circle, not an illustration.
        assertEquals(52f, (art.bottom - art.top).value, 1f)
        assertEquals(52f, (art.right - art.left).value, 1f)
        val textBounds = label.bounds()
        assertEquals(16.dp, textBounds.top - art.bottom)
        val illustratedStyle = label.textLayoutResult().layoutInput.style
        assertEquals(OkouTypography.titleMedium.fontSize, illustratedStyle.fontSize)
        assertEquals(22.sp, illustratedStyle.lineHeight)
        assertEquals(OkouTypography.titleMedium.letterSpacing, illustratedStyle.letterSpacing)
        assertEquals(FontWeight.Medium, illustratedStyle.fontWeight)
        // The group is centred in the page, as iOS places it.
        val spareTop = art.top - frame.top
        val spareBottom = frame.bottom - textBounds.bottom
        assertEquals(spareTop.value, spareBottom.value, 1f)

        // The mark never shrinks: it keeps its size while it fits, then leaves the text alone.
        compose.runOnIdle { height.value = 178.dp }
        val compactArt = image.assertIsDisplayed().bounds()
        assertEquals(52f, (compactArt.bottom - compactArt.top).value, 1f)
        assertEquals(16.dp, label.bounds().top - compactArt.bottom)

        compose.runOnIdle { height.value = 110.dp }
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
        // The pair keeps its natural widths at the end of the sheet, the action last.
        assertTrue((closeBounds.left - sheet.left).value > 16f)
        assertTrue(closeBounds.right < primaryBounds.left)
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
