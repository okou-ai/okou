package ai.okou.android.chat

import ai.okou.android.WorkspacePlatform
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceSession
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Only channels that supply native actions can replace a valid link with a card. */
internal interface FinancialActions {
    fun wallet(value: String, threadId: String): FinancialAction?

    fun plan(value: String, url: String, paywallRuns: List<String?>): FinancialAction

    fun banking(value: String, threadId: String, reason: String, callback: String): FinancialAction

    fun manageCloudLimit(platform: WorkspacePlatform): () -> Boolean

    fun cards(
        owner: WorkspaceSession,
        history: StateFlow<ConversationUiState>,
        refreshAfterSend: (String) -> Unit,
        onSessionFailure: (ApiFailure) -> Unit,
        onPlanChanged: () -> Unit,
        scope: CoroutineScope,
        clock: Clock,
    ): FinancialCardStores?
}

internal interface FinancialCardStores {
    fun onChatChanges(changes: ChatChanges)

    fun clear()
}

internal interface FinancialAction : ConversationActionBlock.External {
    @Composable fun Content(messageKey: String, modifier: Modifier)
}

internal abstract class FinancialReview : ConversationCardOverlay.ExternalReview() {
    abstract override fun open(): Boolean

    abstract suspend fun awaitFinancialInvalidation()

    override suspend fun awaitInvalidation(): Boolean {
        awaitFinancialInvalidation()
        return true
    }

    abstract fun close()

    override fun onDismissed() {
        close()
    }

    @Composable
    abstract override fun Content(onBrowserUnavailable: ((String) -> Unit)?, onDismiss: () -> Unit)
}
