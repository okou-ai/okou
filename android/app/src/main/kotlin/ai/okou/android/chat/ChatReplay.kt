package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.ChatArchive
import ai.okou.android.api.generated.ChatArchiveChatThreadsItem
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValue
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemModelSettingsValueEffort
import ai.okou.android.api.generated.ChatArchiveChatThreadsItemServiceTier
import ai.okou.android.api.generated.ChatEventsEventsItem
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1
import ai.okou.android.api.generated.ChatEventsEventsItemVariant1Kind
import ai.okou.android.api.generated.ChatEventsEventsItemVariant2
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

typealias ConfirmedChat = ChatArchiveChatThreadsItem

internal fun requireChatWire(valid: Boolean) {
    if (!valid) throw ApiFailure.IncompatibleResponse()
}

@Serializable
data class ChatCursor(val eventId: String? = null, val seqId: Long = 0) {
    fun validate() {
        requireChatWire((eventId == null && seqId == 0L) || (eventId != null && seqId > 0))
        eventId?.let { requireChatId(it) }
    }
}

@Serializable
data class ChatCheckpoint(
    val archive: ChatArchive,
    val snapshotCursor: ChatCursor,
    val events: List<ChatEventsEventsItem>,
    val cursor: ChatCursor,
) {
    @Transient @Volatile private var validated = false

    internal fun containsEvent(eventId: String): Boolean =
        snapshotCursor.eventId == eventId || events.any { it.cursor().eventId == eventId }

    fun validate() {
        if (validated) return
        snapshotCursor.validate()
        cursor.validate()
        val threads = HashSet<String>(archive.chatThreads.size * 2)
        archive.chatThreads.forEach { row ->
            requireChatId(row.id)
            row.projectId?.let(::requireChatId)
            requireChatWire(threads.add(row.id))
            chatTime(row.createdAt)
            chatTime(row.updatedAt)
            chatTime(row.sortAt)
            row.pinnedAt?.let(::chatTime)
        }
        var previous = snapshotCursor.seqId
        val identities =
            HashSet<String>((events.size + 1) * 2).apply { snapshotCursor.eventId?.let(::add) }
        events.forEach { event ->
            val next = validateChatEvent(event, previous, identities)
            previous = next.seqId
        }
        requireChatWire(cursor == (events.lastOrNull()?.cursor() ?: snapshotCursor))
        validated = true
    }

    internal fun extendValidated(
        events: List<ChatEventsEventsItem>,
        cursor: ChatCursor,
    ): ChatCheckpoint {
        check(validated)
        return copy(events = events, cursor = cursor).also { it.validated = true }
    }
}

internal fun validateChatEvent(
    event: ChatEventsEventsItem,
    previousSeqId: Long,
    identities: MutableSet<String>,
): ChatCursor {
    val next = event.cursor()
    next.validate()
    requireChatId(event.threadId())
    when (event) {
        is ChatEventsEventsItemVariant1 -> {
            event.projectId?.let(::requireChatId)
            chatTime(event.createdAt)
        }
        is ChatEventsEventsItemVariant2 -> {
            event.projectId?.let(::requireChatId)
            chatTime(event.createdAt)
        }
    }
    requireChatWire(next.seqId > previousSeqId && identities.add(checkNotNull(next.eventId)))
    return next
}

internal fun isChatId(value: String): Boolean {
    if (value.length != 36) return false
    for (index in 0 until 36) {
        val ch = value[index]
        if (index == 8 || index == 13 || index == 18 || index == 23) {
            if (ch != '-') return false
        } else if (ch !in '0'..'9' && ch !in 'a'..'f' && ch !in 'A'..'F') {
            return false
        }
    }
    return true
}

internal fun requireChatId(value: String) = requireChatWire(isChatId(value))

internal fun ChatEventsEventsItem.cursor(): ChatCursor =
    when (this) {
        is ChatEventsEventsItemVariant1 -> ChatCursor(id, seqId)
        is ChatEventsEventsItemVariant2 -> ChatCursor(id, seqId)
    }

