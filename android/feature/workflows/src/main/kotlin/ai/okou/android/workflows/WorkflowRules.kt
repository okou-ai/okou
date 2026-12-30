package ai.okou.android.workflows

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant11
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant11EventConfig
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant11EventConfigEvent
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant11EventConfigProvider
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant11EventType
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant11Kind
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant12
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant12EventConfig
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant12EventConfigEvent
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant12EventConfigProvider
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant12EventType
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant12Kind
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant13
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant13EventConfig
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant13EventConfigEvent
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant13EventConfigProvider
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant13EventType
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant13Kind
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfig
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigEvent
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigProvider
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventType
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3Kind
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Event
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Provider
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant1
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant1Event
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant1Provider
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant2
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant2Event
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant2Provider
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant3
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant3Event
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant4EventConfigVariant3Provider
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant10
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant11
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant12
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant13
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant14
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant15
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant16
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant17
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant18
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant19
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant1ScheduleVariant1
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant2
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant4
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant5
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant6
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant7
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant8
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant9
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowDetailFileContentsItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.feature.workflows.R
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import java.util.Locale

internal enum class RuleSource(
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    val connector: String? = null,
) {
    Schedule(R.string.workflow_schedule, UiR.drawable.okou_ic_event),
    Chat(R.string.workflow_chat, UiR.drawable.okou_ic_chat_bubble),
    Gmail(R.string.workflow_gmail, UiR.drawable.okou_ic_mail, "gmail"),
    // The enable endpoint validates the workspace's GitHub App installation.
    Github(R.string.workflow_github, UiR.drawable.okou_ic_bolt),
    Calendar(R.string.workflow_calendar, UiR.drawable.okou_ic_event, "google-calendar"),
    Forms(R.string.workflow_forms, UiR.drawable.okou_ic_bolt, "google-forms"),
    Meet(R.string.workflow_meet, UiR.drawable.okou_ic_bolt, "google-meet"),
    Notion(R.string.workflow_notion, UiR.drawable.okou_ic_bolt, "notion"),
    Webhook(R.string.workflow_webhook, UiR.drawable.okou_ic_bolt);

    fun needsConnection(connected: Set<String>?): Boolean =
        connector != null && connected != null && connector !in connected
}

internal val WorkflowAutomation.source: RuleSource
    get() =
        when (this) {
            is WorkflowAutomationVariant1 -> RuleSource.Schedule
            is WorkflowAutomationVariant2 -> RuleSource.Chat
            is WorkflowAutomationVariant3,
            is WorkflowAutomationVariant4 -> RuleSource.Gmail
            is WorkflowAutomationVariant5,
            is WorkflowAutomationVariant6,
            is WorkflowAutomationVariant7,
            is WorkflowAutomationVariant8,
            is WorkflowAutomationVariant9,
            is WorkflowAutomationVariant10 -> RuleSource.Github
            is WorkflowAutomationVariant11,
            is WorkflowAutomationVariant12,
            is WorkflowAutomationVariant13 -> RuleSource.Calendar
            is WorkflowAutomationVariant14 -> RuleSource.Forms
            is WorkflowAutomationVariant15 -> RuleSource.Meet
            is WorkflowAutomationVariant16,
            is WorkflowAutomationVariant17,
            is WorkflowAutomationVariant18 -> RuleSource.Notion
            is WorkflowAutomationVariant19 -> RuleSource.Webhook
        }

