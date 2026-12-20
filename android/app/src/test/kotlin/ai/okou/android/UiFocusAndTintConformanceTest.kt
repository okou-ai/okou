package ai.okou.android

import ai.okou.android.chat.ChatDraftAttachmentSummary
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.ForYouEntry
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.connectors.CustomConnectorMark
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.updates.UpdateToolbarButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiFocusAndTintConformanceTest {
    @get:Rule val compose = createComposeRule(ComposeUiTestConfig(inputMode = InputMode.Keyboard))

    @Test
    fun updateToolbarButtonDrawsPairedOnPrimaryFocusOutlineInsteadOfOnBackground() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setContent {
            OkouTheme(dark = false) {
                Box(Modifier.background(colors.surface).padding(12.dp).testTag("toolbar_host")) {
                    UpdateToolbarButton(
                        action = UpdateToolbarAction(label = "Download update", activate = {}),
                        height = 40.dp,
                    )
                }
            }
        }

        val host = compose.onNodeWithTag("toolbar_host")
        val button = compose.onNodeWithContentDescription("Download update").assertIsDisplayed()
        val before = host.captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = host.captureToImage().toPixelMap()
        assertTrue(
            "Enabled UpdateToolbarButton should draw an onPrimary inset keyboard focus outline",
            hasAddedColorPixels(before, after, colors.onPrimary.toArgb()),
        )
        assertFalse(
            "Enabled UpdateToolbarButton must not draw a low-contrast onBackground focus outline",
            hasAddedColorPixels(before, after, colors.onBackground.toArgb()),
        )
    }

    @Test
    fun forYouRowIconSwitchesFromOnSurfaceVariantToOnSecondaryContainerWhenSelected() {
        val selected = mutableStateOf(false)
        val variantBlue = Color(0xFF1565C0)
        val selectedRed = Color(0xFFB71C1C)
        val scheme =
            lightColorScheme(
                surface = Color.White,
                onSurface = Color.Black,
                onSurfaceVariant = variantBlue,
                secondaryContainer = Color(0xFFFFF8E1),
                onSecondaryContainer = selectedRed,
            )
        compose.setContent {
            MaterialTheme(colorScheme = scheme) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    Box(Modifier.fillMaxSize().background(Color.White)) {
                        ChatListScreen(
                            state =
                                ChatListUiState(
                                    listPhase = ChatReadPhase.Ready,
                                    confirmedAt = 1L,
                                    source = ChatListSource.Network,
                                    projectList =
                                        ProjectListUiState(
                                            phase = ChatReadPhase.Ready,
                                            source = ChatListSource.Network,
                                        ),
                                ),
                            composer = null,
                            open = {},
                            provisionalChats = emptyList(),
                            openProvisional = {},
                            performRowAction = { _, _ -> false },
                            requestMove = {},
                            moveFocus = null,
                            onMoveFocusFinished = {},
                            renameThread = { _, _ -> },
                            renameProject = { _, _ -> },
                            setProjectArchived = { _, _ -> false },
                            stepProject = { _, _ -> false },
                            renameFocus = null,
                            onRenameFocusFinished = {},
                            requestDeleteProject = {},
                            confirmingProjectDelete = null,
                            projectExpansion = null,
                            listState = remember { LazyListState() },
                            undoReturnFocus = remember { DirectoryReturnFocus() },
                            newChat = {},
                            showInbox = {},
                            selectedChatId = null,
                            wide = true,
                            newChatEnabled = true,
                            chatActionsEnabled = true,
                            cachedRowsOpen = false,
                            startupSyncStale = false,
                            startupPending = false,
                            startupRecovery = null,
                            forYou = ForYouEntry(unread = 0L, selected = selected.value, open = {}),
                            feedback = {},
                        )
                    }
                }
            }
        }

        val row = compose.onNodeWithTag("for_you_entry").assertIsDisplayed()
        val label = compose.onNodeWithText("For You", useUnmergedTree = true).assertIsDisplayed()
        val rowBounds = row.getUnclippedBoundsInRoot()
        val labelBounds = label.getUnclippedBoundsInRoot()
        val leadingIconRight = (labelBounds.left - rowBounds.left).value.roundToInt()

        val unselectedPixels = row.captureToImage().toPixelMap()
        assertTrue(
            "Unselected ForYouRow icon should use onSurfaceVariant",
            hasColorNear(unselectedPixels, variantBlue, xRange = 0 until leadingIconRight),
        )
        assertFalse(
            "Unselected ForYouRow icon should not use onSecondaryContainer",
            hasColorNear(unselectedPixels, selectedRed, xRange = 0 until leadingIconRight),
        )

        compose.runOnIdle { selected.value = true }
        val selectedPixels = row.captureToImage().toPixelMap()
        assertTrue(
            "Selected ForYouRow icon should use onSecondaryContainer",
            hasColorNear(selectedPixels, selectedRed, xRange = 0 until leadingIconRight),
        )
        assertFalse(
            "Selected ForYouRow icon must not stay hardcoded onSurfaceVariant",
            hasColorNear(selectedPixels, variantBlue, xRange = 0 until leadingIconRight),
        )
    }

    @Test
    fun chatRowDraftAndMutedIconsHonorSelectedAndDisabledContentColors() {
        val threadId = "thread-1"
        val selectedId = mutableStateOf<String?>(null)
        val actionsEnabled = mutableStateOf(true)
        val variantBlue = Color(0xFF1565C0)
        val selectedRed = Color(0xFFB71C1C)
        val scheme =
            lightColorScheme(
                surface = Color.White,
                onSurface = Color.Black,
                onSurfaceVariant = variantBlue,
                secondaryContainer = Color(0xFFFFF8E1),
                onSecondaryContainer = selectedRed,
            )
        val thread =
            ConfirmedChat(
                id = threadId,
                title = "Muted draft chat",
                sortAt = "2026-12-19T00:00:00Z",
                createdAt = "2026-12-19T00:00:00Z",
                updatedAt = "2026-12-19T00:00:00Z",
                pinnedAt = null,
                archived = false,
                muted = true,
                renamedAt = null,
            )
        compose.setContent {
            MaterialTheme(colorScheme = scheme) {
                CompositionLocalProvider(LocalDestinationInteractive provides true) {
                    Box(Modifier.fillMaxSize().background(Color.White)) {
                        ChatListScreen(
                            state =
                                ChatListUiState(
                                    threads = listOf(thread),
                                    listPhase = ChatReadPhase.Ready,
                                    confirmedAt = 1L,
                                    source = ChatListSource.Network,
                                    draftThreadIds = setOf(threadId),
                                ),
                            composer = null,
                            open = {},
                            provisionalChats = emptyList(),
                            openProvisional = {},
                            performRowAction = { _, _ -> false },
                            requestMove = {},
                            moveFocus = null,
                            onMoveFocusFinished = {},
                            renameThread = { _, _ -> },
                            renameProject = { _, _ -> },
                            setProjectArchived = { _, _ -> false },
                            stepProject = { _, _ -> false },
                            renameFocus = null,
                            onRenameFocusFinished = {},
                            requestDeleteProject = {},
                            confirmingProjectDelete = null,
                            projectExpansion = null,
                            listState = remember { LazyListState() },
                            undoReturnFocus = remember { DirectoryReturnFocus() },
                            newChat = {},
                            showInbox = {},
                            selectedChatId = selectedId.value,
                            wide = true,
                            newChatEnabled = true,
                            chatActionsEnabled = actionsEnabled.value,
                            cachedRowsOpen = false,
                            startupSyncStale = false,
                            startupPending = false,
                            startupRecovery = null,
                            forYou = null,
                            feedback = {},
                        )
                    }
                }
            }
        }

        val rowTag = hasTestTag("chat_$threadId")
        val row = compose.onNode(rowTag).assertIsDisplayed()
        val draftIcon =
            compose
                .onNode(
                    hasTestTag("chat_draft_icon") and hasAnyAncestor(rowTag),
                    useUnmergedTree = true,
                )
                .assertIsDisplayed()

        val restingDraftPixels = draftIcon.captureToImage().toPixelMap()
        val restingRowPixels = row.captureToImage().toPixelMap()
        val mutedRegion =
            (restingRowPixels.width - 44).coerceAtLeast(0) until restingRowPixels.width
        assertTrue(
            "Resting ChatRow draft icon should use onSurfaceVariant",
            hasColorNear(restingDraftPixels, variantBlue),
        )
        assertTrue(
            "Resting ChatRow muted icon should use onSurfaceVariant",
            hasColorNear(restingRowPixels, variantBlue, xRange = mutedRegion),
        )

        compose.runOnIdle { selectedId.value = threadId }
        val selectedDraftPixels = draftIcon.captureToImage().toPixelMap()
        val selectedRowPixels = row.captureToImage().toPixelMap()
        assertTrue(
            "Selected ChatRow draft icon should switch to onSecondaryContainer",
            hasColorNear(selectedDraftPixels, selectedRed),
        )
        assertTrue(
            "Selected ChatRow muted icon should switch to onSecondaryContainer",
            hasColorNear(selectedRowPixels, selectedRed, xRange = mutedRegion),
        )
        assertFalse(
            "Selected ChatRow icons must not retain hardcoded onSurfaceVariant",
            hasColorNear(selectedRowPixels, variantBlue),
        )

        compose.runOnIdle {
            selectedId.value = null
            actionsEnabled.value = false
        }
        row.assertIsNotEnabled()
        val disabledDraftPixels = draftIcon.captureToImage().toPixelMap()
        val disabledRowPixels = row.captureToImage().toPixelMap()
        val expectedDisabled = Color.Black.copy(alpha = 0.38f).compositeOver(Color.White)
        assertFalse(
            "Disabled ChatRow icons must not retain full-opacity onSurfaceVariant",
            hasColorNear(disabledRowPixels, variantBlue),
        )
        assertTrue(
            "Disabled ChatRow draft icon should use 38% onSurface opacity",
            hasColorNear(disabledDraftPixels, expectedDisabled),
        )
        assertTrue(
            "Disabled ChatRow muted icon should use 38% onSurface opacity",
            hasColorNear(disabledRowPixels, expectedDisabled, xRange = mutedRegion),
        )
    }

    @Test
    fun customConnectorMarkRendersThemeAwareCategoricalMonogramInLightAndDarkModes() {
        val dark = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = dark.value) {
                val colors = MaterialTheme.colorScheme
                Box(Modifier.background(colors.surfaceVariant).padding(8.dp)) {
                    CustomConnectorMark(
                        id = "",
                        displayName = "Alpha",
                        iconDataUrl = null,
                        size = 40.dp,
                    )
                }
            }
        }

        // Empty ID deterministically hashes to categorical bucket 1 (0x811c9dc5 % 12 == 1).
        val lightContainer = OkouCategoricalPalette.colorForIndex(1, dark = false)
        val darkContainer = OkouCategoricalPalette.colorForIndex(1, dark = true)
        val darkSurface = resolvePalette(OkouColorPalette.DEFAULT, dark = true).surface

        val monogram = compose.onNodeWithTag("custom-connector-icon-monogram").assertIsDisplayed()
        val lightPixels = monogram.captureToImage().toPixelMap()
        assertTrue(
            "Light-mode monogram should fill with light categorical swatch",
            hasColorNear(lightPixels, lightContainer),
        )
        assertTrue(
            "Light-mode monogram glyph should render in white",
            hasColorNear(lightPixels, Color.White),
        )
        assertFalse(
            "Light-mode monogram should not use dark categorical swatch",
            hasColorNear(lightPixels, darkContainer),
        )

        compose.runOnIdle { dark.value = true }
        val darkPixels = monogram.captureToImage().toPixelMap()
        assertTrue(
            "Dark-mode monogram should fill with dark categorical swatch",
            hasColorNear(darkPixels, darkContainer),
        )
        assertTrue(
            "Dark-mode monogram glyph should render in dark theme surface ink",
            hasColorNear(darkPixels, darkSurface),
        )
        assertFalse(
            "Dark-mode monogram must not render white ink over bright pastel swatch",
            hasColorNear(darkPixels, Color.White),
        )
    }

    @Test
    fun chatDraftAttachmentSummaryDrawsRoundedCornerKeyboardFocusOutline() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setContent {
            OkouTheme(dark = false) {
                Box(Modifier.width(240.dp).background(colors.surface).testTag("draft_summary")) {
                    ChatDraftAttachmentSummary(
                        attachments =
                            listOf(
                                DraftChatAttachment(
                                    key = "k1",
                                    filename = "report.pdf",
                                    contentType = "application/pdf",
                                    size = 128L,
                                ),
                            ),
                        voiceCount = 0,
                        open = {},
                    )
                }
            }
        }

        val host = compose.onNodeWithTag("draft_summary").assertIsDisplayed()
        val summary = compose.onNodeWithContentDescription("Attachment count 1").assertIsDisplayed()
        // At mdpi (1dp = 1px), the 16dp-radius pill starts at x = 8px (8dp outer padding),
        // so its top-left 2dp inset focus arc crosses (14, 6), strictly outside any 1..3px
        // rectangular stroke and before the leading icon at x >= 20px.
        val cornerArcX = 12..17
        val cornerArcY = 4..9
        val before = host.captureToImage().toPixelMap()
        assertFalse(
            "Unfocused summary corner arc should not already contain onSurface pixels",
            hasColorNear(before, colors.onSurface, xRange = cornerArcX, yRange = cornerArcY),
        )
        summary.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = host.captureToImage().toPixelMap()
        assertTrue(
            "Focused ChatDraftAttachmentSummary should draw its onSurface focus outline along the 16dp rounded corner",
            hasColorNear(after, colors.onSurface, xRange = cornerArcX, yRange = cornerArcY),
        )
    }

    private fun hasColorNear(
        pixels: PixelMap,
        expected: Color,
        tolerance: Float = 0.04f,
        xRange: IntRange = 0 until pixels.width,
        yRange: IntRange = 0 until pixels.height,
    ): Boolean {
        val startX = xRange.first.coerceIn(0, pixels.width)
        val endExclusive = (xRange.last + 1).coerceIn(startX, pixels.width)
        val startY = yRange.first.coerceIn(0, pixels.height)
        val endYExclusive = (yRange.last + 1).coerceIn(startY, pixels.height)
        for (x in startX until endExclusive) {
            for (y in startY until endYExclusive) {
                val c = pixels[x, y]
                if (
                    abs(c.red - expected.red) <= tolerance &&
                        abs(c.green - expected.green) <= tolerance &&
                        abs(c.blue - expected.blue) <= tolerance
                ) {
                    return true
                }
            }
        }
        return false
    }

    private fun hasAddedColorPixels(
        before: PixelMap,
        after: PixelMap,
        targetArgb: Int,
    ): Boolean {
        for (x in 0 until minOf(before.width, after.width)) {
            for (y in 0 until minOf(before.height, after.height)) {
                if (after[x, y].toArgb() == targetArgb && before[x, y].toArgb() != targetArgb) {
                    return true
                }
            }
        }
        return false
    }
}
