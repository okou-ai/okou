package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import android.content.ClipData
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
private const val IconGap = "$ReferenceStart\u2007\u2007"
private const val DividerGap = "\u202f\u202f"
private const val EndIsolate = '\u2069'
private const val Decoration = "reference-decoration"

internal class ReferenceMark(val type: String, val painter: Painter) {
    val prefix = IconGap + type.keepTogether() + DividerGap

    fun display(name: String): String {
        // Keep the initial name or path component with the type. Let the native line
        // breaker use spaces and slashes further along instead of splitting later words.
        val split = name.indexOfAny(charArrayOf(' ', '/'), startIndex = 1)
        val label =
            if (split < 0) name.keepTogether()
            else name.substring(0, split).keepTogether() + name.substring(split)
        return prefix + label + EndIsolate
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
        remember(type, icon) { ReferenceMark(type, icon) }
    }

internal fun Modifier.referenceIcons(
    marks: Collection<ReferenceMark>,
    separator: Color,
    scroll: ScrollState? = null,
    singleLine: Boolean = false,
    layout: () -> TextLayoutResult?,
): Modifier {
    if (marks.isEmpty()) return this
    return drawWithContent {
        drawContent()
        val result = layout() ?: return@drawWithContent
        val input = result.layoutInput
        val iconSize = input.style.fontSize.toPx() * 1.125f
        val offset = scroll?.value?.toFloat() ?: 0f
        val x =
            when {
                !singleLine -> 0f
                layoutDirection == LayoutDirection.Rtl -> size.width - result.size.width + offset
                else -> -offset
            }
        clipRect {
            translate(x, if (singleLine) 0f else -offset) {
                for (span in input.text.spanStyles) {
                    val mark =
                        marks.firstOrNull { input.text.text.startsWith(it.prefix, span.start) }
                            ?: continue
                    val icon = result.getBoundingBox(span.start + ReferenceStart.length)
                    val center = icon.center.y
                    translate(icon.left, center - iconSize / 2) {
                        with(mark.painter) {
                            draw(
                                Size(iconSize, iconSize),
                                colorFilter = ColorFilter.tint(span.item.color),
                            )
                        }
                    }
                    val divider = result.getBoundingBox(span.start + mark.prefix.length - 1).left
                    drawLine(
                        separator,
                        Offset(divider, center - iconSize * .4f),
                        Offset(divider, center + iconSize * .4f),
                        1.dp.toPx(),
                    )
                }
            }
        }
    }
}

@Composable
internal fun InlineUserText(
    run: List<HistoryBlock>,
    style: TextStyle,
    foreground: Color,
    forShare: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val marks = referenceMarks(run.mapNotNull { it.inlineReference?.kind })
    val emphasis =
        SpanStyle(
            color = colors.onSurface,
            background = colors.surface.copy(alpha = .65f),
            fontWeight = FontWeight.Medium,
        )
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
                        append(part.text)
                        continue
                    }
                    val start = length
                    val name = if (forShare) part.title.orEmpty() else part.referenceLabel()
                    val mark = marks.getValue(kind)
                    val display = mark.display(name)
                    append(display)
                    addStyle(emphasis, start, length)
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
    Text(
        visual,
        modifier =
            Modifier.semantics { text = AnnotatedString(readable) }
                .referenceIcons(marks.values, colors.outlineVariant) { layout },
        style = style,
        color = foreground,
        onTextLayout = { layout = it },
    )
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
