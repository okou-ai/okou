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
import ai.okou.android.chat.ChatStatusSheet
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.chat.ConfirmedProject
import ai.okou.android.chat.ProjectListUiState
import ai.okou.android.chat.ProvisionalChat
import ai.okou.android.updates.UpdateToolbarAction
import android.view.KeyEvent as AndroidKeyEvent
import android.view.MotionEvent
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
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
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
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
import androidx.compose.ui.unit.DpRect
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
import org.robolectric.annotation.GraphicsMode

internal const val MENU_TEST_DATE = "2026-12-06T00:00:00.000Z"
internal const val MENU_CHAT_A = "11111111-1111-4111-8111-111111111111"
internal const val MENU_CHAT_B = "22222222-2222-4222-8222-222222222222"
internal const val MENU_CHAT_C = "44444444-4444-4444-8444-444444444444"
internal const val MENU_PROJECT = "33333333-3333-4333-8333-333333333333"
internal const val EMPTY_PROJECT = "No chats yet"

/** How far a full swipe travels, as a share of the row: past the half where it commits. */
private const val FULL_SWIPE_SHARE = 0.85f

/** A drag from beside a list row's edge that clears half of a 400 dp window's row. */
internal const val FULL_DRAG_DP = 300

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListSwipeMotionTest : ChatListInteractionFixture() {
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
            advanceFrame()
            assertEquals(listOf(MENU_CHAT_A to ChatRowAction.Archive), requests)
            assertEquals(original, neighbor.bounds().top)
            advance(96)
            val during = neighbor.bounds().top
            assertTrue(during < original)
            advance(200)
            assertTrue(neighbor.bounds().top < during)
            outgoing.assertDoesNotExist()
        }
    }

    @Test
    fun archivingAPinPreservesOrClosesTheSeparator() {
        assertPinnedArchiveMotion(remainingPin = pin(title = "Remaining pin"))
        assertPinnedArchiveMotion(remainingPin = null)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun lastProjectChatLeavesTheEmptyLineAndTheWayToItsArchivedChats() {
        val child = chat(MENU_CHAT_A, "Draft", projectId = MENU_PROJECT)
        showProjectList(
            projectList(child, chat(MENU_CHAT_B, "Next")).copy(draftThreadIds = setOf(child.id)),
            fontScale = 2f,
        )
        val original = boundsOf(MENU_CHAT_A)
        val divider = projectsDivider()
        val positions = swipeAndTrackNextRow()
        val empty = emptyProjectLine().displayedBounds()
        val archived = text("Show archived chats").displayedBounds()
        assertEquals(original.top, empty.top)
        assertEquals(original.left, empty.left)
        assertEquals(empty.bottom, archived.top)
        assertEquals(archived.bottom + divider, positions.last())
        // The two lines open in the row's place, so the next row only ever moves down.
        assertMonotonic("Project handoff: $positions", positions) { a, b -> a <= b }
        assertTrue(positions.first() < original.bottom + divider + 24.dp)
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
        val target = pinRow.bounds().bottom + projectsDivider()
        val positions = swipeAndTrackNextRow {
            pinRow.performSemanticsAction(SemanticsActions.OnLongClick)
            advanceFrame()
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
            assertIdleEmpty("Departing header opened", destinations)
            header.assertDoesNotExist()
        }
        assertSmoothClose(positions, target)
        header.assertDoesNotExist()
    }

    @Test
    fun swipeHandoffSettlesWithoutBounceAcrossHeadersDividersAndProjects() {
        fun twoPins() =
            projectList(pin(title = "First"), pin(MENU_CHAT_A, "Second"), chat(MENU_CHAT_B, "Next"))
        fun onePin() =
            projectList(
                pin(projectId = MENU_PROJECT),
                chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next", projectId = MENU_PROJECT),
            )
        val ordinaryBelowPin =
            projectList(
                pin("pin", projectId = MENU_PROJECT),
                chat(MENU_CHAT_C, "First", projectId = MENU_PROJECT),
                chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next"),
            )
        val ordinaryList =
            projectList(
                chat(MENU_CHAT_C, "First"),
                chat(MENU_CHAT_A, "Second"),
                chat(MENU_CHAT_B, "Next"),
            )

        assertSwipeHandoff(archivedPair())
        assertSwipeHandoff(twoPins())
        assertSwipeHandoff(ordinaryBelowPin)
        assertSwipeHandoff(twoPins(), framesBeforeRollback = 1)
        assertSwipeHandoff(ordinaryList, framesBeforeRollback = 1)
        // Both rows are well into closing when the pin returns, so the next row comes back from
        // below; returned right after the second release, it settles from above.
        assertSwipeHandoff(onePin(), framesBeforeRollback = 2)
        assertSwipeHandoff(onePin())
    }

    @Test
    fun incomingChildTakesTheProjectSlotDuringArchiveAndRestore() {
        assertIncomingChild(ChatListFilter.Inbox)
        assertIncomingChild(ChatListFilter.Inbox, provisional = true)
        assertIncomingChild(ChatListFilter.Archived)
    }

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
        val end = original.bottom + projectsDivider()
        val positions = swipeAndTrackNextRow {
            pinRow.assertDoesNotExist()
            state.update {
                if (provisional)
                    copy(acceptedNewChats = listOf(ProvisionalChat(incoming.id, MENU_PROJECT)))
                else copy(threads = threads + incoming)
            }
        }
        if (archived) {
            assertTrue("Header should close: $positions", positions.min() < end)
            assertTrue("Extra archived row: $positions", positions.max() <= end)
            assertEquals(end, positions.last())
        } else {
            // The empty project starts opening below the row until the incoming child takes the
            // slot back; then the next row stands where it stood.
            assertEquals(end, positions.last())
            assertTrue("Incoming child: $positions", positions.all { it >= end })
        }
        assertEquals(original, chatNode(MENU_CHAT_C).displayedBounds())
        emptyProjectLine().assertDoesNotExist()
    }

    @Test
    fun syncRemovingTheOtherChildLeavesOneProjectActionDuringArchive() =
        assertPinRemovedDuringArchive()

    @Test
    fun syncDeletingTheLastSwipedChatKeepsTheProjectActionInPlace() {
        val state = showProjectPair(pin())
        val original = boundsOf(MENU_CHAT_C)
        val divider = projectsDivider()
        val positions =
            swipeBothThenSync(first = MENU_CHAT_C, second = MENU_CHAT_A) {
                state.updateThreads { rows -> rows.filterNot { it.id == MENU_CHAT_A } }
            }
        assertEquals(assertEmptyProjectInPlaceOf(original) + divider, positions.last())
    }

    @Test
    fun syncAddingAChatAfterTheLastChildRollsBackKeepsTheEarlierExitSmooth() {
        assertEarlierExitSurvivesSyncAfterLastChildRollback(ChatListFilter.Inbox)
        assertEarlierExitSurvivesSyncAfterLastChildRollback(ChatListFilter.Archived)
    }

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
        assertDisplayed(second, chatNode(incoming.id))
        assertTrue(
            "Expected earlier exit to keep shrinking after sync: $firstSizesAfterSync",
            firstSizesAfterSync.size >= 5,
        )
        assertMonotonicStep("Earlier exit height jumped after sync", firstSizesAfterSync, true)
        assertTrue(
            "Expected earlier exit to land smoothly: $firstSizesAfterSync",
            firstSizesAfterSync.any { it > 0.dp && it <= 4.dp },
        )
        if (!archived) assertSmoothClose(nextTopsAfterSync, originalNextTop)
        else assertEquals(originalNextTop, nextTopsAfterSync.last())
    }

    @Test
    fun overlappingPinAndOrdinaryExitsLeaveOnlyOneProjectAction() = assertOverlappingExits(pin())

    @Test
    fun returningChildKeepsTheNextRowStillAfterLanding() =
        assertReturningChildLanding(chat(MENU_CHAT_C, "Other child"), 0.dp, framesBeforeSync = 3)

    @Test
    fun archivingTheProjectDuringRestoreBringsBackChildHeaderAndSeparator() {
        assertProjectArchivedDuringRestore()
        assertProjectArchivedDuringRestore(withPin = true)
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
        val end = original.bottom + projectsDivider()
        val positions = swipeAndTrackNextRow {
            assertMissing(row, emptyProjectLine())
            state.setOnIdle(initial)
        }
        // The empty project opens taller than the row it takes over, so the next row starts down
        // with it, then comes back to its place without passing it.
        val turn = positions.indexOf(positions.max())
        assertEquals(end, positions.last())
        assertMonotonic("Rollback: $positions", positions.take(turn + 1)) { a, b -> a <= b }
        assertMonotonic("Rollback: $positions", positions.drop(turn)) { a, b -> a >= b }
        assertTrue("Rollback: $positions", positions.max() - end < original.bottom - original.top)
        assertEquals(original, row.displayedBounds())
    }

    @Test
    fun provisionalChatKeepsTheProjectPopulatedWhenTheLastPinLeaves() {
        showProjectList(
            projectList(pin(MENU_CHAT_A, projectId = MENU_PROJECT), chat(MENU_CHAT_B, "Next"))
                .copy(acceptedNewChats = listOf(ProvisionalChat(MENU_CHAT_C, MENU_PROJECT))),
        )
        val original = boundsOf(MENU_CHAT_A)
        val divider = projectsDivider()
        assertSmoothClose(swipeAndTrackNextRow(), original.bottom + divider)
        assertEquals(original, chatNode(MENU_CHAT_C).displayedBounds())
        emptyProjectLine().assertDoesNotExist()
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
                down(centerRight - Offset(8.dp.toPx(), 0f))
                moveTo(centerRight - Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            advance(48)
            val release = row.bounds().left
            assertTrue(release < start)
            row.performTouchInput { up() }
            advance(96)
            val during = row.bounds().left
            assertTrue(
                "Expected return: $release, $during, $start",
                release < during && during < start,
            )
            row.swipeLeft(durationMillis = 48)
            advance(200)
            assertEquals(start, row.bounds().left)
            assertIdleEmpty("Return swipe opened", opened)
        }
        row.tap()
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
            advance(64)
            assertTrue(row.bounds().left < start)
            row.interruptReturnWithDrag(300) { assertEquals(start, row.bounds().left) }
            assertIdleEmpty("Short swipe return opened", opened)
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
        val action = emptyProjectLine()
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
            val starts =
                List(12) {
                    advanceFrame()
                    row.bounds().left
                }
            // The release reaches the row within its first frames; the return starts from there.
            val release = starts.indexOf(starts.min())
            val reach = (row.bounds().right - row.bounds().left) * FULL_SWIPE_SHARE
            assertTrue("In-place return: $starts", release <= 3)
            assertTrue("In-place return: $starts", restingStart - starts[release] >= reach - 24.dp)
            assertMonotonic("In-place return: $starts", starts.drop(release)) { a, b -> a <= b }
            assertTrue(
                "In-place return: $starts",
                starts.last() > starts[release] && starts.last() < restingStart,
            )
            assertEquals(neighborTop, neighbor.bounds().top)
            row.interruptReturnWithDrag(200)
            assertIdleEmpty("Muted swipe opened", opened)
            assertEquals(restingStart, row.bounds().left)
            assertEquals(neighborTop, neighbor.bounds().top)
        }
        row.tap()
        compose.runOnIdle { assertEquals(listOf(MENU_CHAT_A), opened) }
    }

    private fun assertIdleEmpty(message: String, values: List<*>) = compose.runOnIdle {
        assertTrue("$message $values", values.isEmpty())
    }

    private fun SemanticsNodeInteraction.interruptReturnWithDrag(
        settleMillis: Long,
        onSettled: () -> Unit = {},
    ) {
        performTouchInput { down(centerRight - Offset(8.dp.toPx(), 0f)) }
        advance(settleMillis)
        onSettled()
        performTouchInput {
            moveTo(centerRight - Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            up()
        }
    }
}

