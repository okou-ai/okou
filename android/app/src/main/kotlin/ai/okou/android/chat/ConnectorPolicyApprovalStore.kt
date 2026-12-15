package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class ConnectorPolicyApprovalStore(
    private val service: ConnectorService,
    composer: ChatComposerService,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
    private val onConnectorChanged: (String, String?) -> Unit = { _, _ -> },
    history: StateFlow<ConversationUiState>? = null,
    private val clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    private val onPermissionsChanged: (String) -> Unit = {},
    claims: ConnectorCardClaims = ConnectorCardClaims(),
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

    private val book =
        ConnectorCardBook<Entry>(
            composer = composer,
            onAccepted = onAccepted,
            onSessionFailure = onSessionFailure,
            scope = scope,
            history = history,
            claims = claims,
            withOutcome = { entry, phase, followup ->
                entry.copy(phase = phase, followup = followup)
            },
            normalize = { it.withActivePermissions(clock.now()) },
            canReconcile = {
                it.request.prompt != null &&
                    it.phase != Phase.CheckingPolicy &&
                    it.phase != Phase.Applying &&
                    it.phase != Phase.Unavailable
            },
        )
    val entries = book.entries
    private val actions = service.conversation

    init {
        scope.launch {
            permissionInvalidations.collect { change ->
                if (change == ConnectorPermissionInvalidation.Refresh) return@collect
                val sourceCardId = (change as? ConnectorPermissionInvalidation.CardApplied)?.cardId
                book.refreshVisible(
                    matches = { id, entry -> id != sourceCardId && entry.action is Permissions },
                    prepare = ::prepare,
                )
            }
        }
    }

    fun currentEntry(id: String): Entry? = book.currentEntry(id)

    fun observeEntry(id: String): Flow<Entry?> = book.observeEntry(id)

    internal fun activate(id: String, request: ConnectorConversationRequest) {
        if (!book.cards.activate(id)) return
        prepare(id, request)
    }

    fun deactivate(id: String) {
        if (book.cards.deactivate(id)) pruneInactive(id)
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
        book.refreshVisible(
            matches = { _, entry ->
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
            },
            prepare = ::prepare,
        )
    }

    fun refreshCustomMembers(connectorId: String) {
        book.refreshVisible(
            matches = { _, entry ->
                val action = entry.action
                action is MemberApproval &&
                    action.custom &&
                    action.connector.equals(connectorId, ignoreCase = true)
            },
            prepare = ::prepare,
        )
    }

    private fun prepare(id: String, request: ConnectorConversationRequest) {
        val existing = currentEntry(id)
        if (existing != null && existing.request != request) return
        if (!book.claim(id, request)) {
            if (existing == null) book.put(id, Entry(request, phase = Phase.Unavailable))
            return
        }
        val entry = existing ?: Entry(request)
        if (book.publishRecorded(id, entry)) return
        if (entry.followup == FollowupState.Sending) {
            book.cards.requestPending(id)
            return
        }
        if (entry.followup.isReceipt || entry.followup == FollowupState.Failed) return
        when (entry.phase) {
            Phase.Reading,
            Phase.CheckingPolicy,
            Phase.Applying -> {
                book.cards.requestPending(id)
                return
            }
            Phase.Initial,
            Phase.ReadFailed,
            Phase.Ready,
            Phase.ApplyFailed -> Unit
            Phase.Applied,
            Phase.Unavailable -> if (request.action !is Permissions) return
        }
        book.launchRead(id, entry, ::load, ::prepare, ::pruneInactive)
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
        val raw = book.rawEntry(id) ?: return
        val entry = currentEntry(id) ?: return
        if (entry != raw && entry.action is Permissions) book.put(id, entry)
        if (
            entry != reviewed ||
                entry.followup != FollowupState.Idle ||
                entry.phase != Phase.Ready && entry.phase != Phase.ApplyFailed
        ) {
            return
        }
        val action = entry.action
        val changesConfirmed = reviewed.needsPolicyChange
        if (!changesConfirmed && entry.request.prompt == null) return
        if (book.publishRecorded(id, entry)) return
        val reviewedPermissions = reviewed.permissionsNeedingChange
        val pending = entry.copy(phase = Phase.CheckingPolicy)
        book.put(id, pending)
        scope.launch {
            try {
                val review = readPolicyReview(pending)
                if (book.publishRecorded(id, review ?: pending)) return@launch
                if (review == null) {
                    book.put(id, pending.copy(phase = Phase.Unavailable))
                    return@launch
                }
                val pendingPermissions = review.permissionsNeedingChange
                val needsNewConfirmation =
                    when (action) {
                        is MemberApproval -> review.needsPolicyChange && !changesConfirmed
                        is Permissions -> !reviewedPermissions.containsAll(pendingPermissions)
                    }
                if (needsNewConfirmation) {
                    book.put(id, review.copy(phase = Phase.Ready))
                    return@launch
                }
                book.put(id, review)
                if (review.needsPolicyChange) {
                    when (action) {
                        is MemberApproval -> {
                            val applying = review.copy(phase = Phase.Applying)
                            book.put(id, applying)
                            actions.approve(action)
                            book.put(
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
                if (book.publishRecorded(id, applied)) return@launch
                if (
                    action is Permissions &&
                        applied.permissions.withActiveGrants(clock.now()).any {
                            it.allowed != action.allow
                        }
                ) {
                    book.put(id, applied.withDuration(null).copy(phase = Phase.Ready))
                    return@launch
                }
                val target =
                    if (applied.request.prompt == null) applied.withDuration(null) else applied
                val prompt = target.followupPrompt
                if (prompt == null) {
                    book.put(id, target.copy(phase = Phase.Applied))
                } else {
                    book.put(
                        id,
                        target.copy(phase = Phase.Applied, followup = FollowupState.Sending),
                    )
                    book.sendFollowup(id, target, prompt)
                }
            } catch (error: ApiFailure) {
                val current = entries.value.getValue(id)
                if (!book.publishRecorded(id, current)) {
                    val phase =
                        when {
                            error.isConnectorUnavailable() -> Phase.Unavailable
                            current.phase == Phase.Applying -> Phase.ApplyFailed
                            else -> Phase.ReadFailed
                        }
                    book.put(id, current.copy(phase = phase))
                }
                book.report(error)
            } finally {
                book.drainRefresh(id, entry.request, ::prepare, ::pruneInactive)
            }
        }
    }

    internal fun retryFollowup(id: String) {
        val raw = book.rawEntry(id) ?: return
        val current = currentEntry(id) ?: return
        if (current != raw && current.action is Permissions) book.put(id, current)
        if (current.phase != Phase.Applied || current.followup != FollowupState.Failed) return
        val prompt = current.followupPrompt ?: return
        if (book.publishRecorded(id, current)) return
        book.launchFollowupRetry(id, current, prompt, ::prepare, ::pruneInactive)
    }

    private suspend fun applyPermissions(
        id: String,
        pending: Set<Permission>,
        allow: Boolean,
        duration: PermissionDuration,
    ) {
        val review = entries.value.getValue(id)
        val applying = review.withDuration(duration.takeIf { allow }).copy(phase = Phase.Applying)
        book.put(id, applying)
        for ((index, group) in pending.groupBy { it.slug }.entries.withIndex()) {
            if (
                review.request.prompt != null &&
                    book.continuation.recorded(review.request.threadId, id) != null
            ) {
                break
            }
            val (slug, items) = group
            val permissions = items.map { it.name }
            val rules =
                try {
                    actions.patch(slug, permissions, allow, duration)
                } catch (error: ApiFailure) {
                    if (index == 0) {
                        book.put(id, applying.withDuration(review.selectedDuration))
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
            book.put(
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

    private fun pruneInactive(id: String) {
        val entry = currentEntry(id) ?: return
        if (book.isBusyOffscreen(id, entry)) return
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
        book.evict(id, retain)
    }

    private fun Entry.withActivePermissions(now: Instant): Entry {
        if (action !is Permissions || review == null) return this
        val current =
            withPermissions(
                if (phase == Phase.Unavailable) emptyList() else permissions.withActiveGrants(now),
            )
        return if (
            current.phase == Phase.Applied && current.followup.canSend && current.needsPolicyChange
        ) {
            current.withDuration(null).copy(phase = Phase.Ready, followup = FollowupState.Idle)
        } else {
            current
        }
    }

    private fun List<PermissionRow>.withActiveGrants(now: Instant): List<PermissionRow> {
        if (none { it.grant?.isActive(now) == false }) return this
        return map { row ->
            if (row.grant?.isActive(now) == false) row.copy(grant = null) else row
        }
    }
}
