package ai.okou.android

import ai.okou.android.auth.*
import ai.okou.android.chat.*
import ai.okou.android.chat.ChatReadPhase as Phase
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.robolectric.annotation.*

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
            advanceAndExpect(200) { assertTrue(neighbor.bounds().top < during) }
            outgoing.assertDoesNotExist()
        }
    }

    @Test
    fun pendingGroupsReorderWhileAnotherChatIsLeavingTheInbox() {
        val latest = ProvisionalChat("latest", "a")
        val other = ProvisionalChat("other", "b")
        val earlier = ProvisionalChat("earlier", "a")
        val initial =
            networkList(chat(MENU_CHAT_A, "Leaving"))
                .withUpdates(acceptedNewChats = listOf(latest, other, earlier))
        val state = showProjectList(initial, ChatRowAction.Archive)
        assertTrue(boundsOf(earlier.threadId).top < boundsOf(other.threadId).top)
        val height = onIdle { requireVisibleItem(MENU_CHAT_A).size }
        compose.runWithManualClock {
            chatNode(MENU_CHAT_A).swipeLeft()
            advance(64)
            state.update { withUpdates(acceptedNewChats = listOf(other, earlier)) }
            advance(64)
            onIdle { assertTrue(requireVisibleItem(MENU_CHAT_A).size in 1 until height) }
            assertTrue(boundsOf(other.threadId).top < boundsOf(earlier.threadId).top)
        }
    }

    @Test
    fun archivingAPinPreservesOrClosesTheSeparator() {
        assertPinnedArchiveMotion(remainingPin = pin(title = "Remaining pin"))
        assertPinnedArchiveMotion(remainingPin = null)
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h800dp")
    fun lastProjectChatClosesCleanlyWithoutEmptyPlaceholder() {
        val child = chat(MENU_CHAT_A, "Draft", projectId = MENU_PROJECT).copy(hasDraft = true)
        showProjectList(projectList(child, chat(MENU_CHAT_B, "Next")), fontScale = 2f)
        val original = boundsOf(MENU_CHAT_A)
        val divider = projectsDivider()
        val positions = swipeAndTrackNextRow()
        text("Show archived chats").assertDoesNotExist()
        assertSmoothClose(positions, original.top + divider)
    }

    @Test
    fun restoringTheLastArchivedMatchClosesItsProjectHeaderWithIt() {
        val destinations = mutableListOf<String?>()
        showProjectList(
            projectList(
                    chat(MENU_CHAT_A, "Archived child", projectId = MENU_PROJECT, archived = true),
                    chat(MENU_CHAT_B, "Next", archived = true),
                )
                .withUpdates(filter = ChatListFilter.Archived),
            expectedAction = ChatRowAction.Unarchive,
            newChat = { destinations += it },
        )
        assertDepartingHeader(destinations, swipeRight = false)
    }

    @Test
    fun syncRemovingTheOtherChildLeavesOneProjectActionDuringArchive() =
        assertPinRemovedDuringArchive()

    @Test
    fun syncDeletingTheLastSwipedChatClosesCleanly() {
        val state = showProjectPair(pin())
        val original = boundsOf(MENU_CHAT_C)
        val divider = projectsDivider()
        val positions =
            swipeBothThenSync(first = MENU_CHAT_C, second = MENU_CHAT_A) {
                state.updateThreads { rows -> rows.filterNot { it.id == MENU_CHAT_A } }
            }
        assertEquals(original.top + divider, positions.last())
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
            row.assertDoesNotExist()
            state.setOnIdle(initial)
        }
        assertEquals(end, positions.last())
        assertMonotonicReturn(positions)
        assertEquals(original, row.displayedBounds())
    }
}

// The clipped list end depends on row heights, so measure them with real font metrics.
@Config(qualifiers = "en-rUS-w400dp-h320dp")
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
    fun overlappingClippedExitsKeepTheActionInPlace() {
        assertOverlappingExits(pin(), clipTop = true)
        assertOverlappingExits(chat(MENU_CHAT_C, "First"), clipTop = true)
    }

    @Test
    fun returningChildKeepsTheNextRowStillWhenThePinIsClipped() =
        assertReturningChildLanding(pin(), 1.dp, framesBeforeSync = 5)

    @Test
    fun archivingTheProjectDuringRestoreKeepsTheClippedChildInView() =
        assertProjectArchivedDuringRestore(clip = 12.dp)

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
}

