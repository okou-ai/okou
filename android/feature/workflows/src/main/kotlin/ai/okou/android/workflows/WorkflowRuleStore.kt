package ai.okou.android.workflows

import ai.okou.android.TimedLruSnapshots
import ai.okou.android.api.generated.workflows.ChatWorkflow
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import kotlin.time.TimeSource

// Owner information confirmed while one chat or directory rule request is in flight.
internal class WorkflowRuleOwners(private val start: Long) {
    var catalog: Map<String, WorkflowCatalogItem>? = null
    var commands: ComposerWorkflowSnapshot? = null
    val newerDetails = mutableSetOf<String>()
    private val removed = mutableSetOf<String>()
    private val labels = mutableMapOf<String, WorkflowShadow>()

    fun confirm(item: WorkflowCatalogItem, sequence: Long, winner: WorkflowShadow?) {
        if (sequence > start) newerDetails.add(item.id)
        labels[item.id] = item.commandLabel
        if (winner != null) labels[winner.id] = winner
    }

    fun remove(id: String) {
        removed.add(id)
    }

    fun resolve(owner: ChatWorkflow): ChatWorkflow? {
        if (owner.id in removed) return null
        val row = catalog?.get(owner.id)
        if (catalog != null && row == null) return null
        return commands?.commandFor(owner.id)?.chatOwner()
            ?: row?.chatOwner()
            ?: labels[owner.id]?.applyTo(owner)
            ?: owner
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

    fun forWorkflow(id: String) = groups[id]?.rows.orEmpty()

    fun rule(id: String, ruleId: String) = groups[id]?.byId?.get(ruleId)

    fun directory(unresolved: Set<String>) = buildMap {
        for ((id, group) in groups) if (!group.system && id !in unresolved) put(id, group.rows)
    }

    fun chat(threadId: String, unresolved: Set<String>): ChatRuleGroups = buildMap {
        for (group in groups.values) {
            if (group.threadId == threadId && group.owner.id !in unresolved)
                put(group.owner, group.chatRows)
        }
    }

    fun cachedChat(threadId: String, unresolved: Set<String>) =
        chats.getFresh(threadId)?.let { chat(threadId, unresolved) }

    fun chatsUsing(connectors: Set<String>) = buildSet {
        for (group in groups.values) {
            val thread = group.threadId ?: continue
            if (group.chatRows.any { it.source.connector in connectors }) add(thread)
        }
    }

    // Drop the list receipt only. Detail and directory still own the confirmed rules.
    fun invalidateChats(threads: Set<String>, resync: Boolean) {
        if (resync) chats.clear() else threads.forEach { chats.remove(it) }
    }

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
            if (!group.system) {
                group.owner = owners.resolve(owner) ?: continue
            }
            // Reinsert in the chat response's order, retaining other chats' relative order.
            groups.remove(owner.id)
            groups[owner.id] = group
        }
        chats.put(threadId, Unit)
    }

    fun replaceDirectory(
        response: WorkspaceWorkflowAutomations,
        owners: WorkflowRuleOwners,
    ) {
        val newerDetails = owners.newerDetails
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

    fun updateWinner(winner: WorkflowShadow) {
        val group = groups[winner.id] ?: return
        group.owner = winner.applyTo(group.owner)
    }

    fun updateCommands(byId: Map<String, ComposerWorkflow>) {
        for ((id, group) in groups) {
            if (group.system) continue
            val command = byId[id] ?: continue
            group.owner = command.chatOwner()
        }
    }

    fun updateCatalog(catalog: Map<String, WorkflowCatalogItem>) {
        val entries = groups.iterator()
        for ((id, group) in entries) {
            if (group.system) continue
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

    fun prune(
        directoryLoaded: Boolean,
        activeChat: String? = null,
        hasDetail: (String) -> Boolean,
    ) {
        groups.entries.removeAll { (id, group) ->
            (group.system || !directoryLoaded) &&
                !hasDetail(id) &&
                group.threadId !in chats.keys &&
                (activeChat == null || group.threadId != activeChat)
        }
    }

    fun clear() {
        groups.clear()
        chats.clear()
    }
}

private fun WorkflowShadow.applyTo(owner: ChatWorkflow) =
    owner.copy(name = name, displayName = displayName)

private fun WorkflowCatalogItem.chatOwner() = command.chatOwner()

internal fun ComposerWorkflow.chatOwner() = ChatWorkflow(id, name, displayName, description)
