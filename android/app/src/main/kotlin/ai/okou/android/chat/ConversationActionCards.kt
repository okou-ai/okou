package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorService
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.settings.ModelAccountSubscription
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Structural identity for a failure recovery reset confirmation dialog. */
internal data class RecoveryResetKey(
    val target: ComposerTarget,
    val failureId: String,
    val accountId: String,
)

/** Each opening has its own identity, even for two links to the same request. */
internal sealed interface ConversationCardOverlay {
    sealed class Review : ConversationCardOverlay

    class Browser(val request: BrowserUserActionRequest) : Review()

    class Form(val request: ElicitationActionRequest) : Review()

    class Options(val request: OptionsActionRequest) : Review()

    class Banking(val key: BankingCardKey, val request: BankingAccessRequest) : Review()

    class Permissions(val id: String, val request: ConnectorConversationRequest) : Review()

    class RemoteBatch(val request: RemoteDeviceRequest) : Review()

    class Reset(
        val request: ConversationWorkspaceRequest.Reset,
        val account: ModelAccountSubscription,
    ) : Review()

    class RecoveryReset(
        val key: Any,
        val target: ComposerTarget? = null,
        val selection: RecoverySelection? = null,
        val failureId: String? = null,
        val accountId: String? = null,
        val accountLabel: String? = null,
    ) : Review()

    class MailReview(
        val review: MailReviewLink,
        val link: ConversationLink? = null,
        val source: ConversationLinkSource? = null,
        val threadId: String? = null,
        val awaitBatchSwitch: Boolean = false,
    ) : ConversationCardOverlay
}

internal data class ConversationOverlayState(
    val active: ConversationCardOverlay? = null,
    val focusReturnTarget: ConversationCardOverlay? = null,
    val suspendedMailReview: ConversationCardOverlay.MailReview? = null,
    val mailBatchSwitchPending: Boolean = false,
) {
    val activeMailReview: ConversationCardOverlay.MailReview?
        get() = (active as? ConversationCardOverlay.MailReview) ?: suspendedMailReview
}

/** Shared with authorization because its preparation can finish after another card opens. */
internal class ConversationCardOverlaySlot {
    private val mutable = MutableStateFlow(ConversationOverlayState())
    val state: StateFlow<ConversationOverlayState> = mutable.asStateFlow()
    val active: ConversationCardOverlay?
        get() = mutable.value.active

    fun isMailReviewActive(target: ConversationCardOverlay.MailReview): Boolean {
        val current = mutable.value
        return current.active === target || current.suspendedMailReview === target
    }

    fun show(target: ConversationCardOverlay): Boolean {
        while (true) {
            val current = mutable.value
            val next =
                when {
                    current.active == null ->
                        ConversationOverlayState(
                            active = target,
                            mailBatchSwitchPending =
                                (target as? ConversationCardOverlay.MailReview)?.awaitBatchSwitch ==
                                    true,
                        )
                    current.active is ConversationCardOverlay.MailReview &&
                        target === ConversationAuthorizationOwner.MailDraft ->
                        ConversationOverlayState(
                            active = target,
                            suspendedMailReview = current.active,
                            mailBatchSwitchPending = current.mailBatchSwitchPending,
                        )
                    else -> return false
                }
            if (mutable.compareAndSet(current, next)) return true
        }
    }

    fun clearMailBatchSwitchPending(target: ConversationCardOverlay.MailReview) {
        mutable.update { current ->
            if (
                current.mailBatchSwitchPending &&
                    (current.active === target || current.suspendedMailReview === target)
            ) {
                current.copy(mailBatchSwitchPending = false)
            } else {
                current
            }
        }
    }

