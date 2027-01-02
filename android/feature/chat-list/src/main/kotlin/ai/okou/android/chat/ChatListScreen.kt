package ai.okou.android.chat

import ai.okou.android.DirectoryReturnFocus
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.ScrollUnderBar
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.generated.IndicatorsThreadsValue
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouChatRowLabel
import ai.okou.android.designsystem.components.listsandrows.OkouChatStatusColumn
import ai.okou.android.designsystem.components.listsandrows.OkouChatTrailing
import ai.okou.android.designsystem.components.listsandrows.OkouListDivider
import ai.okou.android.designsystem.components.listsandrows.okouLeadingSize
import ai.okou.android.designsystem.components.statusandfeedback.OkouActivityBadge
import ai.okou.android.designsystem.components.statusandfeedback.OkouBadgeKind
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingRow
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.chatlist.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.underFloatingBars
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SnapSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemColors
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemShapes
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collapse
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.expand
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.vectordrawable.graphics.drawable.SeekableAnimatedVectorDrawable
import java.text.NumberFormat
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.first

private val ChatListRowFocusInset = 3.dp

/**
 * The iOS sidebar row on Material's interactive ListItem: at least 48 dp tall
 * (`OkouControl.listRow`), its content 12 dp inside the selection pill so titles start on the page
 * edge, the pill in the control radius. iOS `OkouChatRowLabel` sits in a list row with the same
 * insets.
 */
private val SidebarRowShape = RoundedCornerShape(OkouRadius.control)
internal val SidebarRowPadding = OkouSpace.md

/** The inbox's one leading edge for the header, row content and bottom bar (iOS `pageInset`). */
val SidebarPageEdge = OkouSpace.xxl

val SidebarRowContentPadding =
    PaddingValues(horizontal = SidebarRowPadding, vertical = OkouSpace.xs)

/**
 * A row's line keeps 12 dp above and below it (the item's 4 dp padding and 8 dp here), so a body
 * line fits the 48 dp minimum and, as iOS rows do with Dynamic Type, the row grows as soon as
 * larger text needs more. The padding sits on the content because Material's item measures a
 * one-line minimum of its own inside its content padding.
 */
fun Modifier.sidebarRowLine(): Modifier = padding(vertical = OkouSpace.sm)

private val SidebarRowVerticalPadding = OkouSpace.xs + OkouSpace.sm

/**
 * The list starts 12 dp below the header's controls, as on iOS: the toolbar keeps 8 dp under them
 * and the first row 4 dp more.
 */
private val ListTopSpacing = OkouSpace.xs

/** A project folds on iOS `disclosure`: its rows, their fade and its folder share the spring. */
private val projectPlacement = OkouMotion.disclosure<IntOffset>()
private val projectDisclosure = OkouMotion.disclosure<Float>()
private val immediatePlacement = snap<IntOffset>()

/**
 * As iOS animates every change to its chat rows (archive, pin, delete, a new chat, a reorder, a
 * filter): rows move, appear and leave on `transition`, 250 ms ease-in-out.
 */
private val rowPlacement = OkouMotion.transition<IntOffset>()
private val rowFade = OkouMotion.transition<Float>()

/**
 * The projects' hairline closes or reopens in the second half of a row's slot motion, while the
 * rows slow down, so the list end never moves faster than the rows themselves.
 */
private val ProjectsDividerMotion =
    tween<Float>(
        OkouMotion.transitionMillis / 2,
        delayMillis = OkouMotion.transitionMillis / 2,
        easing = OkouMotion.transitionEasing,
    )
const val ForYouRowKey = "for-you"

data class ForYouEntry(val unread: Long, val selected: Boolean, val open: () -> Unit)

@Composable
fun chatRowShapes(): ListItemShapes =
    ListItemDefaults.shapes(
        shape = SidebarRowShape,
        selectedShape = SidebarRowShape,
        pressedShape = SidebarRowShape,
        focusedShape = SidebarRowShape,
        hoveredShape = SidebarRowShape,
        draggedShape = SidebarRowShape,
    )

/**
 * The sidebar's row colors: no fill at rest, the Web's translucent state-selected layer under the
 * selected chat (iOS keeps the title's own color on it), and the sidebar's ink for titles.
 */
@Composable
fun sidebarRowColors(): ListItemColors {
    val tokens = LocalOkouColors.current.tokens
    return ListItemDefaults.colors(
        containerColor = Color.Transparent,
        contentColor = tokens.sidebarForeground,
        disabledContainerColor = Color.Transparent,
        selectedContainerColor = tokens.stateSelected,
        selectedContentColor = tokens.sidebarForeground,
    )
}

/** A sidebar row's Material frame: 48 dp tall rather than Material's 56 dp one-line item. */
fun Modifier.sidebarRow(): Modifier = fillMaxWidth().heightIn(min = OkouControl.listRow)