internal val WorkflowAutomation.eventLabel: Int
    get() =
        when (this) {
            is WorkflowAutomationVariant1 -> R.string.workflow_schedule
            is WorkflowAutomationVariant2 -> R.string.workflow_chat_finished
            is WorkflowAutomationVariant3 -> R.string.workflow_mail_received
            is WorkflowAutomationVariant4 -> R.string.workflow_mail_labeled
            is WorkflowAutomationVariant5 -> R.string.workflow_github_deployed
            is WorkflowAutomationVariant6 -> R.string.workflow_github_commented
            is WorkflowAutomationVariant7 -> R.string.workflow_github_pr
            is WorkflowAutomationVariant8 -> R.string.workflow_github_reviewed
            is WorkflowAutomationVariant9 -> R.string.workflow_github_job
            is WorkflowAutomationVariant10 -> R.string.workflow_github_run
            is WorkflowAutomationVariant11 -> R.string.workflow_event_created
            is WorkflowAutomationVariant12 -> R.string.workflow_event_updated
            is WorkflowAutomationVariant13 -> R.string.workflow_event_cancelled
            is WorkflowAutomationVariant14 -> R.string.workflow_form_submitted
            is WorkflowAutomationVariant15 -> R.string.workflow_transcript
            is WorkflowAutomationVariant16 -> R.string.workflow_notion_child
            is WorkflowAutomationVariant17 -> R.string.workflow_notion_item
            is WorkflowAutomationVariant18 -> R.string.workflow_notion_updated
            is WorkflowAutomationVariant19 -> R.string.workflow_webhook
        }

internal fun WorkflowAutomation.needsConnection(connected: Set<String>?): Boolean =
    source.needsConnection(connected) ||
        when (this) {
            is WorkflowAutomationVariant11 -> warning?.name == "RECONNECT_REQUIRED"
            is WorkflowAutomationVariant12 -> warning?.name == "RECONNECT_REQUIRED"
            is WorkflowAutomationVariant13 -> warning?.name == "RECONNECT_REQUIRED"
            else -> false
        }

internal fun WorkflowAutomation.canEnable(connected: Set<String>?): Boolean =
    (source.connector == null || connected != null) && !needsConnection(connected)

// The detail endpoint already scopes the workflow to callers with access.
internal val WorkflowDetail.canAddAutomation: Boolean
    get() = official == null

// The workflow detail endpoint includes only the caller's automations.
internal fun WorkflowDetail.canManageAutomation(ruleId: String): Boolean = automations.any {
    it.id == ruleId && it.official == null
}

// Reviewed identity shared by the delete confirmation dialog and the model write boundary.
internal class WorkflowAutomationDeleteTarget(val workflowId: String, rule: WorkflowAutomation) {
    val ruleId: String = rule.id
    private val trigger: Any = rule.reviewedDeleteTrigger()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WorkflowAutomationDeleteTarget) return false
        return workflowId == other.workflowId && ruleId == other.ruleId && trigger == other.trigger
    }

    override fun hashCode(): Int {
        var result = workflowId.hashCode()
        result = 31 * result + ruleId.hashCode()
        result = 31 * result + trigger.hashCode()
        return result
    }

    override fun toString(): String =
        "WorkflowAutomationDeleteTarget(workflowId=$workflowId, ruleId=$ruleId)"
}

private fun WorkflowAutomation.reviewedDeleteTrigger(): Any =
    when (this) {
        is WorkflowAutomationVariant1 -> schedule
        is WorkflowAutomationVariant2 -> eventConfig
        is WorkflowAutomationVariant3 -> eventConfig
        // resolvedLabelId is lazily populated or cleared by the server during Gmail delivery.
        is WorkflowAutomationVariant4 -> eventConfig.copy(resolvedLabelId = null)
        is WorkflowAutomationVariant5 -> eventConfig
        is WorkflowAutomationVariant6 -> eventConfig
        is WorkflowAutomationVariant7 -> eventConfig
        is WorkflowAutomationVariant8 -> eventConfig
        is WorkflowAutomationVariant9 -> eventConfig
        is WorkflowAutomationVariant10 -> eventConfig
        is WorkflowAutomationVariant11 -> eventConfig
        is WorkflowAutomationVariant12 -> eventConfig
        is WorkflowAutomationVariant13 -> eventConfig
        is WorkflowAutomationVariant14 -> eventConfig
        is WorkflowAutomationVariant15 -> eventConfig
        is WorkflowAutomationVariant16 -> eventConfig
        is WorkflowAutomationVariant17 -> eventConfig
        is WorkflowAutomationVariant18 -> eventConfig
        is WorkflowAutomationVariant19 -> eventConfig
    }

