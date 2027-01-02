package ai.okou.android.chat

import ai.okou.android.CommittedSearchInput
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.ObserveCommittedSearchInput
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.OkouTypography
import ai.okou.android.WorkspaceSearchInput
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentSettingsSheetBodyHeight
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.composer.R
import ai.okou.android.hasPendingSearchText
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberReducedMotion
import ai.okou.android.searchClearAction
import ai.okou.android.settingsRowRipple
import ai.okou.android.workflowLabel
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

class ComposerWorkflowOverlay {
    private class Registration(val owner: Any, var composerBounds: Rect, val dismiss: () -> Unit)

    private var registration by mutableStateOf<Registration?>(null)
    val open: Boolean
        get() = registration != null

    var contentCoordinates: LayoutCoordinates? = null

    fun register(owner: Any, composerBounds: Rect, dismiss: () -> Unit) {
        registration = Registration(owner, composerBounds, dismiss)
    }

    fun updateComposerBounds(owner: Any, bounds: Rect) {
        registration?.takeIf { it.owner === owner }?.composerBounds = bounds
    }

    fun unregister(owner: Any) {
        if (registration?.owner === owner) registration = null
    }

    fun onContentPress(position: Offset) {
        val current = registration ?: return
        val coordinates = contentCoordinates?.takeIf { it.isAttached } ?: return
        if (!current.composerBounds.contains(coordinates.localToRoot(position))) current.dismiss()
    }
}

fun Modifier.observeComposerWorkflowOutsidePress(
    workflowOverlay: ComposerWorkflowOverlay,
): Modifier = onGloballyPositioned {
    workflowOverlay.contentCoordinates = it
}
    .pointerInput(workflowOverlay) {
        awaitEachGesture {
            val down =
                awaitFirstDown(
                    requireUnconsumed = false,
                    pass = PointerEventPass.Initial,
                )
            workflowOverlay.onContentPress(down.position)
        }
    }

@Composable
internal fun composerSuggestionPanelHeight(
    anchor: IntRect,
    appBarHeight: Dp,
    minimumRowHeight: Dp,
): Int? {
    val density = LocalDensity.current
    val statusBar = WindowInsets.statusBars.getTop(density)
    return with(density) {
        val room =
            (anchor.top - statusBar - (appBarHeight + 16.dp).roundToPx()).coerceAtMost(
                OkouControl.suggestionListHeight.roundToPx(),
            )
        val minimum = minimumRowHeight.roundToPx() + OkouControl.minimumTarget.roundToPx()
        room.takeIf { it >= minimum && anchor.width > 0 }
    }
}

@Composable
internal fun workflowPanelHeight(anchor: IntRect, appBarHeight: Dp, grouped: Boolean): Int? {
    val minimum = with(LocalDensity.current) { workflowMinimumHeight(grouped).toDp() }
    return composerSuggestionPanelHeight(anchor, appBarHeight, minimum)
}

private fun Density.workflowMinimumHeight(grouped: Boolean): Int =
    maxOf(
        OkouControl.minimumTarget.roundToPx(),
        OkouTypography.bodyLarge.lineHeight.roundToPx() +
            OkouTypography.bodySmall.lineHeight.roundToPx() +
            (OkouSpace.two + OkouSpace.sm * 2).roundToPx(),
    ) + if (grouped) OkouTypography.labelMedium.lineHeight.roundToPx() + 8.dp.roundToPx() else 0

private val ComposerSuggestionGap = 8.dp
private val ComposerSuggestionOffsetY = 6.dp
private const val ComposerSuggestionMinScale = 0.96f
private val ComposerSuggestionEnter = OkouMotion.press<Float>()
private val ComposerSuggestionExit = OkouMotion.press<Float>()
private val ComposerSuggestionOpenProperties =
    PopupProperties(
        focusable = false,
        dismissOnBackPress = false,
        dismissOnClickOutside = false,
    )
private val ComposerSuggestionExitingProperties =
    PopupProperties(
        flags =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
        dismissOnBackPress = false,
        dismissOnClickOutside = false,
    )

