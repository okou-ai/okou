package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.R
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.content.OkouApprovalDetailRow
import ai.okou.android.designsystem.components.content.OkouApprovalSection
import ai.okou.android.openWebLink
import ai.okou.android.web.LocalAuthenticatedWebOpener
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun ConversationHandoffCard(request: ConversationHandoff, modifier: Modifier) {
    val model = LocalConversationActionCards.current?.apkFinancialCards?.conversationHandoffs
    if (model == null) {
        ConversationActionWithoutModel(modifier)
        return
    }
    LifecycleResumeEffect(model, request) {
        model.activate(request)
        onPauseOrDispose { model.deactivate(request) }
    }
    val entry by
        remember(model, request) { model.observe(request) }
            .collectAsStateWithLifecycle(remember(model, request) { model.currentEntry(request) })
    val status = entry.result?.status
    val context = LocalContext.current
    val authenticatedWebOpener = LocalAuthenticatedWebOpener.current
    val onBrowserUnavailable = LocalConversationBrowserUnavailable.current
    val cardTitle = stringResource(R.string.handoff_plan_title)
    val notice =
        when {
            entry.busy -> ActionStatusNote(CardsR.string.conversation_action_checking)
            entry.failed -> ActionStatusNote(R.string.handoff_plan_check_failed)
            status == HandoffStatus.Unavailable ->
                ActionStatusNote(CardsR.string.conversation_action_unavailable_title)
            else -> null
        }
    val planLabel =
        when (entry.result?.tier) {
            "free",
            "limited-free-1" -> R.string.handoff_plan_free
            "pro" -> R.string.handoff_plan_pro
            "team" -> R.string.handoff_plan_team
            else -> null
        }
    val plan = planLabel?.let { stringResource(R.string.handoff_plan_current, stringResource(it)) }
    val buttonLabel = if (status == HandoffStatus.Open) R.string.handoff_plan_compare else null
    val loading = entry.busy && entry.result == null && !entry.failed
    ConversationApprovalCard(
        title = cardTitle,
        icon = UiR.drawable.okou_ic_coins,
        subtitle = plan,
        status =
            stringResource(
                when {
                    loading -> CardsR.string.conversation_approval_loading
                    notice != null -> notice.labelRes
                    else -> buttonLabel ?: CardsR.string.conversation_approval_waiting
                },
            ),
        testTag = "conversation_handoff",
        modifier = modifier,
        enabled = !loading,
    ) { close ->
        ConversationApprovalSheet(
            title = cardTitle,
            onDismiss = close,
            footer = {
                if (buttonLabel == null) {
                    ConversationApprovalDone(close)
                    return@ConversationApprovalSheet
                }
                ConversationApprovalActions {
                    OkouActionButton(
                        label = stringResource(buttonLabel),
                        onClick = {
                            if (
                                !openWebLink(
                                    context,
                                    request.url,
                                    authenticatedWebOpener,
                                    cardTitle,
                                )
                            ) {
                                // The conversation reports it, which the open sheet would cover.
                                close()
                                onBrowserUnavailable?.invoke()
                            }
                        },
                        enabled = !entry.busy,
                    )
                }
            },
        ) {
            notice?.let { ConversationApprovalStatus(it) }
            val service = request.url.toHttpUrlOrNull()?.host
            if (plan != null || service != null)
                OkouApprovalSection {
                    plan?.let { ConversationApprovalText(it) }
                    service?.let {
                        OkouApprovalDetailRow(
                            stringResource(CardsR.string.approval_service),
                            it,
                        )
                    }
                }
        }
    }
}
