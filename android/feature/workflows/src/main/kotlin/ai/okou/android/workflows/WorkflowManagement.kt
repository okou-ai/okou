package ai.okou.android.workflows

import ai.okou.android.FormFieldValidation
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.NativeAboveLabelPadding
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFilterChip
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFieldSupport
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouOutlinedSelectionField
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsTrigger
import ai.okou.android.WorkspaceFilterRow
import ai.okou.android.WorkspaceFormPaneLayout
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant3
import ai.okou.android.api.parseApiTimestampMillis
import ai.okou.android.collectFocusedSelection
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouTimePickerDialog
import ai.okou.android.designsystem.components.statusandfeedback.OkouAttentionLabel
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.workflows.R
import ai.okou.android.formatShortDateTime
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.preferences.TimezoneSelectionSheet
import ai.okou.android.preferences.timezoneLabel
import ai.okou.android.preferences.timezoneOffsetLabel
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.rememberSystemTimeFormatRevision
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.restoreFormSelection
import ai.okou.android.workflowLabel
import ai.okou.android.workspaceDetailHorizontalInset
import android.icu.text.ListFormatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.then
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DatePickerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.text.DateFormatSymbols
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import java.util.TimeZone
import kotlin.time.Clock
import kotlin.time.toKotlinInstant
import kotlinx.coroutines.flow.first

@Composable
internal fun WorkflowRuleRow(
    workflowId: String,
    rule: WorkflowAutomation,
    namedSource: WorkflowEventSource?,
    state: WorkflowState,
    actionsEnabled: Boolean,
    timezone: String,
    onEdit: (WorkflowEdit.Rule) -> Unit,
    restoreEditorFocus: Boolean,
    onEditorFocusRestored: () -> Unit,
    onToggle: (WorkflowAutomation) -> Unit,
    onDelete: (WorkflowAutomationDeleteTarget) -> Boolean,
    onViewConnection: ((String, String?) -> Unit)?,
    restoreConnectionFocus: Boolean,
    onConnectionFocusRestored: () -> Unit,
) {
    val connectionRequired = rule.needsConnection(state.connections)
    val editable = remember(rule, timezone) { rule.editableRule(timezone) }
    val connector = rule.source.connector
    val canOpenConnection = connector != null && onViewConnection != null
    val toggle = state.toggles[rule.id]
    val pendingToggle = toggle?.takeUnless { it.phase == WorkflowTogglePhase.Failed }
    fun viewConnections() {
        if (connector != null) onViewConnection?.invoke(connector, rule.id)
    }
    WorkflowRuleContent(
        rule,
        namedSource,
        timezone,
        connectionRequired,
        feedback = {
            val failure = state.issue?.takeIf { it.ruleId == rule.id }?.failure
            when {
                toggle?.phase == WorkflowTogglePhase.Unconfirmed ->
                    WorkflowNotice(R.string.workflow_rule_unconfirmed)
                toggle?.phase == WorkflowTogglePhase.Failed ||
                    failure == WorkflowWriteFailure.Failed ->
                    WorkflowNotice(R.string.workflow_rule_change_failed)
                failure == WorkflowWriteFailure.Network ->
                    WorkflowNotice(R.string.workflow_rule_network_failed)
            }
        },
    ) { title ->
        val inputMode = LocalInputModeManager.current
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
                WorkflowTogglePhase.Submitting -> UiR.string.settings_saving
                WorkflowTogglePhase.Checking -> R.string.workflow_rule_checking
                WorkflowTogglePhase.Unconfirmed -> R.string.workflow_rule_unconfirmed
                else -> null
            }
        val returnToConnection = showSeparateConnection && canOpenConnection
        LaunchedWhenInteractive(
            returnToConnection,
            restoreConnectionFocus,
            toggleEnabled,
            restoreToggleFocus,
            actionsEnabled,
            state.writing,
        ) {
            if (restoreConnectionFocus) {
                val target = if (returnToConnection) recoveryFocus else toggleFocus
                if (target.restoreFocusIfKeyboard(inputMode)) onConnectionFocusRestored()
            } else if (restoreToggleFocus && toggleEnabled) {
                toggleFocus.restoreFocusIfKeyboard(inputMode)
            }
        }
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
        val enabled = actionsEnabled && !state.writing && pendingToggle == null
        if (editable != null)
            WorkflowEditorAction(
                UiR.string.okou_action_edit,
                enabled = enabled,
                restoreFocus = restoreEditorFocus,
                onFocusRestored = onEditorFocusRestored,
            ) {
                onEdit(editable)
            }
        val deleteTarget =
            remember(workflowId, rule) { WorkflowAutomationDeleteTarget(workflowId, rule) }
        var deleting by remember(deleteTarget) { mutableStateOf(false) }
        WorkflowOverflow(enabled, stringResource(R.string.workflow_actions, title)) { close ->
            listOf(
                WorkspaceMenuItem(
                    stringResource(R.string.workflow_delete_automation),
                    destructive = true,
                ) {
                    close()
                    deleting = true
                },
            )
        }
        if (deleting)
            WorkflowChangeDialog(
                state,
                stringResource(R.string.workflow_delete_automation),
                { deleting = false },
                { onDelete(deleteTarget) },
                enabled,
            ) {
                Text(stringResource(R.string.workflow_delete_rule_note, title))
                WorkflowEventDetails(rule, namedSource)
            }
    }
}

