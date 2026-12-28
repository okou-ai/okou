package ai.okou.android

import ai.okou.android.artifacts.ArtifactRowPlaceholder
import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.*
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.feature.chatlist.R as ChatListR
import ai.okou.android.preferences.*
import ai.okou.android.updates.*
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.compose.ui.unit.height
import coil3.*
import coil3.annotation.DelicateCoilApi
import coil3.request.*
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class AdaptivePanelAndIconBaselineTest : ActivityComposeFixture() {

    @Test
    fun updateSheetUsesSharedSettingsSheetChromeAndTitleLarge() {
        setUpdateSheetContent()
        val sheet = tag("update-sheet").displayedBounds()
        tag("compact-panel-top-app-bar").assertDoesNotExist()
        val heading = text("App updates").assertIsDisplayed()
        // The title starts on the row text's edge, 16 dp inside the sheet's 16 dp content edge.
        assertEquals(32f, (heading.bounds().left - sheet.left).value, 1f)
        assertUpdateSheetActions(sheet, bottomInset = 22f)
        // The sheet heading takes the shared top bar's titleMedium (iOS inline title).
        val title = okouTypography(GeistFontFamily).titleMedium
        heading.assertTypography(title.fontSize, title.lineHeight, title.fontWeight)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h440dp")
    fun updateSheetShortWindowUsesFullWidthChromeAndCompactMetadata() {
        setUpdateSheetContent()
        val sheet = tag("update-sheet").displayedBounds()
        val bar = tag("compact-panel-top-app-bar").displayedBounds()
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
        val installed = unmergedText("Installed").displayedBounds()
        assertEquals(32f, (installed.left - sheet.left).value, 1f)
        assertUpdateSheetActions(sheet, bottomInset = 12f)
        unmergedText("Available").assertIsDisplayed()
    }

    @Test
    fun wrappingActionLabelStaysInsideTheTouchTarget() {
        val title = "Enabled option with a long wrapping headline to span full width"
        compose.setOkouContent {
            OkouActionRow(
                title,
                UiR.drawable.okou_ic_images,
                onClick = {},
                modifier = Modifier.width(360.dp).testTag("option-enabled"),
            )
        }
        val row = tag("option-enabled").assertHasClickAction().assertHeightIsAtLeast(48.dp).bounds()
        val label = unmergedText(title)
        assertTrue(label.textLayoutResult().lineCount > 1)
        assertTrue(label.bounds().top >= row.top)
        assertTrue(label.bounds().bottom <= row.bottom)
    }

    @Test
    fun theHeaderHoldsTheWorkspaceNamesPlaceAndAFailedPhotoLeavesTheInitial() {
        val name = mutableStateOf<String?>(null)
        MockWebServer().use { server ->
            repeat(3) { server.enqueue(httpStatusResponse(404)) }
            server.start()
            val account =
                NativeAccount("user-a", "ada@okou.test", "Ada", server.url("/photo.png").toString())
            compose.setOkouContent {
                Column {
                    Row { WorkspaceHeaderLabel("org-a", name.value, null, 48.dp) }
                    AccountAvatar(account, 48.dp)
                }
            }
            val placeholder = tag("workspace_name_placeholder").displayedBounds()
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
        val originalLoader = SingletonImageLoader.get(compose.activity.application)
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
                compose.setOkouContent {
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
                waitMainIdle("six logo failures and the three fallback initials", 5_000) {
                    errors.get() >= 6 &&
                        acmeInitials.fetchSemanticsNodes().size == 2 &&
                        elanInitial.fetchSemanticsNodes().size == 1
                }
                compose.waitForIdle()

                // The mark is the workspace's texture, as iOS falls back, not the neutral tile.
                val mark = tag("logo-list-blank").pixels()
                assertTrue(mark[mark.width / 2, mark.height / 2].toArgb() != neutralTile.toArgb())
                for ((named, blank) in
                    listOf(
                        "logo-list-named" to "logo-list-blank",
                        "logo-toolbar-named" to "logo-toolbar-blank",
                    )) assertTrue(pixelDiffCount(tag(named).pixels(), tag(blank).pixels()) > 10)
                val scaledNamed = tag("logo-scaled-named").pixels()
                val scaledBlank = tag("logo-scaled-blank").pixels()
                assertTrue(pixelDiffCount(scaledNamed, scaledBlank) > 10)
                // The initial keeps its size at a large font scale, clear of the tile's top and
                // bottom.
                val midX = scaledBlank.width / 2
                assertEquals(scaledBlank[midX, 1].toArgb(), scaledNamed[midX, 1].toArgb())
                val expectedColor = scaledBlank[midX, scaledBlank.height - 2].toArgb()
                assertEquals(expectedColor, scaledNamed[midX, scaledNamed.height - 2].toArgb())
            }
        } finally {
            SingletonImageLoader.setUnsafe(originalLoader)
        }
    }

    @Test
    fun workspaceLogoWaitsOnTheNeutralTileUntilTheWorkspaceIsKnown() {
        var neutralTile = Color.Unspecified
        compose.setOkouContent {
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
    @Config(qualifiers = "en-rUS-w360dp-h800dp")
    fun paletteSelectionSheetUsesSingleColumnWhenChoiceRowChromeConstrainsWords() =
        assertPaletteLayout(twoColumns = false)

    @Test
    @Config(qualifiers = "en-rUS-w420dp-h800dp")
    fun paletteSelectionSheetKeepsTwoColumnsWithoutMidWordWrappingWhenUnconstrained() =
        assertPaletteLayout(twoColumns = true)

    @Test
    @Config(qualifiers = "en-rUS-w420dp-h800dp-notnight")
    fun paletteSwatchesUpdateWhileTheSheetIsOpenOnALightDevice() {
        var dark by mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark) {
                PaletteSelectionSheet("Color theme", {}, MemberColorTheme.DEFAULT) {}
            }
        }
        val berry = node(isSelectable() and hasText("Berry blush"))
        val lightFill = okouColors(false, OkouColorPalette.BERRY_BLUSH).primaryAction.toArgb()
        val darkFill = okouColors(true, OkouColorPalette.BERRY_BLUSH).primaryAction.toArgb()
        assertNotEquals(lightFill, darkFill)
        assertTrue(lightFill in berry.pixels().buffer)
        onIdle { dark = true }
        assertTrue(darkFill in berry.pixels().buffer)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-mdpi")
    @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun illustratedGroupFitsTheResultViewportOrFallsBackToText() {
        val height = mutableStateOf(360.dp)
        compose.setOkouContent {
            ContentEmpty(
                ChatListR.string.chat_empty_unread,
                viewportHeight = height.value,
                modifier = Modifier.width(300.dp).height(height.value).testTag("empty_viewport"),
                horizontalInset = 16.dp,
            )
        }
        val viewport = tag("empty_viewport")
        val image = tag("content-empty-illustration")
        val label = text("No unread chats")

        val frame = viewport.bounds()
        val art = image.displayedBounds()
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
        val compactArt = image.displayedBounds()
        assertEquals(52f, (compactArt.bottom - compactArt.top).value, 1f)
        assertEquals(16.dp, label.bounds().top - compactArt.bottom)

        compose.runOnIdle { height.value = 110.dp }
        image.assertDoesNotExist()
        val fallback = label.displayedBounds()
        val shortFrame = viewport.bounds()
        assertEquals(16.dp, fallback.left - shortFrame.left)
        assertEquals(24.dp, fallback.top - shortFrame.top)
        val expected = illustratedStyle.copy(textAlign = TextAlign.Start)
        assertEquals(expected, label.textLayoutResult().layoutInput.style)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h440dp")
    fun narrowRowGrowsForLargeTextAndKeepsItsMediaSpace() {
        val title = "Quarterly planning notes for workspace administrators"
        val description = "Ready for review"
        compose.setContent {
            val density = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides density) {
                OkouTheme(false) {
                    Column {
                        ToolDirectoryRow(title, description, tag = "directory_row", selected = true)
                        ArtifactRowPlaceholder(SegmentedRowPosition(0, 1))
                    }
                }
            }
        }

        val row =
            tag("directory_row")
                .assertIsDisplayed()
                .assertHasClickAction()
                .assertIsSelected()
                .assertRole(Role.Button)
                .assertTextContains(title)
                .assertTextContains(description)
                .bounds()
        val headingNode = unmergedText(title)
        val supportingNode = unmergedText(description)
        val heading = headingNode.bounds()
        val supporting = supportingNode.bounds()

        assertTrue(row.bottom - row.top > 88.dp)
        // The 44 dp media tile between the row's 16 dp edge and Material's 12 dp slot gap.
        assertEquals(72.dp, heading.left - row.left)
        assertTrue(heading.top - row.top >= 10.dp)
        assertEquals(heading.bottom, supporting.top)
        assertTrue(supporting.bottom + 10.dp <= row.bottom)
        headingNode.assertTypography(
            OkouTypography.bodyLarge.fontSize,
            OkouTypography.bodyLarge.lineHeight,
        )
        supportingNode.assertTypography(
            OkouTypography.bodyMedium.fontSize,
            OkouTypography.bodyMedium.lineHeight,
        )
        val skeleton = tag("artifact_row_skeleton").displayedBounds()
        val diagnostic = "Large-font skeleton height was ${skeleton.bottom - skeleton.top}"
        assertTrue(diagnostic, skeleton.bottom - skeleton.top > 80.dp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h440dp")
    fun filterRowContentPaddingAlignsFirstChipAtSixteenDpAndScrollsEdgeToEdge() {
        val options = listOf("All", "Files", "Websites", "Images", "Presentations")
        compose.setOkouContent {
            WorkspaceFilterRow(
                options = options,
                selected = options.first(),
                role = Role.RadioButton,
                label = { it },
                modifier = Modifier.fillMaxWidth().testTag("filter_strip"),
                contentPadding = PaddingValues(horizontal = 16.dp),
                optionModifier = { Modifier.testTag("filter_$it") },
                onSelect = {},
            )
        }

        val strip = tag("filter_strip").bounds()
        val first = tag("filter_All").bounds()
        assertEquals(0.dp, strip.left)
        assertEquals(320.dp, strip.right)
        assertEquals(16.dp, first.left)

        tag("filter_strip").performTouchInput { swipeLeft() }
        val last = tag("filter_Presentations").bounds()
        assertTrue(tag("filter_All").bounds().left < 0.dp)
        assertEquals(320.dp - 16.dp, last.right)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h440dp")
    fun trailingPlaceholderContinuesSegmentedInnerCornersAndClearShowsKeyboardFocusOutline() {
        compose.setContent {
            CompositionLocalProvider(
                LocalInputModeManager provides WorkspaceKeyboardInputModeManager,
            ) {
                OkouTheme(false) {
                    Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                        WorkspaceSearchInput(
                            state = remember { TextFieldState("Launch") },
                            label = "Search workspace",
                            onClear = {},
                            leadingAction = { WorkspaceSearchBackButton({}) },
                            containerModifier =
                                Modifier.padding(horizontal = 16.dp).testTag("search_bar"),
                        )
                        ToolDirectoryRow(
                            title = "Loaded item",
                            description = "Details",
                            tag = "segmented_loaded",
                            segmented = SegmentedRowPosition(0, 2),
                            topOffset = 8.dp,
                        )
                        ArtifactRowPlaceholder(SegmentedRowPosition(1, 2), chatResources = true)
                    }
                }
            }
        }

        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val loadedNode = tag("segmented_loaded").assertIsDisplayed()
        val skeletonNode = tag("artifact_row_skeleton").assertIsDisplayed()
        assertEquals(2.dp, skeletonNode.bounds().top - loadedNode.bounds().bottom)

        val loadedPixels = loadedNode.pixels()
        val skeletonPixels = skeletonNode.pixels()
        assertEquals(colors.background.toArgb(), loadedPixels[2, 2].toArgb())
        val expected = colors.surfaceContainerLow.toArgb()
        assertEquals(expected, loadedPixels[3, loadedPixels.height - 3].toArgb())
        assertEquals(colors.surfaceContainerLow.toArgb(), skeletonPixels[3, 3].toArgb())
        val expectedColor = colors.background.toArgb()
        assertEquals(expectedColor, skeletonPixels[2, skeletonPixels.height - 2].toArgb())

        val barNode = tag("search_bar").assertIsDisplayed()
        val unfocusedBar = barNode.pixels()
        desc("Clear search").focus(assertSuccess = false).assertIsFocused()
        val focusedBar = barNode.pixels()
        val clearCenterX = focusedBar.width - 28
        val barFill = okouColors(dark = false).floatingControl.toArgb()
        assertEquals(barFill, unfocusedBar[clearCenterX, 10].toArgb())
        assertNotEquals(barFill, focusedBar[clearCenterX, 10].toArgb())
    }

    private fun SemanticsNodeInteraction.assertRole(role: Role) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, role))

    @Composable
    private fun ToolDirectoryRow(
        title: String,
        description: String,
        tag: String,
        selected: Boolean = false,
        segmented: SegmentedRowPosition? = null,
        topOffset: Dp = 0.dp,
    ) =
        WorkspaceToolDirectoryRow(
            title = title,
            selected = selected,
            onClick = {},
            modifier = Modifier.testTag(tag),
            segmented = segmented,
            topOffset = topOffset,
            leading = {},
        ) {
            Text(description)
        }

    private fun setUpdateSheetContent() {
        val state =
            UpdateUiState(
                installedVersion = "0.12.0",
                info = UpdateInfo(null, updateRelease("0.13.0")),
                check = UpdateCheck.Checked,
                transfer = UpdateTransfer.Idle,
                sdk = 35,
            )
        compose.setOkouContent {
            UpdateSheet(state, {}, {}, {}, installProgress = null, close = {})
        }
    }

    private fun assertUpdateSheetActions(sheet: DpRect, bottomInset: Float) {
        val closeBounds = text("Close").displayedBounds()
        val primaryBounds = text("Download update").displayedBounds()
        // The pair keeps its natural widths at the end of the sheet, the action last.
        assertTrue((closeBounds.left - sheet.left).value > 16f)
        assertTrue(closeBounds.right < primaryBounds.left)
        assertEquals(16f, (sheet.right - primaryBounds.right).value, 1f)
        assertEquals(bottomInset, (sheet.bottom - closeBounds.bottom).value, 1f)
    }

    private fun assertPaletteLayout(twoColumns: Boolean) {
        compose.setOkouContent {
            PaletteSelectionSheet("Color theme", {}, MemberColorTheme.DEFAULT) {}
        }
        val defaultBounds = text("Default").displayedBounds()
        val goldenBounds = text("Golden hour").displayedBounds()
        val golden = node(isSelectable() and hasText("Golden hour")).pixels()
        assertTrue(
            "Preview the Golden Hour action fill",
            Color(0xFFBB731B).toArgb() in golden.buffer,
        )
        if (twoColumns) {
            assertEquals(defaultBounds.top.value, goldenBounds.top.value, 1f)
            assertTrue(goldenBounds.left > defaultBounds.right)
        } else {
            assertEquals(defaultBounds.left.value, goldenBounds.left.value, 1f)
            assertTrue(goldenBounds.top >= defaultBounds.bottom)
        }
        assertEquals(1, unmergedText("Daydream").textLayoutResult().lineCount)
    }

    private data class LogoCase(
        val tag: String,
        val orgId: String,
        val path: String,
        val name: String = "workspace-1234abcd",
        val size: Dp = 40.dp,
    )

    @Composable
    private fun RenderLogos(cases: List<LogoCase>, urls: Map<String, String>) =
        cases.forEach { logo ->
            Box(Modifier.testTag(logo.tag)) {
                WorkspaceLogo(logo.orgId, logo.name, urls.getValue(logo.tag), logo.size)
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