internal fun WorkflowState.canEdit(editor: WorkflowEdit): Boolean {
    val detail = detail ?: return false
    return when (editor) {
        is WorkflowEdit.Instructions -> contentEditable
        is WorkflowEdit.File -> contentEditable && filesComplete
        is WorkflowEdit.Rule ->
            editor.id?.let(detail::canManageAutomation) ?: detail.canAddAutomation
    }
}

// Both the editor and the write boundary evaluate the draft against the current detail.
internal class WorkflowEditStatus(state: WorkflowState, editing: WorkflowEditSession) {
    val draft = editing.draft
    val detail = checkNotNull(state.detail)
    private val file = draft as? WorkflowEdit.File
    private val files = detail.files.orEmpty()
    val available = !state.writing && state.canEdit(draft)
    val pathError = file?.let { workflowPathError(it.path, files) }
    val fitsLimits = editing !is WorkflowEditSession.File || editing.fitsFileLimits(files)
    val replacement = file?.replacementIn(detail)
    val connectionRequired =
        (draft as? WorkflowEdit.Rule)?.blockingConnection(detail, state.connections)
    val canSave =
        available &&
            state.issue?.failure != WorkflowWriteFailure.UncertainCreate &&
            when (draft) {
                is WorkflowEdit.File ->
                    draft.differsFrom(replacement) && pathError == null && fitsLimits
                is WorkflowEdit.Instructions -> draft.canSave
                is WorkflowEdit.Rule -> draft.canSave && connectionRequired == null
            }
}

internal sealed interface WorkflowEdit {
    val changed: Boolean

    data class File(val target: WorkflowFileTarget, val text: String) : WorkflowEdit {
        constructor(path: String, text: String) : this(WorkflowFileTarget.New(path), text)

        constructor(
            file: WorkflowDetailFileContentsItem,
            text: String = file.content,
        ) : this(WorkflowFileTarget.Existing(file), text)

        val path
            get() = target.path

        override val changed
            get() =
                when (target) {
                    is WorkflowFileTarget.New -> path.isNotEmpty() || text.isNotEmpty()
                    is WorkflowFileTarget.Existing -> text != target.file.content
                    is WorkflowFileTarget.Conflict -> true
                }

        // An upload keeps its editable path even when it matches a confirmed file.
        fun replacementIn(detail: WorkflowDetail?) =
            if (target is WorkflowFileTarget.Existing) null
            else detail?.fileContents?.find { it.path == path }

        fun differsFrom(replacement: WorkflowDetailFileContentsItem?) =
            changed && text != replacement?.content

        override fun toString() = "WorkflowFile"
    }

    data class Instructions(
        val original: InstructionsFields,
        val value: InstructionsFields = original,
    ) : WorkflowEdit {
        override val changed
            get() = original != value

        val canSave
            get() = changed && value.valid

        fun updateRequest() = value.changesFrom(original)
    }

    data class Rule(
        val id: String?,
        val original: RuleFields,
        val value: RuleFields = original,
        val enabled: Boolean = false,
        val lastEventSource: EditableTrigger = EditableTrigger.Calendar,
    ) : WorkflowEdit {
        override val changed
            get() =
                when {
                    original.trigger != value.trigger -> true
                    value.trigger == EditableTrigger.Schedule ->
                        !original.schedule.matchesDraft(value.schedule)
                    value.trigger.source == RuleSource.Calendar ->
                        original.trimmedCalendarId != value.trimmedCalendarId
                    else ->
                        original.subject != value.subject ||
                            original.conditions != value.conditions ||
                            original.allMail != value.allMail
                }

        val canSave
            get() = (id == null || changed) && value.valid

        fun blockingConnection(detail: WorkflowDetail, connected: Set<String>?): RuleSource? {
            val source = value.trigger.source
            if (
                source.connector != null && (connected == null || source.needsConnection(connected))
            )
                return source
            return detail.automations
                .firstOrNull { it.id == id && !it.canEnable(connected) }
                ?.source
        }
    }
}