@Composable
fun ChatListScreen(
    presentation: ChatListPresentation,
    draftIds: State<Set<String>>,
    open: (ConfirmedChat) -> Unit,
    openProvisional: (ProvisionalChat) -> Unit,
    performRowAction: (String, ChatRowAction) -> Boolean,
    moveFocus: ProjectMoveFocus?,
    onMoveFocusFinished: (ProjectMoveFocus) -> Unit,
    manageChat: (WorkspaceRenameTarget.Chat, Boolean) -> Unit,
    renameProject: (String, Boolean) -> Unit,
    setProjectArchived: (String, Boolean) -> Boolean,
    stepProject: (String, Boolean) -> Boolean,
    renameFocus: WorkspaceRenameTarget?,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    requestDeleteProject: (String) -> Unit,
    confirmingProjectDelete: String?,
    projectExpansion: ProjectExpansionModel?,
    listState: LazyListState,
    undoReturnFocus: DirectoryReturnFocus,
    newChat: (String?) -> Unit,
    selectFilter: (ChatListFilter) -> Unit,
    selectedChatId: String?,
    wide: Boolean,
    newChatEnabled: Boolean,
    chatActionsEnabled: Boolean,
    cachedRowsOpen: Boolean,
    startupPending: Boolean,
    ground: () -> Color,
    openProjectCreation: (() -> Unit)? = null,
    retryLoad: (ChatListResource) -> Unit = {},
    forYou: ForYouEntry? = null,
    barLeading: (@Composable () -> Unit)? = null,
    barTrailing: (@Composable () -> Unit)? = null,
    feedback: @Composable () -> Unit,
) {
    val sample = InboxProbe.sample
    val baseline = sample?.baseline == true
    android.os.Trace.beginSection("IB:compose")
    val before = InboxProbe.begin("prepare")
    val state = presentation.state
    val provisionalChats = state.acceptedNewChats
    val expandProjects = presentation.expandProjects
    val load = presentation.load
    val unreadAt = state.displayUnreadAt
    val archivedProjectIds =
        remember(state.projects, baseline) {
            if (baseline) state.projects.filter { it.archived == true }.mapTo(hashSetOf()) { it.id }
            else state.projects.archivedIds()
        }
    val pendingByProject =
        if (baseline) {
            remember(
                state.threads,
                archivedProjectIds,
                state.projectList.deletingProjectIds,
                state.filter,
                provisionalChats,
            ) {
                if (state.filter != ChatListFilter.Inbox || provisionalChats.isEmpty()) emptyMap()
                else {
                    val confirmedIds =
                        findPresentChatIds(
                            state.threads,
                            provisionalChats.mapTo(hashSetOf()) { it.threadId },
                        )
                    val deletingIds = state.projectList.deletingProjectIds
                    provisionalChats
                        .filterNot {
                            it.threadId in confirmedIds || it.projectId in archivedProjectIds
                        }
                        .groupBy { it.projectId?.takeUnless { id -> id in deletingIds } }
                }
            }
        } else {
            if (state.filter != ChatListFilter.Inbox || provisionalChats.isEmpty()) emptyMap()
            else
                remember(
                    state.threads,
                    archivedProjectIds,
                    state.projectList.deletingProjectIds,
                    provisionalChats,
                ) {
                    val confirmedIds =
                        findPresentChatIds(
                            state.threads,
                            provisionalChats.mapTo(hashSetOf()) { it.threadId },
                        )
                    val deletingIds = state.projectList.deletingProjectIds
                    provisionalChats
                        .filterNot {
                            it.threadId in confirmedIds || it.projectId in archivedProjectIds
                        }
                        .groupBy { it.projectId?.takeUnless { id -> id in deletingIds } }
                }
        }
    val indicators = state.indicators?.threads.orEmpty()
    val activeChatIds = remember(indicators) { indicators.activeChatIds() }
    val unreadChatIds =
        remember(unreadAt, indicators, state.readIntents, state.automaticReadIntents) {
            state.unreadChatIds()
        }
    val projectUnreadChatIds =
        if (baseline) {
            remember(
                unreadAt,
                unreadChatIds,
                state.threads,
                state.projects,
                state.projectList.archivingProjectId,
            ) {
                if (unreadChatIds.isEmpty()) unreadChatIds
                else state.projectUnreadChatIds(unreadChatIds, state.projectUnreadCutoffs())
            }
        } else {
            if (unreadChatIds.isEmpty()) unreadChatIds
            else {
                val cutoffs = remember(state.projects) { state.projectUnreadCutoffs() }
                remember(
                    unreadAt,
                    unreadChatIds,
                    state.threads,
                    cutoffs,
                    state.projectList.archivingProjectId,
                ) {
                    state.projectUnreadChatIds(unreadChatIds, cutoffs)
                }
            }
        }
    val activeSwipes =
        remember(listState, projectExpansion, state.filter) {
            mutableStateMapOf<String, ChatSwipeTransition>()
        }
    val reducedMotion = rememberReducedMotion()
    val groupBytes = InboxProbe.begin("groups")
    val currentGroups =
        if (baseline) {
            val unreadMembership =
                if (state.filter == ChatListFilter.Unread) projectUnreadChatIds else emptySet()
            remember(
                state.threads,
                state.projects,
                state.filter,
                unreadMembership,
                pendingByProject.keys,
            ) {
                InboxProbe.point("pass")
                oldGroups(
                    state.threads,
                    state.projects,
                    state.filter,
                    unreadMembership,
                    pendingByProject.keys,
                )
            }
        } else {
            rememberChatListGroups(
                state.threads,
                state.projects,
                archivedProjectIds,
                state.filter,
                projectUnreadChatIds,
                pendingByProject.keys,
            )
        }
    InboxProbe.end("groups", groupBytes)
    val hasConfirmedChatList = state.confirmedAt != null
    val swipes = activeSwipes.toMap()
    // Share the original positions across overlapping swipes. Sync can remove
    // the first visible row itself, so keep the other visible rows as well.
    val swipeAnchor =
        remember(listState, state.filter, swipes.isEmpty()) {
            SwipeAnchor(listState, active = swipes.isNotEmpty())
        }
    val currentSwipeAnchor by rememberUpdatedState(swipeAnchor)
    val swipeUserScroll = remember {
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                if (consumed.y != 0f) currentSwipeAnchor.markUserScrolled()
                return Offset.Zero
            }
        }
    }
    if (swipes.isNotEmpty()) {
        LaunchedEffect(swipeAnchor) {
            snapshotFlow { listState.isScrollInProgress }.first { it }
            swipeAnchor.markUserScrolled()
        }
    }
    val hasLeavingSwipe = swipes.values.any { it.leavesFilter }
    val currentGroupsByProjectId =
        remember(currentGroups, hasLeavingSwipe) {
            if (hasLeavingSwipe) currentGroups.groupsByProjectId() else emptyMap()
        }
    val swipingRows =
        if (swipes.isEmpty()) emptyMap()
        else
            remember(state.threads, swipes, currentGroupsByProjectId) {
                findSwipingChats(state.threads, swipes, currentGroupsByProjectId)
            }
    fun ChatSwipeTransition.currentRow(): ConfirmedChat? =
        swipingRows[thread.id]?.row?.takeIf { row ->
            row.hidden != true &&
                row.projectId == thread.projectId &&
                (!leavesFilter ||
                    action != ChatRowAction.MarkRead ||
                    (row.muted != true && row.projectId !in archivedProjectIds))
        }

    fun ChatSwipeTransition.hasLeftFilter(row: ConfirmedChat): Boolean =
        when (action) {
            ChatRowAction.Archive,
            ChatRowAction.Unarchive -> row.archived != thread.archived
            ChatRowAction.MarkRead -> row.id !in projectUnreadChatIds
            else -> false
        }

    var retained = swipes
    var exiting = swipes
    var hasReturningSwipe = false
    for ((id, swipe) in swipes) {
        val current = swipe.currentRow()
        val projectId = swipe.thread.projectId
        val projectGroup =
            if (swipe.leavesFilter && projectId != null)
                currentGroupsByProjectId[projectId]?.takeIf { it.project != null }
            else null
        // Archived includes every child if sync archives the Project during a restore.
        val canExit = swipe.leavesFilter && projectGroup?.project?.archived != true
        val exit = canExit && current != null && swipe.hasLeftFilter(current)
        val waitingForProjection =
            canExit && current != null && !exit && state.pendingRowActions[id] == swipe.action
        val project = projectGroup.takeIf { exit }
        val hasPendingChild = projectId in pendingByProject
        val projectEmptied =
            project != null && hasConfirmedChatList && !hasPendingChild && project.threads.isEmpty()
        // Resolve overlapping exits together. If sync takes over the last child's slot,
        // drop the departing swipe so the incoming child takes the slot without an extra row.
        val lastChild =
            if (project == null) null
            else
                swipes.values.firstOrNull {
                    it.wasLastProjectChild &&
                        it.thread.projectId == projectId &&
                        it.currentRow()?.let { row -> it.hasLeftFilter(row) } == true
                }
        val superseded =
            when {
                project == null -> false
                projectEmptied -> lastChild == null
                lastChild != null ->
                    hasPendingChild || project.threads.any { swipes[it.id]?.leavesFilter != true }
                else -> false
            }
        val retain = current != null && !superseded
        if (!retain) retained = retained - id
        if (!retain || !exit) exiting = exiting - id
        if (retain && swipe.leavesFilter && !waitingForProjection && !exit) {
            hasReturningSwipe = true
        }
        key(id) {
            // Layout can run before the new effect starts. A final-frame reversal
            // must keep the first visible item from scrolling out in that gap.
            if (retain && !waitingForProjection && !exit) {
                SideEffect {
                    if (swipe.keepVisibleSlot()) swipeAnchor.sync(growing = true)
                }
            }
            LaunchedEffect(swipe, retain, exit, waitingForProjection) {
                if (!waitingForProjection) {
                    if (retain) {
                        swipe.settle(exit) { growing -> swipeAnchor.sync(growing) }
                    }
                    activeSwipes.remove(id)
                }
            }
        }
    }
    // Lazy items must see the same swipe membership as the retained groups during cleanup.
    val rowSwipes = retained
    // Size exiting rows first. A returning row and then its divider account for
    // the pixels already used, even if the first row is the scroll anchor.
    val overlaps =
        if (rowSwipes.size < 2) emptyMap()
        else
            rowSwipes.values
                .filter { it.leavesFilter }
                .groupBy { it.thread.projectId }
                .mapValues { (_, group) ->
                    val (leaving, returning) = group.partition { it.thread.id in exiting }
                    if (returning.isEmpty() || leaving.isEmpty()) emptyList()
                    else leaving + returning
                }
    val groups =
        if (exiting.isEmpty()) currentGroups
        else
            remember(currentGroupsByProjectId, state.projects, swipingRows, exiting) {
                groupsWithSwipeExits(currentGroupsByProjectId, state.projects, swipingRows, exiting)
            }
    val knownProjects = remember(state.projects) { state.projects.mapTo(hashSetOf()) { it.id } }
    val inboxProjects = remember(state.projects) { state.projects.filter { it.archived != true } }
    val expansion = projectExpansion?.state?.collectAsStateWithLifecycle()?.value
    val savedExpansion = expansion?.expandedIds
    val expandedProjectIds =
        if (expandProjects.isEmpty()) savedExpansion.orEmpty()
        else savedExpansion.orEmpty() + expandProjects
    val previousExpansion =
        remember(listState, projectExpansion) { ChatListProjectIds(savedExpansion) }
    val precedingIds = previousExpansion.ids
    val createdProject = (renameFocus as? WorkspaceRenameTarget.Project)?.takeIf { it.newlyCreated }
    val expansionChanged =
        savedExpansion != null &&
            (precedingIds != null || expansion.hasLocalChoices) &&
            precedingIds.orEmpty() != savedExpansion &&
            (createdProject == null || precedingIds.orEmpty() != savedExpansion - createdProject.id)
    val newlyExpanded =
        if (expansionChanged) expandedProjectIds - precedingIds.orEmpty() else emptySet()
    // Give Compose stable lazy item positions without animating the initial disk restore.
    // As on iOS, the first list shown stands still; later changes animate. Flipping a plain ref
    // avoids a frame-2 full-list recomposition while immediatePlacement + fadeOutSpec arm the
    // item animator on frame 1 so the first subsequent change animates. A swipe moves its own
    // slot frame by frame, so the rows around it follow in the same frame: a snap placement would
    // land a frame late, so lists without projects place rows directly during swipes.
    val rowsShown = remember(listState) { RowsShownState() }
    if (!rowsShown.shown && hasConfirmedChatList) {
        LaunchedEffect(listState) {
            withFrameNanos {}
            rowsShown.shown = true
        }
    }
    // The frame a swipe ends hands its slot to the row or line that takes its place; that
    // handoff stays still, so row motion resumes from the next change.
    val swipeLastFrame = remember { BooleanArray(1) }
    val swipeJustEnded = swipeLastFrame[0] && swipes.isEmpty()
    SideEffect { swipeLastFrame[0] = swipes.isNotEmpty() }
    val steadyMotion = !reducedMotion && swipes.isEmpty() && !swipeJustEnded
    val rowMotion = rowsShown.shown && steadyMotion
    val rowFadeSpec = rowFade.takeIf { rowMotion }
    val rowFadeOutSpec = rowFade.takeIf { hasConfirmedChatList && steadyMotion }
    val placement =
        when {
            expansionChanged -> projectPlacement
            rowMotion -> rowPlacement
            !rowsShown.shown && hasConfirmedChatList && steadyMotion -> immediatePlacement
            knownProjects.isEmpty() -> null
            else -> immediatePlacement
        }
    val iconMotion =
        when {
            reducedMotion -> null
            expansionChanged -> projectDisclosure
            else -> snap<Float>()
        }
    SideEffect { previousExpansion.ids = savedExpansion }
    val sections =
        remember(groups, expandedProjectIds, pendingByProject) {
            chatListSections(groups, expandedProjectIds, pendingByProject)
        }
    InboxProbe.end("prepare", before)
    val projectsDividerLeaves = sections.projectsDividerLeaves(state.filter, exiting)
    val projectsDividerMotion = if (reducedMotion) snap<Float>() else ProjectsDividerMotion
    val moveFocusSection = moveFocus?.let { request ->
        // A conversation can stay open even when the list filter excludes its chat.
        sections.firstOrNull { section ->
            section.group.project?.id == request.projectId &&
                state.threads.any { thread ->
                    thread.id == request.threadId &&
                        thread.hidden != true &&
                        thread.projectId == request.projectId
                }
        }
    }
    val renameFocusKey =
        when (renameFocus) {
            is WorkspaceRenameTarget.Chat ->
                renameFocus.id.takeUnless { renameFocus.fromConversation }
            is WorkspaceRenameTarget.Project -> projectRowKey(renameFocus.id)
            null -> null
        }
    var filterFocusPending by remember { mutableStateOf<ChatListFilter?>(null) }
    // The filter rows leave with the list they end, so focus moves to the list they open.
    val showFilter: (ChatListFilter) -> Unit = { filter ->
        filterFocusPending = filter
        selectFilter(filter)
    }
    // Only an empty Inbox needs this scan. Keep its result across filter changes.
    val hasArchivedInboxChats by
        remember(state.threads) {
            val threads = state.threads
            lazy(LazyThreadSafetyMode.NONE) {
                threads.any { it.archived && it.hidden != true && it.projectId == null }
            }
        }
    val listLabel = stringResource(R.string.chat_list_title)
    // As on iOS, the header, every row's content and the bottom bar share one leading edge, the
    // 24 dp page inset. The rows' own padding holds the selection pill 12 dp from the sides.
    val listInset = SidebarPageEdge - SidebarRowPadding
    val skeletonVisible =
        if (load is ChatListLoad.Loading && pendingByProject.isEmpty()) {
            key(state.filter) {
                rememberContentPresentationSkeleton(
                    load.startedAt,
                    startupPending,
                    readScope = Unit,
                )
            }
        } else false
    // Follow changes to refreshed content without turning Project expansion into a scroll action.
    val lastContentKey =
        remember(groups, pendingByProject) {
            groups.asReversed().firstNotNullOfOrNull { group ->
                group.threads.lastOrNull()?.takeIf { it.pinnedAt == null }?.id
                    ?: pendingByProject[group.projectId]?.lastOrNull()?.threadId
                    ?: group.threads.lastOrNull()?.id
                    ?: group.project?.id?.let(::projectRowKey)
            }
        }
    ChatListViewport(
        Modifier.fillMaxSize(),
        listState,
        contentInset = SidebarPageEdge,
        contentChangeKey = lastContentKey to knownProjects,
        newChatEnabled = newChatEnabled,
        newChat = { newChat(null) },
        openProjectCreation = openProjectCreation,
        feedback = feedback,
        barLeading = barLeading,
        barTrailing = barTrailing,
    ) { _, bottomSpace, inlineControls ->
        KeepChatListProjectAnchor(listState, knownProjects) { key, offset ->
            sections.findScrollAnchor(key, offset)
        }
        if (swipes.isNotEmpty()) {
            // A frame can request a scroll just before sync changes the lazy item indices.
            // Retarget that request before measuring the updated sections.
            SideEffect { swipeAnchor.retarget(sections, hasReturningSwipe) }
        }
        if (swipes.size != rowSwipes.size) {
            SideEffect { listState.keepInterruptedSwipeAnchor(sections) }
        }
        if (moveFocus != null) {
            val pending = state.pendingRowActions[moveFocus.threadId] == ChatRowAction.MoveProject
            LaunchedWhenInteractive(moveFocus, moveFocusSection, pending) {
                if (moveFocusSection?.collapsed == true) {
                    val key = projectRowKey(moveFocus.projectId)
                    if (!listState.shows(key)) {
                        sections.findScrollAnchor(key, 0)?.let {
                            listState.requestScrollToItem(it.index)
                        }
                    }
                } else if (moveFocusSection != null || !pending) {
                    onMoveFocusFinished(moveFocus)
                }
            }
        }
        if (renameFocus != null && renameFocusKey != null) {
            LaunchedWhenInteractive(renameFocus, sections) {
                val anchor =
                    sections.findScrollAnchor(
                        renameFocusKey,
                        0,
                        allowCollapsedChat = false,
                    )
                if (anchor == null) onRenameFocusFinished(renameFocus)
                else {
                    val layout = listState.layoutInfo
                    val row = layout.visibleItemsInfo.firstOrNull { it.key == renameFocusKey }
                    if (
                        row == null ||
                            (createdProject != null &&
                                (row.offset < 0 ||
                                    row.offset + row.size > layout.viewportEndOffset))
                    )
                        listState.requestScrollToItem(anchor.index)
                }
            }
        }
        val noRows =
            pendingByProject.isEmpty() &&
                groups.none { it.project != null || it.threads.isNotEmpty() }
        val showEmpty = noRows && load is ChatListLoad.Ready
        val undoRowFocus = remember { FocusRequester() }
        val listFocus = remember { FocusRequester() }
        var listFocused by remember { mutableStateOf(false) }
        val inputMode = LocalInputModeManager.current
        val restoreFilterFocus = filterFocusPending == state.filter
        if (restoreFilterFocus) {
            LaunchedWhenInteractive(listState) {
                listFocus.restoreFocusIfKeyboard(inputMode)
                filterFocusPending = null
            }
        }
        val undoFocus = undoReturnFocus.pending?.takeIf { rememberDestinationResumed() }
        fun finishUndoFocus(request: DirectoryReturnFocus.Request) {
            if (undoReturnFocus.isCurrent(request) && inputMode.inputMode == InputMode.Keyboard) {
                val enabled =
                    if (request.rowKey == ForYouRowKey) forYou != null else chatActionsEnabled
                val visible = enabled && listState.shows(request.rowKey)
                if (!visible || !undoRowFocus.requestFocus()) listFocus.requestFocus()
            }
            undoReturnFocus.finish(request)
        }
        val restoreUndoFocus =
            if (undoFocus == null) Modifier
            else {
                val size = undoFocus.revealItemSize
                val anchor =
                    if (chatActionsEnabled && size != null)
                        sections.findScrollAnchor(undoFocus.rowKey, 0)
                    else null
                if (anchor == null || size == null) {
                    LaunchedEffect(undoFocus) {
                        withFrameNanos {}
                        finishUndoFocus(undoFocus)
                    }
                    Modifier.onGloballyPositioned { finishUndoFocus(undoFocus) }
                } else {
                    LaunchedEffect(undoFocus, anchor) {
                        if (undoReturnFocus.isCurrent(undoFocus)) {
                            listState.revealMovedProject(undoFocus.rowKey, anchor.index, size)
                        }
                        finishUndoFocus(undoFocus)
                    }
                    Modifier
                }
            }
        LazyColumn(
            Modifier.fillMaxSize()
                .drawWithContent {
                    drawContent()
                    InboxProbe.point(
                        "draw:${state.filter}:${state.confirmationRevision}:${state.threads.firstOrNull()?.archived}",
                    )
                    sample?.ready?.countDown()
                }
                .nestedScroll(swipeUserScroll)
                .focusProperties {
                    canFocus = restoreFilterFocus || undoReturnFocus.pending != null || listFocused
                }
                .focusRequester(listFocus)
                .onFocusChanged { listFocused = it.isFocused }
                .updateFocusOutline(
                    RectangleShape,
                    MaterialTheme.colorScheme.onSurface,
                )
                .focusable()
                .then(restoreUndoFocus)
                .testTag("chat_list")
                .semantics { contentDescription = listLabel }
                // iOS blurs rows away under the header's glass; here they dissolve behind it.
                .underFloatingBars(
                    ground,
                    title =
                        with(LocalDensity.current) {
                            MaterialTheme.typography.titleMedium.lineHeight.toDp()
                        },
                    above = {
                        if (listState.firstVisibleItemIndex > 0) Int.MAX_VALUE
                        else listState.firstVisibleItemScrollOffset
                    },
                ),
            contentPadding =
                PaddingValues(
                    start = listInset,
                    top = ScrollUnderBar,
                    end = listInset,
                    bottom = bottomSpace,
                ),
            state = listState,
        ) {
            // Keep the cold-start header at the top as its loading content gives way to the chats.
            item(key = ForYouRowKey) {
                ChatListHeader(
                    controls = {
                        // iOS leads every list with the way into For you, loaded or not.
                        if (forYou != null) {
                            ForYouRow(
                                forYou,
                                Modifier.padding(top = ListTopSpacing)
                                    .then(
                                        if (undoFocus?.rowKey == ForYouRowKey)
                                            Modifier.focusRequester(undoRowFocus)
                                        else Modifier,
                                    ),
                            )
                        }
                        if (inlineControls != null) inlineControls()
                        else if (forYou == null) Spacer(Modifier.height(ListTopSpacing))
                        if (skeletonVisible) {
                            OkouLoadingRow(
                                stringResource(R.string.chat_loading),
                                Modifier.heightIn(min = OkouControl.listRow)
                                    .padding(horizontal = SidebarRowPadding)
                                    .testTag("chat_list_loading"),
                                statusColumnWidth = okouLeadingSize(OkouControl.statusColumn),
                            )
                        }
                    },
                ) {
                    when {
                        load is ChatListLoad.InlineRetry ->
                            OkouLoadErrorRow(
                                stringResource(R.string.chat_first_load_failed),
                                Modifier.padding(horizontal = SidebarRowPadding)
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                                    .testTag("chat_list_first_read_status"),
                                actionLabel = stringResource(UiR.string.recovery_retry),
                                onRetry = { retryLoad(load.resource) },
                            )
                        showEmpty && state.filter == ChatListFilter.Inbox ->
                            EmptyInbox(hasArchivedInboxChats, showFilter)
                        showEmpty ->
                            SidebarQuietLine(
                                state.filter.emptyMessage(),
                                MaterialTheme.typography.bodyMedium,
                            )
                    }
                }
            }
            if (
                state.confirmedAt != null ||
                    pendingByProject.isNotEmpty() ||
                    state.projects.isNotEmpty()
            ) {
                sections.forEach { section ->
                    if (section.closesProjects) {
                        item(key = ProjectsDividerKey) {
                            val height =
                                animateFloatAsState(
                                    if (projectsDividerLeaves) 0f else 1f,
                                    projectsDividerMotion,
                                    label = "projectsDivider",
                                )
                            val divider =
                                Modifier.animateItem(rowFadeSpec, placement, rowFadeOutSpec)
                            ProjectsDivider(
                                if (!projectsDividerLeaves && height.value == 1f) divider
                                else
                                    divider.archiveSlot(
                                        swipeAnchor,
                                        ProjectsDividerKey,
                                        height::value,
                                    ),
                            )
                        }
                    }
                    val group = section.group
                    val project = group.project
                    val pending = section.provisionalChats
                    val overlap = overlaps[group.projectId].orEmpty()
                    // A header that started closing reverses with its children on sync.
                    val closingChildren =
                        if (
                            (state.filter == ChatListFilter.Archived ||
                                state.filter == ChatListFilter.Unread) && project != null
                        )
                            group.threads.closingSwipes(rowSwipes)
                        else null
                    if (project != null) {
                        val key = projectRowKey(project.id)
                        val archived = project.archived == true
                        val canStartChat = newChatEnabled && !archived
                        item(key = key) {
                            val header =
                                Modifier.animateItem(rowFadeSpec, placement, rowFadeOutSpec)
                            val activity =
                                rememberCollapsedProjectActivity(
                                    section.collapsed,
                                    group.threads,
                                    activeChatIds,
                                    projectUnreadChatIds,
                                )
                            if (closingChildren != null) {
                                // The header leaving with its last chats, drawn as the row it
                                // was, without its actions.
                                Box(
                                    header
                                        .closingGroupSlot(
                                            swipeAnchor,
                                            key,
                                            closingChildren,
                                            overlap,
                                        )
                                        .clearAndSetSemantics {}
                                        .sidebarRow()
                                        .padding(SidebarRowContentPadding),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    CompositionLocalProvider(
                                        LocalContentColor provides
                                            LocalOkouColors.current.tokens.sidebarForeground,
                                    ) {
                                        ProvideTextStyle(MaterialTheme.typography.bodyLarge) {
                                            ProjectRowContent(project.name, archived, activity)
                                        }
                                    }
                                }
                                return@item
                            }
                            val canOrganize =
                                chatActionsEnabled && state.projectList.canOrganize(project.id)
                            val organizationActions = buildList {
                                if (state.filter == ChatListFilter.Inbox && chatActionsEnabled) {
                                    val index = inboxProjects.indexOfFirst { it.id == project.id }
                                    for (up in listOf(true, false)) {
                                        val target =
                                            inboxProjects.getOrNull(index + if (up) -1 else 1)
                                        add(
                                            WorkspaceMenuItem(
                                                stringResource(
                                                    if (up) R.string.chat_project_move_up
                                                    else R.string.chat_project_move_down,
                                                ),
                                                if (up) UiR.drawable.okou_ic_arrow_upward
                                                else UiR.drawable.okou_ic_arrow_downward,
                                                enabled =
                                                    canOrganize &&
                                                        index >= 0 &&
                                                        target != null &&
                                                        state.projectList.canOrganize(target.id),
                                            ) {
                                                val row =
                                                    listState.layoutInfo.visibleItemsInfo
                                                        .firstOrNull { it.key == key }
                                                if (stepProject(project.id, up)) {
                                                    if (
                                                        row?.index ==
                                                            listState.firstVisibleItemIndex
                                                    ) {
                                                        // Hold the scroll position by index.
                                                        listState.requestScrollToItem(
                                                            row.index,
                                                            listState.firstVisibleItemScrollOffset,
                                                        )
                                                    }
                                                    undoReturnFocus.returningFrom(
                                                        key,
                                                        revealItemSize = row?.size,
                                                    )
                                                }
                                            },
                                        )
                                    }
                                }
                                if (chatActionsEnabled) {
                                    add(
                                        WorkspaceMenuItem(
                                            stringResource(
                                                if (archived) R.string.chat_project_restore
                                                else R.string.chat_project_archive,
                                            ),
                                            if (archived) R.drawable.okou_ic_unarchive
                                            else R.drawable.okou_ic_archive,
                                            enabled = canOrganize,
                                            key = "project_archive",
                                        ) {
                                            if (setProjectArchived(project.id, !archived))
                                                undoReturnFocus.returningFrom(
                                                    key,
                                                )
                                        },
                                    )
                                }
                            }
                            ProjectRow(
                                project.name,
                                modifier = header,
                                archived = archived,
                                organizationActions = organizationActions,
                                organizationFocus =
                                    undoRowFocus.takeIf { undoFocus?.rowKey == key },
                                activity = activity,
                                iconMotion = iconMotion,
                                toggle = { projectExpansion?.toggle(project.id) },
                                newChat = if (canStartChat) ({ newChat(project.id) }) else null,
                                rename = { restore -> renameProject(project.id, restore) },
                                canRename =
                                    chatActionsEnabled && state.canRenameProject(project.id),
                                renaming = state.renamingProjectId == project.id,
                                delete = { requestDeleteProject(project.id) },
                                canDelete =
                                    chatActionsEnabled && state.canDeleteProject(project.id),
                                deleteDialogOpen = confirmingProjectDelete == project.id,
                                renameFocus =
                                    (renameFocus as? WorkspaceRenameTarget.Project)?.takeIf {
                                        it.id == project.id
                                    },
                                onRenameFocusFinished = onRenameFocusFinished,
                                focusAfterMove =
                                    moveFocus?.takeIf {
                                        section === moveFocusSection && section.collapsed
                                    },
                                onMoveFocusFinished = onMoveFocusFinished,
                                reducedMotion = reducedMotion,
                            )
                        }
                    }
                    if (!section.collapsed) {
                        val actionGroup =
                            if (groups === currentGroups) group
                            else currentGroupsByProjectId[group.projectId]
                        val firstPending = section.pinTail + 1
                        fun confirmedIndex(index: Int) =
                            if (index < firstPending) index else index - pending.size
                        @Composable
                        fun LazyItemScope.childModifier(swiping: Boolean): Modifier {
                            val item =
                                Modifier.animateItem(
                                    fadeInSpec =
                                        if (project != null && project.id in newlyExpanded)
                                            projectDisclosure
                                        else rowFadeSpec,
                                    placementSpec = placement,
                                    fadeOutSpec =
                                        when {
                                            swiping -> null
                                            project != null && expansionChanged -> projectDisclosure
                                            else -> rowFadeOutSpec
                                        },
                                )
                            return if (group.projectId == null) item else item.projectChildIndent()
                        }
                        chatItems(
                            section,
                            key = { index ->
                                pending.getOrNull(index - firstPending)?.threadId
                                    ?: group.threads[confirmedIndex(index)].id
                            },
                            divider = {
                                // iOS draws no line between the pins and the rest: the pin on
                                // each row marks them. The boundary keeps its lazy key, so the
                                // list still anchors scrolling and swipes on it.
                                Spacer(
                                    childModifier(swiping = false)
                                        .pinnedDividerSlot(
                                            swipeAnchor,
                                            section,
                                            rowSwipes,
                                            overlap,
                                        )
                                        .fillMaxWidth(),
                                )
                            },
                        ) { index ->
                            val provisional = pending.getOrNull(index - firstPending)
                            val threadIndex = confirmedIndex(index)
                            val thread =
                                if (provisional == null) group.threads[threadIndex] else null
                            val id = provisional?.threadId ?: checkNotNull(thread).id
                            val activeSwipe = rowSwipes[id]
                            val child = childModifier(swiping = activeSwipe != null)
                            Column(child) {
                                val unread = thread != null && id in unreadChatIds
                                ChatRow(
                                    id,
                                    thread?.title,
                                    working =
                                        thread != null &&
                                            indicators[id] == IndicatorsThreadsValue.ACTIVE,
                                    pinned = thread?.pinnedAt != null,
                                    status =
                                        if (thread == null) ChatRowStatus.None
                                        else
                                            chatRowStatus(
                                                indicators[id],
                                                thread.muted == true,
                                                unread,
                                            ),
                                    hasDraft = thread != null && id in draftIds.value,
                                    isSelected = id == selectedChatId,
                                    actions =
                                        thread
                                            ?.takeIf { chatActionsEnabled && activeSwipe == null }
                                            ?.let {
                                                val actionIndex =
                                                    actionGroup.actionRowIndex(
                                                        group,
                                                        it,
                                                        threadIndex,
                                                    )
                                                state.rowActions(
                                                    it,
                                                    actionGroup,
                                                    actionIndex,
                                                    includeProjectMove = false,
                                                )
                                            }
                                            .orEmpty(),
                                    pendingAction = state.pendingRowActions[id],
                                    enabled =
                                        activeSwipe?.leavesFilter != true &&
                                            (chatActionsEnabled ||
                                                cachedRowsOpen && thread != null),
                                    modifier =
                                        if (activeSwipe == null) Modifier
                                        else
                                            Modifier.archiveSlot(
                                                    swipeAnchor,
                                                    id,
                                                    activeSwipe::slotFraction,
                                                    activeSwipe::alpha,
                                                    sharingSpace = overlap,
                                                )
                                                .then(
                                                    if (activeSwipe.leavesFilter)
                                                        Modifier.clearAndSetSemantics {}
                                                    else Modifier,
                                                ),
                                    activeSwipe = activeSwipe,
                                    commitSwipe = { action, offset, size ->
                                        val accepted = performRowAction(id, action)
                                        if (thread != null && !reducedMotion) {
                                            val leavesFilter =
                                                accepted &&
                                                    when (state.filter) {
                                                        ChatListFilter.Inbox ->
                                                            action == ChatRowAction.Archive
                                                        ChatListFilter.Unread ->
                                                            action == ChatRowAction.MarkRead
                                                        ChatListFilter.Archived ->
                                                            action == ChatRowAction.Unarchive &&
                                                                project?.archived != true
                                                        ChatListFilter.Muted -> false
                                                    }
                                            activeSwipes[id] =
                                                ChatSwipeTransition(
                                                    thread,
                                                    action,
                                                    leavesFilter,
                                                    offset,
                                                    size,
                                                    wasLastProjectChild =
                                                        leavesFilter &&
                                                            project != null &&
                                                            hasConfirmedChatList &&
                                                            pending.isEmpty() &&
                                                            actionGroup?.threads?.size == 1,
                                                )
                                        }
                                    },
                                    undoFocus = undoRowFocus.takeIf { id == undoFocus?.rowKey },
                                    manage = manageChat,
                                    renameFocus =
                                        (renameFocus as? WorkspaceRenameTarget.Chat)?.takeIf {
                                            !it.fromConversation && it.id == id
                                        },
                                    onRenameFocusFinished = onRenameFocusFinished,
                                    performAction = { action ->
                                        performRowAction(id, action).let {}
                                    },
                                    reducedMotion = reducedMotion,
                                ) {
                                    if (provisional != null) openProvisional(provisional)
                                    else {
                                        InboxProbe.point("accepted")
                                        InboxProbe.lastOpened = id
                                        open(checkNotNull(thread))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (state.filter != ChatListFilter.Inbox && load is ChatListLoad.Ready) {
                // iOS ends every other list with the way back to all chats.
                item(key = ShowAllChatsKey) {
                    SidebarFilterRow(
                        R.string.chat_show_all,
                        Modifier.animateItem(rowFadeSpec, placement, rowFadeOutSpec),
                    ) {
                        showFilter(ChatListFilter.Inbox)
                    }
                }
            }
        }
    }
    android.os.Trace.endSection()
}

// Keep a surviving divider in the viewport when the pin above it was the first visible item.
private fun LazyListScope.chatItems(
    section: ChatListSection,
    key: (Int) -> String,
    divider: @Composable LazyItemScope.() -> Unit,
    row: @Composable LazyItemScope.(Int) -> Unit,
) {
    // Use the same composition for a surviving chat when a divider appears or disappears.
    fun rows(start: Int, end: Int) {
        items(end - start, key = { key(start + it) }) { row(start + it) }
    }
    val split = section.pinTail + 1
    if (section.dividerKey != null) {
        rows(0, split)
        item(key = section.dividerKey, content = divider)
    }
    rows(split, section.childRowCount)
}

private fun visibleSlotHeight(
    available: Int,
    progress: Float,
    anchored: Boolean,
    adjustment: Float,
): Int {
    if (progress == 0f) return 0
    if (progress == 1f || available == 0) return available
    // Only the first visible item needs a pixel to hold the scroll position.
    val minimum = if (anchored) 1 else 0
    return (available * progress + adjustment).roundToInt().coerceIn(minimum, available)
}

private class SwipeAnchor(private val list: LazyListState, active: Boolean) {
    private val offsets =
        if (active) list.shownItems().associate { it.key to it.offset } else emptyMap()
    private val clippedKey: Any? =
        if (active) list.shownItems().firstOrNull()?.takeIf { it.offset < 0 }?.key else null
    private val clippedOffset: Int = clippedKey?.let { -(offsets[it] ?: 0) } ?: 0
    private var clippedFraction: (() -> Float)? = null
    private var userScrolled = false
    private var requestedKey: Any? = null
    private var requestedIndex = -1
    private var lastSections: List<ChatListSection> = emptyList()

    fun markUserScrolled() {
        userScrolled = true
        requestedKey = null
    }

    fun clippedHeight(key: String?): Int =
        if (key != null && key == clippedKey && clippedFraction != null) clippedOffset else 0

    @Composable
    fun isAnchored(key: String?) =
        remember(this, key) {
            derivedStateOf(structuralEqualityPolicy()) {
                key != null && (key == clippedKey || list.shownItems().firstOrNull()?.key == key)
            }
        }

    fun bindClippedFraction(key: String?, fraction: () -> Float) {
        if (key != null && key == clippedKey && (clippedFraction != null || !userScrolled)) {
            clippedFraction = fraction
        }
    }

    fun clearClippedFraction(key: String?) {
        if (key != null && key == clippedKey) clippedFraction = null
    }

    private fun targetOffset(key: Any): Int? {
        val offset = offsets[key] ?: return null
        val fraction = clippedFraction
        if (key == clippedKey && fraction != null) {
            return -(clippedOffset * fraction()).roundToInt()
        }
        return offset
    }

    private fun requestScroll(key: Any, index: Int, scrollOffset: Int) {
        requestedKey = key
        requestedIndex = index
        list.requestScrollToItem(index, scrollOffset)
    }

    // Keep a clipped anchor aligned as its height changes, and undo automatic
    // bottom-clamped scrolling as rows grow, until the user scrolls away.
    fun sync(growing: Boolean) {
        if (userScrolled || list.isScrollInProgress) {
            if (list.isScrollInProgress) markUserScrolled()
            return
        }
        val visible = list.shownItems()
        val clipped = clippedKey
        val fraction = clippedFraction
        if (clipped != null && fraction != null) {
            val hidden = (clippedOffset * fraction()).roundToInt()
            val item = visible.firstOrNull { it.key == clipped }
            if (item != null) {
                if (item.offset < -hidden || (growing && item.offset > -hidden)) {
                    requestScroll(clipped, item.index, hidden)
                    return
                }
            } else if (growing) {
                val index =
                    lastSections.findScrollAnchor(clipped, 0, allowCollapsedChat = false)?.index
                if (index != null) {
                    requestScroll(clipped, index, hidden)
                    return
                }
            }
        }
        if (!growing || list.canScrollForward) return
        for (item in visible) {
            val target = targetOffset(item.key) ?: continue
            if (item.offset <= target) return
            requestScroll(item.key, item.index, -target)
            return
        }
    }

    fun retarget(sections: List<ChatListSection>, returning: Boolean) {
        lastSections = sections
        if (userScrolled || list.isScrollInProgress) {
            if (list.isScrollInProgress) markUserScrolled()
            return
        }
        val pendingKey = requestedKey
        if (pendingKey != null) {
            val target = targetOffset(pendingKey)
            val index =
                if (target != null)
                    sections.findScrollAnchor(pendingKey, 0, allowCollapsedChat = false)?.index
                else null
            if (index != null && target != null) {
                if (
                    index != requestedIndex &&
                        (returning || list.firstVisibleItemIndex == requestedIndex)
                ) {
                    requestScroll(pendingKey, index, -target)
                }
                return
            }
            requestedKey = null
        }
        if (!returning || list.canScrollForward) return
        for (item in list.shownItems()) {
            val target = targetOffset(item.key) ?: continue
            if (item.offset <= target) return
            val index =
                if (item.index == 0) item.index
                else
                    sections.findScrollAnchor(item.key, 0, allowCollapsedChat = false)?.index
                        ?: continue
            requestScroll(item.key, index, -target)
            return
        }
    }
}

@Composable
private fun Modifier.archiveSlot(
    anchor: SwipeAnchor,
    key: String?,
    fraction: () -> Float,
    opacity: () -> Float = fraction,
    sharingSpace: List<ChatSwipeTransition> = emptyList(),
): Modifier {
    // Scale the clipped portion of the first lazy item alongside its visible part
    // so shrinking and rolling back stay continuous even across the list end.
    if (key != null) {
        SideEffect { anchor.bindClippedFraction(key, fraction) }
        DisposableEffect(anchor, key) { onDispose { anchor.clearClippedFraction(key) } }
    }
    val anchored = anchor.isAnchored(key)
    val siblings =
        sharingSpace.takeWhile { it.thread.id != key }.map { it to anchor.isAnchored(it.thread.id) }
    return clipToBounds()
        .layout { measurable, constraints ->
            val child = measurable.measure(constraints)
            val clip = minOf(child.height, anchor.clippedHeight(key))
            val available = child.height - clip
            val progress = fraction()
            var adjustment = 0f
            if (progress > 0f && progress < 1f && siblings.isNotEmpty()) {
                // Round the combined height once by accounting for the pixels
                // already used by the other slots, excluding their clipped parts.
                for ((swipe, siblingAnchored) in siblings) {
                    val siblingClip =
                        minOf(swipe.size.height, anchor.clippedHeight(swipe.thread.id))
                    val height = (swipe.size.height - siblingClip).coerceAtLeast(0)
                    val part = swipe.slotFraction
                    adjustment +=
                        height * part -
                            visibleSlotHeight(height, part, siblingAnchored.value, adjustment)
                }
            }
            val hidden = (clip * progress).roundToInt()
            val visible = visibleSlotHeight(available, progress, anchored.value, adjustment)
            layout(child.width, hidden + visible) {
                child.place(0, hidden - clip)
            }
        }
        .graphicsLayer { alpha = opacity() }
}

private class ClosingChats(private val swipes: List<ChatSwipeTransition>) {
    // A returning chat can take the place of a departing one. Their boundary
    // stays full size while they still occupy a whole row between them.
    private inline fun combined(fraction: (ChatSwipeTransition) -> Float) =
        swipes.fold(0f) { total, swipe -> total + fraction(swipe) }.coerceAtMost(1f)

    fun slotFraction() = combined { it.slotFraction }

    fun alpha() = combined { it.alpha() }
}

/**
 * Outside the inbox, the projects' hairline goes once every project above it, or every chat below
 * it, is leaving the list, as a project header goes with its last chats.
 */
private fun List<ChatListSection>.projectsDividerLeaves(
    filter: ChatListFilter,
    exiting: Map<String, ChatSwipeTransition>,
): Boolean {
    if (exiting.isEmpty()) return false
    if (filter != ChatListFilter.Archived && filter != ChatListFilter.Unread) return false
    val closing = indexOfFirst { it.closesProjects }
    if (closing < 0) return false
    fun ChatListSection.leaves() =
        provisionalChats.isEmpty() &&
            group.threads.isNotEmpty() &&
            group.threads.all { it.id in exiting }
    return this[closing].leaves() ||
        subList(0, closing).filter { it.group.project != null }.all { it.leaves() }
}

@Composable
private fun Modifier.closingGroupSlot(
    anchor: SwipeAnchor,
    key: String?,
    chats: ClosingChats,
    overlap: List<ChatSwipeTransition>,
) = archiveSlot(anchor, key, chats::slotFraction, chats::alpha, sharingSpace = overlap)

// A single stationary child keeps its group's boundary at full size.
private fun List<ConfirmedChat>.closingSwipes(
    swipes: Map<String, ChatSwipeTransition>,
    range: IntRange = indices,
): ClosingChats? {
    if (range.isEmpty() || range.last - range.first + 1 > swipes.size) return null
    return ClosingChats(
        range.map { index ->
            swipes[this[index].id]?.takeIf { it.leavesFilter } ?: return null
        },
    )
}

@Composable
private fun Modifier.pinnedDividerSlot(
    anchor: SwipeAnchor,
    section: ChatListSection,
    swipes: Map<String, ChatSwipeTransition>,
    overlap: List<ChatSwipeTransition>,
): Modifier {
    if (swipes.isEmpty()) return this
    val threads = section.group.threads
    val tail = section.pinTail
    val pins = threads.closingSwipes(swipes, 0..tail)
    val ordinary =
        if (section.provisionalChats.isEmpty())
            threads.closingSwipes(swipes, tail + 1..threads.lastIndex)
        else null
    val closing = pins ?: ordinary ?: return this
    // A separator needs space for two rows. When both sides move, account for
    // both losses so one returning row cannot reopen it under an exiting one.
    val fraction: () -> Float =
        if (pins != null && ordinary != null) {
            { (pins.slotFraction() + ordinary.slotFraction() - 1f).coerceAtLeast(0f) }
        } else closing::slotFraction
    val opacity: () -> Float =
        if (pins != null && ordinary != null) {
            { minOf(pins.alpha(), ordinary.alpha()) }
        } else closing::alpha
    return archiveSlot(anchor, section.dividerKey, fraction, opacity, sharingSpace = overlap)
}

@Composable
private fun EmptyInbox(hasArchivedChats: Boolean, showFilter: (ChatListFilter) -> Unit) {
    SidebarQuietLine(
        if (hasArchivedChats) R.string.chat_empty_inbox else R.string.chat_empty,
        MaterialTheme.typography.bodyMedium,
    )
    if (hasArchivedChats)
        SidebarFilterRow(R.string.chat_show_archived) { showFilter(ChatListFilter.Archived) }
}

private const val ShowAllChatsKey = "show_all_chats"

/** iOS `filterRow`: a quiet row on the titles' edge that switches the list's filter. */
@Composable
private fun SidebarFilterRow(
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val muted = LocalOkouColors.current.tokens.mutedForeground
    WithButtonFocusOutline(muted, inset = ChatListRowFocusInset) {
        ListItem(
            onClick = onClick,
            shapes = chatRowShapes(),
            colors = sidebarRowColors(),
            contentPadding = SidebarRowContentPadding,
            modifier =
                modifier.sidebarRow().cancelClickOnRowSwipe().semantics { role = Role.Button },
        ) {
            Text(
                stringResource(label),
                Modifier.sidebarRowLine(),
                color = muted,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun ChatListHeader(controls: @Composable () -> Unit, result: @Composable () -> Unit) {
    // Keep the controls in the same lazy item and composition as results change.
    Column(Modifier.fillMaxWidth()) {
        controls()
        result()
    }
}

/** iOS sidebar's quiet status line: muted text on the titles' edge, announced when it appears. */
@Composable
private fun SidebarQuietLine(
    @StringRes message: Int,
    style: TextStyle,
    modifier: Modifier = Modifier,
) {
    Text(
        stringResource(message),
        modifier
            .semantics { liveRegion = LiveRegionMode.Polite }
            .fillMaxWidth()
            .heightIn(min = OkouControl.minimumTarget)
            .padding(horizontal = SidebarRowPadding)
            .wrapContentHeight(Alignment.CenterVertically),
        color = LocalOkouColors.current.tokens.mutedForeground,
        style = style,
    )
}

private fun ChatListFilter.emptyMessage(): Int =
    when (this) {
        ChatListFilter.Inbox -> R.string.chat_empty
        ChatListFilter.Unread -> R.string.chat_empty_unread
        ChatListFilter.Archived -> R.string.chat_empty_archived
        ChatListFilter.Muted -> R.string.chat_empty_muted
    }

private data class ChatListScrollAnchor(val index: Int, val offset: Int)

/** The rows below the header. Those before them may still pass behind the header. */
private fun LazyListState.shownItems(): List<LazyListItemInfo> =
    layoutInfo.visibleItemsInfo.filter { it.index >= firstVisibleItemIndex }

private fun LazyListState.shows(key: Any): Boolean = shownItems().any { it.key == key }

private suspend fun LazyListState.revealMovedProject(key: String, index: Int, previousSize: Int) {
    val layout = layoutInfo
    val item = layout.visibleItemsInfo.firstOrNull { it.key == key && it.index == index }
    val start = 0 // The rows' resting edge. The viewport starts higher, behind the header.
    val end =
        maxOf(
            start + (item?.size ?: previousSize),
            layout.viewportEndOffset - layout.afterContentPadding,
        )
    if (item == null) {
        val offset = if (index < firstVisibleItemIndex) -start else previousSize - end
        scrollToItem(index, offset)
    } else {
        val delta =
            when {
                item.offset < start -> item.offset - start
                item.offset + item.size > end -> item.offset + item.size - end
                else -> 0
            }
        if (delta != 0) scrollBy(delta.toFloat())
    }
}

private class ChatListProjectIds(var ids: Set<String>?)

private class RowsShownState {
    var shown = false
}

@Composable
internal fun rememberChatListGroups(
    threads: List<ConfirmedChat>,
    projects: List<ConfirmedProject>,
    archivedProjectIds: Set<String>,
    filter: ChatListFilter,
    unreadChatIds: Set<String>,
    provisionalProjectIds: Set<String?>,
): List<ChatListGroup> {
    val unreadMembership = if (filter == ChatListFilter.Unread) unreadChatIds else emptySet()
    val archived = if (filter == ChatListFilter.Muted) emptySet() else archivedProjectIds
    val rows =
        remember(threads, filter, archived, unreadMembership) {
            InboxProbe.point("pass")
            ChatListRows(threads, filter, archived, unreadMembership)
        }
    return remember(rows, projects, provisionalProjectIds) {
        rows.groups(projects, provisionalProjectIds)
    }
}

@Composable
internal fun rememberCollapsedProjectActivity(
    collapsed: Boolean,
    threads: List<ConfirmedChat>,
    activeChatIds: Set<String>,
    unreadChatIds: Set<String>,
): ProjectActivity? =
    if (!collapsed) null
    else
        remember(threads, activeChatIds, unreadChatIds) {
            collapsedProjectActivity(threads, activeChatIds, unreadChatIds)
        }

@Composable
private fun KeepChatListProjectAnchor(
    listState: LazyListState,
    projectIds: Set<String>,
    findAnchor: (Any, Int) -> ChatListScrollAnchor?,
) {
    val previous = remember(listState) { ChatListProjectIds(projectIds) }
    SideEffect {
        if (previous.ids == projectIds) return@SideEffect
        previous.ids = projectIds
        // A folded Project can move a chat beyond Compose's nearby-key index.
        val first = listState.firstAnchorItem() ?: return@SideEffect
        val anchor =
            findAnchor(first.key, listState.firstVisibleItemScrollOffset) ?: return@SideEffect
        listState.requestScrollToItem(anchor.index, anchor.offset)
    }
}

private fun LazyListState.firstAnchorItem(): LazyListItemInfo? {
    if (isScrollInProgress || (canScrollBackward && !canScrollForward)) return null
    val index = firstVisibleItemIndex
    if (index == 0) return null // The list header never moves.
    return layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
}

private fun LazyListState.keepInterruptedSwipeAnchor(sections: List<ChatListSection>) {
    val first = firstAnchorItem() ?: return
    if (sections.findScrollAnchor(first.key, 0) != null) return
    // Sync can remove a clipped child and its divider together. Anchor the next
    // surviving row only if the old index would scroll past its replacement.
    val next =
        layoutInfo.visibleItemsInfo.firstNotNullOfOrNull { item ->
            if (item.index > first.index) sections.findScrollAnchor(item.key, -item.offset)
            else null
        } ?: return
    if (next.index <= first.index) requestScrollToItem(next.index, next.offset)
}

private fun List<ChatListSection>.findScrollAnchor(
    key: Any,
    offset: Int,
    allowCollapsedChat: Boolean = true,
): ChatListScrollAnchor? {
    var row = 1 // The stable list header occupies the first lazy item.
    for (section in this) {
        if (section.closesProjects) {
            if (key == ProjectsDividerKey) return ChatListScrollAnchor(row, offset)
            row++
        }
        val project = section.group.project
        val header = row
        if (project != null) {
            if (key == projectRowKey(project.id)) return ChatListScrollAnchor(row, offset)
            row++
        }
        if (key == section.dividerKey)
            return ChatListScrollAnchor(row + section.pinTail + 1, offset)
        val threads = section.group.threads
        val pending = section.provisionalChats
        val threadIndex = threads.indexOfFirst { it.id == key }
        val pendingIndex = pending.indexOfFirst { it.threadId == key }
        if (threadIndex >= 0 || pendingIndex >= 0) {
            if (section.collapsed)
                return ChatListScrollAnchor(header, 0).takeIf { allowCollapsedChat }
            val firstPending = section.pinTail + 1
            val chatIndex =
                when {
                    pendingIndex >= 0 -> firstPending + pendingIndex
                    threadIndex >= firstPending -> threadIndex + pending.size
                    else -> threadIndex
                }
            return ChatListScrollAnchor(row + section.childItemOffset(chatIndex), offset)
        }
        row += section.childItemOffset(section.childRowCount)
    }
    return null
}

@Composable
private fun ForYouRow(entry: ForYouEntry, modifier: Modifier) {
    val itemColors = sidebarRowColors()
    val foreground =
        if (entry.selected) itemColors.selectedContentColor else itemColors.contentColor
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val count = remember(number, entry.unread) { number.format(entry.unread) }
    val unread =
        if (entry.unread > 0)
            pluralStringResource(
                R.plurals.for_you_unread,
                entry.unread.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                count,
            )
        else null
    // As iOS draws the way into For you: a chat row with the hand-heart glyph in the status column
    // in the quiet grey, the title on the chats' edge, and an unread chat's medium title and dot.
    WithButtonFocusOutline(foreground, inset = ChatListRowFocusInset) {
        ListItem(
            selected = entry.selected,
            onClick = entry.open,
            shapes = chatRowShapes(),
            colors = itemColors,
            contentPadding = SidebarRowContentPadding,
            modifier =
                modifier.sidebarRow().testTag("for_you_entry").semantics {
                    role = Role.Button
                    if (unread != null) stateDescription = unread
                },
        ) {
            OkouChatRowLabel(
                stringResource(UiR.string.for_you),
                Modifier.sidebarRowLine(),
                trailing = if (entry.unread > 0) OkouChatTrailing.Unread else OkouChatTrailing.None,
                unread = entry.unread > 0,
                minHeight = 0.dp,
                trailingModifier =
                    if (entry.unread > 0) Modifier.testTag("for_you_unread") else Modifier,
            ) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(R.drawable.okou_ic_volunteer_activism),
                        contentDescription = null,
                        tint = okouQuiet(),
                        modifier = Modifier.size(okouLeadingSize(OkouIconSize.standard)),
                    )
                }
            }
        }
    }
}

// As on iOS, a project's chats sit under its name, past the folder's column, their selection pill
// indented with them; no guide line marks the group.
@Composable
private fun Modifier.projectChildIndent(): Modifier =
    padding(start = okouLeadingSize(OkouControl.statusColumn) + OkouSpace.ten)

@Composable
internal fun DeleteChatDialog(
    chatName: String?,
    enabled: Boolean,
    dismiss: () -> Unit,
    confirm: () -> Unit,
) {
    OkouConfirmationDialog(
        title = stringResource(R.string.chat_delete_title),
        confirm = stringResource(UiR.string.okou_action_delete),
        onDismiss = dismiss,
        onConfirm = confirm,
        confirmEnabled = enabled,
        destructive = true,
    ) {
        Text(stringResource(R.string.chat_delete_description))
    }
}

@Composable
internal fun DeleteProjectDialog(
    enabled: Boolean,
    dismiss: () -> Unit,
    confirm: () -> Unit,
) {
    OkouConfirmationDialog(
        title = stringResource(R.string.chat_project_delete_title),
        confirm = stringResource(R.string.chat_project_delete),
        onDismiss = dismiss,
        onConfirm = confirm,
        confirmEnabled = enabled,
        destructive = true,
    ) {
        Text(stringResource(R.string.chat_project_delete_description))
    }
}

private fun projectRowKey(id: String) = "group_$id"

private const val ProjectsDividerKey = "projects_divider"

@Composable
private fun ProjectsDivider(modifier: Modifier) {
    OkouListDivider(
        modifier
            .fillMaxWidth()
            .testTag(ProjectsDividerKey)
            .padding(horizontal = SidebarRowPadding, vertical = OkouSpace.sm),
    )
}

@Composable
private fun ProjectRow(
    name: String,
    modifier: Modifier,
    archived: Boolean,
    organizationActions: List<WorkspaceMenuItem>,
    organizationFocus: FocusRequester?,
    activity: ProjectActivity?,
    iconMotion: FiniteAnimationSpec<Float>?,
    toggle: () -> Unit,
    newChat: (() -> Unit)?,
    rename: (Boolean) -> Unit,
    canRename: Boolean,
    renaming: Boolean,
    delete: () -> Unit,
    canDelete: Boolean,
    deleteDialogOpen: Boolean,
    renameFocus: WorkspaceRenameTarget?,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    focusAfterMove: ProjectMoveFocus?,
    onMoveFocusFinished: (ProjectMoveFocus) -> Unit,
    reducedMotion: Boolean,
) {
    val collapsed = activity != null
    val locale = LocalConfiguration.current.locales[0]
    val number = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val unread = stringResource(R.string.chat_unread)
    val running = stringResource(R.string.chat_active)
    val label =
        listOfNotNull(
                activity?.unread?.takeIf { it > 0 }?.let { "$unread ${number.format(it)}" },
                activity?.running?.takeIf { it > 0 }?.let { "$running ${number.format(it)}" },
                if (renaming) stringResource(R.string.chat_project_rename_pending) else null,
            )
            .joinToString()
    var menuOpen by remember { mutableStateOf(false) }
    val rowFocus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    if (focusAfterMove != null) {
        LaunchedWhenInteractive(focusAfterMove) {
            rowFocus.restoreFocusIfKeyboard(inputMode)
            onMoveFocusFinished(focusAfterMove)
        }
    }
    if (renameFocus != null) RestoreRenameOriginFocus(renameFocus, rowFocus, onRenameFocusFinished)
    var rowFocused by remember { mutableStateOf(false) }
    var restoreMenuFocus by remember { mutableStateOf(false) }
    val canOpenMenu = newChat != null || canRename || canDelete || organizationActions.isNotEmpty()
    val openMenu: (() -> Unit)? =
        if (!canOpenMenu) null
        else
            ({
                if (rowFocused) focusManager.clearFocus()
                restoreMenuFocus = true
                menuOpen = true
            })
    if (menuOpen && !canOpenMenu) {
        LaunchedEffect(Unit) { menuOpen = false }
    }
    if (!menuOpen && !deleteDialogOpen && restoreMenuFocus) {
        LaunchedWhenInteractive(Unit) {
            restoreMenuFocus = false
            rowFocus.restoreFocusIfKeyboard(inputMode)
        }
    }
    val shapes = chatRowShapes()
    val itemColors = sidebarRowColors()
    ListRowSwipe(
        startAction = Unit.takeIf { newChat != null && !menuOpen && !deleteDialogOpen },
        endAction = null,
        performAction = { newChat?.invoke() },
        label = { UiR.string.composer_new },
        icon = { UiR.drawable.okou_ic_edit_square },
        modifier = modifier,
        reducedMotion = reducedMotion,
    ) { swipeModifier ->
        WithButtonFocusOutline(itemColors.contentColor, inset = ChatListRowFocusInset) {
            ListItem(
                onClick = toggle,
                onLongClick = openMenu,
                onLongClickLabel = stringResource(UiR.string.chat_more_actions),
                shapes = shapes,
                colors = itemColors,
                contentPadding = SidebarRowContentPadding,
                modifier =
                    swipeModifier
                        .sidebarRow()
                        .contextMenuInput(openMenu)
                        .then(
                            if (organizationFocus == null) Modifier
                            else Modifier.focusRequester(organizationFocus),
                        )
                        .focusRequester(rowFocus)
                        .onFocusChanged { rowFocused = it.isFocused }
                        .semantics {
                            role = Role.Button
                            heading()
                            if (label.isNotEmpty()) stateDescription = label
                            if (collapsed) {
                                expand {
                                    toggle()
                                    true
                                }
                            } else {
                                collapse {
                                    toggle()
                                    true
                                }
                            }
                        },
            ) {
                ProjectRowContent(name, archived, activity, iconMotion)
            }
        }
        val showMenu = menuOpen && canOpenMenu
        val items =
            if (!showMenu) emptyList()
            else
                buildList {
                    if (newChat != null)
                        add(
                            WorkspaceMenuItem(
                                stringResource(UiR.string.composer_new),
                                UiR.drawable.okou_ic_edit_square,
                            ) {
                                restoreMenuFocus = false
                                menuOpen = false
                                newChat()
                            },
                        )
                    for (action in organizationActions) {
                        add(
                            action.copy(
                                onClick = {
                                    restoreMenuFocus = false
                                    menuOpen = false
                                    action.onClick()
                                },
                            ),
                        )
                    }
                    add(
                        WorkspaceMenuItem(
                            stringResource(R.string.chat_rename_confirm),
                            UiR.drawable.okou_ic_pencil,
                            enabled = canRename,
                        ) {
                            menuOpen = false
                            restoreMenuFocus = false
                            rename(true)
                        },
                    )
                    add(
                        WorkspaceMenuItem(
                            stringResource(R.string.chat_project_delete),
                            UiR.drawable.okou_ic_delete,
                            enabled = canDelete,
                            destructive = true,
                        ) {
                            menuOpen = false
                            delete()
                        },
                    )
                }
        WorkspaceMenu(
            expanded = showMenu,
            items = items,
            separatorsBefore = setOf(items.lastIndex),
            close = { menuOpen = false },
        )
    }
}

/**
 * Fold-progress threshold where a project's folder badge finishes leaving as the front cover lifts
 * (and starts returning as the cover closes).
 */
private const val ProjectFoldBadgeThreshold = 0.6f

private fun projectFoldBadgeProgress(expansion: Float): Float =
    ((ProjectFoldBadgeThreshold - expansion) / ProjectFoldBadgeThreshold).coerceIn(0f, 1f)

private fun ChatRowStatus.toBadgeKind(): OkouBadgeKind =
    when (this) {
        ChatRowStatus.Unread -> OkouBadgeKind.Unread
        ChatRowStatus.Running -> OkouBadgeKind.Running
        else -> OkouBadgeKind.None
    }

private class RetainedBadgeKind(var value: OkouBadgeKind)

@Composable
private fun ProjectRowContent(
    name: String,
    archived: Boolean,
    activity: ProjectActivity?,
    iconMotion: FiniteAnimationSpec<Float>? = null,
) {
    val collapsed = activity != null
    val target = if (collapsed) 0f else 1f
    val expansion =
        if (iconMotion == null) rememberUpdatedState(target)
        else {
            // Keep the transition choice through unrelated refreshes. Even snap() waits for
            // a frame, so show restored icons at their destination immediately.
            val motion = remember(target) { iconMotion }
            val animated = animateFloatAsState(target, motion, label = "Project")
            if (motion is SnapSpec<*>) rememberUpdatedState(target) else animated
        }
    val turn = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -90f else 90f
    val status = activity?.status ?: ChatRowStatus.None
    val currentBadgeKind = activity?.status?.toBadgeKind()
    val retainedBadgeKind = remember { RetainedBadgeKind(currentBadgeKind ?: OkouBadgeKind.None) }
    val badgeKind = currentBadgeKind ?: retainedBadgeKind.value
    val previousCollapsed = remember { BooleanArray(1) { collapsed } }
    val collapsedChanged = previousCollapsed[0] != collapsed
    SideEffect {
        previousCollapsed[0] = collapsed
        if (currentBadgeKind != null) retainedBadgeKind.value = currentBadgeKind
    }
    val animateBadgeStatus = iconMotion != null && !(collapsedChanged && iconMotion is SnapSpec<*>)
    val okou = LocalOkouColors.current
    // As iOS `ChatSidebarProjectRow`: the folder sits in the status column so the name starts on
    // the chat titles' edge, a folded project badges its folder (unread wins over working), and
    // the row ends with a chevron that points down when open and turns toward the reading
    // direction as it folds. The name stays regular: the badge carries unread.
    Row(
        Modifier.sidebarRowLine(),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(okouLeadingSize(OkouControl.statusColumn)),
            contentAlignment = Alignment.Center,
        ) {
            OkouActivityBadge(
                kind = badgeKind,
                modifier =
                    if (status == ChatRowStatus.Unread) Modifier.testTag("project_unread_badge")
                    else Modifier,
                visibility = { projectFoldBadgeProgress(expansion.value) },
                animate = animateBadgeStatus,
            ) {
                ProjectFolderIcon(collapsed, expansion)
            }
        }
        Row(
            Modifier.weight(1f),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.ten),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                name,
                Modifier.weight(1f, fill = false),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.Normal,
            )
            if (archived) {
                Text(
                    stringResource(R.string.chat_archived),
                    style = MaterialTheme.typography.bodySmall,
                    color = okou.tokens.mutedForeground,
                )
            }
        }
        Icon(
            painterResource(UiR.drawable.okou_ic_expand_more),
            contentDescription = null,
            tint = okou.quietMark,
            modifier =
                Modifier.size(OkouIconSize.standard).graphicsLayer {
                    rotationZ = (1f - expansion.value) * -turn
                },
        )
    }
}

@Composable
private fun ProjectFolderIcon(collapsed: Boolean, expansion: State<Float>) {
    val context = LocalContext.current
    // iOS draws the folder in the supporting text color, a step above the quiet chat marks.
    val tint = LocalOkouColors.current.tokens.mutedForeground
    // Keep the stock symbols at rest. Only a header that moves needs its own seekable vector.
    val folder by
        remember(context, tint) {
            lazy(LazyThreadSafetyMode.NONE) {
                checkNotNull(
                        SeekableAnimatedVectorDrawable.create(
                            context,
                            R.drawable.okou_avd_project_folder,
                        ),
                    )
                    .apply { setTint(tint.toArgb()) }
            }
        }
    Icon(
        painterResource(
            if (collapsed) UiR.drawable.okou_ic_folder else UiR.drawable.okou_ic_folder_open,
        ),
        contentDescription = null,
        tint = tint,
        modifier =
            Modifier.size(okouLeadingSize(OkouIconSize.standard)).drawWithContent {
                val progress = expansion.value
                if (progress == (if (collapsed) 0f else 1f)) {
                    drawContent()
                } else {
                    folder.setBounds(0, 0, size.width.roundToInt(), size.height.roundToInt())
                    folder.currentPlayTime = (progress * folder.totalDuration).roundToLong()
                    drawIntoCanvas { folder.draw(it.nativeCanvas) }
                }
            },
    )
}

@Composable
private fun Modifier.contextMenuInput(openMenu: (() -> Unit)?): Modifier {
    val latestOpenMenu by rememberUpdatedState(openMenu)
    return onKeyEvent {
            val open = latestOpenMenu
            if (
                open != null &&
                    it.type == KeyEventType.KeyUp &&
                    (it.key == Key.Menu || it.key == Key.F10 && it.isShiftPressed)
            ) {
                open()
                true
            } else false
        }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                        event.changes.forEach { it.consume() }
                        latestOpenMenu?.invoke()
                    }
                }
            }
        }
}

