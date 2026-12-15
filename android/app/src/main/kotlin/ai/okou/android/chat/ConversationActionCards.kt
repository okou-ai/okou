package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.RecoverySubscriptionsSubscriptionsItem
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceSession
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch

/** Each opening has its own identity, even for two links to the same request. */
internal sealed interface ConversationCardOverlay {
    sealed class Review : ConversationCardOverlay {
        var returnFocus = false
            internal set
    }

    class Browser(val request: BrowserUserActionRequest) : Review()

    class Form(val request: ElicitationActionRequest) : Review()

    class Banking(val key: BankingCardKey, val request: BankingAccessRequest) : Review()

    class Permissions(val id: String, val request: ConnectorConversationRequest) : Review()

    class Reset(
        val request: ConversationWorkspaceRequest.Reset,
        val account: RecoverySubscriptionsSubscriptionsItem,
    ) : Review()
}

/** Shared with authorization because its preparation can finish after another card opens. */
internal class ConversationCardOverlaySlot {
    private val mutable = MutableStateFlow<ConversationCardOverlay?>(null)
    val active = mutable.asStateFlow()

    fun show(target: ConversationCardOverlay) = mutable.compareAndSet(null, target)

    fun close(target: ConversationCardOverlay) = mutable.compareAndSet(target, null)
}

internal data class ConversationActionCardStores(
    val remoteDeviceActions: RemoteDeviceActionModel? = null,
    val connectorConversation: ConnectorConversationModel? = null,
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
    build: (CoroutineScope) -> ConversationActionCardStores,
) : ViewModel() {
    private val stores = build(viewModelScope)

    val remoteDeviceActions: RemoteDeviceActionModel?
        get() = stores.remoteDeviceActions

    val connectorConversation: ConnectorConversationModel?
        get() = stores.connectorConversation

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
        connectorConversation?.onChatChanges(changes)
        browserAuthorizations?.onChatChanges(changes)
        codexResets?.onChatChanges(changes)
        conversationHandoffs?.onChatChanges(changes)
        mailDrafts?.onChatChanges(changes)
        browserSessions?.onChatChanges(changes)
        bankingActions?.onChatChanges(changes)
        browserUserActions?.onChatChanges(changes)
        elicitationActions?.onChatChanges(changes)
    }

    private val overlays =
        connectorConversation?.overlayAuthorization?.overlays
            ?: mailDrafts?.overlayAuthorization?.overlays
            ?: ConversationCardOverlaySlot()
    internal val overlay = overlays.active
    private var conversationId: String? = null

    internal fun showOverlay(target: ConversationCardOverlay.Review): Boolean {
        if (!overlays.show(target)) return false
        val opened =
            when (target) {
                is ConversationCardOverlay.Browser ->
                    browserUserActions?.open(target.request) == true
                is ConversationCardOverlay.Form -> elicitationActions?.open(target.request) == true
                is ConversationCardOverlay.Banking -> bankingActions != null
                is ConversationCardOverlay.Permissions -> connectorConversation != null
                is ConversationCardOverlay.Reset -> codexResets != null
            }
        if (!opened) overlays.close(target)
        return opened
    }

    internal fun closeOverlay(target: ConversationCardOverlay.Review): Boolean {
        if (overlay.value !== target) return false
        target.returnFocus = true
        return overlays.close(target)
    }

    internal fun onConversationChanged(id: String?) {
        if (conversationId != null && conversationId != id) dismissOverlays()
        conversationId = id
    }

    internal fun dismissOverlays() {
        connectorConversation?.hideAuthorizationForNavigation()
        mailDrafts?.hideReconnect()
        val target = overlay.value ?: return
        when (target) {
            is ConversationCardOverlay.Browser -> browserUserActions?.closeEditor(target.request)
            is ConversationCardOverlay.Form -> elicitationActions?.closeEditor(target.request)
            else -> Unit
        }
        overlays.close(target)
    }

    override fun onCleared() {
        overlay.value?.let(overlays::close)
        browserUserActions?.clear()
        elicitationActions?.clear()
    }

    internal companion object {
        fun workspace(
            owner: WorkspaceSession,
            chats: ChatListModel,
            featureSwitches: WorkspaceFeatureSwitches,
            overlayAuthorization: ConversationConnectorAuthorization?,
            onSessionFailure: (ApiFailure) -> Unit,
            onPlanChanged: () -> Unit,
            onConnectorChanged: (String, String?) -> Unit,
            clock: Clock = Clock.System,
        ): ConversationActionCards =
            ConversationActionCards(chats.chatChanges) { scope ->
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
                    connectorConversation =
                        owner.connectors?.let { service ->
                            ConnectorConversationModel(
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
            build: (CoroutineScope) -> ConversationActionCardStores,
        ): ConversationActionCards = ConversationActionCards(changes, build)

        fun forTesting(
            stores: ConversationActionCardStores,
            changes: Flow<ChatChanges> = emptyFlow(),
        ): ConversationActionCards = ConversationActionCards(changes) { stores }
    }
}

internal val LocalConversationActionCards =
    staticCompositionLocalOf<ConversationActionCards?> { null }
