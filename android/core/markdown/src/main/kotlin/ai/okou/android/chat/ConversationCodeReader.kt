package ai.okou.android.chat

import ai.okou.android.CopyFeedbackNotice
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.WorkspaceFeedbackHost
import ai.okou.android.copyPlainTextWithFeedback
import ai.okou.android.core.markdown.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.showFeedbackFailure
import ai.okou.android.showFeedbackResult
import ai.okou.android.state.rememberMermaidSourceExpansion
import ai.okou.android.updateFocusOutline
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ConversationCodeReturn(
    val target: ConversationCodeTarget,
    val previewOffsetPx: Int,
)

data class ConversationCodeActions(
    val open: ((ConversationCodeTarget, previewOffsetPx: Int) -> Unit)?,
    val returning: ConversationCodeReturn?,
    val restored: (ConversationCodeReturn) -> Unit,
    val feedback: (CopyFeedbackNotice) -> Unit,
    val mermaid: ConversationMermaidRenderer? = null,
    val beforeDiagramResize: () -> Unit = {},
)

data class ConversationCodeBody(
    val reader: ConversationCodeActions,
    val messageId: String,
    val index: Int,
    val restoreReply: () -> Unit,
)

@Composable
fun ConversationCodeCard(
    source: ConversationCodeSource,
    body: ConversationCodeBody?,
    path: String,
    modifier: Modifier = Modifier,
    mermaidPreview: MermaidPreviewActions? = null,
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
    val inputMode = LocalInputModeManager.current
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
    val diagramRestore = mermaidPreview?.takeIf {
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
            if (focus.restoreFocusIfKeyboard(inputMode)) reader.restored(returning)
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
            ConversationBlockHeader(language, UiR.string.conversation_code_copy, copy)
            if (diagram != null) {
                ConversationMermaidPreview(
                    diagram,
                    checkNotNull(renderer),
                    checkNotNull(request),
                    checkNotNull(target),
                    mermaidPreview,
                )
                val label =
                    if (sourceExpanded) R.string.conversation_mermaid_hide_source
                    else R.string.conversation_mermaid_show_source
                HorizontalDivider(color = colors.outlineVariant)
                DisableSelection {
                    Box(
                        Modifier.fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .padding(start = 12.dp, end = 4.dp),
                        contentAlignment = Alignment.CenterEnd,
                    ) {
                        OkouActionButton(
                            label = stringResource(label),
                            onClick = {
                                if (!latestInteractive) return@OkouActionButton
                                beforeResize?.invoke()
                                animateSource = true
                                sourceExpansion?.value = !sourceExpanded
                            },
                            modifier =
                                Modifier.focusProperties { if (!interactive) canFocus = false },
                            treatment = OkouActionTreatment.Text,
                        )
                    }
                }
            }
            val retainSource = { if (diagram == null) sourceExpansion?.value = true }
            Column(
                // Start measuring the animation with the diagram's source padding. Even
                // snap() otherwise reuses the unpadded loading height for one frame.
                Modifier.okouAnimateContentSize(
                    enabled = diagram != null,
                    animationSpec = if (animateSource) OkouMotion.transition() else snap(),
                ),
            ) {
                if (result != null && diagram == null) {
                    DisableSelection {
                        Text(
                            stringResource(R.string.conversation_mermaid_unavailable),
                            Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp).semantics {
                                liveRegion = LiveRegionMode.Polite
                            },
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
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
                            .pagerAwareHorizontalScroll(horizontal),
                        enabled = interactive,
                        onFocus = retainSource,
                        findPath = path,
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
    DisableSelection {
        BoxWithConstraints(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
        ) {
            val measure = rememberTextMeasurer()
            val density = LocalDensity.current
            val layout = LocalLayoutDirection.current
            val buttonPadding = ButtonDefaults.TextButtonContentPadding
            val countWidth =
                with(density) { measure.measure(count, type.bodySmall).size.width.toDp() }
            val actionWidth =
                with(density) { measure.measure(action, type.labelLarge).size.width.toDp() } +
                    buttonPadding.calculateLeftPadding(layout) +
                    buttonPadding.calculateRightPadding(layout)
            val label: @Composable () -> Unit = {
                Text(count, style = type.bodySmall, color = colors.onSurfaceVariant)
            }
            val interactive = LocalDestinationInteractive.current
            val button: @Composable () -> Unit = {
                OkouActionButton(
                    label = action,
                    onClick = open,
                    modifier =
                        Modifier.focusRequester(focus)
                            .focusProperties { if (!interactive) canFocus = false }
                            .onFocusChanged { if (it.isFocused) onFocus() },
                    treatment = OkouActionTreatment.Text,
                )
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
}

class FullCodePageState(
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
fun rememberFullCodePageState(source: ConversationCodeSource? = null): FullCodePageState {
    val vertical = rememberScrollState()
    val horizontal = rememberScrollState()
    return remember(vertical, horizontal) {
        val initialField = source?.let { TextFieldState(codeDisplayText(it.text), TextRange.Zero) }
        FullCodePageState(vertical, horizontal, initialField)
    }
}

@Composable
fun FullCodePage(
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
                            if (expanded) UiR.drawable.okou_ic_fullscreen_exit
                            else UiR.drawable.okou_ic_fullscreen,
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
                        UiR.drawable.okou_ic_content_copy,
                        UiR.string.conversation_code_copy,
                        copy,
                        Modifier.onFocusChanged { if (it.isFocused) expansionFocused = false },
                        enabled = source != null,
                    )
                },
            )
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (source != null) {
                    Box(Modifier.fillMaxSize().verticalScroll(state.vertical)) {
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
            OkouSkeletonBlock(Modifier.fillMaxWidth(width).height(14.dp))
        }
    }
}

private val FullCodeSkeletonLineWidths = listOf(0.42f, 0.86f, 0.72f, 0.92f, 0.58f, 0.78f)

data class HighlightedCode(
    val language: String?,
    val colors: ColorScheme,
    val background: Color,
    val text: AnnotatedString,
) {
    fun matches(
        language: String?,
        colors: ColorScheme,
        background: Color,
        content: CharSequence,
    ): Boolean =
        this.language == language &&
            this.colors == colors &&
            this.background == background &&
            text.text.contentEquals(content)
}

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
    findPath: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val display = remember(source) { codeDisplayText(source) }
    val field = retainedField ?: remember { TextFieldState(display, TextRange.Zero) }
    val highlighted =
        produceState<HighlightedCode?>(null, display, language, colors, background) {
            value =
                HighlightedCode(
                    language = language,
                    colors = colors,
                    background = background,
                    text =
                        withContext(Dispatchers.Default) {
                            codeHighlight(display, language, colors, background)
                        },
                )
        }
    val match =
        if (findPath != null) {
            LocalMarkdownFind.current?.decorate(
                findPath,
                remember(display) { AnnotatedString(display) },
            )
        } else null
    val foundText = match?.text
    val syntax =
        remember(highlighted, language, colors, background, foundText) {
            OutputTransformation {
                val styled = highlighted.value
                if (
                    styled != null && styled.matches(language, colors, background, asCharSequence())
                ) {
                    styled.text.spanStyles.forEach { addStyle(it.item, it.start, it.end) }
                }
                if (foundText != null && foundText.text.contentEquals(asCharSequence())) {
                    foundText.spanStyles.forEach { addStyle(it.item, it.start, it.end) }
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
                        .then(match?.modifier ?: Modifier)
                        .onFocusChanged { if (it.isFocused) onFocus() }
                        .updateFocusOutline(
                            MaterialTheme.shapes.extraSmall,
                            colors.onSurface,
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
                    if (match != null) getResult()?.let(match.onTextLayout)
                },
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
                    UiR.string.conversation_code_copied,
                    UiR.string.conversation_code_copy_failed,
                )
                ?.let(currentFeedback)
        }
    }
}
