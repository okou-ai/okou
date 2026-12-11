package ai.okou.android.workflows

import ai.okou.android.FormFieldValidation
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.NativeAboveLabelPadding
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouFormLabel
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouMotion
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.R
import ai.okou.android.SettingsTrigger
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.WorkflowAutomation
import ai.okou.android.api.generated.WorkflowAutomationVariant1
import ai.okou.android.api.generated.WorkflowAutomationVariant11
import ai.okou.android.api.generated.WorkflowAutomationVariant12
import ai.okou.android.api.generated.WorkflowAutomationVariant13
import ai.okou.android.api.generated.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.WorkflowAutomationVariant1ScheduleVariant3
import ai.okou.android.api.generated.WorkflowAutomationVariant2
import ai.okou.android.api.generated.WorkflowAutomationVariant3
import ai.okou.android.api.generated.WorkflowAutomationVariant4
import ai.okou.android.api.generated.WorkflowDetail
import ai.okou.android.chat.chatTime
import ai.okou.android.collectFocusedSelection
import ai.okou.android.okouFormLabelHeight
import ai.okou.android.okouFormSupportingTextStyle
import ai.okou.android.preferences.TimezoneSelectionSheet
import ai.okou.android.preferences.timezoneLabel
import ai.okou.android.restoreFormSelection
import ai.okou.android.updateFocusOutline
import ai.okou.android.workspaceSearchFocusOutline
import android.app.TimePickerDialog
import android.icu.text.ListFormatter
import android.os.Build
import android.text.format.DateFormat as AndroidDateFormat
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldLabelPosition
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.DateFormat
import java.text.DateFormatSymbols
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil
import kotlinx.coroutines.flow.first

@Composable
internal fun WorkflowRuleRow(
    rule: WorkflowAutomation,
    state: WorkflowState,
    actionsEnabled: Boolean,
    timezone: String,
    onEdit: (WorkflowEdit.Rule, Boolean) -> Unit,
    restoreEditorFocus: Boolean,
    onEditorFocusRestored: () -> Unit,
    onToggle: (WorkflowAutomation) -> Unit,
    onViewConnection: ((String, String?) -> Unit)?,
    restoreConnectionFocus: Boolean,
    onConnectionFocusRestored: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val connectionRequired = rule.needsConnection(state.connections)
    val status =
        stringResource(
            if (rule.enabled) R.string.workflow_enabled else R.string.workflow_rule_paused,
        )
    val badge =
        if (connectionRequired) stringResource(R.string.workflow_status_connection, status)
        else status
    val badgeColor =
        when {
            connectionRequired -> colors.error
            rule.enabled -> MaterialTheme.colorScheme.primary
            else -> colors.onSurfaceVariant
        }
    val editable = remember(rule, timezone) { rule.editableRule(timezone) }
    val titleMinWidth = with(LocalDensity.current) { 16.sp.toDp() * 10 }
    val connector = rule.source.connector
    val canOpenConnection = connector != null && onViewConnection != null
    val toggle = state.toggles[rule.id]
    val pendingToggle = toggle?.takeUnless { it.phase == WorkflowTogglePhase.Failed }
    fun viewConnections() {
        if (connector != null) onViewConnection?.invoke(connector, rule.id)
    }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("workflow_rule_${rule.id}"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                ruleTitle(rule),
                Modifier.widthIn(min = titleMinWidth).weight(1f).semantics { heading() },
                style = workflowBodyStyle(),
                fontWeight = FontWeight.SemiBold,
            )
            Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                WorkflowStatus(badge, badgeColor)
            }
        }
        val scheduleZone = ruleScheduleZone(rule)
        val nextRun =
            rule.nextRunAt
                ?.takeIf { rule.enabled }
                ?.let {
                    stringResource(
                        R.string.workflow_next_run,
                        workflowTimestamp(it, scheduleZone ?: timezone),
                    )
                }
        if (scheduleZone != null) {
            val label = timezoneLabel(scheduleZone)
            val schedule =
                if (nextRun == null) stringResource(R.string.workflow_rule_timezone, label)
                else "$nextRun · $label"
            WorkflowSecondary(schedule, small = true)
        } else {
            when {
                rule is WorkflowAutomationVariant3 -> WorkflowGmailConditions(rule.eventConfig)
                rule.source == RuleSource.Github -> WorkflowGithubConditions(rule)
                else -> ruleDescription(rule)?.let { WorkflowSecondary(it, small = true) }
            }
            if (nextRun != null) WorkflowSecondary(nextRun, small = true)
        }
        if (connectionRequired) {
            WorkflowSecondary(
                stringResource(
                    if (rule.enabled) R.string.workflow_resume_provider
                    else R.string.workflow_connect_provider,
                    stringResource(rule.source.label),
                ),
                small = true,
            )
        }
        val failure = state.issue?.takeIf { it.ruleId == rule.id }?.failure
        when {
            toggle?.phase == WorkflowTogglePhase.Unconfirmed ->
                WorkflowNotice(R.string.workflow_rule_unconfirmed)
            toggle?.phase == WorkflowTogglePhase.Failed || failure == WorkflowWriteFailure.Failed ->
                WorkflowNotice(R.string.workflow_rule_change_failed)
            failure == WorkflowWriteFailure.Network ->
                WorkflowNotice(R.string.workflow_rule_network_failed)
        }
        if (rule.official == null) {
            val toggleFocus = remember { FocusRequester() }
            val recoveryFocus = remember { FocusRequester() }
            var connectionFocused by remember { mutableStateOf(false) }
            val showSeparateConnection = connectionRequired && rule.enabled
            val restoreToggleFocus = !showSeparateConnection && connectionFocused
            val needsRecovery = connectionRequired && !rule.enabled && pendingToggle == null
            val canToggle = rule.enabled || rule.canEnable(state.connections)
            val toggleEnabled =
                actionsEnabled &&
                    (pendingToggle != null ||
                        !state.writing && (if (needsRecovery) canOpenConnection else canToggle))
            val pendingStatus =
                when (pendingToggle?.phase) {
                    WorkflowTogglePhase.Submitting -> R.string.settings_saving
                    WorkflowTogglePhase.Checking -> R.string.workflow_rule_checking
                    WorkflowTogglePhase.Unconfirmed -> R.string.workflow_rule_unconfirmed
                    else -> null
                }
            val interactive = LocalDestinationInteractive.current
            LaunchedEffect(
                interactive,
                showSeparateConnection,
                restoreConnectionFocus,
                toggleEnabled,
            ) {
                if (!interactive) return@LaunchedEffect
                if (restoreConnectionFocus && actionsEnabled) {
                    val target =
                        if (showSeparateConnection && canOpenConnection) recoveryFocus
                        else if (toggleEnabled) toggleFocus else return@LaunchedEffect
                    if (target.requestFocus()) onConnectionFocusRestored()
                } else if (restoreToggleFocus && toggleEnabled) toggleFocus.requestFocus()
            }
            FlowRow(
                Modifier.padding(top = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showSeparateConnection)
                    WorkflowAction(
                        stringResource(R.string.workflow_view_connection),
                        ::viewConnections,
                        Modifier.focusRequester(recoveryFocus).onFocusChanged {
                            connectionFocused = it.isFocused
                        },
                        enabled = actionsEnabled && canOpenConnection && !state.writing,
                    )
                WorkflowAction(
                    stringResource(
                        when {
                            pendingToggle?.enabled == true -> R.string.workflow_enable
                            pendingToggle?.enabled == false -> R.string.workflow_pause
                            rule.enabled -> R.string.workflow_pause
                            needsRecovery -> R.string.workflow_view_connection
                            else -> R.string.workflow_enable
                        },
                    ),
                    {
                        if (needsRecovery) viewConnections()
                        else if (!state.writing && pendingToggle == null) onToggle(rule)
                    },
                    enabled = toggleEnabled,
                    pendingStatus = pendingStatus,
                    showPendingProgress = pendingToggle?.phase != WorkflowTogglePhase.Unconfirmed,
                    modifier =
                        Modifier.focusRequester(toggleFocus)
                            .then(
                                if (needsRecovery) Modifier
                                else Modifier.testTag("workflow_toggle_${rule.id}"),
                            ),
                )
                if (editable != null)
                    WorkflowEditorAction(
                        R.string.workflow_edit,
                        enabled = actionsEnabled && !state.writing && pendingToggle == null,
                        restoreFocus = restoreEditorFocus,
                        onFocusRestored = onEditorFocusRestored,
                    ) { focused ->
                        onEdit(editable, focused)
                    }
            }
        }
    }
}

