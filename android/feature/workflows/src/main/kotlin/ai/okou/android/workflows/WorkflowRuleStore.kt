package ai.okou.android.workflows

import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.generated.workflows.ChatWorkflow
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import kotlin.time.TimeSource

// Only a full catalog can exclude a rule owner. A command read can refresh its labels.
internal class WorkflowRuleOwners {
    var catalog: Map<String, WorkflowCatalogItem>? = null
    var commands: Map<String, ComposerWorkflow>? = null

    fun resolve(owner: ChatWorkflow): ChatWorkflow? {
        val row = catalog?.get(owner.id)
        if (catalog != null && row == null) return null
        return commands?.get(owner.id)?.chatOwner() ?: row?.chatOwner() ?: owner
    }
}

/** One member's confirmed rules. Only a list response can replace a workflow's rules. */
internal class WorkflowRuleStore(capacity: Int, clock: TimeSource) {
    // All of a member's rules for a workflow share one delivery chat. A list confirms
    // the full group. After a move, a single write confirms only the returned rule.
    private class Group(
        var owner: ChatWorkflow,
        val byId: Map<String, WorkflowAutomation>,
        threadId: String?,
        val boundIds: Set<String> = byId.keys,
    ) {
        constructor(
            owner: ChatWorkflow,
            rules: List<WorkflowAutomation>,
        ) : this(owner, rules.associateBy { it.id }, rules.first().chatThreadId)

        val rows = byId.values.toList()
        val chatRows = if (boundIds.size == rows.size) rows else rows.filter { it.id in boundIds }
        var threadId = threadId.takeIf { chatRows.isNotEmpty() }
        val system = rows.any { it.official != null }

        fun detach(threadId: String) {
            if (this.threadId == threadId) this.threadId = null
        }
    }

    private val groups = linkedMapOf<String, Group>()
    private val chats = TimedLruSnapshots<String, Unit>(capacity, clock)
    private val pendingReads = mutableSetOf<WorkflowRuleOwners>()

    // Keep the actual full response for overlapping reads. The visible catalog can become a
    // subset after a command refresh, which cannot prove that a shadowed owner disappeared.
    suspend fun <T> readRules(fetch: suspend () -> T): Pair<T, WorkflowRuleOwners> {
        val owners = WorkflowRuleOwners()
        pendingReads.add(owners)
        try {
            return fetch() to owners
        } finally {
            pendingReads.remove(owners)
        }
    }

    fun forWorkflow(id: String) = groups[id]?.rows.orEmpty()

    fun rule(id: String, ruleId: String) = groups[id]?.byId?.get(ruleId)

    fun directory() = buildMap {
        for ((id, group) in groups) if (!group.system) put(id, group.rows)
    }

    fun chat(threadId: String): ChatRuleGroups = buildMap {
        for (group in groups.values) {
            if (group.threadId == threadId) put(group.owner, group.chatRows)
        }
    }

    fun cachedChat(threadId: String) = chats.getFresh(threadId)?.let { chat(threadId) }

    fun replaceChat(
        threadId: String,
        rules: List<WorkflowAutomation>,
        owners: WorkflowRuleOwners,
    ) {
        // For each workflow returned, this is the member's full list. The server binds
        // all their rules for that workflow to one delivery chat.
        for (group in groups.values) group.detach(threadId)
        for ((owner, rows) in rules.groupBy { checkNotNull(it.workflow) }) {
            val group = Group(owner, rows)
            if (!group.system) group.owner = owners.resolve(owner) ?: continue
            // Reinsert in the chat response's order, retaining other chats' relative order.
            groups.remove(owner.id)
            groups[owner.id] = group
        }
        chats.put(threadId, Unit)
    }

    fun replaceDirectory(
        response: WorkspaceWorkflowAutomations,
        owners: WorkflowRuleOwners,
        newerDetails: Set<String>,
    ) {
        val directory = response.groupBy { it.workflow.id }
        groups.entries.removeAll { (id, group) ->
            !group.system && id !in newerDetails && id !in directory
        }
        for ((id, rows) in directory) {
            if (id in newerDetails) continue
            val owner =
                owners.resolve(rows.first().workflow.toCatalogItem().chatOwner()) ?: continue
            groups[id] = Group(owner, rows.map { it.automation })
        }
    }

    fun replaceWorkflow(owner: ChatWorkflow, rules: List<WorkflowAutomation>) {
        if (rules.isEmpty()) groups.remove(owner.id) else groups[owner.id] = Group(owner, rules)
    }

    fun confirm(owner: ChatWorkflow, rule: WorkflowAutomation) {
        val group = groups[owner.id]
        val bound = group?.takeIf { it.threadId == rule.chatThreadId }?.boundIds.orEmpty()
        groups[owner.id] =
            Group(
                group?.owner ?: owner,
                group?.byId.orEmpty() + (rule.id to rule),
                rule.chatThreadId,
                bound + rule.id,
            )
    }

    fun updateCommands(byId: Map<String, ComposerWorkflow>) {
        for (read in pendingReads) read.commands = byId
        for ((id, group) in groups) {
            if (group.system) continue
            val command = byId[id] ?: continue
            group.owner = command.chatOwner()
        }
    }

    fun updateCatalog(catalog: Map<String, WorkflowCatalogItem>, newerDetails: Set<String>) {
        for (read in pendingReads) {
            read.catalog = catalog
            read.commands = null
        }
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
        if (remaining.isEmpty()) groups.remove(id)
        else groups[id] = Group(group.owner, remaining, group.threadId, group.boundIds - ruleId)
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
            (group.system || !directoryLoaded) && !hasDetail(id) && group.threadId !in chats.keys
        }
    }

    fun clear() {
        groups.clear()
        chats.clear()
    }
}

private fun WorkflowCatalogItem.chatOwner() = command.chatOwner()

internal fun ComposerWorkflow.chatOwner() = ChatWorkflow(id, name, displayName, description)
