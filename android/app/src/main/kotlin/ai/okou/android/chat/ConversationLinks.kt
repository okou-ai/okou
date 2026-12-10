package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.R
import ai.okou.android.artifacts.messageArtifactLink
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal const val ConversationLinkAnnotation = "conversation-link"

internal sealed interface ConversationLink {
    data class Web(val url: HttpUrl, val hasParentTraversal: Boolean = false) : ConversationLink

    data class Chat(val threadId: String, val anchor: MessageLinkAnchor?) : ConversationLink

    data class Workflow(val workflowId: String) : ConversationLink
}

internal data class MessageLinkAnchor(val id: String, val isRun: Boolean)

internal data class ConversationLinkSource(val key: String, val anchor: ConversationAnchor?)

internal class ConversationLinkPosition(
    val destination: ConversationFindTarget? = null,
    val source: ConversationLinkSource? = null,
)

private val chatLinkPath =
    Regex("/chats/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})/?")
private val appWebOrigin = BuildConfig.WEB_ORIGIN.toHttpUrl()

internal fun conversationLink(value: String): ConversationLink? =
    conversationLink(value, BuildConfig.WEB_ORIGIN, BuildConfig.API_ORIGIN)

internal fun conversationLink(
    value: String,
    webOrigin: String,
    apiOrigin: String = BuildConfig.API_ORIGIN,
): ConversationLink? {
    val relative = TrustedPlatformUrls.isTrustedPlatformRelativePath(value)
    val parsed =
        TrustedPlatformUrls.parseHttpUrl(
            value,
            relativeBase = if (relative) webOrigin.toHttpUrlOrNull() ?: appWebOrigin else null,
        ) ?: return null
    val url = parsed.url
    val trusted = relative || TrustedPlatformUrls.isTrustedPlatformOrigin(url, webOrigin, apiOrigin)
    val threadId = chatLinkPath.matchEntire(parsed.rawPath)?.groupValues?.get(1)
    if (trusted && threadId != null && !isRemoteDeviceApprovalUrl(url)) {
        val fragment = url.fragment.orEmpty()
        val isRun = fragment.startsWith("run-")
        val anchor =
            fragment
                .takeIf { isRun || it.startsWith("event-") }
                ?.substringAfter('-')
                ?.takeIf { it.isNotEmpty() }
                ?.let { MessageLinkAnchor(it, isRun) }
        return ConversationLink.Chat(threadId, anchor)
    }
    return ConversationLink.Web(url, parsed.hasParentTraversal)
}

internal data class ConversationLinkActions(
    val open: (ConversationLink, String) -> Unit,
    val restoreKey: String?,
    val restored: () -> Unit,
    val canOpenTrigger: (ConversationLink) -> Boolean = { true },
    val isNativeMail: (ConversationLink) -> Boolean = { false },
)

private val whatsappMessage = Regex("https://wa\\.me/[0-9]+")
private val discordMessage = Regex("https://discord\\.com/channels/(?:[0-9]+|@me)/[0-9]+/[0-9]+")

@Composable
internal fun ChatResourceOrigin.External.displayName(): String? =
    when (kind) {
        "mcp" -> clientName?.takeIf { it.isNotBlank() } ?: "MCP"
        "slack" -> "Slack"
        "discord" -> "Discord"
        "wechat" -> stringResource(R.string.chat_resources_wechat)
        "feishu" ->
            if (href?.startsWith("https://applink.larksuite.com/") == true) "Lark"
            else stringResource(R.string.chat_resources_feishu)
        "lark" -> "Lark"
        "teams" -> "Microsoft Teams"
        "telegram" -> "Telegram"
        "github" -> "GitHub"
        "agentphone" ->
            if (href?.matches(whatsappMessage) == true) "WhatsApp"
            else stringResource(R.string.chat_resources_messages)
        else -> null
    }

internal fun ChatResourceOrigin.External.sourceLink(): ConversationLink.Web? {
    val target = href ?: return null
    if (!target.startsWith("https://", ignoreCase = true)) return null
    if (kind == "mcp" || kind == "discord" && !target.matches(discordMessage)) return null
    val link = conversationLink(target) as? ConversationLink.Web
    return link?.takeIf { it.url.isHttps }
}

private const val ChatLinkIcon = "chat-link-icon"