@Composable
internal fun WorkflowEditorAction(
    label: Int,
    enabled: Boolean,
    restoreFocus: Boolean,
    onFocusRestored: () -> Unit,
    onEdit: (Boolean) -> Unit,
) {
    val actionFocus = rememberWorkflowReturnFocus(restoreFocus, enabled, onFocusRestored)
    WorkflowAction(
        stringResource(label),
        { onEdit(actionFocus.keyboardFocused) },
        actionFocus.modifier,
        enabled = enabled,
    )
}

@Composable
private fun ruleTitle(rule: WorkflowAutomation): String =
    when (rule) {
        is WorkflowAutomationVariant1 -> {
            val preset =
                remember(rule.schedule) {
                    (rule.schedule as? WorkflowAutomationVariant1ScheduleVariant1)?.calendarPreset()
                }
            if (preset == null) rule.scheduleSummary else scheduleTitle(preset)
        }
        is WorkflowAutomationVariant3 ->
            rule.eventConfig.match?.subject?.contains?.let {
                stringResource(R.string.workflow_mail_subject_contains, it)
            } ?: stringResource(rule.eventLabel)
        else -> stringResource(rule.eventLabel)
    }

@Composable
private fun scheduleTitle(schedule: RuleFields): String =
    when (schedule.frequency) {
        RuleFrequency.Weekdays -> stringResource(R.string.workflow_weekday_schedule, schedule.time)
        RuleFrequency.Daily -> stringResource(R.string.workflow_daily_schedule, schedule.time)
        RuleFrequency.Weekly -> {
            val locale = LocalConfiguration.current.locales[0]
            val days =
                remember(locale, schedule.weeklyDays) {
                    val names = DateFormatSymbols.getInstance(locale).shortWeekdays
                    val selected = schedule.weeklyDays.sorted().map { names[it % 7 + 1] }
                    if (Build.VERSION.SDK_INT >= 26)
                        ListFormatter.getInstance(locale).format(selected)
                    else selected.joinToString()
                }
            stringResource(R.string.workflow_weekly_schedule, days, schedule.time)
        }
        RuleFrequency.Monthly ->
            stringResource(
                R.string.workflow_monthly_schedule,
                checkNotNull(schedule.monthDay),
                schedule.time,
            )
    }

