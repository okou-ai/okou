package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.canAdoptConfirmedForm
import ai.okou.android.replaceTextPreservingSelection
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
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
        private var baseline by mutableStateOf(initial)
        override val draft by
            derivedStateOf(structuralEqualityPolicy()) {
                baseline.copy(path = path.text.toString(), text = content.text.toString())
            }

        override fun receiveConfirmed(detail: WorkflowDetail, contentEditable: Boolean): Boolean =
            Snapshot.withMutableSnapshot {
                val current = draft
                if (contentEditable && current.changed && detail.completeFiles() == null)
                    return@withMutableSnapshot true
                val keep = !canAdoptConfirmedForm(current.changed, path, content)
                val latest =
                    current.updateConfirmed(detail, keep, contentEditable) as? WorkflowEdit.File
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
        private var suggestedTitle by mutableStateOf(initial.suggestedTitle)

        override val draft by
            derivedStateOf(structuralEqualityPolicy()) {
                WorkflowEdit.Instructions(
                    original = original,
                    suggestedTitle = suggestedTitle,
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
                val current = draft
                val keepInput = !canAdoptConfirmedForm(current.changed, title, purpose, instruction)
                val latest =
                    current.updateConfirmed(detail, keepInput, contentEditable)
                        as? WorkflowEdit.Instructions ?: return@withMutableSnapshot false
                original = latest.original
                suggestedTitle = latest.suggestedTitle
                if (!keepInput) {
                    title.replaceTextPreservingSelection(latest.value.title)
                    purpose.replaceTextPreservingSelection(latest.value.purpose)
                    instruction.replaceTextPreservingSelection(latest.value.instruction)
                }
                true
            }
    }

    class Rule(initial: WorkflowEdit.Rule) : WorkflowEditSession() {
        val subject = TextFieldState(initial.value.subject)
        val calendarId = TextFieldState(initial.value.calendarId)
        val expression = TextFieldState(initial.value.expression)
        val interval = TextFieldState(initial.value.interval)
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

        override val draft by
            derivedStateOf(structuralEqualityPolicy()) {
                options.copy(
                    value =
                        options.value.copy(
                            subject = subject.text.toString(),
                            expression = expression.text.toString(),
                            interval = interval.text.toString(),
                            conditions =
                                conditions.mapValues { (_, terms) ->
                                    terms.map { it.text.toString() }
                                },
                            calendarId = calendarId.text.toString(),
                        ),
                )
            }

        fun editOptions(change: (WorkflowEdit.Rule) -> WorkflowEdit.Rule) {
            options = change(options)
        }

        override fun receiveConfirmed(detail: WorkflowDetail, contentEditable: Boolean): Boolean =
            Snapshot.withMutableSnapshot {
                val current = draft
                val keepInput =
                    !canAdoptConfirmedForm(
                        current.hasRawInputChange,
                        subject,
                        calendarId,
                        expression,
                        interval,
                        *conditions.values.flatten().toTypedArray(),
                    )
                val latest =
                    current.updateConfirmed(detail, keepInput, contentEditable)
                        as? WorkflowEdit.Rule ?: return@withMutableSnapshot false
                val confirmed = latest.value
                options =
                    if (
                        !keepInput &&
                            latest.original != current.original &&
                            confirmed.trigger == EditableTrigger.Schedule
                    ) {
                        // A confirmed schedule supplies the date input for its own frequency.
                        latest.copy(
                            value =
                                confirmed.copy(
                                    weeklyDays =
                                        confirmed.weeklyDays.ifEmpty { current.value.weeklyDays },
                                    monthDay = confirmed.monthDay ?: current.value.monthDay,
                                ),
                        )
                    } else latest
                if (!keepInput) {
                    subject.replaceTextPreservingSelection(latest.value.subject)
                    expression.replaceTextPreservingSelection(latest.value.expression)
                    interval.replaceTextPreservingSelection(latest.value.interval)
                    conditions =
                        latest.value.conditions.mapValues { (condition, terms) ->
                            terms.mapIndexed { index, term ->
                                (conditions[condition]?.getOrNull(index) ?: TextFieldState()).also {
                                    it.replaceTextPreservingSelection(term)
                                }
                            }
                        }
                    calendarId.replaceTextPreservingSelection(latest.value.calendarId)
                }
                true
            }
    }
}
