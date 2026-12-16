package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouMotion
import ai.okou.android.R
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberReducedMotion
import ai.okou.android.retainLivePageContent
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberMermaidSourceExpansion
import ai.okou.android.updateFocusOutline
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.coerceIn
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class ConversationCodeVisit(
    val threadId: String,
    val target: ConversationCodeTarget,
    val anchor: ConversationAnchor?,
    val previewOffsetPx: Int,
    val expanded: Boolean = false,
)

internal class ConversationCodeReading(
    private val saved: MutableState<ConversationCodeVisit?>,
    val mermaid: ConversationMermaidRenderer? = null,
) {
    val visit by saved
    var returning by mutableStateOf<ConversationCodeVisit?>(null)
        private set

    fun open(
        threadId: String,
        target: ConversationCodeTarget,
        anchor: ConversationAnchor?,
        previewOffsetPx: Int,
    ) {
        saved.value = ConversationCodeVisit(threadId, target, anchor, previewOffsetPx)
        returning = null
    }

    fun toggleExpanded() {
        saved.value = visit?.let { it.copy(expanded = !it.expanded) }
    }

    fun close() {
        returning = visit
        saved.value = null
    }

    fun retainChat(threadId: String?) {
        if (visit?.threadId != threadId) saved.value = null
        if (returning?.threadId != threadId) returning = null
    }

    fun restored(visit: ConversationCodeVisit) {
        if (returning == visit) returning = null
    }
}

internal data class ConversationCodeActions(
    val open: ((ConversationCodeTarget, previewOffsetPx: Int) -> Unit)?,
    val returning: ConversationCodeVisit?,
    val restored: (ConversationCodeVisit) -> Unit,
    val feedback: (CopyFeedbackNotice) -> Unit,
    val mermaid: ConversationMermaidRenderer? = null,
    val beforeDiagramResize: () -> Unit = {},
)

internal data class ConversationCodeBody(
    val reader: ConversationCodeActions,
    val messageId: String,
    val index: Int,
    val restoreReply: () -> Unit,
)

