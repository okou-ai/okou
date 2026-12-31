package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorPermissionInvalidation
import ai.okou.android.connectors.ConnectorTarget
import ai.okou.android.settings.CodexResetModel
import ai.okou.android.settings.CodexResetRequest
import ai.okou.android.settings.ModelAccountSubscription
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal const val GmailReviewSwitch = "_googleOAuthRemediation"

/** Structural identity for a failure recovery reset confirmation dialog. */
internal data class RecoveryResetKey(
    val target: ComposerTarget,
    val failureId: String,
    val accountId: String,
)

/** App-owned overlays coordinated through the single workspace [ConversationOverlayCoordinator]. */
internal sealed interface ConversationCardOverlay : ConversationOverlay {
    data object ConnectorAuthorization : ConversationCardOverlay

    data object MailAuthorization : ConversationCardOverlay

    // The inline card reserves the shared connector without presenting a review sheet.
    data object GmailAuthorization : ConversationCardOverlay

    sealed class Review : ConversationCardOverlay, ConversationReviewOverlay {
        @Composable
        override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) =
            Unit
    }

    sealed class ExternalReview : Review()

    class Browser(val request: BrowserUserActionRequest) : ExternalReview()

    class Permissions(val id: String, val request: ConnectorConversationRequest) : ExternalReview()

    class RemoteBatch(val request: RemoteDeviceRequest) : ExternalReview()

    class Reset(
        val request: CodexResetRequest,
        val account: ModelAccountSubscription,
    ) : Review()

    class RecoveryReset(
        val key: Any,
        val target: ComposerTarget? = null,
        val selection: RecoverySelection? = null,
        val failureId: String? = null,
        val account: ReviewedRecoveryAccount? = null,
    ) : Review()

    class MailReview(
        val review: MailReviewLink,
        val link: ConversationLink? = null,
        val source: ConversationLinkSource? = null,
        val threadId: String? = null,
    ) : ConversationCardOverlay {
        override fun canSuspendFor(next: ConversationOverlay): Boolean = next === MailAuthorization

        override val countsAsOpenPanel: Boolean
            get() = true
    }
}

internal val ConversationOverlayState.suspendedMailReview: ConversationCardOverlay.MailReview?
    get() = suspended as? ConversationCardOverlay.MailReview

internal val ConversationOverlayState.activeMailReview: ConversationCardOverlay.MailReview?
    get() = (active as? ConversationCardOverlay.MailReview) ?: suspendedMailReview

/** Shared with authorization because its preparation can finish after another card opens. */
internal class ConversationCardOverlaySlot(
    internal val delegate: ConversationOverlaySlot = ConversationOverlaySlot(),
) : ConnectorCardOverlays {
    val state: StateFlow<ConversationOverlayState> = delegate.state
    val active: ConversationOverlay?
        get() = delegate.active

    private val ConversationAuthorizationOwner.overlay: ConversationCardOverlay
        get() =
            when (this) {
                ConversationAuthorizationOwner.ConnectorCard ->
                    ConversationCardOverlay.ConnectorAuthorization
                ConversationAuthorizationOwner.MailDraft ->
                    ConversationCardOverlay.MailAuthorization
                ConversationAuthorizationOwner.Gmail -> ConversationCardOverlay.GmailAuthorization
            }

    override fun showAuthorization(owner: ConversationAuthorizationOwner) = show(owner.overlay)

    override fun closeAuthorization(owner: ConversationAuthorizationOwner, returnFocus: Boolean) {
        close(owner.overlay, returnFocus)
    }

    override fun isReviewingPermissions(id: String): Boolean =
        (active as? ConversationCardOverlay.Permissions)?.id == id

    fun isMailReviewActive(target: ConversationCardOverlay.MailReview): Boolean =
        delegate.isActiveOrSuspended(target)

    fun show(target: ConversationOverlay): Boolean = delegate.show(target)

    fun close(target: ConversationOverlay, returnFocus: Boolean = false): Boolean =
        delegate.close(target, returnFocus)

    fun clear() = delegate.clear()
}

