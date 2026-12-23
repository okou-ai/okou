package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.canAdoptConfirmedForm
import ai.okou.android.replaceTextPreservingSelection
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.text.TextRange

internal sealed interface WorkflowRuleControl {
    data class Trigger(val mode: TriggerMode) : WorkflowRuleControl

    data object EventSource : WorkflowRuleControl

    data object Frequency : WorkflowRuleControl

    data class Weekday(val day: Int) : WorkflowRuleControl

    data object DayOfMonth : WorkflowRuleControl

    data object Date : WorkflowRuleControl

    data object Unit : WorkflowRuleControl

    data object Condition : WorkflowRuleControl

    data object Time : WorkflowRuleControl

    data object Timezone : WorkflowRuleControl
}

/** Retains the native input across window changes and connector visits during one edit. */
internal sealed class WorkflowEditSession {
    abstract val draft: WorkflowEdit

    abstract fun receiveConfirmed(
        detail: WorkflowDetail,
        contentEditable: Boolean = detail.canManage,
    ): Boolean

    sealed interface FocusTarget {
        data class Field(val field: TextFieldState, val range: TextRange) : FocusTarget

        data class Control(val control: WorkflowRuleControl) : FocusTarget
    }

    var focusTarget: FocusTarget? = null
        private set

    fun rememberSelection(field: TextFieldState, range: TextRange) {
        focusTarget = FocusTarget.Field(field, range)
    }

    fun rememberControl(control: WorkflowRuleControl) {
        focusTarget = FocusTarget.Control(control)
    }

    class File(initial: WorkflowEdit.File) : WorkflowEditSession() {
        val path = TextFieldState(initial.path)
        val content = TextFieldState(initial.text)
        private val storedPath = initial.path.takeIf { initial.original != null }
        private var baseline by mutableStateOf(initial)
        override val draft by
            derivedStateOf(structuralEqualityPolicy()) {
                baseline.copy(path = targetPath(path.text), text = content.text.toString())
            }

        fun targetPath(input: CharSequence): String {
            val raw = input.toString()
            // A conflict clears the original text, but must not rename the stored file.
            if (raw == storedPath) return raw
            // Compose displays pasted CR as zero width and LF as a space in a single-line field.
            return raw.replace("\r", "").replace('\n', ' ').trim()
        }

        override fun receiveConfirmed(detail: WorkflowDetail, contentEditable: Boolean): Boolean =
            Snapshot.withMutableSnapshot {
                val current = draft
                if (contentEditable && current.changed && detail.completeFiles() == null)
                    return@withMutableSnapshot true
                val keep = !canAdoptConfirmedForm(current.changed, path, content)
                val latest =
                    current.updateConfirmed(detail, keep, contentEditable)
                        ?: return@withMutableSnapshot false
                baseline = latest
                if (!keep) content.replaceTextPreservingSelection(latest.text)
                true
            }
    }

    class Instructions(initial: WorkflowEdit.Instructions) : WorkflowEditSession() {
        val title = TextFieldState(initial.value.title)
        val purpose = TextFieldState(initial.value.purpose)
        val instruction = TextFieldState(initial.value.instruction)
        private var original by mutableStateOf(initial.original)

        override val draft by
            derivedStateOf(structuralEqualityPolicy()) {
                WorkflowEdit.Instructions(
                    original = original,
                    value =
                        InstructionsFields(
                            title.text.toString(),
                            purpose.text.toString(),
                            instruction.text.toString(),
                        ),
                )
            }

        override fun receiveConfirmed(detail: WorkflowDetail, contentEditable: Boolean): Boolean =
            Snapshot.withMutableSnapshot {
                if (!contentEditable) return@withMutableSnapshot false
                val latest = detail.editableInstructions().original
                // A command label can change while another field has unsaved input.
                fun TextFieldState.refresh(before: String, after: String) {
                    if (before != after && canAdoptConfirmedForm(!text.contentEquals(before), this))
                        replaceTextPreservingSelection(after)
                }
                title.refresh(original.title, latest.title)
                purpose.refresh(original.purpose, latest.purpose)
                instruction.refresh(original.instruction, latest.instruction)
                original = latest
                true
            }
    }

    class Rule(initial: WorkflowEdit.Rule) : WorkflowEditSession() {
        val subject = TextFieldState(initial.value.subject)
        val calendarId = TextFieldState(initial.value.calendarId)
        val expression =
            TextFieldState(
                if (initial.value.schedule.frequency == RuleFrequency.Custom)
                    initial.value.schedule.expression
                else "",
            )
        val interval = TextFieldState(initial.value.schedule.interval)
        var conditions by
            mutableStateOf(
                initial.value.conditions.mapValues { (_, terms) ->
                    terms.map { TextFieldState(it) }
                },
            )
            private set

        fun changeTerms(key: MailCondition, terms: List<TextFieldState>) {
            conditions = if (terms.isEmpty()) conditions - key else conditions + (key to terms)
        }

        private var options by mutableStateOf(initial)
        private var frequency by mutableStateOf(initial.value.schedule.frequency)
        private val schedules =
            mutableStateMapOf(
                frequency to ScheduleDraft(initial.original.schedule, initial.value.schedule),
            )

