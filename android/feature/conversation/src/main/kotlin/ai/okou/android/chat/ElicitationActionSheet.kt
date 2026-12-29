package ai.okou.android.chat

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.SettingsSheet
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.conversation.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.restoreFocusIfKeyboard
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

@Composable
internal fun ElicitationActionSheet(
    entry: FollowupState,
    editor: ElicitationEditor,
    model: ElicitationActionModel,
    onDismiss: () -> Unit = { model.dismiss(editor.request) },
) {
    val request = editor.request
    val payload = editor.payload
    val schema = payload.schema
    val inputs = editor.textInputs
    val fieldPositions =
        remember(request.resourceKey, schema.fields) {
            schema.fields.keys.associateWith { BringIntoViewRequester() }
        }
    val fieldFocus =
        remember(request.resourceKey, schema.fields) {
            schema.fields.keys.associateWith { FocusRequester() }
        }
    val validation = if (editor.showValidation) editor.validate() else null
    val issues = validation?.issues.orEmpty()
    val skipLabel =
        if (payload.isOptionalChatForm) stringResource(R.string.elicitation_skip_all) else null
    val locked = entry == FollowupState.Sending
    val submit = stringResource(R.string.elicitation_submit)
    val submitting = stringResource(UiR.string.okou_action_submitting)
    val questionLabels = chatAnswerLabels()
    SettingsSheet(
        title = payload.title ?: stringResource(R.string.elicitation_answer),
        onDismiss = onDismiss,
        modifier = Modifier.testTag("elicitation-action-sheet"),
        contentKey = request.resourceKey,
        dismissible = !locked,
        pinActions = true,
        animateSize = true,
        actionStatusHeight = okouFormFooterAllowance(),
        actions = {
            OkouFormFooter(
                statusLabels = elicitationFormStatusLabels,
                status = {
                    if (!locked) elicitationNote(entry)?.let { ConversationActionNote(it) }
                },
            ) {
                val skipAll =
                    skipLabel != null &&
                        (validation ?: editor.validate()).let {
                            it.issues.isEmpty() && it.content.isEmpty()
                        }
                Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.xs)) {
                    // Declining and cancelling answer the request too, so they close the form.
                    OkouFormActions(
                        cancelLabel = stringResource(R.string.elicitation_decline_answer),
                        confirmLabel =
                            when {
                                locked -> submitting
                                skipAll -> skipLabel
                                else -> submit
                            },
                        confirm = {
                            model.submit(request, labels = questionLabels, skipAll = skipAll)
                        },
                        cancel = {
                            onDismiss()
                            model.decline(request, labels = questionLabels)
                        },
                        confirmEnabled = entry.canSend,
                        cancelEnabled = entry.canSend,
                        confirmLayoutLabels = listOfNotNull(submit, skipLabel, submitting),
                        confirmPending = locked,
                    )
                    OkouActionButton(
                        label = stringResource(CardsR.string.conversation_action_cancel_request),
                        onClick = {
                            onDismiss()
                            model.cancelRequest(request, questionLabels)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = entry.canSend,
                        treatment = OkouActionTreatment.Text,
                    )
                }
            }
        },
    ) {
        ElicitationQuestion(payload)
        val inputMode = LocalInputModeManager.current
        LaunchedEffect(editor.validationAttempt) {
            if (editor.validationAttempt == 0) return@LaunchedEffect
            val firstInvalid =
                schema.fields.keys.firstOrNull { it in issues } ?: return@LaunchedEffect
            fieldPositions[firstInvalid]?.bringIntoView()
            val requester = fieldFocus.getValue(firstInvalid)
            if (firstInvalid in inputs) requester.requestFocus()
            else requester.restoreFocusIfKeyboard(inputMode)
        }
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            for ((name, field) in schema.fields) key(name) {
                ElicitationActionField(
                    key = name,
                    field = field,
                    value = editor.draft[name],
                    text = inputs[name]?.state,
                    writeIn = editor.writeIns[name],
                    required = name in schema.required,
                    enabled = entry.canSend,
                    issue = issues[name],
                    change = { model.edit(request, name, it) },
                    toggleOption = { option, checked ->
                        model.toggleOption(request, name, option, checked)
                    },
                    focusRequester = fieldFocus[name],
                    modifier =
                        fieldPositions[name]?.let { Modifier.bringIntoViewRequester(it) }
                            ?: Modifier,
                )
            }
        }
    }
}

private val elicitationFormStatusLabels = listOf(R.string.elicitation_write_failed)
