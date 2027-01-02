package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouRadius
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.takeOrElse
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

const val ConversationLinkAnnotation = "conversation-link"
const val ConversationTemplateVariableAnnotation = "conversation-template-variable"

sealed interface ConversationLink {
    data class Web(val url: HttpUrl, val hasParentTraversal: Boolean = false) : ConversationLink

    data class Mail(val uri: String) : ConversationLink

    data class Chat(val threadId: String, val anchor: MessageLinkAnchor?) : ConversationLink

    data class Workflow(val workflowId: String) : ConversationLink
}

data class MessageLinkAnchor(val id: String, val isRun: Boolean)

fun conversationLink(value: String): ConversationLink? =
    conversationLink(
        value,
        TrustedPlatformUrls.defaultWebOrigin,
        TrustedPlatformUrls.defaultApiOrigin,
    )

fun conversationLink(
    value: String,
    webOrigin: String,
    apiOrigin: String = TrustedPlatformUrls.defaultApiOrigin,
): ConversationLink? {
    if (value.startsWith("mailto:", ignoreCase = true)) {
        return parseMailtoUri(value)?.let { ConversationLink.Mail(it) }
    }
    val relative = TrustedPlatformUrls.isTrustedPlatformRelativePath(value)
    val parsed =
        TrustedPlatformUrls.parseHttpUrl(
            value,
            relativeBase =
                if (relative) {
                    webOrigin.toHttpUrlOrNull() ?: TrustedPlatformUrls.defaultWebOrigin.toHttpUrl()
                } else null,
        ) ?: return null
    val trusted =
        relative || TrustedPlatformUrls.isTrustedPlatformOrigin(parsed.url, webOrigin, apiOrigin)
    return conversationLink(parsed, trusted)
}

fun conversationLink(destination: PlatformUrlCandidate): ConversationLink? {
    val parsed =
        destination.parsed
            ?: return parseMailtoUri(destination.value)?.let { ConversationLink.Mail(it) }
    if (parsed.relative && !TrustedPlatformUrls.isTrustedPlatformRelativePath(destination.value))
        return null
    return conversationLink(parsed, destination.trustedOrigin)
}

private fun conversationLink(parsed: ParsedHttpUrl, trusted: Boolean): ConversationLink? {
    val url = parsed.url
    val threadId =
        chatThreadPath.matchEntire(parsed.rawPath)?.groupValues?.get(1)?.takeIf(::isChatId)
    if (trusted && threadId != null) {
        val fragment = url.fragment.orEmpty()
        val isRun = fragment.startsWith("run-")
        val anchor =
            fragment
                .takeIf { isRun || it.startsWith("event-") }
                ?.substringAfter('-')
                ?.takeIf { it.isNotEmpty() }
                ?.let { MessageLinkAnchor(it, isRun) }
        return ConversationLink.Chat(threadId.lowercase(Locale.ROOT), anchor)
    }
    return ConversationLink.Web(url, parsed.hasParentTraversal)
}

data class ConversationLinkActions(
    val open: (ConversationLink, String) -> Unit,
    val restoreKey: String?,
    val restored: () -> Unit,
    val canOpenTrigger: (ConversationLink) -> Boolean = { true },
    val isNativeMail: (ConversationLink) -> Boolean = { false },
    val canOpenNonMail: Boolean = true,
) {
    fun canOpen(link: ConversationLink): Boolean = canOpenNonMail || isNativeMail(link)
}

private const val ChatLinkIcon = "chat-link-icon"
// iOS sets content links in the `link` blue at the text weight, without an underline.
private val LinkStyle = SpanStyle()
private val NoOpTextLayout: (TextLayoutResult) -> Unit = {}

private fun Density.chatLinkPlaceholder() =
    Placeholder(20.dp.toSp(), 16.dp.toSp(), PlaceholderVerticalAlign.TextCenter)

internal fun AnnotatedString.hasWidthAffectingAnnotations(includeInteractive: Boolean): Boolean =
    hasStringAnnotations(ConversationColorAnnotation, 0, length) ||
        (includeInteractive &&
            (hasStringAnnotations(ConversationLinkAnnotation, 0, length) ||
                hasStringAnnotations(MarkdownFootnoteAnnotation, 0, length)))

