package ai.okou.android.chat

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.BreakIterator

// Keep the same 16/24sp paragraph metrics before, during and after inserting a reference.
val Typography.userMessageBody: TextStyle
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
fun Density.messageLineHeight(style: TextStyle): Dp =
    style.fontSize.toDp() * (style.lineHeight.value / style.fontSize.value)

enum class ReferenceKind(@StringRes val label: Int, @DrawableRes val icon: Int) {
    Chat(UiR.string.inline_reference_chat, UiR.drawable.okou_ic_chat_bubble),
    Project(UiR.string.inline_reference_project, UiR.drawable.okou_ic_folder),
    Computer(UiR.string.inline_reference_computer, UiR.drawable.okou_ic_computer),
    Artifact(UiR.string.inline_reference_artifact, UiR.drawable.okou_ic_description),
    Template(UiR.string.inline_reference_template, UiR.drawable.okou_ic_slideshow),
    File(UiR.string.inline_reference_file, UiR.drawable.okou_ic_description),
    Folder(UiR.string.inline_reference_folder, UiR.drawable.okou_ic_folder_open),
    Skill(UiR.string.inline_reference_skill, UiR.drawable.okou_ic_extension),
}

// Allow a break after preceding prose. At the start of a line it can create an empty first line.
const val ReferenceBreak = '\u200b'

// Figure spaces (GL) stay with the type.
// The direction mark anchors the icon on the LTR side of a mixed-direction boundary.
const val ReferenceStart = "\u2066\u200e"
const val ReferenceEnd = "\u2069"
// Separate following prose, but avoid wrapping a trailing thin space onto an empty line.
const val PaddedReferenceEnd = "\u2009$ReferenceEnd"
const val ReferenceDecorationTag = "reference-decoration"

class ReferenceMark(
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
fun referenceMarks(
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

val ColorScheme.referenceStyle: SpanStyle
    // The icon and divider already reserve their own spacing. Extra tracking on every
    // spacer can push a closing punctuation mark onto a line of its own at 200% scale.
    get() =
        SpanStyle(color = onPrimaryContainer, fontWeight = FontWeight.Medium, letterSpacing = 0.sp)

@Composable
fun WithReferenceSelectionColors(hasReferences: Boolean, content: @Composable () -> Unit) {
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
                    layoutInput.text.hasStringAnnotations(ReferenceDecorationTag, from, range.end)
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

fun Modifier.referenceDecoration(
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
