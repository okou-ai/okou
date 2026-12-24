package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigMatch
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigMatchBody
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigMatchCc
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigMatchFrom
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigMatchSubject
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequestVariant3EventConfigMatchTo
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Match
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchBody
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchCc
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchFrom
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchSubject
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchTo
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfig
import ai.okou.android.api.generated.workflows.WorkflowAutomationVariant3EventConfigMatch
import ai.okou.android.feature.workflows.R

internal enum class MailField(val label: Int) {
    From(R.string.workflow_mail_field_from),
    To(R.string.workflow_mail_field_to),
    Cc(R.string.workflow_mail_field_cc),
    Subject(R.string.workflow_mail_field_subject),
    Body(R.string.workflow_mail_field_body),
    Thread(R.string.workflow_mail_thread_id),
}

internal enum class MailOperator(val label: Int, val multiple: Boolean = false) {
    Contains(R.string.workflow_mail_match_contains),
    AnyOf(R.string.workflow_mail_match_contains_any, true),
    Excludes(R.string.workflow_mail_match_excludes),
    ExcludesAny(R.string.workflow_mail_match_excludes_all_terms, true),
    Exact(R.string.workflow_mail_thread_id),
}

internal data class MailCondition(val field: MailField, val operator: MailOperator)

private val subjectCondition = MailCondition(MailField.Subject, MailOperator.Contains)
internal val threadCondition = MailCondition(MailField.Thread, MailOperator.Exact)

internal val mailOptions =
    MailField.entries.flatMap { field ->
        if (field == MailField.Thread) listOf(threadCondition)
        else
            MailOperator.entries
                .filter {
                    it != MailOperator.Exact &&
                        !(field == MailField.Subject && it == MailOperator.Contains)
                }
                .map { MailCondition(field, it) }
    }

internal fun WorkflowAutomationVariant3EventConfig.mailConditions():
    Map<MailCondition, List<String>> = mailConditions(threadId, match)

internal fun mailConditions(
    threadId: String?,
    match: WorkflowAutomationVariant3EventConfigMatch?,
): Map<MailCondition, List<String>> {
    val conditions = mutableMapOf<MailCondition, List<String>>()
    fun add(
        field: MailField,
        contains: String?,
        any: List<String>?,
        excludes: String?,
        excludesAny: List<String>?,
    ) {
        if (contains != null)
            conditions[MailCondition(field, MailOperator.Contains)] = listOf(contains)
        if (any != null) conditions[MailCondition(field, MailOperator.AnyOf)] = any
        if (excludes != null)
            conditions[MailCondition(field, MailOperator.Excludes)] = listOf(excludes)
        if (excludesAny != null)
            conditions[MailCondition(field, MailOperator.ExcludesAny)] = excludesAny
    }

    threadId?.let { conditions[threadCondition] = listOf(it) }
    match?.from?.let {
        add(MailField.From, it.contains, it.containsAny, it.doesNotContain, it.doesNotContainAny)
    }
    match?.to?.let {
        add(MailField.To, it.contains, it.containsAny, it.doesNotContain, it.doesNotContainAny)
    }
    match?.cc?.let {
        add(MailField.Cc, it.contains, it.containsAny, it.doesNotContain, it.doesNotContainAny)
    }
    match?.subject?.let {
        add(MailField.Subject, it.contains, it.containsAny, it.doesNotContain, it.doesNotContainAny)
    }
    match?.body?.let {
        add(MailField.Body, it.contains, it.containsAny, it.doesNotContain, it.doesNotContainAny)
    }
    return conditions
}

internal fun WorkflowAutomationVariant3EventConfig.mailFields(timezone: String): RuleFields {
    val conditions = mailConditions()
    return RuleFields(
        trigger = EditableTrigger.Gmail,
        schedule = ScheduleFields(timezone),
        subject = match?.subject?.contains.orEmpty(),
        conditions = conditions - subjectCondition,
        allMail = conditions.isEmpty(),
    )
}

internal val RuleFields.threadId: String?
    get() = conditions[threadCondition]?.single()

private fun <T> RuleFields.match(
    field: MailField,
    build: (String?, List<String>?, String?, List<String>?) -> T,
): T? {
    fun terms(op: MailOperator) = conditions[MailCondition(field, op)]
    val contains =
        if (field == MailField.Subject) subject.takeIf { it.isNotEmpty() }
        else terms(MailOperator.Contains)?.single()
    val any = terms(MailOperator.AnyOf)
    val excludes = terms(MailOperator.Excludes)?.single()
    val excludesAny = terms(MailOperator.ExcludesAny)
    if (contains == null && any == null && excludes == null && excludesAny == null) return null
    return build(contains, any, excludes, excludesAny)
}

internal fun RuleFields.createMatch(): CreateWorkflowAutomationRequestVariant3EventConfigMatch? {
    if (subject.isEmpty() && conditions.keys.all { it == threadCondition }) return null
    return CreateWorkflowAutomationRequestVariant3EventConfigMatch(
        from = match(MailField.From, ::CreateWorkflowAutomationRequestVariant3EventConfigMatchFrom),
        to = match(MailField.To, ::CreateWorkflowAutomationRequestVariant3EventConfigMatchTo),
        cc = match(MailField.Cc, ::CreateWorkflowAutomationRequestVariant3EventConfigMatchCc),
        subject =
            match(
                MailField.Subject,
                ::CreateWorkflowAutomationRequestVariant3EventConfigMatchSubject,
            ),
        body = match(MailField.Body, ::CreateWorkflowAutomationRequestVariant3EventConfigMatchBody),
    )
}

internal fun RuleFields.updateMatch():
    UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Match? {
    if (subject.isEmpty() && conditions.keys.all { it == threadCondition }) return null
    return UpdateWorkflowAutomationRequestVariant2EventConfigVariant1Match(
        from =
            match(
                MailField.From,
                ::UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchFrom,
            ),
        to =
            match(
                MailField.To,
                ::UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchTo,
            ),
        cc =
            match(
                MailField.Cc,
                ::UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchCc,
            ),
        subject =
            match(
                MailField.Subject,
                ::UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchSubject,
            ),
        body =
            match(
                MailField.Body,
                ::UpdateWorkflowAutomationRequestVariant2EventConfigVariant1MatchBody,
            ),
    )
}
