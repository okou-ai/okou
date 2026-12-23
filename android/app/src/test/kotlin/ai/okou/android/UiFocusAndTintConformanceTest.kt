package ai.okou.android

import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatDraftAttachmentCount
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.DraftChatAttachment
import ai.okou.android.chat.ForYouEntry
import ai.okou.android.chat.ProjectExpansionModel
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.connectors.CustomConnectorMark
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.updates.UpdateToolbarAction
import ai.okou.android.updates.UpdateToolbarButton
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import kotlin.math.abs
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val ACTION_COLOR_DATE = "2026-12-06T00:00:00.000Z"
private const val ACTION_COLOR_PROJECT = "33333333-3333-4333-8333-333333333333"
private const val ACTION_COLOR_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val ACTION_COLOR_CHAT_B = "22222222-2222-4222-8222-222222222222"
private const val EXACT_CHANNEL_TOLERANCE = 1.01f / 255f
// Tells a quiet mark (gray-500) from a 38% disabled one, about 7 channel values apart.
private const val MARK_TOLERANCE = 3.01f / 255f

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class UiFocusAndTintConformanceTest {
    @get:Rule
    val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(inputMode = InputMode.Keyboard),
        )

    @Test
    fun updateToolbarButtonIsNeutralWithADotUntilThereIsNothingToDo() {
        val dark = mutableStateOf(false)
        val action = mutableStateOf(UpdateToolbarAction(label = "Download update", activate = {}))
        compose.setContent {
            OkouTheme(dark = dark.value) {
                Box(
                    Modifier.background(LocalOkouColors.current.tokens.sidebar)
                        .padding(12.dp)
                        .testTag("toolbar_host"),
                ) {
                    UpdateToolbarButton(action.value, height = 48.dp)
                }
            }
        }

        val host = compose.onNodeWithTag("toolbar_host")
        val button = compose.onNodeWithContentDescription("Download update")
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val colors = okouColors(isDark)
            val pixels = host.captureToImage().toPixelMap()
            assertTrue(pixels.countColor(colors.floatingControl, tolerance = 0f) > 0)
            assertTrue(pixels.countColor(colors.running, tolerance = 0f) > 0)
            // Amber waits for the commit in the sheet.
            assertEquals(0, pixels.countColor(colors.primaryAction, tolerance = 0f))
        }
        val ring = resolvePalette(OkouColorPalette.DEFAULT, dark = true).onSurface
        val before = host.captureToImage().toPixelMap()
        button.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = host.captureToImage().toPixelMap()
        assertTrue(after.countColor(ring, tolerance = 0f) > before.countColor(ring, tolerance = 0f))

        compose.runOnIdle { action.value = UpdateToolbarAction("Download update", activate = null) }
        val idle = host.captureToImage().toPixelMap()
        assertEquals(0, idle.countColor(okouColors(true).running, tolerance = 0f))
    }

    @Test
    fun forYouRowKeepsItsQuietGlyphAndSkyDotOnAClearOrSelectedPill() {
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
        renderChatListScreen(
            colorScheme = scheme,
            state = {
                ChatListUiState(
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 1L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            phase = ChatReadPhase.Ready,
                            source = ChatListSource.Network,
                        ),
                )
            },
            wide = true,
            forYou = { ForYouEntry(unread = 2L, selected = selected.value, open = {}) },
        )

        val okou = okouColors(dark = false)
        val row = compose.onNodeWithTag("for_you_entry").assertIsDisplayed()
        val label = compose.onNodeWithText("For you", useUnmergedTree = true).assertIsDisplayed()
        val dot = compose.onNodeWithTag("for_you_unread", useUnmergedTree = true)
        val glyph = leadingIconRange(row, label)
        // As the iOS sidebar draws it: a clear row whose selection is the translucent state pill,
        // the hand-heart in the quiet mark grey either way, and the unread dot in sky.
        for (isSelected in listOf(false, true)) {
            compose.runOnIdle { selected.value = isSelected }
            val pixels = row.captureToImage().toPixelMap()
            val pill =
                if (isSelected) okou.tokens.stateSelected.compositeOver(Color.White)
                else Color.White
            assertNearColor(pixels[pixels.width / 2, 4], pill)
            assertTrue(
                "ForYouRow glyph should stay quiet when selected=$isSelected",
                pixels.containsColorIn(okou.quietMark, xRange = glyph, tolerance = MARK_TOLERANCE),
            )
            assertFalse(
                "ForYouRow glyph must not follow the scheme's supporting colors",
                pixels.containsColorIn(variantBlue, xRange = glyph) ||
                    pixels.containsColorIn(selectedRed, xRange = glyph),
            )
            assertTrue(
                "ForYouRow unread dot should be sky when selected=$isSelected",
                dot.assertIsDisplayed()
                    .captureToImage()
                    .toPixelMap()
                    .containsColor(okou.running, tolerance = EXACT_CHANNEL_TOLERANCE),
            )
        }
    }

    @Test
    fun chatRowMarksStayQuietOnAClearOrSelectedPillAndDimWithTheDisabledRow() {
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
        renderChatListScreen(
            colorScheme = scheme,
            state = {
                ChatListUiState(
                    threads = listOf(thread),
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 1L,
                    source = ChatListSource.Network,
                    draftThreadIds = setOf(threadId),
                )
            },
            selectedChatId = { selectedId.value },
            wide = true,
            chatActionsEnabled = { actionsEnabled.value },
        )

        val okou = okouColors(dark = false)
        val rowTag = hasTestTag("chat_$threadId")
        val row = compose.onNode(rowTag).assertIsDisplayed()
        val label = compose.onNodeWithText("Muted draft chat", useUnmergedTree = true)
        // As on iOS the trailing column draws one mark, muted before draft, and the row still
        // names both states.
        row.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                listOf(R.string.chat_muted, R.string.chat_has_draft).joinToString {
                    compose.activity.getString(it)
                },
            ),
        )
        val draftMark = hasTestTag("chat_draft_icon") and hasAnyAncestor(rowTag)
        compose.onNode(draftMark, useUnmergedTree = true).assertDoesNotExist()
        val statusGlyph = leadingIconRange(row, label)
        fun assertMarks(pixels: PixelMap, expected: Color, state: String) {
            val mark = (pixels.width - 44).coerceAtLeast(0) until pixels.width
            assertTrue(
                "$state ChatRow status glyph should use $expected",
                pixels.containsColorIn(expected, xRange = statusGlyph, tolerance = MARK_TOLERANCE),
            )
            assertTrue(
                "$state ChatRow muted mark should use $expected",
                pixels.containsColorIn(expected, xRange = mark, tolerance = MARK_TOLERANCE),
            )
        }

        val resting = row.captureToImage().toPixelMap()
        assertNearColor(resting[resting.width / 2, 4], Color.White)
        assertMarks(resting, okou.quietMark, "Resting")
        assertFalse(
            "Resting ChatRow marks must not follow the scheme's onSurfaceVariant",
            resting.containsColor(variantBlue, tolerance = 0.04f),
        )

        compose.runOnIdle { selectedId.value = threadId }
        val selected = row.captureToImage().toPixelMap()
        assertNearColor(
            selected[selected.width / 2, 4],
            okou.tokens.stateSelected.compositeOver(Color.White),
        )
        assertMarks(selected, okou.quietMark, "Selected")
        assertFalse(
            "Selected ChatRow marks must not switch to the scheme's onSecondaryContainer",
            selected.containsColor(selectedRed, tolerance = 0.04f),
        )

        compose.runOnIdle {
            selectedId.value = null
            actionsEnabled.value = false
        }
        row.assertIsNotEnabled()
        val disabled = row.captureToImage().toPixelMap()
        assertNearColor(disabled[disabled.width / 2, 4], Color.White)
        val dimmed = Color.Black.copy(alpha = 0.38f).compositeOver(Color.White)
        assertMarks(disabled, dimmed, "Disabled")
    }

    @Test
    fun smallConnectorInitialsStayInsideTheCircleAndOutOfTheAccessibilityTreeAtLargeFontScale() {
        val dark = mutableStateOf(false)
        val initials = listOf("W", "飞")
        val size = 20.dp
        compose.setContent {
            val scaled = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides scaled) {
                OkouTheme(dark = dark.value) {
                    Row {
                        initials.forEach { initial ->
                            CustomConnectorMark(
                                id = initial,
                                displayName = initial,
                                iconDataUrl = null,
                                size = size,
                            )
                        }
                    }
                }
            }
        }

        val diameter = with(compose.density) { size.toPx() }
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            for (initial in initials) {
                compose.onNodeWithText(initial).assertDoesNotExist()
                val layouts = mutableListOf<TextLayoutResult>()
                compose
                    .onNodeWithText(initial, useUnmergedTree = true)
                    .assertIsDisplayed()
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        assertTrue(it(layouts))
                    }
                val layout = layouts.single()
                assertFalse(layout.didOverflowHeight)
                assertTrue(layout.size.height < diameter)
                assertTrue(layout.getLineRight(0) - layout.getLineLeft(0) < diameter)
            }
        }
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
            lightPixels.containsColor(lightContainer, tolerance = 0.04f),
        )
        assertTrue(
            "Light-mode monogram glyph should render in white",
            lightPixels.containsColor(Color.White, tolerance = 0.04f),
        )
        assertFalse(
            "Light-mode monogram should not use dark categorical swatch",
            lightPixels.containsColor(darkContainer, tolerance = 0.04f),
        )

        compose.runOnIdle { dark.value = true }
        val darkPixels = monogram.captureToImage().toPixelMap()
        assertTrue(
            "Dark-mode monogram should fill with dark categorical swatch",
            darkPixels.containsColor(darkContainer, tolerance = 0.04f),
        )
        assertTrue(
            "Dark-mode monogram glyph should render in dark theme surface ink",
            darkPixels.containsColor(darkSurface, tolerance = 0.04f),
        )
        assertFalse(
            "Dark-mode monogram must not render white ink over bright pastel swatch",
            darkPixels.containsColor(Color.White, tolerance = 0.04f),
        )
    }

    @Test
    fun chatDraftAttachmentCountDrawsRoundedCornerKeyboardFocusOutline() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setContent {
            OkouTheme(dark = false) {
                Box(Modifier.width(240.dp).background(colors.surface).testTag("draft_summary")) {
                    ChatDraftAttachmentCount(
                        attachments =
                            listOf(
                                DraftChatAttachment(
                                    key = "k1",
                                    filename = "report.pdf",
                                    contentType = "application/pdf",
                                    size = 128L,
                                ),
                            ),
                        open = {},
                    )
                }
            }
        }

        val host = compose.onNodeWithTag("draft_summary").assertIsDisplayed()
        val summary = compose.onNodeWithContentDescription("Attachment count 1").assertIsDisplayed()
        // At mdpi (1dp = 1px) the 48dp target has a 12dp corner, so its inset focus arc crosses
        // (5, 5), strictly outside any 1..3px rectangular stroke and before the centred icon.
        val cornerArcX = 4..7
        val cornerArcY = 4..7
        val before = host.captureToImage().toPixelMap()
        assertFalse(
            "Unfocused summary corner arc should not already contain onSurface pixels",
            before.containsColorIn(colors.onSurface, xRange = cornerArcX, yRange = cornerArcY),
        )
        summary.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
        val after = host.captureToImage().toPixelMap()
        assertTrue(
            "Focused ChatDraftAttachmentCount should draw its onSurface focus outline along the 12dp rounded corner",
            after.containsColorIn(colors.onSurface, xRange = cornerArcX, yRange = cornerArcY),
        )
    }

    @Test
    @Config(
        qualifiers = "ar-rEG-ldrtl-w320dp-h800dp",
        // On the JVM the animator otherwise cannot invoke setPathData on the non-public path
        // class, so the seek time changes but every intermediate frame shows the same folder.
        instrumentedPackages = ["androidx.vectordrawable.graphics.drawable"],
    )
    fun rtlProjectIconsMoveWithExpansionAndSettleImmediatelyAtZeroScale() {
        val animationScale = mutableFloatStateOf(1f)
        val expansion = compose.runOnUiThread {
            val app = compose.activity.application as TestOkouApplication
            val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace")
            val factory = viewModelFactory {
                initializer { ProjectExpansionModel(app.projectExpansionStore, identity) }
            }
            ViewModelProvider(compose.activity, factory)[ProjectExpansionModel::class.java]
        }
        val child = chat(ACTION_COLOR_CHAT_A, "Child").copy(projectId = ACTION_COLOR_PROJECT)
        renderChatListScreen(
            state = { projectList(child) },
            projectExpansion = expansion,
            platformScale = animationScale,
        )
        compose.waitUntil(10_000) { expansion.state.value.expandedIds != null }
        val project = compose.onNodeWithText("Research")
        assertEquals(LayoutDirection.Rtl, project.fetchSemanticsNode().layoutInfo.layoutDirection)
        val header = project.getUnclippedBoundsInRoot()
        val title =
            compose.onNodeWithText("Research", useUnmergedTree = true).getUnclippedBoundsInRoot()

        // Sample just the two icon slots, independent of the title and trailing activity: in RTL
        // the folder's 22dp status column sits 10dp right of the title, and the 20dp chevron
        // ends the row inside its 12dp padding on the left.
        fun icons() =
            with(compose.density) {
                val image = project.captureToImage().toPixelMap()
                fun slot(left: Int, size: Int) = buildList {
                    val top = (image.height - size) / 2
                    for (y in top until top + size) {
                        for (x in left until left + size) add(image[x, y])
                    }
                }
                listOf(
                    slot((title.right - header.left + 10.dp).roundToPx(), 22.dp.roundToPx()),
                    slot(12.dp.roundToPx(), 20.dp.roundToPx()),
                )
            }

        fun toggle(expand: Boolean) {
            val action = if (expand) SemanticsActions.Expand else SemanticsActions.Collapse
            val next = if (expand) SemanticsActions.Collapse else SemanticsActions.Expand
            project.performSemanticsAction(action)
            // Measure from the header state change, including when interrupting a close.
            compose.mainClock.advanceTimeUntil(128) { next in project.fetchSemanticsNode().config }
        }

        val closed = icons()
        compose.runWithManualClock {
            toggle(expand = true)
            compose.mainClock.advanceTimeBy(80)
            val opening = icons()
            // The disclosure is a spring: let it come fully to rest before taking its end state.
            compose.mainClock.advanceTimeBy(1_000)
            val open = icons()
            toggle(expand = false)
            compose.mainClock.advanceTimeBy(80)
            val closing = icons()
            for (i in closed.indices) {
                assertTrue("Icon $i changes on expansion", closed[i] != open[i])
                for (frame in listOf(opening, closing)) {
                    assertTrue("Icon $i is moving", frame[i] != closed[i] && frame[i] != open[i])
                }
            }

            toggle(expand = true)
            compose.mainClock.advanceTimeBy(80)
            val reversing = icons()
            for (i in closed.indices) {
                assertTrue("Icon $i continues moving", reversing[i] != closing[i])
                assertTrue(
                    "Icon $i reverses in place",
                    reversing[i] != closed[i] && reversing[i] != open[i],
                )
            }
            compose.runOnIdle { animationScale.floatValue = 0f }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(open, icons())
            toggle(expand = false)
            assertEquals(closed, icons())
            assertEquals(header, project.getUnclippedBoundsInRoot())
        }
    }

    @Test
    fun projectIconsMatchTheFirstFrameOfAnImmediateExpansion() {
        val expanded = mutableStateOf(emptySet<String>())
        renderChatListScreen(state = { projectList() }, expandProjects = { expanded.value })
        val header = compose.onNodeWithText("Research")
        val child = compose.onNodeWithText("No chats yet")
        fun icons() = header.captureToImage().asAndroidBitmap()

        val closed = icons()
        compose.runWithManualClock {
            compose.runOnIdle { expanded.value = setOf(ACTION_COLOR_PROJECT) }
            // Stop on the first frame that actually lays out the new lazy item.
            compose.mainClock.advanceTimeUntil(128) { child.isDisplayed() }
            val first = icons()
            compose.mainClock.advanceTimeBy(250)
            val settled = icons()
            assertFalse(closed.sameAs(settled))
            assertTrue("The icons must open with the child row", first.sameAs(settled))
        }
    }

    @Test
    fun filterRowUsesQuietTextAndHoverWithItsKeyboardFocusInBothModes() = withTouchModeDisabled {
        compose.activityRule.scenario.recreate()
        val dark = mutableStateOf(false)
        val filters = mutableListOf<ChatListFilter>()
        val archived =
            chat(ACTION_COLOR_CHAT_A, "Child")
                .copy(projectId = ACTION_COLOR_PROJECT, archived = true)
        renderChatListScreen(
            dark = { dark.value },
            state = { projectList(archived, chat(ACTION_COLOR_CHAT_B, "Next")) },
            expandProjects = { setOf(ACTION_COLOR_PROJECT) },
            selectFilter = { filters += it },
        )

        val action = compose.onNodeWithText("Show archived chats")
        val label = compose.onNodeWithText("Show archived chats", useUnmergedTree = true)
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val tokens = okouColors(isDark).tokens
            val quiet = tokens.mutedForeground
            compose.onNodeWithText("No chats yet").assertIsDisplayed()
            action.assertIsDisplayed().assertIsEnabled()
            assertEquals(quiet, label.textLayoutResult().layoutInput.style.color)

            action.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            assertFocusOutline(action, tokens.sidebar, quiet)

            val hover = tokens.sidebarForeground.copy(alpha = 0.08f)
            action.performMouseInput { moveTo(center) }
            assertFocusOutline(action, hover.compositeOver(tokens.sidebar), quiet)
            action.performMouseInput { exit() }
        }
        action.performClick()
        compose.runOnIdle { assertEquals(listOf(ChatListFilter.Archived), filters) }
    }

    @Test
    fun anEmptyProjectOffersNoNewChatWhileChatsCannotStart() {
        val enabled = mutableStateOf(false)
        val chats = mutableListOf<String?>()
        renderChatListScreen(
            state = { projectList() },
            newChat = { chats += it },
            newChatEnabled = { enabled.value },
            expandProjects = { setOf(ACTION_COLOR_PROJECT) },
        )
        compose.onNodeWithText("No chats yet").assertIsDisplayed()
        // No chat was archived from it, so the line stands alone.
        compose.onNodeWithText("Show archived chats").assertDoesNotExist()
        val project = compose.onNodeWithText("Research")
        project.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("New chat").assertDoesNotExist()
        compose.runOnIdle { enabled.value = true }
        compose.onNodeWithText("New chat").performClick()
        compose.runOnIdle { assertEquals(listOf<String?>(ACTION_COLOR_PROJECT), chats) }
    }

    @Test
    fun swipeHandoffPreviewMatchesTheSettledEmptyProjectColor() {
        val child = chat(ACTION_COLOR_CHAT_A, "Child").copy(projectId = ACTION_COLOR_PROJECT)
        val following = chat(ACTION_COLOR_CHAT_B, "Next")
        val uiState = mutableStateOf(projectList(child, following))
        var archived = false
        renderChatListScreen(
            state = { uiState.value },
            expandProjects = { setOf(ACTION_COLOR_PROJECT) },
            performRowAction = { id, action ->
                assertEquals(ACTION_COLOR_CHAT_A, id)
                assertEquals(ChatRowAction.Archive, action)
                archived = true
                uiState.value =
                    uiState.value.copy(threads = listOf(child.copy(archived = true), following))
                true
            },
        )
        val list = compose.onNodeWithTag("chat_list")
        val listBounds = list.getUnclippedBoundsInRoot()
        val slotBounds =
            compose.onNodeWithTag("chat_$ACTION_COLOR_CHAT_A").getUnclippedBoundsInRoot()
        val quiet = okouColors(dark = false).tokens.mutedForeground

        var lastPreviewPixels: PixelMap? = null
        compose.runWithManualClock {
            compose.onNodeWithTag("chat_$ACTION_COLOR_CHAT_A").performTouchInput {
                // A full swipe, as on iOS: past half the row from beside its end edge.
                val start = centerRight - Offset(8.dp.toPx(), 0f)
                swipe(start, start - Offset(300.dp.toPx(), 0f))
            }
            assertTrue("Expected swipe gesture to commit Archive action", archived)
            // Step across the Short4 (200ms) handoff and inspect the last frame before the
            // interactive row replaces the inert preview, after Short3 (150ms) has faded ChatRow
            // out completely and brought replacingChat to full opacity.
            repeat(25) {
                compose.mainClock.advanceTimeByFrame()
                if (compose.onAllNodesWithText("No chats yet").fetchSemanticsNodes().isEmpty()) {
                    lastPreviewPixels = list.captureToImage().toPixelMap()
                }
            }
        }

        val previewPixels =
            checkNotNull(lastPreviewPixels) { "Expected a pre-settlement swipe-handoff preview" }
        val slotX =
            ((slotBounds.left - listBounds.left).value.roundToInt() + 10) until
                ((slotBounds.right - listBounds.left).value.roundToInt() - 10)
        val slotY =
            ((slotBounds.top - listBounds.top).value.roundToInt() + 4) until
                ((slotBounds.bottom - listBounds.top).value.roundToInt() - 4)
        assertTrue(
            "Expected the quiet text in the swipe-handoff preview",
            previewPixels.containsColorIn(
                quiet,
                xRange = slotX,
                yRange = slotY,
                tolerance = EXACT_CHANNEL_TOLERANCE,
            ),
        )
        compose.onNodeWithText("No chats yet").assertIsDisplayed()
    }

    private fun renderChatListScreen(
        colorScheme: ColorScheme? = null,
        dark: () -> Boolean = { false },
        state: () -> ChatListUiState,
        performRowAction: (String, ChatRowAction) -> Boolean = { _, _ -> false },
        newChat: (String?) -> Unit = {},
        selectFilter: (ChatListFilter) -> Unit = {},
        selectedChatId: () -> String? = { null },
        wide: Boolean = false,
        newChatEnabled: () -> Boolean = { true },
        chatActionsEnabled: () -> Boolean = { true },
        forYou: () -> ForYouEntry? = { null },
        expandProjects: () -> Set<String> = { emptySet() },
        projectExpansion: ProjectExpansionModel? = null,
        platformScale: FloatState? = null,
    ) {
        compose.setContent {
            val content: @Composable () -> Unit = {
                val currentState = state()
                ChatListScreen(
                    state = currentState,
                    composer = null,
                    open = {},
                    provisionalChats = currentState.acceptedNewChats,
                    openProvisional = {},
                    performRowAction = performRowAction,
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
                    projectExpansion = projectExpansion,
                    listState = rememberLazyListState(),
                    undoReturnFocus = remember { DirectoryReturnFocus() },
                    newChat = newChat,
                    selectFilter = selectFilter,
                    selectedChatId = selectedChatId(),
                    wide = wide,
                    newChatEnabled = newChatEnabled(),
                    chatActionsEnabled = chatActionsEnabled(),
                    cachedRowsOpen = false,
                    startupPending = false,
                    startupRecovery = null,
                    forYou = forYou(),
                    expandProjects = expandProjects(),
                    feedback = {},
                )
            }
            if (colorScheme != null) {
                MaterialTheme(colorScheme = colorScheme) {
                    CompositionLocalProvider(LocalDestinationInteractive provides true) {
                        Box(Modifier.fillMaxSize().background(Color.White)) { content() }
                    }
                }
            } else {
                OkouTheme(dark = dark()) {
                    CompositionLocalProvider(
                        LocalPlatformAnimationScale provides
                            (platformScale ?: LocalPlatformAnimationScale.current),
                    ) {
                        // The list pane paints the sidebar ground behind the clear rows.
                        val ground = LocalOkouColors.current.tokens.sidebar
                        Box(Modifier.fillMaxSize().background(ground)) { content() }
                    }
                }
            }
        }
    }

    private fun projectList(vararg threads: ConfirmedChat) =
        ChatListUiState(
            filter = ChatListFilter.Inbox,
            threads = threads.toList(),
            confirmedAt = 100L,
            source = ChatListSource.Network,
            projectList =
                ProjectListUiState(
                    rows =
                        listOf(
                            ConfirmedProject(
                                ACTION_COLOR_PROJECT,
                                "Research",
                                ACTION_COLOR_DATE,
                                ACTION_COLOR_DATE,
                            ),
                        ),
                    phase = ChatReadPhase.Ready,
                    source = ChatListSource.Network,
                    hasArchiveMetadata = true,
                ),
        )

    private fun chat(id: String, title: String) =
        ConfirmedChat(
            id = id,
            projectId = null,
            title = title,
            createdAt = ACTION_COLOR_DATE,
            updatedAt = ACTION_COLOR_DATE,
            sortAt = ACTION_COLOR_DATE,
            pinnedAt = null,
            archived = false,
            renamedAt = null,
            pinOrder = null,
        )

    private fun leadingIconRange(
        row: SemanticsNodeInteraction,
        label: SemanticsNodeInteraction,
    ): IntRange {
        val rowBounds = row.getUnclippedBoundsInRoot()
        val labelBounds = label.getUnclippedBoundsInRoot()
        return 0 until (labelBounds.left - rowBounds.left).value.roundToInt()
    }

    private fun assertFocusOutline(row: SemanticsNodeInteraction, surface: Color, outline: Color) {
        val pixels = row.captureToImage().toPixelMap()
        val x = pixels.width / 2
        assertSameColor(pixels[x, 0], surface)
        assertSameColor(pixels[x, 2], surface)
        assertSameColor(pixels[x, 3], outline)
        assertSameColor(pixels[x, 4], outline)
        assertSameColor(pixels[x, 5], surface)
    }

    private fun assertNearColor(actual: Color, expected: Color) {
        // Compositing a translucent pill can round by one channel value either way.
        assertTrue(
            "Pixel expected $expected but was $actual",
            isColorNear(actual, expected, 2.01f / 255f),
        )
    }

    private fun assertSameColor(actual: Color, expected: Color) {
        assertTrue(
            "Pixel expected $expected but was $actual",
            isColorNear(actual, expected, EXACT_CHANNEL_TOLERANCE),
        )
    }

    private fun PixelMap.containsColorIn(
        expected: Color,
        xRange: IntRange = 0 until width,
        yRange: IntRange = 0 until height,
        tolerance: Float = 0.04f,
    ): Boolean {
        val startX = xRange.first.coerceIn(0, width)
        val endX = (xRange.last + 1).coerceIn(startX, width)
        val startY = yRange.first.coerceIn(0, height)
        val endY = (yRange.last + 1).coerceIn(startY, height)
        for (y in startY until endY) {
            for (x in startX until endX) {
                if (isColorNear(this[x, y], expected, tolerance)) return true
            }
        }
        return false
    }

    private fun isColorNear(actual: Color, expected: Color, tolerance: Float): Boolean =
        abs(expected.red - actual.red) <= tolerance &&
            abs(expected.green - actual.green) <= tolerance &&
            abs(expected.blue - actual.blue) <= tolerance
}
