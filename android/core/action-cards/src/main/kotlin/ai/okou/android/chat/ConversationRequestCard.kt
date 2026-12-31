package ai.okou.android.chat

import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.ChatCardDefaults
import ai.okou.android.designsystem.components.content.LocalChatCardActions
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
            ChatCardDefaults.summaryHeight() + OkouSpace.sm + ChatCardDefaults.actionRowHeight(),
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
        Column(if (separateActions) Modifier else target) {
            ConversationResourceCardHeader(
                modifier =
                    (if (separateActions) target else Modifier).height(
                        ChatCardDefaults.summaryHeight(),
                    ),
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
                    if (onOpen != null)
                        ConversationResourceCardTrailingIcon(UiR.drawable.okou_ic_chevron_right)
                    else
                        Spacer(
                            Modifier.padding(start = ChatCardDefaults.trailingIconInset)
                                .width(OkouIconSize.inline),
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
                    Text(
                        detail,
                        minLines = detailLines,
                        maxLines = detailLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                Modifier.fillMaxWidth()
                    .padding(horizontal = OkouSpace.lg)
                    .padding(bottom = OkouSpace.sm)
                    .height(ChatCardDefaults.actionRowHeight()),
                contentAlignment = Alignment.CenterStart,
            ) {
                CompositionLocalProvider(LocalChatCardActions provides true, content = footer)
            }
        }
    }
}
