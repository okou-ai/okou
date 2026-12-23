package ai.okou.android.chat

import ai.okou.android.auth.FeatureSwitchSnapshot
import kotlinx.coroutines.flow.StateFlow

internal const val GmailAttachmentSwitch = "_googleOAuthRemediation"

internal class ConversationGmailAttachments(val switches: StateFlow<FeatureSwitchSnapshot>)
