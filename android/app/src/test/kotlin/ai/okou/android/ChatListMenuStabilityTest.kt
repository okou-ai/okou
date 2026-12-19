package ai.okou.android

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.chat.ChatCacheStore
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListModel
import ai.okou.android.chat.ChatListScreen
import ai.okou.android.chat.ChatListSource
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatPinOrderLock
import ai.okou.android.chat.ChatReadPhase
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.updates.UpdateToolbarAction
import android.view.KeyEvent as AndroidKeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipe
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

internal const val MENU_TEST_DATE = "2026-12-06T00:00:00.000Z"
internal const val MENU_CHAT_A = "11111111-1111-4111-8111-111111111111"
internal const val MENU_CHAT_B = "22222222-2222-4222-8222-222222222222"
internal const val MENU_CHAT_C = "44444444-4444-4444-8444-444444444444"
internal const val MENU_PROJECT = "33333333-3333-4333-8333-333333333333"
internal const val NEW_IN_PROJECT = "New chat in this Project"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListArchiveSwipeTest : ChatListInteractionFixture() {
    @Test
    fun archiveSwipeSubmitsOnReleaseAndClosesOnlyTheOutgoingSlot() {
        val uiState =
            mutableStateOf(networkList(chat(MENU_CHAT_A, "Chat A"), chat(MENU_CHAT_B, "Chat B")))
        val requests = mutableListOf<Pair<String, ChatRowAction>>()
        setChatListContent(
            uiState,
            performRowAction = { id, action ->
                requests += id to action
                uiState.setArchived(id, true)
                true
            },
        )
        val outgoing = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        val original = neighbor.bounds().top
        compose.runWithManualClock {
            outgoing.swipeLeft()
            compose.mainClock.advanceTimeByFrame()
            assertEquals(listOf(MENU_CHAT_A to ChatRowAction.Archive), requests)
            assertEquals(original, neighbor.bounds().top)
            compose.mainClock.advanceTimeBy(96)
            val during = neighbor.bounds().top
            assertTrue(during < original)
            compose.mainClock.advanceTimeBy(200)
            assertTrue(neighbor.bounds().top < during)
            outgoing.assertDoesNotExist()
        }
    }

    @Test
    fun archivingTheBottomPinKeepsTheSeparatorAtFullHeight() =
        assertPinnedArchiveMotion(remainingPin = pin(title = "Remaining pin"))

    @Test
    fun archivingTheOnlyPinClosesTheSeparatorWithTheRow() =
        assertPinnedArchiveMotion(remainingPin = null)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun scrolledPinKeepsItsSeparatorWithTheEarlierPinOffscreen() =
        assertPinnedArchiveMotion(remainingPin = pin(title = "Earlier pin"), scrollToPin = true)

    private fun assertPinnedArchiveMotion(
        remainingPin: ConfirmedChat?,
        scrollToPin: Boolean = false,
    ) {
        val pinned = pin(MENU_CHAT_A, "Outgoing pin")
        val ordinary = chat(MENU_CHAT_B, "Ordinary chat")
        val following = if (scrollToPin) List(8) { chat("next-$it", "Next $it") } else emptyList()
        val uiState =
            mutableStateOf(networkList(listOfNotNull(remainingPin, pinned, ordinary) + following))
        setChatListContent(
            uiState,
            performRowAction = { id, action ->
                assertEquals(MENU_CHAT_A to ChatRowAction.Archive, id to action)
                uiState.setArchived(id, true)
                true
            },
        )
        val outgoing = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        if (scrollToPin) {
            val list = chatList().performScrollToIndex(2)
            assertEquals(list.bounds().top, outgoing.bounds().top)
        }
        val outgoingBounds = outgoing.bounds()
        val originalTop = neighbor.bounds().top
        assertTrue(originalTop > outgoingBounds.bottom)
        val expectedTop =
            if (remainingPin == null) outgoingBounds.top
            else originalTop - (outgoingBounds.bottom - outgoingBounds.top)

        val positions = swipeAndTrackNextRow()
        assertTrue(
            "Expected a visible transition: $positions",
            positions.any { it > expectedTop && it < originalTop },
        )
        assertSmoothClose(positions, expectedTop)
        outgoing.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun lastProjectChatBecomesAnAlignedActionWithoutMovingTheNextRow() {
        val child = chat(MENU_CHAT_A, "Draft", projectId = MENU_PROJECT)
        val destinations = mutableListOf<String?>()
        showProjectList(
            projectList(child, chat(MENU_CHAT_B, "Next")).copy(draftThreadIds = setOf(child.id)),
            fontScale = 2f,
            newChat = { destinations += it },
        )
        val original = boundsOf(MENU_CHAT_A)
        val title = text("Draft", useUnmergedTree = true).bounds()
        val positions = swipeAndTrackNextRow()
        assertTrue("Project handoff: $positions", positions.all { it == original.bottom })
        val replacement = projectActionNode().assertIsDisplayed()
        assertEquals(original, replacement.bounds())
        val label = projectActionNode(useUnmergedTree = true).bounds()
        assertEquals(title.left, label.left)
        assertEquals(title.top, label.top)
        replacement.swipeLeft()
        compose.runOnIdle {
            assertTrue("Swipe started a chat: $destinations", destinations.isEmpty())
        }
        replacement.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(MENU_PROJECT), destinations) }
    }

    @Test
    fun archivingTheLastOrdinaryChatClosesTheSeparatorAboveIt() {
        showProjectList(
            projectList(
                pin(projectId = MENU_PROJECT),
                chat(MENU_CHAT_A, "Ordinary", projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next"),
            ),
        )
        val pinRow = chatNode(MENU_CHAT_C)
        val target = pinRow.bounds().bottom
        val positions = swipeAndTrackNextRow {
            pinRow.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.mainClock.advanceTimeByFrame()
            text("Unpin chat").assertIsDisplayed()
        }
        assertSmoothClose(positions, target)
        text("Unpin chat").assertIsDisplayed()
    }

    @Test
    fun restoringTheLastArchivedMatchClosesItsProjectHeaderWithIt() {
        val destinations = mutableListOf<String?>()
        showProjectList(
            projectList(
                    chat(
                        MENU_CHAT_A,
                        "Archived child",
                        projectId = MENU_PROJECT,
                        archived = true,
                    ),
                    chat(MENU_CHAT_B, "Next", archived = true),
                )
                .copy(filter = ChatListFilter.Archived),
            expectedAction = ChatRowAction.Unarchive,
            newChat = { destinations += it },
        )
        val header = text("Research")
        val target = header.bounds().top
        val list = chatList()
        val headerTop = target - list.bounds().top
        val positions = swipeAndTrackNextRow {
            list.performTouchInput {
                val start = Offset(centerX, (headerTop + 4.dp).toPx())
                swipe(start, start + Offset(96.dp.toPx(), 0f), durationMillis = 48)
            }
            compose.runOnIdle {
                assertTrue("Departing header opened $destinations", destinations.isEmpty())
            }
            header.assertDoesNotExist()
        }
        assertSmoothClose(positions, target)
        header.assertDoesNotExist()
    }

    @Test
    fun reversingTheFirstRestoreKeepsTheArchivedProjectHeaderInPlace() =
        assertSwipeHandoff(archivedPair())

    @Test fun reversingTheFirstOfTwoPinsKeepsTheDividerInPlace() = assertSwipeHandoff(twoPins())

    @Test
    fun reversingAnOrdinaryChatBelowAPinKeepsTheDividerInPlace() =
        assertSwipeHandoff(
            projectList(
                pin("pin", projectId = MENU_PROJECT),
                chat(MENU_CHAT_C, "First", projectId = MENU_PROJECT),
                chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next"),
            ),
        )

    @Test
    fun returningPinAndDividerSettleTogetherAfterTheSecondSwipeStarts() =
        assertSwipeHandoff(twoPins(), framesBeforeRollback = 1)

    @Test
    fun returningChatSettlesWithoutABounceInAnOrdinaryList() =
        assertSwipeHandoff(
            projectList(
                chat(MENU_CHAT_C, "First"),
                chat(MENU_CHAT_A, "Second"),
                chat(MENU_CHAT_B, "Next"),
            ),
            framesBeforeRollback = 1,
        )

    @Test
    fun returningPinSettlesWhileAnotherChildLeavesAPopulatedProject() =
        assertSwipeHandoff(onePin(), framesBeforeRollback = 2)

    @Test
    fun dividerReturnsWithItsPinWhenTheSecondSwipeCommits() =
        // The only pin has already started closing the divider before the second release.
        assertSwipeHandoff(onePin(), expectReturn = true)

    private fun onePin() =
        projectList(
            pin(projectId = MENU_PROJECT),
            chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT),
            chat(MENU_CHAT_B, "Next", projectId = MENU_PROJECT),
        )

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningArchivedChatSettlesWithItsHeaderOffscreen() =
        assertSwipeHandoff(archivedPair(extraRows = 8), framesBeforeRollback = 1, clip = 12.dp)

    private fun archivedPair(extraRows: Int = 0) =
        projectList(
                chat(MENU_CHAT_C, "First", projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_B, "Next", archived = true),
                *Array(extraRows) { chat("next-$it", "Next $it", archived = true) },
            )
            .copy(filter = ChatListFilter.Archived)

    private fun twoPins() =
        projectList(pin(title = "First"), pin(MENU_CHAT_A, "Second"), chat(MENU_CHAT_B, "Next"))

    private fun assertSwipeHandoff(
        initial: ChatListUiState,
        framesBeforeRollback: Int = 0,
        clip: Dp = 0.dp,
        expectReturn: Boolean = framesBeforeRollback > 0,
    ) {
        val state = showProjectList(initial)
        if (clip > 0.dp) scrollFromChatTop(MENU_CHAT_C, clip)
        val first = chatNode(MENU_CHAT_C)
        val second = chatNode(MENU_CHAT_A)
        val original = first.bounds()
        val target = boundsOf(MENU_CHAT_B).top - (original.bottom - original.top)
        val positions =
            swipeAndTrackNextRow(first = MENU_CHAT_C, interruptAt = 5) { advance ->
                second.swipeLeft(durationMillis = 48)
                advance(framesBeforeRollback)
                compose.runOnIdle {
                    state.setArchived(MENU_CHAT_C, initial.filter == ChatListFilter.Archived)
                }
            }
        if (!expectReturn) assertSmoothClose(positions, target)
        else {
            assertEquals(target, positions.last())
            assertMonotonicReturn(positions) { assertTrue(it.first() < target) }
        }
        assertEquals(original, first.displayedBounds())
        second.assertDoesNotExist()
    }

    @Test
    fun syncedChatTakesTheProjectSlotDuringArchive() = assertIncomingChild(ChatListFilter.Inbox)

    @Test
    fun provisionalChatTakesTheProjectSlotDuringArchive() =
        assertIncomingChild(ChatListFilter.Inbox, provisional = true)

    @Test
    fun syncedChatTakesTheProjectSlotDuringRestore() = assertIncomingChild(ChatListFilter.Archived)

    private fun assertIncomingChild(filter: ChatListFilter, provisional: Boolean = false) {
        val archived = filter == ChatListFilter.Archived
        val pin = pin(MENU_CHAT_A, projectId = MENU_PROJECT, archived = archived)
        val incoming = chat(MENU_CHAT_C, "Incoming", projectId = MENU_PROJECT, archived = archived)
        val state =
            showProjectList(
                projectList(pin, chat(MENU_CHAT_B, "Next", archived = archived))
                    .copy(filter = filter),
            )
        val pinRow = chatNode(MENU_CHAT_A)
        val original = pinRow.bounds()
        val positions = swipeAndTrackNextRow {
            pinRow.assertDoesNotExist()
            state.update {
                if (provisional)
                    copy(acceptedNewChats = listOf(ProvisionalChat(incoming.id, MENU_PROJECT)))
                else copy(threads = threads + incoming)
            }
        }
        if (archived) {
            assertTrue("Header should close: $positions", positions.min() < original.bottom)
            assertTrue("Extra archived row: $positions", positions.max() <= original.bottom)
            assertEquals(original.bottom, positions.last())
        } else assertTrue("Incoming child: $positions", positions.all { it == original.bottom })
        assertEquals(original, chatNode(MENU_CHAT_C).displayedBounds())
        projectActionNode().assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListInterruptedSwipeTest : ChatListInteractionFixture() {
    @Test
    fun syncRemovingTheOtherChildLeavesOneProjectActionDuringArchive() =
        assertPinRemovedDuringArchive()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun syncRemovingTheClippedPinKeepsTheActionAtItsOffset() =
        assertPinRemovedDuringArchive(clip = MENU_CHAT_C)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun syncRemovingTheOffscreenPinKeepsTheNextChatVisible() =
        assertPinRemovedDuringArchive(clip = MENU_CHAT_A)

    private fun assertPinRemovedDuringArchive(clip: String? = null) {
        val state = showProjectPair(pin())
        if (clip != null) scrollFromChatTop(clip, 12.dp)
        val first = boundsOf(clip ?: MENU_CHAT_C)
        val positions = swipeAndTrackNextRow {
            chatNode(MENU_CHAT_A).assertDoesNotExist()
            state.update { copy(threads = threads.filterNot { it.id == MENU_CHAT_C }) }
        }
        val action = projectActionNode().displayedBounds()
        if (clip == MENU_CHAT_A) {
            // Only part of the outgoing child was still visible when sync removed the pin.
            assertTrue("Lost scroll anchor: $positions", positions.last() > listTop())
            assertTrue(positions.last() < first.bottom)
        } else assertEquals(first, action)
        assertEquals(action.bottom, positions.last())
        assertMonotonic("Empty Project: $positions", positions) { a, b -> a >= b }
    }

    @Test
    fun syncDeletingTheLastSwipedChatKeepsTheProjectActionInPlace() {
        val state = showProjectPair(pin())
        val original = boundsOf(MENU_CHAT_C)
        val positions =
            swipeBothThenSync(first = MENU_CHAT_C, second = MENU_CHAT_A) {
                state.updateThreads { rows -> rows.filterNot { it.id == MENU_CHAT_A } }
            }
        assertEquals(original, projectActionNode().displayedBounds())
        assertSmoothClose(positions, original.bottom)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun syncedChatReplacesTheClippedPinDuringOverlappingExits() {
        val state = showProjectPair(pin())
        scrollFromChatTop(MENU_CHAT_C, 12.dp)
        val original = boundsOf(MENU_CHAT_C)
        val incoming = chat("incoming", "Incoming", projectId = MENU_PROJECT)
        val positions =
            swipeBothThenSync(first = MENU_CHAT_A, second = MENU_CHAT_C) {
                state.updateThreads { it + incoming }
            }
        assertEquals(original, chatNode(incoming.id).displayedBounds())
        assertSmoothClose(positions, original.bottom)
        projectActionNode().assertDoesNotExist()
    }

    @Test
    fun syncAddingAChatAfterTheLastChildRollsBackKeepsTheEarlierExitSmooth() =
        assertEarlierExitSurvivesSyncAfterLastChildRollback(ChatListFilter.Inbox)

    @Test
    fun syncAddingAnArchivedChatAfterTheLastRestoreRollsBackKeepsTheEarlierExitSmooth() =
        assertEarlierExitSurvivesSyncAfterLastChildRollback(ChatListFilter.Archived)

    private fun assertEarlierExitSurvivesSyncAfterLastChildRollback(filter: ChatListFilter) {
        val archived = filter == ChatListFilter.Archived
        val state = showProjectPair(chat(MENU_CHAT_C, "First", archived = archived), filter)
        val first = chatNode(MENU_CHAT_C)
        val second = chatNode(MENU_CHAT_A)
        val originalNextTop = boundsOf(MENU_CHAT_B).top
        val incoming = chat("incoming", "Incoming", projectId = MENU_PROJECT, archived = archived)
        val firstSizesAfterSync = mutableListOf<Dp>()
        val nextTopsAfterSync = mutableListOf<Dp>()
        var synced = false
        swipeAndTrackNextRow(
            first = MENU_CHAT_C,
            interruptAt = 2,
            onFrame = {
                if (synced) {
                    visibleItem(MENU_CHAT_C)?.let { firstSizesAfterSync.add(it.size.toDp()) }
                    nextTopsAfterSync.add(boundsOf(MENU_CHAT_B).top)
                }
            },
        ) { advanceFrames ->
            second.swipeLeft(durationMillis = 16)
            advanceFrames(1)
            compose.runOnIdle { state.setArchived(MENU_CHAT_A, archived) }
            state.update { copy(threads = threads + incoming) }
            // Let the inserted row take its place before tracking the earlier exit's remaining
            // close.
            advanceFrames(1)
            synced = true
        }
        first.assertDoesNotExist()
        second.assertIsDisplayed()
        chatNode(incoming.id).assertIsDisplayed()
        assertTrue(
            "Expected earlier exit to keep shrinking after sync: $firstSizesAfterSync",
            firstSizesAfterSync.size >= 5,
        )
        assertMonotonic(
            "Earlier exit height jumped after sync: $firstSizesAfterSync",
            firstSizesAfterSync,
        ) { a, b ->
            a >= b && a - b <= 24.dp
        }
        assertTrue(
            "Expected earlier exit to land smoothly: $firstSizesAfterSync",
            firstSizesAfterSync.any { it > 0.dp && it <= 4.dp },
        )
        if (!archived) assertSmoothClose(nextTopsAfterSync, originalNextTop)
        else assertEquals(originalNextTop, nextTopsAfterSync.last())
    }

    private fun swipeBothThenSync(
        first: String,
        second: String,
        framesBeforeSync: Int = 3,
        sync: () -> Unit,
    ): List<Dp> =
        swipeAndTrackNextRow(first = first, interruptAt = 5) { advanceFrames ->
            chatNode(second).swipeLeft(durationMillis = 48)
            advanceFrames(framesBeforeSync)
            chatNode(first).assertDoesNotExist()
            chatNode(second).assertDoesNotExist()
            compose.runOnIdle(sync)
        }

    @Test
    fun overlappingPinAndOrdinaryExitsLeaveOnlyOneProjectAction() = assertOverlappingExits(pin())

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun overlappingExitsKeepTheActionInTheClippedPinSlot() =
        assertOverlappingExits(pin(), clipTop = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun overlappingExitsKeepTheActionInTheClippedOrdinarySlot() =
        assertOverlappingExits(chat(MENU_CHAT_C, "First"), clipTop = true)

    private fun assertOverlappingExits(upper: ConfirmedChat, clipTop: Boolean = false) {
        showProjectPair(upper)
        if (clipTop) scrollFromChatTop(upper.id, 12.dp)
        val upperRow = chatNode(upper.id)
        val original = upperRow.bounds()
        val positions =
            swipeAndTrackNextRow(interruptAt = 5) {
                chatNode(MENU_CHAT_A).assertDoesNotExist()
                upperRow.swipeLeft(durationMillis = 48)
            }
        assertSmoothClose(positions, original.bottom)
        assertEquals(original, projectActionNode().displayedBounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningLowerChatStopsWithoutOvershootingTheClippedHandoff() =
        reverseLowerChatFirst(restorePin = false)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun clippedPinCanStillReturnAtTheEndOfTheHandoff() = reverseLowerChatFirst(restorePin = true)

    private fun reverseLowerChatFirst(restorePin: Boolean) {
        val state = showProjectPair(pin())
        val initial = state.value
        scrollFromChatTop(MENU_CHAT_C, 28.dp)
        val pin = chatNode(MENU_CHAT_C)
        val lower = chatNode(MENU_CHAT_A)
        val originalPin = pin.bounds()
        val originalLower = lower.bounds()
        val positions =
            swipeAndTrackNextRow(interruptAt = 5) { advanceFrames ->
                pin.swipeLeft(durationMillis = 48)
                advanceFrames(4)
                pin.assertDoesNotExist()
                lower.assertDoesNotExist()
                compose.runOnIdle { state.setArchived(MENU_CHAT_A, false) }
                if (restorePin) {
                    advanceFrames(12)
                    state.setOnIdle(initial)
                }
            }
        val restored = lower.displayedBounds()
        assertEquals(restored.bottom, positions.last())
        if (restorePin) {
            assertEquals(originalPin, pin.displayedBounds())
            assertEquals(originalLower, restored)
        } else {
            assertEquals(listTop(), restored.top)
            assertTrue("Expected a reversal: $positions", positions.min() < restored.bottom)
            assertTrue(
                "Overshot: $positions",
                positions.dropWhile { it > restored.bottom }.all { it <= restored.bottom },
            )
        }
    }

    @Test
    fun returningChildKeepsTheNextRowStillAfterLanding() =
        assertReturningChildLanding(chat(MENU_CHAT_C, "Other child"), 0.dp, framesBeforeSync = 3)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningChildKeepsTheNextRowStillWhenThePinIsClipped() =
        assertReturningChildLanding(pin(), 1.dp, framesBeforeSync = 5)

    private fun assertReturningChildLanding(upper: ConfirmedChat, clip: Dp, framesBeforeSync: Int) {
        val state = showProjectPair(upper)
        if (clip > 0.dp) scrollFromChatTop(MENU_CHAT_C, clip)
        val original = boundsOf(MENU_CHAT_C)
        val positions =
            swipeBothThenSync(MENU_CHAT_A, MENU_CHAT_C, framesBeforeSync) {
                state.setArchived(MENU_CHAT_A, false)
            }
        val restored = chatNode(MENU_CHAT_A).displayedBounds()
        assertEquals(original.top + clip, restored.top)
        assertEquals(original.bottom + clip, restored.bottom)
        assertSmoothClose(positions, restored.bottom)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningPinKeepsTheNextRowStillWithOnePixelClipped() =
        swipeUpperPinFirst(clip = 1.dp, reversePin = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun clippedPinReturnsOnItsFinalExitFrame() =
        swipeUpperPinFirst(clip = 12.dp, reversePin = true, framesBeforeSync = 7)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun earlierExitCanReverseWithoutLosingTheClippedPin() =
        swipeUpperPinFirst(clip = 28.dp, reversePin = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningPinDoesNotReopenTheSeparatorUnderTheExitingChat() =
        swipeUpperPinFirst(clip = (-12).dp, reversePin = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun completedExitReleasesTheClippedPinOffsetBeforeShowingTheAction() =
        swipeUpperPinFirst(clip = 12.dp, reversePin = false)

    private fun swipeUpperPinFirst(clip: Dp, reversePin: Boolean, framesBeforeSync: Int = 5) {
        val state = showProjectPair(pin())
        scrollFromChatTop(MENU_CHAT_C, clip)
        val pin = chatNode(MENU_CHAT_C)
        val child = chatNode(MENU_CHAT_A)
        val action = projectActionNode()
        val original = pin.bounds()
        val listTop = listTop()
        val positions =
            swipeBothThenSync(MENU_CHAT_C, MENU_CHAT_A, framesBeforeSync) {
                if (reversePin) state.setArchived(MENU_CHAT_C, false)
            }
        child.assertDoesNotExist()
        if (reversePin) {
            assertSmoothClose(positions, original.bottom)
            assertEquals(original, pin.displayedBounds())
            action.assertDoesNotExist()
        } else {
            assertSmoothClose(positions, listTop + (original.bottom - original.top))
            assertEquals(listTop, action.displayedBounds().top)
            pin.assertDoesNotExist()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h320dp", application = TestOkouApplication::class)
internal class ChatListClippedSwipeTest : ChatListInteractionFixture() {
    @Test
    fun rollbackRestoresAPartiallyVisibleChat() =
        assertClippedRollback(ChatListFilter.Inbox, scrollFromTop = 18.dp)

    @Test
    fun rollbackRestoresTheVisiblePartOfThePinSeparator() =
        assertClippedRollback(ChatListFilter.Inbox, scrollFromTop = (-4).dp)

    @Test
    fun rollbackRestoresTheVisiblePartOfTheArchivedHeader() =
        assertClippedRollback(ChatListFilter.Archived, scrollFromTop = (-24).dp)

    @Test
    fun rollbackRestoresTheClippedProjectHeaderAfterTheListReachesTheEnd() =
        assertClippedRollback(ChatListFilter.Archived, (-4).dp, nearEnd = true)

    @Test
    fun rollbackTracksTheClippedDividerWhenSyncAddsAPinAtTheEnd() =
        assertClippedRollback(ChatListFilter.Inbox, (-4).dp, nearEnd = true, addPin = true)

    @Test
    fun clippedHeaderShrinksSmoothlyAcrossListEndWithoutRecompositionJump() {
        val state = showProjectPair(pin(), ChatListFilter.Archived, extraRows = 3)
        scrollFromChatTop(MENU_CHAT_A, (-4).dp)
        val headerKey = "group_$MENU_PROJECT"
        assertTrue(requireVisibleItem(headerKey).offset < 0)
        assertTrue(chatListState.canScrollForward)
        val sizes = mutableListOf<Dp>()
        val offsets = mutableListOf<Dp>()
        var reachedEnd = false
        swipeAndTrackNextRow(
            interruptAt = 11,
            onFrame = {
                if (!chatListState.canScrollForward) reachedEnd = true
                visibleItem(headerKey)?.let { item ->
                    sizes.add(item.size.toDp())
                    offsets.add(item.offset.toDp())
                }
            },
        ) {
            assertTrue("Expected exit to reach list end before recomposition", reachedEnd)
            state.update {
                copy(
                    threads =
                        threads.map {
                            if (it.id == MENU_CHAT_B) it.copy(title = "Next updated") else it
                        },
                )
            }
        }
        assertTrue("Expected header exit frames: $sizes", sizes.size >= 8)
        assertMonotonic("Clipped header height must shrink monotonically: $sizes", sizes) { a, b ->
            a >= b && a - b <= 24.dp
        }
        assertMonotonic("Clipped header offset must advance smoothly: $offsets", offsets) { a, b ->
            a <= b && b - a <= 24.dp
        }
    }

    @Test
    fun userScrollDuringShrinkStaysInControlAfterReachingEndAndRollingBack() =
        assertUserScrollDuringShrinkPreserved(useTouchDrag = false)

    @Test
    fun userTouchDragDuringShrinkStaysInControlOnRollback() =
        assertUserScrollDuringShrinkPreserved(useTouchDrag = true)

    @Test
    fun lateBoundClippedHeaderReturnsSmoothlyWithoutOscillatingAcrossListEnd() {
        val state =
            showProjectPair(
                chat(MENU_CHAT_C, "First", archived = true),
                ChatListFilter.Archived,
                extraRows = 1,
            )
        val initial = state.value
        chatList().performScrollToKey(MENU_CHAT_C)
        compose.waitForIdle()
        val headerKey = "group_$MENU_PROJECT"
        val initialHeader = requireVisibleItem(headerKey)
        assertTrue("Expected clipped header: ${initialHeader.offset}", initialHeader.offset < 0)
        val firstRow = chatNode(MENU_CHAT_C)
        val originalFirst = firstRow.bounds()
        val rollbackOffsets = mutableListOf<Dp>()
        var rollingBack = false
        swipeAndTrackNextRow(
            first = MENU_CHAT_A,
            interruptAt = 4,
            onFrame = {
                if (rollingBack)
                    visibleItem(headerKey)?.let { rollbackOffsets.add(it.offset.toDp()) }
            },
        ) { advanceFrames ->
            firstRow.swipeLeft(durationMillis = 16)
            val shiftedHeader = requireVisibleItem(headerKey)
            assertTrue(
                "Expected list end to shift clipped header down while still clipped (${initialHeader.offset} -> ${shiftedHeader.offset})",
                shiftedHeader.offset > initialHeader.offset && shiftedHeader.offset < 0,
            )
            advanceFrames(5)
            rollingBack = true
            state.setOnIdle(initial)
        }
        assertTrue("Expected rollback header frames: $rollbackOffsets", rollbackOffsets.size >= 5)
        assertMonotonic(
            "Clipped header oscillated during rollback: $rollbackOffsets",
            rollbackOffsets,
        ) { a, b ->
            b <= a
        }
        assertEquals(initialHeader.offset.toDp(), rollbackOffsets.last())
        assertEquals(originalFirst, firstRow.displayedBounds())
    }

    @Test
    fun lateBoundClippedPinExitsSmoothlyWhileLowerChatReversesAtListEnd() {
        val state = showProjectPair(pin(), ChatListFilter.Inbox, extraRows = 2)
        scrollFromChatTop(MENU_CHAT_C, 48.dp)
        val initialPin = requireVisibleItem(MENU_CHAT_C)
        assertTrue("Expected clipped pin: ${initialPin.offset}", initialPin.offset < 0)
        val pinRow = chatNode(MENU_CHAT_C)
        val childRow = chatNode(MENU_CHAT_A)
        val pinOffsets = mutableListOf<Dp>()
        var trackingPin = false
        swipeAndTrackNextRow(
            first = MENU_CHAT_A,
            interruptAt = 10,
            onFrame = {
                if (trackingPin) visibleItem(MENU_CHAT_C)?.let { pinOffsets.add(it.offset.toDp()) }
            },
        ) { advanceFrames ->
            val shiftedPin = requireVisibleItem(MENU_CHAT_C)
            assertTrue(
                "Expected list end to shift clipped pin fully into view (${initialPin.offset} -> ${shiftedPin.offset})",
                shiftedPin.offset >= 0,
            )
            pinRow.swipeLeft(durationMillis = 16)
            trackingPin = true
            advanceFrames(4)
            compose.runOnIdle { state.setArchived(MENU_CHAT_A, false) }
        }
        assertTrue("Expected clipped pin frames: $pinOffsets", pinOffsets.size >= 4)
        assertMonotonic("Clipped pin offset jumped while exiting: $pinOffsets", pinOffsets) { a, b
            ->
            abs((b - a).value) <= 24f
        }
        pinRow.assertDoesNotExist()
        childRow.assertIsDisplayed()
    }

    private fun assertUserScrollDuringShrinkPreserved(useTouchDrag: Boolean) {
        val state = showListEnd()
        val initial = state.value
        val list = chatList()
        val pin = chatNode("pin-8")
        val originalPinTop = pin.bounds().top
        var pinTopBeforeRollback = Dp.Unspecified
        var rollingBack = false
        val rollbackPinTops = mutableListOf<Dp>()
        val positions =
            swipeAndTrackNextRow(
                interruptAt = 4,
                onFrame = { if (rollingBack) rollbackPinTops.add(pin.bounds().top) },
            ) { advanceFrames ->
                if (useTouchDrag) {
                    list.performTouchInput {
                        down(center)
                        moveBy(Offset(0f, 36.dp.toPx()), delayMillis = 100L)
                        up()
                    }
                    advanceFrames(4)
                } else {
                    scrollBack(16.dp)
                    advanceFrames(8)
                    assertTrue(
                        "Expected shrink to reach list end again after short scroll",
                        !chatListState.canScrollForward,
                    )
                }
                pinTopBeforeRollback = pin.bounds().top
                assertTrue(
                    "Expected pin to move down from $originalPinTop: $pinTopBeforeRollback",
                    pinTopBeforeRollback > originalPinTop,
                )
                rollingBack = true
                state.setOnIdle(initial)
            }
        val finalPinTop = pin.displayedBounds().top
        assertTrue(
            "Expected rollback to keep user scroll ($pinTopBeforeRollback): $rollbackPinTops",
            finalPinTop >= pinTopBeforeRollback &&
                rollbackPinTops.zipWithNext().all { (a, b) -> a <= b },
        )
        assertTrue(
            "Expected next row to expand below original end: $positions",
            positions.last() > positions.first(),
        )
    }

    private fun assertClippedRollback(
        filter: ChatListFilter,
        scrollFromTop: Dp,
        nearEnd: Boolean = false,
        addPin: Boolean = false,
    ) {
        val state = showProjectPair(pin(), filter, extraRows = if (nearEnd) 3 else 8)
        val initial = state.value
        scrollFromChatTop(MENU_CHAT_A, scrollFromTop)
        val firstVisible = chatListState.layoutInfo.visibleItemsInfo.first()
        val clippedKey = firstVisible.key
        assertTrue("Expected clipped top item: ${firstVisible.offset}", firstVisible.offset < 0)
        val clippedSizes = mutableListOf<Dp>()
        val clippedOffsets = mutableListOf<Dp>()
        val row = chatNode(MENU_CHAT_A)
        val original = row.bounds()
        // Reverse near the end, when the visible height can already round to zero.
        val positions =
            swipeAndTrackNextRow(
                interruptAt = 13,
                onFrame = {
                    visibleItem(clippedKey)?.let { item ->
                        clippedSizes.add(item.size.toDp())
                        clippedOffsets.add(item.offset.toDp())
                    }
                },
            ) { advance ->
                state.setOnIdle(initial)
                if (addPin) {
                    // Change the divider's index as the list scrolls back to it.
                    advance(3)
                    state.setOnIdle(
                        initial.copy(
                            threads =
                                listOf(pin("new-pin", "New pin", projectId = MENU_PROJECT)) +
                                    initial.threads,
                        ),
                    )
                }
            }
        val lowest = positions.min()
        assertTrue("Expected a reversal: $positions", lowest < original.bottom)
        if (nearEnd) {
            assertTrue("Expected the list to reach its end: $positions", lowest > original.top)
            assertMonotonicReturn(positions)
        }
        val minSizeIndex = clippedSizes.indexOf(clippedSizes.min())
        assertMonotonic(
            "Clipped item shrank abruptly: $clippedSizes",
            clippedSizes.take(minSizeIndex + 1),
        ) { a, b ->
            a >= b && a - b <= 24.dp
        }
        assertMonotonic(
            "Clipped item expanded abruptly: $clippedSizes",
            clippedSizes.drop(minSizeIndex),
        ) { a, b ->
            a <= b && b - a <= 24.dp
        }
        assertMonotonic("Clipped item offset teleported: $clippedOffsets", clippedOffsets) { a, b ->
            abs((b - a).value) <= 28f
        }
        assertEquals(original.bottom, positions.last())
        assertEquals(original, row.displayedBounds())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListSwipeReturnTest : ChatListInteractionFixture() {
    @Test
    fun archivingTheProjectDuringRestoreBringsBackTheChildAndHeaderTogether() =
        assertProjectArchivedDuringRestore()

    @Test
    fun archivingTheProjectDuringRestoreBringsBackTheSeparatorBelowAPin() =
        assertProjectArchivedDuringRestore(withPin = true)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archivingTheProjectDuringRestoreKeepsTheClippedChildInView() =
        assertProjectArchivedDuringRestore(clip = 12.dp)

    private fun assertProjectArchivedDuringRestore(withPin: Boolean = false, clip: Dp = 0.dp) {
        val child = chat(MENU_CHAT_A, "Child", projectId = MENU_PROJECT, archived = true)
        val pin = pin(projectId = MENU_PROJECT, archived = true)
        val initial =
            projectList(
                    *listOfNotNull(pin.takeIf { withPin }, child).toTypedArray(),
                    chat(MENU_CHAT_B, "Next", archived = true),
                    *Array(8) { chat("next-$it", "Next $it", archived = true) },
                )
                .copy(filter = ChatListFilter.Archived)
        val state =
            showProjectList(initial) { state ->
                { id, action ->
                    assertEquals(ChatRowAction.Unarchive, action)
                    state.value =
                        initial.copy(
                            threads =
                                initial.threads.map {
                                    if (it.id == id) it.copy(archived = false) else it
                                },
                            pendingRowActions = mapOf(id to action),
                        )
                    true
                }
            }
        if (clip > 0.dp) scrollFromChatTop(child.id, clip)
        val row = chatNode(child.id)
        val original = row.bounds()
        val positions = swipeAndTrackNextRow {
            state.update {
                copy(
                    projectList =
                        initial.projectList.copy(
                            rows = initial.projects.map { it.copy(archived = true) },
                        ),
                )
            }
        }
        assertMonotonicReturn(positions) { returning ->
            val boundary = if (withPin || clip > 0.dp) original.bottom else original.top
            assertTrue(
                "Expected a gradual return: $positions",
                returning.any { it > returning.first() && it < boundary },
            )
        }
        assertEquals(original.bottom, positions.last())
        assertEquals(original, row.displayedBounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheLastChatAboveTheFloatingAction() = assertRollbackAtEnd()

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackRestoresTheOffsetJustBeforeTheEnd() =
        assertRollbackAtEnd(distanceFromEnd = 12.dp)

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheClippedTopChatInPlaceAtTheEnd() {
        val state = showListEnd(listWithPins(extraRows = 3))
        assertTrue(boundsOf(MENU_CHAT_A).top < listTop())
        assertRollbackAtEnd(state = state)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheEndWhenSyncAddsAPinAboveTheViewport() = assertRollbackAtEnd { rows ->
        listOf(pin("new-pin", "New pin", projectId = MENU_PROJECT)) + rows
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheEndWhenSyncRemovesTheFirstVisiblePin() {
        val state = showListEnd()
        assertTrue(chatNode("pin-6").displayedBounds().top < listTop())
        assertRollbackAtEnd(state = state) { rows -> rows.filterNot { it.id == "pin-6" } }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheOffsetWhenSyncRemovesTheFirstVisiblePin() =
        assertRollbackAtEnd(distanceFromEnd = 12.dp) { rows -> rows.filterNot { it.id == "pin-6" } }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackRestoresTheOffsetWhenSyncRemovesAnOffscreenPin() =
        assertRollbackAtEnd(distanceFromEnd = 12.dp) { rows -> rows.drop(1) }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackTracksTheEmptyProjectActionWhenSyncAddsAPin() {
        val empty = ConfirmedProject("empty", "Empty", MENU_TEST_DATE, MENU_TEST_DATE)
        val list = listWithPins(extraRows = 2, childProject = null)
        val state =
            showListEnd(
                list.copy(projectList = list.projectList.copy(rows = list.projects + empty)),
            )
        assertTrue(projectActionNode().displayedBounds().top < listTop())
        assertRollbackAtEnd(distanceFromEnd = 12.dp, state = state) { rows ->
            listOf(pin("new-pin", "New pin", projectId = MENU_PROJECT)) + rows
        }
    }

    private fun assertRollbackAtEnd(
        distanceFromEnd: Dp = 0.dp,
        state: MutableState<ChatListUiState> = showListEnd(),
        sync: ((List<ConfirmedChat>) -> List<ConfirmedChat>)? = null,
    ) {
        val initial = state.value
        val next = chatNode(MENU_CHAT_B)
        val end = next.bounds().top
        if (distanceFromEnd > 0.dp) scrollBack(distanceFromEnd)
        val child = chatNode(MENU_CHAT_A)
        val original = child.bounds()
        val positions =
            swipeAndTrackNextRow(interruptAt = 8) { advanceFrames ->
                child.assertDoesNotExist()
                assertEquals(end, next.bounds().top)
                state.setOnIdle(initial)
                if (sync != null) {
                    advanceFrames(4)
                    state.setOnIdle(initial.copy(threads = sync(initial.threads)))
                }
            }
        assertEquals(end + distanceFromEnd, positions.first())
        assertTrue("End of list: $positions", positions.all { it in end..end + distanceFromEnd })
        assertEquals(positions.first(), positions.last())
        assertEquals(original, child.displayedBounds())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackLeavesTheUsersScrollInControl() {
        val state = showListEnd()
        val initial = state.value
        val pin = chatNode("pin-8")
        var beforeScroll = Dp.Unspecified
        val positions =
            swipeAndTrackNextRow(interruptAt = 8) { advanceFrames ->
                chatNode(MENU_CHAT_A).assertDoesNotExist()
                state.setOnIdle(initial)
                advanceFrames(5)
                beforeScroll = pin.bounds().top
                scrollBack(24.dp)
            }
        assertEquals(beforeScroll + 24.dp, pin.bounds().top)
        assertTrue(positions.last() >= positions.first() + 24.dp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheEndWhenTwoChatsReturn() {
        val state = showListEnd()
        val initial = state.value
        val pin = chatNode("pin-8")
        val original = pin.bounds()
        val end = boundsOf(MENU_CHAT_B).top
        val positions =
            swipeAndTrackNextRow(interruptAt = 3) { advanceFrames ->
                pin.swipeLeft(durationMillis = 48)
                advanceFrames(5)
                pin.assertDoesNotExist()
                chatNode(MENU_CHAT_A).assertDoesNotExist()
                state.setOnIdle(initial)
            }
        assertTrue("End of list: $positions", positions.all { it == end })
        assertEquals(original, pin.displayedBounds())
    }

    @Test
    fun earlyRollbackKeepsTheChildSlotAndRestoresTheChat() {
        val initial =
            projectList(
                chat(MENU_CHAT_A, "Child", projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next"),
            )
        val state = showProjectList(initial)
        val row = chatNode(MENU_CHAT_A)
        val original = row.bounds()
        val positions = swipeAndTrackNextRow {
            row.assertDoesNotExist()
            projectActionNode().assertDoesNotExist()
            state.setOnIdle(initial)
        }
        assertTrue("Rollback: $positions", positions.all { it == original.bottom })
        assertEquals(original, row.displayedBounds())
    }

    @Test
    fun provisionalChatKeepsTheProjectPopulatedWhenTheLastPinLeaves() {
        showProjectList(
            projectList(pin(MENU_CHAT_A, projectId = MENU_PROJECT), chat(MENU_CHAT_B, "Next"))
                .copy(acceptedNewChats = listOf(ProvisionalChat(MENU_CHAT_C, MENU_PROJECT))),
        )
        val original = boundsOf(MENU_CHAT_A)
        assertSmoothClose(swipeAndTrackNextRow(), original.bottom)
        assertEquals(original, chatNode(MENU_CHAT_C).displayedBounds())
        projectActionNode().assertDoesNotExist()
    }

    @Test
    fun declinedArchiveSlidesBackFromTheReleasePosition() {
        val state = mutableStateOf(projectList(chat(MENU_CHAT_A, "Chat")))
        val opened = mutableListOf<String>()
        setChatListContent(state, performRowAction = { _, _ -> false }, open = { opened += it.id })
        val row = chatNode(MENU_CHAT_A)
        val start = row.bounds().left
        compose.runWithManualClock {
            row.performTouchInput {
                down(center)
                moveTo(center - Offset(96.dp.toPx(), 0f))
            }
            compose.mainClock.advanceTimeBy(48)
            val release = row.bounds().left
            assertTrue(release < start)
            row.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(96)
            val during = row.bounds().left
            assertTrue(
                "Expected return: $release, $during, $start",
                release < during && during < start,
            )
            row.swipeLeft(durationMillis = 48)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(start, row.bounds().left)
            compose.runOnIdle { assertTrue("Return swipe opened $opened", opened.isEmpty()) }
        }
        row.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(MENU_CHAT_A), opened) }
    }

    @Test
    fun aDragStartedDuringAShortSwipeReturnCannotOpenOrArchiveTheChat() {
        val opened = mutableListOf<String>()
        setChatListContent(
            mutableStateOf(projectList(chat(MENU_CHAT_A, "Chat"))),
            performRowAction = { _, action -> error("Unexpected action: $action") },
            open = { opened += it.id },
        )
        val row = chatNode(MENU_CHAT_A)
        val start = row.bounds().left
        compose.runWithManualClock {
            row.swipeLeft(40.dp)
            compose.mainClock.advanceTimeBy(64)
            assertTrue(row.bounds().left < start)
            row.interruptReturnWithDrag(240) { assertEquals(start, row.bounds().left) }
            compose.runOnIdle { assertTrue("Short swipe return opened $opened", opened.isEmpty()) }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun verticalDragOnTheEmptyProjectActionScrollsTheList() {
        showProjectList(
            projectList(*Array(8) { chat("chat-$it", "Chat $it") }),
            newChat = { error("Scroll started a chat") },
            performRowAction = { { _, _ -> false } },
        )
        val action = projectActionNode()
        val top = action.bounds().top
        action.performTouchInput {
            swipe(center, center - Offset(0f, 48.dp.toPx()), durationMillis = 500)
        }
        assertTrue(action.bounds().top < top)
    }

    @Test
    fun archiveSwipeInMutedReturnsFromTheReleaseOffsetWithoutClosingTheSlot() {
        val opened = mutableListOf<String>()
        showProjectList(
            networkList(
                listOf(
                    chat(MENU_CHAT_A, "Chat A", muted = true),
                    chat(MENU_CHAT_B, "Chat B", muted = true),
                ),
                filter = ChatListFilter.Muted,
            ),
            expectedAction = ChatRowAction.Archive,
            open = { opened += it.id },
        )
        val row = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        val restingStart = row.bounds().left
        val neighborTop = neighbor.bounds().top
        compose.runWithManualClock {
            row.swipeLeft()
            compose.mainClock.advanceTimeByFrame()
            val releaseStart = row.bounds().left
            assertTrue(releaseStart < restingStart)
            compose.mainClock.advanceTimeBy(144)
            val returningStart = row.bounds().left
            assertTrue(
                "In-place return: release=$releaseStart, during=$returningStart, resting=$restingStart",
                returningStart > releaseStart && returningStart < restingStart,
            )
            assertEquals(neighborTop, neighbor.bounds().top)
            row.interruptReturnWithDrag(200)
            compose.runOnIdle { assertTrue("Muted swipe opened $opened", opened.isEmpty()) }
            assertEquals(restingStart, row.bounds().left)
            assertEquals(neighborTop, neighbor.bounds().top)
        }
        row.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(MENU_CHAT_A), opened) }
    }

    private fun SemanticsNodeInteraction.interruptReturnWithDrag(
        settleMillis: Long,
        onSettled: () -> Unit = {},
    ) {
        performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(settleMillis)
        onSettled()
        performTouchInput {
            moveTo(center - Offset(96.dp.toPx(), 0f))
            up()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListMenuStabilityTest : ChatListInteractionFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun setKeyboardMenuContent(
        mode: () -> InputMode = { InputMode.Keyboard },
        items: MutableList<WorkspaceMenuItem>.() -> Unit,
    ) {
        val manager =
            object : InputModeManager {
                override val inputMode: InputMode
                    get() = mode()

                override fun requestInputMode(inputMode: InputMode) = inputMode == mode()
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides manager) {
                OkouTheme {
                    WorkspaceMenu(
                        expanded = true,
                        items = buildList(items),
                        close = {},
                        showSelectedOnOpen = true,
                    )
                }
            }
        }
    }

    @Test
    fun chatRowMenuShowsPinDuringSiblingReadbackAndStaysOpenWhenActionsUpdate() {
        val uiState =
            mutableStateOf(
                networkList(
                    threads =
                        listOf(
                            chat(MENU_CHAT_A, "Chat A", pinnedAt = MENU_TEST_DATE, pinOrder = "Zz"),
                            chat(MENU_CHAT_B, "Chat B"),
                        ),
                    listPhase = ChatReadPhase.Loading,
                    pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Pin),
                ),
            )
        setChatListContent(uiState)

        longClickChat(MENU_CHAT_B)
        text("Pin chat").assertIsDisplayed()
        text("Mark as unread").assertIsDisplayed()

        // Background updates change chat B's actions without dismissing its open menu.
        uiState.update {
            val project = ConfirmedProject(MENU_PROJECT, "Research", MENU_TEST_DATE, MENU_TEST_DATE)
            copy(
                listPhase = ChatReadPhase.Ready,
                pendingRowActions = emptyMap(),
                indicators =
                    Indicators(
                        mapOf(MENU_CHAT_B to IndicatorsThreadsValue.UNREAD),
                        mapOf(MENU_CHAT_B to MENU_TEST_DATE),
                    ),
                projectList =
                    ProjectListUiState(rows = listOf(project), source = ChatListSource.Network),
            )
        }
        text("Pin chat").assertIsDisplayed()
        text("Mark as read").assertIsDisplayed()
        text("Move chat").assertIsDisplayed()

        // Same-group reorder finishing adds Pin into an already-open menu without closing it.
        uiState.update {
            copy(
                activePinOrderLocks =
                    mapOf(MENU_CHAT_A to ChatPinOrderLock(projectId = null, blocksUnpin = true)),
            )
        }
        text("Pin chat").assertDoesNotExist()
        text("Rename chat").assertIsDisplayed()

        uiState.update { copy(activePinOrderLocks = emptyMap()) }
        text("Pin chat").assertIsDisplayed()
        text("Rename chat").assertIsDisplayed()
    }

    @Test
    fun chatRowMenuClosesWithoutReopeningWhenRowBecomesPendingOrIneligible() {
        val uiState = mutableStateOf(networkList(chat(MENU_CHAT_A, "Chat A")))
        val chatActionsEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled = chatActionsEnabled)

        longClickChat(MENU_CHAT_A)
        text("Pin chat").assertIsDisplayed()

        uiState.update { copy(pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Mute)) }
        text("Pin chat").assertDoesNotExist()

        uiState.update { copy(pendingRowActions = emptyMap()) }
        text("Pin chat").assertDoesNotExist()

        longClickChat(MENU_CHAT_A)
        text("Pin chat").assertIsDisplayed()

        chatActionsEnabled.setOnIdle(false)
        text("Pin chat").assertDoesNotExist()

        chatActionsEnabled.setOnIdle(true)
        text("Pin chat").assertDoesNotExist()
    }

    @Test
    fun projectRowMenuClosesWithoutReopeningWhenActionsBecomeUnavailable() {
        val uiState = mutableStateOf(projectList().copy(listPhase = ChatReadPhase.Ready))
        val chatActionsEnabled = mutableStateOf(true)
        val newChatEnabled = mutableStateOf(true)
        setChatListContent(
            uiState,
            chatActionsEnabled = chatActionsEnabled,
            newChatEnabled = newChatEnabled,
        )

        text("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        text("Rename").assertIsDisplayed()

        compose.runOnIdle {
            chatActionsEnabled.value = false
            newChatEnabled.value = false
        }
        text("Rename").assertDoesNotExist()

        compose.runOnIdle {
            chatActionsEnabled.value = true
            newChatEnabled.value = true
        }
        text("Rename").assertDoesNotExist()
    }

    @Test
    fun archivedProjectCannotStartAChatInArchivedOrMuted() {
        val archivedProject =
            ConfirmedProject(
                MENU_PROJECT,
                "Research",
                MENU_TEST_DATE,
                MENU_TEST_DATE,
                archived = true,
            )
        val projects =
            ProjectListUiState(
                rows = listOf(archivedProject),
                phase = ChatReadPhase.Ready,
                source = ChatListSource.Network,
                hasArchiveMetadata = true,
            )
        val archived =
            ChatListUiState(
                filter = ChatListFilter.Archived,
                listPhase = ChatReadPhase.Ready,
                confirmedAt = 100L,
                source = ChatListSource.Network,
                projectList = projects,
            )
        val muted =
            archived.copy(
                filter = ChatListFilter.Muted,
                threads =
                    listOf(chat(MENU_CHAT_A, "Muted chat", projectId = MENU_PROJECT, muted = true)),
            )
        val uiState = mutableStateOf(archived)
        val newChats = mutableListOf<String?>()
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            newChat = { newChats += it },
        )
        val newInProject = projectActionNode()
        val projectRow = text("Research")
        text("No chats in this Project.").assertIsDisplayed()
        newInProject.assertDoesNotExist()

        for (filterState in listOf(archived, muted)) {
            uiState.setOnIdle(filterState)
            projectRow.performTouchInput { swipe(center, center + Offset(100.dp.toPx(), 0f)) }
            compose.runOnIdle { assertTrue(newChats.isEmpty()) }
            projectRow.performSemanticsAction(SemanticsActions.OnLongClick)
            newInProject.assertDoesNotExist()
            text("Restore Project").assertIsDisplayed().performClick()
        }

        uiState.update {
            muted.copy(
                projectList = projects.copy(rows = listOf(archivedProject.copy(archived = false))),
            )
        }
        projectRow.performSemanticsAction(SemanticsActions.OnLongClick)
        newInProject.assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(MENU_PROJECT), newChats) }
    }

    @Test
    fun workspaceToolbarMenusStayOpenAcrossBackgroundUpdateChangesAndCloseWhenInvalid() {
        val showFilter = mutableStateOf(true)
        val filterEnabled = mutableStateOf(true)
        val update = mutableStateOf<UpdateToolbarAction?>(null)
        val list =
            ChatListUiState(
                filter = ChatListFilter.Inbox,
                indicators = Indicators(emptyMap(), emptyMap()),
            )
        compose.setContent {
            OkouTheme {
                val filterFocus = remember { FocusRequester() }
                val settingsFocus = remember { FocusRequester() }
                Row {
                    WorkspaceToolbarActions(
                        showFilter = showFilter.value,
                        listState = remember(list) { mutableStateOf(list) },
                        selectFilter = if (filterEnabled.value) ({}) else null,
                        markAllRead = {},
                        update = update.value,
                        filterFocus = filterFocus,
                        settingsFocus = settingsFocus,
                        openSettings = {},
                        openProjectCreation = if (filterEnabled.value) ({}) else null,
                    )
                }
            }
        }

        val more = compose.onNodeWithContentDescription("More actions")
        val settings = compose.onNodeWithContentDescription("Settings")
        val markAllRead = text("Mark all as read")
        fun availableUpdate() = UpdateToolbarAction("Update available", activate = {})
        settings.assertIsDisplayed()
        more.assertDoesNotExist()

        update.setOnIdle(availableUpdate())
        settings.assertDoesNotExist()
        more.performClick()
        text("Settings").assertIsDisplayed()
        text("Filter").assertIsDisplayed()

        // Losing the update replaces Overflow with direct Settings and closes its popup.
        update.setOnIdle(null)
        text("Settings").assertDoesNotExist()
        settings.assertIsDisplayed()

        // Opening Filter inside Overflow stays open if update clears and returns.
        update.setOnIdle(availableUpdate())
        more.performClick()
        text("Filter").performClick()
        markAllRead.assertIsDisplayed()

        update.setOnIdle(null)
        markAllRead.assertIsDisplayed()

        update.setOnIdle(availableUpdate())
        markAllRead.assertIsDisplayed()

        // Losing both actions closes Filter without reopening when they return.
        filterEnabled.setOnIdle(false)
        markAllRead.assertDoesNotExist()

        filterEnabled.setOnIdle(true)
        markAllRead.assertDoesNotExist()

        // Reopen Filter and verify leaving a filter-capable screen closes without reopening.
        more.performClick()
        text("Filter").performClick()
        markAllRead.assertIsDisplayed()

        showFilter.setOnIdle(false)
        markAllRead.assertDoesNotExist()

        showFilter.setOnIdle(true)
        markAllRead.assertDoesNotExist()
    }

    @Test
    @Config(sdk = [32])
    fun systemBackDismissesOneLayerAndOutsideTouchClosesTheWorkspaceMenu() {
        val page = mutableStateOf(2)
        compose.setContent {
            OkouTheme {
                WorkspaceMenu(
                    expanded = page.value != 0,
                    items =
                        if (page.value != 0)
                            listOf(WorkspaceMenuItem(if (page.value == 2) "Filter" else "More") {})
                        else emptyList(),
                    close = { page.value = 0 },
                    back = { page.value -= 1 },
                )
            }
        }
        val popup = compose.onNodeWithTag("workspace_popup")
        fun popupWindow() =
            WindowInspector.getGlobalWindowViews().single {
                (it.layoutParams as? WindowManager.LayoutParams)?.type ==
                    WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL
            }
        fun pressSystemBack() {
            compose.runOnIdle {
                val window = popupWindow()
                for (action in listOf(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.ACTION_UP)) {
                    assertTrue(
                        window.dispatchKeyEvent(
                            AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_BACK),
                        ),
                    )
                }
            }
        }
        text("Filter").assertIsDisplayed()
        pressSystemBack()
        text("More").assertIsDisplayed()
        pressSystemBack()
        popup.assertDoesNotExist()

        page.setOnIdle(2)
        text("Filter").assertIsDisplayed()
        compose.runOnIdle {
            val outside = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, 0f, 0f, 0)
            try {
                assertTrue(popupWindow().dispatchTouchEvent(outside))
            } finally {
                outside.recycle()
            }
        }
        popup.assertDoesNotExist()
    }

    @Test
    fun workspaceMenuPreservesUserKeyboardFocusWhenEnabledItemsUpdate(): Unit =
        withTouchModeDisabled {
            val firstEnabled = mutableStateOf(true)
            val prependExtra = mutableStateOf(false)
            val toggledThirdLabel = mutableStateOf("Item 3")
            setKeyboardMenuContent {
                if (prependExtra.value) add(WorkspaceMenuItem("Prepended") {})
                add(WorkspaceMenuItem("Item 0", enabled = firstEnabled.value) {})
                add(WorkspaceMenuItem("Item 1") {})
                add(WorkspaceMenuItem("Item 2", selected = true) {})
                add(WorkspaceMenuItem(toggledThirdLabel.value, key = "item_3") {})
            }

            text("Item 2").assertIsFocused().performKeyInput { pressKey(Key.DirectionDown) }
            text("Item 3").assertIsFocused()

            firstEnabled.setOnIdle(false)
            text("Item 3").assertIsFocused()

            // Inserting an item above the focused item preserves focus on Item 3.
            prependExtra.setOnIdle(true)
            text("Item 3").assertIsFocused()

            // Toggling the label of a keyed item preserves focus on that item.
            toggledThirdLabel.setOnIdle("Item 3 updated")
            text("Item 3 updated").assertIsFocused()

            // Removing the prepended item keeps focus on Item 3 updated and relative navigation
            // intact.
            prependExtra.setOnIdle(false)
            text("Item 3 updated").assertIsFocused().performKeyInput { pressKey(Key.DirectionUp) }
            text("Item 2").assertIsFocused()
        }

    @Test
    fun workspaceMenuFocusesSelectedItemEvenWhenSiblingEnabledChangesBeforeFrame(): Unit =
        withTouchModeDisabled {
            val firstEnabled = mutableStateOf(true)
            val includeSelected = mutableStateOf(true)
            val currentMode = mutableStateOf(InputMode.Touch)
            setKeyboardMenuContent(mode = { currentMode.value }) {
                add(WorkspaceMenuItem("Item 0", enabled = firstEnabled.value) {})
                add(WorkspaceMenuItem("Item 1") {})
                if (includeSelected.value) add(WorkspaceMenuItem("Item 2", selected = true) {})
            }

            // Switching to Keyboard while another item updates on the same turn still focuses
            // Item 2.
            compose.runWithManualClock {
                compose.runOnUiThread { currentMode.value = InputMode.Keyboard }
                compose.mainClock.advanceTimeByFrame()
                compose.runOnUiThread { firstEnabled.value = false }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeByFrame()
            }
            text("Item 2").assertIsFocused()

            // Removing the selected item cleanly falls back to the first enabled item.
            includeSelected.setOnIdle(false)
            text("Item 1").assertIsFocused()
        }

    @Test
    fun deleteDialogsCloseWithoutReopeningWhenTargetHidesOrListLeavesView() {
        val chatA = chat(MENU_CHAT_A, "Chat A")
        val uiState = mutableStateOf(networkList(chatA))
        val chatActionsEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled = chatActionsEnabled)

        val confirmTitle = text("Delete chat?")
        longClickChat(MENU_CHAT_A)
        text("Delete chat").performClick()
        confirmTitle.assertIsDisplayed()

        // Concurrent optimistic delete hides the row while listPhase is Loading; rollback must not
        // zombie-reopen the dismissed dialog.
        uiState.update {
            copy(threads = listOf(chatA.copy(hidden = true)), listPhase = ChatReadPhase.Loading)
        }
        confirmTitle.assertDoesNotExist()

        uiState.update { copy(threads = listOf(chatA), listPhase = ChatReadPhase.Ready) }
        confirmTitle.assertDoesNotExist()

        // Disabling chat actions also closes an open DeleteChatDialog without reopening later.
        longClickChat(MENU_CHAT_A)
        text("Delete chat").performClick()
        confirmTitle.assertIsDisplayed()

        chatActionsEnabled.setOnIdle(false)
        confirmTitle.assertDoesNotExist()

        chatActionsEnabled.setOnIdle(true)
        confirmTitle.assertDoesNotExist()
    }

    @Test
    fun deleteProjectDialogDismissesWhenChatListHidesDuringNonReadyProjectsRead() {
        val store = ViewModelStore()
        val cacheStore =
            ChatCacheStore(
                ApplicationProvider.getApplicationContext(),
                temporary.newFolder(),
                Dispatchers.Unconfined,
            )
        try {
            val identity =
                WorkspaceIdentity("https://api.okou.ai/", "user-a", "session-a", "org-a", "member")
            val chats =
                ViewModelProvider(
                    store,
                    viewModelFactory {
                        initializer {
                            ChatListModel(
                                TestChatService(),
                                cacheStore,
                                identity,
                                authorized = { true },
                                onFailure = {},
                                initiallyInForeground = false,
                            )
                        }
                    },
                )[ChatListModel::class.java]
            val project = ConfirmedProject(MENU_PROJECT, "Research", MENU_TEST_DATE, MENU_TEST_DATE)
            val listState =
                mutableStateOf(
                    ChatListUiState(
                        projectList =
                            ProjectListUiState(
                                rows = listOf(project),
                                phase = ChatReadPhase.Loading,
                                source = ChatListSource.Network,
                            ),
                    ),
                )
            val showChatList = mutableStateOf(true)
            val confirmingProjectDelete = mutableStateOf<String?>(MENU_PROJECT)
            compose.setContent {
                OkouTheme {
                    WorkspaceChatFeedback(
                        chats = chats,
                        listState = listState,
                        listSnackbar = remember { SnackbarHostState() },
                        conversationSnackbar = remember { SnackbarHostState() },
                        showChatList = showChatList.value,
                        listNavigationError = null,
                        dismissListNavigationError = {},
                        onFocusedListUndo = {},
                        onFocusedConversationUndo = {},
                        visibleConversationId = null,
                        firstSendFailure = null,
                        dismissFirstSendFailure = {},
                        navigationError = null,
                        dismissNavigationError = {},
                        runControls = null,
                        copyFeedback = emptyList(),
                        dismissCopyFeedback = {},
                        visibleWorkflowId = null,
                        confirmingProjectDelete = confirmingProjectDelete.value,
                        dismissProjectDelete = { confirmingProjectDelete.value = null },
                        confirmProjectDelete = {},
                        renameEditor = null,
                        dismissRename = {},
                    )
                }
            }

            val deleteProject = text("Delete Project?")
            deleteProject.assertIsDisplayed()

            // Leaving the chat list while projectsPhase is Loading clears confirmingProjectDelete.
            showChatList.setOnIdle(false)
            deleteProject.assertDoesNotExist()
            compose.runOnIdle { assertNull(confirmingProjectDelete.value) }

            showChatList.setOnIdle(true)
            deleteProject.assertDoesNotExist()
        } finally {
            store.clear()
            runBlocking { cacheStore.close() }
        }
    }
}

internal abstract class ChatListInteractionFixture {
    @get:Rule val compose = createComposeRule()

    protected lateinit var chatListState: LazyListState

    protected fun chatList() = compose.onNodeWithTag("chat_list")

    protected fun chatNode(id: String) = compose.onNodeWithTag("chat_$id")

    protected fun text(label: String, useUnmergedTree: Boolean = false) =
        compose.onNodeWithText(label, useUnmergedTree = useUnmergedTree)

    protected fun projectActionNode(useUnmergedTree: Boolean = false) =
        text(NEW_IN_PROJECT, useUnmergedTree = useUnmergedTree)

    protected fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    protected fun boundsOf(id: String) = chatNode(id).bounds()

    protected fun SemanticsNodeInteraction.displayedBounds() = assertIsDisplayed().bounds()

    protected fun listTop() = chatList().bounds().top

    protected fun longClickChat(id: String) {
        chatNode(id).performSemanticsAction(SemanticsActions.OnLongClick)
    }

    protected fun visibleItem(key: Any) =
        chatListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    protected fun requireVisibleItem(key: Any) =
        chatListState.layoutInfo.visibleItemsInfo.first { it.key == key }

    protected fun Int.toDp() = with(compose.density) { toDp() }

    protected fun SemanticsNodeInteraction.swipeLeft(
        distance: Dp = 96.dp,
        durationMillis: Long? = null,
    ) = performTouchInput {
        val end = center - Offset(distance.toPx(), 0f)
        if (durationMillis != null) swipe(center, end, durationMillis = durationMillis)
        else swipe(center, end)
    }

    protected fun SemanticsNodeInteraction.swipeRight(
        distance: Dp = 96.dp,
        durationMillis: Long? = null,
    ) = performTouchInput {
        val end = center + Offset(distance.toPx(), 0f)
        if (durationMillis != null) swipe(center, end, durationMillis = durationMillis)
        else swipe(center, end)
    }

    protected fun <T> MutableState<T>.setOnIdle(newValue: T) {
        compose.runOnIdle { value = newValue }
    }

    protected fun MutableState<ChatListUiState>.update(
        transform: ChatListUiState.() -> ChatListUiState,
    ) {
        compose.runOnIdle { value = value.transform() }
    }

    protected fun MutableState<ChatListUiState>.updateThreads(
        transform: (List<ConfirmedChat>) -> List<ConfirmedChat>,
    ) {
        value = value.copy(threads = transform(value.threads))
    }

    protected fun MutableState<ChatListUiState>.setArchived(id: String, archived: Boolean) {
        updateThreads { rows -> rows.map { if (it.id == id) it.copy(archived = archived) else it } }
    }

    protected fun archiveOnSwipe(
        state: MutableState<ChatListUiState>,
        expectedAction: ChatRowAction? = null,
    ): (String, ChatRowAction) -> Boolean = { id, action ->
        if (expectedAction != null) assertEquals(expectedAction, action)
        state.setArchived(id, action == ChatRowAction.Archive)
        true
    }

    protected fun scrollBack(distance: Dp) {
        val pixels = with(compose.density) { distance.toPx() }
        chatList().performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, -pixels)) }
    }

    protected fun networkList(
        threads: List<ConfirmedChat>,
        filter: ChatListFilter = ChatListFilter.Inbox,
        listPhase: ChatReadPhase = ChatReadPhase.Ready,
        pendingRowActions: Map<String, ChatRowAction> = emptyMap(),
    ) =
        ChatListUiState(
            threads = threads,
            filter = filter,
            listPhase = listPhase,
            confirmedAt = 100L,
            source = ChatListSource.Network,
            projectList = ProjectListUiState(source = ChatListSource.Network),
            indicators = Indicators(emptyMap(), emptyMap()),
            pendingRowActions = pendingRowActions,
        )

    protected fun networkList(vararg threads: ConfirmedChat) = networkList(threads.toList())

    protected fun projectList(vararg threads: ConfirmedChat) =
        ChatListUiState(
            threads = threads.toList(),
            confirmedAt = 100L,
            source = ChatListSource.Network,
            projectList =
                ProjectListUiState(
                    rows =
                        listOf(
                            ConfirmedProject(
                                MENU_PROJECT,
                                "Research",
                                MENU_TEST_DATE,
                                MENU_TEST_DATE,
                            ),
                        ),
                    phase = ChatReadPhase.Ready,
                    source = ChatListSource.Network,
                    hasArchiveMetadata = true,
                ),
        )

    protected fun showProjectList(
        initial: ChatListUiState,
        expectedAction: ChatRowAction? = null,
        fontScale: Float = 1f,
        newChat: (String?) -> Unit = {},
        open: (ConfirmedChat) -> Unit = {},
        performRowAction: ((MutableState<ChatListUiState>) -> (String, ChatRowAction) -> Boolean)? =
            null,
    ): MutableState<ChatListUiState> {
        val state = mutableStateOf(initial)
        setChatListContent(
            state,
            expandProjects = initial.projects.map { it.id }.toSet(),
            fontScale = fontScale,
            newChat = newChat,
            open = open,
            performRowAction =
                performRowAction?.invoke(state) ?: archiveOnSwipe(state, expectedAction),
        )
        return state
    }

    protected fun listWithPins(extraRows: Int = 0, childProject: String? = MENU_PROJECT) =
        projectList(
            *Array(9) { pin("pin-$it", "Pin $it", projectId = MENU_PROJECT) },
            chat(MENU_CHAT_A, "Child", projectId = childProject),
            chat(MENU_CHAT_B, "Next"),
            *Array(extraRows) { chat("next-$it", "Next $it") },
        )

    protected fun showListEnd(
        initial: ChatListUiState = listWithPins(),
    ): MutableState<ChatListUiState> {
        val state = showProjectList(initial, expectedAction = ChatRowAction.Archive)
        chatList().performScrollToKey(initial.threads.last().id)
        return state
    }

    protected fun showProjectPair(
        upper: ConfirmedChat,
        filter: ChatListFilter = ChatListFilter.Inbox,
        extraRows: Int = 8,
    ): MutableState<ChatListUiState> {
        val archived = filter == ChatListFilter.Archived
        return showProjectList(
            projectList(
                    upper.copy(projectId = MENU_PROJECT),
                    chat(MENU_CHAT_A, "Child", projectId = MENU_PROJECT, archived = archived),
                    chat(MENU_CHAT_B, "Next", archived = archived),
                    *Array(extraRows) { chat("next-$it", "Next $it", archived = archived) },
                )
                .copy(filter = filter),
        )
    }

    protected fun scrollFromChatTop(id: String, distance: Dp) {
        val list = chatList().performScrollToKey(id)
        val pixels = with(compose.density) { distance.toPx() }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, pixels)) }
        assertEquals(list.bounds().top - distance, boundsOf(id).top)
    }

    protected fun swipeAndTrackNextRow(
        first: String = MENU_CHAT_A,
        interruptAt: Int = 7,
        onFrame: (() -> Unit)? = null,
        duringExit: ((advanceFrames: (Int) -> Unit) -> Unit)? = null,
    ): List<Dp> {
        val next = chatNode(MENU_CHAT_B)
        return compose.runWithManualClockResult {
            chatNode(first).swipeLeft()
            val positions = mutableListOf<Dp>()
            fun advanceFrames(count: Int) {
                repeat(count) {
                    compose.mainClock.advanceTimeByFrame()
                    positions.add(next.bounds().top)
                    onFrame?.invoke()
                }
            }
            if (duringExit != null) {
                advanceFrames(interruptAt)
                duringExit(::advanceFrames)
            }
            advanceFrames(20)
            positions
        }
    }

    protected fun assertMonotonic(message: String, values: List<Dp>, check: (Dp, Dp) -> Boolean) {
        assertTrue(message, values.zipWithNext().all { (a, b) -> check(a, b) })
    }

    protected fun assertMonotonicReturn(
        positions: List<Dp>,
        check: (List<Dp>) -> Unit = {},
    ) {
        val returning = positions.drop(positions.indexOf(positions.min()))
        assertMonotonic("Unexpected reversal: $positions", returning) { a, b -> a <= b }
        check(returning)
    }

    protected fun assertSmoothClose(positions: List<Dp>, target: Dp) {
        assertEquals(target, positions.last())
        assertMonotonic("Expected continuous motion: $positions", positions) { a, b -> a >= b }
        assertTrue(
            "Expected a smooth landing: $positions",
            positions.any { it > target && it <= target + 4.dp },
        )
    }

    @Composable
    private fun ChatListTestTheme(
        fontScale: Float,
        layoutDirection: LayoutDirection? = null,
        animationScale: Float? = null,
        content: @Composable () -> Unit,
    ) {
        val platformScale = remember(animationScale) { animationScale?.let(::mutableFloatStateOf) }
        val outer = buildList {
            add(LocalDensity provides Density(LocalDensity.current.density, fontScale))
            if (layoutDirection != null) add(LocalLayoutDirection provides layoutDirection)
        }
        CompositionLocalProvider(*outer.toTypedArray()) {
            OkouTheme {
                if (platformScale != null) {
                    CompositionLocalProvider(
                        LocalPlatformAnimationScale provides platformScale,
                        content = content,
                    )
                } else {
                    content()
                }
            }
        }
    }

    protected fun setChatListContent(
        uiState: State<ChatListUiState>,
        chatActionsEnabled: State<Boolean> = mutableStateOf(true),
        newChatEnabled: State<Boolean> = mutableStateOf(true),
        performRowAction: (String, ChatRowAction) -> Boolean = { _, _ -> false },
        expandProjects: Set<String> = emptySet(),
        newChat: (String?) -> Unit = {},
        fontScale: Float = 1f,
        layoutDirection: LayoutDirection? = null,
        animationScale: Float? = null,
        open: (ConfirmedChat) -> Unit = {},
    ) {
        compose.setContent {
            ChatListTestTheme(fontScale, layoutDirection, animationScale) {
                val listState = rememberLazyListState()
                chatListState = listState
                val undoReturnFocus = remember { DirectoryReturnFocus() }
                ChatListScreen(
                    state = uiState.value,
                    composer = null,
                    open = open,
                    provisionalChats = uiState.value.acceptedNewChats,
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
                    projectExpansion = null,
                    listState = listState,
                    undoReturnFocus = undoReturnFocus,
                    newChat = newChat,
                    showInbox = {},
                    selectedChatId = null,
                    wide = false,
                    newChatEnabled = newChatEnabled.value,
                    chatActionsEnabled = chatActionsEnabled.value,
                    cachedRowsOpen = false,
                    startupSyncStale = false,
                    startupPending = false,
                    startupRecovery = null,
                    expandProjects = expandProjects,
                    feedback = {},
                )
            }
        }
    }

    protected fun pin(
        id: String = MENU_CHAT_C,
        title: String = "Pin",
        projectId: String? = null,
        archived: Boolean = false,
    ) = chat(id, title, pinnedAt = MENU_TEST_DATE, projectId = projectId, archived = archived)

    protected fun chat(
        id: String,
        title: String,
        pinnedAt: String? = null,
        pinOrder: String? = null,
        projectId: String? = null,
        archived: Boolean = false,
        muted: Boolean = false,
    ) =
        ConfirmedChat(
            id = id,
            projectId = projectId,
            title = title,
            createdAt = MENU_TEST_DATE,
            updatedAt = MENU_TEST_DATE,
            sortAt = MENU_TEST_DATE,
            pinnedAt = pinnedAt,
            archived = archived,
            muted = muted,
            renamedAt = null,
            pinOrder = pinOrder,
        )
}
