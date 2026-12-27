package ai.okou.android.chat

import ai.okou.android.designsystem.components.statusandfeedback.OkouBanner
import ai.okou.android.designsystem.components.statusandfeedback.OkouBannerAction
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * iOS's stop notice above the composer. It stays until the run settles, because the run may still
 * be working and only the reader can decide what to do about it.
 */
@Composable
fun ConversationStopNotice(
    model: RunControlsModel,
    history: ConversationHistoryModel,
    threadId: String,
    modifier: Modifier = Modifier,
) {
    val controls = model.uiState.collectAsStateWithLifecycle()
    val read =
        remember(history, threadId) { history.observe(threadId) }.collectAsStateWithLifecycle()
    val output = history.output.state.collectAsStateWithLifecycle()
    val unconfirmed by
        remember(controls, read, output, threadId) {
            derivedStateOf {
                val state = controls.value
                val intent =
                    state.pending.lastOrNull {
                        val phase = state.phases[it.id]
                        it.threadId == threadId &&
                            it.kind == RunControlKind.Interrupt &&
                            (phase == RunControlPhase.Retryable ||
                                phase == RunControlPhase.RecheckingStop)
                    }
                intent?.id?.takeIf {
                    read.value.thread?.id == threadId &&
                        read.value.controlRunIds(output.value).lastOrNull() == intent.targetId &&
                        intent.targetId !in state.settledRuns[threadId].orEmpty()
                }
            }
        }
    val intentId = unconfirmed ?: return
    val enabled = controls.value.phases[intentId] == RunControlPhase.Retryable
    OkouBanner(
        stringResource(R.string.conversation_stop_unconfirmed),
        R.drawable.okou_ic_stop_circle,
        modifier
            .widthIn(max = ConversationContentMaxWidth)
            .padding(horizontal = ConversationPageInset)
            .padding(bottom = OkouSpace.xs)
            .testTag("conversation_stop_notice"),
    ) {
        OkouBannerAction(
            stringResource(R.string.conversation_stop_check),
            onClick = { model.checkStop(intentId) },
            enabled = enabled,
        )
        OkouBannerAction(
            stringResource(R.string.conversation_stop_again),
            onClick = { model.retry(intentId) },
            enabled = enabled,
        )
    }
}
