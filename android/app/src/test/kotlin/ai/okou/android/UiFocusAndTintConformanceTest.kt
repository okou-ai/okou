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
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

private const val ACTION_COLOR_DATE = "2026-12-06T00:00:00.000Z"
private const val ACTION_COLOR_PROJECT = "33333333-3333-4333-8333-333333333333"
private const val ACTION_COLOR_CHAT_A = "11111111-1111-4111-8111-111111111111"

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

        // Touch open followed by Keyboard return restores focus to the App updates row.
        compose.runOnIdle { mode = InputMode.Touch }
        row.assertIsNotFocused().performClick()
        text("Retry check").assertIsDisplayed()
        compose.runOnIdle { mode = InputMode.Keyboard }
        compose.runOnIdle { open = false }
        row.assertIsFocused()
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
    fun forYouClearsBothTheUnreadDotAndItsAnnouncement() {
        var unread by mutableLongStateOf(2L)
        renderChatListScreen(
            state = {
                ChatListUiState(
                    listPhase = Phase.Ready,
                    confirmedAt = 1L,
                    source = Source.Network,
                    projectList = ProjectListUiState(phase = Phase.Ready, source = Source.Network),
                )
            },
            forYou = { ForYouEntry(unread = unread, selected = false, open = {}) },
        )
        val row = tag("for_you_entry").assertIsDisplayed()
        row.assert(
            SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "2 unread cards"),
        )
        unmergedTag("for_you_unread").assertIsDisplayed()
        compose.runOnIdle { unread = 0L }
        unmergedTag("for_you_unread").assertDoesNotExist()
        row.assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
    }

    @Test
    fun mutedDraftAnnouncesBothStatesWithoutADuplicateDraftMarkAndFollowsActionAvailability() {
        val threadId = "thread-1"
        val actionsEnabled = mutableStateOf(true)
        val thread =
            testConfirmedChat(
                    threadId,
                    "Muted draft chat",
                    sortAt = "2026-12-19T00:00:00Z",
                    muted = true,
                )
                .copy(hasDraft = true)
        renderChatListScreen(
            state = {
                ChatListUiState(
                    threads = listOf(thread),
                    listPhase = Phase.Ready,
                    confirmedAt = 1L,
                    source = Source.Network,
                )
            },
            chatActionsEnabled = { actionsEnabled.value },
        )
        val rowTag = hasTestTag("chat_$threadId")
        val row = node(rowTag).assertIsDisplayed()
        row.assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                listOf(ChatListR.string.chat_muted, ChatListR.string.chat_has_draft).joinToString {
                    compose.activity.getString(it)
                },
            ),
        )
        unmergedNode(hasTestTag("chat_draft_icon") and hasAnyAncestor(rowTag)).assertDoesNotExist()
        row.assertIsEnabled()
        compose.runOnIdle { actionsEnabled.value = false }
        row.assertIsNotEnabled()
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
                CustomConnectorMark("", "Alpha", iconDataUrl = null, size = 40.dp)
            }
        }
        val monogram = tag("custom-connector-icon-monogram").assertIsDisplayed()
        val light = monogram.pixels()
        assertTrue(OkouCategoricalPalette.light.any { light.containsColor(it) })
        compose.runOnIdle { dark.value = true }
        val night = monogram.pixels()
        assertTrue(OkouCategoricalPalette.dark.any { night.containsColor(it) })
    }

    @Test
    fun chatDraftAttachmentCountDrawsKeyboardFocusOutline() {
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
        val before = host.pixels().countColor(colors.onSurface)
        summary.focus(assertSuccess = false).assertIsFocused()
        assertTrue(host.pixels().countColor(colors.onSurface) > before)
    }

    private fun projectExpansion() = compose.runOnUiThread {
        val app = compose.activity.application as TestOkouApplication
        val identity = WorkspaceIdentity("https://api.okou.ai/", "user", "session", "workspace")
        val factory = viewModelFactory {
            initializer { ProjectExpansionModel(app.projectExpansionStore, identity) }
        }
        ViewModelProvider(compose.activity, factory)[ProjectExpansionModel::class.java]
    }

    private fun toggleProject(project: SemanticsNodeInteraction, expand: Boolean) {
        val action = if (expand) SemanticsActions.Expand else SemanticsActions.Collapse
        val next = if (expand) SemanticsActions.Collapse else SemanticsActions.Expand
        project.performSemanticsAction(action)
        compose.mainClock.advanceTimeUntil(128) { next in project.fetchSemanticsNode().config }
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
        fun icons(): Array<IntArray> {
            // Each half contains one icon. Both must move during a reversal.
            val image = project.captureToImage().asAndroidBitmap()
            val half = image.width / 2
            return Array(2) { i ->
                IntArray(half * image.height).also {
                    image.getPixels(it, 0, half, i * half, 0, half, image.height)
                }
            }
        }
        val closed = icons()
        compose.runWithManualClock {
            toggleProject(project, expand = true)
            advance(80)
            val opening = icons()
            advance(1_000)
            val open = icons()
            toggleProject(project, expand = false)
            advance(80)
            val closing = icons()
            toggleProject(project, expand = true)
            advance(80)
            val reversing = icons()
            for (i in closed.indices) {
                assertFalse(closed[i].contentEquals(open[i]))
                assertFalse(closing[i].contentEquals(reversing[i]))
                for (frame in listOf(opening, closing, reversing)) {
                    assertFalse("Icon $i is still closed", frame[i].contentEquals(closed[i]))
                    assertFalse("Icon $i has already settled", frame[i].contentEquals(open[i]))
                }
            }
            compose.runOnIdle { animationScale.floatValue = 0f }
            advanceFrame()
            assertTrue(open.contentDeepEquals(icons()))
            toggleProject(project, expand = false)
            assertTrue(closed.contentDeepEquals(icons()))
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
    fun filterRowUsesQuietTextAndHoverWithItsKeyboardFocusInBothModes() {
        val dark = mutableStateOf(false)
        val filters = mutableListOf<ChatListFilter>()
        val archived = chat(ACTION_COLOR_CHAT_A, "Archived").copy(archived = true)
        renderChatListScreen(
            dark = { dark.value },
            state = {
                ChatListUiState(
                    threads = listOf(archived),
                    confirmedAt = 100L,
                    source = Source.Network,
                    projectList = ProjectListUiState(phase = Phase.Ready, source = Source.Network),
                )
            },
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
        tag("projects_divider").assertDoesNotExist()
        text("Your chats will appear here.").assertDoesNotExist()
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
    fun foldingProjectShowsActivityOnlyWhileCollapsedAndDoesNotRestoreClearedActivity() {
        val child =
            testConfirmedChat(ACTION_COLOR_CHAT_A, "Child", ACTION_COLOR_PROJECT, ACTION_COLOR_DATE)
        val runningIndicators =
            Indicators(mapOf(ACTION_COLOR_CHAT_A to IndicatorsThreadsValue.ACTIVE), emptyMap())
        var indicators by
            mutableStateOf(
                Indicators(
                    threads = mapOf(ACTION_COLOR_CHAT_A to IndicatorsThreadsValue.UNREAD),
                    unreadAt = mapOf(ACTION_COLOR_CHAT_A to ACTION_COLOR_DATE),
                ),
            )
        val expansion = projectExpansion()
        renderChatListScreen(
            state = { projectList(child).withUpdates(indicators = indicators) },
            projectExpansion = expansion,
            platformScale = mutableFloatStateOf(1f),
        )
        waitMainIdle { expansion.state.value.expandedIds != null }
        val project = text("Research")
        // The folder can still be visible after its accessibility state has changed.
        fun hasBadge() = project.pixels().containsColor(okouColors(false).running)
        assertTrue(hasBadge())
        compose.runWithManualClock {
            toggleProject(project, expand = true)
            advanceAndExpect(1_000) { assertFalse(hasBadge()) }
            compose.runOnUiThread { indicators = runningIndicators }
            nextFrameAndSettle()
            toggleProject(project, expand = false)
            advanceAndExpect(32) { assertFalse(hasBadge()) }
            advanceAndExpect(1_000) { assertTrue(hasBadge()) }

            toggleProject(project, expand = true)
            advance(1_000)
            compose.runOnUiThread { indicators = Indicators(emptyMap(), emptyMap()) }
            nextFrameAndSettle()
            toggleProject(project, expand = false)
            advanceAndExpect(160) { assertFalse(hasBadge()) }
            advanceAndExpect(1_000) { assertFalse(hasBadge()) }
        }
    }

    private fun renderChatListScreen(
        dark: () -> Boolean = { false },
        state: () -> ChatListUiState,
        newChat: (String?) -> Unit = {},
        selectFilter: (ChatListFilter) -> Unit = {},
        newChatEnabled: () -> Boolean = { true },
        chatActionsEnabled: () -> Boolean = { true },
        forYou: () -> ForYouEntry? = { null },
        expandProjects: () -> Set<String> = { emptySet() },
        projectExpansion: ProjectExpansionModel? = null,
        platformScale: FloatState? = null,
    ) = compose.setContent {
        OkouTheme(dark = dark()) {
            CompositionLocalProvider(
                LocalPlatformAnimationScale provides
                    (platformScale ?: LocalPlatformAnimationScale.current),
            ) {
                Box(Modifier.fillMaxSize().background(LocalOkouColors.current.tokens.sidebar)) {
                    TestChatListScreen(
                        state = state(),
                        projectExpansion = projectExpansion,
                        newChat = newChat,
                        selectFilter = selectFilter,
                        newChatEnabled = newChatEnabled(),
                        chatActionsEnabled = chatActionsEnabled(),
                        forYou = forYou(),
                        expandProjects = expandProjects(),
                    )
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

    private fun chat(id: String, title: String) =
        testConfirmedChat(id, title, sortAt = ACTION_COLOR_DATE, muted = null)
}