internal fun ChatEventsEventsItem.threadId(): String =
    when (this) {
        is ChatEventsEventsItemVariant1 -> chatThreadId
        is ChatEventsEventsItemVariant2 -> chatThreadId
    }

internal data class ChatTimestamp(val milliseconds: Long, val subMillisecond: String) :
    Comparable<ChatTimestamp> {
    override fun compareTo(other: ChatTimestamp): Int =
        milliseconds.compareTo(other.milliseconds).takeIf { it != 0 }
            ?: subMillisecond.compareTo(other.subMillisecond)
}

/** Only historical pin keys truncate to milliseconds, matching JS Date.parse. */
internal fun chatTime(value: String): Long = parseChatTimeMillis(value)

/** SQL times without a suffix are UTC; recency retains sub-millisecond precision. */
internal fun chatTimestamp(value: String): ChatTimestamp {
    val millis = parseChatTimeMillis(value)
    val subMillisecond = extractSubMillisecond(value)
    return ChatTimestamp(millis, subMillisecond)
}

private fun asciiDigit(ch: Char): Int =
    if (ch in '0'..'9') ch - '0' else throw ApiFailure.IncompatibleResponse()

private fun parseDigits2(value: String, offset: Int): Int =
    asciiDigit(value[offset]) * 10 + asciiDigit(value[offset + 1])

private fun parseDigits4(value: String, offset: Int): Int =
    asciiDigit(value[offset]) * 1000 +
        asciiDigit(value[offset + 1]) * 100 +
        asciiDigit(value[offset + 2]) * 10 +
        asciiDigit(value[offset + 3])

private fun daysInMonth(year: Int, month: Int): Int =
    when (month) {
        1,
        3,
        5,
        7,
        8,
        10,
        12 -> 31
        4,
        6,
        9,
        11 -> 30
        2 -> if (year % 4 == 0 && (year % 100 != 0 || year % 400 == 0)) 29 else 28
        else -> 0
    }

private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val adjustedYear = if (month <= 2) year - 1 else year
    val era = if (adjustedYear >= 0) adjustedYear / 400 else (adjustedYear - 399) / 400
    val yearOfEra = adjustedYear - era * 400
    val dayOfYear = (153 * (month + (if (month > 2) -3 else 9)) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era.toLong() * 146_097L + dayOfEra.toLong() - 719_468L
}

private fun parseChatTimeMillis(value: String): Long {
    val length = value.length
    requireChatWire(length >= 19)
    val separator = value[10]
    requireChatWire(
        value[4] == '-' &&
            value[7] == '-' &&
            (separator == 'T' || separator == ' ') &&
            value[13] == ':' &&
            value[16] == ':',
    )
    val year = parseDigits4(value, 0)
    val month = parseDigits2(value, 5)
    val day = parseDigits2(value, 8)
    requireChatWire(year >= 1 && month in 1..12 && day in 1..daysInMonth(year, month))
    val hour = parseDigits2(value, 11)
    val minute = parseDigits2(value, 14)
    val second = parseDigits2(value, 17)
    requireChatWire(hour in 0..23 && minute in 0..59 && second in 0..59)
    var index = 19
    var millis = 0
    if (index < length && value[index] == '.') {
        index++
        val fracStart = index
        while (index < length && value[index] in '0'..'9') index++
        val fracLength = index - fracStart
        requireChatWire(fracLength > 0)
        val d0 = value[fracStart] - '0'
        val d1 = if (fracLength > 1) value[fracStart + 1] - '0' else 0
        val d2 = if (fracLength > 2) value[fracStart + 2] - '0' else 0
        millis = d0 * 100 + d1 * 10 + d2
    }
    var offsetMillis = 0L
    if (index < length) {
        when (val zoneChar = value[index]) {
            'Z' -> {
                index++
                requireChatWire(index == length)
            }
            '+',
            '-' -> {
                val sign = if (zoneChar == '+') 1L else -1L
                val offsetHour: Int
                val offsetMinute: Int
                when (length - index) {
                    5 -> {
                        offsetHour = parseDigits2(value, index + 1)
                        offsetMinute = parseDigits2(value, index + 3)
                    }
                    6 -> {
                        requireChatWire(value[index + 3] == ':')
                        offsetHour = parseDigits2(value, index + 1)
                        offsetMinute = parseDigits2(value, index + 4)
                    }
                    else -> throw ApiFailure.IncompatibleResponse()
                }
                requireChatWire(offsetHour in 0..23 && offsetMinute in 0..59)
                offsetMillis = sign * (offsetHour * 3_600_000L + offsetMinute * 60_000L)
            }
            else -> throw ApiFailure.IncompatibleResponse()
        }
    }
    val epochDays = daysFromCivil(year, month, day)
    val secondOfDay = hour * 3_600L + minute * 60L + second
    return epochDays * 86_400_000L + secondOfDay * 1_000L + millis - offsetMillis
}

