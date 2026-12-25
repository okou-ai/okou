package ai.okou.android.chat

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LocalDestinationInteractive
import android.content.ClipData
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.DpSize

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
                            ReferenceDecorationTag,
                            "",
                            decorationStart,
                            start + mark.prefix.length,
                        )
                        var original = 0
                        for (i in mark.prefix.length until display.length) {
                            if (original < name.length && display[i] == name[original]) original++
                            else
                                addStringAnnotation(
                                    ReferenceDecorationTag,
                                    "",
                                    start + i,
                                    start + i + 1,
                                )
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
                if (
                    selected.none { it.hasStringAnnotations(ReferenceDecorationTag, 0, it.length) }
                ) {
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
    val marks = getStringAnnotations(ReferenceDecorationTag, 0, length)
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
