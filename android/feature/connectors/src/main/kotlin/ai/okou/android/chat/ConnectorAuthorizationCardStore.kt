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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class ConnectorAuthorizationCardStore
internal constructor(
    private val service: ConnectorService,
    continuation: ConversationActionContinuation,
    private val overlayAuthorization: ConversationConnectorAuthorization,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
    private val scope: CoroutineScope,
    private val onCustomAuthorized: (String) -> Unit = {},
    monotonicClock: TimeSource = TimeSource.Monotonic,
    claims: ConnectorCardClaims = ConnectorCardClaims(),
) {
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
        )

    val authorization: ConnectorModel
        get() = overlayAuthorization.connector

    val customAuthorization =
        CustomConnectorAuthorization(
            service,
            scope,
            book::report,
            monotonicClock,
            authorized = { authorization.isSessionAuthorized },
        )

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
        val verifiedConnectionId: String? = null,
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
    }

    data class CardState(
        val entry: Entry? = null,
        val canOpenAuthorization: Boolean = true,
    )

    data class AuthorizationPanel(
        val entryId: String,
        val connectionId: String?,
        val presented: Boolean = true,
        val builtinSlug: String? = null,
    ) {
        val custom
            get() = builtinSlug == null

        fun canReopen(id: String): Boolean = !presented && entryId == id
    }

    val entries = book.entries
    private val panel = MutableStateFlow<AuthorizationPanel?>(null)
    val authorizing = panel.asStateFlow()
    private var panelReceipt: ConnectorReceiptWatch? = null

    fun currentEntry(id: String): Entry? = book.currentEntry(id)

    fun observeEntry(id: String, request: ConnectorConversationRequest): Flow<Entry?> =
        book.observeEntry(id, request)

    fun currentCard(id: String) =
        projectCard(id, currentEntry(id), panel.value, overlayAuthorization.owner.value)

    fun observe(id: String, request: ConnectorConversationRequest): Flow<CardState> =
        combine(observeEntry(id, request), panel, overlayAuthorization.owner) { entry, panel, owner
                ->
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
                    val receipt = clearAuthorizationPanel()
                    completeFollowup(id, entry.copy(verifiedConnectionId = connectionId), receipt)
                    pruneInactive(id)
                } else if (!panel.presented) {
                    closeAuthorization(returnFocus = false)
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
                    val receipt = clearAuthorizationPanel()
                    completeFollowup(id, entry.copy(verifiedConnectionId = connectionId), receipt)
                    refreshSiblingCustomCards(
                        completedId = id,
                        connectorId =
                            entry.customConnector?.id
                                ?: (action as? CustomReconnect)?.customConnectorId,
                        slug = entry.customConnector?.slug ?: (action as? CustomConnect)?.slug,
                    )
                    pruneInactive(id)
                } else if (!panel.presented && customAuthorization.canDismiss) {
                    closeAuthorization(returnFocus = false)
                }
            }
        }
    }

    fun activate(id: String, request: ConnectorConversationRequest) {
        if (!book.cards.activate(id)) return
        prepare(id, request)
    }

    fun deactivate(id: String) {
        if (book.cards.deactivate(id)) {
            book.cancelRead(id)
            pruneInactive(id)
        }
    }

    fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && !changes.connectorAccountAccess && changes.connectorSlugs.isEmpty())
            return
        book.refreshActive { _, entry ->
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

    private fun prepare(id: String, request: ConnectorConversationRequest) {
        val raw = entries.value[id]
        if (raw != null && raw.request != request) return
        if (!book.claim(id, request)) {
            if (raw == null) book.put(id, Entry(request, phase = Phase.Unavailable))
            return
        }
        if (raw?.phase == Phase.Reading || raw?.followup == FollowupState.Sending) {
            book.cards.requestPending(id)
            return
        }
        val entry = book.reconcile(id, raw ?: Entry(request))
        if (entry.followup.isReceipt) {
            if (entry != raw) book.put(id, entry)
            return
        }
        if (
            entry.phase == Phase.Unavailable ||
                entry.phase == Phase.Applied && entry.followup != FollowupState.Failed
        )
            return
        book.launchRead(id, entry, load = ::load)
    }

    private suspend fun load(entry: Entry): Entry {
        val updated =
            when (val action = entry.action) {
                is Authorize -> {
                    val detail = service.detail(action.slug)
                    val account = service.connection(action.slug, action.connectionId)
                    val review = Review.Builtin(detail.entry.name, detail.entry.icon, account)
                    val canContinue = action.connectionId == null && account?.connected == true
                    val canAuthorize =
                        detail.methods.any {
                            account == null || it.id == account.authMethod
                        }
                    entry.copy(
                        phase = if (canContinue || canAuthorize) Phase.Ready else Phase.Unavailable,
                        review = review,
                    )
                }
                is CustomAuthorization -> {
                    val review = readCustom(action)
                    if (review == null) entry.copy(phase = Phase.Unavailable)
                    else entry.copy(phase = Phase.Ready, review = review)
                }
            }
        if (entry.followup != FollowupState.Failed) return updated
        // An explicit reconnect cannot reuse the old account to start authorization,
        // but a retry can continue with the verified connection if it is still healthy.
        return if (entry.stillConnected(updated)) updated.copy(phase = Phase.Applied)
        else updated.copy(followup = FollowupState.Idle, verifiedConnectionId = null)
    }

    private fun Entry.stillConnected(updated: Entry): Boolean {
        if (updated.phase == Phase.Unavailable) return false
        return when (val latest = updated.review) {
            is Review.Builtin ->
                latest.account?.connected == true &&
                    latest.account.id == (verifiedConnectionId ?: account?.id)
            is Review.Custom -> {
                val original = customConnector ?: return false
                val connector = latest.connector
                if (
                    !latest.connected ||
                        !original.id.equals(connector.id, ignoreCase = true) ||
                        original.integrationManaged != connector.integrationManaged
                )
                    return false
                if (connector.integrationManaged) {
                    val expected =
                        verifiedConnectionId ?: original.managedStatus?.connectedAccountId
                    val actual = connector.managedStatus?.connectedAccountId
                    actual == null || actual.equals(expected, ignoreCase = true)
                } else {
                    latest.account
                        ?.id
                        .equals(verifiedConnectionId ?: customAccount?.id, ignoreCase = true)
                }
            }
            null -> false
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

    fun openAuthorization(
        id: String,
        reviewedAccount: ConnectorConnectionReview?,
    ): Boolean {
        val entry = currentEntry(id) ?: return false
        val action = entry.action as? Authorize ?: return false
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.account != reviewedAccount ||
                entry.reuseAccount && entry.request.prompt == null
        ) {
            return false
        }
        if (book.publishRecorded(id, entry)) return false
        if (entry.reuseAccount) {
            completeFollowup(id, entry)
            return false
        }
        val existing = panel.value
        if (existing != null) return reopenExistingPanel(id, existing)
        if (
            !overlayAuthorization.tryAcquire(
                ConversationAuthorizationOwner.ConnectorCard,
                action.slug,
            )
        ) {
            return false
        }
        panelReceipt = book.watchReceipt(id, entry.request)
        panel.update { AuthorizationPanel(id, entry.account?.id, builtinSlug = action.slug) }
        return true
    }

    fun openCustomAuthorization(
        id: String,
        reviewedConnector: CustomConnectorDefinition?,
        reviewedAccount: CustomConnectorAccountReview?,
    ): Boolean {
        val entry = currentEntry(id) ?: return false
        val action = entry.action
        if (action !is CustomAuthorization) return false
        if (
            entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle ||
                entry.customConnector != reviewedConnector ||
                entry.customAccount != reviewedAccount
        ) {
            return false
        }
        if (entry.reuseAccount && entry.request.prompt == null) return false
        if (book.publishRecorded(id, entry)) return false
        val connector = entry.customConnector ?: return false
        val account = entry.customAccount
        if (entry.reuseAccount) {
            completeFollowup(id, entry)
            return false
        }
        val existing = panel.value
        if (existing != null) return reopenExistingPanel(id, existing)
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
            return false
        }
        customAuthorization.open(connector, account, targetConnectionId)
        panelReceipt = book.watchReceipt(id, entry.request)
        panel.update { AuthorizationPanel(id, targetConnectionId) }
        return true
    }

    fun retryFollowup(id: String) = book.retryFollowup(id, ::load)

    private fun reopenExistingPanel(id: String, current: AuthorizationPanel): Boolean {
        if (
            current.canReopen(id) &&
                overlayAuthorization.overlays.showAuthorization(
                    ConversationAuthorizationOwner.ConnectorCard,
                )
        ) {
            panel.update { if (it == current) current.copy(presented = true) else it }
            return true
        }
        return false
    }

    fun closeAuthorization() = closeAuthorization(returnFocus = true)

    private fun closeAuthorization(returnFocus: Boolean) {
        if (
            overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard) &&
                !overlayAuthorization.canDismiss
        ) {
            return
        }
        val id = panel.value?.entryId
        clearAuthorizationPanel(returnFocus = returnFocus)
        id?.let(::pruneInactive)
    }

    private fun clearAuthorizationPanel(returnFocus: Boolean = false): FollowupState? {
        val receipt = panelReceipt?.outcome
        panelReceipt?.close()
        panelReceipt = null
        customAuthorization.clear()
        panel.update { null }
        overlayAuthorization.release(
            ConversationAuthorizationOwner.ConnectorCard,
            returnFocus = returnFocus,
        )
        return receipt
    }

    fun hideAuthorizationForNavigation() {
        val current = panel.value ?: return
        if (
            overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard) &&
                !overlayAuthorization.canDismiss
        ) {
            overlayAuthorization.overlays.closeAuthorization(
                ConversationAuthorizationOwner.ConnectorCard,
            )
            if (current.presented) {
                panel.update { if (it == current) current.copy(presented = false) else it }
            }
        } else {
            closeAuthorization(returnFocus = false)
        }
    }

    private fun completeFollowup(id: String, entry: Entry, receipt: FollowupState? = null) {
        // A refresh can hold the same exclusive job slot when authorization succeeds.
        book.cancelRead(id)
        val prompt = entry.request.prompt
        if (prompt == null) {
            book.put(id, entry.copy(phase = Phase.Applied))
            return
        }
        if (book.publishRecorded(id, entry, receipt)) return
        book.launchFollowup(id, entry, prompt)
    }

    private fun refreshSiblingCustomCards(
        completedId: String,
        connectorId: String?,
        slug: String?,
    ) {
        book.refreshActive { otherId, other ->
            otherId != completedId &&
                when (val otherAction = other.action) {
                    is CustomConnect ->
                        (slug != null && otherAction.slug.equals(slug, ignoreCase = true)) ||
                            (connectorId != null &&
                                other.customConnector
                                    ?.id
                                    .equals(
                                        connectorId,
                                        ignoreCase = true,
                                    ))
                    is CustomReconnect ->
                        (connectorId != null &&
                            otherAction.customConnectorId.equals(
                                connectorId,
                                ignoreCase = true,
                            )) ||
                            (slug != null &&
                                other.customConnector?.slug.equals(slug, ignoreCase = true))
                    is Authorize -> false
                }
        }
        connectorId?.let(onCustomAuthorized)
    }

    private fun pruneInactive(id: String) {
        val raw = entries.value[id] ?: return
        if (panel.value?.entryId == id || book.isBusyOffscreen(id, raw)) return
        val entry = book.reconcile(id, raw)
        val retain =
            entry.followup.isReceipt ||
                entry.followup == FollowupState.Failed ||
                entry.phase == Phase.Applied ||
                entry.phase == Phase.Unavailable
        book.evict(id, retain)
    }
}

internal val ConnectorAction.canDismissConversationPanel: Boolean
    // The request owner still needs to consume the verified result after the readback completes.
    get() = !busy && !reconciling && result != ConnectorResult.Authorized
