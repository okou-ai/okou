package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withLink
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule

private const val TestWebOrigin = "https://app.okou.ai"
private const val TestApiOrigin = "https://api.okou.ai"
internal const val REVIEW_BODY = "Review this email before sending."

internal val mailCard: SemanticsMatcher = hasTestTag("mail-review-card")
internal val campaignCard: SemanticsMatcher = mailCard and hasText("Release campaign")
internal val batchRow: SemanticsMatcher = hasTestTag("mail-review-batch-row")
internal val inPanel: SemanticsMatcher = hasAnyAncestor(hasTestTag("mail-review-panel"))
internal val politeLiveRegion: SemanticsMatcher =
    SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

internal fun batchRow(vararg texts: String): SemanticsMatcher =
    texts.fold(batchRow) { acc, text -> acc and hasText(text) }

internal fun httpError(code: Int) = ApiFailure.Http(code, null, null, null)

internal fun SemanticsNodeInteraction.assertTextColor(expected: Color) {
    val layouts = mutableListOf<TextLayoutResult>()
    performSemanticsAction(SemanticsActions.GetTextLayoutResult) { assertTrue(it(layouts)) }
    val layout = layouts.single().layoutInput
    assertEquals(layout.text.text, expected, layout.style.color)
}

internal inline fun withTouchModeDisabled(block: () -> Unit) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    instrumentation.setInTouchMode(false)
    try {
        block()
    } finally {
        instrumentation.resetInTouchMode()
    }
}

internal inline fun <T> ComposeTestRule.runWithManualClock(block: () -> T): T {
    mainClock.autoAdvance = false
    return try {
        block()
    } finally {
        mainClock.autoAdvance = true
    }
}

internal object TestMailAttachmentHost : MailAttachmentHost {
    override fun icon(contentType: String, filename: String): Int = UiR.drawable.okou_ic_mail

    @Composable
    override fun summary(contentType: String, size: Long?, filename: String): String =
        if (size != null) "$contentType · $size B" else contentType

    @Composable
    override fun Preview(
        draftId: String,
        part: MailDraftAttachment,
        file: LocalFileState,
        tooLarge: Boolean,
        revision: String?,
        close: () -> Unit,
    ) {
        Dialog(onDismissRequest = close) {
            Column(Modifier.testTag("test-mail-attachment-preview")) {
                Button(
                    onClick = close,
                    modifier =
                        Modifier.testTag("mail-attachment-preview-back").semantics {
                            contentDescription = "Back"
                        },
                ) {
                    Text("Close")
                }
                Text(part.filename)
                when (file) {
                    is LocalFileState.Loading -> Text("Loading attachment…")
                    is LocalFileState.Unavailable -> Text("Attachment unavailable")
                    is LocalFileState.Ready -> Text(file.file.readText())
                }
            }
        }
    }
}

