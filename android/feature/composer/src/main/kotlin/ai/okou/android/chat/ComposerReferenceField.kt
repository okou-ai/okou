package ai.okou.android.chat

import ai.okou.android.designsystem.foundations.LocalOkouColors
import android.content.ClipData
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.copyText
import androidx.compose.ui.semantics.cutText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

internal val ComposerMentionTarget.kind: ReferenceKind
    get() =
        when (this) {
            is ComposerMentionTarget.Chat -> ReferenceKind.Chat
            is ComposerMentionTarget.Project -> ReferenceKind.Project
            is ComposerMentionTarget.Computer -> ReferenceKind.Computer
            is ComposerMentionTarget.Template -> ReferenceKind.Template
            is ComposerMentionTarget.Artifact -> ReferenceKind.Artifact
            is ComposerMentionTarget.WorkspaceFile ->
                if (entryKind == "directory") ReferenceKind.Folder else ReferenceKind.File
            is ComposerMentionTarget.WorkspaceSkill -> ReferenceKind.Skill
        }

@Composable
internal fun ComposerReferenceField(
    editorKey: Any,
    controller: ComposerTextController,
    mentions: List<ComposerInlineMention>,
    placeholder: String,
    textPadding: Dp,
    modifier: Modifier,
    enabled: Boolean,
    textStyle: TextStyle,
    startPadding: Dp = 0.dp,
    endPadding: Dp = 8.dp,
    alignment: Alignment = Alignment.CenterStart,
    placeholderModifier: Modifier = Modifier,
    onAcceptFollowup: (() -> Unit)? = null,
    editorModifier: (ScrollState) -> Modifier = { Modifier },
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.MultiLine(),
) {
    val singleLine = lineLimits == TextFieldLineLimits.SingleLine
    val colors = MaterialTheme.colorScheme
    val state = controller.editor.state
    val scroll = rememberScrollState()
    val live = controller.liveMentions(mentions)
    val targets = live.map { it.target }.distinct()
    var lineWidth by remember { mutableIntStateOf(0) }
    val marks = referenceMarks(targets.map { it.kind }, textStyle) { lineWidth }
    val labels by
        rememberUpdatedState(
            remember(targets, marks) {
                targets.associateWith { target ->
                    val token = target.displayToken()
                    val name =
                        when (target) {
                            is ComposerMentionTarget.Chat,
                            is ComposerMentionTarget.Project -> token.drop(1)
                            is ComposerMentionTarget.Computer ->
                                token.drop(1).withChromeProfileNames(target.chromeProfiles)
                            else -> token
                        }
                    marks.getValue(target.kind).display(name)
                }
            },
        )
    val emphasis by rememberUpdatedState(colors.referenceStyle)
    val current by rememberUpdatedState(controller)
    val committed by rememberUpdatedState(mentions)
    // A new transformation identity restarts the platform input session.
    val output =
        remember(editorKey, singleLine) {
            OutputTransformation {
                val bound = current.liveMentions(committed)
                val spans =
                    if (bound.isEmpty()) emptyList()
                    else normalizeMentions(asCharSequence().toString(), bound)
                if (singleLine) {
                    for (i in 0 until length) {
                        if (charAt(i) == '\n' || charAt(i) == '\r') replace(i, i + 1, " ")
                    }
                }
                // Replace a bound token in one operation. The native offset mapping keeps its
                // interior out of the cursor path. Apply styles only after all replacements.
                for (span in spans.asReversed()) {
                    val display = labels[span.target] ?: continue
                    val afterText = span.start > 0 && charAt(span.start - 1) != '\n'
                    replace(
                        span.start,
                        span.end,
                        if (afterText) "$ReferenceBreak$display" else display,
                    )
                }
                var shift = 0
                for (span in spans) {
                    val display = labels[span.target] ?: continue
                    if (charAt(span.start + shift) == ReferenceBreak) shift++
                    val start = span.start + shift
                    addStyle(emphasis, start, start + display.length)
                    shift += display.length - (span.end - span.start)
                }
            }
        }
    val input = remember(controller, singleLine) { controller.inputTransformationFor(singleLine) }
    BasicTextField(
        state = state,
        modifier = modifier.referenceSelection(controller, live, input, enabled),
        enabled = enabled,
        onTextLayout = { controller.textLayout = it },
        inputTransformation = input,
        textStyle = textStyle,
        cursorBrush = SolidColor(colors.onSurface),
        lineLimits = lineLimits,
        scrollState = scroll,
        outputTransformation = output,
        decorator = { editor ->
            Box(
                Modifier.fillMaxWidth()
                    .padding(
                        start = startPadding,
                        top = textPadding,
                        end = endPadding,
                        bottom = textPadding,
                    )
                    .onSizeChanged { lineWidth = it.width },
                contentAlignment = alignment,
            ) {
                if (state.text.isEmpty() && onAcceptFollowup == null) {
                    Text(
                        placeholder,
                        modifier = placeholderModifier.clearAndSetSemantics {},
                        // iOS `placeholder` (gray-600), lighter than supporting text: a hint,
                        // not content.
                        color = LocalOkouColors.current.placeholder,
                        style = textStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Box(
                    editorModifier(scroll).referenceDecoration(
                        marks.values,
                        colors,
                        scroll,
                        singleLine,
                    ) {
                        controller.textLayout()
                    },
                ) {
                    editor()
                }
                // Place the button above the native editor. Unhandled taps still focus the field.
                if (state.text.isEmpty() && onAcceptFollowup != null) {
                    ComposerFollowupHint(
                        placeholder,
                        textStyle,
                        onAcceptFollowup,
                        placeholderModifier,
                    )
                }
            }
        },
    )
}

// Foundation copies transformed text. Route the three selection entry points through the
// actual selected range so cut, copy and literal text use the same offsets as the IME.
@Composable
private fun Modifier.referenceSelection(
    controller: ComposerTextController,
    mentions: List<ComposerInlineMention>,
    input: InputTransformation,
    enabled: Boolean,
): Modifier {
    if (!enabled || mentions.isEmpty()) return this
    val editor = controller.editor
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboard.current
    val copy = stringResource(android.R.string.copy)
    val cut = stringResource(android.R.string.cut)
    fun hasReference(): Boolean {
        val range = editor.selection
        return !range.collapsed && mentions.overlaps(range.min, range.max)
    }
    fun transfer(remove: Boolean, collapse: Boolean = true): Boolean {
        if (!hasReference()) return false
        val range = editor.selection
        val text = editor.text.substring(range.min, range.max)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("", text)))
        }
        if (remove) {
            editor.state.edit {
                replace(range.min, range.max, "")
                with(input) { transformInput() }
            }
        } else if (collapse) editor.select(TextRange(range.max))
        return true
    }
    return this.onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            val native = event.nativeKeyEvent
            when {
                native.hasModifiers(android.view.KeyEvent.META_CTRL_ON) ->
                    when (event.key) {
                        Key.C,
                        Key.Insert,
                        Key.NumPadInsert -> transfer(false, collapse = false)
                        Key.X -> transfer(true)
                        else -> false
                    }
                native.hasNoModifiers() && event.key == Key.Copy ->
                    transfer(false, collapse = false)
                native.hasNoModifiers() && event.key == Key.Cut -> transfer(true)
                else -> false
            }
        }
        .semantics {
            if (hasReference()) {
                copyText { transfer(false) }
                cutText { transfer(true) }
            }
        }
        .filterTextContextMenuComponents {
            (it.key != TextContextMenuKeys.CopyKey && it.key != TextContextMenuKeys.CutKey) ||
                !hasReference()
        }
        .appendTextContextMenuComponents {
            if (hasReference()) {
                item(key = android.R.id.cut, label = cut) {
                    transfer(true)
                    close()
                }
                item(key = android.R.id.copy, label = copy) {
                    transfer(false)
                    close()
                }
            }
        }
}
