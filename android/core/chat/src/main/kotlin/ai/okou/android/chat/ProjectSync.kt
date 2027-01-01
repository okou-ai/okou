package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ProjectArchive
import ai.okou.android.api.generated.ProjectArchiveProjectsItem
import ai.okou.android.api.generated.ProjectEventsEventsItem
import ai.okou.android.api.generated.ProjectEventsEventsItemKind
import ai.okou.android.api.generated.ProjectRecord
import ai.okou.android.api.generated.ProjectSnapshotVariant1
import ai.okou.android.api.generated.ProjectSnapshotVariant2
import ai.okou.android.api.generated.SyncFrontierStreamAction
import java.util.UUID
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

const val ProjectNameLimit = 120

/** Confirmed remote directory. Only the connection and absolute path go to the API. */
@Serializable
data class ProjectFolder(
    val deviceId: String,
    val path: String,
    val home: String,
    val computerName: String,
)

// A computer rename or a new home abbreviation only changes the displayed choice.
fun ProjectFolder?.matchesBinding(deviceId: String?, path: String?): Boolean =
    this?.deviceId == deviceId && this?.path == path

fun newProjectOperationId(wallMillis: Long): String {
    val random = UUID.randomUUID()
    // The Project API uses the UUIDv7 timestamp to bound receipt retries.
    val timestamp = wallMillis shl 16
    val versionAndRandom = 0x7000L or (random.mostSignificantBits and 0x0fffL)
    return UUID(timestamp or versionAndRandom, random.leastSignificantBits).toString()
}

fun isFreshProjectOperationId(id: String, wallMillis: Long): Boolean {
    val uuid = UUID.fromString(id)
    val issued = uuid.mostSignificantBits ushr 16
    val skew = 5.minutes.inWholeMilliseconds
    // Match the server's project-operation-id freshness check for receipt replay.
    return uuid.version() == 7 &&
        uuid.variant() == 2 &&
        issued <= wallMillis + skew &&
        issued > wallMillis - (7.days.inWholeMilliseconds - skew)
}

typealias ConfirmedProject = ProjectArchiveProjectsItem

private fun String.isValidProjectName(): Boolean =
    !isBlankWebDraft() && hasAtMostCodePoints(ProjectNameLimit)

fun ProjectRecord.asConfirmedProject(expectedId: String): ConfirmedProject {
    if (id != expectedId || !name.isValidProjectName()) throw ApiFailure.IncompatibleResponse()
    // Validate the timestamp used to rank a receipt without a sort order.
    if (sortOrder == null) chatTime(createdAt)
    return ConfirmedProject(
        id,
        name,
        createdAt,
        updatedAt,
        sortOrder,
        archived,
        lastArchivedAt,
        deviceId,
        path,
    )
}

private fun ProjectEventsEventsItem.cursor() = ChatCursor(id, seqId)

@Serializable
data class ProjectCheckpoint(
    val archive: ProjectArchive,
    val events: List<ProjectEventsEventsItem> = emptyList(),
) {
    @Transient @Volatile private var validated = false

    val snapshotCursor: ChatCursor
        get() = ChatCursor(archive.latestEventId, archive.latestSeqId)

    val cursor: ChatCursor
        get() = events.lastOrNull()?.cursor() ?: snapshotCursor

    fun validate() {
        if (validated) return
        snapshotCursor.validate()
        val projectIds = HashSet<String>(archive.projects.size * 2)
        archive.projects.forEach {
            requireChatId(it.id)
            requireChatWire(projectIds.add(it.id))
            requireChatWire(it.name.isValidProjectName())
        }
        var previous = snapshotCursor.seqId
        val identities =
            HashSet<String>((events.size + 1) * 2).apply { snapshotCursor.eventId?.let(::add) }
        events.forEach {
            val next = validateProjectEvent(it, previous, identities)
            previous = next.seqId
        }
        validated = true
    }

    internal fun extendValidated(events: List<ProjectEventsEventsItem>): ProjectCheckpoint {
        check(validated)
        return copy(events = events).also { it.validated = true }
    }
}

private fun validateProjectEvent(
    event: ProjectEventsEventsItem,
    previousSeqId: Long,
    identities: MutableSet<String>,
): ChatCursor {
    val next = event.cursor()
    next.validate()
    requireChatId(event.projectId)
    requireChatWire(next.seqId > previousSeqId && identities.add(event.id))
    return next
}

private fun ConfirmedProject.effectiveSortOrder(): String =
    sortOrder ?: "a0${chatTime(createdAt).toString().padStart(17, '0')}1"

private class ProjectOrderEntry(
    val project: ConfirmedProject,
    val sortKey: ByteArray,
    val idBytes: ByteArray,
)

private fun compareByteArrays(left: ByteArray, right: ByteArray): Int {
    for (index in 0 until minOf(left.size, right.size)) {
        val difference = (left[index].toInt() and 255) - (right[index].toInt() and 255)
        if (difference != 0) return difference
    }
    return left.size.compareTo(right.size)
}

