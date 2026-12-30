package ai.okou.android.artifacts

import kotlin.time.TimeMark
import kotlinx.serialization.Serializable

@Serializable
data class RelatedChatResource(
    val threadId: String,
    val title: String?,
    val lastActivityAt: String,
    val available: Boolean,
)

@Serializable
data class ConfirmedRelatedChatRead(
    val items: List<RelatedChatResource>,
    val confirmedAt: Long,
)

@Serializable
data class ConfirmedRelatedChats(
    val created: ConfirmedRelatedChatRead? = null,
    val communicating: ConfirmedRelatedChatRead? = null,
) {
    val oldestConfirmation: Long?
        get() = listOfNotNull(created?.confirmedAt, communicating?.confirmedAt).minOrNull()

    fun unavailable(id: String): Boolean =
        created?.items?.any { it.threadId == id && !it.available } == true ||
            communicating?.items?.any { it.threadId == id && !it.available } == true

    fun rows(): List<RelatedChatResource> {
        val grouped =
            (created?.items.orEmpty() + communicating?.items.orEmpty()).groupBy { it.threadId }
        return grouped.values
            .mapNotNull { entries ->
                if (entries.any { !it.available }) null else entries.maxBy { it.lastActivityAt }
            }
            .sortedWith(
                compareByDescending<RelatedChatResource> { it.lastActivityAt }
                    .thenBy { it.threadId },
            )
    }
}

data class RelatedChatResourcesState(
    val confirmed: ConfirmedRelatedChats? = null,
    val failure: RelatedChatReadFailure? = null,
    val checking: Boolean = false,
    val readStart: TimeMark? = null,
    val syncingStale: Boolean = false,
    val refreshFailure: ArtifactRefreshFailure? = null,
    val unavailableIds: Set<String> = emptySet(),
) {
    fun unavailable(id: String): Boolean =
        id in unavailableIds || confirmed?.unavailable(id) == true

    fun rows(): List<RelatedChatResource> {
        val rows = confirmed?.rows().orEmpty()
        if (unavailableIds.isEmpty()) return rows
        return rows.filter { it.threadId !in unavailableIds }
    }
}

enum class RelatedChatReadFailure {
    Temporary,
    AccessLost,
}

@Serializable data class WorkflowResource(val id: String, val title: String)

@Serializable
data class ConfirmedWorkflowResources(
    val items: List<WorkflowResource>,
    val confirmedAt: Long,
)

data class WorkflowResourcesState(
    val confirmed: ConfirmedWorkflowResources? = null,
    val checking: Boolean = false,
    val readStart: TimeMark? = null,
    val syncingStale: Boolean = false,
    val failed: Boolean = false,
    val denied: Boolean = false,
    val confirmedIds: Set<String>? = null,
    val refreshFailure: ArtifactRefreshFailure? = null,
)
