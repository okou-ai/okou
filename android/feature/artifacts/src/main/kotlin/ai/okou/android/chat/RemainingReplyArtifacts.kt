package ai.okou.android.chat

import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.core.media.R as MediaR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.ChatCardHeader
import ai.okou.android.designsystem.components.content.ChatCardSurface
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.designsystem.components.content.OkouApprovalSheet
import ai.okou.android.designsystem.components.content.OkouImageStack
import ai.okou.android.designsystem.components.content.OkouResultTile
import ai.okou.android.designsystem.components.listsandrows.OkouRowChevron
import ai.okou.android.designsystem.foundations.OkouControl
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import ai.okou.android.state.rememberSavedBoolean
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onVisibilityChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * The results of the collapsed steps, below the final answer, as iOS
 * `MessageRemainingArtifactsView`: one is its own card; several are a row of compact cards under
 * their count, or one stack when all of them are pictures, with a sheet that lists them all.
 */
@Composable
fun RemainingReplyArtifacts(
    cards: List<ReplyArtifact>,
    turnKey: String,
    actions: ChatArtifactActions,
    modifier: Modifier = Modifier,
) {
    if (cards.size < 2) {
        if (cards.isNotEmpty())
            Box(modifier) { MessageArtifactCard(cards.single(), turnKey, actions) }
        return
    }
    var showsAll by rememberSavedBoolean()
    val interactive by rememberUpdatedState(LocalDestinationInteractive.current)
    val open = { card: ReplyArtifact ->
        (actions.openInlineImage ?: actions.open)(card.link, card.turnFocusKey(turnKey))
    }
    val results = remember(cards) { cards.map { it to messageResult(it.link) } }
    val heading = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(
        modifier.fillMaxWidth().testTag("remaining-artifacts-rail"),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                stringResource(R.string.result_deliverables_count, cards.size),
                Modifier.weight(1f),
                style = heading,
                color = muted,
            )
            // The line keeps its text height; Compose extends the touch area to 48 dp around it.
            Text(
                stringResource(R.string.result_view_all),
                Modifier.testTag("remaining-artifacts-view-all").resultClick(OkouRadius.inline) {
                    if (interactive) showsAll = true
                },
                style = heading,
                color = muted,
            )
        }
        if (results.all { (_, result) -> result.kind == MessageResult.Kind.Image }) {
            RemainingPictures(cards, turnKey, actions) { if (interactive) open(cards.first()) }
        } else {
            Row(
                Modifier.pagerAwareHorizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            ) {
                for ((card, result) in results) {
                    key(card.identity) {
                        val focusKey = card.turnFocusKey(turnKey)
                        CompactResult(
                            card.displayTitle(null),
                            result,
                            Modifier.resultFocus(actions, focusKey),
                        ) {
                            if (interactive) open(card)
                        }
                    }
                }
            }
        }
    }
    if (showsAll) {
        RemainingArtifactsSheet(
            results,
            onDismiss = { showsAll = false },
            onSelect = {
                showsAll = false
                open(it)
            },
        )
    }
}

/** Several pictures as one stack; paging through the viewer returns focus to the stack. */
@Composable
private fun RemainingPictures(
    cards: List<ReplyArtifact>,
    turnKey: String,
    actions: ChatArtifactActions,
    open: () -> Unit,
) {
    val keys = remember(cards, turnKey) { cards.mapTo(mutableSetOf()) { it.turnFocusKey(turnKey) } }
    val label = pluralStringResource(MediaR.plurals.result_images, cards.size, cards.size)
    var visible by remember { mutableStateOf(false) }
    OkouImageStack(
        cards.size,
        Modifier.onVisibilityChanged(minFractionVisible = 0.01f) { visible = it }
            .resultFocus(actions, keys::contains)
            .resultClick(OkouRadius.chat, open)
            .semantics { contentDescription = label },
    ) { index ->
        OkouResultTile(
            rememberPictureState(cards[index].link, MessageResult.Kind.Image, actions, visible),
            isStacked = true,
        )
    }
}

@Composable
private fun CompactResult(
    title: String,
    result: MessageResult,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val previewLabel = stringResource(R.string.result_preview, title)
    ChatCardSurface(
        modifier.width(CompactResultWidth).semantics { onClick(previewLabel, null) },
        onClick = onClick,
    ) {
        ChatCardHeader(
            title,
            result.kind.icon,
            Modifier.padding(horizontal = OkouSpace.md, vertical = OkouSpace.ten),
            titleMaxLines = 1,
        ) {
            Text(result.detail(title), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RemainingArtifactsSheet(
    results: List<Pair<ReplyArtifact, MessageResult>>,
    onDismiss: () -> Unit,
    onSelect: (ReplyArtifact) -> Unit,
) {
    OkouApprovalSheet(
        title = stringResource(R.string.result_deliverables),
        closeLabel = stringResource(UiR.string.updates_close),
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("remaining-artifacts-sheet"),
    ) {
        OkouApprovalSection {
            for ((card, result) in results) {
                key(card.identity) {
                    RemainingArtifactRow(card.displayTitle(null), result) { onSelect(card) }
                }
            }
        }
    }
}

@Composable
private fun RemainingArtifactRow(title: String, result: MessageResult, onClick: () -> Unit) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = OkouControl.groupedRow)
            .clickable(
                onClickLabel = stringResource(R.string.result_preview, title),
                role = Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = OkouSpace.lg, vertical = OkouSpace.ten),
        horizontalArrangement = Arrangement.spacedBy(OkouSpace.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(OkouControl.rowLeadingSlot), contentAlignment = Alignment.Center) {
            Icon(
                painterResource(result.kind.icon),
                contentDescription = null,
                modifier = Modifier.size(OkouIconSize.inline),
                tint = muted,
            )
        }
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(ChatCardDefaults.detailGap),
        ) {
            Text(
                title,
                style = ChatCardDefaults.titleStyle(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                result.detail(title),
                style = ChatCardDefaults.detailStyle(),
                color = muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        OkouRowChevron()
    }
}

private val CompactResultWidth = 220.dp
