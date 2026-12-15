package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.connectors.ConnectorService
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
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/** Each opening has its own identity, even for two links to the same request. */
internal sealed interface ConversationCardOverlay {
    sealed class Review : ConversationCardOverlay

    class Browser(val request: BrowserUserActionRequest) : Review()

    class Form(val request: ElicitationActionRequest) : Review()

    class Banking(val key: BankingCardKey, val request: BankingAccessRequest) : Review()

    class Permissions(val id: String, val request: ConnectorConversationRequest) : Review()

    class Reset(
        val request: ConversationWorkspaceRequest.Reset,
        val account: RecoverySubscriptionsSubscriptionsItem,
    ) : Review()
}

internal data class ConversationOverlayState(
    val active: ConversationCardOverlay? = null,
    val focusReturnTarget: ConversationCardOverlay.Review? = null,
)

/** Shared with authorization because its preparation can finish after another card opens. */
internal class ConversationCardOverlaySlot {
    private val mutable = MutableStateFlow(ConversationOverlayState())
    val state: StateFlow<ConversationOverlayState> = mutable.asStateFlow()
    val active: ConversationCardOverlay?
        get() = mutable.value.active

    fun show(target: ConversationCardOverlay): Boolean {
        while (true) {
            val current = mutable.value
            if (current.active != null) return false
            if (mutable.compareAndSet(current, ConversationOverlayState(active = target))) {
                return true
            }
        }
    }