private fun extractSubMillisecond(value: String): String {
    if (value.length <= 23 || value[19] != '.') return ""
    var end = 20
    val length = value.length
    while (end < length && value[end] in '0'..'9') end++
    if (end <= 23) return ""
    while (end > 23 && value[end - 1] == '0') end--
    return if (end > 23) value.substring(23, end) else ""
}

internal data class ReplayedChats(
    val threads: List<ConfirmedChat>,
    val byRecency: List<ConfirmedChat>,
    val pending: Map<String, List<ChatEventsEventsItem>> = emptyMap(),
)

private const val INCREMENTAL_REPLAY_MAX_TOUCHED = 64

fun replayChats(checkpoint: ChatCheckpoint): List<ConfirmedChat> =
    replayChatList(checkpoint).threads

/** Full-tail replay preserves metadata updates that precede a thread's creation. */
internal fun replayChatList(
    checkpoint: ChatCheckpoint,
    baseline: ChatCheckpoint? = null,
    baselineRows: ReplayedChats? = null,
): ReplayedChats {
    checkpoint.validate()
    if (
        baseline != null &&
            baselineRows != null &&
            checkpoint.archive === baseline.archive &&
            checkpoint.snapshotCursor == baseline.snapshotCursor &&
            hasIdenticalEventPrefix(checkpoint.events, baseline.events)
    ) {
        if (checkpoint.events.size == baseline.events.size) return baselineRows
        val added = checkpoint.events.subList(baseline.events.size, checkpoint.events.size)
        val touchedIds = HashSet<String>(added.size * 2)
        for (event in added) touchedIds.add(event.threadId())
        val previousRecency = baselineRows.byRecency
        if (
            touchedIds.size <= INCREMENTAL_REPLAY_MAX_TOUCHED &&
                touchedIds.size * 4 < previousRecency.size
        ) {
            return replayChatTailIncrementally(previousRecency, baselineRows, added, touchedIds)
        }
    }
    return replayChatListFull(checkpoint)
}

private fun hasIdenticalEventPrefix(
    events: List<ChatEventsEventsItem>,
    prefix: List<ChatEventsEventsItem>,
): Boolean {
    if (events.size < prefix.size) return false
    for (index in prefix.indices) {
        if (events[index] !== prefix[index]) return false
    }
    return true
}

private fun replayChatListFull(checkpoint: ChatCheckpoint): ReplayedChats {
    val archiveRows = checkpoint.archive.chatThreads
    val rows = LinkedHashMap<String, ConfirmedChat>(archiveRows.size * 2)
    for (row in archiveRows) rows[row.id] = row
    val pending = mutableMapOf<String, MutableList<ChatEventsEventsItem>>()
    checkpoint.events.forEach { applyChatEvent(it, rows, pending) }
    val times = HashMap<String, ChatTimestamp>(rows.size * 2)
    for (row in rows.values) times[row.id] = chatTimestamp(row.sortAt)
    val byRecency =
        rows.values.sortedWith(
            compareByDescending<ConfirmedChat> { times.getValue(it.id) }.thenByDescending { it.id },
        )
    val retainedPending =
        if (pending.isEmpty()) emptyMap()
        else pending.mapValues { (_, updates) -> updates.toList() }
    return ReplayedChats(orderChatPins(byRecency), byRecency, retainedPending)
}

