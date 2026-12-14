package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.canRetryUnexecutedWrite
import ai.okou.android.api.definitivelyRejectedWrite
import ai.okou.android.api.isTransientApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorConversationAction.Authorize
import ai.okou.android.chat.ConnectorConversationAction.CustomConnect
import ai.okou.android.chat.ConnectorConversationAction.CustomReconnect
import ai.okou.android.chat.ConnectorConversationAction.MemberApproval
import ai.okou.android.chat.ConnectorConversationAction.Permissions
import ai.okou.android.connectors.ConnectorAction
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorConnectionReview
import ai.okou.android.connectors.ConnectorConversationService
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionGrant
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.CustomConnectorAccountReview
import ai.okou.android.connectors.CustomConnectorAuthorization
import ai.okou.android.connectors.CustomConnectorDefinition
import ai.okou.android.connectors.MemberApprovalReview
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.util.Locale
import java.util.UUID
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal fun connectorConversationId(
    block: ConversationActionBlock.Connector,
    messageKey: String,
): String =
    (block.request.action as? MemberApproval)?.requestId
        ?: UUID.nameUUIDFromBytes(
                "connector-conversation\u0000${block.request.threadId}\u0000$messageKey\u0000${block.originalUrl}"
                    .toByteArray(),
            )
            .toString()

