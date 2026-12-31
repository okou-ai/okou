package ai.okou.android.chat

import ai.okou.android.WorkspacePlatform
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope

/** Only channels that supply native actions can replace a valid link with a card. */
internal interface FinancialActions {
    fun plan(value: String, url: String, paywallRuns: List<String?>): FinancialAction

    fun manageCloudLimit(platform: WorkspacePlatform): () -> Boolean

    fun cards(
        owner: WorkspaceSession,
        onSessionFailure: (ApiFailure) -> Unit,
        onPlanChanged: () -> Unit,
        scope: CoroutineScope,
    ): FinancialCardStores?
}

internal interface FinancialCardStores {
    fun onChatChanges(changes: ChatChanges)
}

internal interface FinancialAction : ConversationActionBlock.External {
    @Composable fun Content(messageKey: String, modifier: Modifier)
}
