package ai.okou.android

import ai.okou.android.WorkspacePageDirection as Direction
import ai.okou.android.chat.*
import ai.okou.android.state.*
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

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
                        if (from.depth < to.depth) Direction.Push else Direction.Pop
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
            advanceAndExpect(32) { unmergedText("Sent email").assertExists() }
            unmergedText("Draft").assertDoesNotExist()
            advanceAndExpect(480) { unmergedText("Sent email").assertDoesNotExist() }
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
                    ) {
                        Text(if (it) "Child B" else "Child A")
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
            advanceAndExpect(48) { text("Outer Detail").assertExists() }
            assertMissing("Child A", "Child B")
            assertEquals(0, innerTransitions)
            advanceAndExpect(480) { text("Outer Detail").assertExists() }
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
                    if (entryShowing)
                        saved.Content("detail", retain = { keepSaved.value || page.value }) {
                            var value by rememberSaveable { mutableIntStateOf(0) }
                            Text("Count $value", Modifier.clickable { value++ })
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
            advanceAndExpect(48) { assertMissing("Count 1") }
            toggle.performClick()
            advanceAndExpect(480) { text("Count 1").assertExists() }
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
        var detail by mutableStateOf(false)
        var enabled by mutableStateOf(false)
        compose.setContent {
            BooleanNavDisplay(detail, modifier = Modifier.fillMaxSize(), enabled = enabled) {
                Text(if (it) "Detail" else "List")
            }
        }
        compose.runWithManualClock {
            onIdle { detail = true }
            advanceUntil("detail opens") { hasAny(hasText("Detail")) }
            nextFrameAndSettle()
            unmergedText("List").assertDoesNotExist()
            val settled = text("Detail").bounds().left
            updateAndSettle { enabled = true }
            nextFrameAndSettle()
            onIdle { detail = false }
            advanceUntil("list returns") { hasAny(hasText("List")) }
            advance(96)
            assertTrue(unmergedText("Detail").bounds().left > settled)
            advanceAndExpect(480) { unmergedText("Detail").assertDoesNotExist() }
            text("List").assertIsDisplayed()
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
                                layout(placeable.width, placeable.height) { placeable.place(0, 0) }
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
            advanceAndExpect(32) { workflows.assertIsSelected() }
            assertTrue(pixels("viewport").center().green in 0.02f..0.4f)
            val initialMeasurements = compose.runOnIdle { measurements }
            advance(48)
            pixels("viewport")
            assertEquals(initialMeasurements, compose.runOnIdle { measurements })
            assertEquals(fieldBounds, field.bounds())
            field.performTextReplacement("release")
            advanceAndExpect(32) { assertEquals(Color.Red, pixels("viewport").center()) }
            val artifacts = tag("search_type_Artifacts")
            compose.runOnIdle {
                motion.scaleFactor = 0f
                search.selectType(WorkspaceSearchType.Artifacts)
                // The held clock does not deliver a write made outside of composition by itself.
                Snapshot.sendApplyNotifications()
            }
            advanceAndExpect(32) { artifacts.assertIsSelected() }
            assertEquals(Color.Blue, pixels("viewport").center())
        }
    }

    @Test
    fun topBarTitleCrossfadesSameConversationAndSettlesAtZeroScale() {
        val title = mutableStateOf("New chat")
        val slot = mutableStateOf("slot-1")
        compose.setOkouContent {
            Box(Modifier.fillMaxWidth().background(Color.White).testTag("bar")) {
                WorkspaceDetailTopBar(
                    title = title.value,
                    titleTransitionKey = slot.value,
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
            advanceAndSettle(64)
            val moving = bitmap("bar")
            advanceAndSettle(300)
            val settled = bitmap("bar")
            assertFalse(initial.sameAs(settled))
            assertFalse(moving.sameAs(initial))
            assertFalse(moving.sameAs(settled))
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
            val message = "Expected reversed top bar pixels to match settled"
            assertTrue(message, settled.sameAs(reversed))
            compose.runOnIdle {
                slot.value = "slot-2"
                title.value = "Second chat"
            }
            advanceUntil("top bar snaps to Second chat") { hasAny(hasText("Second chat")) }
            assertInstantBitmapChange("bar", settled)
            val second = bitmap("bar")
            compose.runOnIdle {
                motion.scaleFactor = 0f
                title.value = "Final title"
            }
            advanceUntil("top bar settles Final title at zero scale") {
                hasAny(hasText("Final title"))
            }
            assertInstantBitmapChange("bar", second)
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
            val diagnostic = "rowsShown flip on frame 2 should not recompose ChatListScreen"
            assertEquals(diagnostic, beforeConfirm + 1, headerCompositions)

            val initialTop = tag(rowTagA).bounds().top
            val chatA =
                testConfirmedChat(TITLE_CHAT_A, title = "First chat", sortAt = TITLE_TEST_DATE)
            val chatB =
                testConfirmedChat(TITLE_CHAT_B, "Inserted chat", sortAt = TITLE_TEST_DATE_NEWER)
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
                    add(tag(rowTagA).bounds().top)
                }
            }
            advance(300)
            val settledTop = tag(rowTagA).bounds().top
            val message = "Expected row A to shift down: $initialTop -> $settledTop"
            assertTrue(message, settledTop > initialTop)
            val reason =
                "Expected animated placement between $initialTop and $settledTop: $sampledTops"
            assertTrue(reason, sampledTops.any { it > initialTop && it < settledTop })
            updateAndSettle {
                uiState.value =
                    uiState.value.withUpdates(
                        threads = listOf(chatB, chatA.copy(title = "Renamed chat")),
                    )
            }
            advanceUntil("row semantics switch to the current title") {
                hasAny(hasTestTag(rowTagA) and hasText("Renamed chat"))
            }
            node(hasTestTag(rowTagA) and hasText("First chat")).assertDoesNotExist()
        }
    }

    @Test
    fun shareChromePreservesTheMountedChildAndOnlyCrossfadesWithinTheChat() {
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
                            .testTag(if (active) "share actions" else "chat actions")
                            .clickable {},
                    )
                }
            }
        }
        val beforePromotion = checkNotNull(compose.runOnIdle { activeToken })
        val actions = tag("chat actions")
        val bounds = actions.bounds()
        compose.runOnIdle { conversationId.value = TITLE_CHAT_A }
        assertSame(beforePromotion, checkNotNull(compose.runOnIdle { activeToken }))
        compose.runWithManualClock {
            compose.runOnIdle { sharing.value = true }
            val blended = transitionFrame("chrome") { it.blue in 0.05f..0.95f }.center()
            assertTrue("Expected blended share frame, saw $blended", blended.red > blended.green)
            actions.assertDoesNotExist()
            assertEquals(bounds, tag("share actions").bounds())
            compose.runOnIdle {
                slotKey.value = "slot-2"
                conversationId.value = "22222222-2222-4222-8222-222222222222"
                sharing.value = false
            }
            advanceUntil("share chrome resets on conversation switch") {
                hasAny(hasTestTag("chat actions"))
            }
            assertEquals(Color.Red, pixels("chrome").center())
            assertEquals(bounds, actions.bounds())
            tag("share actions").assertDoesNotExist()
            compose.runOnIdle {
                motion.scaleFactor = 0f
                sharing.value = true
            }
            advanceAndExpect(32) { assertEquals(Color.Blue, pixels("chrome").center()) }
            tag("share actions").assertExists()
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
                if (to) Direction.Push else Direction.Pop
            },
            content = content,
        )

    @Composable
    private fun PageToggle(tag: String, onClick: () -> Unit) =
        Box(Modifier.size(48.dp).testTag(tag).clickable(onClick = onClick))

    private fun pumpFrames(count: Int) = repeat(count) { nextFrameAndSettle() }

    private fun bitmap(tag: String): Bitmap = tag(tag).captureToImage().asAndroidBitmap()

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

    private fun pixels(tag: String): PixelMap = tag(tag).pixels()

    private fun PixelMap.center(): Color = this[width / 2, height / 2]
}
