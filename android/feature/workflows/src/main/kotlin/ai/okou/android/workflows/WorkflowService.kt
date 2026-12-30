package ai.okou.android.workflows

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.generated.workflows.ChatWorkflowAutomations
import ai.okou.android.api.generated.workflows.CreateSkillImportSessionRequest
import ai.okou.android.api.generated.workflows.CreateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.RecordComposerWorkflowUseRequest
import ai.okou.android.api.generated.workflows.SkillImportSession
import ai.okou.android.api.generated.workflows.UpdateWorkflowAccessRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowAutomationRequest
import ai.okou.android.api.generated.workflows.UpdateWorkflowRequest
import ai.okou.android.api.generated.workflows.WorkflowAccess
import ai.okou.android.api.generated.workflows.WorkflowAutomation
import ai.okou.android.api.generated.workflows.WorkflowDetail
import ai.okou.android.api.generated.workflows.WorkflowRunResponse
import ai.okou.android.api.generated.workflows.WorkflowSummary
import ai.okou.android.api.generated.workflows.WorkflowSummaryVisibility
import ai.okou.android.api.generated.workflows.Workflows
import ai.okou.android.api.generated.workflows.WorkflowsApi
import ai.okou.android.api.generated.workflows.WorkflowsQuery
import ai.okou.android.api.generated.workflows.WorkspaceWorkflowAutomations
import ai.okou.android.api.generated.workflows.workflows
import kotlinx.serialization.Serializable

enum class WorkflowVisibility {
    Private,
    Public,
}

data class WorkflowShadow(
    val id: String,
    val name: String,
    val displayName: String?,
)

data class WorkflowCatalogItem(
    val command: ComposerWorkflow,
    val visibility: WorkflowVisibility,
    val canManage: Boolean,
    val shadowedBy: WorkflowShadow? = null,
) {
    val id
        get() = command.id

    val name
        get() = command.name

    val displayName
        get() = command.displayName

    val description
        get() = command.description

    val canUse: Boolean
        get() = shadowedBy == null
}

data class WorkflowUseTarget(
    val id: String,
    val name: String,
)

@Serializable
data class ComposerWorkflow(
    val id: String,
    val name: String,
    val displayName: String?,
    val description: String?,
)

interface ComposerWorkflowService {
    suspend fun composerWorkflows(): List<ComposerWorkflow>

    suspend fun recentComposerWorkflows(): List<String>

    suspend fun recordComposerWorkflowUse(ids: List<String>): List<String>
}

internal fun WorkflowSummary.toCatalogItem(): WorkflowCatalogItem =
    WorkflowCatalogItem(
        command = ComposerWorkflow(id, name, displayName, description),
        visibility =
            when (visibility) {
                WorkflowSummaryVisibility.PRIVATE -> WorkflowVisibility.Private
                WorkflowSummaryVisibility.PUBLIC -> WorkflowVisibility.Public
            },
        canManage = canManage,
        shadowedBy = shadowedBy?.let { WorkflowShadow(it.id, it.name, it.displayName) },
    )

internal interface WorkflowOperations : ComposerWorkflowService {
    suspend fun deleteWorkflow(id: String, beforeWrite: () -> Unit)

    suspend fun deleteAutomation(id: String)

    suspend fun workflowAccess(id: String): WorkflowAccess

    suspend fun updateWorkflowAccess(
        id: String,
        request: UpdateWorkflowAccessRequest,
    ): WorkflowAccess

    suspend fun createImport(request: CreateSkillImportSessionRequest): SkillImportSession

    suspend fun importedSkills(sessionId: String): Workflows

    suspend fun workflows(): Workflows

    suspend fun workflow(id: String): WorkflowDetail

    suspend fun workflowAutomations(): WorkspaceWorkflowAutomations

    suspend fun chatAutomations(threadId: String): ChatWorkflowAutomations

    suspend fun runAutomation(id: String): WorkflowRunResponse

    suspend fun workflowConnections(): Set<String>

    suspend fun workflowAutomation(id: String): WorkflowAutomation

    suspend fun updateWorkflow(id: String, request: UpdateWorkflowRequest): WorkflowDetail

    suspend fun createAutomation(
        workflowId: String,
        request: CreateWorkflowAutomationRequest,
    ): WorkflowAutomation

    suspend fun updateAutomation(
        id: String,
        request: UpdateWorkflowAutomationRequest,
    ): WorkflowAutomation

    suspend fun setAutomationEnabled(id: String, enabled: Boolean): WorkflowAutomation
}