// TextMeasurer does not apply TextLinkStyles or insert the decorations drawn by Text.
internal fun TextMeasurer.conversationTextWidth(
    text: AnnotatedString,
    style: TextStyle,
    constraints: Constraints,
    density: Density,
    actions: ConversationLinkActions?,
    layoutDirection: LayoutDirection = LayoutDirection.Ltr,
): Int {
    android.os.Trace.beginSection("benchWidthProbe")
    android.os.Trace.endSection()
    if (!text.hasWidthAffectingAnnotations(actions != null))
        return measure(
                text,
                style,
                softWrap = false,
                constraints = constraints,
                layoutDirection = layoutDirection,
                density = density,
            )
            .size
            .width
    val annotations = buildList {
        addAll(text.getStringAnnotations(ConversationColorAnnotation, 0, text.length))
        if (actions != null) {
            addAll(text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length))
            addAll(text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length))
        }
    }
    val ordered = if (annotations.size > 1) annotations.sortedBy { it.start } else annotations
    val placeholders = mutableListOf<AnnotatedString.Range<Placeholder>>()
    val sample = buildAnnotatedString {
        var start = 0
        fun appendUntil(end: Int) {
            append(text, start, end)
            start = end
        }
        fun icon(placeholder: Placeholder) {
            placeholders.add(AnnotatedString.Range(placeholder, length, length + 1))
            append('\u2060')
        }
        for (range in ordered) {
            when (range.tag) {
                ConversationColorAnnotation -> {
                    appendUntil(range.end)
                    icon(MarkdownSwatchPlaceholder)
                }
                ConversationLinkAnnotation -> {
                    val link = conversationLink(range.item) ?: continue
                    if (actions?.canOpen(link) != true) continue
                    appendUntil(range.start)
                    if (link is ConversationLink.Chat) icon(density.chatLinkPlaceholder())
                    val label = length
                    appendUntil(range.end)
                    addStyle(LinkStyle, label, length)
                }
                MarkdownFootnoteAnnotation ->
                    if (actions != null) {
                        appendUntil(range.start)
                        val label = length
                        appendUntil(range.end)
                        addStyle(LinkStyle, label, length)
                    }
            }
        }
        appendUntil(text.length)
    }
    return measure(
            sample,
            style,
            softWrap = false,
            placeholders = placeholders,
            constraints = constraints,
            layoutDirection = layoutDirection,
            density = density,
        )
        .size
        .width
}

@Composable
fun ConversationLinkText(
    text: AnnotatedString,
    style: TextStyle,
    key: String,
    actions: ConversationLinkActions?,
    modifier: Modifier = Modifier,
    alignment: TextAlign? = null,
    findPath: String? = null,
) {
    val formulas =
        remember(text) { text.getStringAnnotations(ConversationMathAnnotation, 0, text.length) }
    if (formulas.isEmpty()) {
        ConversationFormattedText(
            text,
            style,
            key,
            actions,
            findPath,
            modifier,
            alignment,
        )
        return
    }
    val ink = mathInk(style)
    val requests =
        remember(formulas, ink) {
            formulas.associateWith { MathRenderRequest(it.item, false, ink) }
        }
    val drawings = rememberMathRenderings(remember(requests) { requests.values.toSet() })
    val density = LocalDensity.current
    BoxWithConstraints(modifier, propagateMinConstraints = true) {
        val fontSizePx = mathTextSizePx(style)
        val maxWidthPx = constraints.maxWidth.coerceAtLeast(1).toFloat()
        val inline =
            remember(requests, drawings, fontSizePx, maxWidthPx, density) {
                buildMap {
                    for ((range, request) in requests) {
                        val drawing = drawings[request] ?: continue
                        put(range, inlineMathContent(drawing, fontSizePx, maxWidthPx, density))
                    }
                }
            }
        ConversationFormattedText(
            text,
            style,
            key,
            actions,
            findPath,
            alignment = alignment,
            math = inline,
        )
    }
}