private data class SuggestionPopupSnapshot<T : Any>(
    val state: T,
    val anchor: IntRect,
    val heightLimit: Int,
    val tag: String,
)

@Composable
fun ComposerSuggestionPopup(
    anchor: IntRect,
    heightLimit: Int,
    tag: String,
    title: String,
    onDismiss: () -> Unit,
    expanded: Boolean = true,
    content: @Composable () -> Unit,
) {
    ComposerSuggestionPopup(
        state = if (expanded) Unit else null,
        anchor = anchor,
        heightLimit = heightLimit,
        tag = { tag },
        title = { title },
        onDismiss = onDismiss,
    ) { _, _ ->
        content()
    }
}

@Composable
fun <T : Any> ComposerSuggestionPopup(
    state: T?,
    anchor: IntRect,
    heightLimit: Int?,
    tag: (T) -> String,
    title: @Composable (T) -> String,
    onDismiss: () -> Unit,
    content: @Composable (state: T, interactive: Boolean) -> Unit,
) {
    val resumed = rememberDestinationResumed()
    val reducedMotion = rememberReducedMotion()
    val current =
        if (resumed && state != null && heightLimit != null) {
            SuggestionPopupSnapshot(state, anchor, heightLimit, tag(state))
        } else null
    val visible = current != null
    val progress = remember { Animatable(0f) }
    var retained by remember { mutableStateOf<SuggestionPopupSnapshot<T>?>(null) }
    SideEffect {
        if (!resumed) retained = null else if (current != null) retained = current
    }
    LaunchedEffect(visible, resumed, reducedMotion) {
        if (!resumed) {
            retained = null
            progress.snapTo(0f)
            return@LaunchedEffect
        }
        val target = if (visible) 1f else 0f
        if (progress.value != target) {
            if (reducedMotion) progress.snapTo(target)
            else
                progress.animateTo(
                    target,
                    if (visible) ComposerSuggestionEnter else ComposerSuggestionExit,
                )
        }
        if (!visible) retained = null
    }
    if (!resumed) return
    val rendered = current ?: retained.takeUnless { reducedMotion } ?: return
    val density = LocalDensity.current
    Popup(
        popupPositionProvider =
            remember(rendered.anchor) {
                object : PopupPositionProvider {
                    override fun calculatePosition(
                        anchorBounds: IntRect,
                        windowSize: IntSize,
                        layoutDirection: LayoutDirection,
                        popupContentSize: IntSize,
                    ) =
                        IntOffset(
                            rendered.anchor.left,
                            rendered.anchor.top - popupContentSize.height,
                        )
                }
            },
        // The chat pane handles outside presses. IME windows can also send ACTION_OUTSIDE.
        properties =
            if (visible) ComposerSuggestionOpenProperties else ComposerSuggestionExitingProperties,
    ) {
        Box(
            Modifier.padding(bottom = ComposerSuggestionGap).graphicsLayer {
                val fraction = if (reducedMotion) (if (visible) 1f else 0f) else progress.value
                alpha = fraction
                translationY = lerp(ComposerSuggestionOffsetY.toPx(), 0f, fraction)
                scaleX = lerp(ComposerSuggestionMinScale, 1f, fraction)
                scaleY = scaleX
                transformOrigin = TransformOrigin(0.5f, 1f)
            },
        ) {
            ComposerSuggestionPanel(
                title = title(rendered.state),
                onDismiss = { if (visible) onDismiss() },
                modifier =
                    Modifier.width(with(density) { rendered.anchor.width.toDp() })
                        .heightIn(max = with(density) { rendered.heightLimit.toDp() })
                        .then(
                            if (visible) Modifier.testTag(rendered.tag)
                            else Modifier.clearAndSetSemantics { hideFromAccessibility() },
                        ),
            ) {
                content(rendered.state, visible)
            }
        }
    }
}

/**
 * The borderless floating panel keeps focus in the editor. Its title and rows start 16 dp from the
 * edge.
 */
