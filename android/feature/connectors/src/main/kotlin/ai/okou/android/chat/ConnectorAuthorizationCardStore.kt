package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.chat.ConnectorCardBook.ReadPurpose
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
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.connectors.CustomConnectorAccountReview
import ai.okou.android.connectors.CustomConnectorAuthorization
import ai.okou.android.connectors.CustomConnectorDefinition
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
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
            onAccessLost = { id, entry, phase ->
                onCardAccessLost(id, entry.action)
                entry.copy(phase = phase, review = null, verifiedConnectionId = null)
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
        // Custom changes can use the other identifier even after the review was discarded.
        internal val alternateChangeKey: String? = null,
    ) : ConnectorCardEntry {
        val action = request.action as Authorization
        val account
            get() = (review as? Review.Builtin)?.account

        val customConnector
            get() = (review as? Review.Custom)?.connector

        internal val customTarget
            get() = customConnector?.let { CustomTarget(it.id, it.slug, it.integrationManaged) }

        val customAccount
            get() = (review as? Review.Custom)?.account

        internal val connected
            get() =
                when (review) {
                    is Review.Builtin -> review.account?.connected == true
                    is Review.Custom -> review.connected
                    null -> false
                }

        internal val hasConnectedDefault
            get() =
                connected &&
                    (action is CustomConnect || action is Authorize && action.connectionId == null)

        internal val accountId
            get() =
                account?.id
                    ?: customAccount?.id
                    ?: customConnector?.managedStatus?.connectedAccountId
    }

    data class CardState(
        val entry: Entry? = null,
        val canOpenAuthorization: Boolean = true,
        val reuseAccount: Boolean = false,
    )

    internal data class CustomTarget(
        val id: String,
        val slug: String,
        val integrationManaged: Boolean,
    )

    // Verification can outlive access to the card. Keep the target without the review.
    @ConsistentCopyVisibility
    data class AuthorizationPanel
    internal constructor(
        val entryId: String,
        val builtinSlug: String?,
        val connectionId: String?,
        internal val customTarget: CustomTarget?,
        val presented: Boolean = true,
        // Navigation copies keep the same attempt. A new card read cannot restore its authority.
        private val revoked: MutableState<Boolean> = mutableStateOf(false),
    ) {
        internal val accessLost: State<Boolean>
            get() = revoked

        internal fun revoke() {
            revoked.value = true
        }

        val custom
            get() = customTarget != null

        fun canReopen(id: String): Boolean = !revoked.value && !presented && entryId == id
    }

    val entries = book.entries
    private val panel = MutableStateFlow<AuthorizationPanel?>(null)
    val authorizing = panel.asStateFlow()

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
        if (entry?.phase == Phase.Unavailable) return CardState(entry, canOpenAuthorization = false)
        val available =
            (owner == null || owner == ConversationAuthorizationOwner.ConnectorCard) &&
                panel?.canReopen(id) != false
        return CardState(
            entry = entry,
            canOpenAuthorization = available,
            // A refreshed default can look healthy before this card's own verification finishes.
            reuseAccount = entry?.hasConnectedDefault == true && panel?.entryId != id,
        )
    }

    init {
        scope.launch {
            authorization.uiState.collect { snapshot ->
                if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard)) {
                    return@collect
                }
                val panel = panel.value?.takeIf { !it.custom } ?: return@collect
                val verified = snapshot.action
                val connectionId = verified?.target?.connectionId
                if (
                    connectionId != null &&
                        verified.result == ConnectorResult.Authorized &&
                        verified.target.slug == panel.builtinSlug &&
                        (panel.connectionId == null || connectionId == panel.connectionId)
                ) {
                    finishAuthorization(connectionId)
                } else {
                    dismissInactiveAuthorization(panel)
                }
            }
        }
        scope.launch {
            customAuthorization.state.collect { snapshot ->
                if (!overlayAuthorization.isOwnedBy(ConversationAuthorizationOwner.ConnectorCard)) {
                    return@collect
                }
                val panel = panel.value ?: return@collect
                val target = panel.customTarget ?: return@collect
                val connectionId = snapshot?.authorizedConnectionId
                if (
                    connectionId != null &&
                        (panel.connectionId == null ||
                            connectionId.equals(panel.connectionId, ignoreCase = true))
                ) {
                    finishAuthorization(connectionId)
                    refreshSiblingCustomCards(panel.entryId, target)
                } else {
                    dismissInactiveAuthorization(panel)
                }
            }
        }
    }

    fun activate(id: String, request: ConnectorConversationRequest) {
        if (!book.cards.activate(id)) return
        prepare(id, request)
    }

    fun deactivate(id: String) = book.deactivate(id)

    fun onChatChanges(changes: ChatChanges) {
        if (!changes.resync && !changes.connectorAccountAccess && changes.connectorSlugs.isEmpty())
            return
        book.refreshActive { _, entry ->
            changes.resync ||
                entry.alternateChangeKey?.let { it in changes.connectorSlugs } == true ||
                when (val action = entry.action) {
                    is Authorize -> action.slug in changes.connectorSlugs
                    is CustomConnect ->
                        changes.connectorAccountAccess || action.slug in changes.connectorSlugs
                    is CustomReconnect ->
                        changes.connectorAccountAccess ||
                            "custom:${action.customConnectorId}" in changes.connectorSlugs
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
        if (entry.phase == Phase.Applied && entry.followup != FollowupState.Failed) return
        book.launchRead(id, entry) {
            val latest = it.readTarget(id)
            if (it.followup == FollowupState.Failed) it.resolveContinuation(latest, it.customTarget)
            else latest
        }
    }

    private suspend fun Entry.readTarget(id: String): Entry =
        when (val target = action) {
            is Authorize -> {
                val detail = service.detail(target.slug)
                val account = service.connection(target.slug, target.connectionId)
                val review = Review.Builtin(detail.entry.name, detail.entry.icon, account)
                val canContinue = target.connectionId == null && account?.connected == true
                val canAuthorize =
                    detail.methods.any {
                        account == null || it.id == account.authMethod
                    }
                Entry(
                    request,
                    phase = if (canContinue || canAuthorize) Phase.Ready else Phase.Unavailable,
                    review = review,
                )
            }
            is CustomAuthorization -> {
                val review = readCustom(target)
                if (review == null) book.accessLost(id, this)
                else
                    Entry(
                        request,
                        phase = Phase.Ready,
                        review = review,
                        alternateChangeKey =
                            when (target) {
                                is CustomConnect ->
                                    "custom:${review.connector.id.lowercase(Locale.ROOT)}"
                                is CustomReconnect -> review.connector.slug
                            },
                    )
            }
        }

    private fun Entry.resolveContinuation(latest: Entry, target: CustomTarget?): Entry =
        if (latest.phase == Phase.Ready && latest.connected && matchesTarget(latest, target)) {
            latest.copy(
                phase = Phase.Applied,
                followup = followup,
                verifiedConnectionId = verifiedConnectionId,
            )
        } else {
            latest
        }

    private fun Entry.matchesTarget(latest: Entry, original: CustomTarget?): Boolean {
        if (action is CustomAuthorization) {
            val current = latest.customConnector ?: return false
            if (
                original == null ||
                    !original.id.equals(current.id, ignoreCase = true) ||
                    original.integrationManaged != current.integrationManaged
            )
                return false
            if (current.integrationManaged && latest.accountId == null) return true
        }
        val actual = latest.accountId ?: return false
        return actual.equals(
            verifiedConnectionId ?: accountId,
            ignoreCase = action is CustomAuthorization,
        )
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

    // A hidden panel can close between rendering Connect and handling its click.
    // The same account may now offer Continue, which requires a separate user action.
    private fun readyEntry(id: String, reviewed: Entry?, reuseAccount: Boolean): Entry? {
        val card = currentCard(id)
        val entry = card.entry ?: return null
        if (
            card.reuseAccount != reuseAccount ||
                entry != reviewed ||
                entry.phase != Phase.Ready ||
                entry.followup != FollowupState.Idle
        ) {
            return null
        }
        return entry
    }

    fun continueWithAccount(id: String, reviewed: Entry?) {
        val entry = readyEntry(id, reviewed, reuseAccount = true) ?: return
        if (entry.request.prompt != null)
            checkAndContinue(id, entry.customTarget, entry.verifiedConnectionId)
    }

    fun openAuthorization(id: String, reviewed: Entry?): Boolean {
        val entry = readyEntry(id, reviewed, reuseAccount = false) ?: return false
        if (book.publishRecorded(id, entry)) return false
        panel.value?.let {
            return reopenExistingPanel(id, it)
        }
        val owner = ConversationAuthorizationOwner.ConnectorCard
        val opening =
            when (val action = entry.action) {
                is Authorize -> {
                    if (!overlayAuthorization.tryAcquire(owner, action.slug)) return false
                    AuthorizationPanel(id, action.slug, entry.account?.id, customTarget = null)
                }
                is CustomAuthorization -> {
                    val connector = entry.customConnector ?: return false
                    if (
                        !overlayAuthorization.tryAcquireCustom(
                            owner,
                            customAuthorization::canDismiss,
                        )
                    ) {
                        return false
                    }
                    val connectionId =
                        when (action) {
                            is CustomConnect -> entry.customAccount?.id
                            is CustomReconnect -> action.connectionId
                        }
                    customAuthorization.open(connector, entry.customAccount, connectionId)
                    AuthorizationPanel(id, builtinSlug = null, connectionId, entry.customTarget)
                }
            }
        panel.value = opening
        return true
    }

    fun retryFollowup(id: String) {
        val entry = entries.value[id]?.takeIf { it.canRetryFollowup } ?: return
        checkAndContinue(id, entry.customTarget, entry.verifiedConnectionId)
    }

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
        finishAuthorization(returnFocus = returnFocus)
    }

    private fun onCardAccessLost(id: String, action: Authorization) {
        val active = panel.value
        if (active?.entryId == id) {
            active.revoke()
            dismissInactiveAuthorization(active)
        } else if (action is Authorize) {
            // The form may have closed before the card read returned.
            authorization.forgetInactiveService(ConnectorTarget.Builtin(action.slug))
        }
    }

    private fun dismissInactiveAuthorization(active: AuthorizationPanel) {
        if (active.presented && (!active.accessLost.value || active.hasPendingVerification()))
            return
        closeAuthorization(returnFocus = false)
    }

    // A handoff can still be awaiting a result even when the user may dismiss it.
    private fun AuthorizationPanel.hasPendingVerification(): Boolean =
        if (custom) customAuthorization.state.value?.awaitingBrowserReceipt == true
        else authorization.uiState.value.action?.pendingVerification != null

    private fun finishAuthorization(
        verifiedConnectionId: String? = null,
        returnFocus: Boolean = false,
    ) {
        val active = panel.value ?: return
        val id = active.entryId
        panel.value = null
        customAuthorization.clear()
        overlayAuthorization.release(
            ConversationAuthorizationOwner.ConnectorCard,
            returnFocus = returnFocus,
        )
        val entry = entries.value[id] ?: return
        when {
            active.accessLost.value -> {
                // Deselecting a built-in caches its details. Only a verified result needs a
                // new read here, and continuing still requires a fresh user decision.
                active.builtinSlug?.let {
                    authorization.forgetInactiveService(ConnectorTarget.Builtin(it))
                }
                if (verifiedConnectionId != null && book.cards.isVisible(id))
                    prepare(id, entry.request)
            }
            entry.phase == Phase.Unavailable -> {
                if (book.cards.isVisible(id)) prepare(id, entry.request)
            }
            verifiedConnectionId != null ->
                checkAndContinue(id, active.customTarget, verifiedConnectionId)
            // Recheck any default seen while the panel was verifying another account or failed.
            book.cards.isVisible(id) &&
                (entry.hasConnectedDefault || entry.phase == Phase.Reading) ->
                prepare(id, entry.request)
        }
        pruneInactive(id)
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

    private fun checkAndContinue(id: String, target: CustomTarget?, verifiedConnectionId: String?) {
        // Only a read started after the decision can confirm the target. Keep the displayed
        // account until it finishes, but compare against the account the user actually chose.
        book.cancelRead(id)
        val current = entries.value[id] ?: return
        val entry = current.copy(verifiedConnectionId = verifiedConnectionId)
        if (book.publishRecorded(id, entry)) return
        val purpose = if (entry.canRetryFollowup) ReadPurpose.Retry else ReadPurpose.Confirm
        book.launchRead(id, entry, purpose) { it.resolveContinuation(it.readTarget(id), target) }
    }

    private fun refreshSiblingCustomCards(completedId: String, target: CustomTarget) {
        book.refreshActive { otherId, other ->
            otherId != completedId &&
                when (val otherAction = other.action) {
                    is CustomConnect ->
                        otherAction.slug.equals(target.slug, ignoreCase = true) ||
                            other.customConnector?.id.equals(target.id, ignoreCase = true)
                    is CustomReconnect ->
                        otherAction.customConnectorId.equals(target.id, ignoreCase = true) ||
                            other.customConnector?.slug.equals(target.slug, ignoreCase = true)
                    is Authorize -> false
                }
        }
        onCustomAuthorized(target.id)
    }

    private fun pruneInactive(id: String) {
        val raw = entries.value[id] ?: return
        if (panel.value?.entryId == id || book.isBusyOffscreen(id, raw)) return
        val entry = book.put(id, raw)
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