private class HttpWorkflowOperations(private val transport: ApiTransport) : WorkflowOperations {
    private val service = transport.createService<WorkflowsApi>()

    override suspend fun composerWorkflows(): List<ComposerWorkflow> =
        transport
            .read(service) { composerWorkflows(it) }
            .map {
                ComposerWorkflow(it.id, it.name, it.displayName, it.description)
            }

    override suspend fun recentComposerWorkflows(): List<String> =
        transport.read(service) { recentComposerWorkflows(it) }.workflowIds.orEmpty()

    override suspend fun recordComposerWorkflowUse(ids: List<String>): List<String> =
        transport
            .write(service) {
                recordComposerWorkflowUse(it, RecordComposerWorkflowUseRequest(ids))
            }
            .workflowIds

    override suspend fun deleteWorkflow(id: String, beforeWrite: () -> Unit) =
        transport.writeNoContent(service) {
            beforeWrite()
            deleteWorkflow(it, id)
        }

    override suspend fun deleteAutomation(id: String) =
        transport.writeNoContent(service) { deleteWorkflowAutomation(it, id) }

    override suspend fun workflowAccess(id: String): WorkflowAccess =
        transport.read(service) { workflowAccess(it, id) }

    override suspend fun updateWorkflowAccess(
        id: String,
        request: UpdateWorkflowAccessRequest,
    ): WorkflowAccess = transport.write(service) { updateWorkflowAccess(it, id, request) }

    override suspend fun createImport(
        request: CreateSkillImportSessionRequest,
    ): SkillImportSession = transport.write(service) { createSkillImportSession(it, request) }

    override suspend fun importedSkills(sessionId: String): Workflows =
        transport.read(service) { importedSkills(it, sessionId) }

    override suspend fun workflows(): Workflows =
        transport.read(service) { workflows(it, WorkflowsQuery()) }

    override suspend fun workflow(id: String): WorkflowDetail =
        transport.read(service) { workflow(it, id) }

    override suspend fun workflowAutomations(): WorkspaceWorkflowAutomations =
        transport.read(service) { workspaceWorkflowAutomations(it) }

    override suspend fun chatAutomations(threadId: String): ChatWorkflowAutomations {
        val rules = transport.read(service) { chatWorkflowAutomations(it, threadId) }
        if (rules.any { it.workflow == null || it.chatThreadId != threadId }) {
            throw ApiFailure.IncompatibleResponse()
        }
        return rules
    }

    override suspend fun runAutomation(id: String): WorkflowRunResponse =
        transport.write(service, 201) { runWorkflowAutomation(it, id) }

    override suspend fun workflowConnections(): Set<String> =
        transport
            .read(service) { connectedConnectors(it) }
            .builtinConnectors
            .mapTo(mutableSetOf()) { it.slug }

    override suspend fun workflowAutomation(id: String): WorkflowAutomation =
        transport.read(service) { workflowAutomation(it, id) }

    override suspend fun updateWorkflow(
        id: String,
        request: UpdateWorkflowRequest,
    ): WorkflowDetail = transport.write(service, 200) { updateWorkflow(it, id, request) }

    override suspend fun createAutomation(
        workflowId: String,
        request: CreateWorkflowAutomationRequest,
    ): WorkflowAutomation =
        transport.write(service, 201) { createWorkflowAutomation(it, workflowId, request) }

    override suspend fun updateAutomation(
        id: String,
        request: UpdateWorkflowAutomationRequest,
    ): WorkflowAutomation =
        transport.write(service, 200) { updateWorkflowAutomation(it, id, request) }

    override suspend fun setAutomationEnabled(
        id: String,
        enabled: Boolean,
    ): WorkflowAutomation =
        transport.write(service, 200) {
            if (enabled) enableWorkflowAutomation(it, id) else disableWorkflowAutomation(it, id)
        }
}

class WorkflowService internal constructor(internal val operations: WorkflowOperations) {
    constructor(transport: ApiTransport) : this(HttpWorkflowOperations(transport))

    val composer: ComposerWorkflowService
        get() = operations

    suspend fun enableAutomationIfDisabled(id: String) {
        if (!operations.workflowAutomation(id).enabled) {
            operations.setAutomationEnabled(id, true)
        }
    }

    suspend fun visibleWorkflows(): List<WorkflowCatalogItem> =
        operations.workflows().mapNotNull {
            if (it.official == null) it.toCatalogItem() else null
        }
}