internal fun WorkflowEdit.File.updateConfirmed(
    detail: WorkflowDetail,
    keepInput: Boolean,
    contentEditable: Boolean,
): WorkflowEdit.File? {
    val files = detail.completeFiles() ?: return null
    if (target is WorkflowFileTarget.New) return takeIf { contentEditable }
    val current = files.find { it.path == path }
    if (!keepInput || current?.content == text) return current?.let { WorkflowEdit.File(it) }
    if (!contentEditable) return null
    if (target is WorkflowFileTarget.Existing && current == target.file) return this
    return copy(target = WorkflowFileTarget.Conflict(path))
}

internal const val WORKFLOW_DISPLAY_NAME_LIMIT = 256
internal const val WORKFLOW_PURPOSE_LIMIT = 1024
internal const val WORKFLOW_INSTRUCTION_LIMIT = 5 * 1024 * 1024
internal const val WORKFLOW_CALENDAR_ID_LIMIT = 1024

internal data class InstructionsFields(
    val title: String,
    val purpose: String,
    val instruction: String,
) {
    val valid
        get() =
            title.length <= WORKFLOW_DISPLAY_NAME_LIMIT &&
                title.isNotBlank() &&
                purpose.length <= WORKFLOW_PURPOSE_LIMIT &&
                instruction.length <= WORKFLOW_INSTRUCTION_LIMIT

    fun changesFrom(original: InstructionsFields) =
        UpdateWorkflowRequest(
            displayName = changedText(original.title, title),
            description = changedText(original.purpose, purpose),
            instruction = changedText(original.instruction, instruction),
        )
}

private fun changedText(before: String, after: String): CanonicalOptional<String?> =
    if (after == before) CanonicalOptional.Absent else CanonicalOptional.Present(after)

internal fun WorkflowDetail.editableInstructions() =
    WorkflowEdit.Instructions(
        original =
            InstructionsFields(
                workflowDisplayTitle(name, displayName),
                description.orEmpty(),
                instruction.orEmpty(),
            ),
    )

internal enum class EditableTrigger(val source: RuleSource) {
    Schedule(RuleSource.Schedule),
    Calendar(RuleSource.Calendar),
    CalendarUpdated(RuleSource.Calendar),
    CalendarCancelled(RuleSource.Calendar),
    Gmail(RuleSource.Gmail),
}

internal enum class RuleFrequency {
    Weekdays,
    Daily,
    Weekly,
    Monthly,
    Custom,
    Interval,
    Once,
}

