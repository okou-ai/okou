package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

internal class ConnectorAuthorizationCardStore(
    private val service: ConnectorService,
    private val overlayAuthorization: ConversationConnectorAuthorization,
    session: ConnectorCardSession,
    private val onCustomAuthorized: (String) -> Unit,
    monotonicClock: TimeSource = TimeSource.Monotonic,
) : ConnectorCardStore<ConnectorAuthorizationCardStore.Entry>(session) {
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
        override val request: ConnectorConversationRequest,
        override val phase: Phase = Phase.Initial,
        override val followup: FollowupState = FollowupState.Idle,
        val review: Review? = null,
        val connectedAccountId: String? = null,
        val defaultAccountMismatch: Boolean = false,
    ) : ConnectorCardEntry {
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

        override val retainWhenHidden
            get() = defaultAccountMismatch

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

    private val panel = MutableStateFlow<AuthorizationPanel?>(null)
    val authorizing = panel.asStateFlow()
    private var authorizationNavigationEpoch = 0

    override fun initial(request: ConnectorConversationRequest) = Entry(request)

    override fun Entry.withStatus(phase: Phase, followup: FollowupState) =
        copy(phase = phase, followup = followup)

    override fun hasOpenPanel(id: String) = panel.value?.entryId == id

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

    override suspend fun load(entry: Entry): Entry =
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
        val entry = entries.value[id] ?: return
        val action = entry.action as? Authorize ?: return
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.account != reviewedAccount ||
                entry.reuseAccount && entry.request.prompt == null
        )
            return
        preflight(id, entry) { input, navigationEpoch ->
            val account = service.connection(action.slug, action.connectionId)
            val updated = entry.withAccount(account).copy(defaultAccountMismatch = false)
            input?.capture()?.let { delivery ->
                put(
                    id,
                    updated.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                )
                return@preflight
            }
            if (action.connectionId == null && reviewedAccount != account) {
                put(id, updated)
                return@preflight
            }
            if (action.connectionId == null && account?.connected == true) {
                complete(id, updated.copy(connectedAccountId = account.id))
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
        val entry = entries.value[id] ?: return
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
        preflight(id, entry) { input, navigationEpoch ->
            val review = readCustom(action)
            if (review == null) {
                put(id, entry.copy(phase = Phase.Unavailable))
                return@preflight
            }
            val connector = review.connector
            val account = review.account
            val managedStatus = connector.managedStatus
            val updated = entry.copy(review = review, defaultAccountMismatch = false)
            input?.capture()?.let { delivery ->
                put(
                    id,
                    updated.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                )
                return@preflight
            }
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
                    complete(id, updated.copy(connectedAccountId = confirmedId))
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

    private fun preflight(
        id: String,
        entry: Entry,
        checkAccount: suspend (ChatActionContinuation.Input?, Int) -> Unit,
    ) {
        val current = panel.value
        if (current != null) {
            if (
                current.canReopen(id) &&
                    overlayAuthorization.overlays.show(ConversationAuthorizationOwner.ConnectorCard)
            )
                panel.value = current.copy(presented = true)
            return
        }
        if (!overlayAuthorization.isAvailableFor(ConversationAuthorizationOwner.ConnectorCard)) {
            return
        }
        val navigationEpoch = authorizationNavigationEpoch
        put(id, entry.copy(phase = Phase.Reading))
        val actionId = id.takeIf { entry.request.prompt != null }
        continuation.launchWithReceipt(scope, entry.request.threadId, actionId) { input ->
            try {
                input?.receipt()?.let { delivery ->
                    put(
                        id,
                        entry.copy(phase = Phase.Applied, followup = delivery.toFollowupState()),
                    )
                    return@launchWithReceipt
                }
                checkAccount(input, navigationEpoch)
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

    override suspend fun verifyFollowup(entry: Entry): Entry =
        when (val action = entry.action) {
            is CustomAuthorization -> verifyCustomFollowup(entry, action)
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

    private suspend fun verifyCustomFollowup(entry: Entry, action: CustomAuthorization): Entry {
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
}

internal val ConnectorAction.canDismissConversationPanel: Boolean
    // The request owner still needs to consume the verified result after the readback completes.
    get() = !busy && !reconciling && result != ConnectorResult.Authorized