@Composable
fun QuotedMathText(text: String, style: TextStyle) {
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

// Travels with the label when Compose slices a paragraph around a card or image.
const val MarkdownSourcePosition = "markdown-source-position"

data class InlineLink(
    val range: AnnotatedString.Range<String>,
    val link: ConversationLink,
    val focusKey: String,
)

fun AnnotatedString.inlineLinks(prefix: String): List<InlineLink> {
    val labels = getStringAnnotations(ConversationLinkAnnotation, 0, length)
    if (labels.isEmpty()) return emptyList()
    val positions =
        getStringAnnotations(MarkdownSourcePosition, 0, length).associate { it.start to it.item }
    return labels.mapIndexedNotNull { index, range ->
        val link = conversationLink(range.item) ?: return@mapIndexedNotNull null
        // Spaces around a linked image do not form a separate text control or preview page.
        if (
            link is ConversationLink.Web &&
                (range.start until range.end).all { text[it].isWhitespace() }
        )
            return@mapIndexedNotNull null
        val origin = positions[range.start] ?: index.toString()
        InlineLink(range, link, "$prefix/link/$origin")
    }
}

@Composable
private fun ConversationFormattedText(
    text: AnnotatedString,
    style: TextStyle,
    key: String,
    actions: ConversationLinkActions?,
    findPath: String?,
    modifier: Modifier = Modifier,
    alignment: TextAlign? = null,
    math: Map<AnnotatedString.Range<String>, InlineTextContent> = emptyMap(),
) {
    val parsedLinks =
        remember(text, key, actions != null) {
            if (actions == null) emptyList() else text.inlineLinks(key)
        }
    val links =
        if (actions?.canOpenNonMail == false) parsedLinks.filter { actions.canOpen(it.link) }
        else parsedLinks
    val navigation = if (actions != null) LocalMarkdownFootnotes.current else null
    val references =
        remember(text, navigation) {
            if (navigation == null) emptyList()
            else text.getStringAnnotations(MarkdownFootnoteAnnotation, 0, text.length)
        }
    val colors =
        remember(text) { text.getStringAnnotations(ConversationColorAnnotation, 0, text.length) }
    val colorScheme = MaterialTheme.colorScheme
    val styledText =
        remember(text, colorScheme.tertiaryContainer, colorScheme.onTertiaryContainer) {
            val marks = text.getStringAnnotations(ConversationMarkAnnotation, 0, text.length)
            val templateVariables =
                text.getStringAnnotations(ConversationTemplateVariableAnnotation, 0, text.length)
            if (marks.isEmpty() && templateVariables.isEmpty()) {
                text
            } else {
                buildAnnotatedString {
                    append(text)
                    val highlight = SpanStyle(background = colorScheme.tertiaryContainer)
                    for (range in marks) {
                        addStyle(highlight, range.start, range.end)
                    }
                    if (templateVariables.isNotEmpty()) {
                        val variableStyle =
                            highlight.copy(
                                color = colorScheme.onTertiaryContainer,
                                fontWeight = FontWeight.Medium,
                            )
                        for (range in templateVariables) {
                            addStyle(variableStyle, range.start, range.end)
                        }
                    }
                }
            }
        }
    if (links.isEmpty() && references.isEmpty() && colors.isEmpty() && math.isEmpty()) {
        val match = findPath?.let { LocalMarkdownFind.current?.decorate(it, styledText) }
        val shown = match?.text ?: styledText
        val inlineCodeRanges = rememberInlineCodeRanges(shown)
        val plainLayout =
            if (inlineCodeRanges.isNotEmpty()) {
                remember(shown) { mutableStateOf<TextLayoutResult?>(null) }
            } else {
                null
            }
        val baseModifier = modifier.then(match?.modifier ?: Modifier)
        val textModifier =
            if (plainLayout != null) {
                val codeFill = LocalOkouColors.current.tokens.gray200
                baseModifier.inlineCodeChips(inlineCodeRanges, style, codeFill) {
                    plainLayout.value
                }
            } else {
                baseModifier
            }
        val onTextLayout: (TextLayoutResult) -> Unit =
            if (plainLayout != null) {
                {
                    plainLayout.value = it
                    match?.onTextLayout?.invoke(it)
                }
            } else {
                match?.onTextLayout ?: NoOpTextLayout
            }
        Text(
            shown,
            textModifier,
            style = style,
            textAlign = alignment,
            onTextLayout = onTextLayout,
        )
        return
    }
    val onSurface = colorScheme.onSurface
    val linkColor = colorScheme.tertiary
    val focusFill = onSurface.copy(alpha = 0.16f)
    val focus =
        if (links.isNotEmpty() || references.isNotEmpty()) remember { FocusRequester() } else null
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val latestActions = rememberUpdatedState(actions)
    val mathRanges = remember(math.keys) { math.keys.sortedBy { it.start } }
    val rendered =
        remember(
            styledText,
            links,
            colors,
            mathRanges,
            onSurface,
            navigation,
            linkColor,
        ) {
            buildAnnotatedString {
                var start = 0
                var swatch = 0
                var formula = 0
                fun appendSegments(end: Int, insideLink: Boolean = false) {
                    fun appendSlice(from: Int, to: Int) {
                        if (from == to) return
                        append(styledText.subSequence(from, to))
                    }
                    while (start < end) {
                        val color =
                            colors.getOrNull(swatch)?.takeIf { !insideLink && it.end <= end }
                        val mathRange = mathRanges.getOrNull(formula)?.takeIf { it.end <= end }
                        if (mathRange != null && (color == null || mathRange.start < color.start)) {
                            appendSlice(start, mathRange.start)
                            val formulaStart = length
                            appendInlineContent(
                                mathInlineId(mathRange),
                                styledText.text.substring(mathRange.start, mathRange.end),
                            )
                            // The placeholder keeps the formula's alternative text. Preserve its
                            // exclusion range in the final coordinates after icons and swatches.
                            addStringAnnotation(
                                ConversationMathAnnotation,
                                mathRange.item,
                                formulaStart,
                                length,
                            )
                            start = mathRange.end
                            formula++
                        } else if (color != null) {
                            appendSlice(start, color.end)
                            appendInlineContent(color.item, "\u2060")
                            start = color.end
                            swatch++
                        } else break
                    }
                    appendSlice(start, end)
                    start = end
                }
                fun appendLink(
                    range: AnnotatedString.Range<String>,
                    link: ConversationLink?,
                    focusKey: String,
                ) {
                    appendSegments(range.start)
                    val chat = link is ConversationLink.Chat
                    withLink(
                        LinkAnnotation.Clickable(
                            when {
                                link == null -> focusKey
                                chat -> "chat"
                                else -> "web"
                            },
                            TextLinkStyles(
                                style = LinkStyle.copy(color = if (chat) onSurface else linkColor),
                                focusedStyle = SpanStyle(background = focusFill),
                            ),
                        ) {
                            if (latestInteractive && link == null) {
                                navigation?.selected = range.item.substringBeforeLast('/')
                            } else if (latestInteractive && link != null) {
                                latestActions.value
                                    ?.takeIf { it.canOpen(link) }
                                    ?.open(link, focusKey)
                            }
                        },
                    ) {
                        if (chat) appendInlineContent(ChatLinkIcon, "\u2060")
                        appendSegments(range.end, insideLink = true)
                    }
                }
                var referenceIndex = 0
                fun appendReferences(end: Int) {
                    while (
                        referenceIndex < references.size && references[referenceIndex].end <= end
                    ) {
                        val reference = references[referenceIndex++]
                        appendLink(reference, null, reference.item)
                    }
                }
                for ((range, link, focusKey) in links) {
                    appendReferences(range.start)
                    appendLink(range, link, focusKey)
                }
                appendReferences(styledText.length)
                appendSegments(styledText.length)
            }
        }
    val density = LocalDensity.current
    val swatchBorder =
        if (colors.isEmpty()) Color.Unspecified
        else style.color.takeOrElse { LocalContentColor.current }.copy(alpha = 0.6f)
    val icons =
        remember(density, onSurface, colors, swatchBorder, links) {
            buildMap {
                if (links.any { (_, link) -> link is ConversationLink.Chat }) {
                    put(
                        ChatLinkIcon,
                        InlineTextContent(density.chatLinkPlaceholder()) {
                            Icon(
                                painterResource(UiR.drawable.okou_ic_chat),
                                contentDescription = null,
                                modifier = Modifier.padding(end = 4.dp),
                                tint = onSurface,
                            )
                        },
                    )
                }
                for (hex in colors.map { it.item }.distinct()) {
                    put(hex, markdownColorSwatch(hex, swatchBorder))
                }
            }
        }
    val inlineContent =
        remember(icons, math) {
            if (math.isEmpty()) icons else icons + math.mapKeys { mathInlineId(it.key) }
        }
    val match = findPath?.let { LocalMarkdownFind.current?.decorate(it, rendered) }
    val shown = match?.text ?: rendered
    val inlineCodeRanges = rememberInlineCodeRanges(shown)
    val needsLayout =
        inlineCodeRanges.isNotEmpty() ||
            (focus != null && actions != null) ||
            (references.isNotEmpty() && navigation != null)
    val layout =
        if (needsLayout) {
            remember(shown) { mutableStateOf<TextLayoutResult?>(null) }
        } else {
            null
        }
    val baseModifier = modifier.then(match?.modifier ?: Modifier)
    val finalModifier =
        if (inlineCodeRanges.isNotEmpty() && layout != null) {
            val codeFill = LocalOkouColors.current.tokens.gray200
            baseModifier.inlineCodeChips(inlineCodeRanges, style, codeFill) { layout.value }
        } else {
            baseModifier
        }
    val onTextLayout: (TextLayoutResult) -> Unit =
        if (layout != null) {
            {
                layout.value = it
                match?.onTextLayout?.invoke(it)
            }
        } else {
            match?.onTextLayout ?: NoOpTextLayout
        }
    if (focus == null || actions == null) {
        Text(
            shown,
            finalModifier,
            style = style,
            textAlign = alignment,
            inlineContent = inlineContent,
            onTextLayout = onTextLayout,
        )
        return
    }
    val inputMode = LocalInputModeManager.current
    val focusManager = LocalFocusManager.current
    fun focusLink(index: Int) {
        // Text owns its link nodes. After a page is recreated, enter its focus group
        // and follow native tab order to the link that opened the destination.
        if (inputMode.inputMode == InputMode.Keyboard && focus.requestFocus()) {
            for (step in 0 until index) {
                if (!focusManager.moveFocus(FocusDirection.Next)) break
            }
        }
    }
    LaunchedWhenInteractive(actions.restoreKey, links) {
        val restore = actions.restoreKey ?: return@LaunchedWhenInteractive
        val index = links.indexOfFirst { it.focusKey == restore }
        if (index < 0) return@LaunchedWhenInteractive
        focusLink(index + references.count { it.start < links[index].range.start })
        actions.restored()
    }
    val returnModifier =
        if (references.isNotEmpty() && navigation != null) {
            val requester = remember { BringIntoViewRequester() }
            val target = navigation.returnTo
            if (target != null) {
                // Inline icons and swatches can shift the reference in the laid-out text.
                val measured = layout?.value
                LaunchedWhenInteractive(target, measured) {
                    if (measured == null) return@LaunchedWhenInteractive
                    val all = rendered.getLinkAnnotations(0, rendered.length)
                    val index = all.indexOfFirst {
                        (it.item as? LinkAnnotation.Clickable)?.tag == target
                    }
                    if (index < 0) return@LaunchedWhenInteractive
                    focusLink(index)
                    requester.bringIntoView(measured.getBoundingBox(all[index].start))
                    navigation.returnTo = null
                }
            }
            Modifier.bringIntoViewRequester(requester)
        } else Modifier
    Text(
        shown,
        finalModifier.then(returnModifier).preventLongPressLinkClick().conversationLinkFocus(
            focus,
            interactive,
            style,
            onSurface,
        ) {
            layout?.value
        },
        style = style,
        textAlign = alignment,
        inlineContent = inlineContent,
        onTextLayout = onTextLayout,
    )
}

// Compose's inline link consumes the down and treats even a held release as a click.
// Cancel only that release before it reaches the link. Prose drags stay with SelectionContainer.
private fun Modifier.preventLongPressLinkClick(): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            if (!down.isConsumed || down.type == PointerType.Mouse) return@awaitEachGesture
            val up = waitForUpOrCancellation(PointerEventPass.Initial) ?: return@awaitEachGesture
            if (up.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) {
                up.consume()
            }
        }
    }

