package ai.okou.android.connectors

import ai.okou.android.OkouFilterChip
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormLayout
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameForm
import ai.okou.android.RenameTextField
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.connectors.R
import ai.okou.android.normalizedRenameName
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

internal enum class ConnectorAccountNamePreset(
    val key: String,
    @param:StringRes val labelRes: Int,
) {
    Primary("primary", R.string.connector_name_preset_primary),
    Secondary("secondary", R.string.connector_name_preset_secondary),
    Personal("personal", R.string.connector_name_preset_personal),
    Work("work", R.string.connector_name_preset_work),
    Customer("customer", R.string.connector_name_preset_customer),
    Company("company", R.string.connector_name_preset_company),
}

internal fun connectorAccountNamingForm(
    input: CharSequence,
    confirmedDisplayName: String?,
    enabled: Boolean,
    maxLength: Int?,
): RenameForm {
    val name = normalizedRenameName(input)
    val baseline = normalizedRenameName(confirmedDisplayName.orEmpty())
    val error =
        if (maxLength != null && name.length > maxLength) RenameFieldError.TooLong else null
    val canSave = enabled && name.isNotEmpty() && name != baseline && error == null
    return RenameForm(name = name, error = error, canSave = canSave)
}

@Composable
internal fun rememberConnectorAccountNamingSheetSpec(
    editor: ConnectorRenameEditor,
    connectorName: String,
    identity: String?,
    confirmedDisplayName: String?,
    canModify: Boolean,
    action: ConnectorAction?,
    save: (String) -> Unit,
    skip: () -> Unit,
    onRemoteNamed: () -> Unit,
    readFeedback: SnackbarHostState,
): ConnectorSheetSpec {
    val draft = editor.draft
    val saving = action?.busy == true
    val acknowledged = !saving && action?.result == ConnectorResult.Renamed
    val completing = acknowledged && editor.matchesSubmitted
    val locked = saving || completing
    val latestOnRemoteNamed by rememberUpdatedState(onRemoteNamed)
    LaunchedEffect(editor, confirmedDisplayName, saving, acknowledged) {
        if (!acknowledged) {
            if (!saving && !confirmedDisplayName.isNullOrBlank() && editor.isPristine) {
                latestOnRemoteNamed()
            } else {
                editor.receive(confirmedDisplayName.orEmpty(), readOnly = saving)
            }
        }
    }
    val form =
        connectorAccountNamingForm(
            input = draft.input.text,
            confirmedDisplayName = confirmedDisplayName,
            enabled = canModify && !locked,
            maxLength = CONNECTOR_ACCOUNT_NAME_LIMIT,
        )
    val tooLong = stringResource(R.string.connector_rename_too_long, CONNECTOR_ACCOUNT_NAME_LIMIT)
    val errorMessage =
        when (form.error) {
            RenameFieldError.TooLong -> tooLong
            RenameFieldError.Required,
            null -> null
        }
    val problem =
        action?.problem?.takeUnless {
            editor.submitted != null &&
                confirmedDisplayName != null &&
                editor.submitted == normalizedRenameName(confirmedDisplayName)
        }
    val saveFailureMessage = stringResource(UiR.string.chat_rename_save_failed)
    val feedback =
        when {
            problem == ConnectorProblem.Failed -> saveFailureMessage
            problem != null -> stringResource(connectorActionProblemMessage(problem))
            else -> null
        }
    val skipLabel = stringResource(R.string.connector_name_skip)
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val displayedIdentity = identity?.takeIf(String::isNotBlank)
    return ConnectorSheetSpec(
        title = stringResource(R.string.connector_name_prompt_title, connectorName),
        onDismiss = skip,
        contentKey = "name:${editor.accountId}",
        dismissible = !locked,
        feedback =
            SettingsSheetFeedback(
                readFeedback,
                SettingsSheetFeedbackPlacement.OutsidePanel,
                manageTimeout = false,
            ),
        actions = {
            OkouFormActions(
                cancelLabel = skipLabel,
                confirmLabel = if (locked) savingLabel else saveLabel,
                cancel = skip,
                confirm = { save(form.name) },
                confirmEnabled = form.canSave,
                modifier = Modifier.padding(top = OkouFormLayout.ActionGap),
                cancelEnabled = !locked,
                confirmLayoutLabels = listOf(saveLabel, savingLabel),
                keepConfirmFocusWhilePending = locked,
            )
        },
    ) {
        ConnectorAuthorizationAccount(displayedIdentity)
        Text(
            stringResource(R.string.connector_name_prompt_description),
            style = connectorFeedbackType(),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val message = errorMessage ?: feedback
        RenameTextField(
            draft.input,
            stringResource(R.string.connector_account_name),
            retainedSelection = { editor.focusedSelection },
            retainSelection = { editor.focusedSelection = it },
            // Keeping the field editable during save retains its IME session.
            readOnly = !canModify && !locked,
            message = message,
            hasError = message != null,
            supportReferences = listOf(tooLong, saveFailureMessage),
            submit = { if (form.canSave) save(form.name) },
            modifier = Modifier.testTag("connector-input"),
        )
        FlowRow(
            Modifier.fillMaxWidth().selectableGroup().testTag("connector-name-presets"),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val currentName = normalizedRenameName(draft.input.text)
            for (preset in ConnectorAccountNamePreset.entries) {
                val label = stringResource(preset.labelRes)
                OkouFilterChip(
                    selected = currentName == label,
                    onClick = { editor.applyPreset(label) },
                    label = { Text(label) },
                    modifier = Modifier.testTag("connector-name-preset-${preset.key}"),
                    enabled = canModify && !locked,
                    multiSelect = false,
                )
            }
        }
    }
}
