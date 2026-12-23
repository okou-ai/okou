package ai.okou.android

import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.rememberWorkspacePageState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val TITLE_TEST_DATE = "2026-12-14T00:00:00.000Z"
private const val TITLE_CHAT_A = "11111111-1111-4111-8111-111111111111"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspacePageMotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))
    private val page = mutableStateOf(false)
    private val hostEnabled = mutableStateOf(true)
    @Volatile private var activeDetail = false

    @Test
    fun rtlMirrorsThePathAndReversalKeepsTheCurrentFrame() =
        withRenderedMotion(LayoutDirection.Rtl) { settled ->
            navigate(toDetail = true)
            assertUnderlayShifted(settled.center, left = false, label = "RTL underlay")
            navigate(toDetail = false)
            val reversing = checkNotNull(marker(detail = false))
            assertTrue(reversing.center > settled.center)
            assertTrue(reversing.strength < 1f)
            compose.mainClock.advanceTimeBy(128)
            val returning = checkNotNull(marker(detail = false))
            assertTrue(
                "Expected the underlay to return toward $settled from $reversing, saw $returning",
                returning.center < reversing.center && returning.strength > reversing.strength,
            )
            compose.mainClock.advanceTimeBy(250)
            assertSettled(detail = false, expected = settled)
        }

    @Test
    fun reversingDuringTargetEnterReversesOpaqueTargetAndReturnsSource() =
        withRenderedMotion { settled ->
            navigate(toDetail = true)
            assertOpaqueRightOf(settled.center, label = "opaque target")
            navigate(toDetail = false)
            val departingTarget = checkNotNull(marker(detail = true))
            assertTrue(departingTarget.center > settled.center)
            compose.mainClock.advanceTimeBy(32)
            val retreating = marker(detail = true)
            assertTrue(
                "Expected departing target to slide further right from $departingTarget, saw $retreating",
                retreating == null || retreating.center > departingTarget.center,
            )
            assertUnderlayShifted(settled.center, left = true, label = "returning source underlay")
            compose.mainClock.advanceTimeBy(250)
            assertSettled(detail = false, expected = settled)
        }

    @Test
    fun reversingAfterATitleUpdateKeepsTheLatestDepartingTitle() {
        data class Page(val depth: Int, val title: String)

        val stack = mutableStateOf(listOf(Page(0, "Batch")))
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                OkouNavDisplay(
                    backStack = stack.value,
                    modifier = Modifier.size(320.dp, 240.dp),
                    contentKey = { it.depth },
                    transition = { from, to, _ ->
                        WorkspacePageTransition(
                            if (from.depth < to.depth) WorkspacePageDirection.Push
                            else WorkspacePageDirection.Pop,
                        )
                    },
                ) { current ->
                    Box(Modifier.fillMaxSize()) { Text(current.title) }
                }
            }
        }
        compose.runWithManualClock {
            fun show(vararg pages: Page) {
                compose.runOnIdle { stack.value = pages.toList() }
                pumpFrames(2)
            }
            show(Page(0, "Batch"), Page(1, "Draft"))
            compose.mainClock.advanceTimeBy(128)
            show(Page(0, "Batch"), Page(1, "Sent email"))
            text("Sent email").assertExists()
            show(Page(0, "Batch"))
            compose.mainClock.advanceTimeBy(32)
            text("Sent email", useUnmergedTree = true).assertExists()
            text("Draft", useUnmergedTree = true).assertDoesNotExist()
            compose.mainClock.advanceTimeBy(250)
            text("Sent email", useUnmergedTree = true).assertDoesNotExist()
            val _ = text("Batch").assertExists()
        }
    }

    @Test
    fun zeroScaleSettlesWithoutRetainingThePreviousPageAndRestoresMotion() =
        withRenderedMotion { settled ->
            compose.runOnIdle { scale.floatValue = 0f }
            navigate(toDetail = true)
            compose.mainClock.advanceTimeByFrame()
            assertSettled(detail = true, expected = Marker(settled.center, 1f))
            navigate(toDetail = false)
            compose.mainClock.advanceTimeByFrame()
            assertSettled(detail = false, expected = Marker(settled.center, 1f))
            resumeMotionAndCheck(detail = false, settled.center) { scale.floatValue = 1f }
            navigate(toDetail = true)
            assertUnderlayShifted(settled.center, left = true, label = "resumed source underlay")
        }

    @Test
    fun nestedHostDoesNotAnimateWhileParentPaneIsRetiring() {
        val parentDetail = mutableStateOf(false)
        val childDetail = mutableStateOf(false)
        var innerTransitions = 0
        compose.setContent {
            BooleanNavDisplay(parentDetail.value, modifier = Modifier.fillMaxSize()) { entryOuter ->
                if (!entryOuter) {
                    BooleanNavDisplay(
                        childDetail.value,
                        modifier = Modifier.fillMaxSize(),
                        onTransition = { innerTransitions++ },
                    ) { entryInner ->
                        Text(if (entryInner) "Child B" else "Child A")
                    }
                } else {
                    Text("Outer Detail")
                }
            }
        }
        text("Child A").assertExists()
        compose.runWithManualClock {
            compose.runOnIdle {
                parentDetail.value = true
                childDetail.value = true
            }
            pumpFrames(1)
            compose.mainClock.advanceTimeBy(48)
            text("Outer Detail").assertExists()
            text("Child A").assertDoesNotExist()
            text("Child B").assertDoesNotExist()
            assertEquals(0, innerTransitions)
            compose.mainClock.advanceTimeBy(250)
            text("Outer Detail").assertExists()
            assertEquals(0, innerTransitions)
        }
    }

    @Test
    fun retainedPageKeepsStateAcrossTransitionsAndClosedPageDiscardsStateOnDetach() {
        page.value = true
        val keepSaved = mutableStateOf(true)
        compose.setContent {
            val showing = page.value
            val saved = rememberWorkspacePageState()
            Column {
                PageToggle("toggle") {
                    if (showing && !keepSaved.value) saved.removeState("detail")
                    page.value = !showing
                }
                BooleanNavDisplay(showing, modifier = Modifier.fillMaxSize()) { entryShowing ->
                    if (entryShowing) {
                        saved.Content("detail", retain = { keepSaved.value || page.value }) {
                            var value by rememberSaveable { mutableIntStateOf(0) }
                            Text("Count $value", Modifier.clickable { value++ })
                        }
                    }
                }
            }
        }
        val toggle = compose.onNodeWithTag("toggle")
        fun roundTrip() =
            repeat(2) {
                toggle.performClick()
                compose.mainClock.advanceTimeBy(300)
                compose.waitForIdle()
            }
        text("Count 0").performClick()
        compose.runWithManualClock {
            // Reversible navigation retains saved state across mid-flight and settled return.
            toggle.performClick()
            compose.mainClock.advanceTimeBy(48)
            text("Count 1").assertDoesNotExist()
            toggle.performClick()
            compose.mainClock.advanceTimeBy(250)
            text("Count 1").assertExists()
            roundTrip()
            text("Count 1").assertExists()
            // Closing a page evicts its saved state once the exiting layer detaches.
            compose.runOnIdle { keepSaved.value = false }
            roundTrip()
            val _ = text("Count 0").assertExists()
        }
    }

    @Test
    fun disabledHostSettlesImmediatelyAndResumesAnimatingWhenEnabled() {
        hostEnabled.value = false
        withRenderedMotion { settled ->
            navigate(toDetail = true)
            compose.mainClock.advanceTimeByFrame()
            assertSettled(detail = true, expected = Marker(settled.center, 1f))
            resumeMotionAndCheck(detail = true, settled.center) { hostEnabled.value = true }
            navigate(toDetail = false)
            assertOpaqueRightOf(settled.center, label = "pop opaque exiting detail")
            compose.mainClock.advanceTimeBy(250)
            assertSettled(detail = false, expected = Marker(settled.center, 1f))
        }
    }

    @Test
    fun aPreviewRisesOverItsSourceAndAnInterruptedOneLeavesDownward() {
        val preview = mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                OkouNavDisplay(
                    backStack = if (preview.value) listOf(false, true) else listOf(false),
                    modifier = Modifier.size(240.dp).testTag("viewport"),
                    transition = { _, opening, _ ->
                        artifactPreviewTransition(
                            if (opening) WorkspacePageDirection.Push
                            else WorkspacePageDirection.Pop,
                        )
                    },
                ) { opened ->
                    Box(
                        Modifier.fillMaxSize()
                            .background(if (opened) Color.Blue else Color.Red)
                            .testTag(if (opened) "viewer" else "source")
                            .clickable {},
                    )
                }
            }
        }
        compose.runWithManualClock {
            assertEquals(Color.Red, pixels("viewport").center())
            compose.runOnIdle { preview.value = true }
            // The page covers the middle on its way up, while its source still shows above it.
            val opening = transitionFrame("viewport") { it.blue > 0.95f }
            assertEquals(0f, opening[opening.width / 2, 0].blue)
            assertEquals(Color.Blue, opening[0, opening.height - 1])
            assertEquals(Color.Blue, opening[opening.width - 1, opening.height - 1])
            compose.onNodeWithTag("source").assertDoesNotExist()

            compose.runOnIdle { preview.value = false }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("viewer").assertDoesNotExist()
            compose.mainClock.advanceTimeBy(48)
            val leaving = pixels("viewport")
            assertEquals(0f, leaving[leaving.width / 2, 0].blue)
            assertEquals(Color.Blue, leaving[leaving.width / 2, leaving.height - 1])
            compose.mainClock.advanceTimeBy(OkouMotion.transitionMillis.toLong())
            assertEquals(Color.Red, pixels("viewport").center())
        }
    }

    @Test
    fun shareChromeCrossfadesOnlyItsPixelsAndSettlesAtZeroScale() {
        val sharing = mutableStateOf(false)
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.size(240.dp, 64.dp).background(Color.White).testTag("viewport")) {
                    ConversationShareChrome("chat", sharing.value, Alignment.TopStart) { active ->
                        Box(
                            Modifier.size(240.dp, 64.dp)
                                .background(if (active) Color.Blue else Color.Red)
                                .testTag(if (active) "share actions" else "chat actions")
                                .clickable {},
                        )
                    }
                }
            }
        }
        val actions = compose.onNodeWithTag("chat actions")
        val bounds = actions.getUnclippedBoundsInRoot()
        compose.runWithManualClock {
            compose.runOnIdle { sharing.value = true }
            val blended = transitionFrame("viewport") { it.blue in 0.05f..0.95f }.center()
            assertTrue(blended.red > blended.green)
            actions.assertDoesNotExist()
            assertEquals(bounds, compose.onNodeWithTag("share actions").getUnclippedBoundsInRoot())

            compose.runOnIdle {
                scale.floatValue = 0f
                sharing.value = false
            }
            compose.mainClock.advanceTimeBy(32)
            assertEquals(Color.Red, pixels("viewport").center())
            assertEquals(bounds, actions.getUnclippedBoundsInRoot())
            compose.onNodeWithTag("share actions").assertDoesNotExist()
        }
    }

    @Test
    fun searchOnlyFadesCategoryResultsAndTypingSettlesThemWithoutRelayout() {
        val search = ChatSearchState(type = WorkspaceSearchType.Artifacts)
        var measurements = 0
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.fillMaxSize().background(Color.White).testTag("viewport")) {
                    WorkspaceSearchScreen(
                        ChatListUiState(confirmedAt = 1),
                        search,
                        onOpen = {},
                        artifactsTab = { _, _ ->
                            Box(Modifier.fillMaxSize().background(Color.Blue))
                        },
                        workflowsTab = { _, _ ->
                            LazyColumn(
                                Modifier.fillMaxSize().background(Color.Red).layout {
                                    child,
                                    constraints ->
                                    measurements++
                                    val placeable = child.measure(constraints)
                                    layout(placeable.width, placeable.height) {
                                        placeable.place(0, 0)
                                    }
                                },
                            ) {}
                        },
                    )
                }
            }
        }
        val field = compose.onNodeWithTag("chat_search_query")
        val fieldBounds = field.getUnclippedBoundsInRoot()
        val workflows = compose.onNodeWithTag("search_type_Workflows").performScrollTo()
        compose.runWithManualClock {
            workflows.performClick()
            compose.mainClock.advanceTimeBy(32)
            workflows.assertIsSelected()
            assertTrue(pixels("viewport").center().green in 0.02f..0.4f)
            val initialMeasurements = compose.runOnIdle { measurements }
            compose.mainClock.advanceTimeBy(48)
            pixels("viewport")
            assertEquals(initialMeasurements, compose.runOnIdle { measurements })
            assertEquals(fieldBounds, field.getUnclippedBoundsInRoot())

            field.performTextReplacement("release")
            compose.mainClock.advanceTimeBy(32)
            assertEquals(Color.Red, pixels("viewport").center())

            val artifacts = compose.onNodeWithTag("search_type_Artifacts")
            compose.runOnIdle {
                scale.floatValue = 0f
                search.selectType(WorkspaceSearchType.Artifacts)
                // The held clock does not deliver a write made outside of composition by itself.
                Snapshot.sendApplyNotifications()
            }
            compose.mainClock.advanceTimeBy(32)
            artifacts.assertIsSelected()
            assertEquals(Color.Blue, pixels("viewport").center())
        }
    }

    @Test
    fun topBarTitleCrossfadesSameConversationAndSettlesAtZeroScale() {
        val title = mutableStateOf("New chat")
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.fillMaxWidth().background(Color.White).testTag("bar")) {
                    WorkspaceDetailTopBar(
                        title = title.value,
                        titleTransitionKey = "slot-1",
                        titleStyle =
                            MaterialTheme.typography.titleMedium.copy(
                                fontSize = 18.sp,
                                lineHeight = 24.sp,
                                letterSpacing = 0.sp,
                            ),
                        onBack = {},
                    )
                }
            }
        }
        val start = compose.onNodeWithText("New chat").getUnclippedBoundsInRoot().left
        assertEquals(64.dp, start)
        val initial = pixels("bar")

        compose.runWithManualClock {
            compose.runOnIdle { title.value = "Release notes" }
            advanceUntil("top bar switches to Release notes") {
                compose.onAllNodesWithText("Release notes").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("New chat").assertDoesNotExist()
            compose
                .onNodeWithText("Release notes")
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

            val frames = sampleFrames("bar")
            compose.mainClock.advanceTimeBy(300)
            val settled = pixels("bar")
            assertFalse(initial.samePixelsAs(settled))
            assertTrue(
                "Expected animated intermediate title frames",
                frames.any { !it.samePixelsAs(initial) && !it.samePixelsAs(settled) },
            )
            assertEquals(
                start,
                compose.onNodeWithText("Release notes").getUnclippedBoundsInRoot().left,
            )

            compose.runOnIdle { title.value = "Draft title" }
            advanceUntil("top bar switches to Draft title") {
                compose.onAllNodesWithText("Draft title").fetchSemanticsNodes().isNotEmpty()
            }
            compose.mainClock.advanceTimeBy(48)
            compose.waitForIdle()
            compose.runOnIdle { title.value = "Release notes" }
            advanceUntil("top bar reverses to Release notes") {
                compose.onAllNodesWithText("Release notes").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Draft title").assertDoesNotExist()
            compose.onNodeWithText("Release notes").assertIsDisplayed()
            // Reversing mid-exit uses Compose's default spring, which settles past 350ms.
            compose.mainClock.advanceTimeBy(600)
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val reversed = pixels("bar")
            assertTrue(settled.diffSummary(reversed), settled.samePixelsAs(reversed))

            compose.runOnIdle {
                scale.floatValue = 0f
                title.value = "Final title"
            }
            advanceUntil("top bar settles Final title at zero scale") {
                compose.onAllNodesWithText("Final title").fetchSemanticsNodes().isNotEmpty()
            }
            val immediate = pixels("bar")
            compose.mainClock.advanceTimeBy(300)
            val reducedSettled = pixels("bar")
            assertFalse(settled.samePixelsAs(reducedSettled))
            assertTrue(immediate.samePixelsAs(reducedSettled))
        }
    }

    @Test
    fun topBarTitleSnapsWhenConversationSlotKeyChanges() {
        val slot = mutableStateOf("slot-1")
        val title = mutableStateOf("First chat")
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.fillMaxWidth().background(Color.White).testTag("bar")) {
                    WorkspaceDetailTopBar(
                        title = title.value,
                        titleTransitionKey = slot.value,
                        onBack = {},
                    )
                }
            }
        }
        val initial = pixels("bar")

        compose.runWithManualClock {
            compose.runOnIdle {
                slot.value = "slot-2"
                title.value = "Second chat"
            }
            advanceUntil("top bar snaps to Second chat") {
                compose.onAllNodesWithText("Second chat").fetchSemanticsNodes().isNotEmpty()
            }
            val immediate = pixels("bar")
            compose.mainClock.advanceTimeBy(300)
            val settled = pixels("bar")
            assertFalse(initial.samePixelsAs(settled))
            assertTrue(immediate.samePixelsAs(settled))
        }
    }

    @Test
    fun chatListRowTitleAnimatesOnLiveUpdateAndSettlesAtZeroScale() {
        val uiState = mutableStateOf(titleListState(title = null))
        compose.setContent {
            OkouTheme(false) {
                val listState = rememberLazyListState()
                val undoReturnFocus = remember { DirectoryReturnFocus() }
                ChatListScreen(
                    state = uiState.value,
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
                    listState = listState,
                    undoReturnFocus = undoReturnFocus,
                    newChat = {},
                    selectFilter = {},
                    selectedChatId = null,
                    wide = false,
                    newChatEnabled = true,
                    chatActionsEnabled = true,
                    cachedRowsOpen = false,
                    startupPending = false,
                    startupRecovery = null,
                    feedback = {},
                )
            }
        }
        val rowTag = "chat_$TITLE_CHAT_A"
        compose.onNodeWithTag(rowTag).assertIsDisplayed().assertTextContains("New chat")
        val initial = pixels(rowTag)

        compose.runWithManualClock {
            val updated = hasTestTag(rowTag) and hasText("Build status")
            compose.runOnIdle { uiState.value = titleListState(title = "Build status") }
            advanceUntil("chat row switches to Build status") {
                compose.onAllNodes(updated).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(rowTag).assertIsDisplayed().assertTextContains("Build status")
            compose.onNode(hasTestTag(rowTag) and hasText("New chat")).assertDoesNotExist()

            val frames = sampleFrames(rowTag)
            compose.mainClock.advanceTimeBy(300)
            val settled = pixels(rowTag)
            assertFalse(initial.samePixelsAs(settled))
            assertTrue(
                "Expected animated intermediate list-row title frames",
                frames.any { !it.samePixelsAs(initial) && !it.samePixelsAs(settled) },
            )

            val renamed = hasTestTag(rowTag) and hasText("Renamed chat")
            compose.runOnIdle {
                scale.floatValue = 0f
                uiState.value = titleListState(title = "Renamed chat")
            }
            advanceUntil("chat row settles Renamed chat at zero scale") {
                compose.onAllNodes(renamed).fetchSemanticsNodes().isNotEmpty()
            }
            val immediate = pixels(rowTag)
            compose.mainClock.advanceTimeBy(300)
            val reducedSettled = pixels(rowTag)
            assertFalse(settled.samePixelsAs(reducedSettled))
            assertTrue(immediate.samePixelsAs(reducedSettled))
        }
    }

    @Test
    fun shareChromeKeepsChildMountedWhenConversationBecomesEligible() {
        val conversationId = mutableStateOf<String?>(null)
        val slotKey = mutableStateOf("slot-1")
        val sharing = mutableStateOf(false)
        var activeToken: Any? = null
        compose.setContent {
            OkouTheme(false) {
                Box(Modifier.size(240.dp, 64.dp).background(Color.White).testTag("chrome")) {
                    ConversationShareChrome(
                        conversationId = conversationId.value,
                        sharing = sharing.value,
                        alignment = Alignment.TopStart,
                        transitionKey = slotKey.value,
                    ) { active ->
                        val token = remember { Any() }
                        if (!active) SideEffect { activeToken = token }
                        Box(
                            Modifier.size(240.dp, 64.dp)
                                .background(if (active) Color.Blue else Color.Red)
                                .testTag(if (active) "share actions" else "chat actions"),
                        )
                    }
                }
            }
        }
        val beforePromotion = checkNotNull(compose.runOnIdle { activeToken })
        compose.runOnIdle { conversationId.value = TITLE_CHAT_A }
        val afterPromotion = checkNotNull(compose.runOnIdle { activeToken })
        assertSame(beforePromotion, afterPromotion)

        compose.runWithManualClock {
            compose.runOnIdle { sharing.value = true }
            val blended = transitionFrame("chrome") { it.blue in 0.05f..0.95f }.center()
            assertTrue("Expected blended share frame, saw $blended", blended.red > blended.green)

            compose.runOnIdle {
                slotKey.value = "slot-2"
                conversationId.value = "22222222-2222-4222-8222-222222222222"
                sharing.value = false
            }
            advanceUntil("share chrome resets on conversation switch") {
                compose.onAllNodesWithTag("chat actions").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(Color.Red, pixels("chrome").center())
        }
    }

    private val viewportModifier =
        Modifier.size(320.dp, 240.dp).background(Color.White).testTag("motion viewport")

    @Composable
    private fun BooleanNavDisplay(
        detail: Boolean,
        modifier: Modifier = Modifier,
        enabled: Boolean = true,
        onTransition: () -> Unit = {},
        content: @Composable (Boolean) -> Unit,
    ) =
        OkouNavDisplay(
            backStack = if (detail) listOf(false, true) else listOf(false),
            modifier = modifier,
            enabled = enabled,
            transition = { _, to, _ ->
                onTransition()
                WorkspacePageTransition(
                    if (to) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
                )
            },
            content = content,
        )

    @Composable
    private fun MarkerDot(color: Color) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.size(12.dp).background(color))
        }
    }

    @Composable
    private fun PageToggle(tag: String, onClick: () -> Unit) =
        Box(Modifier.size(48.dp).testTag(tag).clickable(onClick = onClick))

    private fun render(direction: LayoutDirection = LayoutDirection.Ltr) = compose.setContent {
        val detail = page.value
        MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
            CompositionLocalProvider(LocalLayoutDirection provides direction) {
                Column {
                    BooleanNavDisplay(
                        detail,
                        modifier = viewportModifier,
                        enabled = hostEnabled.value,
                    ) {
                        Page(it)
                    }
                    PageToggle("change page") { page.value = !detail }
                }
            }
        }
    }

    @Composable
    private fun Page(detail: Boolean) {
        val interactive = LocalDestinationInteractive.current
        SideEffect { if (interactive) activeDetail = detail }
        MarkerDot(color = if (detail) Color.Blue else Color.Red)
    }

    private fun withRenderedMotion(
        direction: LayoutDirection = LayoutDirection.Ltr,
        block: (Marker) -> Unit,
    ) {
        render(direction)
        val settled = checkNotNull(marker(detail = false))
        compose.runWithManualClock { block(settled) }
    }

    private fun text(value: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(value, useUnmergedTree = useUnmergedTree)

    private fun pumpFrames(count: Int) =
        repeat(count) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }

    private fun assertSettled(detail: Boolean, expected: Marker) {
        assertEquals(expected, marker(detail = detail))
        assertNull(marker(detail = !detail))
    }

    private fun assertUnderlayShifted(settledCenter: Float, left: Boolean, label: String) {
        val sample = markerInMotion(detail = false, settledCenter, expectDimmed = true)
        assertTrue(
            "Expected $label to parallax ${if (left) "left" else "right"} of $settledCenter, saw $sample",
            if (left) sample.center < settledCenter else sample.center > settledCenter,
        )
    }

    private fun assertOpaqueRightOf(center: Float, label: String) {
        val sample = markerInMotion(detail = true, center, expectDimmed = false)
        assertTrue(
            "Expected $label right of $center, saw $sample",
            sample.center > center && sample.strength > 0.98f,
        )
    }

    private fun resumeMotionAndCheck(detail: Boolean, center: Float, update: () -> Unit) {
        compose.runOnIdle(update)
        compose.waitForIdle()
        pumpFrames(1)
        assertEquals(Marker(center, 1f), marker(detail))
    }

    private fun navigate(toDetail: Boolean) {
        compose.onNodeWithTag("change page").performClick()
        repeat(6) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (activeDetail == toDetail) return
        }
        error("Expected detail=$toDetail, requested=${page.value}, active=$activeDetail")
    }

    private data class Marker(val center: Float, val strength: Float)

    private fun markerInMotion(
        detail: Boolean,
        settledCenter: Float,
        expectDimmed: Boolean,
    ): Marker {
        var last: Marker? = null
        repeat(16) {
            val sample = marker(detail)
            val strengthMatches = !expectDimmed || (sample != null && sample.strength < 0.99f)
            if (sample != null && sample.center != settledCenter && strengthMatches) return sample
            last = sample
            compose.mainClock.advanceTimeByFrame()
        }
        error("No intermediate frame for detail=$detail, settled center=$settledCenter, last=$last")
    }

    private fun marker(detail: Boolean): Marker? {
        val frame = compose.onNodeWithTag("motion viewport").captureToImage().toPixelMap()
        val samples =
            (0 until frame.width).mapNotNull { x ->
                val pixel = frame[x, frame.height / 2]
                val strength = (if (detail) pixel.blue else pixel.red) - pixel.green
                (x to strength).takeIf { strength > 0.05f }
            }
        return if (samples.isEmpty()) null
        else Marker(samples.map { it.first }.average().toFloat(), samples.maxOf { it.second })
    }

    private fun sampleFrames(tag: String) = buildList {
        repeat(14) {
            compose.mainClock.advanceTimeByFrame()
            add(pixels(tag))
        }
    }

    private fun titleListState(title: String?) =
        ChatListUiState(
            filter = ChatListFilter.Inbox,
            threads =
                listOf(
                    ConfirmedChat(
                        id = TITLE_CHAT_A,
                        projectId = null,
                        title = title,
                        createdAt = TITLE_TEST_DATE,
                        updatedAt = TITLE_TEST_DATE,
                        sortAt = TITLE_TEST_DATE,
                        pinnedAt = null,
                        archived = false,
                        renamedAt = null,
                        pinOrder = null,
                    ),
                ),
            confirmedAt = 100L,
            source = ChatListSource.Network,
        )

    private fun advanceUntil(description: String, maxFrames: Int = 6, ready: () -> Boolean) {
        repeat(maxFrames) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            if (ready()) return
        }
        error("Condition not reached within $maxFrames frames: $description")
    }

    private fun transitionFrame(tag: String, expected: (Color) -> Boolean): PixelMap {
        val samples = mutableListOf<Color>()
        repeat(12) {
            compose.mainClock.advanceTimeByFrame()
            val frame = pixels(tag)
            val color = frame.center()
            if (expected(color)) return frame
            samples.add(color)
        }
        error("No blended frame in the animation interval for $tag. Sampled $samples")
    }

    private fun pixels(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()

    private fun PixelMap.center(): Color = this[width / 2, height / 2]

    private fun PixelMap.samePixelsAs(other: PixelMap): Boolean {
        if (width != other.width || height != other.height) return false
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (this[x, y] != other[x, y]) return false
            }
        }
        return true
    }

    private fun PixelMap.diffSummary(other: PixelMap): String {
        if (width != other.width || height != other.height) {
            return "PixelMap size mismatch: ${width}x$height vs ${other.width}x${other.height}"
        }
        var diffs = 0
        var first = ""
        for (y in 0 until height) {
            for (x in 0 until width) {
                val a = this[x, y]
                val b = other[x, y]
                if (a != b) {
                    if (diffs == 0) first = " first@($x,$y) $a vs $b"
                    diffs++
                }
            }
        }
        return "Expected identical pixels, found $diffs differences.$first"
    }
}