@Composable
private fun ChatRow(
    threadId: String,
    title: String?,
    working: Boolean,
    pinned: Boolean,
    status: ChatRowStatus,
    hasDraft: Boolean,
    isSelected: Boolean,
    actions: List<ChatRowAction>,
    pendingAction: ChatRowAction?,
    enabled: Boolean,
    modifier: Modifier,
    activeSwipe: ChatSwipeTransition?,
    commitSwipe: (ChatRowAction, Float, IntSize) -> Unit,
    undoFocus: FocusRequester?,
    manage: (WorkspaceRenameTarget.Chat, Boolean) -> Unit,
    renameFocus: WorkspaceRenameTarget?,
    onRenameFocusFinished: (WorkspaceRenameTarget) -> Unit,
    performAction: (ChatRowAction) -> Unit,
    reducedMotion: Boolean,
    open: () -> Unit,
) {
    var menuOpen by remember(threadId) { mutableStateOf(false) }
    val localFocus = remember { FocusRequester() }
    val rowFocus = undoFocus ?: localFocus
    val focusManager = LocalFocusManager.current
    val inputMode = LocalInputModeManager.current
    if (enabled && renameFocus != null)
        RestoreRenameOriginFocus(renameFocus, rowFocus, onRenameFocusFinished)
    var rowFocused by remember { mutableStateOf(false) }
    var restoreMenuFocus by remember { mutableStateOf(false) }
    val canOpenMenu = actions.isNotEmpty() && pendingAction == null
    if (menuOpen && !canOpenMenu) {
        LaunchedEffect(Unit) { menuOpen = false }
    }
    if (!menuOpen && enabled && restoreMenuFocus) {
        LaunchedWhenInteractive(Unit) {
            restoreMenuFocus = false
            rowFocus.restoreFocusIfKeyboard(inputMode)
        }
    }
    val openMenu: (() -> Unit)? =
        if (canOpenMenu) {
            {
                if (rowFocused) focusManager.clearFocus()
                restoreMenuFocus = true
                menuOpen = true
            }
        } else null
    val parts = remember(title) { title?.takeIf { it.isNotBlank() }?.let(::chatStatusTitle) }
    // As iOS VoiceOver reads a chat: its status emoji, then every state in the trailing column's
    // order (working, muted, unread, draft, pinned), so a state hidden behind the drawn mark is
    // still announced.
    val labels =
        listOfNotNull(
            parts?.emoji?.takeIf { parts.text.isNotBlank() },
            if (working) stringResource(R.string.chat_active) else null,
            if (status == ChatRowStatus.Muted) stringResource(R.string.chat_muted) else null,
            if (status == ChatRowStatus.Unread) stringResource(R.string.chat_unread) else null,
            if (hasDraft) stringResource(R.string.chat_has_draft) else null,
            if (pinned) stringResource(R.string.chat_pinned) else null,
            pendingAction?.let {
                stringResource(
                    if (it.updatesChat) R.string.chat_row_action_pending
                    else R.string.chat_read_action_pending,
                )
            },
        )
    val readAction = actions.firstOrNull {
        it == ChatRowAction.MarkRead || it == ChatRowAction.MarkUnread
    }
    val archiveAction = actions.firstOrNull {
        it == ChatRowAction.Archive || it == ChatRowAction.Unarchive
    }
    val shapes = chatRowShapes()
    val itemColors = sidebarRowColors()
    val foreground = if (isSelected) itemColors.selectedContentColor else itemColors.contentColor
    ChatRowSwipe(
        readAction = readAction.takeIf { openMenu != null },
        archiveAction = archiveAction.takeIf { openMenu != null },
        performAction = performAction,
        modifier = modifier,
        activeSwipe = activeSwipe,
        commitSwipe = commitSwipe,
        // As on iOS, Delete opens beside Archive and only asks; it never commits on a swipe.
        deleteAction =
            ChatRowAction.Delete.takeIf {
                archiveAction != null && openMenu != null && it in actions
            },
        reducedMotion = reducedMotion,
    ) { swipeModifier ->
        WithButtonFocusOutline(foreground, inset = ChatListRowFocusInset) {
            ListItem(
                selected = isSelected,
                onClick = open,
                enabled = enabled,
                onLongClick = openMenu,
                onLongClickLabel = stringResource(UiR.string.chat_actions),
                shapes = shapes,
                colors = itemColors,
                contentPadding = SidebarRowContentPadding,
                modifier =
                    swipeModifier
                        .sidebarRow()
                        .contextMenuInput(openMenu)
                        .focusRequester(rowFocus)
                        .onFocusChanged { rowFocused = it.isFocused }
                        .testTag("chat_$threadId")
                        .semantics {
                            // A selected chat can still be opened from the list.
                            role = Role.Button
                            if (labels.isNotEmpty()) stateDescription = labels.joinToString()
                        },
            ) {
                // A disabled row dims its marks with its title; otherwise they stay quiet, as on
                // iOS, selected or not.
                val markTint = if (enabled) okouQuiet() else itemColors.disabledContentColor
                val trailing =
                    OkouChatTrailing.of(
                        working = working,
                        muted = status == ChatRowStatus.Muted,
                        unread = status == ChatRowStatus.Unread,
                        draft = hasDraft,
                        pinned = pinned,
                    )
                OkouChatRowLabel(
                    parts?.text?.takeIf { it.isNotBlank() }
                        ?: parts?.emoji
                        ?: stringResource(UiR.string.composer_new),
                    Modifier.sidebarRowLine(),
                    trailing = trailing,
                    unread = status == ChatRowStatus.Unread,
                    minHeight = 0.dp,
                    titleKey = threadId,
                    trailingModifier =
                        if (trailing == OkouChatTrailing.Draft) Modifier.testTag("chat_draft_icon")
                        else Modifier,
                    trailingTint = markTint,
                    animateTrailing = activeSwipe?.leavesFilter != true,
                ) {
                    OkouChatStatusColumn(parts?.emoji, tint = markTint)
                }
            }
        }
        val items: List<WorkspaceMenuItem> =
            if (!menuOpen || !canOpenMenu) emptyList()
            else
                buildList {
                    for (action in actions) {
                        if (!action.isDirectChatAction()) continue
                        add(
                            WorkspaceMenuItem(
                                stringResource(action.label()),
                                action.icon(),
                                key = action.menuItemKey(),
                            ) {
                                menuOpen = false
                                performAction(action)
                            },
                        )
                    }
                }
        ChatActionMenu(
            expanded = menuOpen && canOpenMenu,
            items = items,
            heading = title?.takeIf { it.isNotBlank() } ?: stringResource(UiR.string.composer_new),
            canManage = menuOpen && actions.any { !it.isDirectChatAction() },
            close = { menuOpen = false },
            manage = {
                restoreMenuFocus = false
                manage(WorkspaceRenameTarget.Chat(threadId, fromConversation = false), true)
            },
        )
    }
}