@Composable
private fun ruleDescription(rule: WorkflowAutomation): String? =
    when (rule) {
        is WorkflowAutomationVariant1 -> null
        is WorkflowAutomationVariant2 -> rule.eventConfig.outputPattern
        is WorkflowAutomationVariant4 -> rule.eventConfig.labelName
        is WorkflowAutomationVariant11 -> rule.eventConfig.calendarId
        is WorkflowAutomationVariant12 -> rule.eventConfig.calendarId
        is WorkflowAutomationVariant13 -> rule.eventConfig.calendarId
        else -> stringResource(rule.source.label)
    }

private fun ruleScheduleZone(rule: WorkflowAutomation): String? =
    when (val schedule = (rule as? WorkflowAutomationVariant1)?.schedule) {
        is WorkflowAutomationVariant1ScheduleVariant1 -> schedule.timezone
        is WorkflowAutomationVariant1ScheduleVariant3 -> schedule.timezone
        else -> null
    }

@Composable
private fun workflowTimestamp(time: String, timezone: String): String {
    val locale = LocalConfiguration.current.locales[0]
    return remember(time, timezone, locale) {
        try {
            DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale)
                .apply { timeZone = TimeZone.getTimeZone(timezone) }
                .format(Date(chatTime(time)))
        } catch (_: ApiFailure.IncompatibleResponse) {
            time
        }
    }
}