        override val draft by
            derivedStateOf(structuralEqualityPolicy()) {
                val fields = options.value
                val value =
                    when (fields.trigger) {
                        EditableTrigger.Schedule ->
                            fields.copy(
                                // The submitted zone belongs to the rule, even when the selected
                                // frequency started with a different zone.
                                schedule =
                                    schedules
                                        .getValue(frequency)
                                        .input
                                        .withConfirmedZone(options.original.schedule)
                                        .withEditorText(),
                            )
                        EditableTrigger.Calendar,
                        EditableTrigger.CalendarUpdated,
                        EditableTrigger.CalendarCancelled ->
                            fields.copy(calendarId = calendarId.text.toString())
                        EditableTrigger.Gmail ->
                            fields.copy(
                                subject = subject.text.toString(),
                                conditions =
                                    conditions.mapValues { (_, terms) ->
                                        terms.map { it.text.toString() }
                                    },
                            )
                    }
                options.copy(value = value)
            }

        private fun ScheduleFields.withEditorText() =
            when (frequency) {
                RuleFrequency.Custom -> copy(expression = this@Rule.expression.text.toString())
                RuleFrequency.Interval -> copy(interval = this@Rule.interval.text.toString())
                else -> this
            }

        fun editOptions(change: (WorkflowEdit.Rule) -> WorkflowEdit.Rule) {
            options = change(options)
        }

        fun selectFrequency(next: RuleFrequency) {
            if (next !in schedules) {
                val current = schedules.getValue(frequency).input
                schedules[next] =
                    ScheduleDraft(ScheduleFields(current.timezone, next, time = current.time))
            }
            frequency = next
        }

        fun editSchedule(change: (ScheduleFields) -> ScheduleFields) {
            val current = schedules.getValue(frequency)
            schedules[frequency] = current.edit(change(current.input))
        }

        override fun receiveConfirmed(detail: WorkflowDetail, contentEditable: Boolean): Boolean =
            Snapshot.withMutableSnapshot {
                val current = draft
                val id = current.id ?: return@withMutableSnapshot detail.canAddAutomation
                val latest =
                    detail.automations
                        .firstOrNull { it.id == id }
                        ?.editableRule(current.original.schedule.timezone)
                        ?: return@withMutableSnapshot false
                val confirmed = latest.original
                if (confirmed == current.original) {
                    options = options.copy(enabled = latest.enabled)
                    return@withMutableSnapshot true
                }
                val value =
                    when (confirmed.trigger) {
                        EditableTrigger.Schedule -> {
                            refreshSchedule(current, confirmed.schedule)
                            confirmed
                        }
                        EditableTrigger.Gmail -> refreshMail(current, confirmed)
                        else -> {
                            if (
                                canAdoptConfirmedForm(
                                    current.value.calendarId != current.original.calendarId,
                                    calendarId,
                                )
                            ) {
                                calendarId.replaceTextPreservingSelection(confirmed.calendarId)
                            }
                            confirmed
                        }
                    }
                options = latest.copy(value = value)
                true
            }

        private fun composing(frequency: RuleFrequency): Boolean =
            when (frequency) {
                RuleFrequency.Custom -> expression.composition != null
                RuleFrequency.Interval -> interval.composition != null
                else -> false
            }

        private fun refreshSchedule(current: WorkflowEdit.Rule, next: ScheduleFields) {
            // A clean editor follows a remote frequency change, even if that frequency
            // had an old draft. Otherwise merge only the incoming frequency's inputs.
            val follow =
                frequency != next.frequency &&
                    current.value.schedule.sameEditorInput(current.original.schedule) &&
                    !composing(frequency)
            val entry = schedules[next.frequency]
            val input =
                if (follow || entry == null) next
                else
                    entry.input
                        .withEditorText()
                        .refreshed(entry.baseline, next, composing(next.frequency))
            schedules[next.frequency] = ScheduleDraft(next, input)
            when (next.frequency) {
                RuleFrequency.Interval -> interval.replaceTextPreservingSelection(input.interval)
                RuleFrequency.Custom -> expression.replaceTextPreservingSelection(input.expression)
                else -> Unit
            }
            if (follow) frequency = next.frequency
        }

        private fun refreshMail(current: WorkflowEdit.Rule, confirmed: RuleFields): RuleFields {
            val local = current.value
            val before = current.original
            if (local.allMail && !before.allMail) return local

            val adoptSubject = canAdoptConfirmedForm(local.subject != before.subject, subject)
            if (adoptSubject) subject.replaceTextPreservingSelection(confirmed.subject)
            var edited = current.changed || !adoptSubject
            val merged = conditions.toMutableMap()
            for (key in before.conditions.keys + confirmed.conditions.keys) {
                val inputs = conditions[key].orEmpty()
                if (
                    local.conditions[key] != before.conditions[key] ||
                        inputs.any { it.composition != null }
                ) {
                    edited = true
                    continue
                }
                val terms = confirmed.conditions[key]
                if (terms == null) merged.remove(key)
                else
                    merged[key] = terms.mapIndexed { index, term ->
                        (inputs.getOrNull(index) ?: TextFieldState()).also {
                            it.replaceTextPreservingSelection(term)
                        }
                    }
            }
            conditions = merged
            return confirmed.copy(allMail = confirmed.allMail && !edited)
        }
    }
}