internal fun ChatRowAction.isDirectChatAction(): Boolean =
    this != ChatRowAction.Rename &&
        this != ChatRowAction.MoveProject &&
        this != ChatRowAction.Delete

/**
 * iOS `ChatThreadMenu` in its groups: the chat's own [items], then the page's [tools], with the
 * [heading] naming the chat where the menu opens away from it. Archiving stands apart. Renaming,
 * its status, moving and deleting are one step further, in the panel that [manage] opens.
 */
@Composable
fun ChatActionMenu(
    expanded: Boolean,
    items: List<WorkspaceMenuItem>,
    canManage: Boolean,
    close: () -> Unit,
    enabled: Boolean = true,
    tools: List<WorkspaceMenuItem> = emptyList(),
    heading: String? = null,
    manage: () -> Unit,
) {
    val archiveKeys =
        setOf(ChatRowAction.Archive.menuItemKey(), ChatRowAction.Unarchive.menuItemKey())
    val (archive, main) = items.partition { it.key in archiveKeys }
    val management =
        if (expanded && canManage)
            listOf(
                WorkspaceMenuItem(
                    stringResource(UiR.string.chat_manage),
                    UiR.drawable.okou_ic_sliders_horizontal,
                    enabled = enabled,
                ) {
                    close()
                    manage()
                },
            )
        else emptyList()
    val entries = mutableListOf<WorkspaceMenuItem>()
    val separators = mutableSetOf<Int>()
    for (group in listOf(main + management, tools, archive)) {
        if (group.isEmpty()) continue
        if (entries.isNotEmpty()) separators += entries.size
        entries += group
    }
    WorkspaceMenu(
        expanded = expanded,
        items = entries,
        close = close,
        separatorsBefore = separators,
        heading = heading,
    )
}

