package ai.okou.android

import ai.okou.android.api.generated.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.api.generated.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.UpdateWorkflowRequest
import ai.okou.android.api.generated.WorkflowAutomation
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.api.generated.WorkflowDetailVisibility
import ai.okou.android.api.generated.Workflows
import ai.okou.android.api.generated.WorkspaceWorkflowAutomations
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
import ai.okou.android.workflows.RuleFields
import ai.okou.android.workflows.WorkflowEdit
import ai.okou.android.workflows.WorkflowEditSession
import ai.okou.android.workflows.WorkflowEditor
import ai.okou.android.workflows.WorkflowModel
import ai.okou.android.workflows.WorkflowService
import ai.okou.android.workflows.WorkflowState
import android.app.TimePickerDialog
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.SemanticsActions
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog

private const val MENU_TEST_DATE = "2026-12-06T00:00:00.000Z"
private const val MENU_CHAT_A = "11111111-1111-4111-8111-111111111111"
private const val MENU_CHAT_B = "22222222-2222-4222-8222-222222222222"
private const val MENU_CHAT_C = "44444444-4444-4444-8444-444444444444"
private const val MENU_PROJECT = "33333333-3333-4333-8333-333333333333"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListArchiveSwipeTest : ChatListInteractionFixture() {
    @Test
    fun archiveSwipeSubmitsOnReleaseAndClosesOnlyTheOutgoingSlot() {
        val first = chat(MENU_CHAT_A, "Chat A")
        val second = chat(MENU_CHAT_B, "Chat B")
        val initial =
            ChatListUiState(
                threads = listOf(first, second),
                confirmedAt = 100L,
                source = ChatListSource.Network,
            )
        val uiState = mutableStateOf(initial)
        val requests = mutableListOf<Pair<String, ChatRowAction>>()
        setChatListContent(
            uiState,
            performRowAction = { id, action ->
                requests += id to action
                uiState.value = initial.copy(threads = listOf(first.copy(archived = true), second))
                true
            },
        )
        val outgoing = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val neighbor = compose.onNodeWithTag("chat_$MENU_CHAT_B")
        val original = neighbor.getUnclippedBoundsInRoot().top
        compose.mainClock.autoAdvance = false
        try {
            outgoing.performTouchInput { swipe(center, center - Offset(96.dp.toPx(), 0f)) }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(listOf(MENU_CHAT_A to ChatRowAction.Archive), requests)
            assertEquals(original, neighbor.getUnclippedBoundsInRoot().top)
            compose.mainClock.advanceTimeBy(96)
            val during = neighbor.getUnclippedBoundsInRoot().top
            assertTrue(during < original)
            compose.mainClock.advanceTimeBy(200)
            assertTrue(neighbor.getUnclippedBoundsInRoot().top < during)
            outgoing.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    fun archivingTheBottomPinKeepsTheSeparatorAtFullHeight() {
        assertPinnedArchiveMotion(remainingPin = chat(MENU_CHAT_C, "Remaining pin", MENU_TEST_DATE))
    }

    @Test
    fun archivingTheOnlyPinClosesTheSeparatorWithTheRow() {
        assertPinnedArchiveMotion(remainingPin = null)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun scrolledPinKeepsItsSeparatorWithTheEarlierPinOffscreen() {
        assertPinnedArchiveMotion(
            remainingPin = chat(MENU_CHAT_C, "Earlier pin", MENU_TEST_DATE),
            scrollToPin = true,
        )
    }

    private fun assertPinnedArchiveMotion(
        remainingPin: ConfirmedChat?,
        scrollToPin: Boolean = false,
    ) {
        val pinned = chat(MENU_CHAT_A, "Outgoing pin", MENU_TEST_DATE)
        val ordinary = chat(MENU_CHAT_B, "Ordinary chat")
        val following = if (scrollToPin) List(8) { chat("next-$it", "Next $it") } else emptyList()
        val initial =
            ChatListUiState(
                threads = listOfNotNull(remainingPin, pinned, ordinary) + following,
                confirmedAt = 100L,
                source = ChatListSource.Network,
            )
        val uiState = mutableStateOf(initial)
        setChatListContent(
            uiState,
            performRowAction = { id, action ->
                assertEquals(MENU_CHAT_A to ChatRowAction.Archive, id to action)
                uiState.value =
                    initial.copy(
                        threads =
                            listOfNotNull(remainingPin, pinned.copy(archived = true), ordinary) +
                                following,
                    )
                true
            },
        )
        val outgoing = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val neighbor = compose.onNodeWithTag("chat_$MENU_CHAT_B")
        if (scrollToPin) {
            val list = compose.onNodeWithTag("chat_list").performScrollToIndex(2)
            assertEquals(
                list.getUnclippedBoundsInRoot().top,
                outgoing.getUnclippedBoundsInRoot().top,
            )
        }
        val outgoingBounds = outgoing.getUnclippedBoundsInRoot()
        val originalTop = neighbor.getUnclippedBoundsInRoot().top
        assertTrue(originalTop > outgoingBounds.bottom)
        val outgoingHeight = outgoingBounds.bottom - outgoingBounds.top
        val expectedTop =
            if (remainingPin == null) outgoingBounds.top else originalTop - outgoingHeight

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
        val child = chat(MENU_CHAT_A, "Draft").copy(projectId = MENU_PROJECT)
        val following = chat(MENU_CHAT_B, "Next")
        val state =
            mutableStateOf(projectList(child, following).copy(draftThreadIds = setOf(child.id)))
        val destinations = mutableListOf<String?>()
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            fontScale = 2f,
            newChat = { destinations += it },
            performRowAction = { _, _ ->
                state.value =
                    state.value.copy(threads = listOf(child.copy(archived = true), following))
                true
            },
        )
        val original = compose.onNodeWithTag("chat_$MENU_CHAT_A").getUnclippedBoundsInRoot()
        val title =
            compose.onNodeWithText("Draft", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val action = "New chat in this Project"
        val positions = swipeAndTrackNextRow()
        assertTrue("Project handoff: $positions", positions.all { it == original.bottom })
        val replacement = compose.onNodeWithText(action).assertIsDisplayed()
        assertEquals(original, replacement.getUnclippedBoundsInRoot())
        val label =
            compose.onNodeWithText(action, useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertEquals(title.left, label.left)
        assertEquals(title.top, label.top)
        replacement.performTouchInput { swipe(center, center - Offset(96.dp.toPx(), 0f)) }
        compose.runOnIdle {
            assertTrue("Swipe started a chat: $destinations", destinations.isEmpty())
        }
        replacement.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(MENU_PROJECT), destinations) }
    }

    @Test
    fun archivingTheLastOrdinaryChatClosesTheSeparatorAboveIt() {
        val pin = chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT)
        val child = chat(MENU_CHAT_A, "Ordinary").copy(projectId = MENU_PROJECT)
        val following = chat(MENU_CHAT_B, "Next")
        val state = mutableStateOf(projectList(pin, child, following))
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { _, _ ->
                state.value = projectList(pin, child.copy(archived = true), following)
                true
            },
        )
        val pinRow = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val target = pinRow.getUnclippedBoundsInRoot().bottom
        val positions = swipeAndTrackNextRow {
            pinRow.performSemanticsAction(SemanticsActions.OnLongClick)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("Unpin chat").assertIsDisplayed()
        }
        assertSmoothClose(positions, target)
        compose.onNodeWithText("Unpin chat").assertIsDisplayed()
    }

    @Test
    fun restoringTheLastArchivedMatchClosesItsProjectHeaderWithIt() {
        val child =
            chat(MENU_CHAT_A, "Archived child").copy(projectId = MENU_PROJECT, archived = true)
        val following = chat(MENU_CHAT_B, "Next").copy(archived = true)
        val state =
            mutableStateOf(projectList(child, following).copy(filter = ChatListFilter.Archived))
        val destinations = mutableListOf<String?>()
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            newChat = { destinations += it },
            performRowAction = { _, action ->
                assertEquals(ChatRowAction.Unarchive, action)
                state.value =
                    state.value.copy(threads = listOf(child.copy(archived = false), following))
                true
            },
        )
        val header = compose.onNodeWithText("Research")
        val target = header.getUnclippedBoundsInRoot().top
        val list = compose.onNodeWithTag("chat_list")
        val headerTop = target - list.getUnclippedBoundsInRoot().top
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
    fun reversingTheFirstRestoreKeepsTheArchivedProjectHeaderInPlace() {
        assertSwipeHandoff(archivedPair())
    }

    @Test
    fun reversingTheFirstOfTwoPinsKeepsTheDividerInPlace() {
        assertSwipeHandoff(twoPins())
    }

    @Test
    fun reversingAnOrdinaryChatBelowAPinKeepsTheDividerInPlace() {
        assertSwipeHandoff(
            projectList(
                chat("pin", "Pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT),
                chat(MENU_CHAT_C, "First").copy(projectId = MENU_PROJECT),
                chat(MENU_CHAT_A, "Second").copy(projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next"),
            ),
        )
    }

    @Test
    fun returningPinAndDividerSettleTogetherAfterTheSecondSwipeStarts() {
        assertSwipeHandoff(twoPins(), framesBeforeRollback = 1)
    }

    @Test
    fun returningChatSettlesWithoutABounceInAnOrdinaryList() {
        assertSwipeHandoff(
            projectList(
                chat(MENU_CHAT_C, "First"),
                chat(MENU_CHAT_A, "Second"),
                chat(MENU_CHAT_B, "Next"),
            ),
            framesBeforeRollback = 1,
        )
    }

    @Test
    fun returningPinSettlesWhileAnotherChildLeavesAPopulatedProject() {
        assertSwipeHandoff(onePin(), framesBeforeRollback = 2)
    }

    @Test
    fun dividerReturnsWithItsPinWhenTheSecondSwipeCommits() {
        // The only pin has already started closing the divider before the second release.
        assertSwipeHandoff(onePin(), expectReturn = true)
    }

    private fun onePin() =
        projectList(
            chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT),
            chat(MENU_CHAT_A, "Second").copy(projectId = MENU_PROJECT),
            chat(MENU_CHAT_B, "Next").copy(projectId = MENU_PROJECT),
        )

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningArchivedChatSettlesWithItsHeaderOffscreen() {
        assertSwipeHandoff(archivedPair(extraRows = 8), framesBeforeRollback = 1, clip = 12.dp)
    }

    private fun archivedPair(extraRows: Int = 0) =
        projectList(
                chat(MENU_CHAT_C, "First").copy(projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_A, "Second").copy(projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_B, "Next").copy(archived = true),
                *Array(extraRows) { chat("next-$it", "Next $it").copy(archived = true) },
            )
            .copy(filter = ChatListFilter.Archived)

    private fun twoPins() =
        projectList(
            chat(MENU_CHAT_C, "First", MENU_TEST_DATE),
            chat(MENU_CHAT_A, "Second", MENU_TEST_DATE),
            chat(MENU_CHAT_B, "Next"),
        )

    private fun assertSwipeHandoff(
        initial: ChatListUiState,
        framesBeforeRollback: Int = 0,
        clip: Dp = 0.dp,
        expectReturn: Boolean = framesBeforeRollback > 0,
    ) {
        val state = mutableStateOf(initial)
        fun setArchived(id: String, archived: Boolean) {
            state.value =
                state.value.copy(
                    threads =
                        state.value.threads.map {
                            if (it.id == id) it.copy(archived = archived) else it
                        },
                )
        }
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { id, action ->
                setArchived(id, action == ChatRowAction.Archive)
                true
            },
        )
        if (clip > 0.dp) scrollFromChatTop(MENU_CHAT_C, clip)
        val first = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val second = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val next = compose.onNodeWithTag("chat_$MENU_CHAT_B")
        val original = first.getUnclippedBoundsInRoot()
        val target = next.getUnclippedBoundsInRoot().top - (original.bottom - original.top)
        val positions =
            swipeAndTrackNextRow(first = MENU_CHAT_C, interruptAt = 5) { advance ->
                second.performTouchInput {
                    swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 48)
                }
                advance(framesBeforeRollback)
                compose.runOnIdle {
                    setArchived(MENU_CHAT_C, initial.filter == ChatListFilter.Archived)
                }
            }
        if (!expectReturn) assertSmoothClose(positions, target)
        else {
            assertEquals(target, positions.last())
            val lowest = positions.min()
            assertTrue(lowest < target)
            val returning = positions.drop(positions.indexOf(lowest))
            assertTrue(
                "Unexpected reversal: $positions",
                returning.zipWithNext().all { (a, b) -> a <= b },
            )
        }
        assertEquals(original, first.assertIsDisplayed().getUnclippedBoundsInRoot())
        second.assertDoesNotExist()
    }

    @Test
    fun syncedChatTakesTheProjectSlotDuringArchive() {
        assertIncomingChild(ChatListFilter.Inbox)
    }

    @Test
    fun provisionalChatTakesTheProjectSlotDuringArchive() {
        assertIncomingChild(ChatListFilter.Inbox, provisional = true)
    }

    @Test
    fun syncedChatTakesTheProjectSlotDuringRestore() {
        assertIncomingChild(ChatListFilter.Archived)
    }

    private fun assertIncomingChild(filter: ChatListFilter, provisional: Boolean = false) {
        val archived = filter == ChatListFilter.Archived
        val pin =
            chat(MENU_CHAT_A, "Pin", MENU_TEST_DATE)
                .copy(projectId = MENU_PROJECT, archived = archived)
        val incoming =
            chat(MENU_CHAT_C, "Incoming").copy(projectId = MENU_PROJECT, archived = archived)
        val following = chat(MENU_CHAT_B, "Next").copy(archived = archived)
        val state = mutableStateOf(projectList(pin, following).copy(filter = filter))
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { _, action ->
                state.value =
                    state.value.copy(
                        threads =
                            listOf(pin.copy(archived = action == ChatRowAction.Archive), following),
                    )
                true
            },
        )
        val pinRow = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val original = pinRow.getUnclippedBoundsInRoot()
        val positions = swipeAndTrackNextRow {
            pinRow.assertDoesNotExist()
            compose.runOnIdle {
                state.value =
                    if (provisional)
                        state.value.copy(
                            acceptedNewChats = listOf(ProvisionalChat(incoming.id, MENU_PROJECT)),
                        )
                    else state.value.copy(threads = state.value.threads + incoming)
            }
        }
        if (archived) {
            assertTrue("Header should close: $positions", positions.min() < original.bottom)
            assertTrue("Extra archived row: $positions", positions.max() <= original.bottom)
            assertEquals(original.bottom, positions.last())
        } else assertTrue("Incoming child: $positions", positions.all { it == original.bottom })
        val row = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        assertEquals(original, row.assertIsDisplayed().getUnclippedBoundsInRoot())
        compose.onNodeWithText("New chat in this Project").assertDoesNotExist()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListInterruptedSwipeTest : ChatListInteractionFixture() {
    @Test
    fun syncRemovingTheOtherChildLeavesOneProjectActionDuringArchive() {
        assertPinRemovedDuringArchive()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun syncRemovingTheClippedPinKeepsTheActionAtItsOffset() {
        assertPinRemovedDuringArchive(clip = MENU_CHAT_C)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun syncRemovingTheOffscreenPinKeepsTheNextChatVisible() {
        assertPinRemovedDuringArchive(clip = MENU_CHAT_A)
    }

    private fun assertPinRemovedDuringArchive(clip: String? = null) {
        val state = showProjectPair(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE))
        if (clip != null) scrollFromChatTop(clip, 12.dp)
        val first = compose.onNodeWithTag("chat_${clip ?: MENU_CHAT_C}").getUnclippedBoundsInRoot()
        val positions = swipeAndTrackNextRow {
            compose.onNodeWithTag("chat_$MENU_CHAT_A").assertDoesNotExist()
            compose.runOnIdle {
                state.value =
                    state.value.copy(
                        threads = state.value.threads.filterNot { it.id == MENU_CHAT_C },
                    )
            }
        }
        val action =
            compose
                .onNodeWithText("New chat in this Project")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        if (clip == MENU_CHAT_A) {
            // Only part of the outgoing child was still visible when sync removed the pin.
            assertTrue(
                "Lost scroll anchor: $positions",
                positions.last() >
                    compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot().top,
            )
            assertTrue(positions.last() < first.bottom)
        } else assertEquals(first, action)
        assertEquals(action.bottom, positions.last())
        assertTrue("Empty Project: $positions", positions.zipWithNext().all { (a, b) -> a >= b })
    }

    @Test
    fun syncDeletingTheLastSwipedChatKeepsTheProjectActionInPlace() {
        val state = showProjectPair(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE))
        val original = compose.onNodeWithTag("chat_$MENU_CHAT_C").getUnclippedBoundsInRoot()
        val positions =
            swipeBothThenSync(first = MENU_CHAT_C, second = MENU_CHAT_A) {
                state.value =
                    state.value.copy(
                        threads = state.value.threads.filterNot { it.id == MENU_CHAT_A },
                    )
            }
        val action = compose.onNodeWithText("New chat in this Project").assertIsDisplayed()
        assertEquals(original, action.getUnclippedBoundsInRoot())
        assertSmoothClose(positions, original.bottom)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun syncedChatReplacesTheClippedPinDuringOverlappingExits() {
        val state = showProjectPair(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE))
        scrollFromChatTop(MENU_CHAT_C, 12.dp)
        val original = compose.onNodeWithTag("chat_$MENU_CHAT_C").getUnclippedBoundsInRoot()
        val incoming = chat("incoming", "Incoming").copy(projectId = MENU_PROJECT)
        val positions =
            swipeBothThenSync(first = MENU_CHAT_A, second = MENU_CHAT_C) {
                state.value = state.value.copy(threads = state.value.threads + incoming)
            }
        val row = compose.onNodeWithTag("chat_${incoming.id}").assertIsDisplayed()
        assertEquals(original, row.getUnclippedBoundsInRoot())
        assertSmoothClose(positions, original.bottom)
        compose.onNodeWithText("New chat in this Project").assertDoesNotExist()
    }

    @Test
    fun syncAddingAChatAfterTheLastChildRollsBackKeepsTheEarlierExitSmooth() {
        assertEarlierExitSurvivesSyncAfterLastChildRollback(ChatListFilter.Inbox)
    }

    @Test
    fun syncAddingAnArchivedChatAfterTheLastRestoreRollsBackKeepsTheEarlierExitSmooth() {
        assertEarlierExitSurvivesSyncAfterLastChildRollback(ChatListFilter.Archived)
    }

    private fun assertEarlierExitSurvivesSyncAfterLastChildRollback(filter: ChatListFilter) {
        val archived = filter == ChatListFilter.Archived
        val state = showProjectPair(chat(MENU_CHAT_C, "First").copy(archived = archived), filter)
        val first = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val second = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val originalNextTop =
            compose.onNodeWithTag("chat_$MENU_CHAT_B").getUnclippedBoundsInRoot().top
        val incoming =
            chat("incoming", "Incoming").copy(projectId = MENU_PROJECT, archived = archived)
        val firstSizesAfterSync = mutableListOf<Dp>()
        val nextTopsAfterSync = mutableListOf<Dp>()
        var synced = false
        swipeAndTrackNextRow(
            first = MENU_CHAT_C,
            interruptAt = 2,
            onFrame = {
                if (synced) {
                    chatListState.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.key == MENU_CHAT_C }
                        ?.let { firstSizesAfterSync.add(with(compose.density) { it.size.toDp() }) }
                    nextTopsAfterSync.add(
                        compose.onNodeWithTag("chat_$MENU_CHAT_B").getUnclippedBoundsInRoot().top,
                    )
                }
            },
        ) { advanceFrames ->
            second.performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 16)
            }
            advanceFrames(1)
            compose.runOnIdle {
                state.value =
                    state.value.copy(
                        threads =
                            state.value.threads.map {
                                if (it.id == MENU_CHAT_A) it.copy(archived = archived) else it
                            },
                    )
            }
            compose.runOnIdle {
                state.value = state.value.copy(threads = state.value.threads + incoming)
            }
            // Let the inserted row take its place before tracking the earlier exit's remaining
            // close.
            advanceFrames(1)
            synced = true
        }
        first.assertDoesNotExist()
        second.assertIsDisplayed()
        compose.onNodeWithTag("chat_${incoming.id}").assertIsDisplayed()
        assertTrue(
            "Expected earlier exit to keep shrinking after sync: $firstSizesAfterSync",
            firstSizesAfterSync.size >= 5,
        )
        assertTrue(
            "Earlier exit height jumped after sync: $firstSizesAfterSync",
            firstSizesAfterSync.zipWithNext().all { (a, b) -> a >= b && a - b <= 24.dp },
        )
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
            compose.onNodeWithTag("chat_$second").performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 48)
            }
            advanceFrames(framesBeforeSync)
            compose.onNodeWithTag("chat_$first").assertDoesNotExist()
            compose.onNodeWithTag("chat_$second").assertDoesNotExist()
            compose.runOnIdle(sync)
        }

    @Test
    fun overlappingPinAndOrdinaryExitsLeaveOnlyOneProjectAction() {
        assertOverlappingExits(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE))
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun overlappingExitsKeepTheActionInTheClippedPinSlot() {
        assertOverlappingExits(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE), clipTop = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun overlappingExitsKeepTheActionInTheClippedOrdinarySlot() {
        assertOverlappingExits(chat(MENU_CHAT_C, "First"), clipTop = true)
    }

    private fun assertOverlappingExits(upper: ConfirmedChat, clipTop: Boolean = false) {
        showProjectPair(upper)
        if (clipTop) scrollFromChatTop(upper.id, 12.dp)
        val upperRow = compose.onNodeWithTag("chat_${upper.id}")
        val original = upperRow.getUnclippedBoundsInRoot()
        val positions =
            swipeAndTrackNextRow(interruptAt = 5) {
                compose.onNodeWithTag("chat_$MENU_CHAT_A").assertDoesNotExist()
                upperRow.performTouchInput {
                    swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 48)
                }
            }
        assertSmoothClose(positions, original.bottom)
        val action = compose.onNodeWithText("New chat in this Project").assertIsDisplayed()
        assertEquals(original, action.getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningLowerChatStopsWithoutOvershootingTheClippedHandoff() {
        reverseLowerChatFirst(restorePin = false)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun clippedPinCanStillReturnAtTheEndOfTheHandoff() {
        reverseLowerChatFirst(restorePin = true)
    }

    private fun reverseLowerChatFirst(restorePin: Boolean) {
        val state = showProjectPair(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE))
        val initial = state.value
        scrollFromChatTop(MENU_CHAT_C, 28.dp)
        val pin = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val lower = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val originalPin = pin.getUnclippedBoundsInRoot()
        val originalLower = lower.getUnclippedBoundsInRoot()
        val positions =
            swipeAndTrackNextRow(interruptAt = 5) { advanceFrames ->
                pin.performTouchInput {
                    swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 48)
                }
                advanceFrames(4)
                pin.assertDoesNotExist()
                lower.assertDoesNotExist()
                compose.runOnIdle { state.restoreChild(MENU_CHAT_A) }
                if (restorePin) {
                    advanceFrames(12)
                    compose.runOnIdle { state.value = initial }
                }
            }
        val restored = lower.assertIsDisplayed().getUnclippedBoundsInRoot()
        assertEquals(restored.bottom, positions.last())
        if (restorePin) {
            assertEquals(originalPin, pin.assertIsDisplayed().getUnclippedBoundsInRoot())
            assertEquals(originalLower, restored)
        } else {
            assertEquals(
                compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot().top,
                restored.top,
            )
            assertTrue("Expected a reversal: $positions", positions.min() < restored.bottom)
            assertTrue(
                "Overshot: $positions",
                positions.dropWhile { it > restored.bottom }.all { it <= restored.bottom },
            )
        }
    }

    private fun MutableState<ChatListUiState>.restoreChild(id: String) {
        value =
            value.copy(
                threads = value.threads.map { if (it.id == id) it.copy(archived = false) else it },
            )
    }

    @Test
    fun returningChildKeepsTheNextRowStillAfterLanding() {
        assertReturningChildLanding(chat(MENU_CHAT_C, "Other child"), 0.dp, framesBeforeSync = 3)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningChildKeepsTheNextRowStillWhenThePinIsClipped() {
        assertReturningChildLanding(
            chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE),
            1.dp,
            framesBeforeSync = 5,
        )
    }

    private fun assertReturningChildLanding(upper: ConfirmedChat, clip: Dp, framesBeforeSync: Int) {
        val state = showProjectPair(upper)
        if (clip > 0.dp) scrollFromChatTop(MENU_CHAT_C, clip)
        val original = compose.onNodeWithTag("chat_$MENU_CHAT_C").getUnclippedBoundsInRoot()
        val positions =
            swipeBothThenSync(MENU_CHAT_A, MENU_CHAT_C, framesBeforeSync) {
                state.restoreChild(MENU_CHAT_A)
            }
        val restored =
            compose
                .onNodeWithTag("chat_$MENU_CHAT_A")
                .assertIsDisplayed()
                .getUnclippedBoundsInRoot()
        assertEquals(original.top + clip, restored.top)
        assertEquals(original.bottom + clip, restored.bottom)
        assertSmoothClose(positions, restored.bottom)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningPinKeepsTheNextRowStillWithOnePixelClipped() {
        swipeUpperPinFirst(clip = 1.dp, reversePin = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun clippedPinReturnsOnItsFinalExitFrame() {
        swipeUpperPinFirst(clip = 12.dp, reversePin = true, framesBeforeSync = 7)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun earlierExitCanReverseWithoutLosingTheClippedPin() {
        swipeUpperPinFirst(clip = 28.dp, reversePin = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun returningPinDoesNotReopenTheSeparatorUnderTheExitingChat() {
        swipeUpperPinFirst(clip = (-12).dp, reversePin = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun completedExitReleasesTheClippedPinOffsetBeforeShowingTheAction() {
        swipeUpperPinFirst(clip = 12.dp, reversePin = false)
    }

    private fun swipeUpperPinFirst(clip: Dp, reversePin: Boolean, framesBeforeSync: Int = 5) {
        val state = showProjectPair(chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE))
        scrollFromChatTop(MENU_CHAT_C, clip)
        val pin = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val child = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val action = compose.onNodeWithText("New chat in this Project")
        val original = pin.getUnclippedBoundsInRoot()
        val listTop = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot().top
        val positions =
            swipeBothThenSync(MENU_CHAT_C, MENU_CHAT_A, framesBeforeSync) {
                if (reversePin) state.restoreChild(MENU_CHAT_C)
            }
        child.assertDoesNotExist()
        if (reversePin) {
            assertSmoothClose(positions, original.bottom)
            assertEquals(original, pin.assertIsDisplayed().getUnclippedBoundsInRoot())
            action.assertDoesNotExist()
        } else {
            assertSmoothClose(positions, listTop + (original.bottom - original.top))
            assertEquals(listTop, action.assertIsDisplayed().getUnclippedBoundsInRoot().top)
            pin.assertDoesNotExist()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h320dp", application = TestOkouApplication::class)
internal class ChatListClippedSwipeTest : ChatListInteractionFixture() {
    @Test
    fun rollbackRestoresAPartiallyVisibleChat() {
        assertClippedRollback(ChatListFilter.Inbox, scrollFromTop = 18.dp)
    }

    @Test
    fun rollbackRestoresTheVisiblePartOfThePinSeparator() {
        assertClippedRollback(ChatListFilter.Inbox, scrollFromTop = (-4).dp)
    }

    @Test
    fun rollbackRestoresTheVisiblePartOfTheArchivedHeader() {
        assertClippedRollback(ChatListFilter.Archived, scrollFromTop = (-24).dp)
    }

    @Test
    fun rollbackRestoresTheClippedDividerAfterTheListReachesTheEnd() {
        assertClippedRollback(ChatListFilter.Inbox, (-4).dp, nearEnd = true)
    }

    @Test
    fun rollbackRestoresTheClippedProjectHeaderAfterTheListReachesTheEnd() {
        assertClippedRollback(ChatListFilter.Archived, (-4).dp, nearEnd = true)
    }

    @Test
    fun rollbackTracksTheClippedDividerWhenSyncAddsAPinAtTheEnd() {
        assertClippedRollback(ChatListFilter.Inbox, (-4).dp, nearEnd = true, addPin = true)
    }

    @Test
    fun clippedHeaderShrinksSmoothlyAcrossListEndWithoutRecompositionJump() {
        val state =
            showProjectPair(
                chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE),
                ChatListFilter.Archived,
                extraRows = 3,
            )
        scrollFromChatTop(MENU_CHAT_A, (-4).dp)
        val headerKey = "group_$MENU_PROJECT"
        val initialHeader = chatListState.layoutInfo.visibleItemsInfo.first { it.key == headerKey }
        assertTrue(initialHeader.offset < 0)
        assertTrue(chatListState.canScrollForward)
        val sizes = mutableListOf<Dp>()
        val offsets = mutableListOf<Dp>()
        var reachedEnd = false
        swipeAndTrackNextRow(
            interruptAt = 11,
            onFrame = {
                if (!chatListState.canScrollForward) reachedEnd = true
                chatListState.layoutInfo.visibleItemsInfo
                    .firstOrNull { it.key == headerKey }
                    ?.let { item ->
                        sizes.add(with(compose.density) { item.size.toDp() })
                        offsets.add(with(compose.density) { item.offset.toDp() })
                    }
            },
        ) {
            assertTrue("Expected exit to reach list end before recomposition", reachedEnd)
            compose.runOnIdle {
                state.value =
                    state.value.copy(
                        threads =
                            state.value.threads.map {
                                if (it.id == MENU_CHAT_B) it.copy(title = "Next updated") else it
                            },
                    )
            }
        }
        assertTrue("Expected header exit frames: $sizes", sizes.size >= 8)
        assertTrue(
            "Clipped header height must shrink monotonically: $sizes",
            sizes.zipWithNext().all { (a, b) -> a >= b && a - b <= 24.dp },
        )
        assertTrue(
            "Clipped header offset must advance smoothly: $offsets",
            offsets.zipWithNext().all { (a, b) -> a <= b && b - a <= 24.dp },
        )
    }

    @Test
    fun userScrollDuringShrinkStaysInControlAfterReachingEndAndRollingBack() {
        assertUserScrollDuringShrinkPreserved(useTouchDrag = false)
    }

    @Test
    fun userTouchDragDuringShrinkStaysInControlOnRollback() {
        assertUserScrollDuringShrinkPreserved(useTouchDrag = true)
    }

    @Test
    fun lateBoundClippedHeaderReturnsSmoothlyWithoutOscillatingAcrossListEnd() {
        val state =
            showProjectPair(
                chat(MENU_CHAT_C, "First").copy(archived = true),
                ChatListFilter.Archived,
                extraRows = 1,
            )
        val initial = state.value
        compose.onNodeWithTag("chat_list").performScrollToKey(MENU_CHAT_C)
        compose.waitForIdle()
        val headerKey = "group_$MENU_PROJECT"
        val initialHeader = chatListState.layoutInfo.visibleItemsInfo.first { it.key == headerKey }
        assertTrue("Expected clipped header: ${initialHeader.offset}", initialHeader.offset < 0)
        val firstRow = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val originalFirst = firstRow.getUnclippedBoundsInRoot()
        val rollbackOffsets = mutableListOf<Dp>()
        var rollingBack = false
        swipeAndTrackNextRow(
            first = MENU_CHAT_A,
            interruptAt = 4,
            onFrame = {
                if (rollingBack) {
                    chatListState.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.key == headerKey }
                        ?.let { rollbackOffsets.add(with(compose.density) { it.offset.toDp() }) }
                }
            },
        ) { advanceFrames ->
            firstRow.performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 16)
            }
            val shiftedHeader =
                chatListState.layoutInfo.visibleItemsInfo.first { it.key == headerKey }
            assertTrue(
                "Expected list end to shift clipped header down while still clipped (${initialHeader.offset} -> ${shiftedHeader.offset})",
                shiftedHeader.offset > initialHeader.offset && shiftedHeader.offset < 0,
            )
            advanceFrames(5)
            rollingBack = true
            compose.runOnIdle { state.value = initial }
        }
        assertTrue("Expected rollback header frames: $rollbackOffsets", rollbackOffsets.size >= 5)
        assertTrue(
            "Clipped header oscillated during rollback: $rollbackOffsets",
            rollbackOffsets.zipWithNext().all { (a, b) -> b <= a },
        )
        assertEquals(
            with(compose.density) { initialHeader.offset.toDp() },
            rollbackOffsets.last(),
        )
        assertEquals(originalFirst, firstRow.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    fun lateBoundClippedPinExitsSmoothlyWhileLowerChatReversesAtListEnd() {
        val state =
            showProjectPair(
                chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE),
                ChatListFilter.Inbox,
                extraRows = 2,
            )
        scrollFromChatTop(MENU_CHAT_C, 48.dp)
        val initialPin = chatListState.layoutInfo.visibleItemsInfo.first { it.key == MENU_CHAT_C }
        assertTrue("Expected clipped pin: ${initialPin.offset}", initialPin.offset < 0)
        val pinRow = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        val childRow = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val pinOffsets = mutableListOf<Dp>()
        var trackingPin = false
        swipeAndTrackNextRow(
            first = MENU_CHAT_A,
            interruptAt = 10,
            onFrame = {
                if (trackingPin) {
                    chatListState.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.key == MENU_CHAT_C }
                        ?.let { pinOffsets.add(with(compose.density) { it.offset.toDp() }) }
                }
            },
        ) { advanceFrames ->
            val shiftedPin =
                chatListState.layoutInfo.visibleItemsInfo.first { it.key == MENU_CHAT_C }
            assertTrue(
                "Expected list end to shift clipped pin fully into view (${initialPin.offset} -> ${shiftedPin.offset})",
                shiftedPin.offset >= 0,
            )
            pinRow.performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 16)
            }
            trackingPin = true
            advanceFrames(4)
            compose.runOnIdle {
                state.value =
                    state.value.copy(
                        threads =
                            state.value.threads.map {
                                if (it.id == MENU_CHAT_A) it.copy(archived = false) else it
                            },
                    )
            }
        }
        assertTrue("Expected clipped pin frames: $pinOffsets", pinOffsets.size >= 4)
        assertTrue(
            "Clipped pin offset jumped while exiting: $pinOffsets",
            pinOffsets.zipWithNext().all { (a, b) -> abs((b - a).value) <= 24f },
        )
        pinRow.assertDoesNotExist()
        childRow.assertIsDisplayed()
    }

    private fun assertUserScrollDuringShrinkPreserved(useTouchDrag: Boolean) {
        val initial =
            projectList(
                *Array(9) {
                    chat("pin-$it", "Pin $it", MENU_TEST_DATE).copy(projectId = MENU_PROJECT)
                },
                chat(MENU_CHAT_A, "Child").copy(projectId = MENU_PROJECT),
                chat(MENU_CHAT_B, "Next"),
            )
        val state = mutableStateOf(initial)
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { id, _ ->
                state.value =
                    state.value.copy(
                        threads =
                            state.value.threads.map {
                                if (it.id == id) it.copy(archived = true) else it
                            },
                    )
                true
            },
        )
        val list = compose.onNodeWithTag("chat_list").performScrollToKey(initial.threads.last().id)
        val pin = compose.onNodeWithTag("chat_pin-8")
        val originalPinTop = pin.getUnclippedBoundsInRoot().top
        var pinTopBeforeRollback = Dp.Unspecified
        var rollingBack = false
        val rollbackPinTops = mutableListOf<Dp>()
        val positions =
            swipeAndTrackNextRow(
                interruptAt = 4,
                onFrame = {
                    if (rollingBack) rollbackPinTops.add(pin.getUnclippedBoundsInRoot().top)
                },
            ) { advanceFrames ->
                if (useTouchDrag) {
                    list.performTouchInput {
                        down(center)
                        moveBy(Offset(0f, 36.dp.toPx()), delayMillis = 100L)
                        up()
                    }
                    advanceFrames(4)
                } else {
                    val pixels = with(compose.density) { 16.dp.toPx() }
                    list.performSemanticsAction(SemanticsActions.ScrollBy) {
                        assertTrue(it(0f, -pixels))
                    }
                    advanceFrames(8)
                    assertTrue(
                        "Expected shrink to reach list end again after short scroll",
                        !chatListState.canScrollForward,
                    )
                }
                pinTopBeforeRollback = pin.getUnclippedBoundsInRoot().top
                assertTrue(
                    "Expected pin to move down from $originalPinTop: $pinTopBeforeRollback",
                    pinTopBeforeRollback > originalPinTop,
                )
                rollingBack = true
                compose.runOnIdle { state.value = initial }
            }
        val finalPinTop = pin.assertIsDisplayed().getUnclippedBoundsInRoot().top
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
        val state =
            showProjectPair(
                chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE),
                filter,
                extraRows = if (nearEnd) 3 else 8,
            )
        val initial = state.value
        scrollFromChatTop(MENU_CHAT_A, scrollFromTop)
        val clippedKey = chatListState.layoutInfo.visibleItemsInfo.first().key
        val initialClippedOffset = chatListState.layoutInfo.visibleItemsInfo.first().offset
        assertTrue("Expected clipped top item: $initialClippedOffset", initialClippedOffset < 0)
        val clippedSizes = mutableListOf<Dp>()
        val clippedOffsets = mutableListOf<Dp>()
        val row = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val original = row.getUnclippedBoundsInRoot()
        // Reverse near the end, when the visible height can already round to zero.
        val positions =
            swipeAndTrackNextRow(
                interruptAt = 13,
                onFrame = {
                    chatListState.layoutInfo.visibleItemsInfo
                        .firstOrNull { it.key == clippedKey }
                        ?.let { item ->
                            clippedSizes.add(with(compose.density) { item.size.toDp() })
                            clippedOffsets.add(with(compose.density) { item.offset.toDp() })
                        }
                },
            ) { advance ->
                compose.runOnIdle { state.value = initial }
                if (addPin) {
                    // Change the divider's index as the list scrolls back to it.
                    advance(3)
                    compose.runOnIdle {
                        val pin =
                            chat("new-pin", "New pin", MENU_TEST_DATE)
                                .copy(projectId = MENU_PROJECT)
                        state.value = initial.copy(threads = listOf(pin) + initial.threads)
                    }
                }
            }
        val lowest = positions.min()
        assertTrue("Expected a reversal: $positions", lowest < original.bottom)
        if (nearEnd) {
            assertTrue("Expected the list to reach its end: $positions", lowest > original.top)
            val returning = positions.drop(positions.indexOf(lowest))
            assertTrue(
                "Unexpected reversal: $positions",
                returning.zipWithNext().all { (a, b) -> a <= b },
            )
        }
        val minSizeIndex = clippedSizes.indexOf(clippedSizes.min())
        assertTrue(
            "Clipped item shrank abruptly: $clippedSizes",
            clippedSizes.take(minSizeIndex + 1).zipWithNext().all { (a, b) ->
                a >= b && a - b <= 24.dp
            },
        )
        assertTrue(
            "Clipped item expanded abruptly: $clippedSizes",
            clippedSizes.drop(minSizeIndex).zipWithNext().all { (a, b) ->
                a <= b && b - a <= 24.dp
            },
        )
        assertTrue(
            "Clipped item offset teleported: $clippedOffsets",
            clippedOffsets.zipWithNext().all { (a, b) -> abs((b - a).value) <= 28f },
        )
        assertEquals(original.bottom, positions.last())
        assertEquals(original, row.assertIsDisplayed().getUnclippedBoundsInRoot())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListSwipeReturnTest : ChatListInteractionFixture() {
    @Test
    fun archivingTheProjectDuringRestoreBringsBackTheChildAndHeaderTogether() {
        assertProjectArchivedDuringRestore()
    }

    @Test
    fun archivingTheProjectDuringRestoreBringsBackTheSeparatorBelowAPin() {
        assertProjectArchivedDuringRestore(withPin = true)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archivingTheProjectDuringRestoreKeepsTheClippedChildInView() {
        assertProjectArchivedDuringRestore(clip = 12.dp)
    }

    private fun assertProjectArchivedDuringRestore(withPin: Boolean = false, clip: Dp = 0.dp) {
        val child = chat(MENU_CHAT_A, "Child").copy(projectId = MENU_PROJECT, archived = true)
        val pin =
            chat(MENU_CHAT_C, "Pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT, archived = true)
        val initial =
            projectList(
                    *listOfNotNull(pin.takeIf { withPin }, child).toTypedArray(),
                    chat(MENU_CHAT_B, "Next").copy(archived = true),
                    *Array(8) { chat("next-$it", "Next $it").copy(archived = true) },
                )
                .copy(filter = ChatListFilter.Archived)
        val state = mutableStateOf(initial)
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { id, action ->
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
            },
        )
        if (clip > 0.dp) scrollFromChatTop(child.id, clip)
        val row = compose.onNodeWithTag("chat_${child.id}")
        val original = row.getUnclippedBoundsInRoot()
        val positions = swipeAndTrackNextRow {
            compose.runOnIdle {
                state.value =
                    state.value.copy(
                        projectList =
                            initial.projectList.copy(
                                rows = initial.projects.map { it.copy(archived = true) },
                            ),
                    )
            }
        }
        val lowest = positions.min()
        val returning = positions.drop(positions.indexOf(lowest))
        assertTrue(
            "Unexpected reversal: $positions",
            returning.zipWithNext().all { (a, b) -> a <= b },
        )
        val boundary = if (withPin || clip > 0.dp) original.bottom else original.top
        assertTrue(
            "Expected a gradual return: $positions",
            returning.any { it > lowest && it < boundary },
        )
        assertEquals(original.bottom, positions.last())
        assertEquals(original, row.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheLastChatAboveTheFloatingAction() {
        assertRollbackAtEnd()
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackRestoresTheOffsetJustBeforeTheEnd() {
        assertRollbackAtEnd(distanceFromEnd = 12.dp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheClippedTopChatInPlaceAtTheEnd() {
        val state = showListEnd(listWithPins(extraRows = 3))
        val child = compose.onNodeWithTag("chat_$MENU_CHAT_A").getUnclippedBoundsInRoot()
        assertTrue(child.top < compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot().top)
        assertRollbackAtEnd(state = state)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheEndWhenSyncAddsAPinAboveTheViewport() {
        assertRollbackAtEnd { rows ->
            listOf(chat("new-pin", "New pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT)) + rows
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheEndWhenSyncRemovesTheFirstVisiblePin() {
        val state = showListEnd()
        val pin = compose.onNodeWithTag("chat_pin-6").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(pin.top < compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot().top)
        assertRollbackAtEnd(state = state) { rows -> rows.filterNot { it.id == "pin-6" } }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheOffsetWhenSyncRemovesTheFirstVisiblePin() {
        assertRollbackAtEnd(distanceFromEnd = 12.dp) { rows ->
            rows.filterNot { it.id == "pin-6" }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackRestoresTheOffsetWhenSyncRemovesAnOffscreenPin() {
        assertRollbackAtEnd(distanceFromEnd = 12.dp) { rows -> rows.drop(1) }
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackTracksTheEmptyProjectActionWhenSyncAddsAPin() {
        val empty = ConfirmedProject("empty", "Empty", MENU_TEST_DATE, MENU_TEST_DATE)
        val list = listWithPins(extraRows = 2, childProject = null)
        val state =
            showListEnd(
                list.copy(projectList = list.projectList.copy(rows = list.projects + empty)),
            )
        val action = compose.onNodeWithText("New chat in this Project").assertIsDisplayed()
        val top = compose.onNodeWithTag("chat_list").getUnclippedBoundsInRoot().top
        assertTrue(action.getUnclippedBoundsInRoot().top < top)
        assertRollbackAtEnd(distanceFromEnd = 12.dp, state = state) { rows ->
            listOf(chat("new-pin", "New pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT)) + rows
        }
    }

    private fun assertRollbackAtEnd(
        distanceFromEnd: Dp = 0.dp,
        state: MutableState<ChatListUiState> = showListEnd(),
        sync: ((List<ConfirmedChat>) -> List<ConfirmedChat>)? = null,
    ) {
        val initial = state.value
        val next = compose.onNodeWithTag("chat_$MENU_CHAT_B")
        val end = next.getUnclippedBoundsInRoot().top
        if (distanceFromEnd > 0.dp) scrollBack(distanceFromEnd)
        val child = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val original = child.getUnclippedBoundsInRoot()
        val positions =
            swipeAndTrackNextRow(interruptAt = 8) { advanceFrames ->
                child.assertDoesNotExist()
                assertEquals(end, next.getUnclippedBoundsInRoot().top)
                compose.runOnIdle { state.value = initial }
                if (sync != null) {
                    advanceFrames(4)
                    compose.runOnIdle {
                        state.value = initial.copy(threads = sync(initial.threads))
                    }
                }
            }
        assertEquals(end + distanceFromEnd, positions.first())
        assertTrue("End of list: $positions", positions.all { it in end..end + distanceFromEnd })
        assertEquals(positions.first(), positions.last())
        assertEquals(original, child.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackLeavesTheUsersScrollInControl() {
        val state = showListEnd()
        val initial = state.value
        val pin = compose.onNodeWithTag("chat_pin-8")
        var beforeScroll = Dp.Unspecified
        val positions =
            swipeAndTrackNextRow(interruptAt = 8) { advanceFrames ->
                compose.onNodeWithTag("chat_$MENU_CHAT_A").assertDoesNotExist()
                compose.runOnIdle { state.value = initial }
                advanceFrames(5)
                beforeScroll = pin.getUnclippedBoundsInRoot().top
                scrollBack(24.dp)
            }
        assertEquals(beforeScroll + 24.dp, pin.getUnclippedBoundsInRoot().top)
        assertTrue(positions.last() >= positions.first() + 24.dp)
    }

    @Test
    @Config(qualifiers = "en-rUS-w400dp-h320dp")
    fun archiveRollbackKeepsTheEndWhenTwoChatsReturn() {
        val state = showListEnd()
        val initial = state.value
        val pin = compose.onNodeWithTag("chat_pin-8")
        val original = pin.getUnclippedBoundsInRoot()
        val end = compose.onNodeWithTag("chat_$MENU_CHAT_B").getUnclippedBoundsInRoot().top
        val positions =
            swipeAndTrackNextRow(interruptAt = 3) { advanceFrames ->
                pin.performTouchInput {
                    swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 48)
                }
                advanceFrames(5)
                pin.assertDoesNotExist()
                compose.onNodeWithTag("chat_$MENU_CHAT_A").assertDoesNotExist()
                compose.runOnIdle { state.value = initial }
            }
        assertTrue("End of list: $positions", positions.all { it == end })
        assertEquals(original, pin.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    private fun scrollBack(distance: Dp) {
        val pixels = with(compose.density) { distance.toPx() }
        compose.onNodeWithTag("chat_list").performSemanticsAction(SemanticsActions.ScrollBy) {
            assertTrue(it(0f, -pixels))
        }
    }

    private fun listWithPins(extraRows: Int = 0, childProject: String? = MENU_PROJECT) =
        projectList(
            *Array(9) {
                chat("pin-$it", "Pin $it", MENU_TEST_DATE).copy(projectId = MENU_PROJECT)
            },
            chat(MENU_CHAT_A, "Child").copy(projectId = childProject),
            chat(MENU_CHAT_B, "Next"),
            *Array(extraRows) { chat("next-$it", "Next $it") },
        )

    private fun showListEnd(
        initial: ChatListUiState = listWithPins(),
    ): MutableState<ChatListUiState> {
        val state = mutableStateOf(initial)
        setChatListContent(
            state,
            expandProjects = initial.projects.map { it.id }.toSet(),
            performRowAction = { id, action ->
                assertEquals(ChatRowAction.Archive, action)
                state.value =
                    state.value.copy(
                        threads =
                            state.value.threads.map {
                                if (it.id == id) it.copy(archived = true) else it
                            },
                    )
                true
            },
        )
        compose.onNodeWithTag("chat_list").performScrollToKey(initial.threads.last().id)
        return state
    }

    @Test
    fun earlyRollbackKeepsTheChildSlotAndRestoresTheChat() {
        val child = chat(MENU_CHAT_A, "Child").copy(projectId = MENU_PROJECT)
        val following = chat(MENU_CHAT_B, "Next")
        val initial = projectList(child, following)
        val state = mutableStateOf(initial)
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { _, _ ->
                state.value = projectList(child.copy(archived = true), following)
                true
            },
        )
        val row = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val original = row.getUnclippedBoundsInRoot()
        val positions = swipeAndTrackNextRow {
            row.assertDoesNotExist()
            compose.onNodeWithText("New chat in this Project").assertDoesNotExist()
            compose.runOnIdle { state.value = initial }
        }
        assertTrue("Rollback: $positions", positions.all { it == original.bottom })
        assertEquals(original, row.assertIsDisplayed().getUnclippedBoundsInRoot())
    }

    @Test
    fun provisionalChatKeepsTheProjectPopulatedWhenTheLastPinLeaves() {
        val pin = chat(MENU_CHAT_A, "Pin", MENU_TEST_DATE).copy(projectId = MENU_PROJECT)
        val following = chat(MENU_CHAT_B, "Next")
        val state =
            mutableStateOf(
                projectList(pin, following)
                    .copy(acceptedNewChats = listOf(ProvisionalChat(MENU_CHAT_C, MENU_PROJECT))),
            )
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { _, _ ->
                state.value =
                    state.value.copy(threads = listOf(pin.copy(archived = true), following))
                true
            },
        )
        val original = compose.onNodeWithTag("chat_$MENU_CHAT_A").getUnclippedBoundsInRoot()
        assertSmoothClose(swipeAndTrackNextRow(), original.bottom)
        val provisional = compose.onNodeWithTag("chat_$MENU_CHAT_C")
        assertEquals(original, provisional.assertIsDisplayed().getUnclippedBoundsInRoot())
        compose.onNodeWithText("New chat in this Project").assertDoesNotExist()
    }

    @Test
    fun declinedArchiveSlidesBackFromTheReleasePosition() {
        val state = mutableStateOf(projectList(chat(MENU_CHAT_A, "Chat")))
        val opened = mutableListOf<String>()
        setChatListContent(state, performRowAction = { _, _ -> false }, open = { opened += it.id })
        val row = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val start = row.getUnclippedBoundsInRoot().left
        compose.mainClock.autoAdvance = false
        try {
            row.performTouchInput {
                down(center)
                moveTo(center - Offset(96.dp.toPx(), 0f))
            }
            compose.mainClock.advanceTimeBy(48)
            val release = row.getUnclippedBoundsInRoot().left
            assertTrue(release < start)
            row.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(96)
            val during = row.getUnclippedBoundsInRoot().left
            assertTrue(
                "Expected return: $release, $during, $start",
                release < during && during < start,
            )
            row.performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f), durationMillis = 48)
            }
            compose.mainClock.advanceTimeBy(200)
            assertEquals(start, row.getUnclippedBoundsInRoot().left)
            compose.runOnIdle { assertTrue("Return swipe opened $opened", opened.isEmpty()) }
        } finally {
            compose.mainClock.autoAdvance = true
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
        val row = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val start = row.getUnclippedBoundsInRoot().left
        compose.mainClock.autoAdvance = false
        try {
            row.performTouchInput { swipe(center, center - Offset(40.dp.toPx(), 0f)) }
            compose.mainClock.advanceTimeBy(64)
            assertTrue(row.getUnclippedBoundsInRoot().left < start)
            row.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(240)
            assertEquals(start, row.getUnclippedBoundsInRoot().left)
            row.performTouchInput {
                moveTo(center - Offset(96.dp.toPx(), 0f))
                up()
            }
            compose.runOnIdle { assertTrue("Short swipe return opened $opened", opened.isEmpty()) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun verticalDragOnTheEmptyProjectActionScrollsTheList() {
        val rows = List(8) { chat("chat-$it", "Chat $it") }
        setChatListContent(
            mutableStateOf(projectList(*rows.toTypedArray())),
            expandProjects = setOf(MENU_PROJECT),
            newChat = { error("Scroll started a chat") },
        )
        val action = compose.onNodeWithText("New chat in this Project")
        val top = action.getUnclippedBoundsInRoot().top
        action.performTouchInput {
            swipe(center, center - Offset(0f, 48.dp.toPx()), durationMillis = 500)
        }
        assertTrue(action.getUnclippedBoundsInRoot().top < top)
    }

    @Test
    fun archiveSwipeInMutedReturnsFromTheReleaseOffsetWithoutClosingTheSlot() {
        val opened = mutableListOf<String>()
        val first = chat(MENU_CHAT_A, "Chat A").copy(muted = true)
        val second = chat(MENU_CHAT_B, "Chat B").copy(muted = true)
        val initial =
            ChatListUiState(
                threads = listOf(first, second),
                filter = ChatListFilter.Muted,
                confirmedAt = 100L,
                source = ChatListSource.Network,
            )
        val uiState = mutableStateOf(initial)
        setChatListContent(
            uiState,
            open = { opened += it.id },
            performRowAction = { _, action ->
                assertEquals(ChatRowAction.Archive, action)
                uiState.value = initial.copy(threads = listOf(first.copy(archived = true), second))
                true
            },
        )
        val row = compose.onNodeWithTag("chat_$MENU_CHAT_A")
        val neighbor = compose.onNodeWithTag("chat_$MENU_CHAT_B")
        val restingStart = row.getUnclippedBoundsInRoot().left
        val neighborTop = neighbor.getUnclippedBoundsInRoot().top
        compose.mainClock.autoAdvance = false
        try {
            row.performTouchInput { swipe(center, center - Offset(96.dp.toPx(), 0f)) }
            compose.mainClock.advanceTimeByFrame()
            val releaseStart = row.getUnclippedBoundsInRoot().left
            assertTrue(releaseStart < restingStart)
            compose.mainClock.advanceTimeBy(144)
            val returningStart = row.getUnclippedBoundsInRoot().left
            assertTrue(
                "In-place return: release=$releaseStart, during=$returningStart, resting=$restingStart",
                returningStart > releaseStart && returningStart < restingStart,
            )
            assertEquals(neighborTop, neighbor.getUnclippedBoundsInRoot().top)
            row.performTouchInput { down(center) }
            compose.mainClock.advanceTimeBy(200)
            row.performTouchInput {
                moveTo(center - Offset(96.dp.toPx(), 0f))
                up()
            }
            compose.runOnIdle { assertTrue("Muted swipe opened $opened", opened.isEmpty()) }
            assertEquals(restingStart, row.getUnclippedBoundsInRoot().left)
            assertEquals(neighborTop, neighbor.getUnclippedBoundsInRoot().top)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        row.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(MENU_CHAT_A), opened) }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-rUS-w400dp-h800dp", application = TestOkouApplication::class)
internal class ChatListMenuStabilityTest : ChatListInteractionFixture() {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun chatRowMenuShowsPinDuringSiblingReadbackAndStaysOpenWhenActionsUpdate() {
        val chatA = chat(MENU_CHAT_A, "Chat A", pinnedAt = MENU_TEST_DATE, pinOrder = "Zz")
        val chatB = chat(MENU_CHAT_B, "Chat B")
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(chatA, chatB),
                    listPhase = ChatReadPhase.Loading,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                    indicators = Indicators(emptyMap(), emptyMap()),
                    pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Pin),
                ),
            )
        setChatListContent(uiState)

        compose
            .onNodeWithTag("chat_$MENU_CHAT_B")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").assertIsDisplayed()
        compose.onNodeWithText("Mark as unread").assertIsDisplayed()

        // Background updates change chat B's actions without dismissing its open menu.
        compose.runOnIdle {
            val project = ConfirmedProject(MENU_PROJECT, "Research", MENU_TEST_DATE, MENU_TEST_DATE)
            uiState.value =
                uiState.value.copy(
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
        compose.onNodeWithText("Pin chat").assertIsDisplayed()
        compose.onNodeWithText("Mark as read").assertIsDisplayed()
        compose.onNodeWithText("Move chat").assertIsDisplayed()

        // Same-group reorder finishing adds Pin into an already-open menu without closing it.
        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(
                    activePinOrderLocks =
                        mapOf(
                            MENU_CHAT_A to ChatPinOrderLock(projectId = null, blocksUnpin = true),
                        ),
                )
        }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()
        compose.onNodeWithText("Rename chat").assertIsDisplayed()

        compose.runOnIdle {
            uiState.value = uiState.value.copy(activePinOrderLocks = emptyMap())
        }
        compose.onNodeWithText("Pin chat").assertIsDisplayed()
        compose.onNodeWithText("Rename chat").assertIsDisplayed()
    }

    @Test
    fun chatRowMenuClosesWithoutReopeningWhenRowBecomesPendingOrIneligible() {
        val chatA = chat(MENU_CHAT_A, "Chat A")
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(chatA),
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                    indicators = Indicators(emptyMap(), emptyMap()),
                ),
            )
        val chatActionsEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled = chatActionsEnabled)

        compose
            .onNodeWithTag("chat_$MENU_CHAT_A")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").assertIsDisplayed()

        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(pendingRowActions = mapOf(MENU_CHAT_A to ChatRowAction.Mute))
        }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()

        compose.runOnIdle {
            uiState.value = uiState.value.copy(pendingRowActions = emptyMap())
        }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()

        compose
            .onNodeWithTag("chat_$MENU_CHAT_A")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Pin chat").assertIsDisplayed()

        compose.runOnIdle { chatActionsEnabled.value = false }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()

        compose.runOnIdle { chatActionsEnabled.value = true }
        compose.onNodeWithText("Pin chat").assertDoesNotExist()
    }

    @Test
    fun projectRowMenuClosesWithoutReopeningWhenActionsBecomeUnavailable() {
        val project = ConfirmedProject(MENU_PROJECT, "Research", MENU_TEST_DATE, MENU_TEST_DATE)
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = emptyList(),
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList =
                        ProjectListUiState(
                            rows = listOf(project),
                            phase = ChatReadPhase.Ready,
                            source = ChatListSource.Network,
                            hasArchiveMetadata = true,
                        ),
                ),
            )
        val chatActionsEnabled = mutableStateOf(true)
        val newChatEnabled = mutableStateOf(true)
        setChatListContent(
            uiState,
            chatActionsEnabled = chatActionsEnabled,
            newChatEnabled = newChatEnabled,
        )

        compose.onNodeWithText("Research").performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Rename").assertIsDisplayed()

        compose.runOnIdle {
            chatActionsEnabled.value = false
            newChatEnabled.value = false
        }
        compose.onNodeWithText("Rename").assertDoesNotExist()

        compose.runOnIdle {
            chatActionsEnabled.value = true
            newChatEnabled.value = true
        }
        compose.onNodeWithText("Rename").assertDoesNotExist()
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
                    listOf(
                        chat(MENU_CHAT_A, "Muted chat")
                            .copy(projectId = MENU_PROJECT, muted = true),
                    ),
            )
        val uiState = mutableStateOf(archived)
        val newChats = mutableListOf<String?>()
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            newChat = { newChats += it },
        )
        val newInProject = compose.onNodeWithText("New chat in this Project")
        val projectRow = compose.onNodeWithText("Research")
        compose.onNodeWithText("No chats in this Project.").assertIsDisplayed()
        newInProject.assertDoesNotExist()

        for (filterState in listOf(archived, muted)) {
            compose.runOnIdle { uiState.value = filterState }
            projectRow.performTouchInput { swipe(center, center + Offset(100.dp.toPx(), 0f)) }
            compose.runOnIdle { assertTrue(newChats.isEmpty()) }
            projectRow.performSemanticsAction(SemanticsActions.OnLongClick)
            newInProject.assertDoesNotExist()
            compose.onNodeWithText("Restore Project").assertIsDisplayed().performClick()
        }

        compose.runOnIdle {
            uiState.value =
                muted.copy(
                    projectList =
                        projects.copy(rows = listOf(archivedProject.copy(archived = false))),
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
        settings.assertIsDisplayed()
        more.assertDoesNotExist()

        compose.runOnIdle { update.value = UpdateToolbarAction("Update available", activate = {}) }
        settings.assertDoesNotExist()
        more.performClick()
        compose.onNodeWithText("Settings").assertIsDisplayed()
        compose.onNodeWithText("Filter").assertIsDisplayed()

        // Losing the update replaces Overflow with direct Settings and closes its popup.
        compose.runOnIdle { update.value = null }
        compose.onNodeWithText("Settings").assertDoesNotExist()
        settings.assertIsDisplayed()

        // Opening Filter inside Overflow stays open if update clears and returns.
        compose.runOnIdle { update.value = UpdateToolbarAction("Update available", activate = {}) }
        more.performClick()
        compose.onNodeWithText("Filter").performClick()
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        compose.runOnIdle { update.value = null }
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        compose.runOnIdle { update.value = UpdateToolbarAction("Update available", activate = {}) }
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        // Losing both actions closes Filter without reopening when they return.
        compose.runOnIdle { filterEnabled.value = false }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()

        compose.runOnIdle { filterEnabled.value = true }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()

        // Reopen Filter and verify leaving a filter-capable screen closes without reopening.
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.onNodeWithText("Filter").performClick()
        compose.onNodeWithText("Mark all as read").assertIsDisplayed()

        compose.runOnIdle { showFilter.value = false }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()

        compose.runOnIdle { showFilter.value = true }
        compose.onNodeWithText("Mark all as read").assertDoesNotExist()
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
        compose.onNodeWithText("Filter").assertIsDisplayed()
        pressSystemBack()
        compose.onNodeWithText("More").assertIsDisplayed()
        pressSystemBack()
        popup.assertDoesNotExist()

        compose.runOnIdle { page.value = 2 }
        compose.onNodeWithText("Filter").assertIsDisplayed()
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
    fun workspaceMenuPreservesUserKeyboardFocusWhenEnabledItemsUpdate() = keyboard {
        val firstEnabled = mutableStateOf(true)
        val prependExtra = mutableStateOf(false)
        val toggledThirdLabel = mutableStateOf("Item 3")
        val mode =
            object : InputModeManager {
                override val inputMode = InputMode.Keyboard

                override fun requestInputMode(inputMode: InputMode) =
                    inputMode == InputMode.Keyboard
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides mode) {
                OkouTheme {
                    WorkspaceMenu(
                        expanded = true,
                        items =
                            buildList {
                                if (prependExtra.value) {
                                    add(WorkspaceMenuItem("Prepended") {})
                                }
                                add(WorkspaceMenuItem("Item 0", enabled = firstEnabled.value) {})
                                add(WorkspaceMenuItem("Item 1") {})
                                add(WorkspaceMenuItem("Item 2", selected = true) {})
                                add(
                                    WorkspaceMenuItem(
                                        toggledThirdLabel.value,
                                        key = "item_3",
                                    ) {},
                                )
                            },
                        close = {},
                        showSelectedOnOpen = true,
                    )
                }
            }
        }

        compose.onNodeWithText("Item 2").assertIsFocused()
        compose.onNodeWithText("Item 2").performKeyInput { pressKey(Key.DirectionDown) }
        compose.onNodeWithText("Item 3").assertIsFocused()

        compose.runOnIdle { firstEnabled.value = false }
        compose.onNodeWithText("Item 3").assertIsFocused()

        // Inserting an item above the focused item preserves focus on Item 3.
        compose.runOnIdle { prependExtra.value = true }
        compose.onNodeWithText("Item 3").assertIsFocused()

        // Toggling the label of a keyed item preserves focus on that item.
        compose.runOnIdle { toggledThirdLabel.value = "Item 3 updated" }
        compose.onNodeWithText("Item 3 updated").assertIsFocused()

        // Removing the prepended item keeps focus on Item 3 updated and relative navigation intact.
        compose.runOnIdle { prependExtra.value = false }
        compose.onNodeWithText("Item 3 updated").assertIsFocused()
        compose.onNodeWithText("Item 3 updated").performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithText("Item 2").assertIsFocused()
    }

    @Test
    fun workspaceMenuFocusesSelectedItemEvenWhenSiblingEnabledChangesBeforeFrame() = keyboard {
        val firstEnabled = mutableStateOf(true)
        val includeSelected = mutableStateOf(true)
        val currentMode = mutableStateOf(InputMode.Touch)
        val mode =
            object : InputModeManager {
                override val inputMode: InputMode
                    get() = currentMode.value

                override fun requestInputMode(inputMode: InputMode) = inputMode == currentMode.value
            }
        compose.setContent {
            CompositionLocalProvider(LocalInputModeManager provides mode) {
                OkouTheme {
                    WorkspaceMenu(
                        expanded = true,
                        items =
                            buildList {
                                add(WorkspaceMenuItem("Item 0", enabled = firstEnabled.value) {})
                                add(WorkspaceMenuItem("Item 1") {})
                                if (includeSelected.value) {
                                    add(WorkspaceMenuItem("Item 2", selected = true) {})
                                }
                            },
                        close = {},
                        showSelectedOnOpen = true,
                    )
                }
            }
        }

        // Switching to Keyboard while another item updates on the same turn still focuses Item 2.
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { currentMode.value = InputMode.Keyboard }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnUiThread { firstEnabled.value = false }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.onNodeWithText("Item 2").assertIsFocused()

        // Removing the selected item cleanly falls back to the first enabled item.
        compose.runOnIdle { includeSelected.value = false }
        compose.onNodeWithText("Item 1").assertIsFocused()
    }

    @Test
    fun workflowTimePickerClosesWithoutReopeningWhenEditorBecomesDisabled() {
        val store = ViewModelStore()
        try {
            val detail =
                WorkflowDetail(
                    id = MENU_PROJECT,
                    name = "daily-check",
                    displayName = "Daily check",
                    description = null,
                    visibility = WorkflowDetailVisibility.PRIVATE,
                    ownerUserId = "user-a",
                    createdAt = MENU_TEST_DATE,
                    canManage = true,
                    canPublish = true,
                    official = null,
                    importSource = null,
                    createdByUserId = "user-a",
                    updatedByUserId = "user-a",
                    updatedAt = MENU_TEST_DATE,
                    instruction = null,
                    files = null,
                    fileContents = null,
                    automations = emptyList(),
                )
            val service =
                object : WorkflowService {
                    override suspend fun workflows(): Workflows = error("unused")

                    override suspend fun workflow(id: String): WorkflowDetail = error("unused")

                    override suspend fun workflowAutomations(): WorkspaceWorkflowAutomations =
                        error("unused")

                    override suspend fun workflowConnections(): Set<String> = error("unused")

                    override suspend fun updateWorkflow(
                        id: String,
                        request: UpdateWorkflowRequest,
                    ): WorkflowDetail = error("unused")

                    override suspend fun createAutomation(
                        workflowId: String,
                        request: CreateWorkflowAutomationRequest,
                    ): WorkflowAutomation = error("unused")

                    override suspend fun updateAutomation(
                        id: String,
                        request: UpdateWorkflowAutomationRequest,
                    ): WorkflowAutomation = error("unused")

                    override suspend fun setAutomationEnabled(
                        id: String,
                        enabled: Boolean,
                    ): WorkflowAutomation = error("unused")
                }
            val model =
                ViewModelProvider(
                    store,
                    viewModelFactory { initializer { WorkflowModel(service, { true }, {}) } },
                )[WorkflowModel::class.java]
            val editing =
                WorkflowEditSession.Rule(
                    WorkflowEdit.Rule(id = null, original = RuleFields(timezone = "UTC")),
                )
            val writing = mutableStateOf(false)
            compose.setContent {
                OkouTheme {
                    WorkflowEditor(
                        detail = detail,
                        editing = editing,
                        state = WorkflowState(writing = writing.value),
                        model = model,
                        wide = false,
                        feedback = {},
                        discarding = false,
                        onCancel = {},
                        onViewConnection = null,
                        restoreConnectionFocus = false,
                        onConnectionFocusRestored = {},
                    )
                }
            }

            compose.onNodeWithText("09:00").performClick()
            var dialog: TimePickerDialog? = null
            compose.runOnIdle {
                dialog = ShadowDialog.getLatestDialog() as TimePickerDialog
                assertTrue(checkNotNull(dialog).isShowing)
            }

            compose.runOnIdle { writing.value = true }
            compose.runOnIdle { assertFalse(checkNotNull(dialog).isShowing) }

            compose.runOnIdle { writing.value = false }
            compose.runOnIdle {
                assertSame(dialog, ShadowDialog.getLatestDialog())
                assertFalse(checkNotNull(dialog).isShowing)
            }
        } finally {
            store.clear()
        }
    }

    @Test
    fun deleteDialogsCloseWithoutReopeningWhenTargetHidesOrListLeavesView() {
        val chatA = chat(MENU_CHAT_A, "Chat A")
        val uiState =
            mutableStateOf(
                ChatListUiState(
                    threads = listOf(chatA),
                    listPhase = ChatReadPhase.Ready,
                    confirmedAt = 100L,
                    source = ChatListSource.Network,
                    projectList = ProjectListUiState(source = ChatListSource.Network),
                    indicators = Indicators(emptyMap(), emptyMap()),
                ),
            )
        val chatActionsEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled = chatActionsEnabled)

        compose
            .onNodeWithTag("chat_$MENU_CHAT_A")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Delete chat").performClick()
        compose.onNodeWithText("Delete chat?").assertIsDisplayed()

        // Concurrent optimistic delete hides the row while listPhase is Loading; rollback must not
        // zombie-reopen the dismissed dialog.
        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(
                    threads = listOf(chatA.copy(hidden = true)),
                    listPhase = ChatReadPhase.Loading,
                )
        }
        compose.onNodeWithText("Delete chat?").assertDoesNotExist()

        compose.runOnIdle {
            uiState.value =
                uiState.value.copy(threads = listOf(chatA), listPhase = ChatReadPhase.Ready)
        }
        compose.onNodeWithText("Delete chat?").assertDoesNotExist()

        // Disabling chat actions also closes an open DeleteChatDialog without reopening later.
        compose
            .onNodeWithTag("chat_$MENU_CHAT_A")
            .performSemanticsAction(SemanticsActions.OnLongClick)
        compose.onNodeWithText("Delete chat").performClick()
        compose.onNodeWithText("Delete chat?").assertIsDisplayed()

        compose.runOnIdle { chatActionsEnabled.value = false }
        compose.onNodeWithText("Delete chat?").assertDoesNotExist()

        compose.runOnIdle { chatActionsEnabled.value = true }
        compose.onNodeWithText("Delete chat?").assertDoesNotExist()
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
                        firstSendFeedbackTarget = null,
                        firstSendFailure = null,
                        dismissFirstSendFailure = {},
                        connectorOptions = null,
                        connectorFeedbackInSheet = false,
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

            compose.onNodeWithText("Delete Project?").assertIsDisplayed()

            // Leaving the chat list while projectsPhase is Loading clears confirmingProjectDelete.
            compose.runOnIdle { showChatList.value = false }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
            compose.runOnIdle { assertNull(confirmingProjectDelete.value) }

            compose.runOnIdle { showChatList.value = true }
            compose.onNodeWithText("Delete Project?").assertDoesNotExist()
        } finally {
            store.clear()
            runBlocking { cacheStore.close() }
        }
    }

    private fun keyboard(block: () -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        try {
            block()
        } finally {
            instrumentation.resetInTouchMode()
        }
    }
}

internal abstract class ChatListInteractionFixture {
    @get:Rule val compose = createComposeRule()

    protected lateinit var chatListState: LazyListState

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

    protected fun showProjectPair(
        upper: ConfirmedChat,
        filter: ChatListFilter = ChatListFilter.Inbox,
        extraRows: Int = 8,
    ): MutableState<ChatListUiState> {
        val archived = filter == ChatListFilter.Archived
        val initial =
            projectList(
                    upper.copy(projectId = MENU_PROJECT),
                    chat(MENU_CHAT_A, "Child").copy(projectId = MENU_PROJECT, archived = archived),
                    chat(MENU_CHAT_B, "Next").copy(archived = archived),
                    *Array(extraRows) { chat("next-$it", "Next $it").copy(archived = archived) },
                )
                .copy(filter = filter)
        val state = mutableStateOf(initial)
        setChatListContent(
            state,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = { id, action ->
                state.value =
                    state.value.copy(
                        threads =
                            state.value.threads.map {
                                if (it.id == id) it.copy(archived = action == ChatRowAction.Archive)
                                else it
                            },
                    )
                true
            },
        )
        return state
    }

    protected fun scrollFromChatTop(id: String, distance: Dp) {
        val list = compose.onNodeWithTag("chat_list").performScrollToKey(id)
        val pixels = with(compose.density) { distance.toPx() }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, pixels)) }
        val top = compose.onNodeWithTag("chat_$id").getUnclippedBoundsInRoot().top
        assertEquals(list.getUnclippedBoundsInRoot().top - distance, top)
    }

    protected fun swipeAndTrackNextRow(
        first: String = MENU_CHAT_A,
        interruptAt: Int = 7,
        onFrame: (() -> Unit)? = null,
        duringExit: ((advanceFrames: (Int) -> Unit) -> Unit)? = null,
    ): List<Dp> {
        val next = compose.onNodeWithTag("chat_$MENU_CHAT_B")
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("chat_$first").performTouchInput {
                swipe(center, center - Offset(96.dp.toPx(), 0f))
            }
            val positions = mutableListOf<Dp>()
            fun advanceFrames(count: Int) {
                repeat(count) {
                    compose.mainClock.advanceTimeByFrame()
                    positions.add(next.getUnclippedBoundsInRoot().top)
                    onFrame?.invoke()
                }
            }
            if (duringExit != null) {
                advanceFrames(interruptAt)
                duringExit(::advanceFrames)
            }
            advanceFrames(20)
            return positions
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    protected fun assertSmoothClose(positions: List<Dp>, target: Dp) {
        assertEquals(target, positions.last())
        assertTrue(
            "Expected continuous motion: $positions",
            positions.zipWithNext().all { (a, b) -> a >= b },
        )
        assertTrue(
            "Expected a smooth landing: $positions",
            positions.any { it > target && it <= target + 4.dp },
        )
    }

    @Composable
    private fun ChatListTestTheme(fontScale: Float, content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalDensity provides Density(LocalDensity.current.density, fontScale),
        ) {
            OkouTheme(content = content)
        }
    }

    protected fun setChatListContent(
        uiState: androidx.compose.runtime.State<ChatListUiState>,
        chatActionsEnabled: androidx.compose.runtime.State<Boolean> = mutableStateOf(true),
        newChatEnabled: androidx.compose.runtime.State<Boolean> = mutableStateOf(true),
        performRowAction: (String, ChatRowAction) -> Boolean = { _, _ -> false },
        expandProjects: Set<String> = emptySet(),
        newChat: (String?) -> Unit = {},
        fontScale: Float = 1f,
        open: (ConfirmedChat) -> Unit = {},
    ) {
        compose.setContent {
            ChatListTestTheme(fontScale) {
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
                    startupSyncPending = false,
                    startupPending = false,
                    startupRecovery = null,
                    expandProjects = expandProjects,
                    feedback = {},
                )
            }
        }
    }

    protected fun chat(
        id: String,
        title: String,
        pinnedAt: String? = null,
        pinOrder: String? = null,
    ) =
        ConfirmedChat(
            id = id,
            projectId = null,
            title = title,
            createdAt = MENU_TEST_DATE,
            updatedAt = MENU_TEST_DATE,
            sortAt = MENU_TEST_DATE,
            pinnedAt = pinnedAt,
            archived = false,
            renamedAt = null,
            pinOrder = pinOrder,
        )
}
