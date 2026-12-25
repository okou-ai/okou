package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import android.content.ClipData
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.BreakIterator

// Keep the same 16/24sp paragraph metrics before, during and after inserting a reference.
internal val Typography.userMessageBody: TextStyle
    get() =
        bodyLarge.copy(
            fontSize = 16.sp,
            lineHeight = 24.sp,
            lineHeightStyle =
                LineHeightStyle(
                    alignment = LineHeightStyle.Alignment.Center,
                    trim = LineHeightStyle.Trim.None,
                ),
        )

// With nonlinear font scaling Compose preserves the line-to-font ratio. Converting the
// line height independently can fit an extra, partially clipped row at 200%.
internal fun Density.messageLineHeight(style: TextStyle) =
    style.fontSize.toDp() * (style.lineHeight.value / style.fontSize.value)

internal enum class ReferenceKind(@StringRes val label: Int, @DrawableRes val icon: Int) {
    Chat(R.string.inline_reference_chat, UiR.drawable.okou_ic_chat_bubble),
    Project(R.string.inline_reference_project, UiR.drawable.okou_ic_folder),
    Computer(R.string.inline_reference_computer, UiR.drawable.okou_ic_computer),
    Artifact(R.string.inline_reference_artifact, UiR.drawable.okou_ic_description),
    Template(R.string.inline_reference_template, UiR.drawable.okou_ic_slideshow),
    File(R.string.inline_reference_file, UiR.drawable.okou_ic_description),
    Folder(R.string.inline_reference_folder, UiR.drawable.okou_ic_folder_open),
    Skill(R.string.inline_reference_skill, R.drawable.ic_extension),
}

private val HistoryInlineReference.kind: ReferenceKind
    get() =
        when (this) {
            is HistoryInlineReference.Chat -> ReferenceKind.Chat
            is HistoryInlineReference.Project -> ReferenceKind.Project
            is HistoryInlineReference.Computer -> ReferenceKind.Computer
            is HistoryInlineReference.Artifact -> ReferenceKind.Artifact
            is HistoryInlineReference.Template -> ReferenceKind.Template
            is HistoryInlineReference.WorkspaceFile ->
                if (directory) ReferenceKind.Folder else ReferenceKind.File
            is HistoryInlineReference.Skill -> ReferenceKind.Skill
        }

// Allow a break after preceding prose. At the start of a line it can create an empty first line.
internal const val ReferenceBreak = '\u200b'

// Figure spaces (GL) stay with the type.
// The direction mark anchors the icon on the LTR side of a mixed-direction boundary.
private const val ReferenceStart = "\u2066\u200e"
private const val ReferenceEnd = "\u2069"
// Separate following prose, but avoid wrapping a trailing thin space onto an empty line.
private const val PaddedReferenceEnd = "\u2009$ReferenceEnd"
private const val Decoration = "reference-decoration"

internal class ReferenceMark(
    val type: String,
    val painter: Painter,
    largeText: Boolean,
    private val fitsLine: ((String) -> Boolean)?,
) {
    // At 16sp, three nonbreaking spaces measure about 12dp in Geist. Reserve
    // twice that for the icon. Use tighter slots when the text is enlarged.
    val dividerSlot = "\u00a0".repeat(if (largeText) 2 else 3)
    val iconSlot =
        if (largeText) "$ReferenceStart\u202f\u2007\u2007"
        else "$ReferenceStart$dividerSlot$dividerSlot"
    val prefix = iconSlot + type.keepTogether() + dividerSlot

    fun display(name: String, end: String = PaddedReferenceEnd): String {
        // A multiword template can move to the next line as a unit. For a longer
        // title, keep only the initial component with the type and wrap naturally.
        val split = name.indexOfAny(charArrayOf(' ', '/'), startIndex = 1)
        val label =
            if (split < 0 || fitsLine?.invoke(prefix + name + end) == true) name.keepTogether()
            else name.substring(0, split).keepTogether() + name.substring(split)
        return prefix + label + end
    }
}

private fun String.keepTogether(): String {
    val breaks = BreakIterator.getLineInstance()
    breaks.setText(this)
    var end = breaks.next()
    if (end == length || end == BreakIterator.DONE) return this
    return buildString {
        var start = 0
        while (end != BreakIterator.DONE) {
            append(this@keepTogether, start, end)
            if (end < this@keepTogether.length) append('\u2060')
            start = end
            end = breaks.next()
        }
    }
}

@Composable
internal fun referenceMarks(
    kinds: List<ReferenceKind>,
    style: TextStyle,
    lineWidth: () -> Int,
): Map<ReferenceKind, ReferenceMark> =
    kinds.distinct().associateWith { kind ->
        val type = stringResource(kind.label)
        val icon = painterResource(kind.icon)
        val largeText = LocalDensity.current.fontScale > 1.3f
        val fits = if (kind == ReferenceKind.Template) templateLineFit(style, lineWidth()) else null
        remember(type, icon, largeText, fits) { ReferenceMark(type, icon, largeText, fits) }
    }

