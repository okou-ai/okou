package ai.okou.android.chat

import ai.okou.android.api.generated.SessionOutputDelta
import ai.okou.android.artifacts.ArtifactCatalogChanges
import kotlinx.coroutines.flow.StateFlow

data class RunOutputTarget(val threadId: String, val runId: String, val generation: Long)

sealed interface RunOutputSignal {
    data class Delta(val value: SessionOutputDelta) : RunOutputSignal

    data object Discontinuity : RunOutputSignal
}

enum class RealtimePhase {
    Stopped,
    Connecting,
    Connected,
    Unavailable,
}

/** Attachment is transport readiness, never a claim that HTTP data is fresh. */
data class RealtimeSnapshot(
    val phase: RealtimePhase = RealtimePhase.Connecting,
    val revision: Long = 0,
    val failure: Exception? = null,
    val changes: ChatChanges = ChatChanges(),
)

/** Pending invalidation demand, not an event log or a replacement for canonical HTTP data. */
data class ChatChanges(
    override val resync: Boolean = false,
    override val list: Boolean = false,
    val indicators: Boolean = false,
    val readCursor: Boolean = false,
    override val messageThreads: Set<String> = emptySet(),
    val detailThreads: Set<String> = emptySet(),
    val usageThreads: Set<String> = emptySet(),
    override val artifactThreads: Set<String> = emptySet(),
    val forYou: Boolean = false,
    val remoteDevices: Boolean = false,
    val runQueue: Boolean = false,
    val wallet: Boolean = false,
    val connectorAccountAccess: Boolean = false,
    val runModels: Boolean = false,
    val mailDraftIds: Set<String> = emptySet(),
    val mailConnectorSlugs: Set<String> = emptySet(),
    val browserSessionThreads: Set<String> = emptySet(),
    val bankingAccess: Boolean = false,
    val browserUserActionThreads: Set<String> = emptySet(),
    val connectorSlugs: Set<String> = emptySet(),
    val connectorPermissions: Boolean = false,
    val billing: Boolean = false,
    val organization: Boolean = false,
    val draftTargets: Set<String> = emptySet(),
    val automationThreads: Set<String> = emptySet(),
    val personalInstructions: Boolean = false,
    val defaultModel: Boolean = false,
    val defaultImageModel: Boolean = false,
    override val workflowThreads: Set<String> = emptySet(),
    val skillImport: Boolean = false,
    val templates: Boolean = false,
    val workspaceSkills: Boolean = false,
    val artifactDirectory: Boolean = false,
) : ArtifactCatalogChanges {
    operator fun plus(other: ChatChanges) =
        ChatChanges(
            resync || other.resync,
            list || other.list,
            indicators || other.indicators,
            readCursor || other.readCursor,
            messageThreads + other.messageThreads,
            detailThreads + other.detailThreads,
            usageThreads + other.usageThreads,
            artifactThreads + other.artifactThreads,
            forYou || other.forYou,
            remoteDevices || other.remoteDevices,
            runQueue || other.runQueue,
            wallet || other.wallet,
            connectorAccountAccess || other.connectorAccountAccess,
            runModels || other.runModels,
            mailDraftIds + other.mailDraftIds,
            mailConnectorSlugs + other.mailConnectorSlugs,
            browserSessionThreads + other.browserSessionThreads,
            bankingAccess || other.bankingAccess,
            browserUserActionThreads + other.browserUserActionThreads,
            connectorSlugs + other.connectorSlugs,
            connectorPermissions || other.connectorPermissions,
            billing || other.billing,
            organization || other.organization,
            draftTargets + other.draftTargets,
            automationThreads + other.automationThreads,
            personalInstructions || other.personalInstructions,
            defaultModel || other.defaultModel,
            defaultImageModel || other.defaultImageModel,
            workflowThreads + other.workflowThreads,
            skillImport || other.skillImport,
            templates || other.templates,
            workspaceSkills || other.workspaceSkills,
            artifactDirectory || other.artifactDirectory,
        )
}

interface RealtimeService {
    /** The observing coroutine owns the SDK, subscriptions and cancellable token renewal. */
    suspend fun observeRealtime(
        target: StateFlow<RunOutputTarget?>,
        output: suspend (RunOutputTarget, RunOutputSignal) -> Unit,
        observe: suspend (RealtimeSnapshot) -> Unit,
    ): Nothing
}

fun chatChanges(topic: String?): ChatChanges? {
    when (topic) {
        "artifact:changed" -> return ChatChanges(artifactDirectory = true)
        "threadListChanged" -> return ChatChanges(list = true)
        "presentationTemplatesChanged" -> return ChatChanges(templates = true)
        "chatIndicatorsChanged" -> return ChatChanges(indicators = true)
        "chatThreadReadCursorUpdated" -> return ChatChanges(readCursor = true)
        "agentSuggestionsChanged" -> return ChatChanges(forYou = true)
        "remoteDevicesChanged",
        "computerUseHostsChanged" -> return ChatChanges(remoteDevices = true)
        "computerAccessLimitChanged" ->
            return ChatChanges(remoteDevices = true, organization = true)
        "runQueueChanged" -> return ChatChanges(runQueue = true)
        "connectorAccountAccessChanged" -> return ChatChanges(connectorAccountAccess = true)
        "connectorPermissionUpdated" -> return ChatChanges(connectorPermissions = true)
        "billing:changed" -> return ChatChanges(billing = true)
        "runModelsChanged" -> return ChatChanges(runModels = true)
        "bankingAccessChanged" -> return ChatChanges(bankingAccess = true)
    }
    val name = topic?.substringBefore(':') ?: return null
    val id = topic.substringAfter(':', "")
    if (name == "draftChanged" && (id == "new" || isChatId(id)))
        return ChatChanges(draftTargets = setOf(id))
    if (!isChatId(id)) return null
    return when (name) {
        "chatThreadMessageCreated" -> ChatChanges(messageThreads = setOf(id))
        "chatThreadDetailChanged" -> ChatChanges(detailThreads = setOf(id))
        "chatThreadAutomationsChanged" -> ChatChanges(automationThreads = setOf(id))
        "chatThreadWorkflowsChanged" -> ChatChanges(workflowThreads = setOf(id))
        "chatThreadUsageChanged" -> ChatChanges(usageThreads = setOf(id))
        "chatArtifactCatalogChanged" -> ChatChanges(artifactThreads = setOf(id))
        "mailDraftChanged" -> ChatChanges(mailDraftIds = setOf(id.lowercase()))
        "browserUserActionChanged" -> ChatChanges(browserUserActionThreads = setOf(id.lowercase()))
        else -> null
    }
}
