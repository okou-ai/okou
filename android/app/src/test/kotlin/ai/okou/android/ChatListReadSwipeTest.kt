package ai.okou.android

import ai.okou.android.api.generated.Indicators
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.chat.ChatListFilter
import ai.okou.android.chat.ChatListUiState
import ai.okou.android.chat.ChatRowAction
import ai.okou.android.chat.ConfirmedChat
import ai.okou.android.designsystem.foundations.okouColors
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [35],
    qualifiers = "en-rUS-w400dp-h800dp-mdpi",
    application = TestOkouApplication::class,
)
internal class ChatListReadSwipeTest : ChatListInteractionFixture() {
    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadMarkReadSwipeSubmitsOnReleaseRevealsStartActionAndClosesOnlyTheOutgoingSlot() {
        val uiState =
            mutableStateOf(unreadList(chat(MENU_CHAT_A, "Chat A"), chat(MENU_CHAT_B, "Chat B")))
        val requests = mutableListOf<Pair<String, ChatRowAction>>()
        setChatListContent(
            uiState,
            performRowAction = { id, action ->
                requests += id to action
                uiState.value =
                    uiState.value.copy(
                        pendingRowActions = uiState.value.pendingRowActions + (id to action),
                    )
                true
            },
        )
        val outgoing = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        // As on iOS, an unread title is Medium, and Mark read fills the reveal in its sky blue.
        assertEquals(FontWeight.Medium, titleWeight("Chat A"))
        val listBounds = chatList().bounds()
        val outgoingBounds = outgoing.bounds()
        val original = neighbor.bounds().top
        val colors = okouColors(dark = false)
        val armed = colors.swipeReadState.toArgb()
        val surfaceLuminance = colors.tokens.sidebar.luminance()

        compose.runWithManualClock {
            outgoing.performTouchInput {
                down(centerLeft + Offset(8.dp.toPx(), 0f))
                moveTo(centerLeft + Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(180)
            val releaseLeft = outgoing.bounds().left
            outgoing.performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            assertEquals(listOf(MENU_CHAT_A to ChatRowAction.MarkRead), requests)
            assertEquals(original, neighbor.bounds().top)
            outgoing.assertDoesNotExist()
            val pendingExitPixels = chatList().captureToImage().toPixelMap()
            val sampleX = (outgoingBounds.left - listBounds.left + 48.dp).toPxInt()
            val sampleY = (outgoingBounds.top - listBounds.top + 5.dp).toPxInt()
            assertEquals(armed, pendingExitPixels[sampleX, sampleY].toArgb())

            compose.runOnIdle { uiState.setUnread(MENU_CHAT_A, false) }
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            assertEquals(original, neighbor.bounds().top)
            val readExitPixels = chatList().captureToImage().toPixelMap()
            assertEquals(armed, readExitPixels[sampleX, sampleY].toArgb())
            val titleLeft = (releaseLeft - listBounds.left + 14.dp).toPxInt()
            val titleRight = (outgoingBounds.right - listBounds.left - 16.dp).toPxInt()
            val titleTop = (outgoingBounds.top - listBounds.top + 8.dp).toPxInt()
            val titleBottom = (outgoingBounds.bottom - listBounds.top - 8.dp).toPxInt()
            fun PixelMap.titleInk(): Float {
                var total = 0f
                for (y in titleTop until titleBottom) {
                    for (x in titleLeft until titleRight) {
                        total += (surfaceLuminance - this[x, y].luminance()).coerceAtLeast(0f)
                    }
                }
                return total
            }
            val unreadInk = pendingExitPixels.titleInk()
            val readInk = readExitPixels.titleInk()
            assertTrue(
                "Expected unread weight to clear on release: $unreadInk -> $readInk",
                readInk > 0f && readInk < unreadInk,
            )

            compose.mainClock.advanceTimeBy(96)
            val during = neighbor.bounds().top
            assertTrue(during < original && during > outgoingBounds.top)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(outgoingBounds.top, neighbor.bounds().top)
            outgoing.assertDoesNotExist()
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun unreadMarkReadSwipeExitsTowardStartEdgeInRtl() {
        val uiState =
            mutableStateOf(unreadList(chat(MENU_CHAT_A, "Chat A"), chat(MENU_CHAT_B, "Chat B")))
        setChatListContent(
            uiState,
            layoutDirection = LayoutDirection.Rtl,
            performRowAction = markReadOnSwipe(uiState),
        )
        val outgoing = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        val listBounds = chatList().bounds()
        val outgoingBounds = outgoing.bounds()
        val armed = okouColors(dark = false).swipeReadState.toArgb()

        val positions = compose.runWithManualClockResult {
            outgoing.performTouchInput {
                down(centerRight - Offset(8.dp.toPx(), 0f))
                moveTo(centerRight - Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(180)
            outgoing.performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            outgoing.assertDoesNotExist()
            val pixels = chatList().captureToImage().toPixelMap()
            val sampleX = (outgoingBounds.right - listBounds.left - 48.dp).toPxInt()
            val sampleY = (outgoingBounds.top - listBounds.top + 5.dp).toPxInt()
            assertEquals(armed, pixels[sampleX, sampleY].toArgb())
            val samples = mutableListOf(neighbor.bounds().top)
            repeat(20) {
                compose.mainClock.advanceTimeByFrame()
                samples.add(neighbor.bounds().top)
            }
            samples
        }
        assertSmoothClose(positions, outgoingBounds.top)
        outgoing.assertDoesNotExist()
    }

    @Test
    fun unreadMarkReadOnBottomPinKeepsSeparatorAtFullHeight() =
        assertPinnedReadMotion(remainingPin = pin(title = "Remaining pin"))

    @Test
    fun unreadMarkReadOnOnlyPinClosesSeparatorWithTheRow() =
        assertPinnedReadMotion(remainingPin = null)

    private fun assertPinnedReadMotion(remainingPin: ConfirmedChat?) {
        val pinned = pin(MENU_CHAT_A, "Outgoing pin")
        val ordinary = chat(MENU_CHAT_B, "Ordinary chat")
        val rows = listOfNotNull(remainingPin, pinned, ordinary)
        val uiState = mutableStateOf(unreadList(*rows.toTypedArray()))
        setChatListContent(uiState, performRowAction = markReadOnSwipe(uiState))
        val outgoing = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        val outgoingBounds = outgoing.bounds()
        val originalTop = neighbor.bounds().top
        // As on iOS, no line parts the pins from the rest; the pin on each row marks them. Their
        // boundary takes no space, kept or closed, so the neighbor takes the outgoing pin's place.
        assertEquals(outgoingBounds.bottom, originalTop)
        val expectedTop = outgoingBounds.top

        val positions = swipeRightAndTrackNextRow()
        assertTrue(
            "Expected a visible transition: $positions",
            positions.any { it > expectedTop && it < originalTop },
        )
        assertSmoothClose(positions, expectedTop)
        outgoing.assertDoesNotExist()
    }

    @Test
    fun unreadMarkReadOnLastOrdinaryChatClosesSeparatorAboveIt() {
        val uiState =
            mutableStateOf(
                unreadList(
                    pin(projectId = MENU_PROJECT),
                    chat(MENU_CHAT_A, "Ordinary", projectId = MENU_PROJECT),
                    chat(MENU_CHAT_B, "Next"),
                    includeProject = true,
                ),
            )
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = markReadOnSwipe(uiState),
        )
        val pinRow = chatNode(MENU_CHAT_C)
        val target = pinRow.bounds().bottom + projectsDivider()
        val positions = swipeRightAndTrackNextRow()
        assertSmoothClose(positions, target)
        chatNode(MENU_CHAT_A).assertDoesNotExist()
    }

    @Test
    fun unreadMarkReadOnLastProjectChildClosesProjectHeaderWithoutEmptyAction() {
        val destinations = mutableListOf<String?>()
        val uiState =
            mutableStateOf(
                unreadList(
                    chat(MENU_CHAT_A, "Unread child", projectId = MENU_PROJECT),
                    chat(MENU_CHAT_B, "Next"),
                    includeProject = true,
                ),
            )
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            newChat = { destinations += it },
            performRowAction = markReadOnSwipe(uiState),
        )
        val header = text("Research")
        val target = header.bounds().top
        val list = chatList()
        val headerTop = target - list.bounds().top
        val positions = swipeRightAndTrackNextRow {
            list.performTouchInput {
                val start = Offset(20.dp.toPx(), (headerTop + 4.dp).toPx())
                swipe(start, start + Offset(FULL_DRAG_DP.dp.toPx(), 0f), durationMillis = 48)
            }
            compose.runOnIdle {
                assertTrue("Departing header opened $destinations", destinations.isEmpty())
            }
            header.assertDoesNotExist()
        }
        assertSmoothClose(positions, target)
        header.assertDoesNotExist()
        emptyProjectLine().assertDoesNotExist()
    }

    @Test
    fun unreadMarkReadRollbackReversesRowAndProjectHeaderSmoothly() {
        val uiState =
            mutableStateOf(
                unreadList(
                    chat(MENU_CHAT_A, "Unread child", projectId = MENU_PROJECT),
                    chat(MENU_CHAT_B, "Next"),
                    includeProject = true,
                ),
            )
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = markReadOnSwipe(uiState),
        )
        val originalNextTop = boundsOf(MENU_CHAT_B).top
        val positions =
            swipeRightAndTrackNextRow(interruptAt = 6) {
                compose.runOnIdle { uiState.setUnread(MENU_CHAT_A, true) }
            }
        assertTrue("Expected exit before rollback: $positions", positions.min() < originalNextTop)
        assertMonotonicReturn(positions) { returning ->
            assertTrue("Expected smooth return: $positions", returning.last() == originalNextTop)
        }
        text("Research").assertIsDisplayed()
        chatNode(MENU_CHAT_A).assertIsDisplayed()
        assertEquals(FontWeight.Medium, titleWeight("Unread child"))
    }

    @Test
    fun unreadMarkReadOnLastUnreadChatWaitsBeforeShowingEmptyState() {
        val uiState = mutableStateOf(unreadList(chat(MENU_CHAT_A, "Only unread")))
        setChatListContent(uiState, performRowAction = markReadOnSwipe(uiState))
        val empty = text("No unread chats")
        empty.assertDoesNotExist()
        compose.runWithManualClock {
            chatNode(MENU_CHAT_A).swipeRight()
            compose.mainClock.advanceTimeBy(64)
            empty.assertDoesNotExist()
            // The row leaves over the inbox's 250 ms; the empty state follows it.
            compose.mainClock.advanceTimeBy(300)
            chatNode(MENU_CHAT_A).assertDoesNotExist()
            empty.assertIsDisplayed()
        }
    }

    @Test
    fun syncedUnreadChildTakesProjectSlotDuringLastMarkReadExit() {
        val child = pin(MENU_CHAT_A, "Child", projectId = MENU_PROJECT)
        val incoming = chat(MENU_CHAT_C, "Incoming", projectId = MENU_PROJECT)
        val uiState =
            mutableStateOf(unreadList(child, chat(MENU_CHAT_B, "Next"), includeProject = true))
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = markReadOnSwipe(uiState),
        )
        val original = boundsOf(MENU_CHAT_A)
        val end = original.bottom + projectsDivider()
        val positions = swipeRightAndTrackNextRow {
            chatNode(MENU_CHAT_A).assertDoesNotExist()
            uiState.update {
                val current = indicators ?: Indicators(emptyMap(), emptyMap())
                copy(
                    threads = threads + incoming,
                    indicators =
                        current.copy(
                            threads =
                                current.threads + (incoming.id to IndicatorsThreadsValue.UNREAD),
                            unreadAt = current.unreadAt + (incoming.id to MENU_TEST_DATE),
                        ),
                )
            }
        }
        assertTrue("Header should close before sync: $positions", positions.min() < end)
        assertTrue("Extra unread row: $positions", positions.max() <= end)
        assertEquals(end, positions.last())
        assertEquals(original, chatNode(MENU_CHAT_C).displayedBounds())
        emptyProjectLine().assertDoesNotExist()
    }

    @Test
    fun syncMutingChatDropsExitingUnreadSwipeCleanly() {
        val uiState =
            mutableStateOf(unreadList(chat(MENU_CHAT_A, "Chat A"), chat(MENU_CHAT_B, "Chat B")))
        setChatListContent(uiState, performRowAction = markReadOnSwipe(uiState))
        val target = boundsOf(MENU_CHAT_A).top
        val positions =
            swipeRightAndTrackNextRow(interruptAt = 4) {
                uiState.update {
                    copy(
                        threads =
                            threads.map {
                                if (it.id == MENU_CHAT_A) it.copy(muted = true) else it
                            },
                    )
                }
            }
        assertEquals(target, positions.last())
        chatNode(MENU_CHAT_A).assertDoesNotExist()
        chatNode(MENU_CHAT_B).assertIsDisplayed()
    }

    @Test
    fun syncArchivingProjectDropsExitingUnreadSwipeCleanly() {
        val uiState =
            mutableStateOf(
                unreadList(
                    chat(MENU_CHAT_A, "Child", projectId = MENU_PROJECT),
                    chat(MENU_CHAT_B, "Next"),
                    includeProject = true,
                ),
            )
        setChatListContent(
            uiState,
            expandProjects = setOf(MENU_PROJECT),
            performRowAction = markReadOnSwipe(uiState),
        )
        val target = text("Research").bounds().top
        val positions =
            swipeRightAndTrackNextRow(interruptAt = 4) {
                uiState.update {
                    copy(
                        projectList =
                            projectList.copy(
                                rows = projectList.rows.map { it.copy(archived = true) },
                            ),
                    )
                }
            }
        assertEquals(target, positions.last())
        text("Research").assertDoesNotExist()
        chatNode(MENU_CHAT_A).assertDoesNotExist()
        chatNode(MENU_CHAT_B).assertIsDisplayed()
    }

    @Test
    fun unreadMarkReadAtReducedMotionRemovesRowImmediately() {
        val uiState =
            mutableStateOf(unreadList(chat(MENU_CHAT_A, "Chat A"), chat(MENU_CHAT_B, "Chat B")))
        setChatListContent(
            uiState,
            animationScale = 0f,
            performRowAction = markReadOnSwipe(uiState),
        )
        val target = boundsOf(MENU_CHAT_A).top
        val restingStart = boundsOf(MENU_CHAT_A).left
        compose.runWithManualClock {
            chatNode(MENU_CHAT_A).performTouchInput {
                down(centerLeft + Offset(8.dp.toPx(), 0f))
                moveTo(centerLeft + Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            assertTrue(chatNode(MENU_CHAT_A).bounds().left > restingStart)
            chatNode(MENU_CHAT_A).performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            chatNode(MENU_CHAT_A).assertDoesNotExist()
            assertEquals(target, boundsOf(MENU_CHAT_B).top)
        }
    }

    @Test
    fun inboxMarkReadSwipeReturnsInPlaceWhilePending() =
        assertInFilterReadSwipeReturn(
            filter = ChatListFilter.Inbox,
            initiallyUnread = true,
            expectedAction = ChatRowAction.MarkRead,
        )

    @Test
    fun archivedMarkUnreadSwipeReturnsInPlaceWhilePending() =
        assertInFilterReadSwipeReturn(
            filter = ChatListFilter.Archived,
            initiallyUnread = false,
            expectedAction = ChatRowAction.MarkUnread,
        )

    private fun assertInFilterReadSwipeReturn(
        filter: ChatListFilter,
        initiallyUnread: Boolean,
        expectedAction: ChatRowAction,
    ) {
        val archived = filter == ChatListFilter.Archived
        val indicators =
            if (initiallyUnread) {
                Indicators(
                    threads = mapOf(MENU_CHAT_A to IndicatorsThreadsValue.UNREAD),
                    unreadAt = mapOf(MENU_CHAT_A to MENU_TEST_DATE),
                )
            } else Indicators(emptyMap(), emptyMap())
        val uiState =
            mutableStateOf(
                networkList(
                        listOf(
                            chat(MENU_CHAT_A, "Chat A", archived = archived),
                            chat(MENU_CHAT_B, "Chat B", archived = archived),
                        ),
                        filter = filter,
                    )
                    .copy(indicators = indicators),
            )
        val opened = mutableListOf<String>()
        val requests = mutableListOf<Pair<String, ChatRowAction>>()
        setChatListContent(
            uiState,
            open = { opened += it.id },
            performRowAction = { id, action ->
                requests += id to action
                uiState.setUnread(id, action == ChatRowAction.MarkUnread)
                uiState.value =
                    uiState.value.copy(
                        pendingRowActions = uiState.value.pendingRowActions + (id to action),
                    )
                true
            },
        )
        val row = chatNode(MENU_CHAT_A)
        val neighbor = chatNode(MENU_CHAT_B)
        val restingStart = row.bounds().left
        val neighborTop = neighbor.bounds().top
        assertEquals(
            if (initiallyUnread) FontWeight.Medium else FontWeight.Normal,
            titleWeight("Chat A"),
        )
        compose.runWithManualClock {
            row.performTouchInput {
                down(centerLeft + Offset(8.dp.toPx(), 0f))
                moveTo(centerLeft + Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            compose.mainClock.advanceTimeBy(48)
            val releaseStart = row.bounds().left
            assertTrue(
                "$filter release=$releaseStart rest=$restingStart",
                releaseStart > restingStart,
            )
            row.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(32)
            assertEquals(listOf(MENU_CHAT_A to expectedAction), requests)
            assertEquals(
                if (initiallyUnread) FontWeight.Normal else FontWeight.Medium,
                titleWeight("Chat A"),
            )
            compose.mainClock.advanceTimeBy(64)
            val returningStart = row.bounds().left
            assertTrue(
                "$filter return: $releaseStart -> $returningStart -> $restingStart",
                returningStart > restingStart && returningStart < releaseStart,
            )
            assertEquals(neighborTop, neighbor.bounds().top)
            compose.mainClock.advanceTimeBy(200)
            assertEquals(restingStart, row.bounds().left)
            assertEquals(neighborTop, neighbor.bounds().top)
        }
        uiState.update { copy(pendingRowActions = emptyMap()) }
        row.performTouchInput { click() }
        compose.runOnIdle { assertEquals(listOf(MENU_CHAT_A), opened) }
    }

    @Test
    fun projectHeaderNewChatSwipeReturnsInPlace() {
        val destinations = mutableListOf<String?>()
        val uiState =
            mutableStateOf(projectList(chat(MENU_CHAT_A, "Child", projectId = MENU_PROJECT)))
        setChatListContent(uiState, newChat = { destinations += it })
        val header = text("Research")
        val restingStart = header.bounds().left
        compose.runWithManualClock {
            header.performTouchInput {
                down(centerLeft + Offset(8.dp.toPx(), 0f))
                moveTo(centerLeft + Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            compose.mainClock.advanceTimeBy(48)
            val releaseStart = header.bounds().left
            assertTrue("Expected displaced header: $releaseStart", releaseStart > restingStart)
            header.performTouchInput { up() }
            compose.mainClock.advanceTimeBy(96)
            val returningStart = header.bounds().left
            assertEquals(listOf(MENU_PROJECT), destinations)
            assertTrue(
                "Expected smooth return: $releaseStart -> $returningStart -> $restingStart",
                returningStart > restingStart && returningStart < releaseStart,
            )
            compose.mainClock.advanceTimeBy(200)
            assertEquals(restingStart, header.bounds().left)
        }
    }

    @Test
    fun projectHeaderNewChatSwipeSnapsImmediatelyAtReducedMotion() {
        val destinations = mutableListOf<String?>()
        val uiState =
            mutableStateOf(projectList(chat(MENU_CHAT_A, "Child", projectId = MENU_PROJECT)))
        setChatListContent(uiState, animationScale = 0f, newChat = { destinations += it })
        val header = text("Research")
        val restingStart = header.bounds().left
        compose.runWithManualClock {
            header.performTouchInput {
                down(centerLeft + Offset(8.dp.toPx(), 0f))
                moveTo(centerLeft + Offset((8 + FULL_DRAG_DP).dp.toPx(), 0f))
            }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(48)
            assertTrue(header.bounds().left > restingStart)
            header.performTouchInput { up() }
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(32)
            assertEquals(listOf(MENU_PROJECT), destinations)
            assertEquals(restingStart, header.bounds().left)
        }
    }

    @Test
    fun menuMarkReadInUnreadDoesNotTriggerSwipeExitMotion() {
        val uiState =
            mutableStateOf(unreadList(chat(MENU_CHAT_A, "Chat A"), chat(MENU_CHAT_B, "Chat B")))
        setChatListContent(uiState, performRowAction = markReadOnSwipe(uiState))
        val target = boundsOf(MENU_CHAT_A).top
        chatNode(MENU_CHAT_A).performSemanticsAction(SemanticsActions.OnLongClick)
        text("Mark as read").assertIsDisplayed()
        val start = boundsOf(MENU_CHAT_B).top
        compose.runWithManualClock {
            text("Mark as read").performClick()
            // As on iOS, the row leaves in place while the next one moves up over 250 ms; it never
            // slides out as a swipe does.
            compose.mainClock.advanceTimeBy(128)
            val during = boundsOf(MENU_CHAT_B).top
            assertTrue("Expected a move: $start -> $during -> $target", during in target..start)
            assertTrue("Expected a move: $start -> $during -> $target", during != start)
            compose.mainClock.advanceTimeBy(200)
            chatNode(MENU_CHAT_A).assertDoesNotExist()
            assertEquals(target, boundsOf(MENU_CHAT_B).top)
        }
    }

    private fun Dp.toPxInt() = with(compose.density) { roundToPx() }

    private fun titleWeight(title: String) =
        text(title, useUnmergedTree = true).textLayoutResult().layoutInput.style.fontWeight

    private fun List<ConfirmedChat>.unreadIndicators() =
        Indicators(
            threads = associate { it.id to IndicatorsThreadsValue.UNREAD },
            unreadAt = associate { it.id to MENU_TEST_DATE },
        )

    private fun MutableState<ChatListUiState>.setUnread(id: String, unread: Boolean) {
        val current = value.indicators ?: Indicators(emptyMap(), emptyMap())
        val nextThreads =
            if (unread) current.threads + (id to IndicatorsThreadsValue.UNREAD)
            else current.threads - id
        val nextUnreadAt =
            if (unread) current.unreadAt + (id to MENU_TEST_DATE) else current.unreadAt - id
        value =
            value.copy(indicators = current.copy(threads = nextThreads, unreadAt = nextUnreadAt))
    }

    private fun unreadList(vararg threads: ConfirmedChat, includeProject: Boolean = false) =
        (if (includeProject) projectList(*threads) else networkList(*threads)).copy(
            filter = ChatListFilter.Unread,
            indicators = threads.toList().unreadIndicators(),
        )

    private fun markReadOnSwipe(
        state: MutableState<ChatListUiState>,
    ): (String, ChatRowAction) -> Boolean = { id, action ->
        assertEquals(ChatRowAction.MarkRead, action)
        state.setUnread(id, false)
        true
    }

    private fun swipeRightAndTrackNextRow(
        first: String = MENU_CHAT_A,
        nextId: String = MENU_CHAT_B,
        interruptAt: Int = 7,
        duringExit: ((advanceFrames: (Int) -> Unit) -> Unit)? = null,
    ): List<Dp> {
        val next = chatNode(nextId)
        return compose.runWithManualClockResult {
            chatNode(first).swipeRight()
            val positions = mutableListOf<Dp>()
            fun advanceFrames(count: Int) {
                repeat(count) {
                    compose.mainClock.advanceTimeByFrame()
                    positions.add(next.bounds().top)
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
}