@Composable
private fun templateLineFit(style: TextStyle, width: Int): (String) -> Boolean {
    val measurer = rememberTextMeasurer()
    val labelStyle = style.merge(MaterialTheme.colorScheme.referenceStyle)
    return remember(measurer, labelStyle, width) {
        { label ->
            width > 0 &&
                !measurer
                    .measure(
                        label,
                        style = labelStyle,
                        maxLines = 1,
                        constraints = Constraints(maxWidth = width),
                    )
                    .hasVisualOverflow
        }
    }
}

internal val ColorScheme.referenceStyle: SpanStyle
    // The icon and divider already reserve their own spacing. Extra tracking on every
    // spacer can push a closing punctuation mark onto a line of its own at 200% scale.
    get() =
        SpanStyle(color = onPrimaryContainer, fontWeight = FontWeight.Medium, letterSpacing = 0.sp)

@Composable
internal fun WithReferenceSelectionColors(hasReferences: Boolean, content: @Composable () -> Unit) {
    val native = LocalTextSelectionColors.current
    // The default selection over PrimaryContainer drops text contrast below 4.5:1.
    val selection =
        if (hasReferences) {
            val alpha = if (LocalOkouDarkMode.current) .20f else .30f
            TextSelectionColors(native.handleColor, native.backgroundColor.copy(alpha = alpha))
        } else native
    CompositionLocalProvider(LocalTextSelectionColors provides selection, content = content)
}

// Selection paths can fill the rest of a line at a soft break. Use the occupied width of
// each line in the isolated label, including RTL runs, and leave the line spacing clear.
private fun TextLayoutResult.referenceBounds(
    range: TextRange,
    height: Float,
    lineGap: Float,
): List<Rect> {
    val boxes = multiParagraph.fillBoundingBoxes(range, FloatArray(range.length * 4), 0)
    return buildList {
        for (line in getLineForOffset(range.start)..getLineForOffset(range.end - 1)) {
            val from = maxOf(range.start, getLineStart(line))
            // A message's trailing thin space can wrap alone before the next word.
            if (
                from == range.end - 1 &&
                    layoutInput.text.hasStringAnnotations(Decoration, from, range.end)
            )
                break
            val to = minOf(range.end, getLineEnd(line, visibleEnd = true))
            var left = Float.POSITIVE_INFINITY
            var right = Float.NEGATIVE_INFINITY
            for (offset in from until to) {
                val i = (offset - range.start) * 4
                if (boxes[i] >= boxes[i + 2]) continue
                left = minOf(left, boxes[i])
                right = maxOf(right, boxes[i + 2])
            }
            if (left >= right) continue
            val top = getLineTop(line)
            val bottom = getLineBottom(line)
            val inset = ((bottom - top - height) / 2).coerceAtLeast(lineGap / 2)
            add(Rect(left, top + inset, right, bottom - inset))
        }
    }
}

private fun TextLayoutResult.slotCenter(start: Int, end: Int): Offset {
    val first = getBoundingBox(start)
    val last = getBoundingBox(end - 1)
    return Offset((first.left + last.right) / 2, first.center.y)
}

private class ReferenceDecoration(
    val painter: Painter,
    val lines: List<Rect>,
    val iconCenter: Offset,
    val dividerCenter: Offset,
)

