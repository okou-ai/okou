package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.WorkspacePlatform
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.openWebLink
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import java.util.Locale
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal val financialActions: FinancialActions? = ApkFinancialActions
internal val resolvePlanQuery: ((String) -> String?)? = null

private object ApkFinancialActions : FinancialActions {
    override fun wallet(value: String, threadId: String) =
        parseWalletHandoff(value, threadId)?.let { HandoffAction(value, it) }

    override fun plan(value: String, url: String, paywallRuns: List<String?>): FinancialAction {
        val paywall = paywallRuns.size == 1 && isStrictUuid(paywallRuns[0])
        return HandoffAction(value, ConversationHandoff.Plan(url, presentationPaywall = paywall))
    }

    override fun banking(value: String, threadId: String, reason: String, callback: String) =
        BankingAction(value, BankingAccessRequest(threadId, reason, callback))

    override fun manageCloudLimit(platform: WorkspacePlatform): () -> Boolean = {
        openWebLink(
            platform.context,
            BuildConfig.WEB_ORIGIN.toHttpUrl().newBuilder().addPathSegment("computers").build(),
            platform.authenticatedWebOpener,
            platform.strings.cloudComputersTitle,
        )
    }

    override fun cards(
        owner: WorkspaceSession,
        history: StateFlow<ConversationUiState>,
        refreshAfterSend: (String) -> Unit,
        onSessionFailure: (ApiFailure) -> Unit,
        onPlanChanged: () -> Unit,
        scope: CoroutineScope,
        clock: Clock,
    ): FinancialCardStores? {
        val service = owner.conversationActions ?: return null
        return ApkFinancialCards(
            conversationHandoffs =
                ConversationHandoffModel(
                    service::handoff,
                    owner.composer,
                    refreshAfterSend,
                    onSessionFailure,
                    onPlanChanged = onPlanChanged,
                    scope = scope,
                    history = history,
                ),
            bankingActions =
                BankingActionModel(
                    service.bankingService(),
                    ChatActionContinuation(owner.composer, history),
                    refreshAfterSend,
                    onSessionFailure,
                    scope = scope,
                    clock = clock,
                    allowLoopbackCleartext = BuildConfig.DEBUG,
                ),
        )
    }
}

internal suspend fun WorkspaceConversationActionService.handoff(request: ConversationHandoff) =
    api.readHandoff(request, readBilling)

internal fun WorkspaceConversationActionService.bankingService() =
    CanonicalBankingActionService(api.transport, api::reverify)

internal class ApkFinancialCards(
    val conversationHandoffs: ConversationHandoffModel? = null,
    val bankingActions: BankingActionModel? = null,
) : FinancialCardStores {
    override fun onChatChanges(changes: ChatChanges) {
        conversationHandoffs?.onChatChanges(changes)
        bankingActions?.onChatChanges(changes)
    }

    override fun clear() {
        bankingActions?.closeEditor()
    }
}

internal val ConversationActionCards.apkFinancialCards
    get() = financialCards as? ApkFinancialCards

internal data class HandoffAction(
    override val originalUrl: String,
    val request: ConversationHandoff,
) : FinancialAction {
    @Composable
    override fun Content(messageKey: String, modifier: Modifier) {
        ConversationHandoffCard(request, modifier)
    }
}

internal data class BankingAction(
    override val originalUrl: String,
    val request: BankingAccessRequest,
) : FinancialAction {
    @Composable
    override fun Content(messageKey: String, modifier: Modifier) {
        BankingConversationCard(this, messageKey, modifier)
    }
}

private val linkScopes =
    setOf("payment_methods.agentic", "userinfo:read", "financial_insights.transactions.read")

private val walletApprovalPath = Regex("^/(?:activity/)?approve(?:/|$)")
private val stripeVerificationPath = Regex("^/(?:redirect/authenticate|3d_secure_2/hosted)(?:/|$)")
private val walletHosts = setOf("login.link.com", "app.link.com", "hooks.stripe.com")

private fun parseWalletHandoff(value: String, threadId: String): ConversationHandoff? {
    if (
        !value.startsWith("https://", ignoreCase = true) ||
            value.length > 8192 ||
            value.any { it.isWhitespace() || it.isISOControl() || it == '\\' }
    )
        return null
    val authority = value.substringAfter("://").takeWhile { it !in "/?#" }.lowercase(Locale.ROOT)
    if (authority !in walletHosts || !hasValidPercentEncoding(value)) return null
    val url = value.toHttpUrlOrNull()?.takeIf { it.host == authority } ?: return null
    return when {
        authority == "login.link.com" && url.encodedPath == "/auth" -> {
            val query = url.withFormQuerySpaces()
            val scope = query.queryParameterValues("scope").singleOrNull() ?: return null
            if (scope.split(Regex("\\s+")).none { it in linkScopes }) return null
            val state =
                query.queryParameterValues("state").singleOrNull()?.takeIf { it.length in 43..128 }
                    ?: return null
            ConversationHandoff.Consent(value, threadId, state)
        }
        authority == "app.link.com" && walletApprovalPath.containsMatchIn(url.encodedPath) ->
            ConversationHandoff.Spend(value, threadId)
        authority == "app.link.com" ||
            authority == "hooks.stripe.com" &&
                stripeVerificationPath.containsMatchIn(url.encodedPath) ->
            ConversationHandoff.Hosted(value)
        else -> null
    }
}