internal data class RuleFields(
    val schedule: ScheduleFields,
    val trigger: EditableTrigger = EditableTrigger.Schedule,
    val subject: String = "",
    val conditions: Map<MailCondition, List<String>> = emptyMap(),
    val allMail: Boolean = false,
    val calendarId: String = "primary",
) {
    val trimmedCalendarId: String
        get() = calendarId.trim()

    val valid
        get() =
            when (trigger) {
                EditableTrigger.Schedule -> schedule.valid
                EditableTrigger.Gmail ->
                    if (allMail) subject.isEmpty() && conditions.isEmpty()
                    else
                        (subject.isNotBlank() || conditions.isNotEmpty()) &&
                            (subject.isEmpty() || subject.isNotBlank()) &&
                            conditions.values.all { terms ->
                                terms.isNotEmpty() && terms.all { it.isNotBlank() }
                            }
                EditableTrigger.Calendar,
                EditableTrigger.CalendarUpdated,
                EditableTrigger.CalendarCancelled ->
                    trimmedCalendarId.length in 1..WORKFLOW_CALENDAR_ID_LIMIT
            }

    fun createRequest(): CreateWorkflowAutomationRequest =
        when (trigger) {
            EditableTrigger.Schedule ->
                CreateWorkflowAutomationRequestVariant1(
                    schedule = checkNotNull(schedule.request).forCreation(),
                    enabled = false,
                )
            EditableTrigger.Gmail ->
                CreateWorkflowAutomationRequestVariant3(
                    CreateWorkflowAutomationRequestVariant3Kind.EVENT,
                    CreateWorkflowAutomationRequestVariant3EventType.GMAIL_NEW_MESSAGE,
                    CreateWorkflowAutomationRequestVariant3EventConfig(
                        CreateWorkflowAutomationRequestVariant3EventConfigProvider.GMAIL,
                        CreateWorkflowAutomationRequestVariant3EventConfigEvent.NEW_MESSAGE,
                        threadId = threadId,
                        match = createMatch(),
                    ),
                    enabled = false,
                )
            EditableTrigger.Calendar ->
                CreateWorkflowAutomationRequestVariant11(
                    CreateWorkflowAutomationRequestVariant11Kind.EVENT,
                    CreateWorkflowAutomationRequestVariant11EventType.GOOGLE_CALENDAR_EVENT_CREATED,
                    CreateWorkflowAutomationRequestVariant11EventConfig(
                        CreateWorkflowAutomationRequestVariant11EventConfigProvider.GOOGLE_CALENDAR,
                        CreateWorkflowAutomationRequestVariant11EventConfigEvent.EVENT_CREATED,
                        trimmedCalendarId,
                    ),
                    enabled = false,
                )
            EditableTrigger.CalendarUpdated ->
                CreateWorkflowAutomationRequestVariant12(
                    CreateWorkflowAutomationRequestVariant12Kind.EVENT,
                    CreateWorkflowAutomationRequestVariant12EventType.GOOGLE_CALENDAR_EVENT_UPDATED,
                    CreateWorkflowAutomationRequestVariant12EventConfig(
                        CreateWorkflowAutomationRequestVariant12EventConfigProvider.GOOGLE_CALENDAR,
                        CreateWorkflowAutomationRequestVariant12EventConfigEvent.EVENT_UPDATED,
                        trimmedCalendarId,
                    ),
                    enabled = false,
                )
            EditableTrigger.CalendarCancelled ->
                CreateWorkflowAutomationRequestVariant13(
                    CreateWorkflowAutomationRequestVariant13Kind.EVENT,
                    CreateWorkflowAutomationRequestVariant13EventType
                        .GOOGLE_CALENDAR_EVENT_CANCELLED,
                    CreateWorkflowAutomationRequestVariant13EventConfig(
                        CreateWorkflowAutomationRequestVariant13EventConfigProvider.GOOGLE_CALENDAR,
                        CreateWorkflowAutomationRequestVariant13EventConfigEvent.EVENT_CANCELLED,
                        trimmedCalendarId,
                    ),
                    enabled = false,
                )
        }

    fun updateRequest(): UpdateWorkflowAutomationRequest =
        when (trigger) {
            EditableTrigger.Schedule ->
                UpdateWorkflowAutomationRequestVariant1(
                    checkNotNull(schedule.request),
                )
            EditableTrigger.Gmail ->
                UpdateWorkflowAutomationRequestVariant2(
                    UpdateWorkflowAutomationRequestVariant2EventConfigVariant1(
                        UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Provider.GMAIL,
                        UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Event.NEW_MESSAGE,
                        threadId = threadId,
                        match = updateMatch(),
                    ),
                )
            EditableTrigger.Calendar ->
                UpdateWorkflowAutomationRequestVariant4(
                    UpdateWorkflowAutomationRequestVariant4EventConfigVariant1(
                        UpdateWorkflowAutomationRequestVariant4EventConfigVariant1Provider
                            .GOOGLE_CALENDAR,
                        UpdateWorkflowAutomationRequestVariant4EventConfigVariant1Event
                            .EVENT_CREATED,
                        trimmedCalendarId,
                    ),
                )
            EditableTrigger.CalendarUpdated ->
                UpdateWorkflowAutomationRequestVariant4(
                    UpdateWorkflowAutomationRequestVariant4EventConfigVariant2(
                        UpdateWorkflowAutomationRequestVariant4EventConfigVariant2Provider
                            .GOOGLE_CALENDAR,
                        UpdateWorkflowAutomationRequestVariant4EventConfigVariant2Event
                            .EVENT_UPDATED,
                        trimmedCalendarId,
                    ),
                )
            EditableTrigger.CalendarCancelled ->
                UpdateWorkflowAutomationRequestVariant4(
                    UpdateWorkflowAutomationRequestVariant4EventConfigVariant3(
                        UpdateWorkflowAutomationRequestVariant4EventConfigVariant3Provider
                            .GOOGLE_CALENDAR,
                        UpdateWorkflowAutomationRequestVariant4EventConfigVariant3Event
                            .EVENT_CANCELLED,
                        trimmedCalendarId,
                    ),
                )
        }
}