    fun close(target: ConversationCardOverlay, returnFocus: Boolean = false): Boolean {
        while (true) {
            val current = mutable.value
            val next =
                when {
                    current.active === target -> {
                        val restored =
                            if (target === ConversationAuthorizationOwner.MailDraft) {
                                current.suspendedMailReview
                            } else {
                                null
                            }
                        ConversationOverlayState(
                            active = restored,
                            focusReturnTarget = if (returnFocus) target else null,
                            mailBatchSwitchPending =
                                if (restored != null) current.mailBatchSwitchPending else false,
                        )
                    }
                    current.suspendedMailReview === target ->
                        current.copy(suspendedMailReview = null, mailBatchSwitchPending = false)
                    else -> return false
                }
            if (mutable.compareAndSet(current, next)) return true
        }
    }

    fun clear() {
        mutable.update { ConversationOverlayState() }
    }
}

internal class ConnectorCardClaims {
    private val claimed = mutableMapOf<String, ConnectorConversationRequest>()

    @Synchronized
    fun claim(id: String, request: ConnectorConversationRequest): Boolean {
        val existing = claimed[id]
        if (existing != null) return existing == request
        claimed[id] = request
        return true
    }

    @Synchronized
    fun release(id: String, request: ConnectorConversationRequest) {
        if (claimed[id] == request) claimed.remove(id)
    }
}

internal class ConnectorCardStores(
    service: ConnectorService,
    composer: ChatComposerService,
    overlayAuthorization: ConversationConnectorAuthorization,
    onAccepted: (String) -> Unit,
    onSessionFailure: (ApiFailure) -> Unit,
    scope: CoroutineScope,
    onConnectorChanged: (ConnectorTarget, String?) -> Unit = { _, _ -> },
    history: StateFlow<ConversationUiState>? = null,
    clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    monotonicClock: TimeSource = TimeSource.Monotonic,
) {
    private val claims = ConnectorCardClaims()
    val policy =
        ConnectorPolicyApprovalStore(
            service,
            composer,
            onAccepted,
            onSessionFailure,
            scope,
            overlayAuthorization.overlays,
            onConnectorChanged,
            history,
            clock,
            permissionInvalidations,
            onPermissionsChanged,
            claims,
        )
    val authorization =
        ConnectorAuthorizationCardStore(
            service,
            composer,
            overlayAuthorization,
            onAccepted,
            onSessionFailure,
            scope,
            onCustomAuthorized = { connectorId ->
                policy.refreshCustomMembers(connectorId)
                onConnectorChanged(ConnectorTarget.Custom(connectorId), null)
            },
            history,
            monotonicClock,
            claims,
        )
}

internal data class ConversationActionCardStores(
    val remoteDeviceActions: RemoteDeviceActionModel? = null,
    val connectors: ConnectorCardStores? = null,
    val browserAuthorizations: BrowserAuthorizationModel? = null,
    val codexResets: CodexResetModel? = null,
    val conversationHandoffs: ConversationHandoffModel? = null,
    val mailDrafts: MailDraftModel? = null,
    val mailReconnectAuthorization: ConnectorModel? = null,
    val browserSessions: BrowserSessionModel? = null,
    val bankingActions: BankingActionModel? = null,
    val browserUserActions: BrowserUserActionModel? = null,
    val elicitationActions: ElicitationActionModel? = null,
    val optionsActions: OptionsActionModel? = null,
    val recovery: AssistantRecoveryModel? = null,
    val composer: ChatComposerModel? = null,
    val chats: ChatListModel? = null,
)

/**
 * Single workspace-owned registry for conversation action card stores. Owns one shared
 * [viewModelScope], dispatches [ChatChanges] invalidations centrally, and forwards overlay
 * dismissal and teardown cleanup to its domain stores.
 */