abstract class MailReviewPanelFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun withMailFixture(
        batchEnabled: Boolean,
        draft: MailDraft = mailDraft(),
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
                fixture.releaseGates()
                compose.runOnUiThread { fixture.close() }
            }
        }
    }

    protected fun withKeyboardInput(recreate: Boolean = true, block: () -> Unit) =
        withTouchModeDisabled {
            if (recreate) compose.activityRule.scenario.recreate()
            block()
        }

    protected fun Fixture.stageFirst(draft: MailDraft, gate: CompletableDeferred<Unit>? = null) {
        compose.runOnIdle {
            if (gate != null) firstDraftReadGate = gate
            setFirstDraft(draft)
            invalidateFirstDraft()
        }
    }

    protected fun openBatch() {
        waitNode(campaignCard)
        node(campaignCard).performClick()
    }

    protected fun node(matcher: SemanticsMatcher) = compose.onNode(matcher)

    protected fun openDraft() {
        compose.onNodeWithTag("mail-review-card").performClick()
    }

    protected fun assertPanelVisible() {
        compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
    }

    protected fun assertPanelClosed() {
        compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
    }

    protected fun clickBack() = compose.onNodeWithContentDescription("Back").performClick()

    protected fun text(label: String, substring: Boolean = false) =
        compose.onNodeWithText(label, substring = substring)

    protected fun scrollDisplayedText(label: String) =
        text(label).performScrollTo().assertIsDisplayed()

    protected fun panelText(label: String) = node(hasText(label) and inPanel)

    protected fun batchRowText(label: String) = node(batchRow and hasText(label))

    protected fun <T> onIdle(block: () -> T): T = compose.runOnIdle(block)

    protected fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        compose.waitUntilAtLeastOneExists(matcher, timeoutMs)

    protected fun waitDisplayed(m: SemanticsMatcher, ms: Long = 10_000) =
        waitNode(m, ms).also { node(m).assertIsDisplayed() }

    protected fun waitText(text: String, timeoutMs: Long = 10_000) =
        waitNode(hasText(text), timeoutMs)

    protected fun assertTextNotShown(vararg labels: String) = labels.forEach {
        compose.onNodeWithText(it).assertDoesNotExist()
    }

    protected fun <T> pauseAndResume(whilePaused: () -> T): T {
        val scenario = compose.activityRule.scenario
        scenario.moveToState(Lifecycle.State.STARTED)
        val result = whilePaused()
        scenario.moveToState(Lifecycle.State.RESUMED)
        return result
    }

    protected fun confirmDeleteDraft() =
        node(
                hasText("Delete") and
                    hasClickAction() and
                    hasAnyAncestor(hasAnyDescendant(hasText("Delete email draft?"))),
            )
            .performClick()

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
                    if (keyboard) add(LocalInputModeManager provides KeyboardInput)
                    addAll(extraProviders)
                }
                fun openUrl(url: String, focusKey: String) {
                    val review = fixture.model.reviewLink(url, TestWebOrigin, TestApiOrigin)
                    if (review != null) {
                        open =
                            TestMailVisit(
                                review = review,
                                focusKey = focusKey,
                                url = url,
                                awaitBatchSwitch =
                                    review is MailReviewLink.Batch &&
                                        fixture.model.switches.value.batchEnabled == null,
                            )
                    } else {
                        fixture.externalLinks += url
                    }
                }
                CompositionLocalProvider(*providers.toTypedArray()) {
                    Column {
                        if (fixture.showConversation) {
                            val singleUrl = "/mail/drafts/$firstMailId"
                            MailReviewCard(
                                review = MailReviewLink.Single(firstMailId),
                                model = fixture.model,
                                canOpen = true,
                                onOpen = { openUrl(singleUrl, "card-single") },
                                focusKey = "card-single",
                                restoreFocusKey = restoreKey,
                                onFocusRestored = { restoreKey = null },
                            ) {
                                Text(
                                    buildAnnotatedString {
                                        withLink(
                                            LinkAnnotation.Clickable("single") {
                                                openUrl(singleUrl, "card-single")
                                            },
                                        ) {
                                            append(singleUrl)
                                        }
                                    },
                                )
                            }
                            if (!standalone) {
                                Text(
                                    buildAnnotatedString {
                                        append("Read the ")
                                        withLink(
                                            LinkAnnotation.Clickable("inline-single") {
                                                openUrl(singleUrl, "inline-single")
                                            },
                                        ) {
                                            append("inline draft")
                                        }
                                        append(" here.")
                                    },
                                )
                                val batchUrl = "/mail/drafts/batch?batch=$mailBatchId"
                                if (inlineBatch) {
                                    Text(
                                        buildAnnotatedString {
                                            append("Read the ")
                                            withLink(
                                                LinkAnnotation.Clickable("inline-batch") {
                                                    openUrl(batchUrl, "inline-batch")
                                                },
                                            ) {
                                                append("inline batch")
                                            }
                                            append(" here.")
                                        },
                                    )
                                } else {
                                    MailReviewCard(
                                        review = MailReviewLink.Batch(mailBatchId),
                                        model = fixture.model,
                                        canOpen = true,
                                        onOpen = { openUrl(batchUrl, "card-batch") },
                                        focusKey = "card-batch",
                                        restoreFocusKey = restoreKey,
                                        onFocusRestored = { restoreKey = null },
                                    ) {
                                        Text(
                                            buildAnnotatedString {
                                                withLink(
                                                    LinkAnnotation.Clickable("batch-fallback") {
                                                        openUrl(batchUrl, "card-batch")
                                                    },
                                                ) {
                                                    append("Release campaign")
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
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
                                        attachmentHost = TestMailAttachmentHost,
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
        var deletes = 0
        val deletedIds = mutableListOf<String>()
        val sends = mutableListOf<String>()
        val batchSends = mutableListOf<List<String>>()
        var deleteFailure: (String) -> ApiFailure? = { null }
        var deleteGate: CompletableDeferred<Unit>? = null
        var onSendBatch: suspend (List<String>) -> MailDraftBatchSendResponse = { ids ->
            MailDraftBatchSendResponse(
                ids.map { id ->
                    val updated = checkNotNull(drafts[id]).copy(status = MailDraftStatus.SENT)
                    drafts[id] = updated
                    MailDraftBatchSendResult(
                        mailDraftId = id,
                        outcome = MailDraftBatchSendOutcome.SENT,
                        mailDraft = updated,
                    )
                },
            )
        }
        var partText: String? = null
        var firstDraftReadGate: CompletableDeferred<Unit>? = null
        var batchReadGate: CompletableDeferred<Unit>? = null
        var switchGate: CompletableDeferred<Unit>? = null
        var switchFailure: ApiFailure? = null
        var reviewedGmail = false
        var switchReads = 0
        var includeUnavailable = true
        var showConversation by mutableStateOf(true)
        var showReview by mutableStateOf(true)
        var partBytes: ByteArray? = null
        val reads = mutableListOf<String>()
        val batchReads = mutableListOf<String>()
        val batchReviewStreams = mutableListOf<String>()
        val externalLinks = mutableListOf<String>()
        val partReads = mutableListOf<String>()
        var reviewStreamHandler: ((String) -> Flow<MailReviewItem>)? = null
        var readPart: suspend () -> ByteArray = { error("Unexpected part") }
        var downloadPartHandler: (suspend (String, String, File, Long) -> Unit)? = null
        private val featureSwitches =
            WorkspaceFeatureSwitches({
                    switchReads++
                    switchGate?.await()
                    switchFailure?.let { throw it }
                    buildSet {
                        if (batchEnabled) add("mailBatchSend")
                        if (bounceEnabled) add("mailBounceStatus")
                        if (reviewedGmail) add("_googleOAuthRemediation")
                    }
                })
                .also { owners.put("switches", it) }
        private val owner =
            object : ViewModel() {
                    val mailDrafts =
                        MailDraftModel(
                            this@Fixture,
                            featureSwitches = featureSwitches,
                            onSessionFailure = { throw AssertionError(it) },
                            scope = viewModelScope,
                        )

                    init {
                        viewModelScope.launch { changes.collect(mailDrafts::onChatChanges) }
                    }
                }
                .also { owners.put("mail", it) }
        val model: MailDraftModel
            get() = owner.mailDrafts

        fun setFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
        }

        fun setSecondDraft(draft: MailDraft) {
            drafts[secondMailId] = draft
        }

        fun replaceFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
            model.refresh(firstMailId)
        }

        fun makeFirstBatchMemberUnavailable() {
            drafts[firstMailId] = null
            invalidateFirstDraft()
        }

        fun invalidateFirstDraft() {
            changes.tryEmit(checkNotNull(chatChanges("mailDraftChanged:$firstMailId")))
        }

        fun resync() {
            changes.tryEmit(ChatChanges(resync = true))
        }

        override suspend fun get(id: String): MailDraft {
            reads += id
            if (id == firstMailId) firstDraftReadGate?.await()
            readFailure?.let { throw it }
            return drafts[id] ?: throw ApiFailure.Http(404, null, null, null)
        }

        private fun batchMembers(): Map<String, MailDraft?> =
            if (singleMemberBatch) mapOf(firstMailId to drafts[firstMailId])
            else
                precedingUnavailable.associateWith { null } +
                    drafts +
                    if (includeUnavailable) mapOf(unavailableMailId to null) else emptyMap()

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchReads += id
            batchReadGate?.await()
            batchFailure?.let { throw it }
            return mailBatch(batchMembers())
        }

        override fun reviewBatch(id: String): Flow<MailReviewItem> {
            batchReviewStreams += id
            val handler = reviewStreamHandler
            if (handler != null) return handler(id)
            return flow {
                for ((memberId, draft) in batchMembers()) {
                    emit(MailReviewItem(mailDraftId = memberId, draft = draft?.toReviewDraft()))
                }
            }
        }

        var onReviewed: suspend (String, String, GmailAnswer?) -> GmailSendResult = { _, _, _ ->
            error("Unexpected Gmail review")
        }

        override suspend fun sendReviewed(id: String, messageId: String, answer: GmailAnswer?) =
            onReviewed(id, messageId, answer)

        override suspend fun send(id: String): MailDraft {
            sends += id
            throw checkNotNull(sendFailure) { "Unexpected send" }
        }

        override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse {
            batchSends += ids
            return onSendBatch(ids)
        }

        override suspend fun delete(id: String) {
            deletes++
            deletedIds += id
            deleteGate?.await()
            deleteFailure(id)?.let { throw it }
            val current = checkNotNull(drafts[id])
            drafts[id] = current.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
        }

        override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray {
            partReads += partId
            return readPart()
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

        private val autoReleasedGates = mutableListOf<() -> Unit>()

        fun gate(): CompletableDeferred<Unit> = gate(Unit)

        fun <T> gate(fallback: T): CompletableDeferred<T> =
            CompletableDeferred<T>().also { deferred ->
                autoReleasedGates += {
                    val _ = deferred.complete(fallback)
                }
            }

        internal fun releaseGates() {
            autoReleasedGates.forEach { it() }
        }

        override fun close() {
            releaseGates()
            owners.clear()
        }
    }
}

internal fun mailDiagramPng(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAABACAAAAAD3vSCjAAAAOUlEQVR4nO3OIQEAAAACIP972hkWWEB6FgEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAYF3YIvEYQCZrA6yAAAAAElFTkSuQmCC",
        )
