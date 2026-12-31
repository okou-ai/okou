package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.isAuthorizationLostOrNotFound
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.settings.WorkspaceBillingSummary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive

internal sealed interface ConversationHandoff {
    val url: String

    data class Plan(override val url: String, val presentationPaywall: Boolean = false) :
        ConversationHandoff
}

internal enum class HandoffStatus {
    Open,
    Unavailable,
}

internal data class HandoffResult(
    val status: HandoffStatus,
    val tier: String? = null,
    val planKey: String? = null,
    val restrictedModels: Boolean? = null,
)

internal suspend fun ApiClient.readHandoff(
    request: ConversationHandoff,
    readBilling: suspend () -> WorkspaceBillingSummary,
): HandoffResult =
    when (request) {
        is ConversationHandoff.Plan -> {
            val billing = readBilling()
            HandoffResult(
                if (!request.presentationPaywall && billing.tier == "limited-free-1")
                    HandoffStatus.Unavailable
                else HandoffStatus.Open,
                tier = billing.tier,
                planKey = billing.planKey,
                restrictedModels = billing.restrictedBuiltInModels,
            )
        }
    }

class ConversationHandoffModel
internal constructor(
    private val read: suspend (ConversationHandoff) -> HandoffResult,
    private val onFailure: (ApiFailure) -> Unit,
    private val onPlanChanged: () -> Unit = {},
    private val scope: CoroutineScope,
) {
    internal data class Entry(
        val result: HandoffResult? = null,
        val busy: Boolean = false,
        val failed: Boolean = false,
    )

    private val mutable = MutableStateFlow<Map<ConversationHandoff, Entry>>(emptyMap())
    internal val state = mutable.asStateFlow()
    private val cards = ConversationCardTracker<ConversationHandoff>(scope)
    private val reads = mutableMapOf<ConversationHandoff, CoalescedRead<Entry>>()

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.billing) refreshPlans()
    }

    internal fun currentEntry(request: ConversationHandoff): Entry =
        mutable.value[request] ?: Entry(busy = true)

    internal fun observe(request: ConversationHandoff): Flow<Entry> =
        mutable.map { it[request] ?: Entry(busy = true) }.distinctUntilChanged()

    internal fun activate(request: ConversationHandoff) {
        if (!cards.activate(request)) return
        refresh(request)
    }

    internal fun deactivate(request: ConversationHandoff) {
        if (!cards.deactivate(request)) return
        reads[request]?.cancel()
        pruneInactive(request)
    }

    internal fun refreshPlans() {
        for (request in cards.visibleKeys) refresh(request)
    }

    private fun refresh(request: ConversationHandoff) {
        if (!scope.isActive || !cards.isVisible(request)) return
        reads.getOrPut(request) { createRead(request) }.refresh()
    }

    private fun createRead(request: ConversationHandoff): CoalescedRead<Entry> {
        var previous = Entry()
        return CoalescedRead(
            scope = scope,
            canRead = { cards.isVisible(request) },
            onStart = {
                // CoalescedRead skips onFailure when another read is queued. Keep the idle entry.
                val current = mutable.value[request] ?: Entry()
                if (!current.busy) {
                    previous = current
                    put(request, current.copy(busy = true))
                }
            },
            read = { Entry(read(request)) },
            onSuccess = { next ->
                put(request, next)
                if (previous.result != null && previous.result != next.result) onPlanChanged()
            },
            isAccessDenied = Throwable::isAuthorizationLostOrNotFound,
            onFailure = { error, denied ->
                if (error !is ApiFailure) throw error
                when {
                    error.isWorkspaceSessionFailure() -> {
                        put(request, Entry())
                        onFailure(error)
                    }
                    denied -> put(request, Entry(HandoffResult(HandoffStatus.Unavailable)))
                    else -> put(request, previous.copy(failed = true))
                }
            },
            onFinish = {
                reads.remove(request)
                if (mutable.value[request]?.busy == true) put(request, previous)
            },
        )
    }

    private fun put(request: ConversationHandoff, entry: Entry) {
        cards.markActive(request)
        mutable.update { it + (request to entry) }
    }

    private fun pruneInactive(request: ConversationHandoff) {
        val entries = mutable.value
        val entry = entries[request] ?: return
        if (cards.isVisible(request) || entry.busy) return
        val retain = entry.result != null
        val evicted = cards.keyToEvict(request, retain) ?: return
        mutable.update { it - evicted }
    }
}