@Composable
internal fun WorkflowEditor(
    detail: WorkflowDetail,
    editing: WorkflowEditSession,
    state: WorkflowState,
    model: WorkflowModel,
    wide: Boolean,
    feedback: @Composable () -> Unit,
    discarding: Boolean,
    onCancel: () -> Unit,
    onViewConnection: ((String) -> Unit)?,
    restoreConnectionFocus: Boolean,
    onConnectionFocusRestored: () -> Unit,
) {
    val editor = editing.draft
    val horizontalPadding = workflowPaneHorizontalInset(wide)
    val colors = MaterialTheme.colorScheme
    val activeRule = editor as? WorkflowEdit.Rule
    val available = !state.writing && detail.canEdit(editor)
    val connectionRequired = activeRule?.blockingConnection(detail, state.connections)
    val connector = connectionRequired?.connector
    val showConnectionAction = connector != null && state.connections != null
    val connectionFeedback =
        state.connectionAccessFeedback().takeIf {
            activeRule?.value?.trigger?.source?.connector != null
        }
    val saveEnabled =
        available &&
            editor.canSave &&
            connectionRequired == null &&
            state.issue?.failure != WorkflowWriteFailure.UncertainCreate
    val saveFocus = remember { FocusRequester() }
    val saveFocused = remember { mutableStateOf(false) }
    val recoveryFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    var connectionFocused by remember { mutableStateOf(false) }
    val restoreSaveFocus = !showConnectionAction && saveEnabled && connectionFocused
    val inputGuard =
        remember(model, editing) {
            InputTransformation { if (!model.canEdit(editing)) revertAllChanges() }
        }
    val fieldFocus =
        remember(editing, discarding) {
            WorkflowFieldFocus(editing, discarding, restoreConnectionFocus)
        }
    val issue = state.issue
    if (issue?.rejectedDraft != null) {
        LaunchedEffect(model, editing, issue) {
            snapshotFlow { editing.draft.hasSameInput(issue.rejectedDraft) }.first { !it }
            model.clearRejectedEdit(editing, issue)
        }
    }
    val interactive = LocalDestinationInteractive.current
    LaunchedEffect(interactive, showConnectionAction, saveEnabled, restoreConnectionFocus) {
        if (!interactive) return@LaunchedEffect
        if (restoreConnectionFocus && !state.writing) {
            val target =
                when {
                    showConnectionAction && onViewConnection != null -> recoveryFocus
                    saveEnabled -> saveFocus
                    else -> cancelFocus
                }
            if (target.requestFocus()) onConnectionFocusRestored()
        } else if (restoreSaveFocus) {
            saveFocus.requestFocus()
        }
    }
    WorkflowPaneLayout(
        minimumBodyHeight = workflowEditorMinimumFieldHeight(),
        feedback = feedback,
        body = {
            Column(
                Modifier.fillMaxSize()
                    .testTag("workflow_editor_fields")
                    .verticalScroll(key(editing) { rememberScrollState() })
                    .padding(horizontal = horizontalPadding, vertical = OkouFormLayout.GroupGap),
                verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap),
            ) {
                val heading =
                    when (editor) {
                        is WorkflowEdit.Instructions -> R.string.workflow_edit_instructions
                        is WorkflowEdit.Rule ->
                            if (editor.id == null) R.string.workflow_add_automation
                            else R.string.workflow_edit_automation
                    }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        stringResource(heading),
                        Modifier.semantics { heading() },
                        style = MaterialTheme.typography.headlineSmall,
                    )
                    if (activeRule != null)
                        WorkflowSecondary(
                            workflowDisplayTitle(detail.name, detail.displayName),
                            small = true,
                        )
                }
                when (editing) {
                    is WorkflowEditSession.Instructions -> {
                        WorkflowField(
                            R.string.workflow_name,
                            editing.title,
                            available,
                            inputGuard,
                            fieldFocus,
                            validation =
                                workflowValidation(
                                    WORKFLOW_DISPLAY_NAME_LIMIT,
                                    stringResource(R.string.workflow_name_required),
                                ),
                        )
                        WorkflowField(
                            R.string.workflow_purpose,
                            editing.purpose,
                            available,
                            inputGuard,
                            fieldFocus,
                            validation = workflowValidation(WORKFLOW_PURPOSE_LIMIT),
                        )
                        WorkflowField(
                            R.string.workflow_instructions_heading,
                            editing.instruction,
                            available,
                            inputGuard,
                            fieldFocus,
                            singleLine = false,
                            validation = workflowValidation(WORKFLOW_INSTRUCTION_LIMIT),
                        )
                    }
                    is WorkflowEditSession.Rule ->
                        WorkflowRuleFields(editing, available, model, inputGuard, fieldFocus)
                }
            }
        },
    ) {
        HorizontalDivider()
        Column(
            Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 8.dp),
            horizontalAlignment = Alignment.End,
            verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap),
        ) {
            if (connectionFeedback != null) WorkflowNotice(connectionFeedback)
            if (connectionRequired != null && state.connections != null) {
                Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    WorkflowStatus(
                        stringResource(
                            R.string.workflow_connect_to_save,
                            stringResource(connectionRequired.label),
                        ),
                        colors.error,
                    )
                }
            }
            WorkflowEditorWriteFeedback(editor, issue?.failure)
            FlowRow(
                horizontalArrangement =
                    Arrangement.spacedBy(OkouFormLayout.ActionGap, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap),
            ) {
                OkouActionButton(
                    stringResource(R.string.workflow_cancel),
                    onCancel,
                    Modifier.focusRequester(cancelFocus)
                        .updateFocusOutline(
                            ButtonDefaults.textShape,
                            colors.onBackground,
                            keyboardOnly = true,
                        ),
                    enabled = !state.writing,
                    treatment = OkouActionTreatment.Text,
                )
                if (showConnectionAction) {
                    WorkflowAction(
                        stringResource(R.string.workflow_view_connection),
                        { onViewConnection?.invoke(connector) },
                        Modifier.focusRequester(recoveryFocus).onFocusChanged {
                            connectionFocused = it.isFocused
                        },
                        enabled = !state.writing && onViewConnection != null,
                    )
                }
                val saveLabel = stringResource(R.string.workflow_save)
                val savingLabel = stringResource(R.string.settings_saving)
                val pendingSemantics =
                    if (state.writing)
                        Modifier.clearAndSetSemantics {
                            // Keep the name and state on the same Android accessibility node.
                            contentDescription = saveLabel
                            stateDescription = savingLabel
                            role = Role.Button
                            focused = saveFocused.value
                            liveRegion = LiveRegionMode.Polite
                            disabled()
                        }
                    else Modifier
                WorkflowActionRipple(state.writing) {
                    OkouActionButton(
                        if (state.writing) savingLabel else saveLabel,
                        onClick = { if (model.canEdit(editing)) model.save(editing.draft) },
                        enabled = saveEnabled,
                        layoutLabels = listOf(saveLabel, savingLabel),
                        retainDisabledFocus = state.writing,
                        modifier =
                            Modifier.focusRequester(saveFocus)
                                .onFocusChanged { saveFocused.value = it.isFocused }
                                .updateFocusOutline(
                                    ButtonDefaults.shape,
                                    if (state.writing) colors.onBackground else colors.onPrimary,
                                    keyboardOnly = true,
                                    outlineInset = WorkflowFilledActionFocusInset,
                                )
                                .testTag("workflow_save")
                                .then(pendingSemantics),
                    )
                }
            }
        }
    }
}

@Composable
private fun workflowEditorMinimumFieldHeight(): Dp {
    val typography = MaterialTheme.typography
    val fieldPadding = OutlinedTextFieldDefaults.contentPaddingWithoutLabel()
    return with(LocalDensity.current) {
        val outlineHeight =
            maxOf(
                OutlinedTextFieldDefaults.MinHeight,
                typography.bodyLarge.lineHeight.toDp() +
                    fieldPadding.calculateTopPadding() +
                    fieldPadding.calculateBottomPadding(),
            )
        outlineHeight + typography.bodySmall.lineHeight.toDp() + NativeAboveLabelPadding
    }
}

private fun WorkflowEdit.hasSameInput(other: WorkflowEdit): Boolean =
    when (this) {
        is WorkflowEdit.Instructions -> other is WorkflowEdit.Instructions && value == other.value
        is WorkflowEdit.Rule -> other is WorkflowEdit.Rule && id == other.id && value == other.value
    }

