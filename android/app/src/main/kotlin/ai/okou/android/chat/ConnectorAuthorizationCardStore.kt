package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.api.readWithBoundedRetry
import ai.okou.android.chat.ConnectorCardPhase as Phase
import ai.okou.android.chat.ConnectorConversationAction.Authorization
import ai.okou.android.chat.ConnectorConversationAction.Authorize
import ai.okou.android.chat.ConnectorConversationAction.CustomAuthorization
import ai.okou.android.chat.ConnectorConversationAction.CustomConnect
import ai.okou.android.chat.ConnectorConversationAction.CustomReconnect
import ai.okou.android.connectors.ConnectorAction
import ai.okou.android.connectors.ConnectorBrandIcon
import ai.okou.android.connectors.ConnectorConnectionReview
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.CustomConnectorAccountReview
import ai.okou.android.connectors.CustomConnectorAuthorization
import ai.okou.android.connectors.CustomConnectorDefinition
import java.util.Locale
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal class ConnectorAuthorizationCardStore(
    private val service: ConnectorService,
    composer: ChatComposerService,
    private val overlayAuthorization: ConversationConnectorAuthorization,
    private val onAccepted: (String) -> Unit,
    private val onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val onCustomAuthorized: (String) -> Unit = {},
    private val history: StateFlow<ConversationUiState>? = null,
    monotonicClock: TimeSource = TimeSource.Monotonic,
    private val claims: ConnectorCardClaims = ConnectorCardClaims(),
) {
    internal val authorization: ConnectorModel
        get() = overlayAuthorization.connector

    internal val customAuthorization =
        CustomConnectorAuthorization(service, scope, ::report, monotonicClock)

    sealed interface Review {
        data class Builtin(
            val label: String,
            val icon: ConnectorBrandIcon?,
            val account: ConnectorConnectionReview?,
        ) : Review

        data class Custom(
            val connector: CustomConnectorDefinition,
            val account: CustomConnectorAccountReview?,
        ) : Review {
            val connected: Boolean
                get() =
                    if (connector.integrationManaged) connector.managedStatus?.connected == true
                    else account?.connected == true
        }
    }

    data class Entry(
        val request: ConnectorConversationRequest,
        val phase: Phase = Phase.Initial,
        val followup: FollowupState = FollowupState.Idle,
        val review: Review? = null,
        val connectedAccountId: String? = null,
        val defaultAccountMismatch: Boolean = false,
    ) {
        val action = request.action as Authorization
        val account
            get() = (review as? Review.Builtin)?.account

        val customConnector
            get() = (review as? Review.Custom)?.connector

        val customAccount
            get() = (review as? Review.Custom)?.account

        val reuseAccount
            get() =
                when (action) {
                    is Authorize -> action.connectionId == null && account?.connected == true
                    is CustomConnect -> (review as? Review.Custom)?.connected == true
                    is CustomReconnect -> false
                }

        fun withAccount(account: ConnectorConnectionReview?) =
            copy(review = (review as Review.Builtin).copy(account = account))
    }

    internal data class CardState(
        val entry: Entry? = null,
        val canOpenAuthorization: Boolean = true,
    )

    internal data class AuthorizationPanel(
        val entryId: String,
        val connectionId: String?,
        val presented: Boolean = true,
        val builtinSlug: String? = null,
    ) {
        val custom
            get() = builtinSlug == null

        fun canReopen(id: String): Boolean = !presented && entryId == id
    }

    private val continuation = ChatActionContinuation(composer, history)
    private val cards = ConversationCardTracker<String>(scope)
    private val mutable = MutableStateFlow<Map<String, Entry>>(emptyMap())
    val entries = mutable.asStateFlow()
    private val activeReads = mutableSetOf<String>()
    private val panel = MutableStateFlow<AuthorizationPanel?>(null)
    val authorizing = panel.asStateFlow()
    private var authorizationNavigationEpoch = 0

    fun currentEntry(id: String): Entry? = entries.value[id]?.let { reconcileEntry(id, it) }

    fun observeEntry(id: String): Flow<Entry?> =
        mutable.observeEntry(id, null, history) { entry, ui ->
            entry?.let { reconcileEntry(id, it, ui) }
        }

    fun currentCard(id: String) =
        projectCard(id, currentEntry(id), panel.value, overlayAuthorization.owner.value)

    fun observe(id: String): Flow<CardState> =
        combine(observeEntry(id), panel, overlayAuthorization.owner) { entry, panel, owner ->
                projectCard(id, entry, panel, owner)
            }
            .distinctUntilChanged()

    private fun projectCard(
        id: String,
        entry: Entry?,
        panel: AuthorizationPanel?,
        owner: ConversationAuthorizationOwner?,
    ): CardState {
        val available =
            (owner == null || owner == ConversationAuthorizationOwner.ConnectorCard) &&
                panel?.canReopen(id) != false
        return CardState(entry = entry, canOpenAuthorization = available)
    }

    init {
        scope.launch {
            authorization.uiState.collect { snapshot ->
                if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard)) {
                    return@collect
                }
                val panel = panel.value?.takeIf { !it.custom } ?: return@collect
                val id = panel.entryId
                val entry = entries.value[id] ?: return@collect
                val requested = entry.action as? Authorize ?: return@collect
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
                    completeAfterAuthorization(
                        id,
                        confirmed,
                        verifyDefault =
                            requested.connectionId == null && entry.request.prompt != null,
                    )
                    pruneInactive(id)
                } else if (!panel.presented) {
                    closeAuthorization()
                }
            }
        }
        scope.launch {
            customAuthorization.state.collect { snapshot ->
                if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard)) {
                    return@collect
                }
                val panel = panel.value?.takeIf { it.custom } ?: return@collect
                val id = panel.entryId
                val entry = entries.value[id] ?: return@collect
                val action = entry.action
                if (action !is CustomAuthorization) return@collect
                val connectionId = snapshot?.authorizedConnectionId
                if (
                    connectionId != null &&
                        (panel.connectionId == null ||
                            connectionId.equals(panel.connectionId, ignoreCase = true))
                ) {
                    clearAuthorizationPanel()
                    val confirmed = entry.copy(connectedAccountId = connectionId)
                    completeAfterAuthorization(
                        id,
                        confirmed,
                        verifyDefault = action is CustomConnect && entry.request.prompt != null,
                    )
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
        if (!cards.activate(id)) return
        prepare(id, request)
    }

    fun deactivate(id: String) {
        if (cards.deactivate(id)) pruneInactive(id)
    }

    fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && !changes.connectorAccountAccess && changes.connectorSlugs.isEmpty())
            return
        refreshVisible { _, entry ->
            changes.resync ||
                when (val action = entry.action) {
                    is Authorize -> action.slug in changes.connectorSlugs
                    is CustomConnect ->
                        changes.connectorAccountAccess ||
                            action.slug in changes.connectorSlugs ||
                            entry.customConnector?.id?.let {
                                "custom:${it.lowercase(Locale.ROOT)}" in changes.connectorSlugs
                            } == true
                    is CustomReconnect ->
                        changes.connectorAccountAccess ||
                            "custom:${action.customConnectorId}" in changes.connectorSlugs ||
                            entry.customConnector?.slug?.let { it in changes.connectorSlugs } ==
                                true
                }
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
        if (entry.followup.isReceipt || entry.followup == FollowupState.Failed) return
        when (entry.phase) {
            Phase.Reading,
            Phase.Applying -> {
                cards.requestPending(id)
                return
            }
            Phase.Applied,
            Phase.Unavailable -> return
            else -> Unit
        }
        startRead(id, entry)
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
                            if (error.isConnectorUnavailable()) Phase.Unavailable
                            else Phase.ReadFailed,
                    ),
                )
                report(error)
            } finally {
                finishRead(id, request)
            }
        }
    }

    private suspend fun load(entry: Entry): Entry =
        when (val action = entry.action) {
            is Authorize -> {
                val detail = service.detail(action.slug)
                val account = service.connection(action.slug, action.connectionId)
                val canContinue = action.connectionId == null && account?.connected == true
                val canAuthorize =
                    detail.methods.any {
                        account == null || it.id == account.authMethod
                    }
                entry.copy(
                    phase = if (canContinue || canAuthorize) Phase.Ready else Phase.Unavailable,
                    review = Review.Builtin(detail.entry.name, detail.entry.icon, account),
                    defaultAccountMismatch = entry.defaultAccountMismatch && account != null,
                )
            }
            is CustomAuthorization -> {
                val review = readCustom(action)
                if (review == null) entry.copy(phase = Phase.Unavailable)
                else
                    entry.copy(
                        phase = Phase.Ready,
                        review = review,
                        defaultAccountMismatch =
                            action is CustomConnect &&
                                entry.defaultAccountMismatch &&
                                (if (review.connector.integrationManaged) review.connected
                                else review.account != null),
                    )
            }
        }

    private suspend fun readCustom(action: CustomAuthorization): Review.Custom? {
        val connector =
            when (action) {
                is CustomConnect -> service.customConnectorBySlug(action.slug)
                is CustomReconnect -> service.customConnectorById(action.customConnectorId)
            } ?: return null
        if (connector.integrationManaged) {
            if (action is CustomReconnect) return null
            connector.requireManagedStatus()
            return Review.Custom(connector, null)
        }
        val account =
            service.customConnection(connector.id, (action as? CustomReconnect)?.connectionId)
        if (action is CustomReconnect && account == null) return null
        return Review.Custom(connector, account)
    }

    internal fun openAuthorization(id: String, reviewedAccount: ConnectorConnectionReview?) {
        val entry = currentEntry(id) ?: return
        val action = entry.action as? Authorize ?: return
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.account != reviewedAccount ||
                entry.reuseAccount && entry.request.prompt == null
        )
            return
        preflight(id, entry) { navigationEpoch ->
            val account = service.connection(action.slug, action.connectionId)
            val updated = entry.withAccount(account).copy(defaultAccountMismatch = false)
            if (publishRecorded(id, updated)) return@preflight
            if (action.connectionId == null && reviewedAccount != account) {
                put(id, updated)
                return@preflight
            }
            if (action.connectionId == null && account?.connected == true) {
                completeInline(id, updated.copy(connectedAccountId = account.id))
                return@preflight
            }
            put(id, updated)
            val latest = entries.value[id]
            if (
                latest?.phase != Phase.Ready ||
                    latest.followup != FollowupState.Idle ||
                    navigationEpoch != authorizationNavigationEpoch ||
                    panel.value != null
            )
                return@preflight
            if (
                !overlayAuthorization.tryAcquire(
                    ConversationAuthorizationOwner.ConnectorCard,
                    action.slug,
                )
            )
                return@preflight
            panel.value = AuthorizationPanel(id, account?.id, builtinSlug = action.slug)
        }
    }

    internal fun openCustomAuthorization(
        id: String,
        reviewedConnector: CustomConnectorDefinition?,
        reviewedAccount: CustomConnectorAccountReview?,
    ) {
        val entry = currentEntry(id) ?: return
        val action = entry.action
        if (action !is CustomAuthorization) return
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.customConnector != reviewedConnector ||
                entry.customAccount != reviewedAccount
        ) {
            return
        }
        if (entry.reuseAccount && entry.request.prompt == null) return
        preflight(id, entry) { navigationEpoch ->
            val review = readCustom(action)
            val updated = entry.copy(review = review, defaultAccountMismatch = false)
            if (publishRecorded(id, updated)) return@preflight
            if (review == null) {
                put(id, entry.copy(phase = Phase.Unavailable))
                return@preflight
            }
            val connector = review.connector
            val account = review.account
            val managedStatus = connector.managedStatus
            if (action is CustomConnect) {
                val statusChanged =
                    if (connector.integrationManaged) {
                        reviewedConnector?.integrationManaged != true ||
                            reviewedConnector.managedStatus != managedStatus
                    } else {
                        reviewedConnector?.integrationManaged == true || reviewedAccount != account
                    }
                if (statusChanged) {
                    put(id, updated)
                    return@preflight
                }
                if (review.connected) {
                    val confirmedId =
                        if (connector.integrationManaged) managedStatus?.connectedAccountId
                        else account?.id
                    completeInline(id, updated.copy(connectedAccountId = confirmedId))
                    return@preflight
                }
            }
            put(id, updated)
            val latest = entries.value[id]
            if (
                latest?.phase != Phase.Ready ||
                    latest.followup != FollowupState.Idle ||
                    navigationEpoch != authorizationNavigationEpoch ||
                    panel.value != null
            ) {
                return@preflight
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
                return@preflight
            }
            customAuthorization.open(connector, account, targetConnectionId)
            panel.value = AuthorizationPanel(id, targetConnectionId)
        }
    }

    internal fun retryFollowup(id: String) {
        val entry = currentEntry(id) ?: return
        if (entry.phase != Phase.Applied || entry.followup != FollowupState.Failed) return
        val prompt = entry.request.prompt ?: return
        if (publishRecorded(id, entry)) return
        put(id, entry.copy(followup = FollowupState.Sending))
        scope.launch {
            try {
                sendFollowup(id, entry, prompt)
            } finally {
                drainRefresh(id, entry.request)
            }
        }
    }

    private fun preflight(
        id: String,
        entry: Entry,
        checkAccount: suspend (Int) -> Unit,
    ) {
        val current = panel.value
        if (current != null) {
            if (
                current.canReopen(id) &&
                    overlayAuthorization.overlays.show(ConversationAuthorizationOwner.ConnectorCard)
            ) {
                panel.value = current.copy(presented = true)
            }
            return
        }
        if (!overlayAuthorization.isAvailableFor(ConversationAuthorizationOwner.ConnectorCard)) {
            return
        }
        if (publishRecorded(id, entry)) return
        val navigationEpoch = authorizationNavigationEpoch
        startRead(id, entry)
        scope.launch {
            try {
                checkAccount(navigationEpoch)
            } catch (error: ApiFailure) {
                val latest = entries.value.getValue(id)
                if (!publishRecorded(id, latest)) {
                    put(
                        id,
                        latest.copy(
                            phase =
                                if (error.isConnectorUnavailable()) Phase.Unavailable
                                else Phase.ReadFailed,
                        ),
                    )
                }
                report(error)
            } finally {
                finishRead(id, entry.request)
            }
        }
    }

    internal fun closeAuthorization() {
        if (
            overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard) &&
                !overlayAuthorization.canDismiss
        )
            return
        val id = panel.value?.entryId
        clearAuthorizationPanel()
        id?.let(::pruneInactive)
    }

    private fun clearAuthorizationPanel() {
        customAuthorization.clear()
        panel.value = null
        overlayAuthorization.release(ConversationAuthorizationOwner.ConnectorCard)
    }

    internal fun hideAuthorizationForNavigation() {
        authorizationNavigationEpoch++
        val panel = panel.value ?: return
        if (
            overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard) &&
                !overlayAuthorization.canDismiss
        ) {
            overlayAuthorization.overlays.close(ConversationAuthorizationOwner.ConnectorCard)
            if (panel.presented) this.panel.value = panel.copy(presented = false)
        } else {
            closeAuthorization()
        }
    }

    private suspend fun completeInline(id: String, entry: Entry) {
        val prompt = entry.request.prompt
        if (prompt == null) {
            put(id, entry.copy(phase = Phase.Applied))
            return
        }
        if (publishRecorded(id, entry)) return
        put(id, entry.copy(phase = Phase.Applied, followup = FollowupState.Sending))
        sendFollowup(id, entry, prompt)
    }

    private fun completeAfterAuthorization(id: String, entry: Entry, verifyDefault: Boolean) {
        val prompt = entry.request.prompt
        if (prompt == null) {
            put(id, entry.copy(phase = Phase.Applied))
            return
        }
        if (publishRecorded(id, entry)) return
        put(id, entry.copy(phase = Phase.Applied, followup = FollowupState.Sending))
        scope.launch {
            try {
                val target =
                    if (verifyDefault) {
                        val verified = verifyDefaultAccount(entry)
                        if (verified.followup != FollowupState.Sending) {
                            put(id, verified)
                            return@launch
                        }
                        verified
                    } else {
                        entry
                    }
                sendFollowup(id, target, prompt)
            } catch (error: ApiFailure) {
                put(
                    id,
                    if (error.isConnectorUnavailable()) {
                        entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
                    } else {
                        entry.copy(phase = Phase.ReadFailed, followup = FollowupState.Idle)
                    },
                )
                report(error)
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

    private suspend fun verifyDefaultAccount(entry: Entry): Entry =
        when (val action = entry.action) {
            is CustomAuthorization -> verifyCustomDefaultAccount(entry, action)
            is Authorize -> {
                val account = service.connection(action.slug, action.connectionId)
                when {
                    account?.connected == true && account.id == entry.connectedAccountId ->
                        entry
                            .withAccount(account)
                            .copy(
                                phase = Phase.Applied,
                                followup = FollowupState.Sending,
                            )
                    action.connectionId == null || account?.connected == false ->
                        entry
                            .withAccount(account)
                            .copy(
                                phase = Phase.Ready,
                                followup = FollowupState.Idle,
                                connectedAccountId = null,
                                defaultAccountMismatch =
                                    action.connectionId == null &&
                                        account != null &&
                                        account.id != entry.connectedAccountId,
                            )
                    else -> entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
                }
            }
        }

    private suspend fun verifyCustomDefaultAccount(
        entry: Entry,
        action: CustomAuthorization,
    ): Entry {
        val review =
            readCustom(action)
                ?: return entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
        val connector = review.connector
        val account = review.account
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
                    review = review,
                )
            } else {
                entry.copy(
                    phase = Phase.Ready,
                    followup = FollowupState.Idle,
                    review = review,
                    connectedAccountId = null,
                    defaultAccountMismatch =
                        status.connected &&
                            expected != null &&
                            status.connectedAccountId != null &&
                            !status.connectedAccountId.equals(expected, ignoreCase = true),
                )
            }
        }
        return when {
            account?.connected == true &&
                account.id.equals(entry.connectedAccountId, ignoreCase = true) ->
                entry.copy(
                    phase = Phase.Applied,
                    followup = FollowupState.Sending,
                    review = review,
                )
            action is CustomConnect || account?.connected == false ->
                entry.copy(
                    phase = Phase.Ready,
                    followup = FollowupState.Idle,
                    review = review,
                    connectedAccountId = null,
                    defaultAccountMismatch =
                        action is CustomConnect &&
                            account != null &&
                            !account.id.equals(entry.connectedAccountId, ignoreCase = true),
                )
            else -> entry.copy(phase = Phase.Unavailable, followup = FollowupState.Idle)
        }
    }

    private fun refreshSiblingCustomCards(
        completedId: String,
        connectorId: String?,
        slug: String?,
    ) {
        refreshVisible { otherId, other ->
            otherId != completedId &&
                when (val otherAction = other.action) {
                    is CustomConnect ->
                        (slug != null && otherAction.slug.equals(slug, ignoreCase = true)) ||
                            (connectorId != null &&
                                other.customConnector?.id.equals(connectorId, ignoreCase = true))
                    is CustomReconnect ->
                        (connectorId != null &&
                            otherAction.customConnectorId.equals(connectorId, ignoreCase = true)) ||
                            (slug != null &&
                                other.customConnector?.slug.equals(slug, ignoreCase = true))
                    is Authorize -> false
                }
        }
        connectorId?.let(onCustomAuthorized)
    }

    private fun startRead(id: String, entry: Entry) {
        activeReads.add(id)
        put(id, entry.copy(phase = Phase.Reading))
    }

    private fun finishRead(id: String, request: ConnectorConversationRequest) {
        activeReads.remove(id)
        drainRefresh(id, request)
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
        val settled = reconcileEntry(id, entry)
        mutable.update { if (it[id] == settled) it else it + (id to settled) }
        cards.markActive(id)
        return settled
    }

    private fun pruneInactive(id: String) {
        val entry = currentEntry(id) ?: return
        if (
            cards.isVisible(id) ||
                panel.value?.entryId == id ||
                id in activeReads ||
                cards.hasPending(id) ||
                entry.followup == FollowupState.Sending
        ) {
            return
        }
        val retain =
            when {
                entry.followup.isReceipt || entry.followup == FollowupState.Failed -> true
                entry.phase == Phase.Applied || entry.phase == Phase.Unavailable -> true
                else -> entry.defaultAccountMismatch
            }
        val evicted = cards.keyToEvict(id, retain) ?: return
        var removed: Entry? = null
        mutable.update { current ->
            removed = current[evicted]
            current - evicted
        }
        removed?.let { claims.release(evicted, it.request) }
    }

    private fun ApiFailure.isConnectorUnavailable(): Boolean =
        this is ApiFailure.Http && status in setOf(403, 404)

    private fun report(error: ApiFailure) {
        if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
    }
}

internal val ConnectorAction.canDismissConversationPanel: Boolean
    // The request owner still needs to consume the verified result after the readback completes.
    get() = !busy && !reconciling && result != ConnectorResult.Authorized
