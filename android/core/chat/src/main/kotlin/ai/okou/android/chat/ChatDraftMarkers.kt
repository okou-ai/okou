package ai.okou.android.chat

import java.util.concurrent.atomic.AtomicLong

/** Shared monotonic order for list reads and confirmed draft observations. */
object ChatDraftOrder {
    private val sequence = AtomicLong()

    fun next(): Long = sequence.incrementAndGet()

    fun current(): Long = sequence.get()
}

/** Confirmed draft observation ordered against list reads started at a known sequence point. */
interface OrderedDraftMarker {
    val hasContent: Boolean
    val order: Long
}

data class ConfirmedDraftMarker(
    override val hasContent: Boolean,
    override val order: Long = ChatDraftOrder.next(),
) : OrderedDraftMarker

fun List<ConfirmedChat>.confirmedDraftIds(): Set<String> =
    mapNotNullTo(mutableSetOf()) { if (it.hasDraft == true) it.id else null }

fun resolveDraftThreadIds(
    confirmedIds: Set<String>,
    confirmedDrafts: Map<String, OrderedDraftMarker> = emptyMap(),
    localOverrides: Map<String, Boolean> = emptyMap(),
    listReadOrder: Long = 0,
): Set<String> = buildSet {
    addAll(confirmedIds)
    for ((id, saved) in confirmedDrafts) {
        if (saved.order <= listReadOrder) continue
        if (saved.hasContent) add(id) else remove(id)
    }
    // Edits and submitted drafts take precedence over both sources of confirmed state.
    for ((id, hasContent) in localOverrides) {
        if (hasContent) add(id) else remove(id)
    }
}
