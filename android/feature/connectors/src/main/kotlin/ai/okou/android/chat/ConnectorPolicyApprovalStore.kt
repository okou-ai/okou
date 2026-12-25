package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.chat.ConnectorConversationAction.Policy
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorMemberApprovalTarget
import ai.okou.android.connectors.ConnectorPermissionGrant
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.MemberApprovalReview
import ai.okou.android.connectors.PermissionDuration
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

class ConnectorPolicyApprovalStore
internal constructor(
    private val service: ConnectorService,
    continuation: ConversationActionContinuation,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val isReviewingPermissions: (String) -> Boolean = { false },
    private val onConnectorChanged: (ConnectorTarget, String?) -> Unit = { _, _ -> },
    private val clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    private val onPermissionsChanged: (String) -> Unit = {},
    claims: ConnectorCardClaims = ConnectorCardClaims(),
) {
    data class PermissionRow(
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
        data class Member(
            val account: MemberApprovalReview,
            val branding: Branding?,
            val chosenDuration: PermissionDuration? = null,
        ) : Review

        data class Rules(
            val rows: List<PermissionRow>,
            val duration: PermissionDuration?,
            val chosenDuration: PermissionDuration? = null,
        ) : Review
    }

    data class Entry(
        override val request: ConnectorConversationRequest,
        override val phase: Phase = Phase.Initial,
        override val followup: FollowupState = FollowupState.Idle,
        val review: Review? = null,
        internal val revision: Long = 0,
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

        val chosenDuration
            get() =
                when (review) {
                    is Review.Member -> review.chosenDuration
                    is Review.Rules -> review.chosenDuration
                    null -> null
                }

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

        fun withChosenDuration(duration: PermissionDuration?): Entry =
            when (review) {
                is Review.Member -> copy(review = review.copy(chosenDuration = duration))
                is Review.Rules -> copy(review = review.copy(chosenDuration = duration))
                null -> this
            }

        fun withPermissions(rows: List<PermissionRow>) =
            copy(review = Review.Rules(rows, selectedDuration, chosenDuration))

        internal val nextExpiry: Instant?
            get() =
                member?.takeIf { it.enabled }?.expiresAt
                    ?: permissions.mapNotNull { it.grant?.expiresAt }.minOrNull()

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
            continuation = continuation,
            onAccepted = onAccepted,
            onSessionFailure = onSessionFailure,
            scope = scope,
            claims = claims,
            withOutcome = { entry, phase, followup ->
                entry.copy(phase = phase, followup = followup)
            },
            onPrepare = ::prepare,
            onPrune = ::pruneInactive,
            normalize = { it.withActivePermissions(clock.now()) },
        )
    val entries = book.entries
    private val actions = service.conversation
    private val activePermissionBatches = mutableSetOf<PermissionBatchSession>()

    init {
        scope.launch {
            permissionInvalidations.collect { change ->
                if (change == ConnectorPermissionInvalidation.Refresh) return@collect
                val sourceCardId = (change as? ConnectorPermissionInvalidation.CardApplied)?.cardId
                invalidatePermissionBatches(excludedCardId = sourceCardId)
                book.refreshActive { id, entry ->
                    id != sourceCardId && entry.action is Permissions
                }
            }
        }
    }

    fun currentEntry(id: String): Entry? = book.currentEntry(id)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeEntry(id: String, request: ConnectorConversationRequest): Flow<Entry?> {
        val updates = book.observeEntry(id, request)
        return updates.transformLatest { entry ->
            emit(entry)
            // A visible card or open review can outlive a grant without any chat changes.
            var current = entry
            while (current != null && !current.followup.isReceipt) {
                val expiry = current.nextExpiry ?: break
                delay(expiry - clock.now())
                current = current.withActivePermissions(clock.now())
                emit(current)
            }
        }
    }

    suspend fun awaitReviewInvalidation(id: String, request: ConnectorConversationRequest) {
        if (request.action !is Permissions) return
        var seenEntry = currentEntry(id) != null
        book.observeEntry(id, request).first { entry ->
            if (entry != null) seenEntry = true
            if (entry == null) seenEntry else !entry.isValidPermissionOverlay(request)
        }
    }

    fun activate(id: String, request: ConnectorConversationRequest) {
        if (!book.cards.activate(id)) return
        if (entries.value[id]?.phase != Phase.Applying) prepare(id, request)
    }

    fun deactivate(id: String) = book.deactivate(id)

    internal fun selectDuration(id: String, duration: PermissionDuration) {
        val current = syncEntry(id) ?: return
        if (
            current.phase == Phase.Applying ||
                current.phase == Phase.Reading ||
                current.phase == Phase.ReadFailed ||
                current.selectedDuration != null
        ) {
            return
        }
        when (val review = current.review) {
            is Review.Rules -> book.put(id, current.withChosenDuration(duration))
            is Review.Member ->
                if (!review.account.enabled && !current.followup.isReceipt) {
                    book.put(id, current.withChosenDuration(duration))
                }
            null -> Unit
        }
    }

    fun clearChosenDuration(id: String) {
        val current = entries.value[id] ?: return
        if (current.chosenDuration != null) {
            book.put(id, current.withChosenDuration(null))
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
        if (changes.resync || changes.connectorPermissions) {
            invalidatePermissionBatches()
        } else if (changes.connectorSlugs.isNotEmpty()) {
            invalidatePermissionBatches(all = false, slugs = changes.connectorSlugs)
        }
        book.refreshActive { _, entry ->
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
        book.refreshActive { _, entry ->
            val action = entry.action
            action is MemberApproval &&
                action.custom &&
                action.connector.equals(connectorId, ignoreCase = true)
        }
    }

    private fun prepare(id: String, request: ConnectorConversationRequest) {
        val raw = entries.value[id]
        if (raw != null && raw.request != request) return
        if (!book.claim(id, request)) {
            if (raw == null) book.put(id, Entry(request, phase = Phase.Unavailable))
            return
        }
        if (
            raw?.phase == Phase.Reading ||
                raw?.phase == Phase.Applying ||
                raw?.followup == FollowupState.Sending
        ) {
            if (raw.phase == Phase.Applying) {
                // The request may still be waiting for verification or a token on another
                // dispatcher.
                book.put(id, raw.copy(revision = raw.revision + 1))
            }
            book.cards.requestPending(id)
            return
        }
        val entry = book.reconcile(id, raw ?: Entry(request))
        if (entry.followup.isReceipt) {
            if (entry != raw) book.put(id, entry)
            return
        }
        when (entry.phase) {
            Phase.Initial,
            Phase.ReadFailed,
            Phase.Ready,
            Phase.ApplyFailed,
            Phase.Unavailable -> Unit
            Phase.Applied ->
                if (request.action !is Permissions && entry.followup != FollowupState.Failed) return
            Phase.Reading,
            Phase.Applying -> return
        }
        book.launchReadWithRetry(id, entry) { current, canRead ->
            loadWithRetry(id, current, canRead)
        }
    }

    private class PermissionUnavailable : Exception()

    private class PermissionBatchSession(val cardId: String, slugs: Set<String>) {
        private data class CompletedGroup(val version: Long, val rows: List<PermissionRow>)

        private val lock = Any()
        private val versions =
            HashMap<String, Long>(slugs.size).apply {
                for (slug in slugs) put(slug, 0L)
            }
        private val completed = HashMap<String, CompletedGroup>(slugs.size)
        private var trackedInvalidation = false

        private fun resetAll() {
            for (slug in versions.keys) {
                versions[slug] = versions.getValue(slug) + 1L
            }
            completed.clear()
        }

        fun invalidateAll() {
            synchronized(lock) {
                resetAll()
                trackedInvalidation = true
            }
        }

        fun invalidateSlugs(affected: Set<String>) {
            synchronized(lock) {
                var matched = false
                for (slug in affected) {
                    val current = versions[slug] ?: continue
                    versions[slug] = current + 1L
                    completed.remove(slug)
                    matched = true
                }
                if (matched) trackedInvalidation = true
            }
        }

        fun reconcilePending() {
            synchronized(lock) {
                if (trackedInvalidation) {
                    trackedInvalidation = false
                } else {
                    resetAll()
                }
            }
        }

        fun versionOf(slug: String): Long = synchronized(lock) { versions.getValue(slug) }

        fun record(slug: String, startedVersion: Long, rows: List<PermissionRow>) {
            synchronized(lock) {
                if (versions[slug] == startedVersion) {
                    completed[slug] = CompletedGroup(startedVersion, rows)
                }
            }
        }

        fun cached(slug: String, now: Instant): List<PermissionRow>? =
            synchronized(lock) {
                val saved = completed[slug]
                when {
                    saved == null -> null
                    saved.version != versions[slug] ||
                        saved.rows.any { it.grant?.isActive(now) == false } -> {
                        completed.remove(slug)
                        null
                    }
                    else -> saved.rows
                }
            }
    }

    private fun invalidatePermissionBatches(
        all: Boolean = true,
        slugs: Set<String> = emptySet(),
        excludedCardId: String? = null,
    ) {
        val snapshot = synchronized(activePermissionBatches) { activePermissionBatches.toList() }
        for (batch in snapshot) {
            if (batch.cardId == excludedCardId) continue
            if (all) batch.invalidateAll() else batch.invalidateSlugs(slugs)
        }
    }

    private suspend fun loadWithRetry(id: String, entry: Entry, canRead: () -> Boolean): Entry {
        val review =
            when (val action = entry.action) {
                is MemberApproval ->
                    readWithBoundedRetry(canRead) { loadMember(id, entry, action) }
                is Permissions -> loadPermissionsWithRetry(id, entry, action, canRead)
            } ?: return entry.withChosenDuration(null).copy(phase = Phase.Unavailable)
        return review.copy(
            phase =
                when {
                    entry.phase == Phase.Applying -> Phase.Applying
                    entry.phase == Phase.Applied || entry.followup == FollowupState.Failed ->
                        Phase.Applied
                    entry.phase == Phase.ApplyFailed && review.needsPolicyChange ->
                        Phase.ApplyFailed
                    else -> Phase.Ready
                },
        )
    }

    private suspend fun loadMember(id: String, entry: Entry, action: MemberApproval): Entry {
        val (account, branding) =
            if (entry.branding == null) {
                coroutineScope {
                    val resolvedBranding = async { memberConnectorBranding(action) }
                    actions.memberApproval(action.target()) to resolvedBranding.await()
                }
            } else {
                actions.memberApproval(action.target()) to entry.branding
            }
        val current = entries.value[id] ?: entry
        return entry.copy(
            review =
                Review.Member(
                    account,
                    branding,
                    chosenDuration = current.chosenDuration.takeIf { !account.enabled },
                ),
        )
    }

    private suspend fun loadPermissionsWithRetry(
        id: String,
        entry: Entry,
        action: Permissions,
        canRead: () -> Boolean,
    ): Entry? {
        val grouped = action.items.groupBy { it.slug }
        val session = PermissionBatchSession(id, grouped.keys)
        synchronized(activePermissionBatches) { activePermissionBatches.add(session) }
        var attempt = 0
        val rows =
            try {
                readWithBoundedRetry(canRead) {
                    if (attempt++ > 0 && book.cards.takePending(id)) {
                        session.reconcilePending()
                    }
                    loadPermissionsAttempt(grouped, session)
                }
            } finally {
                synchronized(activePermissionBatches) { activePermissionBatches.remove(session) }
            } ?: return null
        val current = entries.value[id] ?: entry
        val updated =
            entry
                .withChosenDuration(current.chosenDuration)
                .withPermissions(rows.withActiveGrants(clock.now()))
        // A read can confirm the last group of a previously partial save.
        return if (!updated.needsPolicyChange) {
            updated.withDuration(null).withChosenDuration(null)
        } else {
            updated
        }
    }

    private suspend fun loadPermissionsAttempt(
        grouped: Map<String, List<Permission>>,
        session: PermissionBatchSession,
    ): List<PermissionRow>? {
        val now = clock.now()
        val results = LinkedHashMap<String, List<PermissionRow>>(grouped.size)
        val pending = mutableListOf<Pair<String, List<Permission>>>()
        for ((slug, requests) in grouped) {
            val cached = session.cached(slug, now)
            if (cached != null) {
                results[slug] = cached
            } else {
                pending.add(slug to requests)
            }
        }
        if (pending.isNotEmpty()) {
            val fetched =
                try {
                    coroutineScope {
                        val reads = Semaphore(4)
                        pending
                            .map { (slug, requests) ->
                                async {
                                    reads.withPermit {
                                        val startedVersion = session.versionOf(slug)
                                        val review =
                                            actions.permissionReview(slug)
                                                ?: throw PermissionUnavailable()
                                        if (requests.any { !review.supports(it.name) }) {
                                            throw PermissionUnavailable()
                                        }
                                        val groupRows =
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
                                        session.record(slug, startedVersion, groupRows)
                                        slug to groupRows
                                    }
                                }
                            }
                            .awaitAll()
                    }
                } catch (_: PermissionUnavailable) {
                    currentCoroutineContext().ensureActive()
                    return null
                }
            for ((slug, groupRows) in fetched) {
                results[slug] = groupRows
            }
        }
        return grouped.keys.flatMap { results.getValue(it) }
    }

    private fun syncEntry(id: String): Entry? {
        val raw = entries.value[id] ?: return null
        val current = book.reconcile(id, raw)
        if (current != raw) book.put(id, current)
        return current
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

    fun confirmPolicy(
        id: String,
        reviewed: Entry,
        duration: PermissionDuration? = null,
    ) {
        val entry = syncEntry(id) ?: return
        if (
            entry != reviewed ||
                entry.followup != FollowupState.Idle ||
                entry.phase != Phase.Ready && entry.phase != Phase.ApplyFailed
        ) {
            return
        }
        if (!entry.needsPolicyChange && entry.request.prompt == null) return
        if (book.publishRecorded(id, entry)) return
        if (!entry.needsPolicyChange) {
            val prompt = entry.followupPrompt ?: return
            book.launchFollowup(id, entry, prompt)
            return
        }
        val effectiveDuration =
            entry.selectedDuration
                ?: duration
                ?: entry.chosenDuration
                ?: (entry.action as? Permissions)?.duration
                ?: PermissionDuration.Hour
        book.launchExclusive(
            id = id,
            request = entry.request,
            onStarted = { book.put(id, entry.copy(phase = Phase.Applying)) },
        ) {
            try {
                applyPolicy(id, entry, effectiveDuration)
                val applied = entries.value.getValue(id)
                if (book.publishRecorded(id, applied)) return@launchExclusive
                if (applied.phase != Phase.Applying) return@launchExclusive
                val active = applied.withActivePermissions(clock.now())
                if (active.needsPolicyChange) {
                    book.put(id, active.withDuration(null).copy(phase = Phase.Ready))
                    return@launchExclusive
                }
                val target = active.withDuration(null).withChosenDuration(null)
                val prompt = target.followupPrompt
                if (prompt == null) {
                    book.put(id, target.copy(phase = Phase.Applied))
                } else {
                    book.sendFollowup(id, target, prompt)
                }
            } catch (cancelled: CancellationException) {
                val current = entries.value[id]
                if (
                    current != null &&
                        current.phase == Phase.Applying &&
                        !book.publishRecorded(id, current)
                ) {
                    book.put(id, current.copy(phase = Phase.Ready))
                }
                throw cancelled
            } catch (error: ApiFailure) {
                val current = entries.value.getValue(id)
                if (!book.publishRecorded(id, current)) {
                    val phase =
                        if (error.isConnectorUnavailable()) Phase.Unavailable else Phase.ApplyFailed
                    book.put(id, current.copy(phase = phase))
                }
                book.report(error)
            }
        }
    }

    fun retryFollowup(id: String) =
        book.retryFollowup(id) { current, canRead -> loadWithRetry(id, current, canRead) }

    // Only the request builder can signal this, before handing a write to the HTTP client.
    private class ReviewChanged : Exception()

    private suspend fun applyPolicy(
        id: String,
        review: Entry,
        duration: PermissionDuration,
    ) {
        val remaining = review.permissionsNeedingChange.toMutableSet()
        var memberPending = review.action is MemberApproval
        // A lost response may have committed. Check before retrying a failed save.
        if (review.phase == Phase.ApplyFailed) book.cards.requestPending(id)
        while (true) {
            val current =
                if (book.cards.takePending(id)) recheck(id) else currentEntry(id) ?: return
            if (current.phase != Phase.Applying) return
            val needed = current.permissionsNeedingChange
            if (!remaining.containsAll(needed)) return
            remaining.retainAll(needed)
            if (current.member?.enabled == true) memberPending = false
            if (book.cards.hasPending(id)) continue
            if (remaining.isEmpty() && !memberPending) return

            val beforeWrite = checkBeforeWrite(id, current)
            try {
                when (val action = current.action) {
                    is MemberApproval -> {
                        val policy = actions.approve(action.target(), duration, beforeWrite)
                        memberPending = false
                        val latest = entries.value.getValue(id)
                        val account =
                            checkNotNull(latest.member)
                                .copy(
                                    enabled = policy.enabled,
                                    expiresAt = policy.expiresAt,
                                )
                        book.put(id, latest.copy(review = Review.Member(account, latest.branding)))
                        onConnectorChanged(
                            if (action.custom) ConnectorTarget.Custom(action.connector)
                            else ConnectorTarget.Builtin(action.connector),
                            action.connectionId,
                        )
                    }
                    is Permissions -> {
                        val slug = remaining.first().slug
                        val group = remaining.filterTo(mutableSetOf()) { it.slug == slug }
                        saveGroup(id, group, action.allow, duration, beforeWrite)
                        remaining.removeAll(group)
                    }
                }
            } catch (_: ReviewChanged) {
                // The operation was never submitted. Recompute the outstanding subset.
                continue
            }
            val needsFollowup = review.request.prompt != null && !book.hasReceipt(id)
            if (remaining.isEmpty() && !needsFollowup) return
        }
    }

    private fun checkBeforeWrite(id: String, current: Entry): () -> Unit {
        val expiry = current.nextExpiry
        val revision = current.revision
        // ApiTransport invokes this after token acquisition. Only read immutable state on IO.
        return {
            if (entries.value[id]?.revision != revision || expiry != null && clock.now() >= expiry)
                throw ReviewChanged()
        }
    }

    private suspend fun saveGroup(
        id: String,
        group: Set<Permission>,
        allow: Boolean,
        duration: PermissionDuration,
        beforeWrite: () -> Unit,
    ) {
        val slug = group.first().slug
        val rules = actions.patch(slug, group.map { it.name }, allow, duration, beforeWrite)
        onPermissionsChanged(id)
        val now = clock.now()
        for (item in group) {
            val grant = rules[item.name]
            if (grant == null || !grant.isActive(now) || grant.allowed != allow)
                throw ApiFailure.IncompatibleResponse()
        }
        // The response covers all grants for this connector, including concurrent edits.
        val current = entries.value.getValue(id)
        val rows =
            current.permissions.map { row ->
                if (row.permission.slug == slug) row.copy(grant = rules[row.permission.name])
                else row
            }
        book.put(id, current.withPermissions(rows).withDuration(duration.takeIf { allow }))
    }

    private suspend fun recheck(id: String): Entry {
        val current = entries.value.getValue(id)
        val refreshed =
            try {
                loadWithRetry(id, current) { scope.isActive }
            } catch (error: ApiFailure) {
                book.report(error)
                val phase =
                    if (error.isConnectorUnavailable()) Phase.Unavailable else Phase.ReadFailed
                current.copy(phase = phase)
            }
        return book.put(id, refreshed.copy(revision = entries.value.getValue(id).revision))
    }

    private fun pruneInactive(id: String) {
        val raw = entries.value[id] ?: return
        if (book.isBusyOffscreen(id, raw) || raw.phase == Phase.Applying) return
        val entry = book.put(id, raw)
        val retain =
            when {
                entry.followup.isReceipt || entry.followup == FollowupState.Failed -> true
                entry.phase in setOf(Phase.Applied, Phase.ApplyFailed, Phase.Unavailable) -> true
                isReviewingPermissions(id) -> true
                entry.action is MemberApproval &&
                    entry.member?.enabled == false &&
                    entry.chosenDuration != null -> true
                else -> entry.selectedDuration != null
            }
        book.evict(id, retain)
    }

    private fun Entry.withActivePermissions(now: Instant): Entry {
        val current =
            when (review) {
                null -> return this
                is Review.Member -> {
                    val expiry = review.account.expiresAt
                    if (review.account.enabled && expiry != null && expiry <= now)
                        copy(review = review.copy(account = review.account.copy(enabled = false)))
                    else this
                }
                is Review.Rules ->
                    withPermissions(
                        if (phase == Phase.Unavailable) emptyList()
                        else permissions.withActiveGrants(now),
                    )
            }
        return if (
            current.phase == Phase.Applied && current.followup.canSend && current.needsPolicyChange
        ) {
            current
                .withDuration(null)
                .withChosenDuration(null)
                .copy(phase = Phase.Ready, followup = FollowupState.Idle)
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

    private fun MemberApproval.target() =
        ConnectorMemberApprovalTarget(connector, custom, connectionId)
}

internal fun ConnectorPolicyApprovalStore.Entry.isValidPermissionOverlay(
    targetRequest: ConnectorConversationRequest,
): Boolean =
    request == targetRequest &&
        followup == FollowupState.Idle &&
        phase != Phase.Applied &&
        phase != Phase.Unavailable &&
        (phase != Phase.ReadFailed || review != null)
