package ai.okou.android.chat

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import androidx.core.graphics.withTranslation
import kotlin.math.ceil

private const val MathFontScale = 1.12f
private const val MathAxisRatio = 0.25f
private const val GlyphBleedPx = 1f

internal val LocalBeforeRichContentResize = compositionLocalOf<(() -> Unit)?> { null }

internal fun AnnotatedString.Builder.appendMath(formula: MathFormula, render: Boolean = true) {
    val start = length
    append(formula.raw)
    if (render) {
        formula.source?.let { addStringAnnotation(ConversationMathAnnotation, it, start, length) }
    }
}

@Composable
internal fun mathInk(style: TextStyle): Int =
    style.color.takeOrElse { LocalContentColor.current }.toArgb()

@Composable
internal fun mathTextSizePx(style: TextStyle): Float {
    val fontSize = style.fontSize.takeIf { it.isSpecified } ?: LocalTextStyle.current.fontSize
    return with(LocalDensity.current) { (fontSize.takeIf { it.isSpecified } ?: 16.sp).toPx() }
}

@Composable
internal fun rememberMathRenderings(
    requests: Set<MathRenderRequest>,
): Map<MathRenderRequest, MathRenderOutput.Ready> {
    if (requests.isEmpty()) return emptyMap()
    val renderer = LocalConversationMathRenderer.current ?: return emptyMap()
    val beforeResize by rememberUpdatedState(LocalBeforeRichContentResize.current)
    val cached = remember(renderer, requests) { requests.associateWith(renderer::cached) }
    var ready by
        remember(renderer, requests) {
            mutableStateOf(
                cached
                    .mapNotNull { (request, result) ->
                        (result as? MathRenderOutput.Ready)?.let { request to it }
                    }
                    .toMap(),
            )
        }
    if (cached.values.any { it == null }) {
        LaunchedEffect(renderer, requests) {
            val resolved = buildMap {
                for ((request, result) in cached) {
                    if (result == null) {
                        val output = renderer.render(request)
                        if (output is MathRenderOutput.Ready) put(request, output)
                    }
                }
            }
            if (resolved.isNotEmpty()) {
                beforeResize?.invoke()
                ready = ready + resolved
            }
        }
    }
    return ready
}

@Composable
internal fun ConversationDisplayMath(
    formula: MathFormula,
    style: TextStyle,
    modifier: Modifier = Modifier,
    fenced: Boolean = false,
) {
    val request = formula.source?.let { MathRenderRequest(it, true, mathInk(style)) }
    val output = request?.let { rememberMathRenderings(setOf(it))[it] }
    if (output == null) {
        Text(
            formula.raw,
            modifier.testTag("conversation_math_fallback"),
            style = if (fenced) style.copy(fontFamily = FontFamily.Monospace) else style,
        )
        return
    }
    val fontSizePx = mathTextSizePx(style) * MathFontScale
    val density = LocalDensity.current
    val width = with(density) { ceil(output.metrics.widthEm * fontSizePx).toDp() }
    val height =
        with(density) {
            ceil(
                    (output.metrics.ascentEm + output.metrics.descentEm) * fontSizePx +
                        2 * GlyphBleedPx,
                )
                .toDp()
        }
    val paint = remember(output, fontSizePx) { output.painter(fontSizePx) }
    val scroll = rememberScrollState()
    val scrollable by remember(scroll) { derivedStateOf { scroll.maxValue > 0 } }
    // Mathematical notation reads and scrolls left-to-right even in RTL locales.
    Box(modifier.fillMaxWidth()) {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Box(
                Modifier.fillMaxWidth().horizontalScroll(scroll, enabled = scrollable),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(
                    Modifier.size(width, height).testTag("conversation_math_block").semantics {
                        contentDescription = formula.raw
                    },
                ) {
                    drawIntoCanvas { paint(it.nativeCanvas) }
                }
            }
        }
    }
}

internal data class InlineMathLayout(
    val fontSizePx: Float,
    val widthPx: Float,
    val heightPx: Float,
    val topPx: Float,
)

internal fun computeInlineMathLayout(
    metrics: MathDisplayMetrics,
    textSizePx: Float,
    maxWidthPx: Float,
): InlineMathLayout {
    val fontSize = minOf(textSizePx * MathFontScale, maxWidthPx / metrics.widthEm)
    val axis = textSizePx * MathAxisRatio
    val aboveCenter = metrics.ascentEm * fontSize - axis + GlyphBleedPx
    val belowCenter = metrics.descentEm * fontSize + axis + GlyphBleedPx
    val halfHeight = maxOf(aboveCenter, belowCenter, textSizePx / 2)
    return InlineMathLayout(
        fontSize,
        (ceil(metrics.widthEm * fontSize)).coerceAtMost(maxWidthPx),
        ceil(halfHeight * 2),
        halfHeight - aboveCenter,
    )
}

internal fun inlineMathContent(
    output: MathRenderOutput.Ready,
    textSizePx: Float,
    maxWidthPx: Float,
    density: Density,
): InlineTextContent {
    val layout = computeInlineMathLayout(output.metrics, textSizePx, maxWidthPx)
    val paint = output.painter(layout.fontSizePx)
    return InlineTextContent(
        with(density) {
            Placeholder(
                layout.widthPx.toSp(),
                layout.heightPx.toSp(),
                PlaceholderVerticalAlign.TextCenter,
            )
        },
    ) {
        Canvas(
            Modifier.size(
                    with(density) { layout.widthPx.toDp() },
                    with(density) { layout.heightPx.toDp() },
                )
                .testTag("conversation_math_inline"),
        ) {
            drawIntoCanvas { canvas ->
                canvas.nativeCanvas.withTranslation(y = layout.topPx) { paint(this) }
            }
        }
    }
}

@Composable
internal fun QuotedMathText(text: String, style: TextStyle) {
    val parts = remember(text) { splitQuotedMath(text) }
    Column {
        var index = 0
        while (index < parts.size) {
            val start = index
            val display = parts[start] as? QuotedMathPart.Formula
            if (display?.displayMode == true) {
                ConversationDisplayMath(display.formula, style)
                index++
                continue
            }
            while (
                index < parts.size && (parts[index] as? QuotedMathPart.Formula)?.displayMode != true
            ) {
                index++
            }
            val end = index
            val prose =
                remember(parts, start, end) {
                    buildAnnotatedString {
                        for (part in parts.subList(start, end)) {
                            when (part) {
                                is QuotedMathPart.Text -> append(part.value)
                                is QuotedMathPart.Formula -> appendMath(part.formula)
                            }
                        }
                    }
                }
            ConversationLinkText(prose, style, "quote/$start", actions = null)
        }
    }
}
