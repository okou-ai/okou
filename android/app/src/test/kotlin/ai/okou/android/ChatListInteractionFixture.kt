package ai.okou.android

import ai.okou.android.api.generated.Indicators
import ai.okou.android.chat.*
import ai.okou.android.chat.ChatReadPhase as Phase
import androidx.compose.foundation.lazy.*
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.SemanticsNodeInteraction as Node
import androidx.compose.ui.unit.*
import org.junit.Assert.*
import org.robolectric.annotation.*

internal const val MENU_TEST_DATE = "2026-12-06T00:00:00.000Z"
internal const val MENU_CHAT_A = "11111111-1111-4111-8111-111111111111"
internal const val MENU_CHAT_B = "22222222-2222-4222-8222-222222222222"
internal const val MENU_CHAT_C = "44444444-4444-4444-8444-444444444444"
internal const val MENU_PROJECT = "33333333-3333-4333-8333-333333333333"

@Config(qualifiers = "en-rUS-w400dp-h800dp")
internal abstract class ChatListInteractionFixture : ContentComposeFixture() {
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

    protected lateinit var chatListState: LazyListState
    private var mountedList by mutableStateOf<MountedChatList?>(null)
    private var nextMountId = 0

    protected fun chatList() = tag("chat_list")

    protected fun chatNode(id: String) = tag("chat_$id")

    protected fun boundsOf(id: String) = chatNode(id).bounds()

    protected fun Node.tap() = performTouchInput { click() }

    protected fun listTop() = chatList().bounds().top

    protected fun longClickChat(id: String) {
        chatNode(id).performSemanticsAction(SemanticsActions.OnLongClick)
    }

    protected fun longClickText(label: String) {
        text(label).performSemanticsAction(SemanticsActions.OnLongClick)
    }

