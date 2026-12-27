package ai.okou.android.designsystem.catalog

import ai.okou.android.chat.ComposerAddPage
import ai.okou.android.chat.ComposerMentionRows
import ai.okou.android.chat.ComposerMentionSource
import ai.okou.android.chat.ComposerMentionTarget
import ai.okou.android.chat.ComposerMicButton
import ai.okou.android.chat.ComposerModelButton
import ai.okou.android.chat.ComposerModelMark
import ai.okou.android.chat.ComposerPrimaryButton
import ai.okou.android.chat.ComposerPrimaryRole
import ai.okou.android.chat.ComposerSuggestionPanel
import ai.okou.android.chat.ComposerVoiceTray
import ai.okou.android.chat.ComposerWorkflowCatalogSnapshot
import ai.okou.android.chat.ComposerWorkflowChoice
import ai.okou.android.chat.ComposerWorkflowRows
import ai.okou.android.chat.ComposerWorkflowState
import ai.okou.android.chat.ConversationGreeting
import ai.okou.android.chat.OkouComposerSurface
import ai.okou.android.chat.VoiceTray
import ai.okou.android.chat.VoiceTrayPhase
import ai.okou.android.chat.candidates
import ai.okou.android.chat.okouComposerSurface
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.actions.OkouFloatingIconButton
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.settings.ModelProvider
import ai.okou.android.settings.modelProviderIcon
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp

/**
 * The Chat pattern page, mirroring iOS `OkouCatalogChatPage` section for section: the chat header,
 * the composer, its suggestions, dictation, Add to chat and the new chat greeting. Every sample
 * renders the composables the chat page uses, fed with sample state.
 */
@Composable
internal fun CatalogChat() {
    OkouCatalogPage(CatalogPage.Chat) {
        OkouCatalogSection("Header", source = "Okou, opaque in place of iOS glass") {
            HeaderSample()
        }
        OkouCatalogSection("Composer", source = "Okou") {
            ComposerSample(expanded = false)
            CatalogSampleLabel("Open, with nothing written")
            ComposerSample(expanded = true)
            CatalogSampleLabel("Open, with a draft")
            ComposerSample(expanded = true, ModelProvider.CODEX, draft = "把第二点展开说明")
            CatalogSampleLabel("Live: tap to open it")
            InteractiveComposerSample()
        }
        OkouCatalogSection("Composer suggestions", source = "Okou") {
            ComposerSuggestionPanel("Chats", onDismiss = {}, SuggestionPanelSize) {
                MentionSample()
            }
            ComposerSuggestionPanel("Workflows", onDismiss = {}, SuggestionPanelSize) {
                WorkflowSample()
            }
        }
        OkouCatalogSection("Dictation", source = "Okou") { DictationSample() }
        OkouCatalogSection("Add to chat", source = "Okou") {
            ComposerAddPage(takePhoto = {}, pickPhotos = {}, pickFiles = {}, clearDraft = {})
        }
        OkouCatalogSection("New chat greeting", source = "Okou") {
            ConversationGreeting("What are we working on, Tong?", Modifier.fillMaxWidth())
        }
    }
}

/** Back and the chat's menu, with no title: the model's name lives in the open composer. */
@Composable
private fun HeaderSample() {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        OkouFloatingIconButton(UiR.drawable.okou_ic_arrow_back, "Back", onClick = {})
        OkouFloatingIconButton(UiR.drawable.okou_ic_more_vert, "More", onClick = {})
    }
}

