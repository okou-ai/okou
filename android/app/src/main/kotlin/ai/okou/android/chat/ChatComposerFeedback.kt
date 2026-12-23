package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.state.JournalEditor
import ai.okou.android.state.rememberJournalEditor
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalFoundationApi::class)
internal class ComposerBlockHandle(
    val blockId: String,
    val editor: JournalEditor,
    val controller: ComposerTextController,
    val focusRequester: FocusRequester,
    val bringIntoViewRequester: BringIntoViewRequester,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ChatComposerFeedbackBlocks(
    blocks: List<ComposerEditorBlock>,
    model: ChatComposerModel,
    target: ComposerTarget,
    editorKey: Any,
    blockHandles: SnapshotStateMap<String, ComposerBlockHandle>,
    focusedBlockId: String?,
    onBlockFocusChanged: (String, Boolean) -> Unit,
    onBlockPositionChanged: (String, ComposerDraftPosition) -> Unit,
    onRemoveFeedback: (String) -> Unit,
    editingEnabled: Boolean,
    textStyle: TextStyle,
    lineHeight: Dp,
    maxHeight: Dp,
    gapPlaceholder: String,
    editorDescription: String,
    mentionBgState: State<Color>,
    mentionFgState: State<Color>,
    receiveContentActive: Boolean,
    receiveContentListener: ReceiveContentListener,
    onPreviewKeyEvent: (ComposerTextController, KeyEvent) -> Boolean,
) {
    val visibleBlocks =
        remember(blocks, focusedBlockId) {
            blocks.filter { it.isFeedback || it.hasContent || it.id == focusedBlockId }
        }
    val scrollState = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val notePlaceholder = stringResource(R.string.composer_quote_note_hint)
    val removeLabel = stringResource(R.string.composer_quote_remove)
    val minimumBlockHeight = maxOf(40.dp, lineHeight + 12.dp)
    val latestEditingEnabled by rememberUpdatedState(editingEnabled)
    val latestOnPositionChanged by rememberUpdatedState(onBlockPositionChanged)
    Column(
        Modifier.fillMaxWidth()
            .heightIn(max = maxHeight)
            .verticalScroll(scrollState)
            // Text starts where the open composer surface starts its text (iOS: 18 dp).
            .padding(
                start = OkouComposerSurfaceDefaults.openTextInset,
                top = 8.dp,
                end = 4.dp,
                bottom = 4.dp,
            )
            .testTag("composer_feedback_blocks"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (block in visibleBlocks) {
            key(block.id) {
                val editor = rememberJournalEditor(block.text, editorKey to block.id)
                val controller =
                    remember(editor, model, target, block.id) {
                        ComposerTextController(editor, model, target, block.id)
                    }
                controller.editingEnabled = editingEnabled
                controller.currentShortWindow = false
                val focusRequester = remember(block.id) { FocusRequester() }
                val bringIntoViewRequester = remember(block.id) { BringIntoViewRequester() }
                val handle =
                    remember(block.id, editor, controller, focusRequester, bringIntoViewRequester) {
                        ComposerBlockHandle(
                            blockId = block.id,
                            editor = editor,
                            controller = controller,
                            focusRequester = focusRequester,
                            bringIntoViewRequester = bringIntoViewRequester,
                        )
                    }
                DisposableEffect(blockHandles, handle) {
                    blockHandles[handle.blockId] = handle
                    onDispose {
                        controller.synchronize()
                        if (blockHandles[handle.blockId] === handle) {
                            blockHandles.remove(handle.blockId)
                        }
                    }
                }
                LaunchedEffect(controller) {
                    withContext(Dispatchers.Main.immediate) {
                        snapshotFlow {
                            ComposerSnapshot(
                                controller.editor.text,
                                controller.editor.selection,
                                controller.editor.composition,
                                controller.revision,
                            )
                        }
                            .collect {
                                controller.synchronize()
                                val currentSelection = controller.editor.selection
                                val currentComposition = controller.editor.composition
                                val currentMentions =
                                    controller.committedMentions(model.uiState.value)
                                val snapped =
                                    snapMentionSelection(
                                        currentSelection,
                                        currentComposition,
                                        currentMentions,
                                    )
                                if (latestEditingEnabled && snapped != currentSelection) {
                                    controller.editor.select(snapped)
                                }
                                latestOnPositionChanged(block.id, controller.editor.draftPosition())
                            }
                    }
                }
                val latestMentions = rememberUpdatedState(block.mentions)
                val inputTransformation =
                    remember(controller) { controller.inputTransformationFor(false) }
                val outputTransformation =
                    remember(block.id, controller) {
                        OutputTransformation {
                            val currentMentions = controller.liveMentions(latestMentions.value)
                            if (currentMentions.isEmpty()) return@OutputTransformation
                            val rawText = asCharSequence().toString()
                            val style =
                                SpanStyle(
                                    color = mentionFgState.value,
                                    background = mentionBgState.value,
                                    fontWeight = FontWeight.Medium,
                                )
                            for (mention in normalizeMentions(rawText, currentMentions)) {
                                addStyle(style, mention.start, mention.end)
                            }
                        }
                    }
                if (block.isFeedback) {
                    val sourceLabel = feedbackSourceLabel(block.source)
                    Column(
                        Modifier.fillMaxWidth().bringIntoViewRequester(bringIntoViewRequester),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().testTag("composer_quote_${block.id}"),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Column(
                                Modifier.weight(1f)
                                    .padding(top = 6.dp, bottom = 2.dp)
                                    .drawBehind {
                                        val stroke = 2.dp.toPx()
                                        val x =
                                            if (layoutDirection == LayoutDirection.Ltr) stroke / 2f
                                            else size.width - stroke / 2f
                                        drawLine(
                                            color = colors.onSurfaceVariant,
                                            start = Offset(x, 0f),
                                            end = Offset(x, size.height),
                                            strokeWidth = stroke,
                                        )
                                    }
                                    .padding(start = 12.dp, end = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                sourceLabel?.let { label ->
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = block.quote.orEmpty(),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(
                                onClick = { onRemoveFeedback(block.id) },
                                enabled = editingEnabled,
                                colors =
                                    IconButtonDefaults.iconButtonColors(
                                        contentColor = colors.onSurfaceVariant,
                                    ),
                                modifier =
                                    Modifier.size(48.dp)
                                        .testTag("composer_quote_remove_${block.id}"),
                            ) {
                                Icon(
                                    painter = painterResource(UiR.drawable.okou_ic_close),
                                    contentDescription = removeLabel,
                                    modifier = Modifier.size(OkouIconSize.inline),
                                )
                            }
                        }
                        BlockTextField(
                            editor = editor,
                            controller = controller,
                            focusRequester = focusRequester,
                            onFocusChanged = { onBlockFocusChanged(block.id, it) },
                            editingEnabled = editingEnabled,
                            textStyle = textStyle,
                            minimumHeight = minimumBlockHeight,
                            placeholder = notePlaceholder,
                            description = notePlaceholder,
                            testTag = "composer_quote_note_${block.id}",
                            inputTransformation = inputTransformation,
                            outputTransformation = outputTransformation,
                            receiveContentActive = receiveContentActive,
                            receiveContentListener = receiveContentListener,
                            onPreviewKeyEvent = { onPreviewKeyEvent(controller, it) },
                        )
                    }
                } else {
                    Box(Modifier.fillMaxWidth().bringIntoViewRequester(bringIntoViewRequester)) {
                        BlockTextField(
                            editor = editor,
                            controller = controller,
                            focusRequester = focusRequester,
                            onFocusChanged = { onBlockFocusChanged(block.id, it) },
                            editingEnabled = editingEnabled,
                            textStyle = textStyle,
                            minimumHeight = minimumBlockHeight,
                            placeholder = gapPlaceholder,
                            description = editorDescription,
                            testTag = "composer_gap_${block.id}",
                            inputTransformation = inputTransformation,
                            outputTransformation = outputTransformation,
                            receiveContentActive = receiveContentActive,
                            receiveContentListener = receiveContentListener,
                            onPreviewKeyEvent = { onPreviewKeyEvent(controller, it) },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BlockTextField(
    editor: JournalEditor,
    controller: ComposerTextController,
    focusRequester: FocusRequester,
    onFocusChanged: (Boolean) -> Unit,
    editingEnabled: Boolean,
    textStyle: TextStyle,
    minimumHeight: Dp,
    placeholder: String,
    description: String,
    testTag: String,
    inputTransformation: androidx.compose.foundation.text.input.InputTransformation,
    outputTransformation: OutputTransformation,
    receiveContentActive: Boolean,
    receiveContentListener: ReceiveContentListener,
    onPreviewKeyEvent: (KeyEvent) -> Boolean,
) {
    val colors = MaterialTheme.colorScheme
    BasicTextField(
        state = editor.state,
        modifier =
            Modifier.fillMaxWidth()
                .heightIn(min = minimumHeight)
                .focusRequester(focusRequester)
                .onFocusChanged { onFocusChanged(it.isFocused) }
                .onPreviewKeyEvent(onPreviewKeyEvent)
                .then(
                    if (receiveContentActive) Modifier.contentReceiver(receiveContentListener)
                    else Modifier,
                )
                .testTag(testTag)
                .semantics { contentDescription = description },
        enabled = editingEnabled,
        onTextLayout = { controller.textLayout = it },
        inputTransformation = inputTransformation,
        textStyle = textStyle,
        cursorBrush = SolidColor(colors.onSurface),
        lineLimits = TextFieldLineLimits.MultiLine(),
        outputTransformation = outputTransformation,
        decorator = { inner ->
            Box(
                Modifier.fillMaxWidth().padding(top = 4.dp, end = 8.dp, bottom = 4.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (editor.state.text.isEmpty()) {
                    Text(
                        text = placeholder,
                        modifier = Modifier.clearAndSetSemantics {},
                        color = LocalOkouColors.current.placeholder,
                        style = textStyle,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                inner()
            }
        },
    )
}

@Composable
private fun feedbackSourceLabel(source: ComposerFeedbackSource?): String? =
    when (source) {
        is ComposerFeedbackSource.Mail -> {
            val target =
                stringResource(
                    if (source.status == ComposerFeedbackMailStatus.SENT)
                        R.string.conversation_feedback_sent_email
                    else R.string.conversation_feedback_email_draft,
                )
            stringResource(R.string.conversation_feedback_source_one, target)
        }
        is ComposerFeedbackSource.Artifact ->
            stringResource(R.string.conversation_feedback_source_one, source.filenameSnapshot)
        null -> null
    }
