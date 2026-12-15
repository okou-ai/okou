package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorPermissionGrant
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.MemberApprovalReview
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class ConnectorPolicyApprovalStore(
    private val service: ConnectorService,
    composer: ChatComposerService,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
    private val onConnectorChanged: (String, String?) -> Unit = { _, _ -> },
    private val history: StateFlow<ConversationUiState>? = null,
    private val clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    private val onPermissionsChanged: (String) -> Unit = {},
    private val claims: ConnectorCardClaims = ConnectorCardClaims(),
) {
    internal data class PermissionRow(
        val permission: Permission,
        val connectorLabel: String,
        val icon: ConnectorBrandIcon?,
        val description: String?,
        val defaultDecision: Boolean?,
        val grant: ConnectorPermissionGrant?,
    ) {
        val allowed: Boolean?
            get() = grant?.allowed ?: defaultDecision
    }

    data class Branding(
        val label: String,
        val icon: ConnectorBrandIcon? = null,
        val customIconDataUrl: String? = null,
    )

    sealed interface Review {
        data class Member(val account: MemberApprovalReview, val branding: Branding?) : Review

        data class Rules(val rows: List<PermissionRow>, val duration: PermissionDuration?) : Review
    }

    data class Entry(
        val request: ConnectorConversationRequest,
        val phase: Phase = Phase.Initial,
        val followup: FollowupState = FollowupState.Idle,
        val review: Review? = null,
    ) {
        val action = request.action as Policy
        val member
            get() = (review as? Review.Member)?.account

        val branding
            get() = (review as? Review.Member)?.branding

        val permissions
            get() = (review as? Review.Rules)?.rows.orEmpty()

        val selectedDuration
            get() = (review as? Review.Rules)?.duration

        val followupPrompt: String?
            get() {
                val prompt = request.prompt ?: return null
                if (action !is MemberApproval) return prompt
                val kind = if (action.custom) "custom" else "builtin"
                val target = "$kind:${action.connector}"
                return "Before using the approved connector account, run okou connector account switch $target --connection-id ${action.connectionId}. Then continue: $prompt"
            }

        fun withDuration(duration: PermissionDuration?): Entry =
            if (review is Review.Rules) copy(review = review.copy(duration = duration)) else this

        fun withPermissions(rows: List<PermissionRow>) =
            copy(review = Review.Rules(rows, selectedDuration))

        val permissionsNeedingChange: Set<Permission>
            get() {
                val action = request.action as? Permissions ?: return emptySet()
                return permissions
                    .filter { it.allowed != action.allow }
                    .mapTo(mutableSetOf()) {
                        it.permission
                    }
            }

        val needsPolicyChange: Boolean
            get() =
                when (action) {
                    is MemberApproval -> member?.enabled == false
                    is Permissions -> permissionsNeedingChange.isNotEmpty()
                }
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val cards = ConversationCardTracker<String>(scope)
    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val entries = mutable.asStateFlow()
    private val activeReads = mutableSetOf<String>()
    private val actions = service.conversation
    private val permissionExpiries = mutableMapOf<String, Job>()

    init {
        scope.launch {
            permissionInvalidations.collect { change ->
                if (change == ConnectorPermissionInvalidation.Refresh) return@collect
                val sourceCardId = (change as? ConnectorPermissionInvalidation.CardApplied)?.cardId
                refreshVisible { id, entry -> id != sourceCardId && entry.action is Permissions }
            }
        }
    }

    fun currentEntry(id: String): Entry? = entries.value[id]?.let { reconcileEntry(id, it) }

    fun observeEntry(id: String): Flow<Entry?> =
        mutable.observeEntry(id, null, history) { entry, ui ->
            entry?.let { reconcileEntry(id, it, ui) }
        }

    internal fun activate(id: String, request: ConnectorConversationRequest) {
        if (!cards.activate(id)) return
        prepare(id, request)
    }

    fun deactivate(id: String) {
        if (cards.deactivate(id)) {
            permissionExpiries.remove(id)?.cancel()
            pruneInactive(id)
        }
    }

    fun onChatChanges(changes: ChatChanges) {
        if (
            !changes.resync &&
                !changes.connectorAccountAccess &&
                !changes.connectorPermissions &&
                changes.connectorSlugs.isEmpty()
        ) {
            return
        }
        refreshVisible { _, entry ->
            changes.resync ||
                when (val action = entry.action) {
                    is MemberApproval ->
                        changes.connectorAccountAccess ||
                            if (action.custom)
                                "custom:${action.connector}" in changes.connectorSlugs
                            else action.connector in changes.connectorSlugs
                    is Permissions ->
                        changes.connectorPermissions ||
                            action.items.any { it.slug in changes.connectorSlugs }
                }
        }
    }

    fun refreshCustomMembers(connectorId: String) {
        refreshVisible { _, entry ->
            val action = entry.action
            action is MemberApproval &&
                action.custom &&
                action.connector.equals(connectorId, ignoreCase = true)
        }
    }

    private fun refreshVisible(matches: (String, Entry) -> Boolean) {
        for (id in cards.visibleKeys) {
            val entry = entries.value[id] ?: continue
            if (matches(id, entry)) prepare(id, entry.request)
        }
    }

    private fun prepare(id: String, request: ConnectorConversationRequest) {
        val existing = currentEntry(id)
        if (existing != null && existing.request != request) return
        if (!claims.claim(id, request)) {
            if (existing == null) put(id, Entry(request, phase = Phase.Unavailable))
            return
        }
        val entry = existing ?: Entry(request)
        if (publishRecorded(id, entry)) return
        if (entry.followup == FollowupState.Sending) {
            cards.requestPending(id)
            return
        }
        if (entry.followup.isReceipt) return
        if (entry.followup == FollowupState.Failed) {
            if (entry.action is Permissions) put(id, entry)
            return
        }
        when (entry.phase) {
            Phase.Reading,
            Phase.CheckingPolicy,
            Phase.Applying -> {
                cards.requestPending(id)
                return
            }
            Phase.Initial,
            Phase.ReadFailed,
            Phase.Ready,
            Phase.ApplyFailed -> Unit
            Phase.Applied,
            Phase.Unavailable -> if (request.action !is Permissions) return
        }
        activeReads.add(id)
        put(id, entry.copy(phase = Phase.Reading))
        scope.launch {
            try {
                val loaded =
                    readWithBoundedRetry({ scope.isActive }) {
                        if (!cards.isVisible(id)) return@readWithBoundedRetry entry
                        load(entry)
                    }
                val current = entries.value[id] ?: return@launch
                if (current.phase == Phase.Reading && current.followup == FollowupState.Idle) {
                    put(id, loaded)
                }
            } catch (error: ApiFailure) {
                val current = entries.value[id]
                if (current?.phase != Phase.Reading || current.followup != FollowupState.Idle)
                    return@launch
                put(
                    id,
                    entry.copy(
                        phase =
                            when {
                                error.isConnectorUnavailable() -> Phase.Unavailable
                                entry.phase == Phase.ApplyFailed && error.isTransientApiFailure() ->
                                    Phase.ApplyFailed
                                else -> Phase.ReadFailed
                            },
                    ),
                )
                report(error)
            } finally {
                activeReads.remove(id)
                drainRefresh(id, request)
            }
        }
    }

    private suspend fun load(entry: Entry): Entry =
        readPolicyReview(entry, loadBranding = true)?.let { review ->
            review.copy(
                phase =
                    when {
                        entry.phase == Phase.Applied -> Phase.Applied
                        entry.phase == Phase.ApplyFailed && review.needsPolicyChange ->
                            Phase.ApplyFailed
                        else -> Phase.Ready
                    },
            )
        } ?: entry.copy(phase = Phase.Unavailable)

    private suspend fun loadPermissions(items: List<Permission>): List<PermissionRow>? =
        coroutineScope {
            val reads = Semaphore(4)
            val groups =
                items
                    .groupBy { it.slug }
                    .map { (slug, requests) ->
                        async {
                            reads.withPermit {
                                val review =
                                    actions.permissionReview(slug) ?: return@withPermit null
                                if (requests.any { !review.supports(it.name) })
                                    return@withPermit null
                                requests.map { item ->
                                    PermissionRow(
                                        item,
                                        review.label,
                                        review.icon,
                                        review.description(item.name),
                                        review.defaultDecision(item.name),
                                        review.grants[item.name],
                                    )
                                }
                            }
                        }
                    }
                    .awaitAll()
            if (groups.any { it == null }) null else groups.filterNotNull().flatten()
        }

    private suspend fun readPolicyReview(entry: Entry, loadBranding: Boolean = false): Entry? =
        when (val action = entry.action) {
            is MemberApproval -> {
                val review =
                    if (loadBranding && entry.branding == null) {
                        coroutineScope {
                            val branding = async { memberConnectorBranding(action) }
                            Review.Member(actions.memberApproval(action), branding.await())
                        }
                    } else Review.Member(actions.memberApproval(action), entry.branding)
                entry.copy(review = review)
            }
            is Permissions ->
                loadPermissions(action.items)?.let {
                    val review = entry.withPermissions(it.withActiveGrants(clock.now()))
                    // A read can confirm the last group of a previously partial save.
                    if (entry.request.prompt == null && !review.needsPolicyChange)
                        review.withDuration(null)
                    else review
                }
        }

    private suspend fun memberConnectorBranding(action: MemberApproval): Branding? =
        try {
            if (action.custom) {
                actions.customConnectorBranding(action.connector)?.let {
                    Branding(it.displayName, customIconDataUrl = it.iconDataUrl)
                }
            } else {
                val connector = service.detail(action.connector).entry
                Branding(connector.name, icon = connector.icon)
            }
        } catch (error: ApiFailure) {
            if (error.isWorkspaceSessionFailure()) throw error
            // The account and its member policy are authoritative even without catalog metadata.
            null
        }

    internal fun confirmPolicy(
        id: String,
        reviewed: Entry,
        duration: PermissionDuration? = null,
    ) {
        val entry = currentEntry(id) ?: return
        if (
            entry != reviewed ||
                entry.followup != FollowupState.Idle ||
                entry.phase != Phase.Ready && entry.phase != Phase.ApplyFailed
        )
            return
        val action = entry.action
        val changesConfirmed = reviewed.needsPolicyChange
        if (!changesConfirmed && entry.request.prompt == null) return
        if (publishRecorded(id, entry)) return
        val reviewedPermissions = reviewed.permissionsNeedingChange
        val pending = entry.copy(phase = Phase.CheckingPolicy)
        put(id, pending)
        scope.launch {
            try {
                val review = readPolicyReview(pending)
                if (publishRecorded(id, review ?: pending)) return@launch
                if (review == null) {
                    put(id, pending.copy(phase = Phase.Unavailable))
                    return@launch
                }
                val pendingPermissions = review.permissionsNeedingChange
                val needsNewConfirmation =
                    when (action) {
                        is MemberApproval -> review.needsPolicyChange && !changesConfirmed
                        is Permissions -> !reviewedPermissions.containsAll(pendingPermissions)
                    }
                if (needsNewConfirmation) {
                    put(id, review.copy(phase = Phase.Ready))
                    return@launch
                }
                put(id, review)
                if (review.needsPolicyChange) {
                    when (action) {
                        is MemberApproval -> {
                            val applying = review.copy(phase = Phase.Applying)
                            put(id, applying)
                            actions.approve(action)
                            put(
                                id,
                                applying.copy(
                                    review =
                                        Review.Member(
                                            checkNotNull(review.member).copy(enabled = true),
                                            review.branding,
                                        ),
                                ),
                            )
                            if (!action.custom)
                                onConnectorChanged(action.connector, action.connectionId)
                        }
                        is Permissions ->
                            applyPermissions(
                                id,
                                pendingPermissions,
                                action.allow,
                                review.selectedDuration ?: duration ?: action.duration,
                            )
                    }
                }
                val applied = entries.value.getValue(id)
                if (publishRecorded(id, applied)) return@launch
                if (
                    action is Permissions &&
                        applied.permissions.withActiveGrants(clock.now()).any {
                            it.allowed != action.allow
                        }
                ) {
                    put(id, applied.withDuration(null).copy(phase = Phase.Ready))
                    return@launch
                }
                val target =
                    if (applied.request.prompt == null) applied.withDuration(null) else applied
                val prompt = target.followupPrompt
                if (prompt == null) {
                    put(id, target.copy(phase = Phase.Applied))
                } else {
                    put(id, target.copy(phase = Phase.Applied, followup = FollowupState.Sending))
                    sendFollowup(id, target, prompt)
                }
            } catch (error: ApiFailure) {
                val current = entries.value.getValue(id)
                if (!publishRecorded(id, current)) {
                    val phase =
                        when {
                            error.isConnectorUnavailable() -> Phase.Unavailable
                            current.phase == Phase.Applying -> Phase.ApplyFailed
                            else -> Phase.ReadFailed
                        }
                    put(id, current.copy(phase = phase))
                }
                report(error)
            } finally {
                drainRefresh(id, entry.request)
            }
        }
    }

    internal fun retryFollowup(id: String) {
        val current = currentEntry(id) ?: return
        if (current.phase != Phase.Applied || current.followup != FollowupState.Failed) return
        val prompt = current.followupPrompt ?: return
        if (publishRecorded(id, current)) return
        val entry = if (current.action is Permissions) put(id, current) else current
        if (entry.phase != Phase.Applied || entry.followup != FollowupState.Failed) return
        put(id, entry.copy(followup = FollowupState.Sending))
        scope.launch {
            try {
                sendFollowup(id, entry, prompt)
            } finally {
                drainRefresh(id, entry.request)
            }
        }
    }

    private suspend fun sendFollowup(id: String, entry: Entry, prompt: String) {
        try {
            val delivery = continuation.send(entry.request.threadId, id, prompt)
            val published =
                put(id, entry.copy(phase = Phase.Applied, followup = delivery.toFollowupState()))
            if (published.followup == FollowupState.Sent) onAccepted(entry.request.threadId)
        } catch (error: ApiFailure) {
            put(id, entry.copy(phase = Phase.Applied, followup = FollowupState.Failed))
            report(error)
        }
    }

    private suspend fun applyPermissions(
        id: String,
        pending: Set<Permission>,
        allow: Boolean,
        duration: PermissionDuration,
    ) {
        val review = entries.value.getValue(id)
        val applying = review.withDuration(duration.takeIf { allow }).copy(phase = Phase.Applying)
        put(id, applying)
        for ((index, group) in pending.groupBy { it.slug }.entries.withIndex()) {
            if (
                review.request.prompt != null &&
                    continuation.recorded(review.request.threadId, id) != null
            ) {
                break
            }
            val (slug, items) = group
            val permissions = items.map { it.name }
            val rules =
                try {
                    actions.patch(slug, permissions, allow, duration)
                } catch (error: ApiFailure) {
                    if (
                        index == 0 &&
                            (error.definitivelyRejectedWrite() || error.canRetryUnexecutedWrite())
                    ) {
                        put(id, applying.withDuration(review.selectedDuration))
                    }
                    throw error
                }
            onPermissionsChanged(id)
            val now = clock.now()
            if (
                !permissions.all {
                    rules[it]?.let { grant -> grant.isActive(now) && grant.allowed == allow } ==
                        true
                }
            ) {
                throw ApiFailure.IncompatibleResponse()
            }
            val current = entries.value.getValue(id)
            put(
                id,
                current.withPermissions(
                    current.permissions.map { row ->
                        if (row.permission.slug == slug && row.permission.name in permissions)
                            row.copy(grant = rules[row.permission.name])
                        else row
                    },
                ),
            )
        }
    }

    private fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (cards.takePending(id) && cards.isVisible(id)) prepare(id, request)
        pruneInactive(id)
    }

    private fun publishRecorded(id: String, entry: Entry): Boolean {
        if (entry.request.prompt == null) return false
        val recorded = continuation.recorded(entry.request.threadId, id) ?: return false
        put(id, entry.copy(phase = Phase.Applied, followup = entry.followup.reconcile(recorded)))
        return true
    }

    private fun reconcileEntry(
        id: String,
        entry: Entry,
        ui: ConversationUiState? = history?.value,
    ): Entry {
        if (
            entry.request.prompt == null ||
                entry.phase == Phase.CheckingPolicy ||
                entry.phase == Phase.Applying ||
                entry.phase == Phase.Unavailable
        ) {
            return entry
        }
        val next = entry.followup.reconcile(continuation.recorded(entry.request.threadId, id, ui))
        if (next == entry.followup) return entry
        return entry.copy(phase = Phase.Applied, followup = next)
    }

    private fun put(id: String, entry: Entry): Entry {
        val prepared =
            if (entry.action is Permissions) {
                val now = clock.now()
                val current =
                    entry.withPermissions(
                        if (entry.phase == Phase.Unavailable) emptyList()
                        else entry.permissions.withActiveGrants(now),
                    )
                if (
                    current.phase == Phase.Applied &&
                        current.followup.canSend &&
                        current.needsPolicyChange
                ) {
                    current
                        .withDuration(null)
                        .copy(phase = Phase.Ready, followup = FollowupState.Idle)
                } else {
                    current
                }
            } else {
                entry
            }
        val settled = reconcileEntry(id, prepared)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        cards.markActive(id)
        if (settled.action is Permissions) schedulePermissionExpiry(id, settled, clock.now())
        return settled
    }

    private fun pruneInactive(id: String) {
        val entry = currentEntry(id) ?: return
        if (
            cards.isVisible(id) ||
                id in activeReads ||
                cards.hasPending(id) ||
                entry.followup == FollowupState.Sending
        ) {
            return
        }
        val review = overlays.active
        val retain =
            when {
                entry.followup.isReceipt || entry.followup == FollowupState.Failed -> true
                entry.phase in setOf(Phase.CheckingPolicy, Phase.Applying, Phase.ApplyFailed) ->
                    return
                entry.phase == Phase.Applied || entry.phase == Phase.Unavailable -> true
                review is ConversationCardOverlay.Permissions && review.id == id -> true
                else -> entry.selectedDuration != null
            }
        val evicted = cards.keyToEvict(id, retain) ?: return
        var removed: Entry? = null
        mutable.update { current ->
            removed = current[evicted]
            current - evicted
        }
        removed?.let { claims.release(evicted, it.request) }
    }

    private fun List<PermissionRow>.withActiveGrants(now: Instant): List<PermissionRow> {
        if (none { it.grant?.isActive(now) == false }) return this
        return map { row ->
            if (row.grant?.isActive(now) == false) row.copy(grant = null) else row
        }
    }

    private fun schedulePermissionExpiry(id: String, entry: Entry, now: Instant) {
        permissionExpiries.remove(id)?.cancel()
        if (
            !cards.isVisible(id) ||
                !entry.followup.canSend ||
                entry.phase !in setOf(Phase.Ready, Phase.ApplyFailed, Phase.Applied)
        )
            return
        val deadline = entry.permissions.mapNotNull { it.grant?.expiresAt }.minOrNull() ?: return
        permissionExpiries[id] = scope.launch {
            delay(deadline - now)
            permissionExpiries.remove(id)
            entries.value[id]?.let { put(id, it) }
        }
    }

    private fun ApiFailure.isConnectorUnavailable(): Boolean =
        this is ApiFailure.Http && status in setOf(403, 404)

    private fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}
