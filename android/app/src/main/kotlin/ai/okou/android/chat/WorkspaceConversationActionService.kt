package ai.okou.android.chat

import ai.okou.android.api.ApiClient
import ai.okou.android.settings.WorkspaceBillingSummary

class WorkspaceConversationActionService
internal constructor(
    internal val api: ApiClient,
    internal val readBilling: suspend () -> WorkspaceBillingSummary,
)
