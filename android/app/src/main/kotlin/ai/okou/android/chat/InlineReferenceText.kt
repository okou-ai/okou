package ai.okou.android.chat

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import android.content.ClipData
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.BreakIterator

internal enum class ReferenceKind(@StringRes val label: Int, @DrawableRes val icon: Int) {
    Chat(R.string.inline_reference_chat, UiR.drawable.okou_ic_chat_bubble),
    Project(R.string.inline_reference_project, UiR.drawable.okou_ic_folder),
    Computer(R.string.inline_reference_computer, UiR.drawable.okou_ic_computer),
    Artifact(R.string.inline_reference_artifact, UiR.drawable.okou_ic_description),
    Template(R.string.inline_reference_template, UiR.drawable.okou_ic_slideshow),
    File(R.string.inline_reference_file, UiR.drawable.okou_ic_description),
    Folder(R.string.inline_reference_folder, R.drawable.ic_folder_open),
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

// A break belongs before the whole reference. Figure spaces (GL) stay with the type.
// The direction mark anchors the icon on the LTR side of a mixed-direction boundary.
private const val ReferenceStart = "\u200b\u2066\u200e"
// A breakable thin space lets following prose wrap with its punctuation.
private const val ReferenceEnd = "\u2009\u2069"
private const val Decoration = "reference-decoration"

internal class ReferenceMark(val type: String, val painter: Painter, largeText: Boolean) {
    // At 16sp, three nonbreaking spaces measure about 12dp in Geist. Reserve
    // twice that for the icon. Use tighter slots when the text is enlarged.
    val dividerSlot = "\u00a0".repeat(if (largeText) 2 else 3)
    val iconSlot =
        if (largeText) "$ReferenceStart\u202f\u2007\u2007"
        else "$ReferenceStart$dividerSlot$dividerSlot"
    val prefix = iconSlot + type.keepTogether() + dividerSlot

    fun display(name: String): String {
        // Keep the initial name or path component with the type. Let the native line
        // breaker use spaces and slashes further along instead of splitting later words.
        val split = name.indexOfAny(charArrayOf(' ', '/'), startIndex = 1)
        val label =
            if (split < 0) name.keepTogether()
            else name.substring(0, split).keepTogether() + name.substring(split)
        return prefix + label + ReferenceEnd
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
internal fun referenceMarks(kinds: List<ReferenceKind>): Map<ReferenceKind, ReferenceMark> =
    kinds.distinct().associateWith { kind ->
        val type = stringResource(kind.label)
        val icon = painterResource(kind.icon)
        val largeText = LocalDensity.current.fontScale > 1.3f
        remember(type, icon, largeText) { ReferenceMark(type, icon, largeText) }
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

/**
 * The words as typed, with addresses that open, and the chats and projects they name opening what
 * they name (iOS `UserMessageInlineText`). Without [links] the text is only read.
 */
@Composable
internal fun InlineUserText(
    run: List<HistoryBlock>,
    style: TextStyle,
    foreground: Color,
    forShare: Boolean,
    key: String,
    links: ConversationLinkActions?,
) {
    val colors = MaterialTheme.colorScheme
    val marks = referenceMarks(run.mapNotNull { it.inlineReference?.kind })
    val emphasis = colors.referenceStyle
    val readable =
        remember(run, marks, forShare) {
            buildString {
                for (part in run) {
                    val kind = part.inlineReference?.kind
                    if (kind == null) append(part.text)
                    else {
                        append(marks.getValue(kind).type)
                        append(' ')
                        append(if (forShare) part.title else part.referenceLabel())
                    }
                }
            }
        }
    val visual =
        remember(run, marks, forShare, emphasis) {
            buildAnnotatedString {
                for (part in run) {
                    val kind = part.inlineReference?.kind
                    if (kind == null) {
                        appendTyped(part.text)
                        continue
                    }
                    val start = length
                    val name = if (forShare) part.title.orEmpty() else part.referenceLabel()
                    val mark = marks.getValue(kind)
                    val display = mark.display(name)
                    append(display)
                    addStyle(emphasis, start, length)
                    part.referencePath()?.let {
                        addStringAnnotation(ConversationLinkAnnotation, it, start, length)
                    }
                    addStringAnnotation(Decoration, "", start, start + mark.prefix.length)
                    var original = 0
                    for (i in mark.prefix.length until display.length) {
                        if (original < name.length && display[i] == name[original]) original++
                        else addStringAnnotation(Decoration, "", start + i, start + i + 1)
                    }
                }
            }
        }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    WithReferenceSelectionColors(marks.isNotEmpty()) {
        ConversationLinkText(
            visual,
            style.copy(color = foreground),
            key,
            links,
            Modifier.semantics { text = AnnotatedString(readable) }
                .referenceDecoration(marks.values, colors) { layout },
            chatIcon = false,
            onTextLayout = { layout = it },
        )
    }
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