internal fun Modifier.referenceDecoration(
    marks: Collection<ReferenceMark>,
    colors: ColorScheme,
    scroll: ScrollState? = null,
    singleLine: Boolean = false,
    layout: () -> TextLayoutResult?,
): Modifier {
    if (marks.isEmpty()) return this
    return drawWithCache {
        val result = layout() ?: return@drawWithCache onDrawBehind {}
        val input = result.layoutInput
        val em = input.style.fontSize.toPx()
        val iconSize = em * 1.125f
        val fillHeight = em * (21f / 16f)
        val corner = CornerRadius(4.dp.toPx())
        val tint = ColorFilter.tint(colors.onPrimaryContainer)
        val fill = colors.primaryContainer
        val separator = colors.primary.copy(alpha = .32f)
        val decorations =
            input.text.spanStyles.mapNotNull { span ->
                val mark =
                    marks.firstOrNull { input.text.text.startsWith(it.prefix, span.start) }
                        ?: return@mapNotNull null
                val start = span.start + ReferenceStart.length
                val nameStart = span.start + mark.prefix.length
                ReferenceDecoration(
                    mark.painter,
                    result.referenceBounds(TextRange(start, span.end - 1), fillHeight, 3.dp.toPx()),
                    result.slotCenter(start, span.start + mark.iconSlot.length),
                    result.slotCenter(nameStart - mark.dividerSlot.length, nameStart),
                )
            }
        // Scroll and selection change independently of the measured text. Keep native
        // selection, cursor and glyphs above the fill, including in the editable field.
        onDrawBehind {
            val offset = scroll?.value?.toFloat() ?: 0f
            val x =
                when {
                    !singleLine -> 0f
                    layoutDirection == LayoutDirection.Rtl ->
                        size.width - result.size.width + offset
                    else -> -offset
                }
            clipRect {
                translate(x, if (singleLine) 0f else -offset) {
                    for (item in decorations) {
                        for (line in item.lines) {
                            drawRoundRect(fill, line.topLeft, line.size, corner)
                        }
                        translate(
                            item.iconCenter.x - iconSize / 2,
                            item.iconCenter.y - iconSize / 2,
                        ) {
                            with(item.painter) {
                                draw(Size(iconSize, iconSize), colorFilter = tint)
                            }
                        }
                        val divider = item.dividerCenter
                        drawLine(
                            separator,
                            Offset(divider.x, divider.y - em * .4f),
                            Offset(divider.x, divider.y + em * .4f),
                            1.dp.toPx(),
                        )
                    }
                }
            }
        }
    }
}

/** The visible text and its readable counterpart share the same per-occurrence actions. */
@Composable
internal fun InlineUserText(
    run: List<HistoryBlock>,
    style: TextStyle,
    foreground: Color,
    forShare: Boolean,
    navigation: UserMessageLinks?,
    runStart: Int,
) {
    val colors = MaterialTheme.colorScheme
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val marks =
        referenceMarks(run.mapNotNull { it.inlineReference?.kind }, style) {
            layout?.layoutInput?.constraints?.maxWidth ?: 0
        }
    val interactive = LocalDestinationInteractive.current
    val targets = run.indices.map { navigation?.get(runStart + it).orEmpty() }
    val hasUrls = targets.any { group -> group.any { it is UserMessageLink.Url } }
    val active by rememberUpdatedState(navigation.takeIf { interactive })
    val currentTargets by rememberUpdatedState(targets)
    val (visual, readable) =
        remember(run, marks, forShare, colors, foreground, targets) {
            val readable = AnnotatedString.Builder()
            val focus = SpanStyle(background = colors.onSurface.copy(alpha = .16f))
            val urlFocus = focus.copy(color = foreground)
            val prose = SpanStyle(color = foreground)
            val visual = buildAnnotatedString {
                val lastContent = run.indexOfLast {
                    it.inlineReference != null || it.text.isNotBlank()
                }
                for ((index, part) in run.withIndex()) {
                    val referenceEnd = if (index < lastContent) PaddedReferenceEnd else ReferenceEnd
                    val kind = part.inlineReference?.kind
                    val decorationStart = length
                    if (kind != null && length > 0 && !run[index - 1].text.endsWith('\n'))
                        append(ReferenceBreak)
                    val start = length
                    val spokenStart = readable.length
                    val links = targets[index]
                    if (kind == null) {
                        append(part.text)
                        readable.append(part.text)
                    } else {
                        val name = if (forShare) part.title.orEmpty() else part.referenceLabel()
                        val mark = marks.getValue(kind)
                        readable.append(mark.type)
                        readable.append(' ')
                        readable.append(name)
                        val display = mark.display(name, referenceEnd)
                        append(display)
                        addStyle(colors.referenceStyle, start, length)
                        addStringAnnotation(
                            Decoration,
                            "",
                            decorationStart,
                            start + mark.prefix.length,
                        )
                        var original = 0
                        for (i in mark.prefix.length until display.length) {
                            if (original < name.length && display[i] == name[original]) original++
                            else addStringAnnotation(Decoration, "", start + i, start + i + 1)
                        }
                    }
                    // Keep the annotated string stable during selection. Compose clears the
                    // selection if it changes. Only URLs inherit the paragraph's dynamic ink.
                    var plainStart = start
                    for (target in links) {
                        val annotation =
                            LinkAnnotation.Clickable(
                                target.key,
                                TextLinkStyles(
                                    focusedStyle =
                                        if (target is UserMessageLink.Url) urlFocus else focus,
                                ),
                            ) {
                                if (target in currentTargets.getOrNull(index).orEmpty())
                                    active?.open(target)
                            }
                        when (target) {
                            is UserMessageLink.Reference -> {
                                addLink(
                                    annotation,
                                    start + ReferenceStart.length,
                                    length - referenceEnd.length,
                                )
                                readable.addLink(annotation, spokenStart, readable.length)
                            }
                            is UserMessageLink.Url -> {
                                if (plainStart < start + target.start)
                                    addStyle(prose, plainStart, start + target.start)
                                plainStart = start + target.end
                                addLink(annotation, start + target.start, start + target.end)
                                readable.addLink(
                                    annotation,
                                    spokenStart + target.start,
                                    spokenStart + target.end,
                                )
                            }
                        }
                    }
                    if (hasUrls && kind == null && plainStart < length)
                        addStyle(prose, plainStart, length)
                }
            }
            visual to readable.toAnnotatedString()
        }
    val modifier =
        Modifier.semantics { text = readable }.referenceDecoration(marks.values, colors) { layout }
    WithReferenceSelectionColors(marks.isNotEmpty() || hasUrls) {
        if (navigation == null || targets.all { it.isEmpty() }) {
            Text(
                visual,
                modifier,
                style = style,
                color = foreground,
                onTextLayout = { layout = it },
            )
            return@WithReferenceSelectionColors
        }
        val focus = remember { FocusRequester() }
        val input = LocalInputModeManager.current
        val manager = LocalFocusManager.current
        val restore = navigation.actions.links.restoreKey
        if (restore != null) {
            LaunchedWhenInteractive(restore, targets) {
                val index = targets.flatten().indexOfFirst { it.key == restore }
                if (index < 0) return@LaunchedWhenInteractive
                if (input.inputMode == InputMode.Keyboard && focus.requestFocus()) {
                    for (step in 0 until index) {
                        if (!manager.moveFocus(FocusDirection.Next)) break
                    }
                }
                navigation.actions.links.restored()
            }
        }
        // Compose's link children consume down before SelectionContainer can start a
        // long press. Keep native keyboard targets and TalkBack's readable links.
        val touch = input.inputMode == InputMode.Touch
        val selectable =
            if (touch)
                remember(visual) {
                    visual.flatMapAnnotations {
                        if (it.item is LinkAnnotation) emptyList() else listOf(it)
                    }
                }
            else visual
        val interaction =
            if (touch) modifier.userLinkTaps(visual) { layout }
            else
                modifier.conversationLinkFocus(focus, interactive, style, colors.onSurface) {
                    layout
                }
        // An expanded link hit box can cover a word on the previous or following line.
        val config = LocalViewConfiguration.current
        val inlineConfig =
            remember(config) {
                object : ViewConfiguration by config {
                    override val minimumTouchTargetSize = DpSize.Zero
                }
            }
        CompositionLocalProvider(LocalViewConfiguration provides inlineConfig) {
            Text(
                selectable,
                interaction,
                style = style,
                color = if (hasUrls && !navigation.selecting) colors.tertiary else foreground,
                onTextLayout = { layout = it },
            )
        }
    }
}

