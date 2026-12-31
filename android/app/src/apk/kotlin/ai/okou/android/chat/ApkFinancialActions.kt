package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.WorkspacePlatform
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import ai.okou.android.openWebLink
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrl

internal val financialActions: FinancialActions? = ApkFinancialActions
internal val resolvePlanQuery: ((String) -> String?)? = null

private object ApkFinancialActions : FinancialActions {
    override fun plan(value: String, url: String, paywallRuns: List<String?>): FinancialAction {
        val paywall = paywallRuns.size == 1 && isStrictUuid(paywallRuns[0])
        return HandoffAction(value, ConversationHandoff.Plan(url, presentationPaywall = paywall))
    }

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
        onSessionFailure: (ApiFailure) -> Unit,
        onPlanChanged: () -> Unit,
        scope: CoroutineScope,
    ): FinancialCardStores? {
        val service = owner.conversationActions ?: return null
        return ApkFinancialCards(
            conversationHandoffs =
                ConversationHandoffModel(
                    service::handoff,
                    onSessionFailure,
                    onPlanChanged = onPlanChanged,
                    scope = scope,
                ),
        )
    }
}

internal suspend fun WorkspaceConversationActionService.handoff(request: ConversationHandoff) =
    api.readHandoff(request, readBilling)

internal class ApkFinancialCards(
    val conversationHandoffs: ConversationHandoffModel? = null,
) : FinancialCardStores {
    override fun onChatChanges(changes: ChatChanges) {
        conversationHandoffs?.onChatChanges(changes)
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
