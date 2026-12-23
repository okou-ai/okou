package ai.okou.android.chat

import android.content.ClipData
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.AndroidClipboard
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val ComposerMentionTarget.kind: ReferenceKind
    get() =
        when (this) {
            is ComposerMentionTarget.Chat -> ReferenceKind.Chat
            is ComposerMentionTarget.Project -> ReferenceKind.Project
            is ComposerMentionTarget.Computer -> ReferenceKind.Computer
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
    lineLimits: TextFieldLineLimits = TextFieldLineLimits.MultiLine(),
) {
    val singleLine = lineLimits == TextFieldLineLimits.SingleLine
    val colors = MaterialTheme.colorScheme
    val state = controller.editor.state
    val scroll = rememberScrollState()
    val live = controller.liveMentions(mentions)
    val targets = live.map { it.target }.distinct()
    val marks = referenceMarks(targets.map { it.kind })
    val labels by
        rememberUpdatedState(
            remember(targets, marks) {
                targets.associateWith { target ->
                    marks.getValue(target.kind).display(target.displayToken().drop(1))
                }
            },
        )
    val emphasis by
        rememberUpdatedState(
            SpanStyle(
                color = colors.onSecondaryContainer,
                background = colors.secondaryContainer.copy(alpha = .75f),
                fontWeight = FontWeight.Medium,
            ),
        )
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
                    replace(span.start, span.end, display)
                }
                var shift = 0
                for (span in spans) {
                    val display = labels[span.target] ?: continue
                    val start = span.start + shift
                    addStyle(emphasis, start, start + display.length)
                    shift += display.length - (span.end - span.start)
                }
            }
        }
    val clipboard = LocalClipboard.current
    // Foundation copies the visual selection, including on Cut. Keep the native clipboard
    // for paste availability and rich content, restoring only whole bound display tokens.
    val editorClipboard =
        remember(clipboard) {
            if (clipboard !is AndroidClipboard) clipboard
            else
                object : AndroidClipboard by clipboard {
                    override suspend fun setClipEntry(clipEntry: ClipEntry?) {
                        val text = clipEntry?.clipData?.getItemAt(0)?.text?.toString()
                        if (text == null || labels.isEmpty()) {
                            clipboard.setClipEntry(clipEntry)
                            return
                        }
                        var plain: String = text
                        for ((target, display) in labels) {
                            plain = plain.replace(display, target.displayToken())
                        }
                        clipboard.setClipEntry(
                            if (plain == text) clipEntry
                            else ClipEntry(ClipData.newPlainText("", plain)),
                        )
                    }
                }
        }
    CompositionLocalProvider(LocalClipboard provides editorClipboard) {
        BasicTextField(
            state = state,
            modifier = modifier,
            enabled = enabled,
            onTextLayout = { controller.textLayout = it },
            inputTransformation =
                remember(controller, singleLine) {
                    controller.inputTransformationFor(singleLine)
                },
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
                            end = 8.dp,
                            bottom = textPadding,
                        ),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (state.text.isEmpty()) {
                        Text(
                            placeholder,
                            modifier = Modifier.clearAndSetSemantics {},
                            color = colors.onSurfaceVariant,
                            style = textStyle,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box(
                        Modifier.referenceIcons(
                            marks.values,
                            colors.outlineVariant,
                            scroll,
                            singleLine,
                        ) {
                            controller.textLayout()
                        },
                    ) {
                        editor()
                    }
                }
            },
        )
    }
}
