package ai.okou.android.workflows

import ai.okou.android.api.generated.workflows.WorkflowAccess
import ai.okou.android.api.generated.workflows.WorkflowAccessVisibility

/**
 * Membership comes from the full catalog and individual reads by ID. A displaced name can mean a
 * rename or a deletion. Keep the authorized metadata until an ID read settles that question,
 * without offering the obsolete row or its actions in the meantime.
 */
internal data class WorkflowMembership(
    val rows: List<WorkflowCatalogItem>? = null,
    val unresolved: Set<String> = emptySet(),
) {
    val visible = if (unresolved.isEmpty()) rows else rows?.filterNot { it.id in unresolved }

    fun withCommands(byId: Map<String, ComposerWorkflow>): WorkflowMembership {
        val updated = rows?.map { row ->
            val command = byId[row.id] ?: return@map row
            row.copy(command = command, shadowedBy = null)
        }
        return WorkflowMembership(updated, unresolved - byId.keys)
    }

    fun withAccess(access: WorkflowAccess, id: String) =
        copy(rows = rows?.map { if (it.id == id) it.withAccess(access) else it })

    fun without(id: String) = WorkflowMembership(rows?.filterNot { it.id == id }, unresolved - id)
}

/**
 * Facts confirmed while a list is in flight. Keep the latest detail for each ID and the latest
 * claim on each name. A shared workflow can move or disappear after confirming a private rename, so
 * that label belongs to the private ID independently of the shared ID.
 */
internal class WorkflowDirectoryChanges {
    private val details = mutableMapOf<String, WorkflowCatalogItem>()
    private val sharing = mutableMapOf<String, WorkflowAccess>()
    private val denied = mutableSetOf<String>()
    private val claims = mutableMapOf<String, WorkflowCatalogItem>()
    private val overrides = mutableMapOf<String, WorkflowShadow>()

    // Access does not confirm a title or command from a concurrent catalog request.
    fun confirmAccess(access: WorkflowAccess, id: String) {
        sharing[id] = access
    }

    fun confirmSummary(item: WorkflowCatalogItem) {
        sharing.remove(item.id)
        denied.remove(item.id)
        details[item.id] = item
    }

    fun confirm(item: WorkflowCatalogItem) {
        confirmSummary(item)
        claims[item.name] = item
        overrides.remove(item.id)
        item.shadowedBy?.let { overrides[it.id] = it }
    }

    fun deny(id: String) {
        denied.add(id)
        details.remove(id)
        sharing.remove(id)
        overrides.remove(id)
    }

    fun commands(
        previous: List<ComposerWorkflow>,
        cached: (String) -> ComposerWorkflow?,
    ): List<ComposerWorkflow> {
        if (details.isEmpty() && denied.isEmpty()) return previous
        val byId = previous.associateByTo(linkedMapOf(), ComposerWorkflow::id)
        for ((id, item) in details) byId[id] = item.command
        // The old name may already have displaced this ID. The shared detail confirms its
        // new command, but only the private workflow itself can supply its purpose.
        for ((id, label) in overrides) {
            byId[id] = label.command((byId[id] ?: cached(id))?.description)
        }
        for (id in denied) byId.remove(id)
        return byId.values.filter { command ->
            val claim = claims[command.name] ?: return@filter true
            command.id == (claim.shadowedBy?.id ?: claim.id)
        }
    }

    fun catalog(
        rows: List<WorkflowCatalogItem>,
        unresolved: MutableSet<String>,
    ): List<WorkflowCatalogItem> {
        if (details.isEmpty() && denied.isEmpty() && sharing.isEmpty()) return rows
        val byId = rows.associateByTo(linkedMapOf(), WorkflowCatalogItem::id)
        for (id in denied) byId.remove(id)
        byId.putAll(details)
        return byId.values.map { row ->
            summary(sharing[row.id]?.let(row::withAccess) ?: row, unresolved)
        }
    }

    // Only the public row can keep this name under a private override. Any other conflict
    // needs a label confirmed for that ID before its cached row can be shown again.
    fun summary(row: WorkflowCatalogItem, unresolved: MutableSet<String>): WorkflowCatalogItem {
        if (row.id in details || row.id in overrides) unresolved.remove(row.id)
        val current =
            overrides[row.id]?.let {
                row.copy(command = it.command(row.description), shadowedBy = null)
            } ?: row
        val claim = claims[current.name] ?: return current
        return when {
            claim.id == current.id || claim.shadowedBy?.id == current.id -> current
            claim.visibility == WorkflowVisibility.Private &&
                current.visibility == WorkflowVisibility.Public ->
                current.copy(shadowedBy = claim.commandLabel)
            else -> {
                unresolved.add(current.id)
                current
            }
        }
    }
}

private fun WorkflowCatalogItem.withAccess(access: WorkflowAccess) =
    copy(
        visibility =
            if (access.visibility == WorkflowAccessVisibility.PRIVATE) WorkflowVisibility.Private
            else WorkflowVisibility.Public,
        canManage = access.canManage,
    )

private fun WorkflowShadow.command(description: String?) =
    ComposerWorkflow(id, name, displayName, description)

internal val WorkflowCatalogItem.commandLabel
    get() = WorkflowShadow(id, name, displayName)
