package ai.okou.android

import ai.okou.android.artifacts.artifactPreviewTransition
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.WorkspaceSearchScreen
import ai.okou.android.chat.WorkspaceSearchType
import ai.okou.android.state.ChatSearchState
import ai.okou.android.state.rememberWorkspacePageState
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.layout.layout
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
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val TITLE_TEST_DATE = "2026-12-14T00:00:00.000Z"
private const val TITLE_TEST_DATE_NEWER = "2026-12-14T01:00:00.000Z"
private const val TITLE_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val TITLE_CHAT_B = "22222222-2222-4222-8222-222222222222"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class WorkspacePageMotionTest : ComposeRuleFixture {
    private val motion = TestMotionDurationScale()
    @get:Rule
    override val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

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
            advance(128)
            show(Page(0, "Batch"), Page(1, "Sent email"))
            text("Sent email").assertExists()
            show(Page(0, "Batch"))
            advance(32)
            unmergedText("Sent email").assertExists()
            unmergedText("Draft").assertDoesNotExist()
            advance(480)
            unmergedText("Sent email").assertDoesNotExist()
            val _ = text("Batch").assertExists()
        }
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
            advance(48)
            text("Outer Detail").assertExists()
            assertMissing("Child A", "Child B")
            assertEquals(0, innerTransitions)
            advance(480)
            text("Outer Detail").assertExists()
            assertEquals(0, innerTransitions)
        }
    }

    @Test
    fun retainedPageKeepsStateAcrossTransitionsAndClosedPageDiscardsStateOnDetach() {
        val page = mutableStateOf(true)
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
        val toggle = tag("toggle")
        fun roundTrip() =
            repeat(2) {
                toggle.performClick()
                advanceAndSettle(480)
            }
        text("Count 0").performClick()
        compose.runWithManualClock {
            // Reversible navigation retains saved state across mid-flight and settled return.
            toggle.performClick()
            advance(48)
            assertMissing("Count 1")
            toggle.performClick()
            advance(480)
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
        val detail = mutableStateOf(false)
        val hostEnabled = mutableStateOf(false)
        var activeDetail = false
        compose.setContent {
            MaterialTheme(colorScheme = lightColorScheme(background = Color.White)) {
                Column {
                    BooleanNavDisplay(
                        detail.value,
                        modifier =
                            Modifier.size(320.dp, 240.dp)
                                .background(Color.White)
                                .testTag("motion viewport"),
                        enabled = hostEnabled.value,
                    ) { isDetail ->
                        val interactive = LocalDestinationInteractive.current
                        SideEffect { if (interactive) activeDetail = isDetail }
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Box(
                                Modifier.size(12.dp)
                                    .background(if (isDetail) Color.Blue else Color.Red),
                            )
                        }
                    }
                    PageToggle("change page") { detail.value = !detail.value }
                }
            }
        }
        val settled = checkNotNull(marker(detail = false))
        fun navigate(toDetail: Boolean) {
            tag("change page").performClick()
            advanceUntil("detail=$toDetail, requested=${detail.value}") {
                compose.runOnIdle { activeDetail == toDetail }
            }
        }
        fun assertSettled(isDetail: Boolean) {
            assertEquals(Marker(settled.center, 1f), marker(detail = isDetail))
            assertNull(marker(detail = !isDetail))
        }
        compose.runWithManualClock {
            navigate(toDetail = true)
            advanceFrame()
            assertSettled(isDetail = true)

            updateAndSettle { hostEnabled.value = true }
            pumpFrames(1)
            assertEquals(Marker(settled.center, 1f), marker(detail = true))
            navigate(toDetail = false)
            var sample: Marker? = null
            repeat(16) {
                if (sample == null) {
                    val current = marker(detail = true)
                    if (current != null && current.center != settled.center) sample = current
                    else advanceFrame()
                }
            }
            val moving = checkNotNull(sample) { "No intermediate frame for pop exiting detail" }
            assertTrue(
                "Expected pop opaque exiting detail right of ${settled.center}, saw $moving",
                moving.center > settled.center && moving.strength > 0.98f,
            )
            advance(480)
            assertSettled(isDetail = false)
        }
    }

    @Test
    fun aPreviewRisesOverItsSourceAndAnInterruptedOneLeavesDownward() {
        val preview = mutableStateOf(false)
        compose.setOkouContent {
            OkouNavDisplay(
                backStack = if (preview.value) listOf(false, true) else listOf(false),
                modifier = Modifier.size(240.dp).testTag("viewport"),
                transition = { _, opening, _ ->
                    artifactPreviewTransition(
                        if (opening) WorkspacePageDirection.Push else WorkspacePageDirection.Pop,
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
        compose.runWithManualClock {
            assertEquals(Color.Red, pixels("viewport").center())
            compose.runOnIdle { preview.value = true }
            // The page covers the middle on its way up, while its source still shows above it.
            val opening = transitionFrame("viewport") { it.blue > 0.95f }
            assertEquals(0f, opening[opening.width / 2, 0].blue)
            assertEquals(Color.Blue, opening[0, opening.height - 1])
            assertEquals(Color.Blue, opening[opening.width - 1, opening.height - 1])
            tag("source").assertDoesNotExist()
            compose.runOnIdle { preview.value = false }
            advanceFrame()
            tag("viewer").assertDoesNotExist()
            advance(48)
            val leaving = pixels("viewport")
            assertEquals(0f, leaving[leaving.width / 2, 0].blue)
            assertEquals(Color.Blue, leaving[leaving.width / 2, leaving.height - 1])
            advance(480)
            assertEquals(Color.Red, pixels("viewport").center())
        }
    }

    @Test
    fun shareChromeCrossfadesOnlyItsPixelsAndSettlesAtZeroScale() {
        val sharing = mutableStateOf(false)
        compose.setOkouContent {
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
        val actions = tag("chat actions")
        val bounds = actions.bounds()
        compose.runWithManualClock {
            compose.runOnIdle { sharing.value = true }
            val blended = transitionFrame("viewport") { it.blue in 0.05f..0.95f }.center()
            assertTrue(blended.red > blended.green)
            actions.assertDoesNotExist()
            assertEquals(bounds, tag("share actions").bounds())
            compose.runOnIdle {
                motion.scaleFactor = 0f
                sharing.value = false
            }
            advance(32)
            assertEquals(Color.Red, pixels("viewport").center())
            assertEquals(bounds, actions.bounds())
            tag("share actions").assertDoesNotExist()
        }
    }

    @Test
    fun searchOnlyFadesCategoryResultsAndTypingSettlesThemWithoutRelayout() {
        val search = ChatSearchState(type = WorkspaceSearchType.Artifacts)
        var measurements = 0
        compose.setOkouContent {
            Box(Modifier.fillMaxSize().background(Color.White).testTag("viewport")) {
                WorkspaceSearchScreen(
                    ChatListUiState(confirmedAt = 1),
                    search,
                    onOpen = {},
                    artifactsTab = { _, _ -> Box(Modifier.fillMaxSize().background(Color.Blue)) },
                    workflowsTab = { _, _ ->
                        LazyColumn(
                            Modifier.fillMaxSize().background(Color.Red).layout { child, constraints
                                ->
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
        val field = tag("chat_search_query")
        val fieldBounds = field.bounds()
        val workflows = tag("search_type_Workflows").performScrollTo()
        compose.runWithManualClock {
            workflows.performClick()
            advance(32)
            workflows.assertIsSelected()
            assertTrue(pixels("viewport").center().green in 0.02f..0.4f)
            val initialMeasurements = compose.runOnIdle { measurements }
            advance(48)
            pixels("viewport")
            assertEquals(initialMeasurements, compose.runOnIdle { measurements })
            assertEquals(fieldBounds, field.bounds())
            field.performTextReplacement("release")
            advance(32)
            assertEquals(Color.Red, pixels("viewport").center())
            val artifacts = tag("search_type_Artifacts")
            compose.runOnIdle {
                motion.scaleFactor = 0f
                search.selectType(WorkspaceSearchType.Artifacts)
                // The held clock does not deliver a write made outside of composition by itself.
                Snapshot.sendApplyNotifications()
            }
            advance(32)
            artifacts.assertIsSelected()
            assertEquals(Color.Blue, pixels("viewport").center())
        }
    }

    @Test
    fun topBarTitleCrossfadesSameConversationAndSettlesAtZeroScale() {
        val title = mutableStateOf("New chat")
        compose.setOkouContent {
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
        val start = text("New chat").bounds().left
        assertEquals(64.dp, start)
        val initial = bitmap("bar")
        compose.runWithManualClock {
            compose.runOnIdle { title.value = "Release notes" }
            advanceUntil("top bar switches to Release notes") { hasAny(hasText("Release notes")) }
            assertMissing("New chat")
            text("Release notes")
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
            val frames = sampleBitmaps("bar")
            advance(300)
            val settled = bitmap("bar")
            assertFalse(initial.sameAs(settled))
            assertTrue(
                "Expected animated intermediate title frames",
                frames.any { !it.sameAs(initial) && !it.sameAs(settled) },
            )
            assertEquals(start, text("Release notes").bounds().left)
            compose.runOnIdle { title.value = "Draft title" }
            advanceUntil("top bar switches to Draft title") { hasAny(hasText("Draft title")) }
            advanceAndSettle(48)
            compose.runOnIdle { title.value = "Release notes" }
            advanceUntil("top bar reverses to Release notes") { hasAny(hasText("Release notes")) }
            assertMissing("Draft title")
            assertDisplayed("Release notes")
            // Reversing mid-exit uses Compose's default spring, which settles past 350ms.
            advanceAndSettle(600)
            nextFrameAndSettle()
            val reversed = bitmap("bar")
            assertTrue(
                "Expected reversed top bar pixels to match settled",
                settled.sameAs(reversed),
            )
            compose.runOnIdle {
                motion.scaleFactor = 0f
                title.value = "Final title"
            }
            advanceUntil("top bar settles Final title at zero scale") {
                hasAny(hasText("Final title"))
            }
            assertInstantBitmapChange("bar", settled)
        }
    }

    @Test
    fun topBarTitleSnapsWhenConversationSlotKeyChanges() {
        val slot = mutableStateOf("slot-1")
        val title = mutableStateOf("First chat")
        compose.setOkouContent {
            Box(Modifier.fillMaxWidth().background(Color.White).testTag("bar")) {
                WorkspaceDetailTopBar(
                    title = title.value,
                    titleTransitionKey = slot.value,
                    onBack = {},
                )
            }
        }
        val initial = bitmap("bar")
        compose.runWithManualClock {
            compose.runOnIdle {
                slot.value = "slot-2"
                title.value = "Second chat"
            }
            advanceUntil("top bar snaps to Second chat") { hasAny(hasText("Second chat")) }
            assertInstantBitmapChange("bar", initial)
        }
    }

    @Test
    fun chatListRowTitleAnimatesOnLiveUpdateAndSettlesAtZeroScale() {
        val uiState = mutableStateOf(titleListState(title = null))
        compose.setOkouContent { TestChatListScreen(state = uiState.value) }
        val rowTag = "chat_$TITLE_CHAT_A"
        tag(rowTag).assertIsDisplayed().assertTextContains("New chat")
        val initial = bitmap(rowTag)
        compose.runWithManualClock {
            val updated = hasTestTag(rowTag) and hasText("Build status")
            compose.runOnIdle { uiState.value = titleListState(title = "Build status") }
            advanceUntil("chat row switches to Build status") { hasAny(updated) }
            tag(rowTag).assertIsDisplayed().assertTextContains("Build status")
            node(hasTestTag(rowTag) and hasText("New chat")).assertDoesNotExist()
            val frames = sampleBitmaps(rowTag)
            advance(300)
            val settled = bitmap(rowTag)
            assertFalse(initial.sameAs(settled))
            assertTrue(
                "Expected animated intermediate list-row title frames",
                frames.any { !it.sameAs(initial) && !it.sameAs(settled) },
            )
            val renamed = hasTestTag(rowTag) and hasText("Renamed chat")
            compose.runOnIdle {
                motion.scaleFactor = 0f
                uiState.value = titleListState(title = "Renamed chat")
            }
            advanceUntil("chat row settles Renamed chat at zero scale") { hasAny(renamed) }
            assertInstantBitmapChange(rowTag, settled)
        }
    }

    @Test
    fun chatListInitialConfirmedLoadSkipsFrameTwoRecompositionAndAnimatesFirstRowInsertion() {
        val uiState = mutableStateOf(ChatListUiState(source = ChatListSource.Network))
        var headerCompositions = 0
        compose.setOkouContent {
            TestChatListScreen(
                state = uiState.value,
                startupRecovery = { SideEffect { headerCompositions++ } },
            )
        }
        val rowTagA = "chat_$TITLE_CHAT_A"
        compose.runWithManualClock {
            val beforeConfirm = headerCompositions
            updateAndSettle { uiState.value = titleListState(title = "First chat") }
            advanceUntil("initial confirmed chat appears") { hasAny(hasTestTag(rowTagA)) }
            pumpFrames(3)
            assertEquals(
                "rowsShown flip on frame 2 should not recompose ChatListScreen",
                beforeConfirm + 1,
                headerCompositions,
            )

            val initialTop = tag(rowTagA).getUnclippedBoundsInRoot().top
            val chatA =
                testConfirmedChat(TITLE_CHAT_A, title = "First chat", sortAt = TITLE_TEST_DATE)
            val chatB =
                testConfirmedChat(
                    TITLE_CHAT_B,
                    title = "Inserted chat",
                    sortAt = TITLE_TEST_DATE_NEWER,
                )
            updateAndSettle {
                uiState.value =
                    ChatListUiState(
                        threads = listOf(chatB, chatA),
                        confirmedAt = 100L,
                        source = ChatListSource.Network,
                    )
            }
            val sampledTops = buildList {
                repeat(12) {
                    advanceFrame()
                    add(tag(rowTagA).getUnclippedBoundsInRoot().top)
                }
            }
            advance(300)
            val settledTop = tag(rowTagA).getUnclippedBoundsInRoot().top
            assertTrue(
                "Expected row A to shift down: $initialTop -> $settledTop",
                settledTop > initialTop,
            )
            assertTrue(
                "Expected animated placement between $initialTop and $settledTop: $sampledTops",
                sampledTops.any { it > initialTop && it < settledTop },
            )
        }
    }

    @Test
    fun shareChromeKeepsChildMountedWhenConversationBecomesEligible() {
        val conversationId = mutableStateOf<String?>(null)
        val slotKey = mutableStateOf("slot-1")
        val sharing = mutableStateOf(false)
        var activeToken: Any? = null
        compose.setOkouContent {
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
                hasAny(hasTestTag("chat actions"))
            }
            assertEquals(Color.Red, pixels("chrome").center())
        }
    }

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
    private fun PageToggle(tag: String, onClick: () -> Unit) =
        Box(Modifier.size(48.dp).testTag(tag).clickable(onClick = onClick))

    private fun pumpFrames(count: Int) =
        repeat(count) {
            nextFrameAndSettle()
        }

    private data class Marker(val center: Float, val strength: Float)

    private fun marker(detail: Boolean): Marker? {
        val frame = pixels("motion viewport")
        val samples =
            (0 until frame.width).mapNotNull { x ->
                val pixel = frame[x, frame.height / 2]
                val strength = (if (detail) pixel.blue else pixel.red) - pixel.green
                (x to strength).takeIf { strength > 0.05f }
            }
        return if (samples.isEmpty()) null
        else Marker(samples.map { it.first }.average().toFloat(), samples.maxOf { it.second })
    }

    private fun bitmap(tag: String): Bitmap = tag(tag).captureToImage().asAndroidBitmap()

    private fun sampleBitmaps(tag: String) = buildList {
        repeat(14) {
            advanceFrame()
            add(bitmap(tag))
        }
    }

    private fun assertInstantBitmapChange(tag: String, before: Bitmap) {
        val immediate = bitmap(tag)
        advance(300)
        val settled = bitmap(tag)
        assertFalse(before.sameAs(settled))
        assertTrue(immediate.sameAs(settled))
    }

    private fun titleListState(title: String?) =
        ChatListUiState(
            threads =
                listOf(testConfirmedChat(TITLE_CHAT_A, title = title, sortAt = TITLE_TEST_DATE)),
            confirmedAt = 100L,
            source = ChatListSource.Network,
        )

    private fun advanceUntil(description: String, maxFrames: Int = 6, ready: () -> Boolean) {
        repeat(maxFrames) {
            nextFrameAndSettle()
            if (ready()) return
        }
        error("Condition not reached within $maxFrames frames: $description")
    }

    private fun transitionFrame(tag: String, expected: (Color) -> Boolean): PixelMap {
        val samples = mutableListOf<Color>()
        repeat(24) {
            advanceFrame()
            val frame = pixels(tag)
            val color = frame.center()
            if (expected(color)) return frame
            samples.add(color)
        }
        error("No blended frame in the animation interval for $tag. Sampled $samples")
    }

    private fun pixels(tag: String): PixelMap = tag(tag).captureToImage().toPixelMap()

    private fun PixelMap.center(): Color = this[width / 2, height / 2]
}
