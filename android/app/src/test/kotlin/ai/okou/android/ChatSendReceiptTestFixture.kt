package ai.okou.android

import androidx.compose.ui.test.*

internal abstract class ChatSendReceiptTestFixture : ChatComposerRootTestFixture() {
    protected val app
        get() = compose.activity.application as ComposerRootApplication

    protected fun openChat(title: String, capture: Boolean = true, waitJournal: Boolean = false) {
        awaitLabel(title).performClick()
        if (capture) captureOwners()
        if (waitJournal) awaitConversation { editor?.uiState?.value?.journal != null }
    }

    protected fun sendPrompt(prompt: String, checkEnabled: Boolean = false) {
        input().performTextInput(prompt)
        val send = sendButton()
        if (checkEnabled) send.assertIsEnabled()
        send.performClick()
    }

    protected fun eventRowsResponse(rows: List<String>, lastEventIdJson: String, lastSeqId: Int) =
        """{"rows":[${rows.joinToString(",")}],"cursor":{"lastEventId":$lastEventIdJson,"lastSeqId":$lastSeqId},"hasMore":false}"""
            .toJsonResponse()
}