private fun Modifier.userLinkTaps(visual: AnnotatedString, layout: () -> TextLayoutResult?) =
    pointerInput(visual) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val measured = layout() ?: return@awaitEachGesture
            val link = measured.linkAt(visual, down.position) ?: return@awaitEachGesture
            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
            if (
                up.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis &&
                    (up.position - down.position).getDistance() <= viewConfiguration.touchSlop &&
                    measured.linkAt(visual, up.position) == link
            ) {
                up.consume()
                link.linkInteractionListener?.onClick(link)
            }
        }
    }

// The nearest caret may be on either side of a glyph, or in whitespace after a wrap.
private fun TextLayoutResult.linkAt(visual: AnnotatedString, position: Offset): LinkAnnotation? {
    val caret = getOffsetForPosition(position)
    for (offset in caret - 1..caret) {
        if (offset in visual.indices && position in getBoundingBox(offset)) {
            return visual.getLinkAnnotations(offset, offset + 1).firstOrNull()?.item
        }
    }
    return null
}

// Copy uses the selected subsequences, including partial selections across quotes. Only
// annotations we added can remove characters. Literal spaces and controls in user text survive.
@Composable
internal fun rememberUserClipboard(selection: SelectionState): Clipboard {
    val clipboard = LocalClipboard.current
    return remember(clipboard, selection) {
        object : Clipboard by clipboard {
            override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                val selected = selection.selectedTexts
                if (selected.none { it.hasStringAnnotations(Decoration, 0, it.length) }) {
                    clipboard.setClipEntry(clipEntry)
                    return
                }
                val plain = selected.joinToString("\n") { it.withoutReferenceDecorations() }
                clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", plain)))
            }
        }
    }
}

internal fun AnnotatedString.withoutReferenceDecorations(): String {
    val marks = getStringAnnotations(Decoration, 0, length)
    if (marks.isEmpty()) return text
    return buildString {
        var cursor = 0
        for (mark in marks) {
            append(text, cursor, mark.start)
            cursor = mark.end
        }
        append(text, cursor, this@withoutReferenceDecorations.length)
    }
}
