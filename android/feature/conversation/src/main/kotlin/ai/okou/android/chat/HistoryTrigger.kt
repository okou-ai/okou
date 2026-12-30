package ai.okou.android.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

data class HistoryTrigger(
    val origin: HistoryTriggerOrigin,
    val singleLine: Boolean,
    val template: HistoryTriggerTemplate?,
)

sealed interface HistoryTriggerOrigin {
    data class Workflow(val name: String?, val workflowId: String?, val kind: WorkflowTriggerKind) :
        HistoryTriggerOrigin

    data class Chat(val source: ChatResourceOrigin.Forwarded, val title: String?) :
        HistoryTriggerOrigin

    data class Integration(val source: ChatResourceOrigin.External) : HistoryTriggerOrigin
}

enum class WorkflowTriggerKind {
    Scheduled,
    Loop,
    Once,
    Manual,
    Debug,
    Event,
    Unknown,
}

/** Exact visible templates from the automation display writer. Other text stays verbatim. */
enum class HistoryTriggerTemplate(
    val wireText: String,
    internal val workflowKind: WorkflowTriggerKind? = null,
) {
    Scheduled("This workflow started on schedule.", WorkflowTriggerKind.Scheduled),
    Loop("The next recurring run started.", WorkflowTriggerKind.Loop),
    Once("The one-time scheduled run started.", WorkflowTriggerKind.Once),
    Manual("A manual run of this workflow was requested.", WorkflowTriggerKind.Manual),
    Debug("A one-off Morning Brief was requested from Debug.", WorkflowTriggerKind.Debug),
    Webhook("A signed webhook request was received.", WorkflowTriggerKind.Event),
    GoogleMeet("A Google Meet transcript is ready.", WorkflowTriggerKind.Event),
    ChatCompleted("A run in the watched chat thread completed."),
    ChatFailed("A run in the watched chat thread failed."),
    ChatCancelled("A run in the watched chat thread was cancelled."),
}

internal fun historyTrigger(
    parts: JsonArray?,
    workflow: JsonObject?,
    automation: Boolean,
    blocks: MutableList<HistoryBlock>,
): HistoryTrigger? {
    val source = parts?.firstNotNullOfOrNull { value ->
        val part = value as? JsonObject ?: return@firstNotNullOfOrNull null
        when (val origin = part.chatResourceOrigin()) {
            is ChatResourceOrigin.External -> HistoryTriggerOrigin.Integration(origin)
            is ChatResourceOrigin.Forwarded ->
                HistoryTriggerOrigin.Chat(origin, part.text("titleSnapshot"))
            null -> null
        }
    }
    val workflowTrigger = source == null && (automation || workflow != null)
    if (source == null && !workflowTrigger) return null

    val automatic = workflowTrigger || automation && source is HistoryTriggerOrigin.Chat
    // Only an unknown automation document by itself supplies source metadata alone.
    // Keep unsupported parts of known documents visible for share review.
    if (automatic && parts.isNullOrEmpty())
        blocks.removeAll { it.kind == HistoryBlockKind.Unsupported }
    val hasText = blocks.any { it.kind == HistoryBlockKind.Text && !it.text.isBlankWebDraft() }
    if (!hasText && blocks.none { it.kind == HistoryBlockKind.Reference })
        blocks.removeAll { it.kind == HistoryBlockKind.Text }
    val brief =
        workflow?.stringField("automationBrief")?.trim(Char::isWebWhitespace)?.takeIf {
            it.isNotEmpty()
        }
    if (
        brief != null &&
            !hasText &&
            blocks.none {
                it.kind == HistoryBlockKind.Reference ||
                    it.kind == HistoryBlockKind.Feedback ||
                    it.kind == HistoryBlockKind.QuestionAnswer
            }
    )
        blocks.add(0, HistoryBlock(HistoryBlockKind.Text, brief))

    val singleLine = automatic && blocks.all { it.kind == HistoryBlockKind.Text }
    val body =
        if (singleLine) blocks.joinToString("") { it.text }.trim(Char::isWebWhitespace) else ""
    if (singleLine && body.isNotEmpty()) {
        blocks.clear()
        blocks.add(HistoryBlock(HistoryBlockKind.Text, body))
    }
    val template =
        when {
            workflowTrigger && body == "The scheduled run started." ->
                HistoryTriggerTemplate.Scheduled
            workflowTrigger && body == "A manual run was requested." ->
                HistoryTriggerTemplate.Manual
            else ->
                HistoryTriggerTemplate.entries.firstOrNull {
                    it.wireText == body && (it.workflowKind != null) == workflowTrigger
                }
        }
    val origin =
        source
            ?: HistoryTriggerOrigin.Workflow(
                workflow?.stringField("workflowName"),
                workflow?.workflowId(),
                template?.workflowKind ?: workflowTriggerKind(body),
            )
    return HistoryTrigger(origin, singleLine, template)
}

// Event detail is server-only. Recognize the visible writer's service envelopes for the
// label, without translating subjects, titles, event details or historical free text.
private data class ServiceEventText(
    val prefix: String,
    val suffix: String = ".",
    val marker: String? = null,
)

private val fixedServiceEventMessages =
    setOf(
        "A new email arrived.",
        "A Notion child page was created under the configured parent page.",
        "A Notion database item was created.",
        "A Notion page was updated.",
    )

private val serviceEventMessages =
    listOf(
        ServiceEventText("A new email arrived from "),
        ServiceEventText("A new email arrived with subject \"", "\"."),
        ServiceEventText("Gmail label \"", marker = "\" was added to an email"),
        ServiceEventText("A GitHub deployment changed to \"", "\"."),
        ServiceEventText("GitHub user \"", "\" added a comment."),
        ServiceEventText(
            "GitHub user \"",
            "\".",
            "\" submitted a pull request review with state \"",
        ),
        ServiceEventText("GitHub user \"", marker = "\" opened pull request #"),
        ServiceEventText("GitHub user \"", marker = "\" reopened pull request #"),
        ServiceEventText("GitHub Actions job \"", "\".", "\" completed with conclusion \""),
        ServiceEventText("GitHub Actions workflow \"", "\".", "\" completed with conclusion \""),
        ServiceEventText("GitHub pull request #", marker = " was "),
        ServiceEventText("GitHub label \"", marker = "\" was applied to pull request #"),
        ServiceEventText("GitHub label \"", marker = "\" was removed from pull request #"),
        ServiceEventText("Google Calendar event \"", marker = "\" was "),
        ServiceEventText("A Google Calendar event was "),
        ServiceEventText("A new response", "\".", " was submitted to Google Form \""),
        ServiceEventText("A response", "\".", " was updated in Google Form \""),
        ServiceEventText("Notion page \"", "\" was created under the configured parent page."),
        ServiceEventText("Notion item \"", "\" was created in the configured database."),
        ServiceEventText("Notion page \"", "\" was updated."),
    )

private fun workflowTriggerKind(body: String): WorkflowTriggerKind =
    if (
        body in fixedServiceEventMessages ||
            serviceEventMessages.any { (prefix, suffix, marker) ->
                body.startsWith(prefix) &&
                    body.endsWith(suffix) &&
                    (marker == null || marker in body)
            }
    )
        WorkflowTriggerKind.Event
    else WorkflowTriggerKind.Unknown