@Composable
private fun WorkflowEditorWriteFeedback(editor: WorkflowEdit, failure: WorkflowWriteFailure?) {
    val reservedLabel =
        when (editor) {
            is WorkflowEdit.Instructions -> R.string.workflow_write_conflict
            is WorkflowEdit.Rule -> R.string.workflow_create_uncertain.takeIf { editor.id == null }
        }
    val message =
        when (failure) {
            WorkflowWriteFailure.UncertainCreate -> R.string.workflow_create_uncertain
            WorkflowWriteFailure.Conflict -> R.string.workflow_write_conflict
            WorkflowWriteFailure.Network,
            WorkflowWriteFailure.Failed -> R.string.workflow_write_failed
            null -> null
        }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    val hidden = Modifier.clearAndSetSemantics {}.alpha(0f)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomEnd) {
        Text(stringResource(R.string.workflow_write_failed), hidden, style = style)
        if (reservedLabel != null) Text(stringResource(reservedLabel), hidden, style = style)
        if (message != null) {
            Text(
                stringResource(message),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color =
                    if (failure == WorkflowWriteFailure.UncertainCreate) colors.onSurfaceVariant
                    else colors.error,
                style = style,
            )
        }
    }
}

internal fun WorkflowState.connectionAccessFeedback(): Int? =
    R.string.connector_accounts_failed.takeIf {
        connectionsFailure == WorkflowReadFailure.Unavailable
    }

@Composable
private fun WorkflowRuleFields(
    editing: WorkflowEditSession.Rule,
    enabled: Boolean,
    model: WorkflowModel,
    inputGuard: InputTransformation,
    fieldFocus: WorkflowFieldFocus,
) {
    val editor = editing.draft
    val fields = editor.value
    fun editFields(change: (RuleFields) -> RuleFields) {
        model.editRuleOptions(editing) { it.copy(value = change(it.value)) }
    }
    if (editor.id == null) {
        val mode =
            if (fields.trigger == EditableTrigger.Schedule) TriggerMode.Schedule
            else TriggerMode.Event
        val triggerLabel = stringResource(R.string.workflow_trigger)
        val triggerModifiers =
            TriggerMode.entries.associateWith {
                Modifier.workflowRuleControlFocus(WorkflowRuleControl.Trigger(it), fieldFocus)
            }
        WorkspaceFilterRow(
            TriggerMode.entries,
            mode,
            Role.RadioButton,
            label = {
                stringResource(
                    if (it == TriggerMode.Schedule) R.string.workflow_schedule
                    else R.string.workflow_event,
                )
            },
            modifier =
                Modifier.fillMaxWidth().semantics {
                    contentDescription = triggerLabel
                },
            optionModifier = triggerModifiers::getValue,
            enabled = enabled,
        ) {
            fieldFocus.rememberControl(WorkflowRuleControl.Trigger(it))
            if (it == mode) return@WorkspaceFilterRow
            model.editRuleOptions(editing) { rule ->
                when (it) {
                    TriggerMode.Schedule ->
                        rule.copy(
                            value = rule.value.copy(trigger = EditableTrigger.Schedule),
                            lastEventSource = rule.value.trigger,
                        )
                    TriggerMode.Event ->
                        rule.copy(value = rule.value.copy(trigger = rule.lastEventSource))
                }
            }
        }
        if (mode == TriggerMode.Event) {
            val sources = EditableTrigger.entries.filter { it != EditableTrigger.Schedule }
            WorkflowChoice(
                R.string.workflow_event_source,
                sources.map { stringResource(it.eventLabel) },
                sources.indexOf(fields.trigger),
                enabled,
                control = WorkflowRuleControl.EventSource,
                fieldFocus = fieldFocus,
            ) { chosen ->
                editFields { it.copy(trigger = sources[chosen]) }
            }
        }
    } else if (fields.trigger.source == RuleSource.Calendar) {
        WorkflowSecondary(stringResource(fields.trigger.eventLabel))
    }
    when (fields.trigger) {
        EditableTrigger.Schedule ->
            WorkflowScheduleFields(fields, enabled, fieldFocus, ::editFields)
        EditableTrigger.Gmail ->
            WorkflowField(
                R.string.workflow_match_subject,
                editing.subject,
                enabled,
                inputGuard,
                fieldFocus,
                validation =
                    workflowValidation(
                        requiredMessage = stringResource(R.string.workflow_subject_required),
                    ),
            )
        EditableTrigger.Calendar,
        EditableTrigger.CalendarUpdated,
        EditableTrigger.CalendarCancelled ->
            WorkflowField(
                R.string.workflow_calendar_id,
                editing.calendarId,
                enabled,
                inputGuard,
                fieldFocus,
                validation =
                    workflowValidation(
                        WORKFLOW_CALENDAR_ID_LIMIT,
                        stringResource(R.string.workflow_calendar_id_required),
                        trim = true,
                    ),
            )
    }
    WorkflowSecondary(
        stringResource(
            if (editor.enabled) R.string.workflow_rule_stays_enabled
            else R.string.workflow_rule_stays_paused,
        ),
        small = true,
    )
}

