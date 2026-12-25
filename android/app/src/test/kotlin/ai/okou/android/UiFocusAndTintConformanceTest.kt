package ai.okou.android

import ai.okou.android.api.generated.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.*
import ai.okou.android.chat.ChatListSource as Source
import ai.okou.android.chat.ChatReadPhase as Phase
import ai.okou.android.connectors.CustomConnectorMark
import ai.okou.android.designsystem.foundations.*
import ai.okou.android.feature.chatlist.R as ChatListR
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.*
import kotlin.math.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

private const val ACTION_COLOR_DATE = "2026-12-06T00:00:00.000Z"
private const val ACTION_COLOR_PROJECT = "33333333-3333-4333-8333-333333333333"
private const val ACTION_COLOR_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val EXACT_CHANNEL_TOLERANCE = 1.01f / 255f
// Tells a quiet mark (gray-500) from a 38% disabled one, about 7 channel values apart.
private const val MARK_TOLERANCE = 3.01f / 255f

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class UiFocusAndTintConformanceTest : ComposeRuleFixture {
    @get:Rule
    override val compose =
        createAndroidComposeRule<ComponentActivity>(
            ComposeUiTestConfig(inputMode = InputMode.Keyboard),
        )

    @Test
    fun switchingToTouchSkipsFocusOnTheNewUpdateActionAndTheReturningRow() {
        var mode by mutableStateOf(InputMode.Keyboard)
        var open by mutableStateOf(false)
        var checking by mutableStateOf(true)
        val input = testInputModeManager({ mode })
        val retry = { checking = true }
        compose.setOkouContent {
            CompositionLocalProvider(LocalInputModeManager provides input) {
                Column {
                    UpdateSettingsRow("1.0.0", null, false, open) { open = true }
                    if (open) {
                        val label = if (checking) "Checking…" else "Retry check"
                        UpdateControl(Modifier, label, onClick = if (checking) null else retry)
                    }
                }
            }
        }

        val row = text("App updates")
        row.focus(assertSuccess = false).assertIsFocused().press(Key.Enter)
        text("Checking…").focus(assertSuccess = false).assertIsFocused()
        compose.runOnIdle {
            mode = InputMode.Touch
            checking = false
        }
        text("Retry check").assertIsDisplayed().assertIsNotFocused()
        compose.runOnIdle { open = false }
        row.assertIsNotFocused()
        compose.runOnIdle { mode = InputMode.Keyboard }
        row.assertIsNotFocused()
    }

    @Test
    fun updateControlUsesTheCommitColorAndItsPairedFocusOutline() {
        val dark = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = dark.value) {
                val modifier =
                    Modifier.background(MaterialTheme.colorScheme.surface)
                        .padding(12.dp)
                        .testTag("update_host")
                Box(modifier) { UpdateControl(Modifier, "Download update", onClick = {}) }
            }
        }
        val host = tag("update_host")
        for (isDark in listOf(false, true)) {
            compose.runOnIdle { dark.value = isDark }
            val pixels = host.pixels()
            assertTrue(pixels.countColor(okouColors(isDark).primaryAction, tolerance = 0f) > 0)
        }
        val ring = okouColors(true).onPrimaryAction
        val before = host.pixels()
        text("Download update").focus(assertSuccess = false).assertIsFocused()
        val after = host.pixels()
        assertTrue(after.countColor(ring, tolerance = 0f) > before.countColor(ring, tolerance = 0f))
    }

    @Test
    fun forYouRowKeepsItsQuietGlyphAndSkyDotOnAClearOrSelectedPill() {
        val selected = mutableStateOf(false)
        renderChatListScreen(
            colorScheme = chatRowScheme(),
            state = {
                ChatListUiState(
                    listPhase = Phase.Ready,
                    confirmedAt = 1L,
                    source = Source.Network,
                    projectList = ProjectListUiState(phase = Phase.Ready, source = Source.Network),
                )
            },
            wide = true,
            forYou = { ForYouEntry(unread = 2L, selected = selected.value, open = {}) },
        )
        val okou = okouColors(dark = false)
        val row = tag("for_you_entry").assertIsDisplayed()
        val label = unmergedText("For you").assertIsDisplayed()
        val dot = unmergedTag("for_you_unread")
        val glyph = leadingIconRange(row, label)
        // As the iOS sidebar draws it: a clear row whose selection is the translucent state pill,
        // the hand-heart in the quiet mark grey either way, and the unread dot in sky.
        for (isSelected in listOf(false, true)) {
            compose.runOnIdle { selected.value = isSelected }
            val pixels = row.pixels()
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
                    .pixels()
                    .containsColor(okou.running, tolerance = EXACT_CHANNEL_TOLERANCE),
            )
        }
    }

    @Test
    fun chatRowMarksStayQuietOnAClearOrSelectedPillAndDimWithTheDisabledRow() {
        val threadId = "thread-1"
        val selectedId = mutableStateOf<String?>(null)
        val actionsEnabled = mutableStateOf(true)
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
                hasDraft = true,
                renamedAt = null,
            )
        renderChatListScreen(
            colorScheme = chatRowScheme(),
            state = {
                ChatListUiState(
                    threads = listOf(thread),
                    listPhase = Phase.Ready,
                    confirmedAt = 1L,
                    source = Source.Network,
                )
            },
            selectedChatId = { selectedId.value },
            wide = true,
            chatActionsEnabled = { actionsEnabled.value },
        )
        val okou = okouColors(dark = false)
        val rowTag = hasTestTag("chat_$threadId")
        val row = node(rowTag).assertIsDisplayed()
        val label = unmergedText("Muted draft chat")
        // As on iOS the trailing column draws one mark, muted before draft, and the row still
        // names both states.
        row.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                listOf(ChatListR.string.chat_muted, ChatListR.string.chat_has_draft).joinToString {
                    compose.activity.getString(it)
                },
            ),
        )
        unmergedNode(hasTestTag("chat_draft_icon") and hasAnyAncestor(rowTag)).assertDoesNotExist()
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
        val resting = row.pixels()
        assertNearColor(resting[resting.width / 2, 4], Color.White)
        assertMarks(resting, okou.quietMark, "Resting")
        val diagnostic = "Resting ChatRow marks must not follow the scheme's onSurfaceVariant"
        assertFalse(diagnostic, resting.containsColor(variantBlue, tolerance = 0.04f))
        compose.runOnIdle { selectedId.value = threadId }
        val selected = row.pixels()
        val actual = selected[selected.width / 2, 4]
        assertNearColor(actual, okou.tokens.stateSelected.compositeOver(Color.White))
        assertMarks(selected, okou.quietMark, "Selected")
        val message = "Selected ChatRow marks must not switch to the scheme's onSecondaryContainer"
        assertFalse(message, selected.containsColor(selectedRed, tolerance = 0.04f))
        compose.runOnIdle {
            selectedId.value = null
            actionsEnabled.value = false
        }
        row.assertIsNotEnabled()
        val disabled = row.pixels()
        assertNearColor(disabled[disabled.width / 2, 4], Color.White)
        val dimmed = Color.Black.copy(alpha = 0.38f).compositeOver(Color.White)
        assertMarks(disabled, dimmed, "Disabled")
    }

    @Test
    fun smallConnectorInitialsStayInsideTheCircleAndOutOfTheAccessibilityTreeAtLargeFontScale() {
        val initials = listOf("W", "飞")
        val size = 20.dp
        compose.setContent {
            val scaled = Density(LocalDensity.current.density, fontScale = 2f)
            CompositionLocalProvider(LocalDensity provides scaled) {
                OkouTheme(dark = false) {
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
        for (initial in initials) {
            text(initial).assertDoesNotExist()
            val layout = unmergedText(initial).assertIsDisplayed().textLayoutResult()
            assertFalse(layout.didOverflowHeight)
            assertTrue(layout.size.height < diameter)
            assertTrue(layout.getLineRight(0) - layout.getLineLeft(0) < diameter)
        }
    }

    @Test
    fun customConnectorMarkRendersThemeAwareCategoricalMonogramInLightAndDarkModes() {
        val dark = mutableStateOf(false)
        compose.setContent {
            OkouTheme(dark = dark.value) {
                val colors = MaterialTheme.colorScheme
                Box(Modifier.background(colors.surfaceVariant).padding(8.dp)) {
                    CustomConnectorMark("", "Alpha", iconDataUrl = null, size = 40.dp)
                }
            }
        }
        // Empty ID deterministically hashes to categorical bucket 1 (0x811c9dc5 % 12 == 1).
        val lightContainer = OkouCategoricalPalette.colorForIndex(1, dark = false)
        val darkContainer = OkouCategoricalPalette.colorForIndex(1, dark = true)
        val darkSurface = resolvePalette(OkouColorPalette.DEFAULT, dark = true).surface
        val monogram = tag("custom-connector-icon-monogram").assertIsDisplayed()
        val lightPixels = monogram.pixels()
        lightPixels.assertColor(lightContainer)
        lightPixels.assertColor(Color.White)
        lightPixels.assertColor(darkContainer, false)
        compose.runOnIdle { dark.value = true }
        val darkPixels = monogram.pixels()
        darkPixels.assertColor(darkContainer)
        darkPixels.assertColor(darkSurface)
        darkPixels.assertColor(Color.White, false)
    }

    @Test
    fun chatDraftAttachmentCountDrawsRoundedCornerKeyboardFocusOutline() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        compose.setOkouContent {
            Box(Modifier.width(240.dp).background(colors.surface).testTag("draft_summary")) {
                val draftChatAttachments =
                    listOf(DraftChatAttachment("k1", "report.pdf", "application/pdf", 128L))
                ChatDraftAttachmentCount(attachments = draftChatAttachments, open = {})
            }
        }
        val host = tag("draft_summary").assertIsDisplayed()
        val summary = desc("Attachment count 1").assertIsDisplayed()
        // At mdpi (1dp = 1px) the 48dp target has a 12dp corner, so its inset focus arc crosses
        // (5, 5), strictly outside any 1..3px rectangular stroke and before the centred icon.
        val cornerArcX = 4..7
        val cornerArcY = 4..7
        host.pixels().assertColor(colors.onSurface, false, cornerArcX, cornerArcY)
        summary.focus(assertSuccess = false).assertIsFocused()
        host.pixels().assertColor(colors.onSurface, true, cornerArcX, cornerArcY)
    }

    private fun projectExpansion() = compose.runOnUiThread {
        val app = compose.activity.application as TestOkouApplication
        val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace")
        val factory = viewModelFactory {
            initializer { ProjectExpansionModel(app.projectExpansionStore, identity) }
        }
        ViewModelProvider(compose.activity, factory)[ProjectExpansionModel::class.java]
    }

    @Test
    @Config(
        qualifiers = "ar-rEG-ldrtl-w320dp-h800dp-mdpi",
        // Let the JVM animator invoke setPathData on the non-public path class.
        instrumentedPackages = ["androidx.vectordrawable.graphics.drawable"],
    )
    fun rtlProjectIconsMoveWithExpansionAndSettleImmediatelyAtZeroScale() {
        val animationScale = mutableFloatStateOf(1f)
        val expansion = projectExpansion()
        val child =
            testConfirmedChat(ACTION_COLOR_CHAT_A, "Child", ACTION_COLOR_PROJECT, ACTION_COLOR_DATE)
        renderChatListScreen(
            state = { projectList(child) },
            projectExpansion = expansion,
            platformScale = animationScale,
        )
        waitMainIdle { expansion.state.value.expandedIds != null }
        val project = text("Research")
        assertEquals(LayoutDirection.Rtl, project.fetchSemanticsNode().layoutInfo.layoutDirection)
        val header = project.bounds()
        val title = unmergedText("Research").bounds()
        // Sample just the two icon slots, independent of the title and trailing activity: in RTL
        // the folder's 22dp status column sits 10dp right of the title, and the 20dp chevron
        // ends the row inside its 12dp padding on the left.
        val folderSize = with(compose.density) { 22.dp.roundToPx() }
        fun icons() =
            with(compose.density) {
                val image = project.pixels()
                fun slot(left: Int, size: Int) = buildList {
                    val top = (image.height - size) / 2
                    for (y in top until top + size) {
                        for (x in left until left + size) add(image[x, y])
                    }
                }
                listOf(
                    slot((title.right - header.left + 10.dp).roundToPx(), folderSize),
                    slot(12.dp.roundToPx(), 20.dp.roundToPx()),
                )
            }
        // Measure the tab and base against the resting glyph in the same row. Text layout can
        // shift the whole icon by a pixel relative to the center of the header.
        fun folderEdges(frame: List<List<Color>>): IntRange {
            val tint = okouColors(dark = false).tokens.mutedForeground
            val rows =
                frame.first().chunked(folderSize).map { row ->
                    row.any { isColorClose(it, tint, tolerance = 0.04f) }
                }
            assertTrue("Expected visible folder strokes", true in rows)
            return rows.indexOf(true)..rows.lastIndexOf(true)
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
            advance(80)
            val opening = icons()
            // The disclosure is a spring: let it come fully to rest before taking its end state.
            advance(1_000)
            val open = icons()
            toggle(expand = false)
            advance(80)
            val closing = icons()
            for (i in closed.indices) {
                assertTrue("Icon $i changes on expansion", closed[i] != open[i])
                for (frame in listOf(opening, closing)) {
                    assertTrue("Icon $i is moving", frame[i] != closed[i] && frame[i] != open[i])
                }
            }
            toggle(expand = true)
            advance(80)
            val reversing = icons()
            val edges = folderEdges(closed)
            for (frame in listOf(opening, open, closing, reversing)) {
                assertEquals("Folder tab and base stay fixed", edges, folderEdges(frame))
            }
            for (i in closed.indices) {
                assertTrue("Icon $i continues moving", reversing[i] != closing[i])
                val diagnostic = "Icon $i reverses in place"
                assertTrue(diagnostic, reversing[i] != closed[i] && reversing[i] != open[i])
            }
            compose.runOnIdle { animationScale.floatValue = 0f }
            advanceFrame()
            assertEquals(open, icons())
            toggle(expand = false)
            assertEquals(closed, icons())
            assertEquals(header, project.bounds())
        }
    }

    @Test
    fun projectIconsMatchTheFirstFrameOfAnImmediateExpansion() {
        val expanded = mutableStateOf(emptySet<String>())
        val projectChild = chat(ACTION_COLOR_CHAT_A, "Child").copy(projectId = ACTION_COLOR_PROJECT)
        renderChatListScreen(
            state = { projectList(projectChild) },
            expandProjects = { expanded.value },
        )
        val header = text("Research")
        val child = text("Child")
        fun icons() = header.captureToImage().asAndroidBitmap()
        val closed = icons()
        compose.runWithManualClock {
            compose.runOnIdle { expanded.value = setOf(ACTION_COLOR_PROJECT) }
            // Stop on the first frame that actually lays out the new lazy item.
            compose.mainClock.advanceTimeUntil(128) { child.isDisplayed() }
            val first = icons()
            advance(250)
            val settled = icons()
            assertFalse(closed.sameAs(settled))
            assertTrue("The icons must open with the child row", first.sameAs(settled))
        }
    }

    @Test
    fun filterRowUsesQuietTextAndHoverWithItsKeyboardFocusInBothModes() =
        withTouchMode(false) {
            compose.activityRule.scenario.recreate()
            val dark = mutableStateOf(false)
            val filters = mutableListOf<ChatListFilter>()
            val archived = chat(ACTION_COLOR_CHAT_A, "Archived").copy(archived = true)
            renderChatListScreen(
                dark = { dark.value },
                state = { projectList(archived) },
                expandProjects = { setOf(ACTION_COLOR_PROJECT) },
                selectFilter = { filters += it },
            )
            val action = text("Show archived chats")
            val label = unmergedText("Show archived chats")
            for (isDark in listOf(false, true)) {
                compose.runOnIdle { dark.value = isDark }
                val tokens = okouColors(isDark).tokens
                val quiet = tokens.mutedForeground
                text("Your inbox is empty").assertIsDisplayed()
                action.assertDisplayedAndEnabled()
                assertEquals(quiet, label.textLayoutResult().layoutInput.style.color)
                action.focus(assertSuccess = false).assertIsFocused()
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
        text("Show archived chats").assertDoesNotExist()
        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        text("New chat").assertDoesNotExist()
        compose.runOnIdle { enabled.value = true }
        text("New chat").performClick()
        compose.runOnIdle { assertEquals(listOf<String?>(ACTION_COLOR_PROJECT), chats) }
    }

    @Test
    @Config(
        qualifiers = "en-rUS-w400dp-h800dp-xhdpi",
        instrumentedPackages = ["androidx.vectordrawable.graphics.drawable"],
    )
    fun collapsedAndClosingProjectBadgesAlignCutoutsInLtr() =
        assertProjectBadgeCutouts(LayoutDirection.Ltr)

    @Test
    @Config(
        qualifiers = "en-rUS-w400dp-h800dp-xhdpi",
        instrumentedPackages = ["androidx.vectordrawable.graphics.drawable"],
    )
    fun collapsedAndClosingProjectBadgesAlignCutoutsInRtl() =
        assertProjectBadgeCutouts(LayoutDirection.Rtl)

    private fun assertProjectBadgeCutouts(direction: LayoutDirection) {
        val child =
            testConfirmedChat(ACTION_COLOR_CHAT_A, "Child", ACTION_COLOR_PROJECT, ACTION_COLOR_DATE)
        val unreadIndicators =
            Indicators(
                threads = mapOf(ACTION_COLOR_CHAT_A to IndicatorsThreadsValue.UNREAD),
                unreadAt = mapOf(ACTION_COLOR_CHAT_A to ACTION_COLOR_DATE),
            )
        val runningIndicators =
            Indicators(mapOf(ACTION_COLOR_CHAT_A to IndicatorsThreadsValue.ACTIVE), emptyMap())
        val clearIndicators = Indicators(threads = emptyMap(), unreadAt = emptyMap())
        var indicators by mutableStateOf(unreadIndicators)
        val animationScale = mutableFloatStateOf(1f)
        val expansion = projectExpansion()
        renderChatListScreen(
            state = { projectList(child).withUpdates(indicators = indicators) },
            projectExpansion = expansion,
            platformScale = animationScale,
            layoutDirection = direction,
        )
        waitMainIdle { expansion.state.value.expandedIds != null }
        val project = text("Research")
        assertEquals(direction, project.fetchSemanticsNode().layoutInfo.layoutDirection)
        val actual = unmergedText("Research").textLayoutResult().layoutInput.style.fontWeight
        assertEquals(FontWeight.Normal, actual)
        val header = project.bounds()
        val badgeBounds = unmergedTag("project_unread_badge").displayedBounds()
        val folderLeft = with(compose.density) { (badgeBounds.left - header.left).roundToPx() }
        val folderTop = with(compose.density) { (badgeBounds.top - header.top).roundToPx() }
        fun px(dp: Int) = with(compose.density) { dp.dp.roundToPx() }
        val rtl = direction == LayoutDirection.Rtl
        val badgeX =
            if (rtl) (folderLeft - px(3))..(folderLeft + px(7))
            else (folderLeft + px(13))..(folderLeft + px(22))
        val badgeY = (folderTop - px(3))..(folderTop + px(7))
        val cutoutX =
            if (rtl) folderLeft..(folderLeft + px(3))
            else (folderLeft + px(16))..(folderLeft + px(19))
        val cutoutY = folderTop..(folderTop + px(5))
        val oppositeX =
            if (rtl) (folderLeft + px(15))..(folderLeft + px(19))
            else (folderLeft + px(1))..(folderLeft + px(7))
        val oppositeY =
            if (rtl) (folderTop + px(4))..(folderTop + px(8))
            else (folderTop + px(2))..(folderTop + px(6))
        val okou = okouColors(dark = false)
        val ground = okou.tokens.sidebar
        val tint = okou.tokens.mutedForeground
        val running = okou.running
        fun PixelMap.hasBadgeTint(): Boolean {
            val startX = badgeX.first.coerceIn(0, width)
            val endX = (badgeX.last + 1).coerceIn(startX, width)
            val startY = badgeY.first.coerceIn(0, height)
            val endY = (badgeY.last + 1).coerceIn(startY, height)
            for (y in startY until endY) {
                for (x in startX until endX) {
                    val pixel = this[x, y]
                    if (pixel.blue - pixel.red > 0.08f) return true
                }
            }
            return false
        }
        fun assertBadgeFrame() {
            val pixels = project.pixels()
            pixels.assertColor(running, present = true, xRange = badgeX, yRange = badgeY)
            pixels.assertColor(tint, present = false, xRange = cutoutX, yRange = cutoutY)
            pixels.assertColor(ground, present = true, xRange = cutoutX, yRange = cutoutY)
            pixels.assertColor(tint, present = true, xRange = oppositeX, yRange = oppositeY)
            pixels.assertColor(running, present = false, xRange = oppositeX, yRange = oppositeY)
        }
        fun assertMidFlightBadge(label: String) {
            val pixels = project.pixels()
            assertTrue("Expected fading badge pixels ($label)", pixels.hasBadgeTint())
            pixels.assertColor(running, present = false, xRange = badgeX, yRange = badgeY)
            pixels.assertColor(tint, present = true, xRange = oppositeX, yRange = oppositeY)
            pixels.assertColor(running, present = false, xRange = oppositeX, yRange = oppositeY)
        }
        fun assertNoBadge(label: String) {
            val pixels = project.pixels()
            assertFalse("Expected no badge pixels ($label)", pixels.hasBadgeTint())
            pixels.assertColor(tint, present = true, xRange = oppositeX, yRange = oppositeY)
        }
        fun toggle(expand: Boolean) {
            val action = if (expand) SemanticsActions.Expand else SemanticsActions.Collapse
            val next = if (expand) SemanticsActions.Collapse else SemanticsActions.Expand
            project.performSemanticsAction(action)
            compose.mainClock.advanceTimeUntil(128) { next in project.fetchSemanticsNode().config }
        }
        assertBadgeFrame()
        compose.runWithManualClock {
            // Option A2 expand: badge exits smoothly early across the closed 60% of the fold.
            toggle(expand = true)
            advance(32)
            assertMidFlightBadge("expanding unread")
            advance(160)
            assertNoBadge("unread gone before disclosure settles")
            advance(800)

            // Option A2 collapse: badge stays hidden early while the cover is open, then scales in.
            toggle(expand = false)
            advance(32)
            assertNoBadge("unread still hidden early in collapse")
            advance(128)
            assertMidFlightBadge("collapsing unread")
            // Mid-flight interruption reverses cleanly back to hidden and then settles on collapse.
            toggle(expand = true)
            advance(160)
            assertNoBadge("interrupted collapse reversed to hidden")
            toggle(expand = false)
            advance(1_000)
            assertBadgeFrame()

            // Collapsed status transition animates over press (150 ms) and settles cleanly.
            compose.runOnUiThread { indicators = runningIndicators }
            compose.mainClock.advanceTimeUntil(128) {
                !hasAny(hasTestTag("project_unread_badge"), useUnmergedTree = true)
            }
            advance(64)
            assertMidFlightBadge("unread to running")
            advance(160)
            assertBadgeFrame()

            // Running badge follows the same A2 fold curve on expand and collapse.
            toggle(expand = true)
            advance(32)
            assertMidFlightBadge("expanding running")
            advance(1_000)
            assertNoBadge("expanded running")
            toggle(expand = false)
            advance(32)
            assertNoBadge("running still hidden early in collapse")
            advance(128)
            assertMidFlightBadge("collapsing running")
            advance(1_000)
            assertBadgeFrame()

            // Clearing activity while expanded must not flash the old badge on the next collapse.
            toggle(expand = true)
            advance(1_000)
            compose.runOnUiThread { indicators = clearIndicators }
            advanceFrame()
            advanceFrame()
            toggle(expand = false)
            advance(160)
            assertNoBadge("cleared activity mid-collapse")
            advance(1_000)
            assertNoBadge("cleared activity settled")

            // Reduced motion settles status and fold badge transitions immediately.
            compose.runOnUiThread {
                animationScale.floatValue = 0f
                indicators = unreadIndicators
            }
            compose.mainClock.advanceTimeUntil(128) {
                hasAny(hasTestTag("project_unread_badge"), useUnmergedTree = true)
            }
            assertBadgeFrame()
            toggle(expand = true)
            assertNoBadge("reduced motion expand")
            toggle(expand = false)
            assertBadgeFrame()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h800dp-xhdpi")
    fun chatAndForYouRowsAnimateTrailingMarksAndSnapWithReducedMotion() {
        val thread = chat(ACTION_COLOR_CHAT_A, "Live status chat")
        val workingIndicators =
            Indicators(mapOf(ACTION_COLOR_CHAT_A to IndicatorsThreadsValue.ACTIVE), emptyMap())
        val unreadIndicators =
            Indicators(
                threads = mapOf(ACTION_COLOR_CHAT_A to IndicatorsThreadsValue.UNREAD),
                unreadAt = mapOf(ACTION_COLOR_CHAT_A to ACTION_COLOR_DATE),
            )
        val clearIndicators = Indicators(threads = emptyMap(), unreadAt = emptyMap())
        var indicators by mutableStateOf(workingIndicators)
        var forYouUnread by mutableLongStateOf(1L)
        val animationScale = mutableFloatStateOf(1f)
        renderChatListScreen(
            state = {
                ChatListUiState(
                    threads = listOf(thread),
                    indicators = indicators,
                    listPhase = Phase.Ready,
                    confirmedAt = 1L,
                    source = Source.Network,
                )
            },
            forYou = { ForYouEntry(unread = forYouUnread, selected = false, open = {}) },
            platformScale = animationScale,
        )
        val running = okouColors(dark = false).running
        val forYouRow = tag("for_you_entry").assertIsDisplayed()
        val chatRow = tag("chat_$ACTION_COLOR_CHAT_A").assertIsDisplayed()
        unmergedTag("for_you_unread").assertIsDisplayed()

        fun PixelMap.trailingSkyCount(): Int {
            var count = 0
            val startX = (width - 80).coerceAtLeast(0)
            for (y in 0 until height) {
                for (x in startX until width) {
                    if (this[x, y].blue - this[x, y].red > 0.05f) count++
                }
            }
            return count
        }

        fun PixelMap.hasFullRunningTrailing(): Boolean =
            containsColorIn(running, xRange = (width - 80).coerceAtLeast(0) until width)

        fun step(update: () -> Unit) {
            compose.runOnUiThread { Snapshot.withMutableSnapshot(update) }
            nextFrameAndSettle()
        }

        compose.runWithManualClock {
            // Clearing For You unread drops the semantic tag immediately while the dot fades out.
            step { forYouUnread = 0L }
            unmergedTag("for_you_unread").assertDoesNotExist()
            advanceAndSettle(64)
            val midForYou = forYouRow.pixels()
            assertTrue("For You dot should still fade mid-exit", midForYou.trailingSkyCount() > 0)
            assertFalse(
                "For You dot should fade below full sky",
                midForYou.hasFullRunningTrailing(),
            )
            advanceAndSettle(160)
            assertEquals(0, forYouRow.pixels().trailingSkyCount())

            // ChatRow transitions Working -> Unread -> None over press (150 ms).
            step { indicators = unreadIndicators }
            advanceAndSettle(80)
            val midSwap = chatRow.pixels()
            assertTrue("ChatRow unread dot should fade in mid-swap", midSwap.trailingSkyCount() > 0)
            assertFalse("ChatRow unread dot not yet full sky", midSwap.hasFullRunningTrailing())
            advanceAndSettle(160)
            assertTrue(
                "ChatRow settled unread dot is full sky",
                chatRow.pixels().hasFullRunningTrailing(),
            )

            step { indicators = clearIndicators }
            advanceAndSettle(64)
            assertTrue("ChatRow unread dot fades mid-exit", chatRow.pixels().trailingSkyCount() > 0)
            advanceAndSettle(160)
            assertEquals(0, chatRow.pixels().trailingSkyCount())

            // Reduced motion settles immediately without mid-fade pixels.
            step {
                animationScale.floatValue = 0f
                indicators = unreadIndicators
                forYouUnread = 2L
            }
            assertTrue(
                "Reduced motion ChatRow snaps to unread",
                chatRow.pixels().hasFullRunningTrailing(),
            )
            assertTrue(
                "Reduced motion ForYouRow snaps to unread",
                forYouRow.pixels().hasFullRunningTrailing(),
            )

            step {
                indicators = clearIndicators
                forYouUnread = 0L
            }
            assertEquals(0, chatRow.pixels().trailingSkyCount())
            assertEquals(0, forYouRow.pixels().trailingSkyCount())
        }
    }

    private val variantBlue = Color(0xFF1565C0)
    private val selectedRed = Color(0xFFB71C1C)

    private fun chatRowScheme() =
        lightColorScheme(
            surface = Color.White,
            onSurface = Color.Black,
            onSurfaceVariant = variantBlue,
            secondaryContainer = Color(0xFFFFF8E1),
            onSecondaryContainer = selectedRed,
        )

    private fun renderChatListScreen(
        colorScheme: ColorScheme? = null,
        dark: () -> Boolean = { false },
        state: () -> ChatListUiState,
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
        layoutDirection: LayoutDirection? = null,
    ) = compose.setContent {
        val content: @Composable () -> Unit = {
            TestChatListScreen(
                state = state(),
                projectExpansion = projectExpansion,
                newChat = newChat,
                selectFilter = selectFilter,
                selectedChatId = selectedChatId(),
                wide = wide,
                newChatEnabled = newChatEnabled(),
                chatActionsEnabled = chatActionsEnabled(),
                forYou = forYou(),
                expandProjects = expandProjects(),
            )
        }
        val activeDirection = layoutDirection ?: LocalLayoutDirection.current
        if (colorScheme != null) {
            MaterialTheme(colorScheme = colorScheme) {
                CompositionLocalProvider(
                    LocalDestinationInteractive provides true,
                    LocalLayoutDirection provides activeDirection,
                ) {
                    Box(Modifier.fillMaxSize().background(Color.White)) { content() }
                }
            }
        } else {
            OkouTheme(dark = dark()) {
                CompositionLocalProvider(
                    LocalPlatformAnimationScale provides
                        (platformScale ?: LocalPlatformAnimationScale.current),
                    LocalLayoutDirection provides activeDirection,
                ) {
                    // The workspace's list pane paints this ground.
                    val ground = LocalOkouColors.current.tokens.sidebar
                    Box(Modifier.fillMaxSize().background(ground)) { content() }
                }
            }
        }
    }

    private fun projectList(vararg threads: ConfirmedChat) =
        ChatListUiState(
            threads = threads.toList(),
            confirmedAt = 100L,
            source = Source.Network,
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
                    phase = Phase.Ready,
                    source = Source.Network,
                ),
        )

    private fun leadingIconRange(
        row: SemanticsNodeInteraction,
        label: SemanticsNodeInteraction,
    ): IntRange {
        val rowBounds = row.bounds()
        val labelBounds = label.bounds()
        return 0 until (labelBounds.left - rowBounds.left).value.roundToInt()
    }

    private fun assertNearColor(actual: Color, expected: Color) {
        // Compositing a translucent pill can round by one channel value either way.
        val diagnostic = "Pixel expected $expected but was $actual"
        assertTrue(diagnostic, isColorNear(actual, expected, 2.01f / 255f))
    }

    private fun PixelMap.assertColor(
        expected: Color,
        present: Boolean = true,
        xRange: IntRange = 0 until width,
        yRange: IntRange = 0 until height,
    ) {
        val found = containsColorIn(expected, xRange, yRange)
        val message = "Expected color $expected present=$present in x=$xRange y=$yRange"
        if (present) assertTrue(message, found) else assertFalse(message, found)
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
                if (isColorClose(this[x, y], expected, tolerance)) return true
            }
        }
        return false
    }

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

    private fun isColorNear(actual: Color, expected: Color, tolerance: Float): Boolean =
        abs(expected.red - actual.red) <= tolerance &&
            abs(expected.green - actual.green) <= tolerance &&
            abs(expected.blue - actual.blue) <= tolerance
}
