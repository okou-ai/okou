package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.core.actioncards.R
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardActions
import ai.okou.android.designsystem.components.content.ChatCardSummary
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalSheet
import ai.okou.android.designsystem.components.content.OkouApprovalStatusRow
import ai.okou.android.designsystem.components.content.OkouApprovalTone
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.state.rememberSavedBoolean
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign

/**
 * One request in the transcript as iOS draws it: a summary card on one line budget ("status ·
 * subject"), so the transcript keeps its height through every state. Nothing is decided on the
 * card; the facts and the buttons are in the detail sheet it opens.
 *
 * A request that is reviewed in a sheet of its own, such as a form, passes [onOpen] and that sheet
 * opens instead of [sheet]. A null [sheet] with no [onOpen] leaves a card that cannot open.
 */
@Composable
fun ConversationApprovalCard(
    title: String,
    @DrawableRes icon: Int,
    status: String?,
    testTag: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    wrapsDetails: Boolean = false,
    focusRequester: FocusRequester? = null,
    enabled: Boolean = true,
    onOpen: (() -> Unit)? = null,
    leadingIcon: (@Composable () -> Unit)? = null,
    sheet: (@Composable (close: () -> Unit) -> Unit)? = null,
) {
    var showsDetails by rememberSavedBoolean()
    val interactive = LocalDestinationInteractive.current
    val latestInteractive by rememberUpdatedState(interactive)
    val opens = enabled && (onOpen != null || sheet != null)
    ChatCardSummary(
        title = title,
        icon = icon,
        subtitle = subtitle,
        status = status,
        modifier =
            modifier
                .fillMaxWidth()
                .conversationFrame()
                .testTag(testTag)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                .then(focusRequester?.let { Modifier.focusRequester(it) } ?: Modifier)
                .focusProperties { if (!interactive) canFocus = false },
        showsDisclosure = opens,
        wrapsDetails = wrapsDetails,
        leadingIcon = leadingIcon,
        onClick =
            if (opens) {
                {
                    if (latestInteractive) {
                        if (onOpen != null) onOpen() else showsDetails = true
                    }
                }
            } else null,
    )
    if (showsDetails && sheet != null) {
        // A reply that keeps growing scrolls the card away; its open sheet stays.
        val container = LocalPinnableContainer.current
        DisposableEffect(container) {
            val pin = container?.pin()
            onDispose { pin?.release() }
        }
        sheet { showsDetails = false }
    }
}

/** The detail sheet of a [ConversationApprovalCard]: grouped facts over the pinned [footer]. */
@Composable
fun ConversationApprovalSheet(
    title: String,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    dismissible: Boolean = true,
    footer: (@Composable ColumnScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    OkouApprovalSheet(
        title = title,
        closeLabel = stringResource(UiR.string.updates_close),
        onDismissRequest = onDismiss,
        modifier = modifier.testTag(ConversationApprovalSheetTag),
        dismissible = dismissible,
        footer = footer,
        content = content,
    )
}

const val ConversationApprovalSheetTag = "conversation_approval_sheet"

/** A request's status as the sheet's first section, with the glyph and color of its tone. */
@Composable
fun ConversationApprovalStatus(note: ActionStatusNote, modifier: Modifier = Modifier) {
    ConversationApprovalStatus(stringResource(note.labelRes), note.tone, modifier)
}

@Composable
fun ConversationApprovalStatus(
    message: String,
    tone: ConversationNoteTone,
    modifier: Modifier = Modifier,
) {
    OkouApprovalSection {
        OkouApprovalStatusRow(
            message = message,
            icon =
                if (tone == ConversationNoteTone.Success) UiR.drawable.okou_ic_circle_check
                else UiR.drawable.okou_ic_circle_alert,
            modifier =
                modifier.semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                },
            tone =
                when (tone) {
                    ConversationNoteTone.Muted -> OkouApprovalTone.Muted
                    ConversationNoteTone.Success -> OkouApprovalTone.Success
                    ConversationNoteTone.Warning -> OkouApprovalTone.Warning
                    ConversationNoteTone.Error -> OkouApprovalTone.Destructive
                },
        )
    }
}

/**
 * The pinned actions of a request's sheet: capsules sharing one row when every label fits,
 * otherwise stacked full width.
 */
@Composable
fun ConversationApprovalActions(content: @Composable () -> Unit) {
    ChatCardActions(Modifier.fillMaxWidth()) {
        CompositionLocalProvider(LocalChatCardActions provides false, content = content)
    }
}

/** Closes a sheet that has nothing left to decide. */
@Composable
fun ConversationApprovalDone(onClick: () -> Unit) {
    ConversationApprovalActions {
        OkouActionButton(
            label = stringResource(R.string.conversation_action_done),
            onClick = onClick,
            treatment = OkouActionTreatment.Outline,
        )
    }
}

/** Free text inside a sheet's section, such as the reason the agent gave. */
@Composable
fun ConversationApprovalText(text: String, modifier: Modifier = Modifier) {
    SelectionContainer {
        Text(
            text,
            modifier
                .fillMaxWidth()
                .heightIn(min = OkouControl.groupedRow)
                .wrapContentHeight()
                .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.md),
            style = MaterialTheme.typography.bodyLarge,
        )
    }
}

/** A muted line over a sheet's pinned actions, such as what happens after they are pressed. */
@Composable
fun ConversationApprovalNote(text: String) {
    Text(
        text,
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        style = MaterialTheme.typography.bodySmall,
    )
}