private fun replayChatTailIncrementally(
    previousRecency: List<ConfirmedChat>,
    baselineRows: ReplayedChats,
    added: List<ChatEventsEventsItem>,
    touchedIds: Set<String>,
): ReplayedChats {
    val rows = HashMap<String, ConfirmedChat>(touchedIds.size * 2)
    val oldIndices = HashMap<String, Int>(touchedIds.size * 2)
    var remaining = touchedIds.size
    for (index in previousRecency.indices) {
        val row = previousRecency[index]
        if (row.id in touchedIds) {
            rows[row.id] = row
            oldIndices[row.id] = index
            if (--remaining == 0) break
        }
    }
    val localPending = mutableMapOf<String, MutableList<ChatEventsEventsItem>>()
    val basePending = baselineRows.pending
    if (basePending.isNotEmpty()) {
        for (id in touchedIds) {
            basePending[id]?.let { localPending[id] = it.toMutableList() }
        }
    }
    for (event in added) applyChatEvent(event, rows, localPending)

    val nextPending =
        if (basePending.isEmpty() && localPending.isEmpty()) emptyMap()
        else {
            buildMap(basePending.size + localPending.size) {
                for ((id, updates) in basePending) {
                    if (id !in touchedIds) put(id, updates)
                }
                for ((id, updates) in localPending) {
                    if (updates.isNotEmpty()) put(id, updates.toList())
                }
            }
        }

    if (rows.isEmpty() && oldIndices.isEmpty()) {
        return if (nextPending == basePending) baselineRows
        else baselineRows.copy(pending = nextPending)
    }

    var canReplaceInPlace = rows.size == oldIndices.size
    if (canReplaceInPlace) {
        for ((id, oldIndex) in oldIndices) {
            val updated = rows[id]
            if (updated == null || updated.sortAt != previousRecency[oldIndex].sortAt) {
                canReplaceInPlace = false
                break
            }
        }
    }
    if (canReplaceInPlace) {
        val nextByRecency = ArrayList(previousRecency)
        var pinStateChanged = false
        for ((id, oldIndex) in oldIndices) {
            val before = previousRecency[oldIndex]
            val after = rows.getValue(id)
            nextByRecency[oldIndex] = after
            if (before.pinnedAt != after.pinnedAt || before.pinOrder != after.pinOrder) {
                pinStateChanged = true
            }
        }
        val nextThreads =
            if (!pinStateChanged && baselineRows.threads === previousRecency) {
                nextByRecency
            } else {
                orderChatPins(nextByRecency)
            }
        return ReplayedChats(nextThreads, nextByRecency, nextPending)
    }

    val inserted =
        rows.values
            .map { it to chatTimestamp(it.sortAt) }
            .sortedWith(
                compareByDescending<Pair<ConfirmedChat, ChatTimestamp>> { it.second }
                    .thenByDescending { it.first.id },
            )
    val insertionPositions = IntArray(inserted.size)
    var searchLo = 0
    val previousSize = previousRecency.size
    for (i in inserted.indices) {
        val (candidate, candidateTime) = inserted[i]
        if (
            searchLo < previousSize &&
                compareRecencyDescending(
                    candidate,
                    candidateTime,
                    previousRecency[searchLo],
                    chatTimestamp(previousRecency[searchLo].sortAt),
                ) <= 0
        ) {
            insertionPositions[i] = searchLo
        } else {
            var lo = searchLo
            var hi = previousSize
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val existing = previousRecency[mid]
                if (
                    compareRecencyDescending(
                        existing,
                        chatTimestamp(existing.sortAt),
                        candidate,
                        candidateTime,
                    ) < 0
                ) {
                    lo = mid + 1
                } else {
                    hi = mid
                }
            }
            insertionPositions[i] = lo
            searchLo = lo
        }
    }

    val nextByRecency = ArrayList<ConfirmedChat>(previousSize - oldIndices.size + inserted.size)
    var nextInsert = 0
    for (index in 0 until previousSize) {
        while (nextInsert < inserted.size && insertionPositions[nextInsert] == index) {
            nextByRecency.add(inserted[nextInsert].first)
            nextInsert++
        }
        val existing = previousRecency[index]
        if (existing.id !in touchedIds) {
            nextByRecency.add(existing)
        }
    }
    while (nextInsert < inserted.size) {
        nextByRecency.add(inserted[nextInsert].first)
        nextInsert++
    }
    return ReplayedChats(orderChatPins(nextByRecency), nextByRecency, nextPending)
}

