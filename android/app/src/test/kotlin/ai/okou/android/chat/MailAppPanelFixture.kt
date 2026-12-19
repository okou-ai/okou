package ai.okou.android.chat

import ai.okou.android.BuildConfig
import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorModel
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import org.junit.Rule

abstract class MailAppPanelFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun withMailFixture(
        batchEnabled: Boolean,
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        readFailure: ApiFailure? = null,
        batchFailure: ApiFailure? = null,
        sendFailure: ApiFailure? = null,
        precedingUnavailable: List<String> = emptyList(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        singleMemberBatch: Boolean = false,
        bounceEnabled: Boolean = true,
        keyboard: Boolean = false,
        inlineBatch: Boolean = false,
        dark: Boolean = false,
        standalone: Boolean = false,
        mount: Boolean = true,
        configure: (Fixture) -> Unit = {},
        onFinally: () -> Unit = {},
        block: (Fixture) -> Unit,
    ) {
        val fixture =
            Fixture(
                batchEnabled = batchEnabled,
                draft = draft,
                authorization = authorization,
                readFailure = readFailure,
                batchFailure = batchFailure,
                sendFailure = sendFailure,
                precedingUnavailable = precedingUnavailable,
                moreDrafts = moreDrafts,
                singleMemberBatch = singleMemberBatch,
                bounceEnabled = bounceEnabled,
            )
        try {
            configure(fixture)
            if (mount) {
                content(
                    fixture,
                    keyboard = keyboard,
                    inlineBatch = inlineBatch,
                    dark = dark,
                    standalone = standalone,
                )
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
        compose.onNode(card).performClick()
    }

    protected fun content(
        fixture: Fixture,
        keyboard: Boolean = false,
        inlineBatch: Boolean = false,
        dark: Boolean = false,
        standalone: Boolean = false,
        extraProviders: List<ProvidedValue<*>> = emptyList(),
    ) {
        compose.setContent {
            OkouTheme(dark = dark) {
                var open by remember { mutableStateOf<TestMailVisit?>(null) }
                var restoreKey by remember { mutableStateOf<String?>(null) }
                val providers = buildList {
                    add(LocalConversationActionCards provides fixture.cards)
                    if (keyboard) add(LocalInputModeManager provides KeyboardInput)
                    addAll(extraProviders)
                }
                CompositionLocalProvider(*providers.toTypedArray()) {
                    Column {
                        if (fixture.showConversation)
                            HistoryMarkdown(
                                source =
                                    if (standalone) "/mail/drafts/$firstMailId"
                                    else
                                        """
                                /mail/drafts/$firstMailId

                                Read the [inline draft](/mail/drafts/$firstMailId) here.

                                - [In a list](/mail/drafts/$firstMailId)

                                ${if (inlineBatch) "Read the [inline batch](/mail/drafts/batch?batch=$mailBatchId) here." else "[Release campaign](/mail/drafts/batch?batch=$mailBatchId)"}
                            """
                                            .trimIndent(),
                                style = MaterialTheme.typography.bodyLarge,
                                artifacts = null,
                                messageId = "reply-1",
                                artifactTurnKey = "reply-1",
                                links =
                                    ConversationLinkActions(
                                        open = { link, focusKey ->
                                            val url = (link as ConversationLink.Web).url.toString()
                                            val review =
                                                fixture.model.reviewLink(
                                                    url,
                                                    BuildConfig.WEB_ORIGIN,
                                                    BuildConfig.API_ORIGIN,
                                                )
                                            if (review != null) {
                                                open =
                                                    TestMailVisit(
                                                        review,
                                                        focusKey,
                                                        url,
                                                        awaitBatchSwitch =
                                                            review is MailReviewLink.Batch &&
                                                                fixture.model.switches.value
                                                                    .batchEnabled == null,
                                                    )
                                            } else fixture.externalLinks += url
                                        },
                                        restoreKey = restoreKey,
                                        restored = { restoreKey = null },
                                    ),
                                actionContext = ConversationActionContext("thread"),
                            )
                        open?.let { visit ->
                            if (fixture.showReview) {
                                val dismiss = {
                                    open = null
                                    restoreKey = visit.focusKey
                                }
                                val switches by fixture.model.switches.collectAsStateWithLifecycle()
                                val enabled = switches.batchEnabled
                                if (visit.review is MailReviewLink.Batch && enabled == false) {
                                    LaunchedEffect(visit) {
                                        dismiss()
                                        if (visit.awaitBatchSwitch) {
                                            fixture.externalLinks += visit.url
                                        }
                                    }
                                } else {
                                    if (
                                        visit.awaitBatchSwitch &&
                                            (visit.review !is MailReviewLink.Batch ||
                                                enabled == true)
                                    ) {
                                        LaunchedEffect(visit) {
                                            open = visit.copy(awaitBatchSwitch = false)
                                        }
                                    }
                                    MailReviewPanel(
                                        model = fixture.model,
                                        review = visit.review,
                                        attachmentHost = AppMailAttachmentHost,
                                        onUnavailable = {
                                            fixture.externalLinks += visit.url
                                            open = null
                                        },
                                        dismiss = dismiss,
                                    )
                                }
                            }
                        }
                    }
                    fixture.authorization?.let {
                        MailReconnectAuthorizationHost(fixture.model, it)
                    }
                }
            }
        }
    }

    private data class TestMailVisit(
        val review: MailReviewLink,
        val focusKey: String,
        val url: String,
        val awaitBatchSwitch: Boolean,
    )

    private object KeyboardInput : InputModeManager {
        override val inputMode = InputMode.Keyboard

        override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
    }

    protected class Fixture(
        var batchEnabled: Boolean,
        draft: MailDraft = mailDraft(),
        internal val authorization: ConnectorModel? = null,
        var readFailure: ApiFailure? = null,
        private val batchFailure: ApiFailure? = null,
        var sendFailure: ApiFailure? = null,
        private val precedingUnavailable: List<String> = emptyList(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        private val singleMemberBatch: Boolean = false,
        var bounceEnabled: Boolean = true,
    ) : MailDraftService, AutoCloseable {
        private val owners = ViewModelStore()
        private val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        private val drafts =
            mutableMapOf<String, MailDraft?>(
                    firstMailId to draft,
                    secondMailId to mailDraft("Quarterly follow-up"),
                )
                .apply { putAll(moreDrafts) }
        var partText: String? = null
        var firstDraftReadGate: CompletableDeferred<Unit>? = null
        var batchReadGate: CompletableDeferred<Unit>? = null
        var switchGate: CompletableDeferred<Unit>? = null
        var switchFailure: ApiFailure? = null
        var showConversation by mutableStateOf(true)
        var showReview by mutableStateOf(true)
        var partBytes: ByteArray? = null
        val externalLinks = mutableListOf<String>()
        var downloadPartHandler: (suspend (String, String, File, Long) -> Unit)? = null
        private val featureSwitches =
            WorkspaceFeatureSwitches({
                    switchGate?.await()
                    switchFailure?.let { throw it }
                    buildSet {
                        if (batchEnabled) add("mailBatchSend")
                        if (bounceEnabled) add("mailBounceStatus")
                    }
                })
                .also { owners.put("switches", it) }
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
            readFailure?.let { throw it }
            return drafts[id] ?: throw ApiFailure.Http(404, null, null, null)
        }

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchReadGate?.await()
            batchFailure?.let { throw it }
            if (singleMemberBatch) return mailBatch(mapOf(firstMailId to drafts[firstMailId]))
            return mailBatch(
                precedingUnavailable.associateWith { null } + drafts + (unavailableMailId to null),
            )
        }

        override fun reviewBatch(id: String): Flow<MailReviewItem> {
            val members =
                if (singleMemberBatch) mapOf(firstMailId to drafts[firstMailId])
                else
                    precedingUnavailable.associateWith { null } +
                        drafts +
                        (unavailableMailId to null)
            return flow {
                for ((memberId, draft) in members) {
                    emit(MailReviewItem(mailDraftId = memberId, draft = draft?.toReviewDraft()))
                }
            }
        }

        override suspend fun send(id: String): MailDraft =
            throw checkNotNull(sendFailure) { "Unexpected send" }

        override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse =
            error("Unexpected sendBatch")

        override suspend fun delete(id: String) = error("Unexpected delete")

        override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray =
            error("Unexpected part")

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
