package ai.okou.android

import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.chat.ConversationActionCardStores
import ai.okou.android.chat.ConversationActionCards
import ai.okou.android.chat.MailDraft
import ai.okou.android.chat.MailDraftBatch
import ai.okou.android.chat.MailDraftBatchSendResponse
import ai.okou.android.chat.MailDraftImage
import ai.okou.android.chat.MailDraftModel
import ai.okou.android.chat.MailDraftProvider
import ai.okou.android.chat.MailDraftService
import ai.okou.android.chat.MailDraftStatus
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.rules.ActivityScenarioRule
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import org.robolectric.Shadows.shadowOf

internal fun <T : ViewModel> ViewModelStore.own(key: String, model: T): T = model.also {
    put(key, it)
}

internal fun AndroidComposeTestRule<*, *>.withViewModelStore(block: (ViewModelStore) -> Unit) {
    val store = ViewModelStore()
    try {
        block(store)
    } finally {
        runOnUiThread { store.clear() }
    }
}

internal fun <A : ComponentActivity, M : ViewModel> AndroidComposeTestRule<
    ActivityScenarioRule<A>,
    A,
>
    .withViewModel(label: String, create: () -> M, block: (M) -> Unit) {
    val store = ViewModelStore()
    val model = runOnUiThread { store.own(label, create()) }
    var modelJob: Job? = null
    try {
        modelJob = model.viewModelScope.coroutineContext.job
        block(model)
    } finally {
        try {
            activityRule.scenario.close()
        } finally {
            try {
                runOnUiThread { store.clear() }
            } finally {
                if (modelJob != null) {
                    waitUntil("$label cancellation to complete", 5_000) {
                        shadowOf(Looper.getMainLooper()).idle()
                        modelJob.isCompleted
                    }
                }
            }
        }
    }
}

internal fun testMailDraft(
    subject: String = "Release update",
    bodyHtml: String? = null,
    inlineImages: List<MailDraftImage>? = null,
) =
    MailDraft(
        from = "sender@okou.ai",
        to = listOf("reader@okou.ai"),
        cc = emptyList(),
        bcc = emptyList(),
        subject = subject,
        body = "Hello",
        bodyHtml = bodyHtml,
        inlineImages = inlineImages,
        status = MailDraftStatus.DRAFT,
        detailAvailable = true,
        attachments = emptyList(),
        gmailMessageId = "msg-1",
        provider = MailDraftProvider.GMAIL,
    )

internal fun testMailDraftService(
    get: suspend (String) -> MailDraft = { error("Unexpected draft read") },
    getBatch: suspend (String) -> MailDraftBatch = { error("Unexpected batch read") },
    onPart: suspend (String, String) -> ByteArray = { _, _ -> error("Unexpected part read") },
    onDownloadPart: suspend (String, String, File) -> Unit = { _, _, _ ->
        error("Unexpected download")
    },
): MailDraftService =
    object : MailDraftService {
        override suspend fun get(id: String) = get(id)

        override suspend fun getBatch(id: String) = getBatch(id)

        override fun reviewBatch(id: String) = error("Unexpected batch review")

        override suspend fun send(id: String): MailDraft = error("Unexpected send")

        override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
            error("Unexpected batch send")

        override suspend fun delete(id: String) = error("Unexpected delete")

        override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
            onPart(id, partId)

        override suspend fun downloadPart(
            id: String,
            partId: String,
            file: File,
            maxBytes: Long,
        ) = onDownloadPart(id, partId, file)
    }

internal fun AndroidComposeTestRule<*, *>.withMailCards(
    service: MailDraftService,
    enabledSwitches: Set<String> = emptySet(),
    block: (ConversationActionCards, MailDraftModel) -> Unit,
) {
    withViewModelStore { store ->
        val cards = runOnUiThread {
            val switches = store.own("switches", WorkspaceFeatureSwitches({ enabledSwitches }))
            store.own(
                "cards",
                ConversationActionCards.forTesting { scope ->
                    ConversationActionCardStores(
                        mailDrafts =
                            MailDraftModel(service, switches, { throw AssertionError(it) }, scope),
                    )
                },
            )
        }
        block(cards, checkNotNull(cards.mailDrafts))
    }
}