/** Web's Project projection: metadata changes cannot fabricate a missing creation. */
fun replayProjects(checkpoint: ProjectCheckpoint): List<ConfirmedProject> {
    checkpoint.validate()
    val projects = checkpoint.archive.projects.associateByTo(linkedMapOf()) { it.id }
    checkpoint.events.forEach { event ->
        val existing = projects[event.projectId]
        when (event.kind) {
            ProjectEventsEventsItemKind.DELETED -> projects.remove(event.projectId)
            ProjectEventsEventsItemKind.SORT_UPDATED -> {
                requireChatWire(existing != null && event.sortOrder != null)
                projects[event.projectId] =
                    checkNotNull(existing)
                        .copy(sortOrder = event.sortOrder, updatedAt = event.createdAt)
            }
            ProjectEventsEventsItemKind.CREATED,
            ProjectEventsEventsItemKind.RENAMED -> {
                val name = event.name
                requireChatWire(name != null)
                requireChatWire(
                    event.kind != ProjectEventsEventsItemKind.RENAMED || existing != null,
                )
                projects[event.projectId] =
                    ConfirmedProject(
                        id = event.projectId,
                        name = checkNotNull(name),
                        createdAt = existing?.createdAt ?: event.createdAt,
                        updatedAt = event.createdAt,
                        sortOrder = event.sortOrder ?: existing?.sortOrder,
                        archived = event.archived ?: existing?.archived,
                        lastArchivedAt = event.lastArchivedAt ?: existing?.lastArchivedAt,
                        deviceId = event.deviceId ?: existing?.deviceId,
                        path = event.path ?: existing?.path,
                    )
            }
        }
    }
    projects.values.forEach { it.lastArchivedAt?.let(::chatTime) }
    return projects.values.inProjectOrder()
}

fun Iterable<ConfirmedProject>.inProjectOrder(): List<ConfirmedProject> {
    val list = toList()
    if (list.size <= 1) return list
    return list
        .map { project ->
            ProjectOrderEntry(
                project,
                project.effectiveSortOrder().toByteArray(Charsets.UTF_8),
                project.id.toByteArray(Charsets.UTF_8),
            )
        }
        .sortedWith { left, right ->
            compareByteArrays(left.sortKey, right.sortKey).takeIf { it != 0 }
                ?: compareByteArrays(left.idBytes, right.idBytes)
        }
        .map { it.project }
}

/** Independent Project snapshot/tail, with Web's cursor recovery and no event compaction. */
class ProjectSync(
    private val service: ProjectMetadataReader,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    /** An unchanged checkpoint needs no disk transaction. */
    data class Result(val checkpoint: ProjectCheckpoint, val changed: Boolean)

    suspend fun synchronize(cached: ProjectCheckpoint?): Result =
        withContext(dispatcher) {
            val frontier = service.takeProjectsFrontier()
            if (frontier?.action == SyncFrontierStreamAction.UPTODATE && cached != null) {
                cached.validate()
                return@withContext Result(cached, changed = false)
            }
            // Project's zero sequence is a valid cached cursor, unlike chat's absent cursor.
            var state: ProjectCheckpoint
            var replacement: Boolean
            var needsTail = true
            if (frontier?.action == SyncFrontierStreamAction.SNAPSHOT) {
                val url = frontier.url
                if (url != null) {
                    val archive = service.projectArchive(url)
                    state = ProjectCheckpoint(archive).also { it.validate() }
                    needsTail = frontier.hasTail != false
                } else if (frontier.hasTail == false) {
                    state =
                        ProjectCheckpoint(ProjectArchive(emptyList(), null, 0L)).also {
                            it.validate()
                        }
                    needsTail = false
                } else {
                    state = snapshot()
                }
                replacement = true
            } else {
                state = cached ?: snapshot()
                replacement = cached == null
            }
            var cursorFromSnapshot = replacement
            state.validate()
            var cursor = state.cursor
            var events: MutableList<ProjectEventsEventsItem>? = null
            var identities: HashSet<String>? = null
            var hasMore = needsTail
            while (hasMore) {
                val page =
                    try {
                        service.projectEvents(cursor.seqId)
                    } catch (error: ApiFailure.Http) {
                        if (error.status != 410 || cursorFromSnapshot) throw error
                        state = snapshot()
                        cursor = state.cursor
                        events = null
                        identities = null
                        replacement = true
                        cursorFromSnapshot = true
                        continue
                    }
                val incoming = page.events.filter { it.seqId > cursor.seqId }
                requireChatWire(!page.hasMore || incoming.isNotEmpty())
                if (incoming.isNotEmpty()) {
                    val collected = events ?: state.events.toMutableList().also { events = it }
                    val seen =
                        identities
                            ?: HashSet<String>((collected.size + incoming.size + 1) * 2).apply {
                                state.snapshotCursor.eventId?.let(::add)
                                for (existing in collected) add(existing.id)
                                identities = this
                            }
                    for (event in incoming) {
                        val next = validateProjectEvent(event, cursor.seqId, seen)
                        collected.add(event)
                        cursor = next
                    }
                    cursorFromSnapshot = false
                }
                hasMore = page.hasMore
            }
            val appended = events
            val checkpoint =
                if (appended != null) state.extendValidated(appended.toList()) else state
            Result(checkpoint, changed = replacement || appended != null)
        }

    private suspend fun snapshot(): ProjectCheckpoint {
        val archive =
            when (val descriptor = service.projectSnapshot()) {
                is ProjectSnapshotVariant1 ->
                    ProjectArchive(
                        descriptor.projects.map {
                            ConfirmedProject(
                                it.id,
                                it.name,
                                it.createdAt,
                                it.updatedAt,
                                it.sortOrder,
                                it.archived,
                                it.lastArchivedAt,
                                it.deviceId,
                                it.path,
                            )
                        },
                        descriptor.latestEventId,
                        descriptor.latestSeqId,
                    )
                is ProjectSnapshotVariant2 -> service.projectArchive(descriptor.url)
            }
        return ProjectCheckpoint(archive).also { it.validate() }
    }
}
