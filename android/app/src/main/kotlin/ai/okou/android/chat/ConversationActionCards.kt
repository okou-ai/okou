package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.connectors.ConnectorModel
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** Structural identity for a failure recovery reset confirmation dialog. */
internal data class RecoveryResetKey(
    val target: ComposerTarget,
    val failureId: String,
    val accountId: String,
)

/** App-owned overlays coordinated through the single workspace [ConversationOverlayCoordinator]. */
internal sealed interface ConversationCardOverlay : ConversationOverlay {
    data object MailAuthorization : ConversationCardOverlay

    sealed class Review : ConversationCardOverlay, ConversationReviewOverlay {
        @Composable
        override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit) =
            Unit
    }

    sealed class ExternalReview : Review()

    class Browser(val request: BrowserUserActionRequest) : ExternalReview()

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
                ConversationAuthorizationOwner.MailDraft ->
                    ConversationCardOverlay.MailAuthorization
            }

    override fun showAuthorization(owner: ConversationAuthorizationOwner) = show(owner.overlay)

    override fun closeAuthorization(owner: ConversationAuthorizationOwner, returnFocus: Boolean) {
        close(owner.overlay, returnFocus)
    }

    fun isMailReviewActive(target: ConversationCardOverlay.MailReview): Boolean =
        delegate.isActiveOrSuspended(target)

    fun show(target: ConversationOverlay): Boolean = delegate.show(target)

    fun close(target: ConversationOverlay, returnFocus: Boolean = false): Boolean =
        delegate.close(target, returnFocus)

    fun clear() = delegate.clear()
}

internal data class ConversationActionCardStores(
    val confirmationVisual:
        ((ai.okou.android.connectors.ConnectorTarget) -> Flow<
                ai.okou.android.connectors.ConnectorVisual?,
            >)? =
        null,
    val approvals: ApprovalService? = null,
    val financialCards: FinancialCardStores? = null,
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

    internal val confirmationVisual
        get() = stores.confirmationVisual

    internal val approvals
        get() = stores.approvals

    internal val financialCards: FinancialCardStores?
        get() = stores.financialCards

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
                target.onClosed()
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
                mailDrafts?.reconnect?.value?.presented == true
            },
            onDismissExtra = {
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
        financialCards?.onChatChanges(changes)
        mailDrafts?.onChatChanges(changes)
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
        overlays.onConversationChanged(id.takeIf { detailPaneVisible })
    }

    internal fun onConnectorAuthorizationReturn(
        attemptId: String,
        ticket: String? = null,
    ): Boolean = mailReconnectAuthorization?.onNativeAuthorizationReturn(attemptId, ticket) == true

    internal fun dismissOverlays() {
        overlays.dismissOverlays()
    }

    override fun onCleared() {
        overlays.clear()
        browserUserActions?.clear()
        elicitationActions?.clear()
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
            onSessionFailure: (ApiFailure) -> Unit,
            onPlanChanged: () -> Unit,
            recovery: AssistantRecoveryModel? = null,
            composer: ChatComposerModel? = null,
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
                    confirmationVisual =
                        mailConnectors?.let { service ->
                            { target ->
                                kotlinx.coroutines.flow.flow {
                                    val visual =
                                        try {
                                            service.confirmationVisual(target)
                                        } catch (failure: ApiFailure) {
                                            if (failure.isWorkspaceSessionFailure())
                                                onSessionFailure(failure)
                                            null
                                        }
                                    emit(visual)
                                }
                            }
                        },
                    financialCards =
                        financialActions?.cards(
                            owner,
                            onSessionFailure,
                            onPlanChanged,
                            scope,
                        ),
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