@Composable
fun ComposerSuggestionPanel(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(
        modifier,
        shape = RoundedCornerShape(OkouRadius.card),
        color = LocalOkouColors.current.floatingControl,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = OkouSpace.lg),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    title,
                    Modifier.weight(1f).semantics { heading() },
                    color = muted,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // The editor stays the keyboard's owner; Escape closes the panel from there.
                IconButton(
                    onClick = onDismiss,
                    modifier =
                        Modifier.size(OkouControl.minimumTarget)
                            .focusProperties { canFocus = false }
                            .testTag("dismiss-suggestions"),
                ) {
                    Icon(
                        painterResource(UiR.drawable.okou_ic_close),
                        stringResource(R.string.composer_suggestions_dismiss),
                        Modifier.size(OkouIconSize.inline),
                        tint = muted,
                    )
                }
            }
            Box(Modifier.weight(1f, fill = false).padding(bottom = OkouSpace.six)) { content() }
        }
    }
}

class ComposerSuggestionPickerState(
    val position: LazyListState,
    private val queryInput: CommittedSearchInput = CommittedSearchInput(),
) {
    val input: TextFieldState
        get() = queryInput.state

    val committedQuery: String
        get() = queryInput.committedText

    val hasPendingInput: Boolean
        get() = hasPendingSearchText(input.text, input.composition, committedQuery.trim())

    fun onComposingChange(active: Boolean) = queryInput.onComposingChange(active)

    fun commitQuery(value: String) {
        if (queryInput.commit(value)) position.requestScrollToItem(0)
    }

    fun clearQuery() {
        if (queryInput.clear()) position.requestScrollToItem(0)
    }
}

@Composable
fun rememberComposerSuggestionPickerState(
    initialQuery: String = "",
): ComposerSuggestionPickerState {
    val position = rememberLazyListState()
    val input = retain(initialQuery) { CommittedSearchInput(initialQuery) }
    return remember(position, input) { ComposerSuggestionPickerState(position, input) }
}

@Composable
internal fun ComposerWorkflowCatalog.collectWorkflowStateWithLifecycle(): ComposerWorkflowState =
    key(this) {
        val flow = remember(this) { updates }
        val initial = remember(this) { current() }
        flow.collectAsStateWithLifecycle(initialValue = initial).value
    }

@Composable
fun ComposerWorkflowPickerContent(
    catalog: ComposerWorkflowCatalog,
    pickerState: ComposerSuggestionPickerState,
    refreshOnOpen: Boolean = true,
    threadId: String? = null,
    skills: SkillSuggestions? = null,
    select: (SlashMatch) -> Unit,
) {
    val interactive = LocalDestinationInteractive.current
    val committedQuery = pickerState.committedQuery
    if (refreshOnOpen)
        LaunchedWhileInteractive(catalog, threadId) { catalog.showSuggestions(threadId) }
    val state = catalog.collectWorkflowStateWithLifecycle()
    val presentation =
        remember(catalog, pickerState, committedQuery, skills?.project) {
            WorkflowSuggestionPresentation(committedQuery)
        }
    val pending = pickerState.hasPendingInput
    val displayed =
        remember(presentation, state, skills, pending) {
            presentation.display(state, skills?.state, pending)
        }
    SideEffect { if (interactive) presentation.commit(displayed, visible = true) }
    val candidates = displayed.candidates
    val grouped = candidates.recent.isNotEmpty()
    val minimum = with(LocalDensity.current) { workflowMinimumHeight(grouped).toDp() }
    ComposerSuggestionPickerLayout(
        pickerState,
        stringResource(
            if (candidates.skills == null)
                workflowLabel(R.string.composer_workflow_search, R.string.composer_skill_search)
            else workflowLabel(R.string.composer_slash_search, R.string.composer_skill_search),
        ),
        "composer-workflow-search",
        minimum,
    ) {
        ComposerWorkflowRows(
            displayed.directory,
            candidates,
            pickerState.position,
            null,
            focusableRows = true,
            select = { if (committedQuery == pickerState.committedQuery) select(it) },
        )
    }
}

