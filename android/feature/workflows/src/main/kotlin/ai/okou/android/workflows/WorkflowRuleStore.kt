package ai.okou.android.workflows

import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.generated.workflows.ChatWorkflow
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import kotlin.time.TimeSource

/** One member's confirmed rules. Only a list response can replace a workflow's rules. */
internal class WorkflowRuleStore(capacity: Int, clock: TimeSource) {
    // A missing chat binding says nothing about the rule's existence in management.
    private class Rule(val value: WorkflowAutomation, var threadId: String? = value.chatThreadId)

    private class Group(var owner: ChatWorkflow, val byId: Map<String, Rule>) {
        constructor(
            owner: ChatWorkflow,
            rules: List<WorkflowAutomation>,
        ) : this(owner, rules.associate { it.id to Rule(it) })

        // Reuse the same immutable list in the directory and detail until this group changes.
        val rows = byId.values.map(Rule::value)
        val system = rows.any { it.official != null }

        fun detach(threadId: String) {
            for (rule in byId.values) if (rule.threadId == threadId) rule.threadId = null
        }
    }

    private val groups = linkedMapOf<String, Group>()
    private val chats = TimedLruSnapshots<String, Unit>(capacity, clock)

    fun forWorkflow(id: String) = groups[id]?.rows.orEmpty()

    fun rule(id: String, ruleId: String) = groups[id]?.byId?.get(ruleId)?.value

    fun directory() = buildMap {
        for ((id, group) in groups) if (!group.system) put(id, group.rows)
    }

    fun chat(threadId: String): ChatRuleGroups = buildMap {
        for (group in groups.values) {
            if (group.byId.values.none { it.threadId == threadId }) continue
            put(
                group.owner,
                group.byId.values.mapNotNull { if (it.threadId == threadId) it.value else null },
            )
        }
    }

    fun cachedChat(threadId: String) = chats.getFresh(threadId)?.let { chat(threadId) }

    fun replaceChat(
        threadId: String,
        rules: List<WorkflowAutomation>,
        catalog: Map<String, WorkflowCatalogItem>?,
    ) {
        // For each workflow returned, this is the member's full list. The server binds
        // all their rules for that workflow to one delivery chat.
        for (group in groups.values) group.detach(threadId)
        for ((owner, rows) in rules.groupBy { checkNotNull(it.workflow) }) {
            val group = Group(owner, rows)
            if (!group.system && catalog != null) {
                group.owner = catalog[owner.id]?.chatOwner() ?: continue
            }
            // Reinsert in the chat response's order, retaining other chats' relative order.
            groups.remove(owner.id)
            groups[owner.id] = group
        }
        chats.put(threadId, Unit)
    }

    fun replaceDirectory(
        response: WorkspaceWorkflowAutomations,
        catalog: Map<String, WorkflowCatalogItem>?,
        newerDetails: Set<String>,
    ) {
        val directory = response.groupBy { it.workflow.id }
        groups.entries.removeAll { (id, group) ->
            !group.system && id !in newerDetails && id !in directory
        }
        for ((id, rows) in directory) {
            if (id in newerDetails) continue
            val summary =
                if (catalog == null) rows.first().workflow.toCatalogItem()
                else catalog[id] ?: continue
            groups[id] = Group(summary.chatOwner(), rows.map { it.automation })
        }
    }

    fun replaceWorkflow(owner: ChatWorkflow, rules: List<WorkflowAutomation>) {
        if (rules.isEmpty()) groups.remove(owner.id) else groups[owner.id] = Group(owner, rules)
    }

    fun confirm(owner: ChatWorkflow, rule: WorkflowAutomation) {
        val group = groups[owner.id]
        groups[owner.id] =
            Group(group?.owner ?: owner, group?.byId.orEmpty() + (rule.id to Rule(rule)))
    }

    fun updateCatalog(catalog: Map<String, WorkflowCatalogItem>, newerDetails: Set<String>) {
        val entries = groups.iterator()
        for ((id, group) in entries) {
            if (group.system || id in newerDetails) continue
            val summary = catalog[id]
            if (summary == null) entries.remove() else group.owner = summary.chatOwner()
        }
    }

    fun removeWorkflow(id: String) {
        groups.remove(id)
    }

    fun removeRule(id: String, ruleId: String) {
        val group = groups[id] ?: return
        val remaining = group.byId - ruleId
        if (remaining.isEmpty()) groups.remove(id) else groups[id] = Group(group.owner, remaining)
    }

    fun detach(id: String, threadId: String) {
        groups[id]?.detach(threadId)
    }

    fun forgetChat(threadId: String) {
        chats.remove(threadId)
        for (group in groups.values) group.detach(threadId)
    }

    fun prune(directoryLoaded: Boolean, hasDetail: (String) -> Boolean) {
        groups.entries.removeAll { (id, group) ->
            (group.system || !directoryLoaded) &&
                !hasDetail(id) &&
                group.byId.values.none { it.threadId in chats.keys }
        }
    }

    fun clear() {
        groups.clear()
        chats.clear()
    }
}

private fun WorkflowCatalogItem.chatOwner() = ChatWorkflow(id, name, displayName, description)
