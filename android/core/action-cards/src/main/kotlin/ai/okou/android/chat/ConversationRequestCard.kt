package ai.okou.android.chat

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow

/** The URL carries only an ID. Every resolved kind must fit the same summary and action row. */
@Composable
fun Modifier.conversationRequestSize(): Modifier =
    fillMaxWidth()
        .conversationFrame()
        .height(
            // A localized mail retry can wrap at large text sizes, even on a single button.
            ChatCardDefaults.summaryHeight() +
                OkouSpace.sm +
                ChatCardDefaults.actionRowHeight(lines = ChatCardDefaults.detailLines()),
        )

@Composable
fun ConversationRequestFallback(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier.conversationRequestSize().verticalScroll(rememberScrollState()),
        contentAlignment = Alignment.CenterStart,
    ) {
        content()
    }
}

@Composable
fun ConversationRequestCard(
    title: String,
    @DrawableRes icon: Int,
    detail: String,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
    leading: (@Composable () -> Unit)? = null,
    onOpen: (() -> Unit)? = null,
    separateActions: Boolean = false,
    loading: (@Composable () -> Unit)? = null,
    footer: @Composable () -> Unit = {},
) {
    ConversationResourceCard(
        modifier.conversationRequestSize(),
        contentModifier =
            contentModifier.semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
        onClick = onOpen,
        headerOnly = separateActions,
    ) { target ->
        Column(Modifier.fillMaxSize()) {
            ConversationResourceCardHeader(
                modifier =
                    if (separateActions) target.height(ChatCardDefaults.summaryHeight())
                    else target.fillMaxSize(),
                leading =
                    leading
                        ?: {
                            Icon(
                                painterResource(icon),
                                null,
                                Modifier.size(OkouIconSize.inline),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                trailing = {
                    ConversationResourceCardTrailingIcon(
                        UiR.drawable.okou_ic_chevron_right,
                        visible = onOpen != null,
                    )
                },
            ) {
                if (loading != null) loading()
                else {
                    Text(
                        title,
                        style = ChatCardDefaults.titleStyle(),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val detailLines = ChatCardDefaults.detailLines()
                    if (detail.isNotBlank()) {
                        Text(
                            detail,
                            minLines = if (separateActions) detailLines else 1,
                            maxLines = detailLines,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    // A status belongs with the title. Only independent buttons need a row.
                    if (!separateActions) footer()
                }
            }
            if (separateActions)
                Box(
                    Modifier.fillMaxWidth()
                        .weight(1f)
                        .padding(horizontal = OkouSpace.lg)
                        .padding(bottom = OkouSpace.sm),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    CompositionLocalProvider(LocalChatCardActions provides true, content = footer)
                }
        }
    }
}