class ConnectorConversationModel
internal constructor(
    private val service: ConnectorService,
    composer: ChatComposerService,
    private val overlayAuthorization: ConversationConnectorAuthorization,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    recoveredEntries: Map<String, Entry> = emptyMap(),
    private val onConnectorChanged: (String, String?) -> Unit = { _, _ -> },
    invalidations: Flow<ChatChanges> = emptyFlow(),
    private val history: StateFlow<ConversationUiState>? = null,
    private val clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    private val onPermissionsChanged: (String) -> Unit = {},
    monotonicClock: TimeSource = TimeSource.Monotonic,
) : ViewModel() {
    internal val authorization: ConnectorModel
        get() = overlayAuthorization.connector

    internal val customAuthorization =
        CustomConnectorAuthorization(service, viewModelScope, ::report, monotonicClock)

    internal enum class Phase {
        Initial,
        Reading,
        Ready,
        CheckingPolicy,
        Applying,
        Applied,
        ReadFailed,
        ApplyFailed,
        Unavailable,
    }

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

    internal data class Entry(
        val request: ConnectorConversationRequest,
        val phase: Phase = Phase.Initial,
        val followup: FollowupState = FollowupState.Idle,
        val label: String? = null,
        val icon: ConnectorBrandIcon? = null,
        val customIconDataUrl: String? = null,
        val account: ConnectorConnectionReview? = null,
        val customConnector: CustomConnectorDefinition? = null,
        val customAccount: CustomConnectorAccountReview? = null,
        val member: MemberApprovalReview? = null,
        val permissions: List<PermissionRow> = emptyList(),
        val selectedDuration: PermissionDuration? = null,
        val connectedAccountId: String? = null,
        val defaultAccountMismatch: Boolean = false,
    ) {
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
                when (val action = request.action) {
                    is MemberApproval -> member?.enabled == false
                    is Permissions -> permissionsNeedingChange.isNotEmpty()
                    else -> false
                }
    }

    internal data class CardState(
        val entry: Entry? = null,
        val canOpenAuthorization: Boolean = true,
    )

    internal data class Snapshot(
        val entries: Map<String, Entry> = emptyMap(),
        val authorizing: AuthorizationPanel? = null,
    )

    internal data class AuthorizationPanel(
        val entryId: String,
        val connectionId: String?,
        val presented: Boolean = true,
        val custom: Boolean = false,
    ) {
        fun canReopen(id: String): Boolean = !presented && entryId == id
    }

    private val mutable = MutableStateFlow(Snapshot(entries = recoveredEntries))
    internal val state = mutable.asStateFlow()
    private val actions: ConnectorConversationService = service.conversation
    private val continuation = ChatActionContinuation(composer, history)
    private val visible = VisibleConversationCards<String>()
    private val refreshAgain = mutableSetOf<String>()
    private val followups = mutableSetOf<String>()
    private val permissionExpiries = mutableMapOf<String, Job>()
    private val recent = RecentConversationEntries<String>()
    private var authorizationNavigationEpoch = 0

    internal fun currentCard(id: String): CardState {
        val ui = history?.value
        return projectCard(
            id,
            mutable.value,
            overlayAuthorization.owner.value,
            ui?.thread?.id,
            ui?.transcript?.inputReceipts?.get(id),
        )
    }

    internal fun observe(id: String): Flow<CardState> {
        val receipts =
            history
                ?.map { it.thread?.id to it.transcript?.inputReceipts?.get(id) }
                ?.distinctUntilChanged()
        return (receipts?.let { receiptFlow ->
                combine(mutable, overlayAuthorization.owner, receiptFlow) {
                    snapshot,
                    owner,
                    (threadId, recorded) ->
                    projectCard(id, snapshot, owner, threadId, recorded)
                }
            }
                ?: combine(mutable, overlayAuthorization.owner) { snapshot, owner ->
                    projectCard(id, snapshot, owner, threadId = null, recorded = null)
                })
            .distinctUntilChanged()
    }

    private fun projectCard(
        id: String,
        snapshot: Snapshot,
        owner: ConversationAuthorizationOwner?,
        threadId: String?,
        recorded: FollowupDelivery?,
    ): CardState {
        val entry =
            snapshot.entries[id]?.let { entry ->
                reconcileEntry(entry, recorded.takeIf { entry.request.threadId == threadId })
            }
        val available =
            (owner == null || owner == ConversationAuthorizationOwner.ConnectorCard) &&
                snapshot.authorizing?.canReopen(id) != false
        return CardState(entry = entry, canOpenAuthorization = available)
    }

    internal fun recoveryEntries(): Map<String, Entry> = buildMap {
        for ((id, entry) in mutable.value.entries) {
            when {
                entry.followup.needsRecovery ->
                    put(id, entry.copy(followup = entry.followup.toRecovery()))
                entry.phase == Phase.Applying -> put(id, entry.copy(phase = Phase.ApplyFailed))
                entry.phase == Phase.ApplyFailed || entry.phase == Phase.Applied -> put(id, entry)
                entry.phase in
                    setOf(Phase.Reading, Phase.Ready, Phase.CheckingPolicy, Phase.ReadFailed) &&
                    entry.selectedDuration != null -> put(id, entry.copy(phase = Phase.Initial))
            }
        }
    }

    init {
        for (id in recoveredEntries.keys) pruneInactive(id)
        viewModelScope.launch {
            invalidations.collect { change ->
                for (id in visible.keys) {
                    val entry = mutable.value.entries[id] ?: continue
                    val matches =
                        when (val action = entry.request.action) {
                            is Authorize -> action.slug in change.connectorSlugs
                            is CustomConnect ->
                                change.connectorAccountAccess ||
                                    action.slug in change.connectorSlugs ||
                                    entry.customConnector?.id?.let {
                                        "custom:${it.lowercase(Locale.ROOT)}" in
                                            change.connectorSlugs
                                    } == true
                            is CustomReconnect ->
                                change.connectorAccountAccess ||
                                    "custom:${action.customConnectorId}" in change.connectorSlugs ||
                                    entry.customConnector?.slug?.let {
                                        it in change.connectorSlugs
                                    } == true
                            is MemberApproval ->
                                change.connectorAccountAccess ||
                                    if (action.custom)
                                        "custom:${action.connector}" in change.connectorSlugs
                                    else action.connector in change.connectorSlugs
                            is Permissions ->
                                change.connectorPermissions ||
                                    action.items.any { it.slug in change.connectorSlugs }
                        }
                    if (change.resync || matches) prepare(id, entry.request)
                }
            }
        }
        viewModelScope.launch {
            permissionInvalidations.collect { change ->
                if (change == ConnectorPermissionInvalidation.Refresh) return@collect
                val sourceCardId = (change as? ConnectorPermissionInvalidation.CardApplied)?.cardId
                for (id in visible.keys) {
                    if (id == sourceCardId) continue
                    val entry = mutable.value.entries[id] ?: continue
                    if (entry.request.action is Permissions) prepare(id, entry.request)
                }
            }
        }
        if (history != null) {
            viewModelScope.launch {
                history
                    .map { it.thread?.id to it.transcript?.inputReceipts }
                    .distinctUntilChanged()
                    .collect { (threadId, receipts) ->
                        if (threadId == null || receipts.isNullOrEmpty()) return@collect
                        for (id in visible.keys) {
                            val entry = mutable.value.entries[id] ?: continue
                            if (entry.request.threadId != threadId) continue
                            val reconciled = reconcileEntry(entry, receipts[id])
                            if (reconciled != entry) put(id, reconciled)
                        }
                    }
            }
        }
        viewModelScope.launch {
            authorization.uiState.collect { snapshot ->
                if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard)) {
                    return@collect
                }
                val panel = mutable.value.authorizing?.takeIf { !it.custom } ?: return@collect
                val id = panel.entryId
                val entry = mutable.value.entries[id] ?: return@collect
                val requested = entry.request.action as? Authorize ?: return@collect
                val verified = snapshot.action
                val connectionId = verified?.target?.connectionId
                if (
                    connectionId != null &&
                        verified.result == ConnectorResult.Authorized &&
                        verified.target.slug == requested.slug &&
                        (panel.connectionId == null || connectionId == panel.connectionId)
                ) {
                    clearAuthorizationPanel()
                    val confirmed = entry.copy(connectedAccountId = connectionId)
                    if (requested.connectionId == null && entry.request.prompt != null) {
                        complete(id, confirmed, recheck = true)
                    } else {
                        complete(id, confirmed)
                    }
                    pruneInactive(id)
                } else if (!panel.presented) {
                    closeAuthorization()
                }
            }
        }
        viewModelScope.launch {
            customAuthorization.state.collect { snapshot ->
                if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard)) {
                    return@collect
                }
                val panel = mutable.value.authorizing?.takeIf { it.custom } ?: return@collect
                val id = panel.entryId
                val entry = mutable.value.entries[id] ?: return@collect
                val action = entry.request.action
                if (action !is CustomConnect && action !is CustomReconnect) return@collect
                val connectionId = snapshot?.authorizedConnectionId
                if (
                    connectionId != null &&
                        (panel.connectionId == null ||
                            connectionId.equals(panel.connectionId, ignoreCase = true))
                ) {
                    clearAuthorizationPanel()
                    val confirmed = entry.copy(connectedAccountId = connectionId)
                    if (action is CustomConnect && entry.request.prompt != null) {
                        complete(id, confirmed, recheck = true)
                    } else {
                        complete(id, confirmed)
                    }
                    refreshSiblingCustomCards(
                        completedId = id,
                        connectorId =
                            entry.customConnector?.id
                                ?: (action as? CustomReconnect)?.customConnectorId,
                        slug = entry.customConnector?.slug ?: (action as? CustomConnect)?.slug,
                    )
                    pruneInactive(id)
                } else if (!panel.presented && customAuthorization.canDismiss) {
                    closeAuthorization()
                }
            }
        }
    }

    internal fun activate(id: String, request: ConnectorConversationRequest) {
        if (!visible.enter(id)) return
        recent.remove(id)
        // Start any outstanding receipt check before projecting a queued row as sent.
        prepare(id, request)
        val entry = mutable.value.entries[id]
        if (entry?.request == request && reconcileEntry(id, entry) != entry) put(id, entry)
    }

    internal fun deactivate(id: String) {
        visible.leave(id)
        if (id !in visible.keys) {
            permissionExpiries.remove(id)?.cancel()
            pruneInactive(id)
        }
    }

    private fun prepare(id: String, request: ConnectorConversationRequest) {
        val entry = mutable.value.entries[id] ?: Entry(request)
        if (entry.request != request) return
        when {
            entry.followup == FollowupState.Unconfirmed -> {
                complete(id, entry, recheck = true)
                return
            }
            entry.followup == FollowupState.Sending -> {
                refreshAgain.add(id)
                return
            }
            entry.followup.isSettled -> return
        }
        when (entry.phase) {
            Phase.Reading,
            Phase.CheckingPolicy,
            Phase.Applying -> {
                refreshAgain.add(id)
                return
            }
            Phase.Initial,
            Phase.ReadFailed,
            Phase.Ready -> Unit
            Phase.ApplyFailed ->
                if (request.action !is MemberApproval && request.action !is Permissions) return
            Phase.Applied,
            Phase.Unavailable -> if (request.action !is Permissions) return
        }
        put(id, entry.copy(phase = Phase.Reading))
        viewModelScope.launch {
            try {
                val loaded =
                    readWithBoundedRetry({ viewModelScope.isActive }) {
                        // The last copy may have left during backoff. Recheck on activation.
                        if (id !in visible.keys) return@readWithBoundedRetry entry
                        val recorded = followupDelivery(id, request)
                        if (recorded != null) {
                            entry.copy(
                                phase = Phase.Applied,
                                followup = recorded.toFollowupState(),
                            )
                        } else {
                            when (val action = request.action) {
                                is Authorize -> {
                                    val detail = service.detail(action.slug)
                                    val account =
                                        service.connection(action.slug, action.connectionId)
                                    val canContinue =
                                        action.connectionId == null && account?.connected == true
                                    val canAuthorize =
                                        detail.methods.any {
                                            account == null || it.id == account.authMethod
                                        }
                                    entry.copy(
                                        phase =
                                            if (canContinue || canAuthorize) Phase.Ready
                                            else Phase.Unavailable,
                                        label = detail.entry.name,
                                        icon = detail.entry.icon,
                                        account = account,
                                        defaultAccountMismatch =
                                            entry.defaultAccountMismatch && account != null,
                                    )
                                }
                                is MemberApproval,
                                is Permissions ->
                                    readPolicyReview(entry, loadBranding = true)?.let { review ->
                                        review.copy(
                                            phase =
                                                when {
                                                    entry.phase == Phase.Applied -> Phase.Applied
                                                    entry.phase == Phase.ApplyFailed &&
                                                        review.needsPolicyChange ->
                                                        Phase.ApplyFailed
                                                    else -> Phase.Ready
                                                },
                                        )
                                    } ?: entry.copy(phase = Phase.Unavailable)
                                is CustomConnect -> {
                                    val connector = service.customConnectorBySlug(action.slug)
                                    if (connector == null) {
                                        entry.copy(phase = Phase.Unavailable)
                                    } else if (connector.integrationManaged) {
                                        val status = connector.requireManagedStatus()
                                        entry.copy(
                                            phase = Phase.Ready,
                                            label = connector.displayName,
                                            customIconDataUrl = connector.iconDataUrl,
                                            customConnector = connector,
                                            customAccount = null,
                                            defaultAccountMismatch =
                                                entry.defaultAccountMismatch && status.connected,
                                        )
                                    } else {
                                        val account =
                                            service.customConnection(
                                                connector.id,
                                                connectionId = null,
                                            )
                                        entry.copy(
                                            phase = Phase.Ready,
                                            label = connector.displayName,
                                            customIconDataUrl = connector.iconDataUrl,
                                            customConnector = connector,
                                            customAccount = account,
                                            defaultAccountMismatch =
                                                entry.defaultAccountMismatch && account != null,
                                        )
                                    }
                                }
                                is CustomReconnect -> {
                                    val connector =
                                        service.customConnectorById(action.customConnectorId)
                                    if (connector == null || connector.integrationManaged) {
                                        entry.copy(phase = Phase.Unavailable)
                                    } else {
                                        val account =
                                            service.customConnection(
                                                connector.id,
                                                action.connectionId,
                                            )
                                        if (account == null) {
                                            entry.copy(phase = Phase.Unavailable)
                                        } else {
                                            entry.copy(
                                                phase = Phase.Ready,
                                                label = connector.displayName,
                                                customIconDataUrl = connector.iconDataUrl,
                                                customConnector = connector,
                                                customAccount = account,
                                                defaultAccountMismatch = false,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                val current = mutable.value.entries[id] ?: return@launch
                if (current.phase == Phase.Reading && current.followup == FollowupState.Idle) {
                    put(id, loaded)
                } else if (current.followup.isReceipt && loaded.followup.isReceipt) {
                    put(
                        id,
                        current.copy(
                            followup =
                                current.followup.reconcileFollowup(
                                    loaded.followup,
                                    FollowupState.Rejected,
                                    FollowupState.Revoked,
                                ),
                        ),
                    )
                }
            } catch (error: ApiFailure) {
                val current = mutable.value.entries[id]
                if (current?.phase != Phase.Reading || current.followup != FollowupState.Idle)
                    return@launch
                put(
                    id,
                    entry.copy(
                        phase =
                            when {
                                error.targetUnavailable() -> Phase.Unavailable
                                entry.phase == Phase.ApplyFailed && error.isTransientApiFailure() ->
                                    Phase.ApplyFailed
                                else -> Phase.ReadFailed
                            },
                    ),
                )
                report(error)
            } finally {
                drainRefresh(id, request)
            }
        }
    }

    private fun drainRefresh(id: String, request: ConnectorConversationRequest) {
        if (refreshAgain.remove(id) && id in visible.keys) {
            prepare(id, request)
        }
        pruneInactive(id)
    }

    private suspend fun followupDelivery(
        id: String,
        request: ConnectorConversationRequest,
    ): FollowupDelivery? {
        if (request.prompt == null) return null
        return continuation.receipt(request.threadId, id)
    }

    private fun reconcileEntry(
        id: String,
        entry: Entry,
        ui: ConversationUiState? = history?.value,
    ): Entry = reconcileEntry(entry, continuation.recorded(entry.request.threadId, id, ui))

    private fun reconcileEntry(entry: Entry, recorded: FollowupDelivery?): Entry {
        if (
            entry.request.prompt == null ||
                entry.phase == Phase.CheckingPolicy ||
                entry.phase == Phase.Applying ||
                entry.phase == Phase.Unavailable
        ) {
            return entry
        }
        val next = entry.followup.reconcile(recorded)
        if (next == entry.followup) return entry
        return entry.copy(phase = Phase.Applied, followup = next)
    }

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

    internal fun openAuthorization(id: String, reviewedAccount: ConnectorConnectionReview?) {
        val entry = mutable.value.entries[id] ?: return
        val action = entry.request.action as? Authorize ?: return
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.account != reviewedAccount ||
                action.connectionId == null &&
                    reviewedAccount?.connected == true &&
                    entry.request.prompt == null
        )
            return
        val panel = mutable.value.authorizing
        if (panel != null) {
            if (panel.canReopen(id))
                mutable.update { it.copy(authorizing = panel.copy(presented = true)) }
            return
        }
        if (!overlayAuthorization.isAvailableFor(ConversationAuthorizationOwner.ConnectorCard)) {
            return
        }
        val navigationEpoch = authorizationNavigationEpoch
        put(id, entry.copy(phase = Phase.Reading))
        val actionId = id.takeIf { entry.request.prompt != null }
        continuation.launchWithReceipt(viewModelScope, entry.request.threadId, actionId) { input ->
            try {
                input?.receipt()?.let { delivery ->
                    put(
                        id,
                        entry.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                    )
                    return@launchWithReceipt
                }
                val account = service.connection(action.slug, action.connectionId)
                val updated = entry.copy(account = account, defaultAccountMismatch = false)
                input?.capture()?.let { delivery ->
                    put(
                        id,
                        updated.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                    )
                    return@launchWithReceipt
                }
                if (action.connectionId == null && reviewedAccount != account) {
                    put(id, updated)
                    return@launchWithReceipt
                }
                if (action.connectionId == null && account?.connected == true) {
                    complete(id, updated.copy(connectedAccountId = account.id))
                    return@launchWithReceipt
                }
                put(id, updated)
                val latest = mutable.value.entries[id]
                if (
                    latest?.phase != Phase.Ready ||
                        latest.followup != FollowupState.Idle ||
                        navigationEpoch != authorizationNavigationEpoch ||
                        mutable.value.authorizing != null
                )
                    return@launchWithReceipt
                if (
                    !overlayAuthorization.tryAcquire(
                        ConversationAuthorizationOwner.ConnectorCard,
                        action.slug,
                    )
                )
                    return@launchWithReceipt
                mutable.update { it.copy(authorizing = AuthorizationPanel(id, account?.id)) }
            } catch (error: ApiFailure) {
                put(
                    id,
                    entry.copy(
                        phase =
                            if (error.targetUnavailable()) Phase.Unavailable else Phase.ReadFailed,
                    ),
                )
                report(error)
            } finally {
                drainRefresh(id, entry.request)
            }
        }
    }

    internal fun openCustomAuthorization(
        id: String,
        reviewedConnector: CustomConnectorDefinition?,
        reviewedAccount: CustomConnectorAccountReview?,
    ) {
        val entry = mutable.value.entries[id] ?: return
        val action = entry.request.action
        if (action !is CustomConnect && action !is CustomReconnect) return
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.customConnector != reviewedConnector ||
                entry.customAccount != reviewedAccount
        ) {
            return
        }
        val alreadyConnectedWithoutPrompt =
            action is CustomConnect &&
                entry.request.prompt == null &&
                (if (reviewedConnector?.integrationManaged == true)
                    reviewedConnector.managedStatus?.connected == true
                else reviewedAccount?.connected == true)
        if (alreadyConnectedWithoutPrompt) return

        val panel = mutable.value.authorizing
        if (panel != null) {
            if (panel.canReopen(id))
                mutable.update { it.copy(authorizing = panel.copy(presented = true)) }
            return
        }
        if (!overlayAuthorization.isAvailableFor(ConversationAuthorizationOwner.ConnectorCard)) {
            return
        }
        val navigationEpoch = authorizationNavigationEpoch
        put(id, entry.copy(phase = Phase.Reading))
        val actionId = id.takeIf { entry.request.prompt != null }
        continuation.launchWithReceipt(viewModelScope, entry.request.threadId, actionId) { input ->
            try {
                input?.receipt()?.let { delivery ->
                    put(
                        id,
                        entry.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                    )
                    return@launchWithReceipt
                }
                val connector =
                    when (action) {
                        is CustomConnect -> service.customConnectorBySlug(action.slug)
                        is CustomReconnect -> service.customConnectorById(action.customConnectorId)
                    }
                if (
                    connector == null || (action is CustomReconnect && connector.integrationManaged)
                ) {
                    put(id, entry.copy(phase = Phase.Unavailable))
                    return@launchWithReceipt
                }
                val managedStatus =
                    if (connector.integrationManaged) connector.requireManagedStatus() else null
                val account =
                    if (connector.integrationManaged) null
                    else
                        service.customConnection(
                            connector.id,
                            (action as? CustomReconnect)?.connectionId,
                        )
                if (action is CustomReconnect && account == null) {
                    put(id, entry.copy(phase = Phase.Unavailable))
                    return@launchWithReceipt
                }
                val updated =
                    entry.copy(
                        phase = Phase.Ready,
                        label = connector.displayName,
                        customIconDataUrl = connector.iconDataUrl,
                        customConnector = connector,
                        customAccount = account,
                        defaultAccountMismatch = false,
                    )
                input?.capture()?.let { delivery ->
                    put(
                        id,
                        updated.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                    )
                    return@launchWithReceipt
                }
                if (action is CustomConnect) {
                    val statusChanged =
                        if (connector.integrationManaged) {
                            reviewedConnector?.integrationManaged != true ||
                                reviewedConnector.managedStatus != managedStatus
                        } else {
                            reviewedConnector?.integrationManaged == true ||
                                reviewedAccount != account
                        }
                    if (statusChanged) {
                        put(id, updated)
                        return@launchWithReceipt
                    }
                    val isConnected =
                        if (connector.integrationManaged) managedStatus?.connected == true
                        else account?.connected == true
                    if (isConnected) {
                        val confirmedId =
                            if (connector.integrationManaged) managedStatus?.connectedAccountId
                            else account?.id
                        complete(id, updated.copy(connectedAccountId = confirmedId))
                        return@launchWithReceipt
                    }
                }
                put(id, updated)
                val latest = mutable.value.entries[id]
                if (
                    latest?.phase != Phase.Ready ||
                        latest.followup != FollowupState.Idle ||
                        navigationEpoch != authorizationNavigationEpoch ||
                        mutable.value.authorizing != null
                ) {
                    return@launchWithReceipt
                }
                val targetConnectionId =
                    when (action) {
                        is CustomReconnect -> action.connectionId
                        is CustomConnect -> if (connector.integrationManaged) null else account?.id
                    }
                if (
                    !overlayAuthorization.tryAcquireCustom(
                        ConversationAuthorizationOwner.ConnectorCard,
                        customAuthorization::canDismiss,
                    )
                ) {
                    return@launchWithReceipt
                }
                customAuthorization.open(connector, account, targetConnectionId)
                mutable.update {
                    it.copy(
                        authorizing =
                            AuthorizationPanel(
                                id,
                                targetConnectionId,
                                presented = true,
                                custom = true,
                            ),
                    )
                }
            } catch (error: ApiFailure) {
                put(
                    id,
                    entry.copy(
                        phase =
                            if (error.targetUnavailable()) Phase.Unavailable else Phase.ReadFailed,
                    ),
                )
                report(error)
            } finally {
                drainRefresh(id, entry.request)
            }
        }
    }

    internal fun closeAuthorization() {
        if (
            overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard) &&
                !overlayAuthorization.canDismiss
        )
            return
        val id = mutable.value.authorizing?.entryId
        clearAuthorizationPanel()
        id?.let(::pruneInactive)
    }

    private fun clearAuthorizationPanel() {
        customAuthorization.clear()
        mutable.update { it.copy(authorizing = null) }
        overlayAuthorization.release(ConversationAuthorizationOwner.ConnectorCard)
    }

    internal fun hideAuthorizationForNavigation() {
        authorizationNavigationEpoch++
        val panel = mutable.value.authorizing ?: return
        if (
            overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard) &&
                !overlayAuthorization.canDismiss
        ) {
            if (panel.presented)
                mutable.update { it.copy(authorizing = panel.copy(presented = false)) }
        } else {
            closeAuthorization()
        }
    }

    private suspend fun readPolicyReview(entry: Entry, loadBranding: Boolean = false): Entry? =
        when (val action = entry.request.action) {
            is MemberApproval ->
                if (loadBranding && entry.label == null) {
                    coroutineScope {
                        val branded = async { memberConnectorBranding(entry, action) }
                        val member = actions.memberApproval(action)
                        branded.await().copy(member = member)
                    }
                } else entry.copy(member = actions.memberApproval(action))
            is Permissions ->
                loadPermissions(action.items)?.let {
                    val review = entry.copy(permissions = it.withActiveGrants(clock.now()))
                    // A read can confirm the last group of a previously partial save.
                    if (entry.request.prompt == null && !review.needsPolicyChange)
                        review.copy(selectedDuration = null)
                    else review
                }
            else -> null
        }

    private suspend fun memberConnectorBranding(entry: Entry, action: MemberApproval): Entry =
        try {
            if (action.custom) {
                val branding = actions.customConnectorBranding(action.connector)
                if (branding != null) {
                    entry.copy(
                        label = branding.displayName,
                        customIconDataUrl = branding.iconDataUrl,
                    )
                } else entry
            } else {
                val connector = service.detail(action.connector).entry
                entry.copy(label = connector.name, icon = connector.icon)
            }
        } catch (error: ApiFailure) {
            if (error.isWorkspaceSessionFailure()) throw error
            // The account and its member policy are authoritative even without catalog metadata.
            entry
        }

    internal fun confirmPolicy(
        id: String,
        reviewed: Entry,
        duration: PermissionDuration? = null,
    ) {
        val entry = mutable.value.entries[id] ?: return
        if (
            entry != reviewed ||
                entry.followup != FollowupState.Idle ||
                entry.phase != Phase.Ready && entry.phase != Phase.ApplyFailed
        )
            return
        val action = entry.request.action
        if (action !is MemberApproval && action !is Permissions) return
        val changesConfirmed = reviewed.needsPolicyChange
        if (!changesConfirmed && entry.request.prompt == null) return
        val reviewedPermissions = reviewed.permissionsNeedingChange
        val pending = entry.copy(phase = Phase.CheckingPolicy)
        put(id, pending)
        val actionId = id.takeIf { entry.request.prompt != null }
        continuation.launchWithReceipt(viewModelScope, entry.request.threadId, actionId) { input ->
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
                                    member = checkNotNull(review.member).copy(enabled = true),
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
                val applied = mutable.value.entries.getValue(id)
                val recorded = input?.capture()
                if (recorded != null) {
                    put(
                        id,
                        applied.copy(phase = Phase.Applied, followup = recorded.toFollowupState()),
                    )
                } else {
                    complete(id, applied)
                }
            } catch (error: ApiFailure) {
                val current = mutable.value.entries.getValue(id)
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
        val review = mutable.value.entries.getValue(id)
        val applying =
            review.copy(phase = Phase.Applying, selectedDuration = duration.takeIf { allow })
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
                        put(id, applying.copy(selectedDuration = review.selectedDuration))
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
            val current = mutable.value.entries.getValue(id)
            put(
                id,
                current.copy(
                    permissions =
                        current.permissions.map { row ->
                            if (row.permission.slug == slug && row.permission.name in permissions)
                                row.copy(grant = rules[row.permission.name])
                            else row
                        },
                ),
            )
        }
    }

    private suspend fun verifyFollowup(entry: Entry): Entry {
        val action = entry.request.action
        if (action is Authorize) {
            val account = service.connection(action.slug, action.connectionId)
            return when {
                account?.connected == true && account.id == entry.connectedAccountId ->
                    entry.copy(
                        phase = Phase.Applied,
                        followup = FollowupState.Sending,
                        account = account,
                    )
                action.connectionId == null || account?.connected == false ->
                    entry.copy(
                        phase = Phase.Ready,
                        followup = FollowupState.Idle,
                        account = account,
                        connectedAccountId = null,
                        defaultAccountMismatch =
                            action.connectionId == null &&
                                account != null &&
                                account.id != entry.connectedAccountId,
                    )
                else -> entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
            }
        }
        if (action is CustomConnect || action is CustomReconnect) {
            val connector =
                when (action) {
                    is CustomConnect -> service.customConnectorBySlug(action.slug)
                    is CustomReconnect -> service.customConnectorById(action.customConnectorId)
                }
            if (connector == null || (action is CustomReconnect && connector.integrationManaged)) {
                return entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
            }
            if (connector.integrationManaged) {
                val status = connector.requireManagedStatus()
                val expected = entry.connectedAccountId
                val matches =
                    status.connected &&
                        (expected == null ||
                            status.connectedAccountId == null ||
                            status.connectedAccountId.equals(expected, ignoreCase = true))
                return if (matches) {
                    entry.copy(
                        phase = Phase.Applied,
                        followup = FollowupState.Sending,
                        label = connector.displayName,
                        customIconDataUrl = connector.iconDataUrl,
                        customConnector = connector,
                        customAccount = null,
                    )
                } else {
                    entry.copy(
                        phase = Phase.Ready,
                        followup = FollowupState.Idle,
                        label = connector.displayName,
                        customIconDataUrl = connector.iconDataUrl,
                        customConnector = connector,
                        customAccount = null,
                        connectedAccountId = null,
                        defaultAccountMismatch =
                            status.connected &&
                                expected != null &&
                                status.connectedAccountId != null &&
                                !status.connectedAccountId.equals(expected, ignoreCase = true),
                    )
                }
            }
            val targetConnectionId = (action as? CustomReconnect)?.connectionId
            val account = service.customConnection(connector.id, targetConnectionId)
            return when {
                account?.connected == true &&
                    account.id.equals(entry.connectedAccountId, ignoreCase = true) ->
                    entry.copy(
                        phase = Phase.Applied,
                        followup = FollowupState.Sending,
                        label = connector.displayName,
                        customIconDataUrl = connector.iconDataUrl,
                        customConnector = connector,
                        customAccount = account,
                    )
                action is CustomConnect || account?.connected == false ->
                    entry.copy(
                        phase = Phase.Ready,
                        followup = FollowupState.Idle,
                        label = connector.displayName,
                        customIconDataUrl = connector.iconDataUrl,
                        customConnector = connector,
                        customAccount = account,
                        connectedAccountId = null,
                        defaultAccountMismatch =
                            action is CustomConnect &&
                                account != null &&
                                !account.id.equals(entry.connectedAccountId, ignoreCase = true),
                    )
                else -> entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
            }
        }
        val review = readPolicyReview(entry)
        return when {
            review == null -> entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
            review.needsPolicyChange ->
                review.copy(
                    phase = Phase.Ready,
                    followup = FollowupState.Idle,
                    selectedDuration = null,
                )
            else -> review.copy(phase = Phase.Applied, followup = FollowupState.Sending)
        }
    }

    private fun complete(id: String, entry: Entry, recheck: Boolean = false) {
        val prompt = entry.request.prompt
        if (prompt == null) {
            put(id, entry.copy(phase = Phase.Applied, selectedDuration = null))
            return
        }
        val previous = mutable.value.entries[id]
        if (previous?.request == entry.request && previous.followup.isReceipt) {
            put(id, entry.copy(phase = Phase.Applied, followup = previous.followup))
            return
        }
        val action = entry.request.action
        val input =
            if (action is MemberApproval) {
                val kind = if (action.custom) "custom" else "builtin"
                val target = "$kind:${action.connector}"
                "Before using the approved connector account, run okou connector account switch $target --connection-id ${action.connectionId}. Then continue: $prompt"
            } else prompt
        put(id, entry.copy(phase = Phase.Applied, followup = FollowupState.Sending))
        followups.add(id)
        viewModelScope.launch {
            var verified = entry
            try {
                val delivery =
                    continuation.sendAutomatically(
                        entry.request.threadId,
                        id,
                        input,
                        visible,
                        id,
                        recheck,
                    ) {
                        verified = verifyFollowup(verified)
                        verified.followup == FollowupState.Sending
                    }
                val published =
                    put(
                        id,
                        if (delivery == FollowupDelivery.PrerequisiteLost) verified
                        else
                            verified.copy(
                                phase = Phase.Applied,
                                followup = delivery.toFollowupState(),
                            ),
                    )
                if (published.followup == FollowupState.Sent) onAccepted(entry.request.threadId)
            } catch (error: ApiFailure) {
                put(
                    id,
                    if (error.targetUnavailable())
                        verified.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
                    else verified.copy(phase = Phase.Applied, followup = FollowupState.Unconfirmed),
                )
                report(error)
            } finally {
                followups.remove(id)
                drainRefresh(id, entry.request)
            }
        }
    }

    private fun put(id: String, entry: Entry): Entry {
        // Reconcile again when an in-flight action publishes a result. The history collector may
        // have received the receipt while the card was still busy.
        val now = if (entry.request.action is Permissions) clock.now() else null
        val current =
            when {
                now == null -> entry
                entry.phase == Phase.Unavailable -> entry.copy(permissions = emptyList())
                else -> entry.copy(permissions = entry.permissions.withActiveGrants(now))
            }
        val expired =
            if (
                current.phase == Phase.Applied &&
                    current.followup == FollowupState.Idle &&
                    now != null &&
                    current.needsPolicyChange
            ) {
                current.copy(phase = Phase.Ready)
            } else {
                current
            }
        val settled = reconcileEntry(id, expired)
        mutable.update {
            if (it.entries[id] == settled) it else it.copy(entries = it.entries + (id to settled))
        }
        recent.remove(id)
        if (now != null) schedulePermissionExpiry(id, settled, now)
        return settled
    }

    private fun refreshSiblingCustomCards(
        completedId: String,
        connectorId: String?,
        slug: String?,
    ) {
        for (otherId in visible.keys) {
            if (otherId == completedId) continue
            val other = mutable.value.entries[otherId] ?: continue
            val matches =
                when (val otherAction = other.request.action) {
                    is CustomConnect ->
                        (slug != null && otherAction.slug.equals(slug, ignoreCase = true)) ||
                            (connectorId != null &&
                                other.customConnector?.id.equals(connectorId, ignoreCase = true))
                    is CustomReconnect ->
                        (connectorId != null &&
                            otherAction.customConnectorId.equals(connectorId, ignoreCase = true)) ||
                            (slug != null &&
                                other.customConnector?.slug.equals(slug, ignoreCase = true))
                    is MemberApproval ->
                        otherAction.custom &&
                            connectorId != null &&
                            otherAction.connector.equals(connectorId, ignoreCase = true)
                    else -> false
                }
            if (matches) prepare(otherId, other.request)
        }
    }

    private fun pruneInactive(id: String) {
        val snapshot = mutable.value
        val entry = snapshot.entries[id] ?: return
        if (
            id in visible.keys ||
                id == snapshot.authorizing?.entryId ||
                id in followups ||
                id in refreshAgain
        )
            return
        val retain =
            when {
                entry.followup.isPending -> return
                entry.followup.isSettled -> true
                entry.phase in
                    setOf(Phase.Reading, Phase.CheckingPolicy, Phase.Applying, Phase.ApplyFailed) ->
                    return
                entry.phase == Phase.Applied || entry.phase == Phase.Unavailable -> true
                else -> entry.selectedDuration != null || entry.defaultAccountMismatch
            }
        val evicted = recent.keyToEvict(id, retain) ?: return
        mutable.value = snapshot.copy(entries = snapshot.entries - evicted)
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
            id !in visible.keys ||
                entry.followup != FollowupState.Idle ||
                entry.phase !in setOf(Phase.Ready, Phase.ApplyFailed, Phase.Applied)
        )
            return
        val deadline = entry.permissions.mapNotNull { it.grant?.expiresAt }.minOrNull() ?: return
        permissionExpiries[id] = viewModelScope.launch {
            delay(deadline - now)
            permissionExpiries.remove(id)
            put(id, entry)
        }
    }

    private fun ApiFailure.targetUnavailable(): Boolean =
        this is ApiFailure.Http && status in setOf(403, 404)

    private fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}

internal val ConnectorAction.canDismissConversationPanel: Boolean
    // The request owner still needs to consume the verified result after the readback completes.
    get() = !busy && !reconciling && result != ConnectorResult.Authorized