@Composable
internal fun ConversationCodeCard(
    source: ConversationCodeSource,
    body: ConversationCodeBody?,
    path: String,
    modifier: Modifier = Modifier,
    artifacts: ChatArtifactActions? = null,
) {
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val reader = body?.reader
    val target = body?.let { ConversationCodeTarget(it.messageId, it.index, path) }
    val colors = MaterialTheme.colorScheme
    val background = colors.surfaceContainerLow
    val language =
        source.language?.let(::codeLanguageName)
            ?: stringResource(R.string.conversation_code_generic)
    val copy: (() -> Unit)? = reader?.let {
        val action = copyConversationCode(source.text, it.feedback)
        ({ if (latestInteractive) action() })
    }
    val focus = remember { FocusRequester() }
    val horizontal = rememberScrollState()
    val openFullCode = reader?.open
    val returning = reader?.returning?.takeIf { interactive && it.target == target }
    val expandable = source.lineCount > ConversationCodePreviewLines && openFullCode != null
    val closedDiagram = source.isMermaid && source.closed
    val renderer = reader?.mermaid.takeIf { closedDiagram }
    val request = renderer?.let {
        MermaidRenderRequest(
            source.text,
            colors.surface.toArgb(),
            background.toArgb(),
            colors.onSurface.toArgb(),
            colors.onSurfaceVariant.toArgb(),
            colors.secondaryContainer.toArgb(),
            colors.onSecondaryContainer.toArgb(),
        )
    }
    val sourceExpansion = if (source.isMermaid) rememberMermaidSourceExpansion() else null
    val sourceExpanded = sourceExpansion?.value == true
    var result by
        remember(renderer, request) {
            val cached = request?.let { renderer.cached(it) }
            // Keep a scrolled source in place until the effect can publish it with the chart.
            mutableStateOf(
                cached?.takeUnless {
                    it.bitmap != null && sourceExpansion?.value == null && horizontal.value != 0
                },
            )
        }
    val diagram = result?.bitmap
    var animateSource by remember(request) { mutableStateOf(false) }
    val beforeResize by rememberUpdatedState(reader?.beforeDiagramResize)
    val diagramRestore = artifacts?.takeIf {
        interactive &&
            source.isMermaid &&
            target != null &&
            it.restoreKey == mermaidFocusKey("${target.messageId}/${target.bodyIndex}", target.path)
    }
    if (renderer != null && request != null) {
        LaunchedWhenInteractive(renderer, request) {
            if (result != null) return@LaunchedWhenInteractive
            val rendered = renderer.cached(request) ?: renderer.render(request)
            if (sourceExpansion?.value == null && horizontal.value != 0)
                sourceExpansion?.value = true
            beforeResize?.invoke()
            result = rendered
        }
    }
    if (diagramRestore != null && result != null && diagram == null) {
        LaunchedWhenInteractive(diagramRestore.restoreKey) { diagramRestore.restoreReply() }
    }
    LaunchedWhenInteractive(returning, expandable) {
        if (reader != null && returning != null && expandable) {
            sourceExpansion?.value = true
            horizontal.scrollTo(returning.previewOffsetPx)
            if (focus.requestFocus()) reader.restored(returning)
        }
    }
    Surface(
        modifier.fillMaxWidth().conversationFrame().testTag("conversation_code_card"),
        shape = MaterialTheme.shapes.medium,
        color = background,
        contentColor = colors.onSurface,
        border = BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column {
            ConversationBlockHeader(language, R.string.conversation_code_copy, copy)
            if (diagram != null) {
                ConversationMermaidPreview(
                    diagram,
                    checkNotNull(renderer),
                    checkNotNull(request),
                    checkNotNull(target),
                    artifacts,
                )
                val label =
                    if (sourceExpanded) R.string.conversation_mermaid_hide_source
                    else R.string.conversation_mermaid_show_source
                HorizontalDivider(color = colors.outlineVariant)
                Box(
                    Modifier.fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .padding(start = 12.dp, end = 4.dp),
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    TextButton(
                        onClick = {
                            if (!latestInteractive) return@TextButton
                            beforeResize?.invoke()
                            animateSource = true
                            sourceExpansion?.value = !sourceExpanded
                        },
                        modifier =
                            Modifier.focusProperties { canFocus = interactive }
                                .updateFocusOutline(
                                    CircleShape,
                                    colors.onSurface,
                                    keyboardOnly = true,
                                ),
                    ) {
                        Text(stringResource(label))
                    }
                }
            }
            val reducedMotion = rememberReducedMotion()
            val retainSource = { if (diagram == null) sourceExpansion?.value = true }
            Column(
                // Start measuring the animation with the diagram's source padding. Even
                // snap() otherwise reuses the unpadded loading height for one frame.
                if (diagram != null && !reducedMotion)
                    Modifier.animateContentSize(
                        animationSpec = if (animateSource) OkouMotion.ContentSize else snap(),
                    )
                else Modifier,
            ) {
                if (result != null && diagram == null) {
                    Text(
                        stringResource(R.string.conversation_mermaid_unavailable),
                        Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp).semantics {
                            liveRegion = LiveRegionMode.Polite
                        },
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (diagram == null || sourceExpanded || returning != null) {
                    CodeText(
                        if (openFullCode == null) source.text else source.preview,
                        source.language,
                        background,
                        Modifier.fillMaxWidth()
                            .padding(
                                start = 12.dp,
                                top = if (diagram == null) 0.dp else 8.dp,
                                end = 12.dp,
                                bottom = 12.dp,
                            )
                            .markdownHorizontalScroll(horizontal),
                        enabled = interactive,
                        onFocus = retainSource,
                    )
                    if (
                        openFullCode != null &&
                            source.lineCount > ConversationCodePreviewLines &&
                            target != null
                    ) {
                        CodePreviewFooter(source.lineCount, focus, retainSource) {
                            if (!latestInteractive) return@CodePreviewFooter
                            sourceExpansion?.value = true
                            openFullCode(target, horizontal.value)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CodePreviewFooter(
    lineCount: Int,
    focus: FocusRequester,
    onFocus: () -> Unit,
    open: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val count =
        pluralStringResource(
            R.plurals.conversation_code_lines,
            lineCount,
            ConversationCodePreviewLines,
            lineCount,
        )
    val action = stringResource(R.string.conversation_code_view)
    HorizontalDivider(color = colors.outlineVariant)
    BoxWithConstraints(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
    ) {
        val measure = rememberTextMeasurer()
        val density = LocalDensity.current
        val layout = LocalLayoutDirection.current
        val buttonPadding = ButtonDefaults.TextButtonContentPadding
        val countWidth = with(density) { measure.measure(count, type.bodySmall).size.width.toDp() }
        val actionWidth =
            with(density) { measure.measure(action, type.labelLarge).size.width.toDp() } +
                buttonPadding.calculateLeftPadding(layout) +
                buttonPadding.calculateRightPadding(layout)
        val label: @Composable () -> Unit = {
            Text(count, style = type.bodySmall, color = colors.onSurfaceVariant)
        }
        val interactive = LocalDestinationInteractive.current
        val button: @Composable () -> Unit = {
            TextButton(
                open,
                Modifier.focusRequester(focus)
                    .focusProperties { canFocus = interactive }
                    .onFocusChanged { if (it.isFocused) onFocus() }
                    .updateFocusOutline(CircleShape, colors.onSurface, keyboardOnly = true),
            ) {
                Text(action)
            }
        }
        if (countWidth + maxOf(48.dp, actionWidth) + 4.dp <= maxWidth) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                label()
                button()
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                Box(Modifier.padding(top = 8.dp)) { label() }
                Box(Modifier.align(Alignment.End)) { button() }
            }
        }
    }
}

private fun ConversationCodeVisit.stateKey(): String =
    "$threadId\u0000${target.messageId}\u0000${target.bodyIndex}\u0000${target.path}"

@Composable
internal fun rememberConversationFullCode(
    activeVisit: ConversationCodeVisit?,
    back: () -> Unit,
    expand: () -> Unit,
): @Composable
(ConversationHistoryModel, ConversationContent?, ConversationCodeVisit, Boolean) -> Unit {
    val onBack = rememberUpdatedState(back)
    val onExpand = rememberUpdatedState(expand)
    val activeKey = activeVisit?.stateKey()
    val activeState =
        if (activeKey != null) {
            key(activeKey) { rememberFullCodePageState() }
        } else {
            null
        }
    val latestActiveKey = rememberUpdatedState(activeKey)
    val latestActiveState = rememberUpdatedState(activeState)
    return remember {
        { history, presentation, visit, wide ->
            key(visit.threadId, visit.target) {
                val matchesActive = visit.stateKey() == latestActiveKey.value
                val liveState = latestActiveState.value.takeIf { matchesActive }
                val state =
                    retainLivePageContent(
                        active = LocalDestinationInteractive.current && liveState != null,
                        content = liveState,
                    )
                ConversationFullCode(
                    history,
                    presentation,
                    visit,
                    wide,
                    back = { onBack.value() },
                    expand = { onExpand.value() },
                    state = state,
                )
            }
        }
    }
}

@Composable
private fun ConversationFullCode(
    history: ConversationHistoryModel,
    presentation: ConversationContent?,
    visit: ConversationCodeVisit,
    wide: Boolean,
    back: () -> Unit,
    expand: () -> Unit,
    state: FullCodePageState?,
) {
    val historyState by
        remember(history, visit.threadId) { history.observe(visit.threadId) }
            .collectAsStateWithLifecycle()
    val availableHistory = historyState.takeIf {
        it.thread?.id == visit.threadId || it.phase == HistoryPhase.Missing
    }
    val messages =
        if (presentation != null) presentation.messages
        else {
            val output by history.output.state.collectAsStateWithLifecycle()
            rememberConversationContent(availableHistory?.transcript, output, visit.threadId)
                .messages
        }
    val target = visit.target
    val missing = availableHistory?.phase == HistoryPhase.Missing
    val body =
        remember(messages, target, missing) {
            messages
                .firstNotNullOfOrNull { row ->
                    when {
                        row.message.id == target.messageId -> row.message
                        else -> row.earlier.firstOrNull { it.id == target.messageId }
                    }
                }
                ?.blocks
                ?.getOrNull(target.bodyIndex)
                ?.takeIf { !missing && it.kind == HistoryBlockKind.Text }
                ?.text
        }
    val code =
        rememberMarkdownLayout(body) { it?.let { conversationMarkdownCode(it, target.path) } }
    val retire = code == null && availableHistory?.phase?.let { it != HistoryPhase.Loading } == true
    LaunchedWhenInteractive(retire) { if (retire) back() }
    val visibleCode = code.takeUnless { missing }
    FullCodePage(
        visibleCode,
        wide,
        visit.expanded,
        back,
        expand,
        state = state ?: rememberFullCodePageState(visibleCode),
    )
}

internal class FullCodePageState(
    val vertical: ScrollState,
    val horizontal: ScrollState,
    initialField: TextFieldState? = null,
) {
    private var activeField: TextFieldState? = initialField
    private var previous: TextRange? = null

    fun fieldFor(initialText: String): TextFieldState =
        activeField ?: TextFieldState(initialText, TextRange.Zero).also { activeField = it }

    fun beforeMove() {
        previous = activeField?.selection?.takeUnless { it.collapsed }
    }

    fun afterMove() {
        // Detaching the old focus node can clear selection during a pane or window move.
        val field = activeField ?: return
        previous?.let { field.edit { selection = it.coerceIn(0, length) } }
        previous = null
    }
}

@Composable
internal fun rememberFullCodePageState(
    source: ConversationCodeSource? = null,
): FullCodePageState {
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    return remember(vertical, horizontal) {
        val initialField = source?.let { TextFieldState(codeDisplayText(it.text), TextRange.Zero) }
        FullCodePageState(vertical, horizontal, initialField)
    }
}

@Composable
internal fun FullCodePage(
    source: ConversationCodeSource?,
    wide: Boolean,
    expanded: Boolean,
    back: () -> Unit,
    expand: () -> Unit,
    state: FullCodePageState = rememberFullCodePageState(source),
) {
    val colors = MaterialTheme.colorScheme
    val feedback = remember { SnackbarHostState() }
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val copy =
        copyConversationCode(source?.text.orEmpty()) { notice ->
            scope.launch {
                val text = resources.getString(notice.message)
                if (notice.isError) feedback.showFeedbackFailure(text)
                else feedback.showFeedbackResult(text)
            }
        }
    val backFocus = remember { FocusRequester() }
    val input = LocalInputModeManager.current
    var expansionFocused by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(backFocus) {
        if (input.inputMode == InputMode.Keyboard) backFocus.requestFocus()
    }
    LaunchedWhenInteractive(wide, expansionFocused) {
        if (!wide && expansionFocused) {
            expansionFocused = false
            backFocus.requestFocus()
        }
    }
    LaunchedEffect(expanded) { state.afterMove() }
    Surface(Modifier.fillMaxSize().testTag("conversation_full_code"), color = colors.surface) {
        Column {
            WorkspaceDetailTopBar(
                title = stringResource(R.string.conversation_code_full),
                modifier = Modifier.testTag("conversation_code_toolbar"),
                onBack = back,
                backModifier =
                    Modifier.focusRequester(backFocus).onFocusChanged {
                        if (it.isFocused) expansionFocused = false
                    },
                containerColor = colors.surface,
                actions = {
                    if (wide) {
                        CodeIconButton(
                            if (expanded) R.drawable.ic_fullscreen_exit
                            else R.drawable.ic_fullscreen,
                            if (expanded) R.string.conversation_code_collapse
                            else R.string.conversation_code_expand,
                            {
                                state.beforeMove()
                                expand()
                            },
                            Modifier.onFocusChanged { if (it.isFocused) expansionFocused = true },
                        )
                    }
                    CodeIconButton(
                        R.drawable.ic_content_copy,
                        R.string.conversation_code_copy,
                        copy,
                        Modifier.onFocusChanged { if (it.isFocused) expansionFocused = false },
                        enabled = source != null,
                    )
                },
            )
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (source != null) {
                    Box(
                        Modifier.fillMaxSize().verticalScroll(state.vertical),
                    ) {
                        val display = remember(source.text) { codeDisplayText(source.text) }
                        CodeText(
                            source.text,
                            source.language,
                            colors.surface,
                            Modifier.fillMaxWidth()
                                .horizontalScroll(state.horizontal)
                                .padding(16.dp),
                            state.vertical,
                            retainedField = state.fieldFor(display),
                            onFocus = { expansionFocused = false },
                        )
                    }
                } else {
                    FullCodeLoadingSkeleton()
                }
                WorkspaceFeedbackHost(
                    feedback,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp),
                )
            }
        }
    }
}

@Composable
private fun FullCodeLoadingSkeleton() {
    val visible = rememberPreparationSkeleton(preparing = true)
    if (!visible) return
    val interactive = LocalDestinationInteractive.current
    val loadingLabel = stringResource(R.string.conversation_code_loading)
    Column(
        Modifier.fillMaxSize()
            .padding(16.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = loadingLabel
                if (interactive) liveRegion = LiveRegionMode.Polite
            }
            .testTag("conversation_full_code_loading"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for (width in FullCodeSkeletonLineWidths) {
            ChatSkeletonBlock(Modifier.fillMaxWidth(width).height(14.dp))
        }
    }
}

private val FullCodeSkeletonLineWidths = listOf(0.42f, 0.86f, 0.72f, 0.92f, 0.58f, 0.78f)

@Composable
private fun CodeText(
    source: String,
    language: String?,
    background: Color,
    modifier: Modifier,
    vertical: ScrollState? = null,
    retainedField: TextFieldState? = null,
    enabled: Boolean = true,
    onFocus: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val display = remember(source) { codeDisplayText(source) }
    val field = retainedField ?: remember { TextFieldState(display, TextRange.Zero) }
    val highlighted =
        produceState<AnnotatedString?>(null, display, language, colors, background) {
            value =
                withContext(Dispatchers.Default) {
                    codeHighlight(display, language, colors, background)
                }
        }
    val syntax =
        remember(highlighted) {
            OutputTransformation {
                val styled = highlighted.value
                if (styled != null && styled.text.contentEquals(asCharSequence())) {
                    styled.spanStyles.forEach { addStyle(it.item, it.start, it.end) }
                }
            }
        }
    var measured by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(field, display) {
        val previous = field.text
        if (display.contentEquals(previous)) return@LaunchedEffect
        val appended = display.length > previous.length && display.startsWith(previous)
        val follow =
            vertical != null &&
                vertical.maxValue != Int.MAX_VALUE &&
                !vertical.canScrollForward &&
                field.selection.collapsed &&
                appended
        field.edit {
            if (appended) append(display, length, display.length) else replace(0, length, display)
            selection = originalSelection.coerceIn(0, length)
        }
        if (follow) {
            snapshotFlow { measured }.first { it == display }
            withFrameNanos {}
            if (field.selection.collapsed) vertical.scrollTo(vertical.maxValue)
        }
    }
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
        Box(modifier) {
            BasicTextField(
                state = field,
                outputTransformation = syntax,
                modifier =
                    Modifier.testTag("conversation_code_source")
                        .onFocusChanged { if (it.isFocused) onFocus() }
                        .updateFocusOutline(
                            MaterialTheme.shapes.extraSmall,
                            colors.onSurface,
                            keyboardOnly = true,
                        ),
                enabled = enabled,
                readOnly = true,
                textStyle =
                    MaterialTheme.typography.bodyMedium.copy(
                        color = colors.onSurface,
                        fontFamily = FontFamily.Monospace,
                        textDirection = TextDirection.Ltr,
                        textAlign = TextAlign.Start,
                    ),
                onTextLayout = { getResult ->
                    if (vertical != null) measured = getResult()?.layoutInput?.text?.text
                },
            )
        }
    }
}

@Composable
internal fun ConversationBlockHeader(
    label: String,
    @StringRes copyLabel: Int,
    onCopy: (() -> Unit)?,
    highlighted: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            label,
            Modifier.weight(1f),
            color = if (highlighted) colors.onSecondaryContainer else colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodySmall,
        )
        if (onCopy != null) CodeIconButton(R.drawable.ic_content_copy, copyLabel, onCopy)
    }
}

@Composable
private fun CodeIconButton(
    @DrawableRes icon: Int,
    @StringRes description: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    if (LocalDestinationInteractive.current) {
        IconButton(
            onClick,
            modifier.updateFocusOutline(
                CircleShape,
                MaterialTheme.colorScheme.onSurface,
                keyboardOnly = true,
            ),
            enabled = enabled,
        ) {
            Icon(painterResource(icon), stringResource(description), Modifier.size(24.dp))
        }
    } else {
        // Keep the same 48dp button slot and icon visual on passive pages without exposing actions.
        Box(modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                modifier = Modifier.size(24.dp),
                tint = LocalContentColor.current.copy(alpha = if (enabled) 1f else 0.38f),
            )
        }
    }
}

@Composable
private fun copyConversationCode(
    source: String,
    feedback: (CopyFeedbackNotice) -> Unit,
): () -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val copyJob = rememberConversationCopyJob()
    val currentFeedback by rememberUpdatedState(feedback)
    return {
        copyJob.launch(scope) {
            clipboard
                .copyPlainTextWithFeedback(
                    source,
                    R.string.conversation_code_copied,
                    R.string.conversation_code_copy_failed,
                )
                ?.let(currentFeedback)
        }
    }
}