class ConversationActionCards
private constructor(
    changes: Flow<ChatChanges>,
    private val overlays: ConversationCardOverlaySlot,
    build: (CoroutineScope) -> ConversationActionCardStores,
) : ViewModel() {
    private val stores = build(viewModelScope)

    val remoteDeviceActions: RemoteDeviceActionModel?
        get() = stores.remoteDeviceActions

    internal val connectors: ConnectorCardStores?
        get() = stores.connectors

    val browserAuthorizations: BrowserAuthorizationModel?
        get() = stores.browserAuthorizations

    val codexResets: CodexResetModel?
        get() = stores.codexResets

    val conversationHandoffs: ConversationHandoffModel?
        get() = stores.conversationHandoffs

    val mailDrafts: MailDraftModel?
        get() = stores.mailDrafts

    internal val mailReconnectAuthorization: ConnectorModel?
        get() = stores.mailReconnectAuthorization

    val browserSessions: BrowserSessionModel?
        get() = stores.browserSessions

    val bankingActions: BankingActionModel?
        get() = stores.bankingActions

    val browserUserActions: BrowserUserActionModel?
        get() = stores.browserUserActions

    val elicitationActions: ElicitationActionModel?
        get() = stores.elicitationActions

    val optionsActions: OptionsActionModel?
        get() = stores.optionsActions

    internal val recovery: AssistantRecoveryModel?
        get() = stores.recovery

    internal val composer: ChatComposerModel?
        get() = stores.composer

    internal val chats: ChatListModel?
        get() = stores.chats

    private val validatedOverlay = MutableStateFlow<ConversationCardOverlay.Review?>(null)

    init {
        viewModelScope.launch { changes.collect(::onChatChanges) }
        viewModelScope.launch {
            combine(
                    overlays.state.map { it.active as? ConversationCardOverlay.Review },
                    validatedOverlay,
                ) { active, validated ->
                    active?.takeIf { it === validated }
                }
                .distinctUntilChanged { old, new -> old === new }
                .collectLatest { target ->
                    if (target != null) observeOverlayValidity(target)
                }
        }
    }

    private suspend fun observeOverlayValidity(target: ConversationCardOverlay.Review) {
        when (target) {
            is ConversationCardOverlay.Browser -> {
                val model = browserUserActions ?: return
                model.observe(target.request).first { it?.editor == null }
                closeOverlay(target)
            }
            is ConversationCardOverlay.Form -> {
                val model = elicitationActions ?: return
                model.observe(target.request).first { it.editor == null }
                model.closeEditor(target.request)
                closeOverlay(target)
            }
            is ConversationCardOverlay.Options -> {
                val model = optionsActions ?: return
                if (target.request.payload.options.size <= 1) {
                    closeOverlay(target)
                    return
                }
                model.observe(target.request).first { it.controlsDisabled }
                closeOverlay(target)
            }
            is ConversationCardOverlay.Banking -> {
                val model = bankingActions ?: return
                model.observe(target.key, target.request).first {
                    it.workspace.disabled || it.workspace.editor == null
                }
                model.closeEditor(target.key)
                closeOverlay(target)
            }
            is ConversationCardOverlay.Permissions -> {
                val model = connectors?.policy ?: return
                if (target.request.action !is ConnectorConversationAction.Permissions) {
                    closeOverlay(target)
                    return
                }
                var seenEntry = model.currentEntry(target.id) != null
                model.observeEntry(target.id).first { entry ->
                    if (entry != null) seenEntry = true
                    (entry == null && seenEntry) ||
                        (entry != null && !entry.isValidPermissionOverlay(target.request))
                }
                closeOverlay(target)
            }
            is ConversationCardOverlay.RemoteBatch -> {
                val model = remoteDeviceActions ?: return
                if (target.request.batch == null) {
                    closeOverlay(target)
                    return
                }
                model.observe(target.request).first { state ->
                    !state.isValidRemoteBatchOverlay(target.request)
                }
                closeOverlay(target)
            }
            is ConversationCardOverlay.Reset -> {
                val model = codexResets ?: return
                model.observe(target.request).first {
                    it.phase == CodexResetModel.Phase.Unavailable
                }
                closeOverlay(target)
            }
            is ConversationCardOverlay.RecoveryReset -> {
                val recovery = recovery ?: return
                val composer = composer ?: return
                val composerTarget = target.target ?: return
                val selection = target.selection ?: return
                val accountId = target.accountId ?: return
                combine(recovery.uiState, composer.uiState) { read, input ->
                        recoveryResetEligible(read, input, composerTarget, selection, accountId)
                    }
                    .first { !it }
                closeOverlay(target)
            }
        }
    }

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.remoteDevices) {
            remoteDeviceActions?.onDirectoryInvalidated()
        }
        connectors?.authorization?.onChatChanges(changes)
        connectors?.policy?.onChatChanges(changes)
        browserAuthorizations?.onChatChanges(changes)
        codexResets?.onChatChanges(changes)
        conversationHandoffs?.onChatChanges(changes)
        mailDrafts?.onChatChanges(changes)
        browserSessions?.onChatChanges(changes)
        bankingActions?.onChatChanges(changes)
        browserUserActions?.onChatChanges(changes)
        elicitationActions?.onChatChanges(changes)
        optionsActions?.onChatChanges(changes)
        recovery?.onChatChanges(changes)
    }

    internal val overlayState: StateFlow<ConversationOverlayState> = overlays.state
    internal val activeOverlay: ConversationCardOverlay?
        get() = overlays.active

    private var conversationId: String? = null

    internal fun showOverlay(target: ConversationCardOverlay.Review): Boolean {
        if (!overlays.show(target)) return false
        val opened =
            when (target) {
                is ConversationCardOverlay.Browser ->
                    browserUserActions?.open(target.request) == true
                is ConversationCardOverlay.Form -> elicitationActions?.open(target.request) == true
                is ConversationCardOverlay.Options ->
                    optionsActions?.let { model ->
                        target.request.payload.options.size > 1 &&
                            !model.currentCard(target.request).controlsDisabled
                    } == true
                is ConversationCardOverlay.Banking ->
                    bankingActions?.openEditor(target.key, target.request) == true
                is ConversationCardOverlay.Permissions -> connectors != null
                is ConversationCardOverlay.RemoteBatch ->
                    remoteDeviceActions != null && target.request.batch != null
                is ConversationCardOverlay.Reset -> codexResets != null
                is ConversationCardOverlay.RecoveryReset ->
                    if (target.target == null) true
                    else {
                        val recovery = recovery
                        val composer = composer
                        val selection = target.selection
                        val accountId = target.accountId
                        recovery != null &&
                            composer != null &&
                            selection != null &&
                            accountId != null &&
                            recoveryResetEligible(
                                recovery.uiState.value,
                                composer.uiState.value,
                                target.target,
                                selection,
                                accountId,
                            )
                    }
            }
        if (!opened) {
            overlays.close(target)
            return false
        }
        validatedOverlay.update { target }
        return true
    }

    internal fun closeOverlay(target: ConversationCardOverlay.Review): Boolean {
        validatedOverlay.update { if (it === target) null else it }
        val closed = overlays.close(target, returnFocus = true)
        if (closed) {
            when (target) {
                is ConversationCardOverlay.Permissions ->
                    connectors?.policy?.clearChosenDuration(target.id)
                is ConversationCardOverlay.RemoteBatch ->
                    remoteDeviceActions?.clearChosenDuration(target.request)
                else -> Unit
            }
        }
        return closed
    }

    internal fun showMailReview(target: ConversationCardOverlay.MailReview): Boolean =
        overlays.show(target)

    internal fun clearMailBatchSwitchPending(target: ConversationCardOverlay.MailReview) {
        overlays.clearMailBatchSwitchPending(target)
    }

    internal fun closeMailReview(
        target: ConversationCardOverlay.MailReview,
        returnFocus: Boolean = false,
    ): Boolean {
        val closed = overlays.close(target, returnFocus = returnFocus)
        if (closed) {
            when (val review = target.review) {
                is MailReviewLink.Single -> mailDrafts?.closeDraftReview(review.id)
                is MailReviewLink.Batch -> mailDrafts?.closeBatchReview(review.id)
            }
        }
        return closed
    }

    internal fun isMailReviewActive(target: ConversationCardOverlay.MailReview): Boolean =
        overlays.isMailReviewActive(target)

    internal fun onConversationChanged(id: String?) {
        if (conversationId != null && conversationId != id) dismissOverlays()
        conversationId = id
    }

    internal fun onConnectorAuthorizationReturn(attemptId: String): Boolean {
        val authorization = connectors?.authorization ?: return false
        val builtin = authorization.authorization.onNativeAuthorizationReturn(attemptId)
        val custom = authorization.customAuthorization.onNativeAuthorizationReturn(attemptId)
        return builtin || custom
    }

    internal fun dismissOverlays() {
        connectors?.authorization?.hideAuthorizationForNavigation()
        mailDrafts?.hideReconnect()
        when (val review = overlays.state.value.activeMailReview?.review) {
            is MailReviewLink.Single -> mailDrafts?.closeDraftReview(review.id)
            is MailReviewLink.Batch -> mailDrafts?.closeBatchReview(review.id)
            null -> Unit
        }
        mailDrafts?.closeAllDraftReviews()
        when (val target = overlays.active) {
            is ConversationCardOverlay.Browser -> browserUserActions?.closeEditor(target.request)
            is ConversationCardOverlay.Form -> elicitationActions?.closeEditor(target.request)
            is ConversationCardOverlay.Banking -> bankingActions?.closeEditor(target.key)
            is ConversationCardOverlay.Permissions ->
                connectors?.policy?.clearChosenDuration(target.id)
            is ConversationCardOverlay.RemoteBatch ->
                remoteDeviceActions?.clearChosenDuration(target.request)
            else -> Unit
        }
        validatedOverlay.update { null }
        overlays.clear()
    }

    override fun onCleared() {
        validatedOverlay.update { null }
        overlays.clear()
        bankingActions?.closeEditor()
        browserUserActions?.clear()
        elicitationActions?.clear()
        optionsActions?.clear()
    }

    internal companion object {
        fun workspace(
            owner: WorkspaceSession,
            chats: ChatListModel,
            featureSwitches: WorkspaceFeatureSwitches,
            connectorAuthorization: ConnectorModel?,
            onSessionFailure: (ApiFailure) -> Unit,
            onPlanChanged: () -> Unit,
            onConnectorChanged: (ConnectorTarget, String?) -> Unit,
            onRemoteDeviceChanged: () -> Unit = {},
            recovery: AssistantRecoveryModel? = null,
            composer: ChatComposerModel? = null,
            clock: Clock = Clock.System,
        ): ConversationActionCards {
            val overlays = ConversationCardOverlaySlot()
            val overlayAuthorization = connectorAuthorization?.let {
                ConversationConnectorAuthorization(it, overlays)
            }
            return ConversationActionCards(chats.chatChanges, overlays) { scope ->
                val history = chats.history.uiState
                val mailConnectors = owner.connectors
                ConversationActionCardStores(
                    remoteDeviceActions =
                        owner.remoteDevices?.let { service ->
                            RemoteDeviceActionModel(
                                service,
                                ChatActionContinuation(owner, history),
                                scope,
                                onContinuationAccepted = chats::refreshAfterSend,
                                onSessionFailure = onSessionFailure,
                                batchEnabled = { "remoteBatchApproval" in featureSwitches.read() },
                                clock = clock,
                                onDirectoryChanged = onRemoteDeviceChanged,
                            )
                        },
                    connectors =
                        owner.connectors?.let { service ->
                            ConnectorCardStores(
                                service,
                                owner,
                                checkNotNull(overlayAuthorization),
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                                history = history,
                                permissionInvalidations = chats.connectorPermissionInvalidations,
                                onPermissionsChanged = { cardId ->
                                    chats.notifyConnectorPermissionsChanged(
                                        ConnectorPermissionInvalidation.CardApplied(cardId),
                                    )
                                },
                                onConnectorChanged = onConnectorChanged,
                            )
                        },
                    browserAuthorizations =
                        owner.browserAuthorizations?.let { service ->
                            BrowserAuthorizationModel(
                                service,
                                ChatActionContinuation(owner, history),
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                            )
                        },
                    codexResets =
                        owner.conversationActions?.let { service ->
                            CodexResetModel(service, onSessionFailure, scope = scope)
                        },
                    conversationHandoffs =
                        owner.conversationActions?.let { service ->
                            ConversationHandoffModel(
                                service::handoff,
                                owner,
                                chats::refreshAfterSend,
                                onSessionFailure,
                                onPlanChanged = onPlanChanged,
                                scope = scope,
                                history = history,
                            )
                        },
                    mailDrafts =
                        owner.mailDrafts?.let { service ->
                            MailDraftModel(
                                service,
                                featureSwitches = featureSwitches,
                                onSessionFailure = onSessionFailure,
                                scope = scope,
                                reconnectHost =
                                    overlayAuthorization?.let(::ConversationMailReconnectHost),
                                providerMark = {
                                    mailConnectors
                                        ?.detail(it.connectorSlug)
                                        ?.entry
                                        ?.icon
                                        ?.let(::ConnectorMailProviderMark)
                                },
                            )
                        },
                    mailReconnectAuthorization = owner.mailDrafts?.let { connectorAuthorization },
                    browserSessions =
                        owner.browserSessions?.let { service ->
                            BrowserSessionModel(
                                service,
                                onSessionFailure,
                                scope = scope,
                                images = owner.artifacts.images,
                                allowLoopbackCleartext = BuildConfig.DEBUG,
                            )
                        },
                    bankingActions =
                        owner.bankingActions?.let { service ->
                            BankingActionModel(
                                service,
                                ChatActionContinuation(owner, history),
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                                clock = clock,
                                allowLoopbackCleartext = BuildConfig.DEBUG,
                            )
                        },
                    browserUserActions =
                        owner.browserUserActions?.let { service ->
                            BrowserUserActionModel(
                                service,
                                ChatActionContinuation(owner, history),
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                            )
                        },
                    elicitationActions =
                        ElicitationActionModel(
                            owner,
                            history,
                            chats::refreshAfterSend,
                            onSessionFailure,
                            scope = scope,
                            memberConfirmations = owner.memberConfirmations,
                        ),
                    optionsActions =
                        OptionsActionModel(
                            owner,
                            history,
                            chats::refreshAfterSend,
                            onSessionFailure,
                            scope = scope,
                        ),
                    recovery = recovery,
                    composer = composer,
                    chats = chats,
                )
            }
        }

        fun forTesting(
            changes: Flow<ChatChanges> = emptyFlow(),
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
            build: (CoroutineScope) -> ConversationActionCardStores,
        ): ConversationActionCards = ConversationActionCards(changes, overlays, build)

        fun forTesting(
            stores: ConversationActionCardStores,
            changes: Flow<ChatChanges> = emptyFlow(),
            overlays: ConversationCardOverlaySlot = ConversationCardOverlaySlot(),
        ): ConversationActionCards = ConversationActionCards(changes, overlays) { stores }
    }
}

internal val LocalConversationActionCards =
    staticCompositionLocalOf<ConversationActionCards?> { null }

internal fun ConnectorPolicyApprovalStore.Entry.isValidPermissionOverlay(
    targetRequest: ConnectorConversationRequest,
): Boolean =
    request == targetRequest &&
        followup == FollowupState.Idle &&
        phase != ConnectorCardPhase.Applied &&
        phase != ConnectorCardPhase.Unavailable &&
        (phase != ConnectorCardPhase.ReadFailed || review != null)
