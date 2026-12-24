package ai.okou.android.chat

import ai.okou.android.ActivityComposeFixture
import ai.okou.android.WorkspaceKeyboardInputModeManager
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.setOkouContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow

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
        val fixture =
            Fixture(
                draft = draft,
                authorization = authorization,
                batchFailure = batchFailure,
                providerMark = providerMark,
            )
        try {
            configure(fixture)
            if (mount) {
                content(fixture, keyboard = keyboard)
            }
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
    ) {
        compose.setOkouContent {
            val providers = buildList {
                add(LocalConversationActionCards provides fixture.cards)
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
                            /mail/drafts/$firstMailId

                            Read the [inline draft](/mail/drafts/$firstMailId) here.

                            - [In a list](/mail/drafts/$firstMailId)

                            [Release campaign](/mail/drafts/batch?batch=$mailBatchId)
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
                    if (fixture.showReview) {
                        linkHost.Overlay(
                            missing = false,
                            onLink = onLink,
                            onQuoteSelection = null,
                        )
                    }
                }
                ConversationCardOverlayHost(fixture.cards)
            }
        }
    }

    protected class Fixture(
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        private val batchFailure: ApiFailure? = null,
        providerMark: suspend (MailDraftProvider) -> MailProviderMark? = { null },
    ) : MailDraftService by testMailDraftService(), AutoCloseable {
        private val owners = ViewModelStore()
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
        private val overlayAuthorization = authorization?.let {
            ConversationConnectorAuthorization(it, overlays)
        }
        val cards =
            ConversationActionCards.forTesting(changes, overlays) { scope ->
                    ConversationActionCardStores(
                        mailDrafts =
                            MailDraftModel(
                                this,
                                featureSwitches,
                                { throw AssertionError(it) },
                                scope,
                                reconnectHost =
                                    overlayAuthorization?.let(::ConversationMailReconnectHost),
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
            model.refresh(firstMailId)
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
                for ((memberId, draft) in members) {
                    emit(MailReviewItem(mailDraftId = memberId, draft = draft?.toReviewDraft()))
                }
            }
        }

        override suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) {
            val handler = downloadPartHandler
            if (handler != null) {
                handler(id, partId, file, maxBytes)
                return
            }
            val bytes = partBytes
            if (bytes != null) file.writeBytes(bytes)
            else file.writeText(checkNotNull(partText) { "Unexpected part download" })
        }

        override fun close() = owners.clear()
    }
}
