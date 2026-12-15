package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isWorkspaceSessionFailure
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class ConnectorPolicyApprovalStore(
    private val service: ConnectorService,
    session: ConnectorCardSession,
    private val onConnectorChanged: (String, String?) -> Unit = { _, _ -> },
    private val clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    private val onPermissionsChanged: (String) -> Unit = {},
) : ConnectorCardStore<ConnectorPolicyApprovalStore.Entry>(session) {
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
        override val request: ConnectorConversationRequest,
        override val phase: Phase = Phase.Initial,
        override val followup: FollowupState = FollowupState.Idle,
        val review: Review? = null,
    ) : ConnectorCardEntry {
        val action = request.action as Policy
        val member
            get() = (review as? Review.Member)?.account

        val branding
            get() = (review as? Review.Member)?.branding

        val permissions
            get() = (review as? Review.Rules)?.rows.orEmpty()

        val selectedDuration
            get() = (review as? Review.Rules)?.duration

        override val retainWhenHidden
            get() = selectedDuration != null

        override val followupPrompt: String?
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

    override fun deactivate(id: String) {
        super.deactivate(id)
        if (!isVisible(id)) permissionExpiries.remove(id)?.cancel()
    }

    override fun initial(request: ConnectorConversationRequest) = Entry(request)

    override fun Entry.withStatus(phase: Phase, followup: FollowupState) =
        copy(phase = phase, followup = followup)

    override suspend fun load(entry: Entry): Entry =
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
        val entry = entries.value[id] ?: return
        if (
            entry != reviewed ||
                entry.followup != FollowupState.Idle ||
                entry.phase != Phase.Ready && entry.phase != Phase.ApplyFailed
        )
            return
        val action = entry.action
        val changesConfirmed = reviewed.needsPolicyChange
        if (!changesConfirmed && entry.request.prompt == null) return
        val reviewedPermissions = reviewed.permissionsNeedingChange
        val pending = entry.copy(phase = Phase.CheckingPolicy)
        put(id, pending)
        val actionId = id.takeIf { entry.request.prompt != null }
        continuation.launchWithReceipt(scope, entry.request.threadId, actionId) { input ->
            try {
                input?.receipt()?.let { delivery ->
                    put(
                        id,
                        pending.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                    )
                    return@launchWithReceipt
                }
                val review = readPolicyReview(pending)
                input?.capture()?.let { delivery ->
                    put(
                        id,
                        (review ?: pending).copy(
                            phase = Phase.Applied,
                            followup = delivery.toFollowupState(),
                        ),
                    )
                    return@launchWithReceipt
                }
                if (review == null) {
                    put(id, pending.copy(phase = Phase.Unavailable))
                    return@launchWithReceipt
                }
                val pendingPermissions = review.permissionsNeedingChange
                val needsNewConfirmation =
                    when (action) {
                        is MemberApproval -> review.needsPolicyChange && !changesConfirmed
                        is Permissions -> !reviewedPermissions.containsAll(pendingPermissions)
                    }
                if (needsNewConfirmation) {
                    put(id, review.copy(phase = Phase.Ready))
                    return@launchWithReceipt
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
                                input,
                                pendingPermissions,
                                action.allow,
                                review.selectedDuration ?: duration ?: action.duration,
                            )
                    }
                }
                val applied = entries.value.getValue(id)
                val recorded = input?.capture()
                if (recorded != null) {
                    put(
                        id,
                        applied.copy(phase = Phase.Applied, followup = recorded.toFollowupState()),
                    )
                } else {
                    complete(
                        id,
                        if (applied.request.prompt == null) applied.withDuration(null) else applied,
                    )
                }
            } catch (error: ApiFailure) {
                val current = entries.value.getValue(id)
                put(
                    id,
                    current.copy(
                        phase =
                            when {
                                error.targetUnavailable() -> Phase.Unavailable
                                current.phase == Phase.Applying -> Phase.ApplyFailed
                                else -> Phase.ReadFailed
                            },
                    ),
                )
                report(error)
            } finally {
                drainRefresh(id, entry.request)
            }
        }
    }

    private suspend fun applyPermissions(
        id: String,
        input: ChatActionContinuation.Input?,
        pending: Set<Permission>,
        allow: Boolean,
        duration: PermissionDuration,
    ) {
        val review = entries.value.getValue(id)
        val applying = review.withDuration(duration.takeIf { allow }).copy(phase = Phase.Applying)
        put(id, applying)
        for ((index, group) in pending.groupBy { it.slug }.entries.withIndex()) {
            if (input?.capture() != null) break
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

    override suspend fun verifyFollowup(entry: Entry): Entry {
        val review = readPolicyReview(entry)
        return when {
            review == null -> entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
            review.needsPolicyChange ->
                review
                    .withDuration(null)
                    .copy(
                        phase = Phase.Ready,
                        followup = FollowupState.Idle,
                    )
            else -> review.copy(phase = Phase.Applied, followup = FollowupState.Sending)
        }
    }

    override fun put(id: String, entry: Entry): Entry {
        if (entry.action !is Permissions) return super.put(id, entry)
        val now = clock.now()
        val current =
            entry.withPermissions(
                if (entry.phase == Phase.Unavailable) emptyList()
                else entry.permissions.withActiveGrants(now),
            )
        val expired =
            if (
                current.phase == Phase.Applied &&
                    current.followup == FollowupState.Idle &&
                    current.needsPolicyChange
            ) {
                current.copy(phase = Phase.Ready)
            } else {
                current
            }
        val settled = super.put(id, expired)
        schedulePermissionExpiry(id, settled, now)
        return settled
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
            !isVisible(id) ||
                entry.followup != FollowupState.Idle ||
                entry.phase !in setOf(Phase.Ready, Phase.ApplyFailed, Phase.Applied)
        )
            return
        val deadline = entry.permissions.mapNotNull { it.grant?.expiresAt }.minOrNull() ?: return
        permissionExpiries[id] = scope.launch {
            delay(deadline - now)
            permissionExpiries.remove(id)
            put(id, entry)
        }
    }
}