@Composable
private fun WorkflowScheduleFields(
    fields: RuleFields,
    enabled: Boolean,
    fieldFocus: WorkflowFieldFocus,
    edit: ((RuleFields) -> RuleFields) -> Unit,
) {
    val frequencies = RuleFrequency.entries
    Column {
        WorkflowChoice(
            R.string.workflow_frequency,
            frequencies.map { stringResource(it.label) },
            fields.frequency.ordinal,
            enabled,
            control = WorkflowRuleControl.Frequency,
            fieldFocus = fieldFocus,
        ) { chosen ->
            edit { it.copy(frequency = frequencies[chosen]) }
        }
        Box(Modifier.animateContentSize(OkouMotion.ContentSize)) {
            when (fields.frequency) {
                RuleFrequency.Weekly ->
                    WorkflowWeekdayField(
                        fields.weeklyDays,
                        enabled,
                        fieldFocus,
                        Modifier.padding(top = OkouFormLayout.GroupGap),
                    ) { day ->
                        edit {
                            val days = it.weeklyDays
                            it.copy(weeklyDays = if (day in days) days - day else days + day)
                        }
                    }
                RuleFrequency.Monthly ->
                    Column(Modifier.padding(top = OkouFormLayout.GroupGap)) {
                        WorkflowChoice(
                            R.string.workflow_day_of_month,
                            (1..31).map {
                                stringResource(R.string.workflow_day_of_month_option, it)
                            },
                            fields.monthDay?.minus(1),
                            enabled,
                            control = WorkflowRuleControl.DayOfMonth,
                            fieldFocus = fieldFocus,
                            placeholder = stringResource(R.string.workflow_choose_day),
                            showSelectedOnOpen = true,
                        ) { chosen ->
                            edit { it.copy(monthDay = chosen + 1) }
                        }
                        OkouFormFieldSupport(
                            stringResource(R.string.workflow_monthly_note),
                            MaterialTheme.colorScheme.onSurfaceVariant,
                            Modifier.padding(
                                top = OkouFormLayout.SupportingTextGap,
                                start = 16.dp,
                                end = 16.dp,
                            ),
                        )
                    }
                RuleFrequency.Weekdays,
                RuleFrequency.Daily -> Unit
            }
        }
        Column(
            Modifier.padding(top = OkouFormLayout.GroupGap),
            verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap),
        ) {
            WorkflowTime(fields.time, enabled, fieldFocus) { time -> edit { it.copy(time = time) } }
            WorkflowTimezone(fields.timezone, enabled, fieldFocus) { timezone ->
                edit { it.copy(timezone = timezone) }
            }
        }
    }
}

@Composable
private fun WorkflowWeekdayField(
    days: Set<Int>,
    enabled: Boolean,
    fieldFocus: WorkflowFieldFocus,
    modifier: Modifier,
    onToggle: (Int) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    val names = remember(locale) { DateFormatSymbols.getInstance(locale) }
    val short = remember(names) { names.shortWeekdays }
    val full = remember(names) { names.weekdays }
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(NativeAboveLabelPadding)) {
        Text(
            stringResource(R.string.workflow_days_of_week),
            Modifier.padding(horizontal = NativeAboveLabelPadding).semantics { heading() },
            style = MaterialTheme.typography.bodySmall,
            color = if (enabled) colors.onSurfaceVariant else colors.onSurface.copy(alpha = .38f),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for (day in 1..7) {
                val index = day % 7 + 1
                val selected = day in days
                val control = WorkflowRuleControl.Weekday(day)
                FilterChip(
                    selected = selected,
                    onClick = {
                        fieldFocus.rememberControl(control)
                        onToggle(day)
                    },
                    label = { Text(short[index], Modifier.clearAndSetSemantics {}) },
                    modifier =
                        Modifier.workflowRuleControlFocus(control, fieldFocus)
                            .workspaceSearchFocusOutline(FilterChipDefaults.shape)
                            .semantics { contentDescription = full[index] },
                    enabled = enabled,
                    leadingIcon = {
                        Box(Modifier.size(FilterChipDefaults.IconSize)) {
                            if (selected) Icon(painterResource(R.drawable.ic_check), null)
                        }
                    },
                )
            }
        }
    }
}

private val RuleFrequency.label: Int
    get() =
        when (this) {
            RuleFrequency.Weekdays -> R.string.workflow_weekdays
            RuleFrequency.Daily -> R.string.workflow_daily
            RuleFrequency.Weekly -> R.string.workflow_weekly
            RuleFrequency.Monthly -> R.string.workflow_monthly
        }

internal enum class TriggerMode {
    Schedule,
    Event,
}

private val EditableTrigger.eventLabel: Int
    get() =
        when (this) {
            EditableTrigger.Schedule -> error("Schedule has no event source")
            EditableTrigger.Gmail -> R.string.workflow_source_gmail
            EditableTrigger.Calendar -> R.string.workflow_source_calendar
            EditableTrigger.CalendarUpdated -> R.string.workflow_event_updated
            EditableTrigger.CalendarCancelled -> R.string.workflow_event_cancelled
        }

private data class WorkflowValidation(
    val limit: Int?,
    val lengthMessage: String?,
    val requiredMessage: String?,
    val trim: Boolean,
) {
    fun error(input: CharSequence): String? {
        val value = if (trim) input.trim() else input
        return when {
            requiredMessage != null && value.isBlank() -> requiredMessage
            limit != null && value.length > limit -> lengthMessage
            else -> null
        }
    }
}