    protected fun visibleItem(key: Any) =
        chatListState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }

    protected fun requireVisibleItem(key: Any) =
        chatListState.layoutInfo.visibleItemsInfo.first { it.key == key }

    protected fun Int.toDp() = with(compose.density) { toDp() }

    /**
     * Without a [distance], a full swipe as on iOS: from beside the row's trailing edge past half
     * its width, so the release commits the first action. A [distance] drags that far from the
     * centre.
     */
    private fun Node.swipeHorizontal(direction: Float, distance: Dp?, durationMillis: Long?) =
        performTouchInput {
            val edge = if (direction < 0f) centerRight else centerLeft
            val start = if (distance == null) edge + Offset(8.dp.toPx() * direction, 0f) else center
            val reach = distance?.toPx() ?: (width * FULL_SWIPE_SHARE)
            val end = start + Offset(reach * direction, 0f)
            if (durationMillis != null) swipe(start, end, durationMillis = durationMillis)
            else swipe(start, end)
        }

    protected fun Node.swipeLeft(distance: Dp? = null, durationMillis: Long? = null) =
        swipeHorizontal(-1f, distance, durationMillis)

    protected fun Node.swipeRight(distance: Dp? = null, durationMillis: Long? = null) =
        swipeHorizontal(1f, distance, durationMillis)

    protected fun <T> MutableState<T>.setOnIdle(newValue: T): Unit = onIdle { value = newValue }

    protected fun MutableState<ChatListUiState>.update(
        transform: ChatListUiState.() -> ChatListUiState,
    ): Unit = compose.runOnIdle { value = value.transform() }

    protected fun MutableState<ChatListUiState>.updateThreads(
        transform: (List<ConfirmedChat>) -> List<ConfirmedChat>,
    ) {
        value = value.withUpdates(threads = transform(value.threads))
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
        listPhase: Phase = Phase.Ready,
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
                ProjectListUiState(listOf(project()), Phase.Ready, source = ChatListSource.Network),
        )

    protected fun archivedPair(extraRows: Int = 0) =
        projectList(
                chat(MENU_CHAT_C, "First", projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_A, "Second", projectId = MENU_PROJECT, archived = true),
                chat(MENU_CHAT_B, "Next", archived = true),
                *Array(extraRows) { chat("next-$it", "Next $it", archived = true) },
            )
            .withUpdates(filter = ChatListFilter.Archived)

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
                .withUpdates(filter = filter),
        )
    }

    protected fun scrollFromChatTop(id: String, distance: Dp) {
        val list = chatList().performScrollToKey(id)
        val pixels = with(compose.density) { distance.toPx() }
        list.performSemanticsAction(SemanticsActions.ScrollBy) { assertTrue(it(0f, pixels)) }
        assertEquals(list.bounds().top - distance, boundsOf(id).top)
    }

    protected fun assertDepartingHeader(destinations: List<String?>, swipeRight: Boolean) {
        val header = text("Research")
        val target = header.bounds().top
        val list = chatList()
        val headerTop = target - list.bounds().top
        val positions =
            swipeAndTrackNextRow(swipeRight = swipeRight) {
                list.performTouchInput {
                    val start = Offset(centerX, (headerTop + 4.dp).toPx())
                    swipe(start, start + Offset(96.dp.toPx(), 0f), durationMillis = 48)
                }
                onIdle {
                    assertTrue("Departing header opened $destinations", destinations.isEmpty())
                }
                header.assertDoesNotExist()
            }
        assertSmoothClose(positions, target)
        header.assertDoesNotExist()
    }

    protected fun swipeAndTrackNextRow(
        first: String = MENU_CHAT_A,
        swipeRight: Boolean = false,
        interruptAt: Int = 7,
        onFrame: (() -> Unit)? = null,
        duringExit: ((advanceFrames: (Int) -> Unit) -> Unit)? = null,
    ): List<Dp> {
        val next = chatNode(MENU_CHAT_B)
        return compose.runWithManualClockResult {
            if (swipeRight) chatNode(first).swipeRight() else chatNode(first).swipeLeft()
            val positions = mutableListOf<Dp>()
            fun advanceFrames(count: Int) =
                repeat(count) {
                    advanceFrame()
                    positions.add(next.bounds().top)
                    onFrame?.invoke()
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
        if (scrollToPin)
            assertEquals(chatList().performScrollToIndex(2).bounds().top, outgoing.bounds().top)
        val outgoingBounds = outgoing.bounds()
        val originalTop = neighbor.bounds().top
        // As on iOS, no line parts the pins from the rest; the pin on each row marks them. Their
        // boundary takes no space, kept or closed, so the neighbor takes the outgoing pin's place.
        assertEquals(outgoingBounds.bottom, originalTop)
        val expectedTop = outgoingBounds.top
        val positions = swipeAndTrackNextRow()
        val diagnostic = "Expected a visible transition: $positions"
        assertTrue(diagnostic, positions.any { it > expectedTop && it < originalTop })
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
                onIdle { state.setArchived(MENU_CHAT_C, initial.filter == ChatListFilter.Archived) }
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
            state.update { withUpdates(threads = threads.filterNot { it.id == MENU_CHAT_C }) }
        }
        val anchor = if (clip != null) text("Research").displayedBounds().bottom else first.top
        assertTrue("Lost scroll anchor: $positions", anchor > listTop())
        assertEquals(anchor + divider, positions.last())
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
        val end = if (clipTop) listTop() else original.top
        assertEquals(end + divider, positions.last())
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
        assertEquals(restored.bottom + divider, positions.last())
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
                .withUpdates(filter = ChatListFilter.Archived)
        val state =
            showProjectList(initial) { state ->
                { id, action ->
                    assertEquals(ChatRowAction.Unarchive, action)
                    state.value =
                        initial.withUpdates(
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
                withUpdates(
                    projectList =
                        initial.projectList.withUpdates(
                            rows = initial.projects.map { it.copy(archived = true) },
                        ),
                )
            }
        }
        assertMonotonicReturn(positions) { returning ->
            val boundary = divider + if (withPin || clip > 0.dp) original.bottom else original.top
            val diagnostic = "Expected a gradual return: $positions"
            assertTrue(diagnostic, returning.any { it > returning.first() && it < boundary })
        }
        assertEquals(original.bottom + divider, positions.last())
        assertEquals(original, row.displayedBounds())
    }

    protected fun assertMonotonic(message: String, values: List<Dp>, check: (Dp, Dp) -> Boolean) =
        assertTrue(message, values.zipWithNext().all { (a, b) -> check(a, b) })

    protected fun assertMonotonicStep(message: String, values: List<Dp>, shrinking: Boolean): Unit =
        assertMonotonic("$message: $values", values) { a, b ->
            if (shrinking) a >= b && a - b <= 24.dp else a <= b && b - a <= 24.dp
        }

    protected fun assertMonotonicReturn(positions: List<Dp>, check: (List<Dp>) -> Unit = {}) {
        val returning = positions.drop(positions.indexOf(positions.min()))
        assertMonotonic("Unexpected reversal: $positions", returning) { a, b -> a <= b }
        check(returning)
    }

    protected fun assertSmoothClose(positions: List<Dp>, target: Dp) {
        assertEquals(target, positions.last())
        assertMonotonic("Expected continuous motion: $positions", positions) { a, b -> a >= b }
        val diagnostic = "Expected a smooth landing: $positions"
        assertTrue(diagnostic, positions.any { it > target && it <= target + 4.dp })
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
                if (platformScale != null)
                    CompositionLocalProvider(
                        LocalPlatformAnimationScale provides platformScale,
                        content = content,
                    )
                else content()
            }
        }
    }

    @Composable
    private fun MountedList(mount: MountedChatList) =
        ChatListTestTheme(mount.fontScale, mount.layoutDirection, mount.animationScale) {
            val listState = rememberLazyListState()
            chatListState = listState
            TestChatListScreen(
                state = mount.uiState.value,
                open = mount.open,
                performRowAction = mount.performRowAction,
                listState = listState,
                newChat = mount.newChat,
                selectFilter = mount.selectFilter,
                newChatEnabled = mount.newChatEnabled.value,
                chatActionsEnabled = mount.chatActionsEnabled.value,
                expandProjects = mount.expandProjects,
            )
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
            updateAndSettle { mountedList = next }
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
        testConfirmedChat(
            id = id,
            title = title,
            projectId = projectId,
            sortAt = MENU_TEST_DATE,
            pinnedAt = pinnedAt,
            pinOrder = pinOrder,
            archived = archived,
            muted = muted,
        )

    /** As on iOS, a hairline closes the projects above the first chat outside them. */
    protected fun projectsDivider(): Dp = requireVisibleItem("projects_divider").size.toDp()
}

/** How far a full swipe travels, as a share of the row: past the half where it commits. */
internal const val FULL_SWIPE_SHARE = 0.85f
/** A drag from beside a list row's edge that clears half of a 400 dp window's row. */
internal const val FULL_DRAG_DP = 300