@Composable
internal fun WorkflowRuleContent(
    rule: WorkflowAutomation,
    namedSource: WorkflowEventSource?,
    timezone: String,
    connectionRequired: Boolean,
    showLastRun: Boolean = false,
    feedback: @Composable () -> Unit = {},
    actions: @Composable (String) -> Unit,
) {
    val okouColors = LocalOkouColors.current
    val status =
        stringResource(
            if (rule.enabled) R.string.workflow_enabled else R.string.workflow_rule_paused,
        )
    val badge =
        if (connectionRequired) stringResource(R.string.workflow_status_connection, status)
        else status
    Column(
        Modifier.fillMaxWidth()
            .padding(vertical = OkouSpace.md)
            .testTag("workflow_rule_${rule.id}"),
        verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
    ) {
        val scheduleZoneId = ruleScheduleZone(rule)
        val zone = remember(scheduleZoneId, timezone) { scheduleZone(scheduleZoneId ?: timezone) }
        val title = ruleTitle(rule, zone)
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
        val once =
            (rule as? WorkflowAutomationVariant1)?.schedule
                as? WorkflowAutomationVariant1ScheduleVariant3
        val nextRunAt = rule.nextRunAt?.takeIf { rule.enabled }
        // A repeated wall time can name two different runs. Use the same offset for
        // the row, its accessible action and the destructive confirmation.
        val zoneLabel = scheduleZoneId?.let { id ->
            val reference = once?.atTime ?: nextRunAt
            timezoneLabel(
                zone?.id ?: id,
                remember(reference) { reference?.let(::workflowTimeMillis) },
            )
        }
        val nextRun = nextRunAt?.let {
            stringResource(R.string.workflow_next_run, workflowTimestamp(it, zone))
        }
        if (zoneLabel != null) {
            val schedule =
                if (nextRun == null) stringResource(R.string.workflow_rule_timezone, zoneLabel)
                else "$nextRun · $zoneLabel"
            WorkflowSecondary(schedule, small = true)
        } else {
            WorkflowEventDetails(rule, namedSource)
            if (nextRun != null) WorkflowSecondary(nextRun, small = true)
        }
        if (showLastRun) {
            rule.lastRunAt?.let {
                WorkflowSecondary(
                    stringResource(R.string.workflow_last_run, workflowTimestamp(it, zone)),
                    small = true,
                )
            }
        }
        FlowRow(
            Modifier.padding(top = OkouSpace.xs),
            horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                if (connectionRequired) Modifier.fillMaxWidth() else Modifier,
                verticalArrangement = Arrangement.spacedBy(OkouSpace.xs),
            ) {
                Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    // As iOS marks "Reconnect required"; otherwise status green for a live
                    // automation and a quiet mark while paused. Amber stays for a primary commit.
                    if (connectionRequired) OkouAttentionLabel(badge)
                    else
                        WorkflowStatus(
                            badge,
                            if (rule.enabled) okouColors.success else okouColors.quietMark,
                        )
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
                feedback()
            }
            if (rule.official == null) {
                actions(if (once != null && zoneLabel != null) "$title · $zoneLabel" else title)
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
    onEdit: () -> Unit,
) {
    val actionFocus = rememberWorkflowReturnFocus(restoreFocus, enabled, onFocusRestored)
    WorkflowAction(
        stringResource(label),
        onEdit,
        Modifier.focusRequester(actionFocus),
        enabled = enabled,
    )
}

@Composable
private fun ruleTitle(rule: WorkflowAutomation, zone: ZoneId?): String =
    when (rule) {
        is WorkflowAutomationVariant1 -> {
            val preset =
                remember(rule.schedule) {
                    (rule.schedule as? WorkflowAutomationVariant1ScheduleVariant1)?.calendarPreset()
                }
            when (val schedule = rule.schedule) {
                is WorkflowAutomationVariant1ScheduleVariant1 ->
                    if (preset == null) schedule.cronExpression else scheduleTitle(preset)
                is WorkflowAutomationVariant1ScheduleVariant3 ->
                    stringResource(R.string.workflow_once) +
                        " · " +
                        workflowTimestamp(schedule.atTime, zone)
                is WorkflowAutomationVariant1ScheduleVariant2 ->
                    stringResource(R.string.workflow_interval_summary, schedule.intervalSeconds)
            }
        }
        else -> stringResource(rule.eventLabel)
    }

@Composable
private fun scheduleTitle(schedule: ScheduleFields): String =
    when (schedule.frequency) {
        RuleFrequency.Weekdays -> stringResource(R.string.workflow_weekday_schedule, schedule.time)
        RuleFrequency.Daily -> stringResource(R.string.workflow_daily_schedule, schedule.time)
        RuleFrequency.Weekly -> {
            val locale = LocalConfiguration.current.locales[0]
            val days =
                remember(locale, schedule.weeklyDays) {
                    val names = DateFormatSymbols.getInstance(locale).shortWeekdays
                    val selected = schedule.weeklyDays.sorted().map { names[it % 7 + 1] }
                    ListFormatter.getInstance(locale).format(selected)
                }
            stringResource(R.string.workflow_weekly_schedule, days, schedule.time)
        }
        RuleFrequency.Interval,
        RuleFrequency.Once,
        RuleFrequency.Custom -> error("Not a calendar preset")
        RuleFrequency.Monthly ->
            stringResource(
                R.string.workflow_monthly_schedule,
                checkNotNull(schedule.monthDay),
                schedule.time,
            )
    }

private fun ruleScheduleZone(rule: WorkflowAutomation): String? =
    when (val schedule = (rule as? WorkflowAutomationVariant1)?.schedule) {
        is WorkflowAutomationVariant1ScheduleVariant1 -> schedule.timezone
        is WorkflowAutomationVariant1ScheduleVariant3 -> schedule.timezone
        else -> null
    }

private fun workflowTimeMillis(time: String): Long? =
    try {
        parseApiTimestampMillis(time)
    } catch (_: ApiFailure.IncompatibleResponse) {
        null
    }

@Composable
private fun workflowTimestamp(time: String, zone: ZoneId?): String {
    // Keep the offset in the source timestamp when the device lacks this zone.
    if (zone == null) return time
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val revision = rememberSystemTimeFormatRevision()
    return remember(context, time, zone, locale, revision) {
        formatShortDateTime(
            context,
            locale,
            workflowTimeMillis(time) ?: return@remember time,
            TimeZone.getTimeZone(zone),
        )
    }
}

@Composable
internal fun WorkflowEditor(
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
    now: () -> kotlin.time.Instant = Clock.System::now,
) {
    val status = WorkflowEditStatus(state, editing)
    val editor = status.draft
    val horizontalPadding = workspaceDetailHorizontalInset(wide)
    val activeRule = editor as? WorkflowEdit.Rule
    val schedule = activeRule?.value?.takeIf { it.trigger == EditableTrigger.Schedule }?.schedule
    val once = schedule?.once
    val deadline = once?.instant?.toKotlinInstant()
    val onceError =
        when {
            schedule?.date == null || once == null -> null
            once.offsets.isEmpty() -> R.string.workflow_time_gap
            deadline == null -> R.string.workflow_time_overlap
            deadline <= rememberExpiryClock(listOf(deadline), now) -> R.string.workflow_future_time
            else -> null
        }
    val detail = status.detail
    val available = status.available
    val file = editor as? WorkflowEdit.File
    val readOnly = state.viewingFile
    val existing = status.replacement
    val connectionRequired = status.connectionRequired
    val connector = connectionRequired?.connector
    val showConnectionAction = connector != null && state.connections != null
    val connectionFeedback =
        state.connectionAccessFeedback().takeIf {
            activeRule?.value?.trigger?.source?.connector != null
        }
    val saveEnabled = status.canSave && onceError == null
    var confirmReplacement by
        remember(editing, file, existing, saveEnabled) { mutableStateOf(false) }
    if (confirmReplacement && existing != null && file != null) {
        OkouConfirmationDialog(
            title = stringResource(R.string.workflow_replace_file),
            confirm = stringResource(R.string.workflow_replace),
            onDismiss = { confirmReplacement = false },
            onConfirm = {
                confirmReplacement = false
                if (model.canEdit(editing)) model.save(file, replacing = existing)
            },
            destructive = true,
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(existing.path)
                SelectionContainer { Text(existing.content) }
            }
        }
    }
    val inputMode = LocalInputModeManager.current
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
        remember(editing, discarding, inputMode) {
            WorkflowFieldFocus(editing, discarding, restoreConnectionFocus, inputMode)
        }
    val issue = state.issue
    if (issue?.rejectedDraft != null) {
        LaunchedEffect(model, editing, issue) {
            snapshotFlow { editing.draft.hasSameInput(issue.rejectedDraft) }.first { !it }
            model.clearRejectedEdit(editing, issue)
        }
    }
    LaunchedWhenInteractive(
        showConnectionAction,
        saveEnabled,
        restoreConnectionFocus,
        restoreSaveFocus,
        state.writing,
    ) {
        if (restoreConnectionFocus) {
            val target =
                when {
                    showConnectionAction && onViewConnection != null -> recoveryFocus
                    saveEnabled -> saveFocus
                    else -> cancelFocus
                }
            if (target.restoreFocusIfKeyboard(inputMode)) onConnectionFocusRestored()
        } else if (restoreSaveFocus) {
            saveFocus.restoreFocusIfKeyboard(inputMode)
        }
    }
    WorkspaceFormPaneLayout(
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
                        is WorkflowEdit.File ->
                            if (readOnly) R.string.workflow_files
                            else if (editor.target is WorkflowFileTarget.New)
                                R.string.workflow_upload
                            else R.string.workflow_edit_file
                        is WorkflowEdit.Instructions -> R.string.workflow_edit_instructions
                        is WorkflowEdit.Rule ->
                            if (editor.id == null) R.string.workflow_add_automation
                            else R.string.workflow_edit_automation
                    }
                Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.sm)) {
                    Text(
                        stringResource(heading),
                        Modifier.semantics { heading() },
                        style = workflowDetailTitleStyle(),
                    )
                    if (activeRule != null)
                        WorkflowSecondary(
                            workflowDisplayTitle(detail.name, detail.displayName),
                            small = true,
                        )
                }
                when (editing) {
                    is WorkflowEditSession.File -> {
                        val draft = editing.draft
                        if (editing.path != null)
                            WorkflowField(
                                R.string.workflow_file_path,
                                editing.path,
                                available,
                                inputGuard,
                                fieldFocus,
                                validation =
                                    workflowValidation(
                                        256,
                                        stringResource(UiR.string.okou_field_required),
                                        normalize = ::workflowInputPath,
                                        invalidMessage =
                                            stringResource(
                                                status.pathError ?: R.string.workflow_invalid_path,
                                            ),
                                        accepts = {
                                            workflowPathError(it, detail.files.orEmpty()) == null
                                        },
                                    ),
                            )
                        else Text(draft.path)
                        if (readOnly) SelectionContainer { Text(draft.text) }
                        else {
                            WorkflowField(
                                R.string.workflow_content,
                                editing.content,
                                available,
                                inputGuard,
                                fieldFocus,
                                singleLine = false,
                                validation = workflowValidation(),
                            )
                            val limit = stringResource(R.string.workflow_file_limit)
                            Text(
                                limit,
                                modifier =
                                    Modifier.semantics { if (!status.fitsLimits) error(limit) },
                                style = MaterialTheme.typography.bodySmall,
                                color =
                                    if (status.fitsLimits)
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    else MaterialTheme.colorScheme.error,
                            )
                            if (!state.filesComplete)
                                WorkflowNotice(
                                    workflowLabel(
                                        R.string.workflow_files_missing,
                                        R.string.skill_files_missing,
                                    ),
                                )
                        }
                    }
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
                            workflowLabel(
                                R.string.workflow_instructions_heading,
                                R.string.skill_instructions_heading,
                            ),
                            editing.instruction,
                            available,
                            inputGuard,
                            fieldFocus,
                            singleLine = false,
                            validation = workflowValidation(WORKFLOW_INSTRUCTION_LIMIT),
                        )
                    }
                    is WorkflowEditSession.Rule -> {
                        WorkflowRuleFields(editing, available, model, inputGuard, fieldFocus)
                        if (onceError != null) WorkflowNotice(onceError)
                    }
                }
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth()
                .padding(horizontal = horizontalPadding, vertical = OkouSpace.sm),
            verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap),
        ) {
            if (connectionFeedback != null) WorkflowNotice(connectionFeedback)
            if (connectionRequired != null && state.connections != null) {
                Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
                    OkouAttentionLabel(
                        stringResource(
                            R.string.workflow_connect_to_save,
                            stringResource(connectionRequired.label),
                        ),
                    )
                }
            }
            if (!readOnly && activeRule == null && !state.contentEditable)
                WorkflowNotice(R.string.workflow_edit_unavailable)
            else WorkflowEditorWriteFeedback(editor, issue)
            if (readOnly) {
                OkouActionButton(
                    stringResource(UiR.string.settings_cancel),
                    onCancel,
                    Modifier.focusRequester(cancelFocus),
                    treatment = OkouActionTreatment.Text,
                )
            } else {
                val saveLabel = stringResource(UiR.string.instructions_save)
                val savingLabel = stringResource(UiR.string.settings_saving)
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
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = if (state.writing) savingLabel else saveLabel,
                    cancel = onCancel,
                    confirm = {
                        if (model.canEdit(editing)) {
                            if (existing != null) confirmReplacement = true
                            else model.save(editing.draft)
                        }
                    },
                    confirmEnabled = saveEnabled,
                    cancelEnabled = !state.writing,
                    confirmLayoutLabels = listOf(saveLabel, savingLabel),
                    confirmPending = state.writing,
                    cancelModifier = Modifier.focusRequester(cancelFocus),
                    confirmModifier =
                        Modifier.focusRequester(saveFocus)
                            .onFocusChanged { saveFocused.value = it.isFocused }
                            .testTag("workflow_save")
                            .then(pendingSemantics),
                    secondaryAction =
                        if (!showConnectionAction) null
                        else
                            ({
                                WorkflowAction(
                                    stringResource(R.string.workflow_view_connection),
                                    { onViewConnection?.invoke(connector) },
                                    Modifier.focusRequester(recoveryFocus).onFocusChanged {
                                        connectionFocused = it.isFocused
                                    },
                                    enabled = !state.writing && onViewConnection != null,
                                )
                            }),
                )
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
        is WorkflowEdit.File ->
            other is WorkflowEdit.File && path == other.path && text == other.text
        is WorkflowEdit.Instructions -> other is WorkflowEdit.Instructions && value == other.value
        is WorkflowEdit.Rule -> other is WorkflowEdit.Rule && id == other.id && value == other.value
    }