@Composable
private fun ComposerSample(
    expanded: Boolean,
    model: ModelProvider = ModelProvider.BUILT_IN,
    draft: String = "",
) {
    OkouComposerSurface(
        expanded = expanded,
        modifier = Modifier.fillMaxWidth(),
        leading = { AddButton() },
        trailing = { SendButton(hasText = draft.isNotEmpty()) },
        trailingOpen = { OpenToolbar(model) },
    ) {
        Text(
            draft.ifEmpty { "Message Okou" },
            Modifier.padding(vertical = OkouSpace.ten),
            color =
                if (draft.isEmpty()) LocalOkouColors.current.placeholder
                else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

@Composable
private fun InteractiveComposerSample() {
    val input = rememberTextFieldState()
    var focused by remember { mutableStateOf(false) }
    val hasText = input.text.isNotEmpty()
    OkouComposerSurface(
        expanded = focused || hasText,
        modifier = Modifier.fillMaxWidth(),
        leading = { AddButton() },
        trailing = { SendButton(hasText) },
        trailingOpen = { OpenToolbar(ModelProvider.BUILT_IN) },
    ) {
        BasicTextField(
            input,
            Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
            textStyle =
                MaterialTheme.typography.bodyLarge.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.onSurface),
            decorator = { field ->
                Box(Modifier.padding(vertical = OkouSpace.ten)) {
                    if (input.text.isEmpty()) {
                        Text(
                            "Message Okou",
                            color = LocalOkouColors.current.placeholder,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                    field()
                }
            },
        )
    }
}

/** The composer's `+`: a plain Material icon button with the ink glyph, as on iOS. */
@Composable
private fun AddButton() {
    IconButton(
        onClick = {},
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
    ) {
        Icon(painterResource(UiR.drawable.okou_ic_add), "Add", Modifier.size(OkouIconSize.toolbar))
    }
}

/** What the open composer adds before send: the model's mark and the microphone. */
@Composable
private fun OpenToolbar(model: ModelProvider) {
    Row(horizontalArrangement = Arrangement.spacedBy(OkouSpace.xs)) {
        ComposerModelButton(
            ComposerModelMark(
                modelProviderIcon(model),
                company = model != ModelProvider.BUILT_IN,
                brand = model == ModelProvider.BUILT_IN,
            ),
            label = "Model",
            onClick = {},
        )
        ComposerMicButton(request = {}, enabled = true)
    }
}

@Composable
private fun SendButton(hasText: Boolean) {
    ComposerPrimaryButton(ComposerPrimaryRole.Send, enabled = hasText, onClick = {})
}

private val SuggestionPanelSize = Modifier.fillMaxWidth().heightIn(max = 240.dp)

@Composable
private fun MentionSample() {
    val source = remember {
        ComposerMentionSource(
            artifacts = listOf(ComposerMentionTarget.Artifact("a1", "Okou Android")),
            chats =
                listOf(
                    ComposerMentionTarget.Chat("c1", "iOS CCState"),
                    ComposerMentionTarget.Chat("c2", "storage 退役"),
                    ComposerMentionTarget.Chat("c3", "📅 iOS CI"),
                    ComposerMentionTarget.Chat("c4", "Axiom review"),
                ),
        )
    }
    ComposerMentionRows(
        source = source,
        candidates = remember(source) { source.candidates("") },
        position = rememberLazyListState(),
        highlighted = null,
        focusableRows = false,
        select = {},
    )
}

@Composable
private fun WorkflowSample() {
    val state = remember {
        ComposerWorkflowState(
            ComposerWorkflowCatalogSnapshot(
                workflows =
                    listOf(
                        ComposerWorkflowChoice(
                            id = "w1",
                            name = "error-review",
                            displayName = "Daily error review",
                            description = "Review production errors",
                        ),
                    ),
                recent = emptyList(),
            ),
        )
    }
    ComposerWorkflowRows(
        state = state,
        candidates = remember(state) { checkNotNull(state.snapshot).candidates("") },
        position = rememberLazyListState(),
        highlighted = null,
        focusableRows = false,
        select = {},
    )
}

/** Compare the recording actions in the same composer, without starting the microphone. */
@Composable
private fun DictationSample() {
    val levels = remember {
        List(40) { index -> ((index * 37 % 11) / 10f) * if (index % 3 == 0) 0.4f else 1f }
    }
    val recording =
        VoiceTray(VoiceTrayPhase.Recording, levels = levels, canSend = true, live = false)
    VoiceTraySample(recording)
    CatalogSampleLabel("Becoming text")
    VoiceTraySample(VoiceTray(VoiceTrayPhase.Converting))
    CatalogSampleLabel("Voice only · Send recording")
    VoiceTraySample(recording.copy(canTranscribe = false))
    CatalogSampleLabel("Voice only · Save draft")
    VoiceTraySample(recording.copy(canTranscribe = false, canSend = false))
}

@Composable
private fun VoiceTraySample(tray: VoiceTray) {
    ComposerCapsule {
        ComposerVoiceTray(
            tray,
            onDiscard = {},
            onSend = {},
            onText = {},
            onSaveDraft = {},
        )
    }
}

/** The composer's closed surface around something other than its field. */
@Composable
private fun ComposerCapsule(content: @Composable () -> Unit) {
    val okou = LocalOkouColors.current
    Box(
        Modifier.fillMaxWidth()
            .okouComposerSurface(
                expansion = { 0f },
                fill = okou.composerFill,
            )
            .padding(horizontal = OkouSpace.xs),
    ) {
        content()
    }
}