@Composable
private fun workflowValidation(
    limit: Int? = null,
    requiredMessage: String? = null,
    trim: Boolean = false,
): WorkflowValidation {
    val locale = LocalConfiguration.current.locales[0]
    val lengthMessage =
        if (limit == null) null
        else {
            val formatted =
                remember(locale, limit) {
                    NumberFormat.getIntegerInstance(locale).format(limit)
                }
            stringResource(R.string.workflow_field_too_long, formatted)
        }
    return WorkflowValidation(limit, lengthMessage, requiredMessage, trim)
}

private class WorkflowFieldFocus(
    private val editing: WorkflowEditSession,
    val discarding: Boolean,
    returningFromConnection: Boolean,
) {
    // Take a new restore target on reattachment or after dismissing the discard dialog.
    private var pending = editing.focusTarget.takeUnless { discarding || returningFromConnection }

    fun restore(input: TextFieldState, requester: FocusRequester) {
        val retained =
            (pending as? WorkflowEditSession.FocusTarget.Field)?.takeIf { it.field === input }
                ?: return
        if (requester.requestFocus()) {
            input.restoreFormSelection(retained.range)
            pending = null
        }
    }

    fun restoreControl(control: WorkflowRuleControl, requester: FocusRequester) {
        val retained =
            (pending as? WorkflowEditSession.FocusTarget.Control)?.takeIf { it.control == control }
                ?: return
        if (requester.requestFocus()) pending = null
    }

    fun rememberSelection(input: TextFieldState, range: TextRange) {
        editing.rememberSelection(input, range)
    }

    fun rememberControl(control: WorkflowRuleControl) {
        editing.rememberControl(control)
    }
}

@Composable
private fun Modifier.workflowRuleControlFocus(
    control: WorkflowRuleControl,
    fieldFocus: WorkflowFieldFocus,
): Modifier {
    val interactive = LocalDestinationInteractive.current
    val requester = remember { FocusRequester() }
    LaunchedEffect(control, fieldFocus, interactive) {
        if (interactive && !fieldFocus.discarding) fieldFocus.restoreControl(control, requester)
    }
    return focusRequester(requester).onFocusChanged {
        if (it.isFocused) fieldFocus.rememberControl(control)
    }
}

@Composable
private fun WorkflowField(
    label: Int,
    input: TextFieldState,
    enabled: Boolean,
    inputGuard: InputTransformation,
    fieldFocus: WorkflowFieldFocus,
    singleLine: Boolean = true,
    validation: WorkflowValidation,
) {
    val title = stringResource(label)
    val baseHeight = if (singleLine) OutlinedTextFieldDefaults.MinHeight else 112.dp
    val disclosure = remember(input) { FormFieldValidation() }
    val transformation = remember(inputGuard, disclosure) { inputGuard.then(disclosure.trackEdits) }
    val errorMessage = if (disclosure.showError) validation.error(input.text) else null
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val requester = remember { FocusRequester() }
        var focused by remember { mutableStateOf(false) }
        val supportStyle = okouFormSupportingTextStyle()
        val labelHeight = okouFormLabelHeight(title, constraints.maxWidth)
        val supportHeight =
            workflowSupportingHeight(validation, errorMessage, supportStyle, constraints.maxWidth)
        OutlinedTextField(
            state = input,
            inputTransformation = transformation,
            modifier =
                Modifier.fillMaxWidth()
                    .heightIn(
                        min =
                            baseHeight +
                                OkouFormLayout.SupportingTextGap +
                                supportHeight +
                                labelHeight,
                    )
                    .focusRequester(requester)
                    .onFocusChanged {
                        if (focused && !it.isFocused && !fieldFocus.discarding) {
                            disclosure.blur { validation.error(input.text) != null }
                        }
                        focused = it.isFocused
                    }
                    .semantics {
                        contentDescription = title
                        if (errorMessage != null) error(errorMessage)
                    },
            enabled = enabled,
            labelPosition = TextFieldLabelPosition.Above(),
            label = { OkouFormLabel(title) },
            isError = errorMessage != null,
            lineLimits =
                if (singleLine) TextFieldLineLimits.SingleLine
                else TextFieldLineLimits.MultiLine(maxHeightInLines = 8),
            keyboardOptions =
                if (singleLine) KeyboardOptions(imeAction = ImeAction.Done)
                else KeyboardOptions.Default,
            onKeyboardAction =
                if (!singleLine) null
                else {
                    { performDefaultAction ->
                        val invalid = validation.error(input.text) != null
                        disclosure.confirm(invalid)
                        if (!invalid) performDefaultAction()
                    }
                },
            supportingText = {
                Box(Modifier.height(supportHeight).clipToBounds()) {
                    OkouFormFieldSupport(errorMessage, MaterialTheme.colorScheme.error)
                }
            },
        )
        val interactive = LocalDestinationInteractive.current
        LaunchedEffect(input, fieldFocus, interactive) {
            if (!interactive || fieldFocus.discarding) return@LaunchedEffect
            fieldFocus.restore(input, requester)
            input.collectFocusedSelection({ focused }) { fieldFocus.rememberSelection(input, it) }
        }
    }
}