@Composable
internal fun ComposerSuggestionPickerLayout(
    pickerState: ComposerSuggestionPickerState,
    label: String,
    tag: String,
    minimumRowHeight: Dp,
    results: @Composable () -> Unit,
) {
    val input = pickerState.input
    ObserveCommittedSearchInput(input, pickerState::onComposingChange, pickerState::commitQuery)
    val searchFocus = remember { FocusRequester() }
    val bodyHeight = currentSettingsSheetBodyHeight()
    Layout(
        content = {
            WorkspaceSearchInput(
                state = input,
                label = label,
                onClear = searchClearAction(searchFocus, pickerState::clearQuery),
                modifier = Modifier.fillMaxWidth().focusRequester(searchFocus).testTag(tag),
            )
            results()
        },
    ) { (field, results), constraints ->
        val loose = constraints.copy(minHeight = 0)
        val search = field.measure(loose)
        val resultsTop = search.height + 8.dp.roundToPx()
        val minimumResultsHeight = minimumRowHeight.roundToPx()
        // Keep search fixed while a row fits. Below that, let the body scroll it out of view.
        val resultsHeight =
            (bodyHeight.roundToPx() - resultsTop)
                .coerceAtLeast(minimumResultsHeight)
                .coerceAtMost(maxOf(320.dp.roundToPx(), minimumResultsHeight))
        val list = results.measure(loose.copy(maxHeight = resultsHeight))
        layout(constraints.maxWidth, constraints.constrainHeight(resultsTop + list.height)) {
            search.placeRelative(0, 0)
            list.placeRelative(0, resultsTop)
        }
    }
}