internal class ChatListMenuStabilityTest : ChatListInteractionFixture() {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun reopeningOnAnotherChatUsesItsHeadingAndActions() {
        val first = chat(MENU_CHAT_A, "Chat A")
        val second = chat(MENU_CHAT_B, "Chat B", muted = true)
        val actions = mutableListOf<Pair<String, ChatRowAction>>()
        setChatListContent(
            mutableStateOf(networkList(first, second)),
            performRowAction = { id, action ->
                actions += id to action
                true
            },
        )
        longClickChat(MENU_CHAT_A)
        text("Mute chat").assertIsDisplayed().press(Key.Escape)
        tag("workspace_popup").assertDoesNotExist()

        longClickChat(MENU_CHAT_B)
        tag("workspace_menu_heading").assertTextEquals("Chat B")
        text("Unmute chat").assertDisplayedAndClick()
        tag("workspace_popup").assertDoesNotExist()
        assertEquals(listOf(MENU_CHAT_B to ChatRowAction.Unmute), actions)
    }

    private fun assertClosesWithoutReopening(target: Node, hide: () -> Unit, restore: () -> Unit) {
        hide()
        target.assertDoesNotExist()
        restore()
        target.assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h270dp")
    fun manageChatStartsAtTheTopAfterScrollingTheRowMenuAtLargeFontSize() {
        setChatListContent(mutableStateOf(networkList(chat(MENU_CHAT_A, "Chat A"))), fontScale = 2f)
        longClickChat(MENU_CHAT_A)
        assertMissing("Rename", "Delete chat")
        text("Manage chat").scrollAndAssertDisplayed().clickAndExpect { assertMissing("Pin chat") }
        assertDisplayed("Rename")
        text("Delete chat").scrollAndAssertDisplayed()
    }

    @Test
    fun managementKeepsDeleteFocusedWhenMoveBecomesAvailable(): Unit =
        withTouchMode(false) {
            val loaded = networkList(chat(MENU_CHAT_A, "Chat A"))
            val uiState = mutableStateOf(loaded.withUpdates(projectList = ProjectListUiState()))
            setChatListContent(uiState)
            longClickChat(MENU_CHAT_A)
            text("Manage chat").clickAndExpect { assertMissing("Move to project") }
            text("Delete chat").focus().assertIsFocused()

            uiState.setOnIdle(loaded)
            assertDisplayed("Move to project")
            text("Delete chat").assertIsFocused()
        }

    @Test
    fun chatStatusRequiresARealTitleWhileManualRenameRemainsAvailable() {
        val uiState = mutableStateOf(networkList(chat(MENU_CHAT_A, " ")))
        setChatListContent(uiState)
        longClickChat(MENU_CHAT_A)
        text("Manage chat").clickAndExpect { assertDisplayedWithout("Rename", "Status") }
        uiState.setOnIdle(networkList(chat(MENU_CHAT_A, " \uFEFF ")))
        assertDisplayedWithout("Rename", "Status")
        uiState.setOnIdle(networkList(chat(MENU_CHAT_A, "Chat A")))
        assertDisplayed("Status")
    }

    @Test
    fun projectRowMenuClosesWithoutReopeningWhenActionsBecomeUnavailable() {
        val uiState = mutableStateOf(projectList().withUpdates(listPhase = Phase.Ready))
        val chatActionsEnabled = mutableStateOf(true)
        val newChatEnabled = mutableStateOf(true)
        setChatListContent(uiState, chatActionsEnabled, newChatEnabled)
        fun setAvailable(enabled: Boolean) = onIdle {
            chatActionsEnabled.value = enabled
            newChatEnabled.value = enabled
        }
        longClickText("Research")
        val rename = text("Rename").assertIsDisplayed()
        assertClosesWithoutReopening(rename, { setAvailable(false) }) { setAvailable(true) }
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
            clickThrough("Manage chat", "Delete chat")
            confirmTitle.assertIsDisplayed()
        }
        // Concurrent optimistic delete hides the row while listPhase is Loading; rollback must not
        // zombie-reopen the dismissed dialog.
        openDeleteConfirm()
        assertClosesWithoutReopening(
            confirmTitle,
            {
                uiState.update {
                    val hidden = chatA.copy(hidden = true)
                    withUpdates(threads = listOf(hidden), listPhase = Phase.Loading)
                }
            },
        ) {
            uiState.update { withUpdates(threads = listOf(chatA), listPhase = Phase.Ready) }
        }
        // Disabling chat actions also closes an open DeleteChatDialog without reopening later.
        openDeleteConfirm()
        assertClosesWithoutReopening(confirmTitle, { chatActionsEnabled.setOnIdle(false) }) {
            chatActionsEnabled.setOnIdle(true)
        }
    }
}