fun Modifier.conversationLinkFocus(
    focus: FocusRequester,
    interactive: Boolean,
    style: TextStyle,
    onSurface: Color,
    layout: () -> TextLayoutResult?,
): Modifier {
    val focusFill = onSurface.copy(alpha = 0.16f)
    return this.focusRequester(focus)
        .focusProperties {
            canFocus = false
            if (!interactive) onEnter = { cancelFocusChange() }
        }
        .focusGroup()
        .drawWithCache {
            val measured = layout() ?: return@drawWithCache onDrawWithContent { drawContent() }
            val corner = CornerRadius(4.dp.toPx())
            val focusContentHeight = style.fontSize.toPx() + 4.dp.toPx()
            val focusInset = 2.dp.toPx()
            val focusStroke = Stroke(focusInset)
            // Compose reports the active link style on the measured text.
            val outlines = buildList {
                for (span in measured.layoutInput.text.spanStyles) {
                    if (span.item.background != focusFill) continue
                    measured.forEachVisualFragment(span.start, span.end) { _, bounds ->
                        add(bounds.limitHeight(focusContentHeight).inflate(focusInset))
                    }
                }
            }
            onDrawWithContent {
                drawContent()
                for (outline in outlines) {
                    drawRoundRect(
                        onSurface,
                        outline.topLeft,
                        outline.size,
                        corner,
                        style = focusStroke,
                    )
                }
            }
        }
}