@Composable
fun ComposerWorkflowRows(
    state: ComposerWorkflowState,
    candidates: WorkflowCandidates,
    position: LazyListState,
    highlighted: String?,
    focusableRows: Boolean,
    interactive: Boolean = true,
    probeQuery: String? = null,
    select: (SlashMatch) -> Unit,
) {
    val grouped = candidates.recent.isNotEmpty()
    val snapshot = state.snapshot
    val hasSkills = candidates.skills != null
    val status =
        when {
            candidates.skills == ComposerSkills.Failed ||
                (focusableRows && candidates.skillRefreshFailed) -> R.string.composer_skills_failed
            candidates.skills == ComposerSkills.Loading -> R.string.composer_skills_loading
            snapshot == null && state.failed ->
                workflowLabel(
                    R.string.composer_workflow_read_failed,
                    R.string.composer_skill_read_failed,
                )
            snapshot == null ->
                workflowLabel(R.string.composer_workflow_loading, R.string.composer_skill_loading)
            candidates.rows.isNotEmpty() -> null
            candidates.skills == ComposerSkills.Checking -> null
            hasSkills ->
                workflowLabel(R.string.composer_slash_no_match, R.string.composer_skill_no_match)
            snapshot.workflows.isEmpty() ->
                workflowLabel(R.string.composer_workflow_empty, R.string.composer_skill_empty)
            else ->
                workflowLabel(R.string.composer_workflow_no_match, R.string.composer_skill_no_match)
        }
    // The popup grows upwards. Even a fully cached list can lose rows during a refresh.
    val reserveHeight = !focusableRows && candidates.mixedLayout && candidates.rows.isNotEmpty()
    LazyColumn(
        Modifier.fillMaxWidth()
            .then(if (reserveHeight) Modifier.fillMaxHeight() else Modifier)
            .drawWithContent {
                drawContent()
                SlashCapture.sample?.rows(probeQuery, candidates, highlighted)
            },
        state = position,
    ) {
        if (grouped) {
            item("recent-heading") { WorkflowHeading(R.string.composer_workflow_recent) }
            items(candidates.recent, key = { it.workflow.id }) {
                WorkflowCandidate(
                    it,
                    it.workflow.id == highlighted,
                    focusableRows,
                    interactive,
                    candidates.mixedLayout,
                    select,
                )
            }
            if (candidates.all.isNotEmpty())
                item("all-heading") {
                    WorkflowHeading(
                        if (hasSkills)
                            workflowLabel(
                                R.string.composer_slash_title,
                                R.string.composer_skill_title,
                            )
                        else
                            workflowLabel(
                                R.string.composer_workflow_all,
                                R.string.composer_skill_all,
                            ),
                    )
                }
        }
        items(candidates.all, key = { it.id }) {
            WorkflowCandidate(
                it,
                it.id == highlighted,
                focusableRows,
                interactive,
                candidates.mixedLayout,
                select,
            )
        }
        if (status != null)
            item {
                Text(
                    stringResource(status),
                    modifier =
                        Modifier.fillMaxWidth().padding(OkouSpace.lg).semantics {
                            liveRegion = LiveRegionMode.Polite
                        },
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
    }
}

@Composable
private fun WorkflowHeading(label: Int) {
    Text(
        stringResource(label),
        Modifier.padding(horizontal = OkouSpace.lg, vertical = OkouSpace.xs).semantics {
            heading()
        },
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelMedium,
    )
}

@Composable
private fun WorkflowCandidate(
    match: SlashMatch,
    highlighted: Boolean,
    focusable: Boolean,
    interactive: Boolean,
    showType: Boolean,
    select: (SlashMatch) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val tokens = LocalOkouColors.current.tokens
    // iOS highlights a candidate with a `state-selected` fill at the control radius, inset 6 dp
    // from the panel's sides, as the mention rows do.
    val shape = RoundedCornerShape(OkouRadius.control)
    var focused by remember { mutableStateOf(false) }
    val active =
        LocalInputModeManager.current.inputMode == InputMode.Keyboard &&
            (highlighted || focusable && focused)
    val detail =
        when (match) {
            is WorkflowMatch -> {
                val description = match.workflow.description?.takeIf(String::isNotBlank)
                if (showType)
                    listOfNotNull(
                            stringResource(
                                workflowLabel(
                                    R.string.composer_slash_workflow,
                                    R.string.composer_okou_skill,
                                ),
                            ),
                            description,
                        )
                        .joinToString(" · ")
                else description
            }
            is SkillMatch ->
                listOfNotNull(match.skill.argumentHint, match.skill.description)
                    .takeIf { it.isNotEmpty() }
                    ?.joinToString(" · ")
        }
    val command =
        remember(match) {
            buildAnnotatedString {
                append('/')
                var offset = 0
                for (range in match.ranges) {
                    append(match.name.substring(offset, range.first))
                    withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) {
                        append(match.name.substring(range.first, range.last + 1))
                    }
                    offset = range.last + 1
                }
                append(match.name.substring(offset))
            }
        }
    // iOS `OkouSuggestionRow`: the title in Body, the command in monospaced Caption at its end,
    // and the description in Footnote below; all metadata muted.
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = OkouSpace.six)
            .clip(shape)
            .background(if (active) tokens.stateSelected else Color.Transparent)
            .heightIn(min = OkouControl.minimumTarget)
            .focusProperties { if (!focusable || !interactive) canFocus = false }
            .onFocusChanged { focused = it.isFocused }
            .then(
                if (interactive) {
                    Modifier.clickable(
                        interactionSource = null,
                        indication = settingsRowRipple,
                        role = Role.Button,
                    ) {
                        select(match)
                    }
                } else Modifier,
            )
            .semantics(mergeDescendants = true) { selected = active && highlighted }
            // With the 6 dp inset, the text starts 16 dp from the panel's edge (iOS).
            .padding(horizontal = OkouSpace.ten, vertical = OkouSpace.sm),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.two, Alignment.CenterVertically),
    ) {
        if (match is SkillMatch) {
            Text(command, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
            Text(
                stringResource(
                    if (match.target.scope == "personal") R.string.composer_personal_skill
                    else
                        workflowLabel(
                            R.string.composer_workspace_skill,
                            R.string.composer_project_skill,
                        ),
                ),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
            )
        } else if (match is WorkflowMatch) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    match.workflow.displayName?.takeIf(String::isNotBlank) ?: match.name,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyLarge,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    command,
                    style =
                        MaterialTheme.typography.labelMedium.copy(fontFamily = OkouMonoFontFamily),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
        }
        if (detail != null)
            Text(
                detail,
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
    }
}