internal fun ChatRowAction.menuItemKey(): String =
    when (this) {
        ChatRowAction.Pin,
        ChatRowAction.Unpin -> "pin"
        ChatRowAction.MarkRead,
        ChatRowAction.MarkUnread -> "read"
        ChatRowAction.Mute,
        ChatRowAction.Unmute -> "mute"
        ChatRowAction.Archive,
        ChatRowAction.Unarchive -> "archive"
        else -> name
    }

fun ChatRowAction.label(short: Boolean = false): Int =
    when (this) {
        ChatRowAction.MarkRead -> if (short) R.string.chat_swipe_read else R.string.chat_mark_read
        ChatRowAction.MarkUnread ->
            if (short) R.string.chat_swipe_unread else R.string.chat_mark_unread
        ChatRowAction.Mute -> R.string.chat_mute
        ChatRowAction.Unmute -> R.string.chat_unmute
        ChatRowAction.Archive -> if (short) R.string.chat_swipe_archive else R.string.chat_archive
        ChatRowAction.Unarchive ->
            if (short) R.string.chat_swipe_restore else R.string.chat_unarchive
        ChatRowAction.Delete -> R.string.chat_delete
        ChatRowAction.Rename -> R.string.chat_rename_confirm
        ChatRowAction.MoveProject -> R.string.chat_move_project
        ChatRowAction.Pin -> R.string.chat_pin
        ChatRowAction.Unpin -> R.string.chat_unpin
        ChatRowAction.MovePinUp -> R.string.chat_move_pin_up
        ChatRowAction.MovePinDown -> R.string.chat_move_pin_down
    }