    fun close(target: ConversationCardOverlay, returnFocus: Boolean = false): Boolean {
        while (true) {
            val current = mutable.value
            if (current.active !== target) return false
            val nextFocus = if (returnFocus) target as? ConversationCardOverlay.Review else null
            if (
                mutable.compareAndSet(
                    current,
                    ConversationOverlayState(focusReturnTarget = nextFocus),
                )
            ) {
                return true
            }
        }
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
    onConnectorChanged: (String, String?) -> Unit = { _, _ -> },
    history: StateFlow<ConversationUiState>? = null,
    clock: Clock = Clock.System,
    permissionInvalidations: Flow<ConnectorPermissionInvalidation> = emptyFlow(),
    onPermissionsChanged: (String) -> Unit = {},
    monotonicClock: TimeSource = TimeSource.Monotonic,
) {
    private val claims = ConnectorCardClaims()
    val overlays = overlayAuthorization.overlays
    val policy =
        ConnectorPolicyApprovalStore(
            service,
            composer,
            onAccepted,
            onSessionFailure,
            scope,
            overlays,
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
            policy::refreshCustomMembers,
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
    val browserSessions: BrowserSessionModel? = null,
    val bankingActions: BankingActionModel? = null,
    val browserUserActions: BrowserUserActionModel? = null,
    val elicitationActions: ElicitationActionModel? = null,
)

/**
 * Single workspace-owned registry for conversation action card stores. Owns one shared
 * [viewModelScope], dispatches [ChatChanges] invalidations centrally, and forwards overlay
 * dismissal and teardown cleanup to its domain stores.
 */
class ConversationActionCards
private constructor(
    changes: Flow<ChatChanges>,
    explicitOverlays: ConversationCardOverlaySlot?,
    build: (CoroutineScope) -> ConversationActionCardStores,
) : ViewModel() {
    private val stores = build(viewModelScope)
    private val overlays =
        explicitOverlays
            ?: stores.connectors?.overlays
            ?: stores.mailDrafts?.overlayAuthorization?.overlays
            ?: ConversationCardOverlaySlot()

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

    val browserSessions: BrowserSessionModel?
        get() = stores.browserSessions

    val bankingActions: BankingActionModel?
        get() = stores.bankingActions

    val browserUserActions: BrowserUserActionModel?
        get() = stores.browserUserActions

    val elicitationActions: ElicitationActionModel?
        get() = stores.elicitationActions

    init {
        viewModelScope.launch { changes.collect(::onChatChanges) }
    }

    internal fun onChatChanges(changes: ChatChanges) {
        remoteDeviceActions?.onChatChanges(changes)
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
                is ConversationCardOverlay.Banking -> bankingActions != null
                is ConversationCardOverlay.Permissions -> connectors != null
                is ConversationCardOverlay.Reset -> codexResets != null
            }
        if (!opened) overlays.close(target)
        return opened
    }

    internal fun closeOverlay(target: ConversationCardOverlay.Review): Boolean =
        overlays.close(target, returnFocus = true)

    internal fun onConversationChanged(id: String?) {
        if (conversationId != null && conversationId != id) dismissOverlays()
        conversationId = id
    }

    internal fun dismissOverlays() {
        connectors?.authorization?.hideAuthorizationForNavigation()
        mailDrafts?.hideReconnect()
        val target = overlays.active ?: return
        when (target) {
            is ConversationCardOverlay.Browser -> browserUserActions?.closeEditor(target.request)
            is ConversationCardOverlay.Form -> elicitationActions?.closeEditor(target.request)
            else -> Unit
        }
        overlays.close(target)
    }

    override fun onCleared() {
        overlays.active?.let(overlays::close)
        browserUserActions?.clear()
        elicitationActions?.clear()
    }

    internal companion object {
        fun workspace(
            owner: WorkspaceSession,
            chats: ChatListModel,
            featureSwitches: WorkspaceFeatureSwitches,
            overlayAuthorization: ConversationConnectorAuthorization?,
            overlays: ConversationCardOverlaySlot =
                overlayAuthorization?.overlays ?: ConversationCardOverlaySlot(),
            onSessionFailure: (ApiFailure) -> Unit,
            onPlanChanged: () -> Unit,
            onConnectorChanged: (String, String?) -> Unit,
            clock: Clock = Clock.System,
        ): ConversationActionCards =
            ConversationActionCards(chats.chatChanges, overlays) { scope ->
                val history = chats.history.uiState
                val mailConnectors = owner.connectors
                ConversationActionCardStores(
                    remoteDeviceActions =
                        owner.remoteDevices?.let { service ->
                            RemoteDeviceActionModel(
                                service,
                                owner,
                                scope,
                                onContinuationAccepted = chats::refreshAfterSend,
                                onSessionFailure = onSessionFailure,
                                clock = clock,
                                history = history,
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
                        owner.conversationActions?.let { service ->
                            BrowserAuthorizationModel(
                                service,
                                owner,
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                                history = history,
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
                                overlayAuthorization = overlayAuthorization,
                                providerMark = {
                                    mailConnectors?.detail(it.connectorSlug)?.entry?.icon
                                },
                            )
                        },
                    browserSessions =
                        owner.browserSessions?.let { service ->
                            BrowserSessionModel(
                                service,
                                onSessionFailure,
                                scope = scope,
                                images = owner.artifacts.images,
                            )
                        },
                    bankingActions =
                        owner.bankingActions?.let { service ->
                            BankingActionModel(
                                service,
                                owner,
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                                clock = clock,
                                history = history,
                            )
                        },
                    browserUserActions =
                        owner.browserUserActions?.let { service ->
                            BrowserUserActionModel(
                                service,
                                owner,
                                chats::refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                                history = history,
                            )
                        },
                    elicitationActions =
                        ElicitationActionModel(
                            owner,
                            featureSwitches,
                            history,
                            chats::refreshAfterSend,
                            onSessionFailure,
                            scope = scope,
                        ),
                )
            }

        fun forTesting(
            changes: Flow<ChatChanges> = emptyFlow(),
            overlays: ConversationCardOverlaySlot? = null,
            build: (CoroutineScope) -> ConversationActionCardStores,
        ): ConversationActionCards = ConversationActionCards(changes, overlays, build)

        fun forTesting(
            stores: ConversationActionCardStores,
            changes: Flow<ChatChanges> = emptyFlow(),
            overlays: ConversationCardOverlaySlot? = null,
        ): ConversationActionCards = ConversationActionCards(changes, overlays) { stores }
    }
}

internal val LocalConversationActionCards =
    staticCompositionLocalOf<ConversationActionCards?> { null }