internal data class ConversationActionCardStores(
    val approvals: ApprovalService? = null,
    val remoteDeviceActions: RemoteDeviceActionModel? = null,
    val connectors: ConnectorCardStores? = null,
    val browserAuthorizations: BrowserAuthorizationModel? = null,
    val codexResets: CodexResetModel? = null,
    val financialCards: FinancialCardStores? = null,
    val gmailAttachments: ConversationGmailAttachments? = null,
    val gmailTriggers: GmailTriggerModel? = null,
    val mailDrafts: MailDraftModel? = null,
    val mailReconnectAuthorization: ConnectorModel? = null,
    val browserSessions: BrowserSessionModel? = null,
    val browserUserActions: BrowserUserActionModel? = null,
    val elicitationActions: ElicitationActionModel? = null,
    val optionsActions: OptionsActionModel? = null,
    val recovery: AssistantRecoveryModel? = null,
    val composer: ChatComposerModel? = null,
    val chats: ChatListModel? = null,
)

/**
 * Single workspace-owned registry for conversation action card stores. Owns one shared
 * [viewModelScope], one [ConversationOverlayCoordinator], dispatches [ChatChanges] invalidations
 * centrally, and forwards overlay dismissal and teardown cleanup to its domain stores.
 */
class ConversationActionCards
private constructor(
    changes: Flow<ChatChanges>,
    private val overlaySlot: ConversationCardOverlaySlot,
    build: (CoroutineScope) -> ConversationActionCardStores,
) : ViewModel() {
    private val stores = build(viewModelScope)

    internal val approvals
        get() = stores.approvals

    val remoteDeviceActions: RemoteDeviceActionModel?
        get() = stores.remoteDeviceActions

    internal val connectors: ConnectorCardStores?
        get() = stores.connectors

    val browserAuthorizations: BrowserAuthorizationModel?
        get() = stores.browserAuthorizations

    val codexResets: CodexResetModel?
        get() = stores.codexResets

    internal val financialCards: FinancialCardStores?
        get() = stores.financialCards

    internal val gmailAttachments
        get() = stores.gmailAttachments

    internal val gmailTriggers
        get() = stores.gmailTriggers

    val mailDrafts: MailDraftModel?
        get() = stores.mailDrafts

    internal val mailReconnectAuthorization: ConnectorModel?
        get() = stores.mailReconnectAuthorization

    val browserSessions: BrowserSessionModel?
        get() = stores.browserSessions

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

    private val overlayLifecycle =
        object : ConversationOverlayLifecycle {
            override fun open(target: ConversationReviewOverlay): Boolean =
                when (target) {
                    is ConversationCardOverlay.Browser ->
                        browserUserActions?.open(target.request) == true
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
                            val account = target.account
                            recovery != null &&
                                composer != null &&
                                selection != null &&
                                account != null &&
                                recoveryResetEligible(
                                    recovery.uiState.value,
                                    composer.uiState.value,
                                    target.target,
                                    selection,
                                    account,
                                )
                        }
                    else -> target.open()
                }

            override suspend fun awaitInvalidation(target: ConversationReviewOverlay): Boolean =
                when (target) {
                    is ConversationCardOverlay.Browser -> {
                        val model = browserUserActions ?: return false
                        model.observe(target.request).first { it?.editor == null }
                        true
                    }
                    is ConversationCardOverlay.Permissions -> {
                        connectors?.policy?.awaitReviewInvalidation(target.id, target.request)
                        true
                    }
                    is ConversationCardOverlay.RemoteBatch -> {
                        val model = remoteDeviceActions ?: return false
                        if (target.request.batch == null) return true
                        model.observe(target.request).first { state ->
                            !state.isValidRemoteBatchOverlay(target.request)
                        }
                        true
                    }
                    is ConversationCardOverlay.Reset -> {
                        val model = codexResets ?: return false
                        model.observe(target.request).first {
                            it.phase == CodexResetModel.Phase.Unavailable
                        }
                        true
                    }
                    is ConversationCardOverlay.RecoveryReset -> {
                        val recovery = recovery ?: return false
                        val composer = composer ?: return false
                        val composerTarget = target.target ?: return false
                        val selection = target.selection ?: return false
                        val account = target.account ?: return false
                        combine(recovery.uiState, composer.uiState) { read, input ->
                                recoveryResetEligible(
                                    read,
                                    input,
                                    composerTarget,
                                    selection,
                                    account,
                                )
                            }
                            .first { !it }
                        true
                    }
                    else -> target.awaitInvalidation()
                }

            override fun onReviewClosed(target: ConversationReviewOverlay) {
                when (target) {
                    is ConversationCardOverlay.Permissions ->
                        connectors?.policy?.clearChosenDuration(target.id)
                    is ConversationCardOverlay.RemoteBatch ->
                        remoteDeviceActions?.clearChosenDuration(target.request)
                    else -> target.onClosed()
                }
            }

            override fun onOverlayClosed(target: ConversationOverlay) {
                when (target) {
                    is ConversationCardOverlay.MailReview -> closeMailDraftReview(target.review)
                    else -> target.onClosed()
                }
            }

            override fun onOverlayDismissed(target: ConversationOverlay) {
                when (target) {
                    is ConversationCardOverlay.Browser ->
                        browserUserActions?.closeEditor(target.request)
                    is ConversationCardOverlay.Permissions ->
                        connectors?.policy?.clearChosenDuration(target.id)
                    is ConversationCardOverlay.RemoteBatch ->
                        remoteDeviceActions?.clearChosenDuration(target.request)
                    is ConversationCardOverlay.MailReview -> Unit
                    else -> target.onDismissed()
                }
            }
        }

    internal val overlays: ConversationOverlayCoordinator =
        ConversationOverlayCoordinator(
            scope = viewModelScope,
            slot = overlaySlot.delegate,
            lifecycle = overlayLifecycle,
            extraOpenPanel = {
                connectors?.authorization?.authorizing?.value?.presented == true ||
                    mailDrafts?.reconnect?.value?.presented == true
            },
            onDismissExtra = {
                connectors?.authorization?.hideAuthorizationForNavigation()
                mailDrafts?.hideReconnect()
                overlaySlot.state.value.activeMailReview?.review?.let(::closeMailDraftReview)
                mailDrafts?.closeAllDraftReviews()
            },
        )

    internal val builtInCards: ConversationBuiltInCards =
        ConversationBuiltInCards(
            overlays = overlays,
            elicitationActions = stores.elicitationActions,
            optionsActions = stores.optionsActions,
            approvalPresentation = WorkspaceApprovalPresentation(stores.mailDrafts),
        )

    init {
        viewModelScope.launch { changes.collect(::onChatChanges) }
    }

    private fun closeMailDraftReview(review: MailReviewLink) {
        when (review) {
            is MailReviewLink.Single -> mailDrafts?.closeDraftReview(review.id)
            is MailReviewLink.Batch -> mailDrafts?.closeBatchReview(review.id)
        }
    }

    internal fun onChatChanges(changes: ChatChanges) {
        if (changes.resync || changes.remoteDevices) {
            remoteDeviceActions?.onDirectoryInvalidated()
        }
        connectors?.onChatChanges(changes)
        browserAuthorizations?.onChatChanges(changes)
        if (changes.resync || changes.runModels) codexResets?.refreshVisible()
        financialCards?.onChatChanges(changes)
        mailDrafts?.onChatChanges(changes)
        gmailTriggers?.onChatChanges(changes)
        gmailAttachments?.model?.onChatChanges(changes)
        browserSessions?.onChatChanges(changes)
        browserUserActions?.onChatChanges(changes)
        elicitationActions?.onChatChanges(changes)
        optionsActions?.onChatChanges(changes)
        recovery?.onChatChanges(changes)
    }

    internal val overlayState: StateFlow<ConversationOverlayState> = overlays.overlayState
    internal val activeOverlay: ConversationOverlay?
        get() = overlays.activeOverlay

    // An inline or background authorization can own the slot without covering the composer.
    internal val hasOpenPanel: Boolean
        get() = overlays.hasOpenPanel

    internal fun showOverlay(target: ConversationReviewOverlay): Boolean =
        overlays.showOverlay(target)

    internal fun closeOverlay(target: ConversationReviewOverlay): Boolean =
        overlays.closeOverlay(target)

    internal fun showMailReview(target: ConversationCardOverlay.MailReview): Boolean =
        overlays.show(target)

    internal fun closeMailReview(
        target: ConversationCardOverlay.MailReview,
        returnFocus: Boolean = false,
    ): Boolean = overlays.close(target, returnFocus = returnFocus)

    internal fun isMailReviewActive(target: ConversationCardOverlay.MailReview): Boolean =
        overlays.isActiveOrSuspended(target)

    internal fun onConversationChanged(id: String?, detailPaneVisible: Boolean = true) {
        // A preview can hide the chat and its overlays without ending an inline approval.
        overlays.onConversationChanged(id.takeIf { detailPaneVisible })
        gmailAttachments?.model?.onConversationChanged(id)
        gmailTriggers?.onConversationChanged(id)
    }

    internal fun onConversationReopened(id: String) {
        gmailAttachments?.model?.onConversationReopened(id)
        gmailTriggers?.onConversationReopened(id)
    }

    internal fun onConnectorAuthorizationReturn(
        attemptId: String,
        ticket: String? = null,
    ): Boolean = connectors?.onAuthorizationReturn(attemptId, ticket) == true

    internal fun dismissOverlays() {
        overlays.dismissOverlays()
    }

    override fun onCleared() {
        overlays.clear()
        financialCards?.clear()
        browserUserActions?.clear()
        elicitationActions?.clear()
        gmailAttachments?.model?.clear()
        gmailTriggers?.clear()
        optionsActions?.clear()
    }

    internal companion object {
        fun workspace(
            owner: WorkspaceSession,
            chats: ChatListModel,
            history: StateFlow<ConversationUiState>,
            refreshAfterSend: (String) -> Unit,
            changes: Flow<ChatChanges>,
            featureSwitches: WorkspaceFeatureSwitches,
            connectorAuthorization: ConnectorModel?,
            permissionInvalidations: Flow<ConnectorPermissionInvalidation>,
            onPermissionsChanged: (String) -> Unit,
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
            return ConversationActionCards(changes, overlays) { scope ->
                val mailConnectors = owner.connectors
                val continuation = ChatActionContinuation(owner.composer, history)
                ConversationActionCardStores(
                    approvals = owner.approvals,
                    remoteDeviceActions =
                        owner.remoteDevices?.let { service ->
                            RemoteDeviceActionModel(
                                service,
                                continuation,
                                scope,
                                onContinuationAccepted = refreshAfterSend,
                                onSessionFailure = onSessionFailure,
                                clock = clock,
                                onDirectoryChanged = onRemoteDeviceChanged,
                            )
                        },
                    connectors =
                        owner.connectors?.let { service ->
                            ConnectorCardStores(
                                service,
                                continuation,
                                checkNotNull(overlayAuthorization),
                                refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                                permissionInvalidations = permissionInvalidations,
                                onPermissionsChanged = onPermissionsChanged,
                                onConnectorChanged = onConnectorChanged,
                            )
                        },
                    browserAuthorizations =
                        owner.browserAuthorizations?.let { service ->
                            BrowserAuthorizationModel(
                                service,
                                continuation,
                                refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                            )
                        },
                    codexResets =
                        owner.conversationActions?.let { service ->
                            CodexResetModel(service, onSessionFailure, scope = scope)
                        },
                    financialCards =
                        financialActions?.cards(
                            owner,
                            history,
                            refreshAfterSend,
                            onSessionFailure,
                            onPlanChanged,
                            scope,
                            clock,
                        ),
                    gmailAttachments =
                        owner.gmailAttachments?.let { service ->
                            ConversationGmailAttachments(
                                service,
                                history,
                                featureSwitches.snapshot,
                                overlayAuthorization,
                                scope,
                                refreshAfterSend,
                                { error ->
                                    if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
                                },
                            )
                        },
                    gmailTriggers =
                        owner.gmailTriggers?.let { service ->
                            GmailTriggerModel(
                                service,
                                owner.composer,
                                history,
                                scope,
                                featureSwitches.snapshot,
                                overlayAuthorization::authorizeGmail,
                                refreshAfterSend,
                                { error ->
                                    if (error.isWorkspaceSessionFailure()) onSessionFailure(error)
                                },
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
                    browserUserActions =
                        owner.browserUserActions?.let { service ->
                            BrowserUserActionModel(
                                service,
                                continuation,
                                refreshAfterSend,
                                onSessionFailure,
                                scope = scope,
                            )
                        },
                    elicitationActions =
                        ElicitationActionModel(
                            owner.composer,
                            history,
                            refreshAfterSend,
                            onSessionFailure,
                            scope = scope,
                            memberConfirmations = owner.memberConfirmations?.elicitationClient,
                            featureSwitches = featureSwitches.snapshot,
                        ),
                    optionsActions =
                        OptionsActionModel(
                            owner.composer,
                            history,
                            refreshAfterSend,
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

internal fun conversationActionCardLocals(
    cards: ConversationActionCards?,
): Array<ProvidedValue<*>> =
    arrayOf(
        LocalConversationActionCards provides cards,
        LocalConversationBuiltInCards provides cards?.builtInCards,
    )