@DrawableRes
fun ChatRowAction.icon(): Int =
    when (this) {
        ChatRowAction.MarkRead -> R.drawable.okou_ic_mark_chat_read
        ChatRowAction.MarkUnread -> R.drawable.okou_ic_mark_chat_unread
        ChatRowAction.Mute -> UiR.drawable.okou_ic_bell_off
        ChatRowAction.Unmute -> UiR.drawable.okou_ic_notifications
        ChatRowAction.Archive -> R.drawable.okou_ic_archive
        ChatRowAction.Unarchive -> R.drawable.okou_ic_unarchive
        ChatRowAction.Delete -> UiR.drawable.okou_ic_delete
        ChatRowAction.Rename -> UiR.drawable.okou_ic_pencil
        ChatRowAction.MoveProject -> R.drawable.okou_ic_folder_input
        ChatRowAction.Pin -> UiR.drawable.okou_ic_pin
        ChatRowAction.Unpin -> R.drawable.okou_ic_keep_off
        ChatRowAction.MovePinUp -> UiR.drawable.okou_ic_arrow_upward
        ChatRowAction.MovePinDown -> UiR.drawable.okou_ic_arrow_downward
    }

@Composable
private fun ChatRowStatus.label(): String? =
    when (this) {
        ChatRowStatus.Running -> stringResource(R.string.chat_active)
        ChatRowStatus.Unread -> stringResource(R.string.chat_unread)
        ChatRowStatus.Muted -> stringResource(R.string.chat_muted)
        ChatRowStatus.None -> null
    }

@Composable private fun okouQuiet() = LocalOkouColors.current.quietMark

fun ChatListFilter.label() =
    when (this) {
        ChatListFilter.Inbox -> R.string.chat_inbox
        ChatListFilter.Unread -> R.string.chat_unread
        ChatListFilter.Archived -> R.string.chat_archived
        ChatListFilter.Muted -> R.string.chat_muted
    }

@DrawableRes
fun ChatListFilter.icon() =
    when (this) {
        // iOS draws every chat outside the archive with message-circle.
        ChatListFilter.Inbox -> UiR.drawable.okou_ic_chat
        ChatListFilter.Unread -> UiR.drawable.okou_ic_mail
        ChatListFilter.Archived -> R.drawable.okou_ic_archive
        ChatListFilter.Muted -> UiR.drawable.okou_ic_bell_off
    }