// The clipped list end depends on row heights, so measure them with real font metrics.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h320dp", application = TestOkouApplication::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class ChatListClippedSwipeTest : ChatListInteractionFixture() {
    @Test
    fun scrolledPinKeepsItsSeparatorWithTheEarlierPinOffscreen() =
        assertPinnedArchiveMotion(remainingPin = pin(title = "Earlier pin"), scrollToPin = true)

    @Test
    fun returningArchivedChatSettlesWithItsHeaderOffscreen() =
        assertSwipeHandoff(
            archivedPair(extraRows = 8),
            framesBeforeRollback = 1,
            clip = 12.dp,
            expectReturn = false,
        )

    @Test
    fun syncRemovingClippedOrOffscreenPinKeepsProjectActionAnchored() {
        assertPinRemovedDuringArchive(clip = MENU_CHAT_C)
        assertPinRemovedDuringArchive(clip = MENU_CHAT_A)
    }

    @Test
    fun syncedChatReplacesTheClippedPinDuringOverlappingExits() {
        val state = showProjectPair(pin())
        scrollFromChatTop(MENU_CHAT_C, 12.dp)
        val original = boundsOf(MENU_CHAT_C)
        val divider = projectsDivider()
        val incoming = chat("incoming", "Incoming", projectId = MENU_PROJECT)
        val positions =
            swipeBothThenSync(first = MENU_CHAT_A, second = MENU_CHAT_C) {
                state.updateThreads { it + incoming }
            }
        assertEquals(original, chatNode(incoming.id).displayedBounds())
        // The synced chat takes the project's place at once, before the empty state has opened.
        val end = original.bottom + divider
        val landed = positions.indexOf(end)
        assertTrue("Synced chat: $positions", positions.drop(landed).all { it == end })
        assertTrue("Synced chat: $positions", positions.all { it >= end })
        emptyProjectLine().assertDoesNotExist()
    }

    @Test
    fun overlappingClippedExitsKeepTheActionInPlace() {
        assertOverlappingExits(pin(), clipTop = true)
        assertOverlappingExits(chat(MENU_CHAT_C, "First"), clipTop = true)
    }

    @Test
    fun clippedHandoffHandlesLowerChatAndPinRollback() {
        reverseLowerChatFirst(restorePin = false)
        reverseLowerChatFirst(restorePin = true)
    }

    private fun reverseLowerChatFirst(restorePin: Boolean) {
        val state = showProjectPair(pin())
        val initial = state.value
        scrollFromChatTop(MENU_CHAT_C, 28.dp)
        val pin = chatNode(MENU_CHAT_C)
        val lower = chatNode(MENU_CHAT_A)
        val originalPin = pin.bounds()
        val originalLower = lower.bounds()
        val divider = projectsDivider()
        val positions =
            swipeAndTrackNextRow(interruptAt = 5) { advanceFrames ->
                pin.swipeLeft(durationMillis = 48)
                advanceFrames(4)
                assertMissing(pin, lower)
                compose.runOnIdle { state.setArchived(MENU_CHAT_A, false) }
                if (restorePin) {
                    advanceFrames(12)
                    state.setOnIdle(initial)
                }
            }
        val restored = lower.displayedBounds()
        val end = restored.bottom + divider
        assertEquals(end, positions.last())
        if (restorePin) {
            assertEquals(originalPin, pin.displayedBounds())
            assertEquals(originalLower, restored)
        } else {
            assertEquals(listTop(), restored.top)
            assertTrue("Expected a reversal: $positions", positions.min() < end)
            assertClosesOverEmptyProject(positions, end)
        }
    }

    @Test
    fun returningChildKeepsTheNextRowStillWhenThePinIsClipped() =
        assertReturningChildLanding(pin(), 1.dp, framesBeforeSync = 5)

    @Test
    fun upperPinExitAndReturnHandleClippedOffsetsAndSeparators() {
        swipeUpperPinFirst(clip = 1.dp, reversePin = true)
        swipeUpperPinFirst(clip = 12.dp, reversePin = true, framesBeforeSync = 7)
        swipeUpperPinFirst(clip = 28.dp, reversePin = true)
        swipeUpperPinFirst(clip = (-12).dp, reversePin = true)
        swipeUpperPinFirst(clip = 12.dp, reversePin = false)
    }

    private fun swipeUpperPinFirst(clip: Dp, reversePin: Boolean, framesBeforeSync: Int = 5) {
        val state = showProjectPair(pin())
        scrollFromChatTop(MENU_CHAT_C, clip)
        val pin = chatNode(MENU_CHAT_C)
        val action = emptyProjectLine()
        val original = pin.bounds()
        val listTop = listTop()
        val divider = projectsDivider()
        val positions =
            swipeBothThenSync(MENU_CHAT_C, MENU_CHAT_A, framesBeforeSync) {
                if (reversePin) state.setArchived(MENU_CHAT_C, false)
            }
        chatNode(MENU_CHAT_A).assertDoesNotExist()
        if (reversePin) {
            assertClosesOverEmptyProject(positions, original.bottom + divider)
            assertEquals(original, pin.displayedBounds())
            action.assertDoesNotExist()
        } else {
            assertEquals(listTop, action.displayedBounds().top)
            val end = text("Show archived chats").displayedBounds().bottom + divider
            assertEquals(end, positions.last())
            assertMonotonicReturn(positions)
            pin.assertDoesNotExist()
        }
    }

    @Test
    fun clippedRollbackRestoresRowsSeparatorsAndHeadersAcrossListEnd() {
        assertClippedRollback(ChatListFilter.Inbox, scrollFromTop = 18.dp)
        assertClippedRollback(ChatListFilter.Inbox, scrollFromTop = (-4).dp)
        assertClippedRollback(ChatListFilter.Archived, scrollFromTop = (-24).dp)
        assertClippedRollback(ChatListFilter.Archived, scrollFromTop = (-4).dp, nearEnd = true)
        assertClippedRollback(
            ChatListFilter.Inbox,
            scrollFromTop = (-4).dp,
            nearEnd = true,
            addPin = true,
        )
    }

    @Test
    fun clippedHeaderShrinksSmoothlyAcrossListEndWithoutRecompositionJump() {
        val state = showProjectPair(pin(), ChatListFilter.Archived, extraRows = 2)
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
        assertMonotonicStep("Clipped header height must shrink monotonically", sizes, true)
        assertMonotonicStep("Clipped header offset must advance smoothly", offsets, false)
    }

    @Test
    fun userScrollAndTouchDragDuringShrinkStayInControlOnRollback() {
        assertUserScrollDuringShrinkPreserved(useTouchDrag = false)
        assertUserScrollDuringShrinkPreserved(useTouchDrag = true)
    }

    @Test
    // A shorter page clips the header at the list end by more than the first frames of an exit.
    @Config(qualifiers = "en-rUS-w400dp-h348dp")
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
        assertMonotonic("Clipped header oscillated: $rollbackOffsets", rollbackOffsets) { a, b ->
            b <= a
        }
        assertEquals(initialHeader.offset.toDp(), rollbackOffsets.last())
        assertEquals(originalFirst, firstRow.displayedBounds())
    }

    @Test
    fun lateBoundClippedPinExitsSmoothlyWhileLowerChatReversesAtListEnd() {
        val state = showProjectPair(pin(), ChatListFilter.Inbox, extraRows = 2)
        // Scroll to the list end, where the pin is the clipped first row.
        chatList().performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, 320f)) }
        compose.waitForIdle()
        assertTrue(!chatListState.canScrollForward)
        val initialPin = requireVisibleItem(MENU_CHAT_C)
        assertTrue("Expected clipped pin: ${initialPin.offset}", initialPin.offset < 0)
        val pinRow = chatNode(MENU_CHAT_C)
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
                "Expected list end to shift clipped pin into view (${initialPin.offset} -> ${shiftedPin.offset})",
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
        chatNode(MENU_CHAT_A).assertIsDisplayed()
    }

    @Test
    fun archivingTheProjectDuringRestoreKeepsTheClippedChildInView() =
        assertProjectArchivedDuringRestore(clip = 12.dp)

    @Test
    fun archiveRollbackPreservesListEndAndOffsets() {
        assertRollbackAtEnd()
        assertRollbackAtEnd(distanceFromEnd = 12.dp)
        val clipped = showListEnd(listWithPins(extraRows = 3))
        assertTrue(boundsOf(MENU_CHAT_A).top < listTop())
        assertRollbackAtEnd(state = clipped)
    }

    @Test
    fun archiveRollbackTracksSyncPinChangesAtListEnd() {
        assertRollbackAtEnd { prependNewPin(it) }
        val pinAtEnd = showListEnd()
        assertTrue(chatNode("pin-6").displayedBounds().top < listTop())
        assertRollbackAtEnd(state = pinAtEnd) { rows -> rows.filterNot { it.id == "pin-6" } }
        // Near enough to the end that the removed pin is still clipped by the page's top.
        assertRollbackAtEnd(distanceFromEnd = 4.dp) { rows -> rows.filterNot { it.id == "pin-6" } }
        assertRollbackAtEnd(distanceFromEnd = 12.dp) { rows -> rows.drop(1) }

        val empty = project("empty", "Empty")
        val list = listWithPins(extraRows = 2, childProject = null)
        val withEmpty =
            showListEnd(
                list.copy(projectList = list.projectList.copy(rows = list.projects + empty)),
            )
        assertTrue(emptyProjectLine().displayedBounds().top < listTop())
        assertRollbackAtEnd(distanceFromEnd = 12.dp, state = withEmpty) { prependNewPin(it) }
    }

    @Test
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
                assertMissing(pin, chatNode(MENU_CHAT_A))
                state.setOnIdle(initial)
            }
        assertTrue("End of list: $positions", positions.all { it == end })
        assertEquals(original, pin.displayedBounds())
    }

    private fun prependNewPin(rows: List<ConfirmedChat>) =
        listOf(pin("new-pin", "New pin", projectId = MENU_PROJECT)) + rows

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
        // "Show all chats" ends every list but the inbox, so that list needs one row less.
        val endRows = if (filter == ChatListFilter.Inbox) 3 else 2
        val state = showProjectPair(pin(), filter, extraRows = if (nearEnd) endRows else 8)
        val initial = state.value
        scrollFromChatTop(MENU_CHAT_A, scrollFromTop)
        val firstVisible = chatListState.layoutInfo.visibleItemsInfo.first()
        val clippedKey = firstVisible.key
        assertTrue("Expected clipped top item: ${firstVisible.offset}", firstVisible.offset < 0)
        val clippedSizes = mutableListOf<Dp>()
        val clippedOffsets = mutableListOf<Dp>()
        val row = chatNode(MENU_CHAT_A)
        val original = row.bounds()
        val divider = projectsDivider()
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
                    state.setOnIdle(initial.copy(threads = prependNewPin(initial.threads)))
                }
            }
        val lowest = positions.min()
        assertTrue("Expected a reversal: $positions", lowest < original.bottom + divider)
        if (nearEnd) {
            // The next row rests on the list's end while the rows above it go on closing, and
            // never passes its place in the closed list.
            val exit =
                positions.take(positions.lastIndexOf(lowest) + 1).dropWhile { it == positions[0] }
            assertTrue(
                "Expected the list to reach its end: $positions",
                exit.zipWithNext().any { (a, b) -> a == b },
            )
            assertTrue(
                "Passed the closed list: $positions",
                lowest >= original.top + divider - 1.dp,
            )
            assertMonotonicReturn(positions)
        }
        val minSizeIndex = clippedSizes.indexOf(clippedSizes.min())
        assertMonotonicStep(
            "Clipped item shrank abruptly",
            clippedSizes.take(minSizeIndex + 1),
            true,
        )
        assertMonotonicStep(
            "Clipped item expanded abruptly",
            clippedSizes.drop(minSizeIndex),
            false,
        )
        assertMonotonic("Clipped item offset teleported: $clippedOffsets", clippedOffsets) { a, b ->
            abs((b - a).value) <= 28f
        }
        assertEquals(original.bottom + divider, positions.last())
        assertEquals(original, row.displayedBounds())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListMenuStabilityTest : ChatListInteractionFixture() {
    @get:Rule val temporary = TemporaryFolder()

    private fun setKeyboardMenuContent(
        mode: (() -> InputMode)? = null,
        items: MutableList<WorkspaceMenuItem>.() -> Unit,
    ) {
        val manager =
            if (mode == null) WorkspaceKeyboardInputModeManager else testInputModeManager(mode)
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

    private fun assertClosesWithoutReopening(
        target: SemanticsNodeInteraction,
        hide: () -> Unit,
        restore: () -> Unit,
    ) {
        hide()
        target.assertDoesNotExist()
        restore()
        target.assertDoesNotExist()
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
        assertDisplayed(text("Pin chat"), text("Mark as unread"))

        // Background updates change chat B's actions without dismissing its open menu.
        uiState.update {
            copy(
                listPhase = ChatReadPhase.Ready,
                pendingRowActions = emptyMap(),
                indicators =
                    Indicators(
                        mapOf(MENU_CHAT_B to IndicatorsThreadsValue.UNREAD),
                        mapOf(MENU_CHAT_B to MENU_TEST_DATE),
                    ),
                projectList =
                    ProjectListUiState(rows = listOf(project()), source = ChatListSource.Network),
            )
        }
        assertDisplayed(text("Pin chat"), text("Mark as read"), text("Move to project"))

        // Same-group reorder finishing adds Pin into an already-open menu without closing it.
        uiState.update {
            copy(
                activePinOrderLocks =
                    mapOf(MENU_CHAT_A to ChatPinOrderLock(projectId = null, blocksUnpin = true)),
            )
        }
        text("Pin chat").assertDoesNotExist()
        text("Rename").assertIsDisplayed()

        uiState.update { copy(activePinOrderLocks = emptyMap()) }
        assertDisplayed(text("Pin chat"), text("Rename"))
    }

    @Test
    fun chatMenuFollowsTheSharedOrderUnderTheChatsName() {
        setChatListContent(
            mutableStateOf(
                projectList(chat(MENU_CHAT_A, "Weekly brief"))
                    .copy(indicators = Indicators(emptyMap(), emptyMap())),
            ),
        )
        longClickChat(MENU_CHAT_A)
        val menu = hasAnyAncestor(hasTestTag("workspace_popup"))
        val tops =
            listOf(
                    "Weekly brief",
                    "Pin chat",
                    "Rename",
                    "Move to project",
                    "Status",
                    "Mute chat",
                    "Mark as unread",
                    "Archive chat",
                    "Delete chat",
                )
                .map { compose.onNode(hasText(it) and menu).displayedBounds().top }
        assertMonotonic("Menu order: $tops", tops) { a, b -> a < b }
        // Archiving and deleting stand apart from the rest and from each other.
        val gaps = tops.zipWithNext { a, b -> b - a }
        assertEquals(gaps[1], gaps[4])
        assertTrue(gaps[6] > gaps[1])
        assertTrue(gaps[7] > gaps[1])
    }

    @Test
    fun anInboxWithOnlyArchivedChatsOffersThem() {
        val state = mutableStateOf(networkList())
        val filters = mutableListOf<ChatListFilter>()
        setChatListContent(state, selectFilter = { filters += it })
        text("Your chats will appear here.").assertIsDisplayed()
        text("Show archived chats").assertDoesNotExist()

        state.setOnIdle(networkList(chat(MENU_CHAT_A, "Old", archived = true)))
        text("Your inbox is empty").assertIsDisplayed()
        text("Your chats will appear here.").assertDoesNotExist()
        text("Show archived chats").performClick()
        compose.runOnIdle { assertEquals(listOf(ChatListFilter.Archived), filters) }
    }

    @Test
    fun everyOtherFilterEndsWithTheWayBackToAllChats() {
        val filters = mutableListOf<ChatListFilter>()
        val state =
            mutableStateOf(
                networkList(
                    listOf(chat(MENU_CHAT_A, "Old", archived = true)),
                    filter = ChatListFilter.Archived,
                ),
            )
        setChatListContent(state, selectFilter = { filters += it })
        val showAll = text("Show all chats")
        assertEquals(boundsOf(MENU_CHAT_A).bottom, showAll.displayedBounds().top)
        showAll.performClick()
        compose.runOnIdle { assertEquals(listOf(ChatListFilter.Inbox), filters) }
        state.setOnIdle(networkList(chat(MENU_CHAT_A, "Current")))
        showAll.assertDoesNotExist()
    }

    @Test
    fun chatStatusRequiresARealTitleWhileManualRenameRemainsAvailable() {
        val uiState = mutableStateOf(networkList(chat(MENU_CHAT_A, " ")))
        setChatListContent(uiState)
        longClickChat(MENU_CHAT_A)
        text("Rename").assertIsDisplayed()
        text("Status").assertDoesNotExist()
        uiState.setOnIdle(networkList(chat(MENU_CHAT_A, " \uFEFF ")))
        text("Rename").assertIsDisplayed()
        text("Status").assertDoesNotExist()
        uiState.setOnIdle(networkList(chat(MENU_CHAT_A, "Chat A")))
        text("Status").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h400dp")
    fun emojiOnlyTitleCanBeReplacedButNeverClearedAtLargeFontSize() {
        var chosen: String? = null
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(LocalDensity.current.density, 2f),
            ) {
                OkouTheme {
                    ChatStatusSheet(
                        title = "\uFEFF🚀\uFEFF",
                        enabled = true,
                        pending = null,
                        snackbar = remember { SnackbarHostState() },
                        dismiss = {},
                        select = { chosen = it },
                    )
                }
            }
        }
        text("Shipped").assertIsDisplayed()
        text("Clear status").assertDoesNotExist()
        text("Watching").assertIsDisplayed().performClick()
        assertEquals("👀", chosen)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w320dp-h180dp")
    fun chatStatusKeepsChoicesReachableInAnUltraShortWindowAtLargeFontSize() =
        withTouchModeDisabled {
            withTestFontScale(2f) {
                var chosen: String? = null
                compose.setContent {
                    OkouTheme {
                        ChatStatusSheet(
                            title = "🚀",
                            enabled = true,
                            pending = null,
                            snackbar = remember { SnackbarHostState() },
                            dismiss = {},
                            select = { chosen = it },
                        )
                    }
                }
                val last = text("Shipped").assertIsDisplayed().assertIsFocused()
                last.performKeyInput { pressKey(Key.DirectionUp) }
                text("Watching").assertIsDisplayed().assertIsFocused().performKeyInput {
                    pressKey(Key.Enter)
                }
                assertEquals("👀", chosen)
            }
        }

    @Test
    fun chatRowMenuClosesWithoutReopeningWhenRowBecomesPendingOrIneligible() {
        val uiState = mutableStateOf(networkList(chat(MENU_CHAT_A, "Chat A")))
        val chatActionsEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled = chatActionsEnabled)
        val pin = text("Pin chat")
        longClickChat(MENU_CHAT_A)
        pin.assertIsDisplayed()
        assertClosesWithoutReopening(
            pin,
            {
                uiState.update {
                    copy(pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Mute))
                }
            },
            { uiState.update { copy(pendingRowActions = emptyMap()) } },
        )

        longClickChat(MENU_CHAT_A)
        pin.assertIsDisplayed()
        assertClosesWithoutReopening(pin, { chatActionsEnabled.setOnIdle(false) }) {
            chatActionsEnabled.setOnIdle(true)
        }
    }

    @Test
    fun projectRowMenuClosesWithoutReopeningWhenActionsBecomeUnavailable() {
        val uiState = mutableStateOf(projectList().copy(listPhase = ChatReadPhase.Ready))
        val chatActionsEnabled = mutableStateOf(true)
        val newChatEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled, newChatEnabled)
        fun setAvailable(enabled: Boolean) = compose.runOnIdle {
            chatActionsEnabled.value = enabled
            newChatEnabled.value = enabled
        }

        longClickText("Research")
        val rename = text("Rename").assertIsDisplayed()
        assertClosesWithoutReopening(rename, { setAvailable(false) }) { setAvailable(true) }
    }

    @Test
    fun archivedProjectCannotStartAChatInArchivedOrMuted() {
        val archivedProject = project(archived = true)
        val archived =
            projectList()
                .copy(
                    filter = ChatListFilter.Archived,
                    listPhase = ChatReadPhase.Ready,
                    projectList = projectList().projectList.copy(rows = listOf(archivedProject)),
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
        val newInProject = text("New chat")
        val projectRow = text("Research")
        text("No chats yet").assertIsDisplayed()
        newInProject.assertDoesNotExist()

        for (filterState in listOf(archived, muted)) {
            uiState.setOnIdle(filterState)
            projectRow.performTouchInput { swipe(center, center + Offset(100.dp.toPx(), 0f)) }
            compose.runOnIdle { assertTrue(newChats.isEmpty()) }
            longClickText("Research")
            newInProject.assertDoesNotExist()
            text("Restore project").assertIsDisplayed().performClick()
        }

        uiState.update {
            muted.copy(
                projectList =
                    archived.projectList.copy(
                        rows = listOf(archivedProject.copy(archived = false)),
                    ),
            )
        }
        longClickText("Research")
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
                Row {
                    WorkspaceToolbarActions(
                        showFilter = showFilter.value,
                        listState = remember(list) { mutableStateOf(list) },
                        selectFilter = if (filterEnabled.value) ({}) else null,
                        markAllRead = {},
                        update = update.value,
                        filterFocus = filterFocus,
                        openProjectCreation = if (filterEnabled.value) ({}) else null,
                    )
                }
            }
        }

        // Settings lives on the account avatar now; the header keeps one round list menu.
        val filter = tag("chat_list_filter")
        val markAllRead = text("Mark all as read")
        fun availableUpdate() = UpdateToolbarAction("Update available", activate = {})
        fun openFilter() {
            filter.performClick()
            markAllRead.assertIsDisplayed()
        }
        desc("Settings").assertDoesNotExist()
        desc("More actions").assertDoesNotExist()

        // The list menu stays open while an update appears beside it and clears again.
        openFilter()
        update.setOnIdle(availableUpdate())
        desc("Update available").assertIsDisplayed()
        markAllRead.assertIsDisplayed()
        update.setOnIdle(null)
        markAllRead.assertIsDisplayed()

        // Losing every choice closes the menu without reopening when they return.
        assertClosesWithoutReopening(markAllRead, { filterEnabled.setOnIdle(false) }) {
            filterEnabled.setOnIdle(true)
        }

        // Reopen it and verify leaving a filter-capable screen closes without reopening.
        openFilter()
        assertClosesWithoutReopening(markAllRead, { showFilter.setOnIdle(false) }) {
            showFilter.setOnIdle(true)
        }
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
        val popup = tag("workspace_popup")
        fun popupWindow() = testPopupWindows().single()
        fun pressSystemBack() = compose.runOnIdle {
            val window = popupWindow()
            for (action in listOf(AndroidKeyEvent.ACTION_DOWN, AndroidKeyEvent.ACTION_UP)) {
                assertTrue(
                    window.dispatchKeyEvent(AndroidKeyEvent(action, AndroidKeyEvent.KEYCODE_BACK)),
                )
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
                advanceFrame()
                compose.runOnUiThread { firstEnabled.value = false }
                advanceFrame()
                advanceFrame()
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
        fun openDeleteConfirm() {
            longClickChat(MENU_CHAT_A)
            text("Delete chat").performClick()
            confirmTitle.assertIsDisplayed()
        }

        // Concurrent optimistic delete hides the row while listPhase is Loading; rollback must not
        // zombie-reopen the dismissed dialog.
        openDeleteConfirm()
        assertClosesWithoutReopening(
            confirmTitle,
            {
                uiState.update {
                    copy(
                        threads = listOf(chatA.copy(hidden = true)),
                        listPhase = ChatReadPhase.Loading,
                    )
                }
            },
            { uiState.update { copy(threads = listOf(chatA), listPhase = ChatReadPhase.Ready) } },
        )

        // Disabling chat actions also closes an open DeleteChatDialog without reopening later.
        openDeleteConfirm()
        assertClosesWithoutReopening(confirmTitle, { chatActionsEnabled.setOnIdle(false) }) {
            chatActionsEnabled.setOnIdle(true)
        }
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
            val listState =
                mutableStateOf(
                    ChatListUiState(
                        projectList =
                            ProjectListUiState(
                                rows = listOf(project()),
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

            val deleteProject = text("Delete project?").assertIsDisplayed()
            // Leaving the chat list while projectsPhase is Loading clears confirmingProjectDelete.
            assertClosesWithoutReopening(
                deleteProject,
                {
                    showChatList.setOnIdle(false)
                    compose.runOnIdle { assertNull(confirmingProjectDelete.value) }
                },
            ) {
                showChatList.setOnIdle(true)
            }
        } finally {
            try {
                store.clear()
            } finally {
                runBlocking { cacheStore.close() }
            }
        }
    }
}

internal abstract class ChatListInteractionFixture : ComposeRuleFixture {
    private class MountedChatList(
        val id: Int,
        val uiState: State<ChatListUiState>,
        val chatActionsEnabled: State<Boolean>,
        val newChatEnabled: State<Boolean>,
        val performRowAction: (String, ChatRowAction) -> Boolean,
        val expandProjects: Set<String>,
        val newChat: (String?) -> Unit,
        val fontScale: Float,
        val layoutDirection: LayoutDirection?,
        val animationScale: Float?,
        val open: (ConfirmedChat) -> Unit,
        val selectFilter: (ChatListFilter) -> Unit,
    )

    @get:Rule override val compose = createComposeRule()

    protected lateinit var chatListState: LazyListState
    private var mountedList by mutableStateOf<MountedChatList?>(null)
    private var nextMountId = 0

    protected fun chatList() = tag("chat_list")

    protected fun chatNode(id: String) = tag("chat_$id")

    protected fun emptyProjectLine(useUnmergedTree: Boolean = false) =
        text(EMPTY_PROJECT, useUnmergedTree = useUnmergedTree)

    /**
     * As on iOS, an open project without chats shows its quiet line in the row's place, then the
     * way to its archived chats; the rows below land under the latter.
     */
    protected fun assertEmptyProjectInPlaceOf(row: DpRect): Dp {
        val empty = emptyProjectLine().displayedBounds()
        val archived = text("Show archived chats").displayedBounds()
        assertEquals(row.top, empty.top)
        assertEquals(row.left, empty.left)
        assertEquals(empty.bottom, archived.top)
        return archived.bottom
    }

    protected fun SemanticsNodeInteraction.bounds() = getUnclippedBoundsInRoot()

    protected fun boundsOf(id: String) = chatNode(id).bounds()

    protected fun SemanticsNodeInteraction.displayedBounds() = assertIsDisplayed().bounds()

    protected fun SemanticsNodeInteraction.tap() = performTouchInput { click() }

    protected fun listTop() = chatList().bounds().top

    protected fun longClickChat(id: String) {
        chatNode(id).performSemanticsAction(SemanticsActions.OnLongClick)
    }

    protected fun longClickText(label: String) {
        text(label).performSemanticsAction(SemanticsActions.OnLongClick)
    }

    protected fun assertDisplayed(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertIsDisplayed()
    }

    protected fun assertMissing(vararg nodes: SemanticsNodeInteraction) = nodes.forEach {
        it.assertDoesNotExist()
    }

    protected fun visibleItem(key: Any) =
        chatListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    protected fun requireVisibleItem(key: Any) =
        chatListState.layoutInfo.visibleItemsInfo.first { it.key == key }

    protected fun Int.toDp() = with(compose.density) { toDp() }

    /** As on iOS, a hairline closes the projects above the first chat outside them. */
    protected fun projectsDivider(): Dp = requireVisibleItem("projects_divider").size.toDp()

    /**
     * Without a [distance], a full swipe as on iOS: from beside the row's end edge past half its
     * width, so the release commits the first action. A [distance] drags that far from the centre.
     */
    protected fun SemanticsNodeInteraction.swipeLeft(
        distance: Dp? = null,
        durationMillis: Long? = null,
    ) = performTouchInput {
        val start = if (distance == null) centerRight - Offset(8.dp.toPx(), 0f) else center
        val end = start - Offset(distance?.toPx() ?: (width * FULL_SWIPE_SHARE), 0f)
        if (durationMillis != null) swipe(start, end, durationMillis = durationMillis)
        else swipe(start, end)
    }

    protected fun SemanticsNodeInteraction.swipeRight(
        distance: Dp? = null,
        durationMillis: Long? = null,
    ) = performTouchInput {
        val start = if (distance == null) centerLeft + Offset(8.dp.toPx(), 0f) else center
        val end = start + Offset(distance?.toPx() ?: (width * FULL_SWIPE_SHARE), 0f)
        if (durationMillis != null) swipe(start, end, durationMillis = durationMillis)
        else swipe(start, end)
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

    protected fun project(
        id: String = MENU_PROJECT,
        name: String = "Research",
        archived: Boolean = false,
    ) = ConfirmedProject(id, name, MENU_TEST_DATE, MENU_TEST_DATE, archived = archived)

    protected fun projectList(vararg threads: ConfirmedChat) =
        ChatListUiState(
            threads = threads.toList(),
            confirmedAt = 100L,
            source = ChatListSource.Network,
            projectList =
                ProjectListUiState(
                    rows = listOf(project()),
                    phase = ChatReadPhase.Ready,
                    source = ChatListSource.Network,
                    hasArchiveMetadata = true,
                ),
        )

    protected fun archivedPair(extraRows: Int = 0) =
        projectList(
                chat(MENU_CHAT_C, "First", projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_B, "Next", archived = true),
                *Array(extraRows) { chat("next-$it", "Next $it", archived = true) },
            )
            .copy(filter = ChatListFilter.Archived)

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
                    advanceFrame()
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

    protected fun swipeBothThenSync(
        first: String,
        second: String,
        framesBeforeSync: Int = 3,
        sync: () -> Unit,
    ): List<Dp> =
        swipeAndTrackNextRow(first = first, interruptAt = 5) { advanceFrames ->
            chatNode(second).swipeLeft(durationMillis = 48)
            advanceFrames(framesBeforeSync)
            assertMissing(chatNode(first), chatNode(second))
            compose.runOnIdle(sync)
        }

    protected fun assertPinnedArchiveMotion(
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
        // As on iOS, no line parts the pins from the rest; the pin on each row marks them. Their
        // boundary takes no space, kept or closed, so the neighbor takes the outgoing pin's place.
        assertEquals(outgoingBounds.bottom, originalTop)
        val expectedTop = outgoingBounds.top

        val positions = swipeAndTrackNextRow()
        assertTrue(
            "Expected a visible transition: $positions",
            positions.any { it > expectedTop && it < originalTop },
        )
        assertSmoothClose(positions, expectedTop)
        outgoing.assertDoesNotExist()
    }

    protected fun assertSwipeHandoff(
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
            assertMonotonicReturn(positions) {
                assertTrue("Expected a return from below $target: $positions", it.first() < target)
            }
        }
        assertEquals(original, first.displayedBounds())
        second.assertDoesNotExist()
    }

    protected fun assertPinRemovedDuringArchive(clip: String? = null) {
        val state = showProjectPair(pin())
        if (clip != null) scrollFromChatTop(clip, 12.dp)
        val first = boundsOf(clip ?: MENU_CHAT_C)
        val divider = projectsDivider()
        val positions = swipeAndTrackNextRow {
            chatNode(MENU_CHAT_A).assertDoesNotExist()
            state.update { copy(threads = threads.filterNot { it.id == MENU_CHAT_C }) }
        }
        val end =
            if (clip == MENU_CHAT_A) {
                // Only part of the outgoing child was still visible when sync removed the pin.
                assertTrue("Lost scroll anchor: $positions", positions.last() > listTop())
                text("Show archived chats").displayedBounds().bottom
            } else assertEmptyProjectInPlaceOf(first)
        assertEquals(end + divider, positions.last())
    }

    protected fun assertOverlappingExits(upper: ConfirmedChat, clipTop: Boolean = false) {
        showProjectPair(upper)
        if (clipTop) scrollFromChatTop(upper.id, 12.dp)
        val upperRow = chatNode(upper.id)
        val original = upperRow.bounds()
        val divider = projectsDivider()
        val positions =
            swipeAndTrackNextRow(interruptAt = 5) {
                chatNode(MENU_CHAT_A).assertDoesNotExist()
                upperRow.swipeLeft(durationMillis = 48)
            }
        assertEquals(assertEmptyProjectInPlaceOf(original) + divider, positions.last())
    }

    protected fun assertReturningChildLanding(
        upper: ConfirmedChat,
        clip: Dp,
        framesBeforeSync: Int,
    ) {
        val state = showProjectPair(upper)
        if (clip > 0.dp) scrollFromChatTop(MENU_CHAT_C, clip)
        val original = boundsOf(MENU_CHAT_C)
        val divider = projectsDivider()
        val positions =
            swipeBothThenSync(MENU_CHAT_A, MENU_CHAT_C, framesBeforeSync) {
                state.setArchived(MENU_CHAT_A, false)
            }
        val restored = chatNode(MENU_CHAT_A).displayedBounds()
        assertEquals(original.top + clip, restored.top)
        assertEquals(original.bottom + clip, restored.bottom)
        assertClosesOverEmptyProject(positions, restored.bottom + divider)
    }

    protected fun assertProjectArchivedDuringRestore(withPin: Boolean = false, clip: Dp = 0.dp) {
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
        val divider = projectsDivider()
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
            val boundary = divider + if (withPin || clip > 0.dp) original.bottom else original.top
            assertTrue(
                "Expected a gradual return: $positions",
                returning.any { it > returning.first() && it < boundary },
            )
        }
        assertEquals(original.bottom + divider, positions.last())
        assertEquals(original, row.displayedBounds())
    }

    protected fun assertMonotonic(message: String, values: List<Dp>, check: (Dp, Dp) -> Boolean) {
        assertTrue(message, values.zipWithNext().all { (a, b) -> check(a, b) })
    }

    protected fun assertMonotonicStep(message: String, values: List<Dp>, shrinking: Boolean) {
        assertMonotonic("$message: $values", values) { a, b ->
            if (shrinking) a >= b && a - b <= 24.dp else a <= b && b - a <= 24.dp
        }
    }

    protected fun assertMonotonicReturn(
        positions: List<Dp>,
        check: (List<Dp>) -> Unit = {},
    ) {
        val returning = positions.drop(positions.indexOf(positions.min()))
        assertMonotonic("Unexpected reversal: $positions", returning) { a, b -> a <= b }
        check(returning)
    }

    /**
     * The project empties, then a chat comes back: the next row follows the first exit, moves down
     * once with the opening empty state, and closes onto [target] without passing it.
     */
    protected fun assertClosesOverEmptyProject(positions: List<Dp>, target: Dp) {
        val dip = positions.zipWithNext().indexOfFirst { (a, b) -> b > a }.coerceAtLeast(0)
        val turn = dip + positions.drop(dip).let { it.indexOf(it.max()) }
        assertMonotonic("First exit: $positions", positions.take(dip + 1)) { a, b -> a >= b }
        assertMonotonic("Empty project: $positions", positions.subList(dip, turn + 1)) { a, b ->
            a <= b
        }
        // It opens one row taller than the chat it takes over.
        assertTrue("Empty project: $positions", positions[turn] <= positions.first() + 48.dp)
        assertSmoothClose(positions.drop(turn), target)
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

    @Composable
    private fun MountedList(mount: MountedChatList) {
        ChatListTestTheme(mount.fontScale, mount.layoutDirection, mount.animationScale) {
            val listState = rememberLazyListState()
            chatListState = listState
            val undoReturnFocus = remember { DirectoryReturnFocus() }
            ChatListScreen(
                state = mount.uiState.value,
                composer = null,
                open = mount.open,
                provisionalChats = mount.uiState.value.acceptedNewChats,
                openProvisional = {},
                performRowAction = mount.performRowAction,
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
                newChat = mount.newChat,
                selectFilter = mount.selectFilter,
                selectedChatId = null,
                wide = false,
                newChatEnabled = mount.newChatEnabled.value,
                chatActionsEnabled = mount.chatActionsEnabled.value,
                cachedRowsOpen = false,
                startupPending = false,
                startupRecovery = null,
                expandProjects = mount.expandProjects,
                feedback = {},
            )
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
        selectFilter: (ChatListFilter) -> Unit = {},
    ) {
        val next =
            MountedChatList(
                ++nextMountId,
                uiState,
                chatActionsEnabled,
                newChatEnabled,
                performRowAction,
                expandProjects,
                newChat,
                fontScale,
                layoutDirection,
                animationScale,
                open,
                selectFilter,
            )
        if (next.id == 1) {
            mountedList = next
            compose.setContent {
                mountedList?.let { mount -> key(mount.id) { MountedList(mount) } }
            }
        } else {
            compose.runOnIdle { mountedList = next }
            compose.waitForIdle()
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