private fun compareRecencyDescending(
    left: ConfirmedChat,
    leftTime: ChatTimestamp,
    right: ConfirmedChat,
    rightTime: ChatTimestamp,
): Int = rightTime.compareTo(leftTime).takeIf { it != 0 } ?: right.id.compareTo(left.id)

private fun applyChatEvent(
    event: ChatEventsEventsItem,
    rows: MutableMap<String, ConfirmedChat>,
    pending: MutableMap<String, MutableList<ChatEventsEventsItem>>,
) {
    if (event is ChatEventsEventsItemVariant2) {
        val row = rows[event.chatThreadId]
        if (row == null) pending.getOrPut(event.chatThreadId) { mutableListOf() }.add(event)
        else
            rows[event.chatThreadId] =
                row.copy(projectId = event.projectId, updatedAt = event.createdAt)
        return
    }
    event as ChatEventsEventsItemVariant1
    val kind = event.kind
    val id = event.chatThreadId
    if (kind == ChatEventsEventsItemVariant1Kind.CREATED) {
        rows[id] =
            ConfirmedChat(
                id = id,
                projectId = event.projectId,
                title = event.title,
                createdAt = event.createdAt,
                updatedAt = event.createdAt,
                sortAt = event.createdAt,
                pinnedAt = null,
                archived = false,
                renamedAt = null,
                hidden = event.hidden ?: false,
                muted = false,
                selectedModel = event.selectedModel,
                serviceTier =
                    event.serviceTier?.let {
                        ChatArchiveChatThreadsItemServiceTier.valueOf(it.name)
                    },
                computerUseHostId = event.computerUseHostId,
                cloudBrowserEnabled = event.cloudBrowserEnabled ?: false,
                modelSettings =
                    event.modelSettings?.mapValues { (_, setting) ->
                        ChatArchiveChatThreadsItemModelSettingsValue(
                            setting.effort?.let {
                                ChatArchiveChatThreadsItemModelSettingsValueEffort.valueOf(
                                    it.name,
                                )
                            },
                        )
                    },
            )
        pending.remove(id)?.let { queued ->
            val createdTime = chatTimestamp(event.createdAt)
            queued.forEach { update ->
                val time =
                    when (update) {
                        is ChatEventsEventsItemVariant1 -> update.createdAt
                        is ChatEventsEventsItemVariant2 -> update.createdAt
                    }
                if (chatTimestamp(time) >= createdTime) applyChatEvent(update, rows, pending)
            }
        }
        return
    }
    if (kind == ChatEventsEventsItemVariant1Kind.DELETED) {
        rows.remove(id)
        return
    }
    val row = rows[id]
    if (row == null) {
        if (
            kind == ChatEventsEventsItemVariant1Kind.MODEL_SELECTION_UPDATED ||
                kind == ChatEventsEventsItemVariant1Kind.SERVICE_TIER_UPDATED ||
                kind == ChatEventsEventsItemVariant1Kind.COMPUTER_USE_HOST_UPDATED
        ) {
            pending.getOrPut(id) { mutableListOf() }.add(event)
        }
        return
    }
    if (kind == ChatEventsEventsItemVariant1Kind.SORT_TOUCHED) {
        rows[id] =
            when {
                event.hidden != null -> row.copy(hidden = event.hidden)
                event.muted != null -> row.copy(muted = event.muted)
                event.pinOrder != null ->
                    row.copy(
                        pinOrder = if (row.pinnedAt != null) event.pinOrder else row.pinOrder,
                    )
                else ->
                    row.copy(
                        sortAt =
                            if (chatTimestamp(event.createdAt) > chatTimestamp(row.sortAt))
                                event.createdAt
                            else row.sortAt,
                    )
            }
        return
    }
    val updated =
        when (kind) {
            ChatEventsEventsItemVariant1Kind.RENAMED ->
                row.copy(title = event.title, renamedAt = event.createdAt)
            ChatEventsEventsItemVariant1Kind.PINNED ->
                row.copy(pinnedAt = event.createdAt, pinOrder = event.pinOrder)
            ChatEventsEventsItemVariant1Kind.UNPINNED -> row.copy(pinnedAt = null, pinOrder = null)
            ChatEventsEventsItemVariant1Kind.ARCHIVED -> row.copy(archived = true)
            ChatEventsEventsItemVariant1Kind.UNARCHIVED -> row.copy(archived = false)
            ChatEventsEventsItemVariant1Kind.SERVICE_TIER_UPDATED ->
                row.copy(
                    serviceTier =
                        event.serviceTier?.let {
                            ChatArchiveChatThreadsItemServiceTier.valueOf(it.name)
                        },
                )
            ChatEventsEventsItemVariant1Kind.COMPUTER_USE_HOST_UPDATED ->
                row.copy(
                    computerUseHostId = event.computerUseHostId,
                    cloudBrowserEnabled = event.cloudBrowserEnabled ?: false,
                )
            ChatEventsEventsItemVariant1Kind.MODEL_SELECTION_UPDATED -> {
                val patch = event.modelSettingsPatch
                row.copy(
                    selectedModel = event.selectedModel,
                    modelSettings =
                        if (patch == null) row.modelSettings
                        else
                            row.modelSettings.orEmpty() +
                                (patch.model to
                                    ChatArchiveChatThreadsItemModelSettingsValue(
                                        ChatArchiveChatThreadsItemModelSettingsValueEffort.valueOf(
                                            patch.effort.name,
                                        ),
                                    )),
                )
            }
        }
    rows[id] = updated.copy(updatedAt = event.createdAt)
}

