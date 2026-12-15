package ai.okou.android

import ai.okou.android.api.generated.DefaultModelPreference
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatModelPickerState
import ai.okou.android.chat.ComposerEntry
import ai.okou.android.chat.ComposerJournal
import ai.okou.android.chat.ComposerState
import ai.okou.android.chat.ComposerTarget
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConversationShareChrome
import ai.okou.android.chat.DraftModelSelection
import ai.okou.android.settings.DefaultModelChoice
import ai.okou.android.settings.DefaultModelOptions
import ai.okou.android.settings.DefaultModelRecord
import ai.okou.android.settings.DefaultModelState
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTestConfig
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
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
internal class ChatTitleMotionTest {
    private val scale = mutableFloatStateOf(1f)
    private val motion =
        object : MotionDurationScale {
            override val scaleFactor: Float
                get() = scale.floatValue
        }
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(ComposeUiTestConfig(motion))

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

        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { title.value = "Release notes" }
            advanceUntil("top bar switches to Release notes") {
                compose.onAllNodesWithText("Release notes").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("New chat").assertDoesNotExist()
            compose
                .onNodeWithText("Release notes")
                .assertIsDisplayed()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))

            val frames = buildList {
                repeat(14) {
                    compose.mainClock.advanceTimeByFrame()
                    add(pixels("bar"))
                }
            }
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
        } finally {
            compose.mainClock.autoAdvance = true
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

        compose.mainClock.autoAdvance = false
        try {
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun chatListRowTitleAnimatesOnLiveUpdateAndSettlesAtZeroScale() {
        val uiState = mutableStateOf(listState(title = null))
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
                    showInbox = {},
                    selectedChatId = null,
                    wide = false,
                    newChatEnabled = true,
                    chatActionsEnabled = true,
                    cachedRowsOpen = false,
                    startupSyncPending = false,
                    startupPending = false,
                    startupRecovery = null,
                    feedback = {},
                )
            }
        }
        val rowTag = "chat_$TITLE_CHAT_A"
        compose.onNodeWithTag(rowTag).assertIsDisplayed().assertTextContains("New chat")
        val initial = pixels(rowTag)

        compose.mainClock.autoAdvance = false
        try {
            val updated = hasTestTag(rowTag) and hasText("Build status")
            compose.runOnIdle { uiState.value = listState(title = "Build status") }
            advanceUntil("chat row switches to Build status") {
                compose.onAllNodes(updated).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(rowTag).assertIsDisplayed().assertTextContains("Build status")
            compose.onNode(hasTestTag(rowTag) and hasText("New chat")).assertDoesNotExist()

            val frames = buildList {
                repeat(14) {
                    compose.mainClock.advanceTimeByFrame()
                    add(pixels(rowTag))
                }
            }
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
                uiState.value = listState(title = "Renamed chat")
            }
            advanceUntil("chat row settles Renamed chat at zero scale") {
                compose.onAllNodes(renamed).fetchSemanticsNodes().isNotEmpty()
            }
            val immediate = pixels(rowTag)
            compose.mainClock.advanceTimeBy(300)
            val reducedSettled = pixels(rowTag)
            assertFalse(settled.samePixelsAs(reducedSettled))
            assertTrue(immediate.samePixelsAs(reducedSettled))
        } finally {
            compose.mainClock.autoAdvance = true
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

        compose.mainClock.autoAdvance = false
        try {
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
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun acceptedChatRetainsSubmittedModelDisabledUntilListArrives() {
        val target = ComposerTarget()
        val options =
            DefaultModelOptions(
                listOf(
                    DefaultModelChoice(
                        id = "gpt-test",
                        label = "GPT 5.6 Sol",
                        canSelect = true,
                        efforts = emptyList(),
                        defaultEffort = null,
                        fastMultiplier = null,
                    ),
                ),
            )
        val knownDefaults =
            DefaultModelState(
                record =
                    DefaultModelRecord(
                        confirmed = DefaultModelPreference("gpt-test", null, emptyMap()),
                        lastRefreshMillis = 1L,
                        confirmedLabel = "GPT 5.6 Sol",
                    ),
                options = options,
            )

        val overrideState =
            ComposerState(
                journal =
                    ComposerJournal(
                        format = 5,
                        entries =
                            mapOf(
                                target.key to
                                    ComposerEntry(
                                        createdThreadId = TITLE_CHAT_A,
                                        createdModel = DraftModelSelection(null),
                                    ),
                            ),
                        newChatModel = null,
                    ),
            )
        assertFalse(overrideState.usesDraftModel(target))
        assertFalse(overrideState.canEditDraftModel(target))
        assertTrue(overrideState.displaysDraftModel(target))
        assertEquals(DraftModelSelection(null), overrideState.draftModel(target))
        val overridePicker =
            ChatModelPickerState(
                defaults = knownDefaults,
                conversation = null,
                draft = overrideState.draftModel(target),
                draftReady = overrideState.displaysDraftModel(target),
                draftEditable = overrideState.canEditDraftModel(target),
            )
        assertTrue(overridePicker.selectionKnown)
        assertNull(overridePicker.selectedId)
        assertFalse(overridePicker.enabled)

        val inheritedState =
            ComposerState(
                journal =
                    ComposerJournal(
                        format = 5,
                        entries =
                            mapOf(target.key to ComposerEntry(createdThreadId = TITLE_CHAT_A)),
                        newChatModel = null,
                    ),
            )
        assertTrue(inheritedState.displaysDraftModel(target))
        assertNull(inheritedState.draftModel(target))
        val inheritedPicker =
            ChatModelPickerState(
                defaults = knownDefaults,
                conversation = null,
                draft = inheritedState.draftModel(target),
                draftReady = inheritedState.displaysDraftModel(target),
                draftEditable = inheritedState.canEditDraftModel(target),
            )
        assertTrue(inheritedPicker.selectionKnown)
        assertEquals("gpt-test", inheritedPicker.selectedId)
        assertEquals("GPT 5.6 Sol", inheritedPicker.choice?.label)
        assertFalse(inheritedPicker.enabled)

        val unknownPicker =
            ChatModelPickerState(
                defaults = DefaultModelState(record = null, options = options),
                conversation = null,
                draft = inheritedState.draftModel(target),
                draftReady = inheritedState.displaysDraftModel(target),
                draftEditable = inheritedState.canEditDraftModel(target),
            )
        assertFalse(unknownPicker.selectionKnown)
        assertFalse(unknownPicker.enabled)
    }

    private fun listState(title: String?) =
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