@Composable
private fun WorkflowEditorWriteFeedback(editor: WorkflowEdit, issue: WorkflowWriteIssue?) {
    val reservedLabel =
        when (editor) {
            is WorkflowEdit.File,
            is WorkflowEdit.Instructions ->
                workflowLabel(R.string.workflow_write_conflict, R.string.skill_write_conflict)
            is WorkflowEdit.Rule -> R.string.workflow_create_uncertain.takeIf { editor.id == null }
        }
    val message =
        when (issue?.failure) {
            WorkflowWriteFailure.UncertainCreate -> R.string.workflow_create_uncertain
            WorkflowWriteFailure.Conflict ->
                workflowLabel(R.string.workflow_write_conflict, R.string.skill_write_conflict)
            WorkflowWriteFailure.Network,
            WorkflowWriteFailure.Failed -> UiR.string.chat_rename_save_failed
            null -> null
        }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    val hidden = Modifier.clearAndSetSemantics {}.alpha(0f)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomEnd) {
        Text(stringResource(UiR.string.chat_rename_save_failed), hidden, style = style)
        if (reservedLabel != null) Text(stringResource(reservedLabel), hidden, style = style)
        if (message != null) {
            Text(
                stringResource(message),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color =
                    if (issue?.confirmedFailure == true) colors.error else colors.onSurfaceVariant,
                style = style,
            )
        }
    }
}