@Composable
internal fun ConversationLinkText(
    text: AnnotatedString,
    style: TextStyle,
    key: String,
    actions: ConversationLinkActions?,
    modifier: Modifier = Modifier,
    alignment: TextAlign? = null,
) {
    val annotations =
        remember(text, actions != null) {
            if (actions == null) emptyList()
            else text.getStringAnnotations(ConversationLinkAnnotation, 0, text.length)
        }
    if (actions == null || annotations.isEmpty()) {
        Text(text, modifier, style = style, textAlign = alignment)
        return
    }
    val onSurface = MaterialTheme.colorScheme.onSurface
    val focusFill = onSurface.copy(alpha = 0.16f)
    val focus = remember { FocusRequester() }
    val latestActions = rememberUpdatedState(actions)
    val links =
        remember(annotations) {
            annotations.mapNotNull { range -> conversationLink(range.item)?.let { range to it } }
        }
    val rendered =
        remember(text, links, onSurface, key) {
            buildAnnotatedString {
                var start = 0
                for ((range, link) in links) {
                    append(text.subSequence(start, range.start))
                    val chat = link is ConversationLink.Chat
                    val opensInApp = chat || messageArtifactLink(range.item) != null
                    val struckThrough =
                        text.spanStyles.any { span ->
                            span.start <= range.start &&
                                span.end >= range.end &&
                                span.item.textDecoration?.contains(TextDecoration.LineThrough) ==
                                    true
                        }
                    val linkDecoration =
                        if (struckThrough) CombinedLinkStrikeDecoration
                        else TextDecoration.Underline
                    withLink(
                        LinkAnnotation.Clickable(
                            if (chat) "chat" else "web",
                            TextLinkStyles(
                                style =
                                    SpanStyle(
                                        color = if (chat) onSurface else Color.Unspecified,
                                        fontWeight = FontWeight.SemiBold,
                                        textDecoration = linkDecoration,
                                    ),
                                focusedStyle = SpanStyle(background = focusFill),
                            ),
                        ) {
                            if (opensInApp || latestActions.value.isNativeMail(link)) {
                                focus.saveFocusedChild()
                            }
                            latestActions.value.open(link, key)
                        },
                    ) {
                        if (chat) appendInlineContent(ChatLinkIcon, "\u2060")
                        append(linkLabelWithCombinedDecorations(text, range.start, range.end))
                    }
                    start = range.end
                }
                append(text.subSequence(start, text.length))
            }
        }
    var layout by remember(rendered) { mutableStateOf<TextLayoutResult?>(null) }
    val density = LocalDensity.current
    val icons =
        remember(density, onSurface) {
            mapOf(
                ChatLinkIcon to
                    InlineTextContent(
                        with(density) {
                            Placeholder(
                                20.dp.toSp(),
                                16.dp.toSp(),
                                PlaceholderVerticalAlign.TextCenter,
                            )
                        },
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_chat),
                            contentDescription = null,
                            modifier = Modifier.padding(end = 4.dp),
                            tint = onSurface,
                        )
                    },
            )
        }
    LaunchedEffect(actions.restoreKey, key) {
        if (actions.restoreKey == key) {
            if (!focus.restoreFocusedChild()) focus.requestFocus()
            actions.restored()
        }
    }
    Text(
        rendered,
        modifier.focusRequester(focus).focusGroup().drawWithCache {
            val measured = layout ?: return@drawWithCache onDrawWithContent { drawContent() }
            val corner = CornerRadius(4.dp.toPx())
            val focusContentHeight = style.fontSize.toPx() + 4.dp.toPx()
            val focusInset = 2.dp.toPx()
            val focusStroke = Stroke(focusInset)
            // Compose reports the active link style on the measured text.
            val outlines = buildList {
                for (span in measured.layoutInput.text.spanStyles) {
                    if (span.item.background != focusFill) continue
                    measured.forEachLinkFragment(span.start, span.end) { bounds ->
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
        },
        style = style,
        textAlign = alignment,
        inlineContent = icons,
        onTextLayout = { layout = it },
    )
}

private val CombinedLinkStrikeDecoration =
    TextDecoration.combine(listOf(TextDecoration.Underline, TextDecoration.LineThrough))

private fun linkLabelWithCombinedDecorations(
    text: AnnotatedString,
    start: Int,
    end: Int,
): AnnotatedString {
    val slice = text.subSequence(start, end)
    if (
        slice.spanStyles.none {
            it.item.textDecoration?.contains(TextDecoration.LineThrough) == true
        }
    ) {
        return slice
    }
    return AnnotatedString(
        text = slice.text,
        spanStyles =
            slice.spanStyles.map { span ->
                if (span.item.textDecoration?.contains(TextDecoration.LineThrough) == true) {
                    span.copy(item = span.item.copy(textDecoration = CombinedLinkStrikeDecoration))
                } else {
                    span
                }
            },
        paragraphStyles = slice.paragraphStyles,
    )
}

private fun Rect.limitHeight(height: Float): Rect {
    val inset = (this.height - height).coerceAtLeast(0f) / 2
    return Rect(left, top + inset, right, bottom - inset)
}

private inline fun TextLayoutResult.forEachLinkFragment(
    start: Int,
    end: Int,
    draw: (Rect) -> Unit,
) {
    val first = getLineForOffset(start)
    val last = getLineForOffset(end - 1)
    for (line in first..last) {
        val from = maxOf(start, getLineStart(line))
        val to = minOf(end, getLineEnd(line, visibleEnd = true))
        // A selection path ending at a soft wrap can include space on the following line.
        // Combine only adjacent character bounds, including the inline placeholders.
        val boxes =
            (from until to)
                .mapNotNull { getBoundingBox(it).takeIf { box -> box.width > 0 } }
                .sortedBy { it.left }
        var fragment = boxes.firstOrNull() ?: continue
        for (index in 1 until boxes.size) {
            val box = boxes[index]
            if (box.left > fragment.right) {
                draw(fragment)
                fragment = box
            } else {
                fragment = fragment.copy(right = maxOf(fragment.right, box.right))
            }
        }
        draw(fragment)
    }
}
