package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorModel
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.*
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.flow.Flow
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.robolectric.annotation.Config

private const val draftAction = "a8c6b33e-1b2c-41c3-8b45-3fc523c23441"
private const val batchAction = "a8c6b33e-1b2c-41c3-8b45-3fc523c23442"

private class MailActions : Dispatcher() {
    override fun dispatch(request: RecordedRequest): MockResponse {
        if (request.method != "GET") return MockResponse().setResponseCode(405)
        val args =
            when (request.requestUrl?.encodedPath) {
                "/api/chat/actions/$draftAction" -> """{"draftId":"$firstMailId"}"""
                "/api/chat/actions/$batchAction" -> """{"batchId":"$mailBatchId"}"""
                else -> return MockResponse().setResponseCode(404)
            }
        val id = request.requestUrl!!.pathSegments.last()
        return """{"schemaVersion":1,"actionId":"$id","threadId":"thread",
            "request":{"actionType":"email.review","arguments":$args},"status":"pending",
            "continued":false,"dialog":{"title":"Check emails","description":"Review emails",
              "actions":[],"details":[],"reviewRequired":true}}"""
            .toJsonResponse()
    }
}

@Config(application = TestOkouApplication::class)
internal abstract class MailAppPanelFixture : ActivityComposeFixture() {

    protected fun withMailFixture(
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        batchFailure: ApiFailure? = null,
        providerMark: suspend (MailDraftProvider) -> MailProviderMark? = { null },
        keyboard: Boolean = false,
        mount: Boolean = true,
        configure: (Fixture) -> Unit = {},
        onFinally: () -> Unit = {},
        block: (Fixture) -> Unit,
    ) {
        val fixture = Fixture(draft, authorization, batchFailure, providerMark)
        try {
            configure(fixture)
            if (mount) content(fixture, keyboard = keyboard)
            block(fixture)
        } finally {
            try {
                onFinally()
            } finally {
                compose.runOnUiThread { fixture.close() }
            }
        }
    }

    protected fun openBatch() {
        val card = hasTestTag("mail-review-card") and hasText("Release campaign")
        compose.waitUntilAtLeastOneExists(card, 10_000)
        node(card).performClick()
    }

    protected fun content(
        fixture: Fixture,
        keyboard: Boolean = false,
        extraProviders: List<ProvidedValue<*>> = emptyList(),
    ) = compose.setOkouContent {
        val providers = buildList {
            addAll(conversationActionCardLocals(fixture.cards))
            if (keyboard) add(LocalInputModeManager provides WorkspaceKeyboardInputModeManager)
            addAll(extraProviders)
        }
        CompositionLocalProvider(*providers.toTypedArray()) {
            val linkHost =
                rememberConversationLinkHost(
                    "thread",
                    historyAvailable = true,
                    overlayDismissEpoch = 0,
                )
            val onLink: (ConversationLink, ConversationLinkSource) -> Unit = { link, _ ->
                fixture.externalLinks += (link as ConversationLink.Web).url.toString()
            }
            Column {
                ActionCardMarkdown(
                    source =
                        """
                            /actions/$draftAction

                            Read the [inline draft](https://example.org/draft) here.

                            - [In a list](https://example.org/list)

                            [Review the selection](/actions/$batchAction)
                            """
                            .trimIndent(),
                    messageId = "reply-1",
                    links =
                        linkHost.actions(
                            onLink = onLink,
                            readingAnchor = { null },
                            restoreKey = linkHost.restoreKey,
                            restored = linkHost::restored,
                            canOpenTrigger = { true },
                        ),
                    actionContext = ConversationActionContext("thread"),
                )
                if (fixture.showReview)
                    linkHost.Overlay(missing = false, onLink = onLink, onQuoteSelection = null)
            }
            ConversationCardOverlayHost(fixture.cards)
        }
    }

    protected class Fixture(
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        private val batchFailure: ApiFailure? = null,
        providerMark: suspend (MailDraftProvider) -> MailProviderMark? = { null },
    ) : MailDraftService by testMailDraftService(), AutoCloseable {
        private val owners = ViewModelStore()
        private val actions =
            MockWebServer().apply {
                dispatcher = MailActions()
                start()
            }
        private val transport = actions.testApiTransport()
        private val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        private val drafts =
            mutableMapOf<String, MailDraft?>(
                firstMailId to draft,
                secondMailId to mailDraft("Quarterly follow-up"),
            )
        var partText: String? = null
        var firstDraftReadGate: CompletableDeferred<Unit>? = null
        var showReview by mutableStateOf(true)
        var partBytes: ByteArray? = null
        val externalLinks = mutableListOf<String>()
        var downloadPartHandler: (suspend (String, String, File, Long) -> Unit)? = null
        private val featureSwitches =
            WorkspaceFeatureSwitches({ emptySet() }).also { owners.put("switches", it) }
        private val overlays = ConversationCardOverlaySlot()
        val cards =
            ConversationActionCards.forTesting(changes, overlays) { scope ->
                    ConversationActionCardStores(
                        approvals =
                            ApprovalModel(
                                ApprovalService(transport) {
                                    error("Opening mail does not authorize")
                                },
                                scope,
                                ::allowNativeApproval,
                                { throw AssertionError(it) },
                            ),
                        mailDrafts =
                            MailDraftModel(
                                this,
                                featureSwitches,
                                { throw AssertionError(it) },
                                scope,
                                reconnectHost =
                                    authorization?.let {
                                        ConversationMailReconnectHost(it, overlays)
                                    },
                                providerMark = providerMark,
                            ),
                        mailReconnectAuthorization = authorization,
                    )
                }
                .also { owners.put("cards", it) }
        val model = checkNotNull(cards.mailDrafts)

        init {
            authorization?.let { owners.put("authorization", it) }
        }

        fun setFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
        }

        fun replaceFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
            model.onDraftChanged(firstMailId)
        }

        fun invalidateFirstDraft() {
            changes.tryEmit(checkNotNull(chatChanges("mailDraftChanged:$firstMailId")))
        }

        override suspend fun get(id: String): MailDraft {
            if (id == firstMailId) firstDraftReadGate?.await()
            return drafts[id] ?: throw ApiFailure.Http(404, null, null, null)
        }

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchFailure?.let { throw it }
            return mailBatch(drafts + (unavailableMailId to null))
        }

        override fun reviewBatch(id: String): Flow<MailReviewItem> {
            val members = drafts + (unavailableMailId to null)
            return flow {
                for ((memberId, draft) in members) emit(
                    MailReviewItem(mailDraftId = memberId, draft = draft?.toReviewDraft()),
                )
            }
        }

        override suspend fun downloadPart(
            id: String,
            partId: String,
            file: File,
            maxBytes: Long,
        ): String {
            val handler = downloadPartHandler
            if (handler != null) {
                handler(id, partId, file, maxBytes)
            } else {
                val bytes = partBytes
                if (bytes != null) file.writeBytes(bytes)
                else file.writeText(checkNotNull(partText) { "Unexpected part download" })
            }
            return file.testMailPartDigest()
        }

        override fun close() {
            owners.clear()
            transport.close()
            actions.shutdown()
        }
    }
}