internal fun WorkflowState.connectionAccessFeedback(): Int? =
    UiR.string.connector_accounts_failed.takeIf {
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
            WorkflowScheduleFields(
                editing,
                fields.schedule,
                enabled,
                inputGuard,
                fieldFocus,
                selectFrequency = { if (model.canEdit(editing)) editing.selectFrequency(it) },
            ) { change ->
                if (model.canEdit(editing)) editing.editSchedule(change)
            }
        EditableTrigger.Gmail ->
            WorkflowMailFields(
                editing,
                fields,
                enabled,
                inputGuard,
                fieldFocus,
                model,
                ::editFields,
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
                        normalize = { it.trim() },
                    ),
            )
    }
    if (!editor.enabled) {
        WorkflowSecondary(stringResource(R.string.workflow_rule_stays_paused), small = true)
    }
}

@Composable
private fun WorkflowScheduleFields(
    editing: WorkflowEditSession.Rule,
    fields: ScheduleFields,
    enabled: Boolean,
    inputGuard: InputTransformation,
    fieldFocus: WorkflowFieldFocus,
    selectFrequency: (RuleFrequency) -> Unit,
    edit: ((ScheduleFields) -> ScheduleFields) -> Unit,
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
            selectFrequency(frequencies[chosen])
        }
        Box(Modifier.okouAnimateContentSize()) {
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
                RuleFrequency.Once ->
                    Column(Modifier.padding(top = OkouFormLayout.GroupGap)) {
                        WorkflowDate(fields.date, enabled, fieldFocus) { date ->
                            if (date != fields.date) {
                                edit { it.copy(date = date) }
                            }
                        }
                    }
                RuleFrequency.Weekdays,
                RuleFrequency.Interval,
                RuleFrequency.Custom,
                RuleFrequency.Daily -> Unit
            }
        }
        Column(
            Modifier.padding(top = OkouFormLayout.GroupGap),
            verticalArrangement = Arrangement.spacedBy(OkouFormLayout.GroupGap),
        ) {
            when (fields.frequency) {
                RuleFrequency.Custom ->
                    WorkflowField(
                        R.string.workflow_cron,
                        editing.expression,
                        enabled,
                        inputGuard,
                        fieldFocus,
                        validation =
                            workflowValidation(100, stringResource(UiR.string.okou_field_required)),
                    )
                RuleFrequency.Interval -> {
                    WorkflowField(
                        R.string.workflow_interval,
                        editing.interval,
                        enabled,
                        inputGuard,
                        fieldFocus,
                        validation =
                            workflowValidation(
                                requiredMessage = stringResource(UiR.string.okou_field_required),
                                invalidMessage = stringResource(R.string.workflow_duration_error),
                                accepts = { fields.copy(interval = it).intervalSeconds != null },
                            ),
                        numeric = true,
                    )
                    WorkflowChoice(
                        R.string.workflow_unit,
                        listOf(
                                R.string.workflow_seconds,
                                R.string.workflow_minutes,
                                R.string.workflow_hours,
                            )
                            .map { stringResource(it) },
                        fields.intervalUnit.ordinal,
                        enabled,
                        WorkflowRuleControl.Unit,
                        fieldFocus,
                    ) { index ->
                        edit { it.copy(intervalUnit = IntervalUnit.entries[index]) }
                    }
                    WorkflowSecondary(stringResource(R.string.workflow_interval_help), small = true)
                }
                else ->
                    WorkflowTime(fields.time, enabled, fieldFocus) { time ->
                        if (time != fields.time) {
                            edit { it.copy(time = time) }
                        }
                    }
            }
            if (fields.frequency != RuleFrequency.Interval)
                WorkflowTimezone(
                    fields.timezone,
                    enabled,
                    fieldFocus,
                    fields.once?.instant?.toEpochMilli(),
                ) { timezone ->
                    edit { it.copy(timezone = timezone) }
                }
            val offsets = fields.once?.offsets.orEmpty()
            if (offsets.size > 1) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    offsets.forEach { offset ->
                        OkouFilterChip(
                            selected = offset == fields.offset,
                            enabled = enabled,
                            label = { Text(timezoneOffsetLabel(offset)) },
                            onClick = { edit { it.copy(offset = offset) } },
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WorkflowDate(
    date: LocalDate?,
    enabled: Boolean,
    focus: WorkflowFieldFocus,
    pick: (LocalDate) -> Unit,
) {
    val locale = LocalLocale.current.platformLocale
    var showing by remember { mutableStateOf(false) }
    OkouOutlinedSelectionField(
        stringResource(R.string.workflow_date),
        date
            ?.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale))
            .orEmpty(),
        Modifier.workflowRuleControlFocus(WorkflowRuleControl.Date, focus),
        enabled = enabled,
        icon = UiR.drawable.okou_ic_event,
        onClick = {
            focus.rememberControl(WorkflowRuleControl.Date)
            showing = true
        },
    )
    if (showing && enabled && rememberDestinationResumed()) {
        val picker =
            remember(locale) {
                DatePickerState(
                    locale = locale,
                    initialSelectedDateMillis =
                        date
                            ?.takeIf { it.year in DatePickerDefaults.YearRange }
                            ?.atStartOfDay()
                            ?.toInstant(ZoneOffset.UTC)
                            ?.toEpochMilli(),
                )
            }
        DatePickerDialog(
            onDismissRequest = { showing = false },
            confirmButton = {
                OkouActionButton(
                    stringResource(android.R.string.ok),
                    onClick = {
                        picker.selectedDateMillis?.let {
                            pick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate())
                        }
                        showing = false
                    },
                    enabled = picker.selectedDateMillis != null,
                    treatment = OkouActionTreatment.Text,
                )
            },
            dismissButton = {
                OkouActionButton(
                    stringResource(UiR.string.settings_cancel),
                    onClick = { showing = false },
                    treatment = OkouActionTreatment.Text,
                )
            },
        ) {
            DatePicker(
                picker,
                title = null,
                headline = null,
                showModeToggle = false,
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        }
    }
}

@Composable
private fun WorkflowMailFields(
    editing: WorkflowEditSession.Rule,
    fields: RuleFields,
    enabled: Boolean,
    guard: InputTransformation,
    focus: WorkflowFieldFocus,
    model: WorkflowModel,
    edit: ((RuleFields) -> RuleFields) -> Unit,
) {
    if (!fields.allMail) {
        WorkflowField(
            R.string.workflow_match_subject,
            editing.subject,
            enabled,
            guard,
            focus,
            validation =
                workflowValidation(
                    requiredMessage =
                        if (fields.conditions.isEmpty() || fields.subject.isNotEmpty())
                            stringResource(R.string.workflow_subject_required)
                        else null,
                ),
        )
        if (fields.conditions.isNotEmpty())
            WorkflowSecondary(stringResource(R.string.workflow_mail_help), small = true)
        editing.conditions.forEach { (condition, terms) ->
            key(condition) {
                fun update(next: List<TextFieldState>) {
                    if (model.canEdit(editing)) editing.changeTerms(condition, next)
                }
                val label = condition.label()
                terms.forEachIndexed { index, input ->
                    key(input) {
                        WorkflowField(
                            condition.field.label,
                            input,
                            enabled,
                            guard,
                            focus,
                            validation =
                                workflowValidation(
                                    requiredMessage =
                                        stringResource(UiR.string.okou_field_required),
                                ),
                            labelText = if (terms.size == 1) label else "$label (${index+1})",
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OkouActionButton(
                                stringResource(R.string.workflow_remove),
                                { update(terms - input) },
                                enabled = enabled,
                                treatment = OkouActionTreatment.Text,
                            )
                            if (condition.operator.multiple && index == terms.lastIndex)
                                OkouActionButton(
                                    stringResource(R.string.workflow_add_term),
                                    { update(terms + TextFieldState()) },
                                    enabled = enabled,
                                    treatment = OkouActionTreatment.Text,
                                )
                        }
                    }
                }
            }
        }
        val options = mailOptions.filter { it !in editing.conditions }
        if (options.isNotEmpty())
            WorkflowChoice(
                R.string.workflow_add_condition,
                options.map { it.label() },
                null,
                enabled,
                WorkflowRuleControl.Condition,
                focus,
                placeholder = stringResource(R.string.workflow_choose_condition),
            ) { index ->
                if (model.canEdit(editing))
                    editing.changeTerms(options[index], listOf(TextFieldState()))
            }
    }
    if (fields.subject.isEmpty() && fields.conditions.isEmpty()) {
        OkouFilterChip(
            selected = fields.allMail,
            onClick = { edit { it.copy(allMail = !it.allMail) } },
            label = { Text(stringResource(R.string.workflow_all_mail)) },
            enabled = enabled,
            multiSelect = true,
        )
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
                OkouFilterChip(
                    selected = selected,
                    onClick = {
                        fieldFocus.rememberControl(control)
                        onToggle(day)
                    },
                    label = { Text(short[index], Modifier.clearAndSetSemantics {}) },
                    modifier =
                        Modifier.workflowRuleControlFocus(control, fieldFocus).semantics {
                            contentDescription = full[index]
                        },
                    enabled = enabled,
                    multiSelect = true,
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
            RuleFrequency.Custom -> R.string.workflow_cron
            RuleFrequency.Interval -> R.string.workflow_interval
            RuleFrequency.Once -> R.string.workflow_once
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

internal data class WorkflowValidation(
    val limit: Int?,
    val lengthMessage: String?,
    val requiredMessage: String?,
    val normalize: (CharSequence) -> CharSequence,
    val invalidMessage: String?,
    val accepts: (String) -> Boolean,
) {
    fun error(input: CharSequence): String? {
        val value = normalize(input)
        return when {
            requiredMessage != null && value.isBlank() -> requiredMessage
            limit != null && value.length > limit -> lengthMessage
            invalidMessage != null && !accepts(value.toString()) -> invalidMessage
            else -> null
        }
    }
}

@Composable
private fun workflowValidation(
    limit: Int? = null,
    requiredMessage: String? = null,
    normalize: (CharSequence) -> CharSequence = { it },
    invalidMessage: String? = null,
    accepts: (String) -> Boolean = { true },
): WorkflowValidation {
    val locale = LocalConfiguration.current.locales[0]
    val lengthMessage =
        if (limit == null) null
        else {
            val number = remember(locale) { NumberFormat.getIntegerInstance(locale) }
            val formatted = remember(number, limit) { number.format(limit) }
            stringResource(R.string.workflow_field_too_long, formatted)
        }
    return WorkflowValidation(
        limit,
        lengthMessage,
        requiredMessage,
        normalize,
        invalidMessage,
        accepts,
    )
}

private class WorkflowFieldFocus(
    private val editing: WorkflowEditSession,
    val discarding: Boolean,
    returningFromConnection: Boolean,
    private val inputMode: InputModeManager,
) {
    // Take a new restore target on reattachment or after dismissing the discard dialog.
    private var pending = editing.focusTarget.takeUnless { discarding || returningFromConnection }

    fun restore(input: TextFieldState, requester: FocusRequester, afterDiscard: Boolean): Boolean {
        val retained =
            (pending as? WorkflowEditSession.FocusTarget.Field)?.takeIf { it.field === input }
                ?: return false
        val restored =
            if (afterDiscard) requester.requestFocus()
            else requester.restoreFocusIfKeyboard(inputMode)
        if (restored) {
            input.restoreFormSelection(retained.range)
            pending = null
        }
        return restored
    }

    fun restoreControl(control: WorkflowRuleControl, requester: FocusRequester) {
        if ((pending as? WorkflowEditSession.FocusTarget.Control)?.control != control) return
        if (requester.restoreFocusIfKeyboard(inputMode)) pending = null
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
    val requester = remember { FocusRequester() }
    LaunchedWhenInteractive(control, fieldFocus) {
        if (!fieldFocus.discarding) fieldFocus.restoreControl(control, requester)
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
    numeric: Boolean = false,
    labelText: String? = null,
) {
    val title = labelText ?: stringResource(label)
    val baseHeight = if (singleLine) OutlinedTextFieldDefaults.MinHeight else 112.dp
    val disclosure = remember(input) { FormFieldValidation() }
    val transformation = remember(inputGuard, disclosure) { inputGuard.then(disclosure.trackEdits) }
    val errorMessage = if (disclosure.showError) validation.error(input.text) else null
    val requester = remember { FocusRequester() }
    var focused by remember { mutableStateOf(false) }
    OkouOutlinedTextField(
        state = input,
        label = title,
        modifier =
            Modifier.focusRequester(requester).onFocusChanged {
                if (focused && !it.isFocused && !fieldFocus.discarding) {
                    disclosure.blur { validation.error(input.text) != null }
                }
                focused = it.isFocused
            },
        enabled = enabled,
        supportingText = errorMessage,
        supportingReferences =
            listOfNotNull(
                validation.lengthMessage,
                validation.requiredMessage,
                validation.invalidMessage,
            ),
        isError = errorMessage != null,
        minInputHeight = baseHeight,
        inputTransformation = transformation,
        keyboardOptions =
            if (singleLine)
                KeyboardOptions(
                    imeAction = ImeAction.Done,
                    keyboardType = if (numeric) KeyboardType.Number else KeyboardType.Text,
                )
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
        lineLimits =
            if (singleLine) TextFieldLineLimits.SingleLine
            else TextFieldLineLimits.MultiLine(maxHeightInLines = 8),
    )
    val keyboard = LocalSoftwareKeyboardController.current
    val imeVisible = fieldFocus.discarding && WindowInsets.isImeVisible
    var keyboardBeforeDiscard by remember(input) { mutableStateOf<Boolean?>(null) }
    LaunchedWhenInteractive(input, fieldFocus) {
        if (fieldFocus.discarding) {
            keyboardBeforeDiscard = imeVisible
        } else {
            val visible = keyboardBeforeDiscard
            keyboardBeforeDiscard = null
            if (
                fieldFocus.restore(input, requester, afterDiscard = visible != null) &&
                    visible != null
            ) {
                if (visible) keyboard?.show() else keyboard?.hide()
            }
        }
    }
    LaunchedWhileInteractive(input, fieldFocus) {
        if (!fieldFocus.discarding) {
            input.collectFocusedSelection({ focused }) {
                fieldFocus.rememberSelection(input, it)
            }
        }
    }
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
        SettingsMenuTrigger(
            enabled = enabled,
            menu = { expanded, dismiss ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (!expanded) emptyList()
                        else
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
    atMillis: Long?,
    pick: (String) -> Unit,
) {
    val title = stringResource(UiR.string.settings_timezone)
    val selected = remember(current) { scheduleZone(current)?.id ?: current }
    Box {
        SettingsTrigger(
            enabled = enabled,
            content = { dismiss ->
                TimezoneSelectionSheet(
                    selected,
                    title,
                    dismiss,
                    onSelect = { timezone ->
                        fieldFocus.rememberControl(WorkflowRuleControl.Timezone)
                        if (timezone != selected) pick(timezone)
                    },
                    atMillis = atMillis,
                )
            },
        ) { trigger, open ->
            OkouOutlinedSelectionField(
                title,
                timezoneLabel(selected, atMillis),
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
    val title = stringResource(R.string.workflow_time)
    var showing by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) showing = false }
    if (showing && enabled) {
        val (hour, minute) = value.split(":").map(String::toInt)
        OkouTimePickerDialog(
            title = title,
            hour = hour,
            minute = minute,
            onDismiss = { showing = false },
            onPick = { pickedHour, pickedMinute ->
                fieldFocus.rememberControl(WorkflowRuleControl.Time)
                pick(String.format(Locale.ROOT, "%02d:%02d", pickedHour, pickedMinute))
                showing = false
            },
        )
    }
    OkouOutlinedSelectionField(
        title,
        value,
        Modifier.workflowRuleControlFocus(WorkflowRuleControl.Time, fieldFocus),
        enabled = enabled,
        icon = UiR.drawable.okou_ic_schedule,
        onClick = {
            fieldFocus.rememberControl(WorkflowRuleControl.Time)
            showing = true
        },
    )
}