internal fun orderChatPins(byRecency: List<ConfirmedChat>): List<ConfirmedChat> {
    var firstPin = -1
    for (index in byRecency.indices) {
        if (byRecency[index].pinnedAt != null) {
            firstPin = index
            break
        }
    }
    if (firstPin < 0) return byRecency
    val pinned = mutableListOf<ConfirmedChat>()
    for (index in firstPin until byRecency.size) {
        val row = byRecency[index]
        if (row.pinnedAt != null) pinned.add(row)
    }
    val orderedPins =
        if (pinned.size <= 1) pinned
        else {
            val ranks = HashMap<String, String>(pinned.size * 2)
            for (row in pinned) ranks[row.id] = row.effectivePinOrder()
            pinned.sortedWith(
                compareBy<ConfirmedChat> { ranks.getValue(it.id) }.thenByDescending { it.id },
            )
        }
    val result = ArrayList<ConfirmedChat>(byRecency.size)
    result.addAll(orderedPins)
    for (row in byRecency) {
        if (row.pinnedAt == null) result.add(row)
    }
    return result
}

internal fun findChatsByIds(
    rows: List<ConfirmedChat>,
    ids: Set<String>,
): Map<String, ConfirmedChat> {
    if (ids.isEmpty() || rows.isEmpty()) return emptyMap()
    val found = HashMap<String, ConfirmedChat>(ids.size * 2)
    val targetCount = ids.size
    for (row in rows) {
        if (row.id in ids) {
            found[row.id] = row
            if (found.size == targetCount) break
        }
    }
    return found
}

internal fun findPresentChatIds(
    rows: List<ConfirmedChat>,
    ids: Set<String>,
): Set<String> {
    if (ids.isEmpty() || rows.isEmpty()) return emptySet()
    val found = HashSet<String>(ids.size * 2)
    val targetCount = ids.size
    for (row in rows) {
        if (row.id in ids && found.add(row.id) && found.size == targetCount) break
    }
    return found
}