private fun mathInlineId(range: AnnotatedString.Range<String>): String = "math/" + range.start

@Composable
private fun rememberInlineCodeRanges(text: AnnotatedString): List<AnnotatedString.Range<String>> =
    remember(text) {
        if (text.hasStringAnnotations(ConversationInlineCodeAnnotation, 0, text.length)) {
            text.getStringAnnotations(ConversationInlineCodeAnnotation, 0, text.length)
        } else {
            emptyList()
        }
    }

internal fun computeInlineCodeChipRects(
    measured: TextLayoutResult,
    ranges: List<AnnotatedString.Range<String>>,
    fontSizePx: Float,
): List<Rect> {
    if (ranges.isEmpty()) return emptyList()
    val length = measured.layoutInput.text.length
    val code = fontSizePx * 0.85f
    val padding = code * 0.3f
    val topOffset = code * 0.95f
    val height = code * 1.3f
    val spacesByLine = mutableMapOf<Int, List<Rect>>()
    return buildList {
        for (range in ranges) {
            val end = minOf(range.end, length)
            if (range.start >= end) continue
            measured.forEachVisualFragment(range.start, end) { line, bounds ->
                // Padding shares the surrounding whitespace. The visual neighbour can be far
                // from the code in the source, especially next to a change of direction.
                val spaces = spacesByLine.getOrPut(line) { measured.lineSpaces(line) }
                val before =
                    if (bounds.left <= measured.getLineLeft(line)) padding
                    else spaces.firstOrNull { it.right == bounds.left }?.width ?: 0f
                val after =
                    if (bounds.right >= measured.getLineRight(line)) padding
                    else spaces.firstOrNull { it.left == bounds.right }?.width ?: 0f
                val left = bounds.left - minOf(padding, before)
                val right = bounds.right + minOf(padding, after)
                val top = measured.getLineBaseline(line) - topOffset
                add(Rect(left, top, right, top + height))
            }
        }
    }
}