private val cronWhitespace = Regex("\\s+")

internal fun WorkflowAutomationVariant1ScheduleVariant1.calendarPreset(): ScheduleFields? {
    val parts = cronExpression.trim().split(cronWhitespace)
    if (parts.size != 5 || parts[3] != "*") return null
    val (minuteField, hourField, dayOfMonth, _, dayOfWeek) = parts
    val minute = minuteField.cronNumber(0..59) ?: return null
    val hour = hourField.cronNumber(0..23) ?: return null
    val fields =
        ScheduleFields(
            time = String.format(Locale.ROOT, "%02d:%02d", hour, minute),
            timezone = timezone,
            expression = cronExpression,
        )
    return when {
        dayOfMonth == "*" && dayOfWeek == "1-5" -> fields
        dayOfMonth == "*" && dayOfWeek == "*" -> fields.copy(frequency = RuleFrequency.Daily)
        dayOfMonth == "*" ->
            fields.copy(
                frequency = RuleFrequency.Weekly,
                weeklyDays = parseWeeklyDays(dayOfWeek) ?: return null,
            )
        dayOfWeek == "*" ->
            fields.copy(
                frequency = RuleFrequency.Monthly,
                monthDay = dayOfMonth.cronNumber(1..31) ?: return null,
            )
        else -> null
    }
}

private fun String.cronNumber(range: IntRange): Int? {
    if (any { it !in '0'..'9' }) return null
    return toIntOrNull()?.takeIf { it in range }
}

private fun parseWeeklyDays(field: String): Set<Int>? = buildSet {
    for (segment in field.split(',')) {
        val first = segment.substringBefore('-').cronNumber(0..7) ?: return null
        val last = segment.substringAfter('-').cronNumber(0..7) ?: return null
        if (last < first) return null
        for (day in first..last) add(if (day == 0) 7 else day)
    }
}

internal fun WorkflowAutomation.editableRule(timezone: String): WorkflowEdit.Rule? {
    if (official != null) return null
    val fields =
        when (this) {
            is WorkflowAutomationVariant1 ->
                schedule.scheduleFields(timezone)?.let { RuleFields(it) }
            is WorkflowAutomationVariant3 -> eventConfig.mailFields(timezone)
            is WorkflowAutomationVariant11 ->
                RuleFields(
                    trigger = EditableTrigger.Calendar,
                    schedule = ScheduleFields(timezone),
                    calendarId = eventConfig.calendarId,
                )
            is WorkflowAutomationVariant12 ->
                RuleFields(
                    trigger = EditableTrigger.CalendarUpdated,
                    schedule = ScheduleFields(timezone),
                    calendarId = eventConfig.calendarId,
                )
            is WorkflowAutomationVariant13 ->
                RuleFields(
                    trigger = EditableTrigger.CalendarCancelled,
                    schedule = ScheduleFields(timezone),
                    calendarId = eventConfig.calendarId,
                )
            else -> null
        }
    return fields?.let { WorkflowEdit.Rule(id, it, enabled = enabled) }
}