@Composable
private fun workflowSupportingHeight(
    validation: WorkflowValidation,
    errorMessage: String?,
    style: TextStyle,
    fieldWidth: Int,
): Dp {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val reservedPixels =
        remember(measurer, density, style, validation.lengthMessage, validation.requiredMessage) {
            with(density) {
                // A localized fallback font can make one line taller than its nominal line height.
                val lengthLine =
                    validation.lengthMessage?.let { measurer.measure(it, style, maxLines = 1) }
                val requiredLine =
                    validation.requiredMessage?.let { measurer.measure(it, style, maxLines = 1) }
                maxOf(
                    ceil(style.lineHeight.toPx()).toInt(),
                    lengthLine?.size?.height ?: 0,
                    requiredLine?.size?.height ?: 0,
                )
            }
        }
    val errorPixels =
        remember(measurer, density, style, fieldWidth, errorMessage) {
            errorMessage?.let {
                // Material 3 adds 16 dp of supporting-text padding on each side.
                val textWidth =
                    with(density) { (fieldWidth - 2 * 16.dp.roundToPx()).coerceAtLeast(0) }
                measurer
                    .measure(it, style, constraints = Constraints(maxWidth = textWidth))
                    .size
                    .height
            } ?: 0
        }
    // The native outline's minimum includes its supporting slot. Keep both in sync while animating.
    return animateDpAsState(with(density) { maxOf(reservedPixels, errorPixels).toDp() }).value
}

@Composable
private fun WorkflowChoice(
    label: Int,
    options: List<String>,
    selected: Int?,
    enabled: Boolean,
    control: WorkflowRuleControl,
    fieldFocus: WorkflowFieldFocus,
    placeholder: String = "",
    showSelectedOnOpen: Boolean = false,
    pick: (Int) -> Unit,
) {
    val title = stringResource(label)
    Box {
        SettingsTrigger(
            enabled = enabled,
            content = { dismiss ->
                WorkspaceMenu(
                    items =
                        options.mapIndexed { index, option ->
                            WorkspaceMenuItem(option, selected = index == selected) {
                                dismiss()
                                fieldFocus.rememberControl(control)
                                if (index != selected) pick(index)
                            }
                        },
                    close = dismiss,
                    showSelectedOnOpen = showSelectedOnOpen,
                )
            },
        ) { trigger, open ->
            OkouOutlinedSelectionField(
                title,
                selected?.let(options::get) ?: placeholder,
                trigger.workflowRuleControlFocus(control, fieldFocus),
                enabled,
                onClick = {
                    fieldFocus.rememberControl(control)
                    open()
                },
            )
        }
    }
}

@Composable
private fun WorkflowTimezone(
    current: String,
    enabled: Boolean,
    fieldFocus: WorkflowFieldFocus,
    pick: (String) -> Unit,
) {
    val title = stringResource(R.string.workflow_timezone)
    Box {
        SettingsTrigger(
            enabled = enabled,
            content = { dismiss ->
                TimezoneSelectionSheet(current, title, dismiss) { timezone ->
                    fieldFocus.rememberControl(WorkflowRuleControl.Timezone)
                    pick(timezone)
                }
            },
        ) { trigger, open ->
            OkouOutlinedSelectionField(
                title,
                timezoneLabel(current),
                trigger
                    .workflowRuleControlFocus(WorkflowRuleControl.Timezone, fieldFocus)
                    .testTag("workflow_timezone"),
                enabled,
                onClick = {
                    fieldFocus.rememberControl(WorkflowRuleControl.Timezone)
                    open()
                },
            )
        }
    }
}

@Composable
private fun WorkflowTime(
    value: String,
    enabled: Boolean,
    fieldFocus: WorkflowFieldFocus,
    pick: (String) -> Unit,
) {
    val context = LocalContext.current
    val dark = LocalOkouDarkMode.current
    val latestPick by rememberUpdatedState(pick)
    val latestFieldFocus by rememberUpdatedState(fieldFocus)
    var showing by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) showing = false }
    if (showing && enabled && LocalDestinationInteractive.current) {
        DisposableEffect(context, dark) {
            val (hour, minute) = value.split(":").map(String::toInt)
            val theme =
                if (dark) android.R.style.Theme_Material_Dialog_Alert
                else android.R.style.Theme_Material_Light_Dialog_Alert
            val dialog =
                TimePickerDialog(
                    context,
                    theme,
                    { _, pickedHour, pickedMinute ->
                        latestFieldFocus.rememberControl(WorkflowRuleControl.Time)
                        latestPick(
                            String.format(Locale.ROOT, "%02d:%02d", pickedHour, pickedMinute),
                        )
                    },
                    hour,
                    minute,
                    AndroidDateFormat.is24HourFormat(context),
                )
            dialog.setOnDismissListener { showing = false }
            dialog.show()
            onDispose {
                dialog.setOnDismissListener(null)
                dialog.dismiss()
            }
        }
    }
    OkouOutlinedSelectionField(
        stringResource(R.string.workflow_time),
        value,
        Modifier.workflowRuleControlFocus(WorkflowRuleControl.Time, fieldFocus),
        enabled = enabled,
        icon = R.drawable.ic_schedule,
        onClick = {
            fieldFocus.rememberControl(WorkflowRuleControl.Time)
            showing = true
        },
    )
}