private fun TextLayoutResult.lineSpaces(line: Int): List<Rect> =
    (getLineStart(line) until getLineEnd(line, visibleEnd = true)).mapNotNull { offset ->
        if (layoutInput.text[offset].isWhitespace()) getBoundingBox(offset) else null
    }

/**
 * The web's inline code chip (`.wmde-markdown code`): `gray-200` behind each line of the span with
 * a 4dp corner. It reaches only the code's ascent and descent, never the line box, so wrapped lines
 * keep their spacing and neighbouring chips do not touch.
 */
internal fun Modifier.inlineCodeChips(
    ranges: List<AnnotatedString.Range<String>>,
    style: TextStyle,
    fill: Color,
    layout: () -> TextLayoutResult?,
): Modifier {
    if (ranges.isEmpty()) return this
    return drawWithCache {
        val measured = layout() ?: return@drawWithCache onDrawBehind {}
        val body = if (style.fontSize.isSpecified) style.fontSize.toPx() else 16.sp.toPx()
        val chips = computeInlineCodeChipRects(measured, ranges, body)
        if (chips.isEmpty()) return@drawWithCache onDrawBehind {}
        val corner = CornerRadius(OkouRadius.inline.toPx())
        onDrawBehind {
            for (chip in chips) {
                drawRoundRect(fill, chip.topLeft, chip.size, corner)
            }
        }
    }
}

private fun Rect.limitHeight(height: Float): Rect {
    val inset = (this.height - height).coerceAtLeast(0f) / 2
    return Rect(left, top + inset, right, bottom - inset)
}

private inline fun TextLayoutResult.forEachVisualFragment(
    start: Int,
    end: Int,
    draw: (line: Int, bounds: Rect) -> Unit,
) {
    val first = getLineForOffset(start)
    val last = getLineForOffset(end - 1)
    for (line in first..last) {
        val from = maxOf(start, getLineStart(line))
        val to = minOf(end, getLineEnd(line, visibleEnd = true))
        // A selection path ending at a soft wrap can include space on the following line.
        // Bidi reordering can put unrelated text between pieces of the same logical range.
        val boxes =
            (from until to)
                .mapNotNull { getBoundingBox(it).takeIf { box -> box.width > 0 } }
                .sortedBy { it.left }
        var fragment = boxes.firstOrNull() ?: continue
        var right = fragment.right
        for (index in 1 until boxes.size) {
            val box = boxes[index]
            if (box.left > right) {
                draw(line, fragment.copy(right = right))
                fragment = box
            }
            right = maxOf(right, box.right)
        }
        draw(line, fragment.copy(right = right))
    }
}
