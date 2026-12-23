package ai.okou.android.chat

import ai.okou.android.OkouTheme
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.httpError
import ai.okou.android.artifacts.LocalFileState
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.core.ui.R as UiR
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = MailTestApplication::class)
abstract class MailReviewPanelFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected fun withMailFixture(
        draft: MailDraft = mailDraft(),
        readFailure: ApiFailure? = null,
        batchFailure: ApiFailure? = null,
        sendFailure: ApiFailure? = null,
        precedingUnavailable: List<String> = emptyList(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        singleMemberBatch: Boolean = false,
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
                draft = draft,
                readFailure = readFailure,
                batchFailure = batchFailure,
                sendFailure = sendFailure,
                precedingUnavailable = precedingUnavailable,
                moreDrafts = moreDrafts,
                singleMemberBatch = singleMemberBatch,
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

    protected fun Fixture.stageFirst(
        draft: MailDraft,
        gate: CompletableDeferred<Unit>? = null,
    ): Unit = compose.runOnIdle {
        if (gate != null) firstDraftReadGate = gate
        setFirstDraft(draft)
        invalidateFirstDraft()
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

    /** The notice or control that says [label], not the Status row that repeats a draft's state. */
    protected fun panelText(label: String) =
        node(hasText(label) and hasText("Status").not() and inPanel)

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
                hasText("Discard") and
                    hasClickAction() and
                    hasAnyAncestor(hasAnyDescendant(hasText("Discard this draft?"))),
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

    private data class TestMailVisit(
        val review: MailReviewLink,
        val focusKey: String,
        val url: String,
    )

    private object KeyboardInput : InputModeManager {
        override val inputMode = InputMode.Keyboard

        override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
    }

    protected class Fixture(
        draft: MailDraft = mailDraft(),
        readFailure: ApiFailure? = null,
        private val batchFailure: ApiFailure? = null,
        var sendFailure: ApiFailure? = null,
        private val precedingUnavailable: List<String> = emptyList(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        private val singleMemberBatch: Boolean = false,
    ) : MailDraftServiceFixture(changesBufferCapacity = 1, readFailure = readFailure) {
        private val drafts =
            mutableMapOf<String, MailDraft?>(
                    firstMailId to draft,
                    secondMailId to mailDraft("Quarterly follow-up"),
                )
                .apply { putAll(moreDrafts) }
        val deletes: Int
            get() = deletedIds.size

        var deleteGate: CompletableDeferred<Unit>? = null
        var partText: String? = null
        var firstDraftReadGate: CompletableDeferred<Unit>? = null
        var batchReadGate: CompletableDeferred<Unit>? = null
        var switchFailure: ApiFailure? = null
        var reviewedGmail = false
        var includeUnavailable = true
        var showConversation by mutableStateOf(true)
        var showReview by mutableStateOf(true)
        var partBytes: ByteArray? = null
        val externalLinks = mutableListOf<String>()
        var readPart: suspend () -> ByteArray = { error("Unexpected part") }
        var downloadPartHandler: (suspend (String, String, File, Long) -> Unit)? = null

        init {
            onSwitches = {
                switchFailure?.let { throw it }
                if (reviewedGmail) setOf("_googleOAuthRemediation") else emptySet()
            }
            beforeDelete = { deleteGate?.await() }
            onPart = { _, _, _ -> readPart() }
            onDownloadPart = { id, partId, file, maxBytes ->
                val handler = downloadPartHandler
                if (handler != null) {
                    handler(id, partId, file, maxBytes)
                } else {
                    val bytes = partBytes
                    if (bytes != null) file.writeBytes(bytes)
                    else file.writeText(checkNotNull(partText) { "Unexpected part download" })
                }
            }
        }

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

        override fun draftFor(id: String): MailDraft? = drafts[id]

        override fun storeDraft(id: String, draft: MailDraft) {
            drafts[id] = draft
        }

        override fun batchMembers(): Map<String, MailDraft?> =
            if (singleMemberBatch) mapOf(firstMailId to drafts[firstMailId])
            else
                precedingUnavailable.associateWith { null } +
                    drafts +
                    if (includeUnavailable) mapOf(unavailableMailId to null) else emptyMap()

        override suspend fun beforeGet(id: String) {
            if (id == firstMailId) firstDraftReadGate?.await()
        }

        override suspend fun beforeGetBatch() {
            batchReadGate?.await()
            batchFailure?.let { throw it }
        }

        override suspend fun send(id: String): MailDraft {
            sends += id
            throw checkNotNull(sendFailure) { "Unexpected send" }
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
            super.close()
        }
    }
}

open class MailDraftServiceFixture(
    changesBufferCapacity: Int = 0,
    var readFailure: ApiFailure? = null,
) : MailDraftService, AutoCloseable {
    private val store = ViewModelStore()
    val changes = MutableSharedFlow<ChatChanges>(extraBufferCapacity = changesBufferCapacity)
    val reads = mutableListOf<String>()
    val batchReads = mutableListOf<String>()
    val batchReviewStreams = mutableListOf<String>()
    val sends = mutableListOf<String>()
    val batchSends = mutableListOf<List<String>>()
    val deletedIds = mutableListOf<String>()
    val partReads = mutableListOf<String>()
    val reviewActions = mutableListOf<GmailAction>()
    val sessionFailures = mutableListOf<ApiFailure>()
    var onSwitches: suspend () -> Set<String> = { emptySet() }
    var onSessionFailure: (ApiFailure) -> Unit = { throw AssertionError(it) }
    var reviewStreamHandler: ((String) -> Flow<MailReviewItem>)? = null
    var beforeDelete: suspend () -> Unit = {}
    var deleteFailure: (String) -> ApiFailure? = { null }
    var onSend: suspend (MailDraft) -> MailDraft = { it.copy(status = MailDraftStatus.SENT) }
    var onDelete: (MailDraft) -> MailDraft = {
        it.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
    }
    var onPart: (suspend (String, String, Long) -> ByteArray)? = null
    var onDownloadPart: (suspend (String, String, File, Long) -> Unit)? = null
    var onReviewed: suspend (String, String, GmailAnswer?) -> GmailSendResult = { _, _, _ ->
        error("Unexpected Gmail review")
    }
    var onSendBatch: suspend (List<String>) -> MailDraftBatchSendResponse = { ids ->
        MailDraftBatchSendResponse(
            ids.map { id ->
                val updated = checkNotNull(draftFor(id)).copy(status = MailDraftStatus.SENT)
                storeDraft(id, updated)
                MailDraftBatchSendResult(
                    mailDraftId = id,
                    outcome = MailDraftBatchSendOutcome.SENT,
                    mailDraft = updated,
                )
            },
        )
    }
    private val featureSwitches =
        WorkspaceFeatureSwitches({ onSwitches() }).also { store.put("switches", it) }
    private val owner =
        object : ViewModel() {
                val mailDrafts =
                    MailDraftModel(
                        this@MailDraftServiceFixture,
                        featureSwitches = featureSwitches,
                        onSessionFailure = {
                            sessionFailures += it
                            onSessionFailure(it)
                        },
                        scope = viewModelScope,
                    )

                init {
                    viewModelScope.launch { changes.collect(mailDrafts::onChatChanges) }
                }
            }
            .also { store.put("mail", it) }
    val model: MailDraftModel
        get() = owner.mailDrafts

    protected open fun draftFor(id: String): MailDraft? = null

    protected open fun storeDraft(id: String, draft: MailDraft) = Unit

    protected open fun batchMembers(): Map<String, MailDraft?> = emptyMap()

    protected open suspend fun beforeGet(id: String) = Unit

    protected open suspend fun beforeGetBatch() = Unit

    override suspend fun get(id: String): MailDraft {
        reads += id
        beforeGet(id)
        readFailure?.let { throw it }
        return draftFor(id) ?: throw httpError(404)
    }

    override suspend fun getBatch(id: String): MailDraftBatch {
        batchReads += id
        beforeGetBatch()
        return mailBatch(batchMembers())
    }

    override fun reviewBatch(id: String): Flow<MailReviewItem> {
        batchReviewStreams += id
        val handler = reviewStreamHandler
        if (handler != null) return handler(id)
        val snapshot = batchMembers()
        return flow {
            for ((memberId, draft) in snapshot) {
                emit(MailReviewItem(mailDraftId = memberId, draft = draft?.toReviewDraft()))
            }
        }
    }

    override suspend fun reviewGmail(
        id: String,
        messageId: String,
        answer: GmailAnswer?,
        action: GmailAction,
    ): GmailSendResult {
        reviewActions += action
        return onReviewed(id, messageId, answer)
    }

    override suspend fun send(id: String): MailDraft {
        sends += id
        return onSend(checkNotNull(draftFor(id))).also { storeDraft(id, it) }
    }

    override suspend fun sendBatch(ids: List<String>): MailDraftBatchSendResponse {
        batchSends += ids
        return onSendBatch(ids)
    }

    override suspend fun delete(id: String) {
        deletedIds += id
        beforeDelete()
        deleteFailure(id)?.let { throw it }
        storeDraft(id, onDelete(checkNotNull(draftFor(id))))
    }

    override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray {
        partReads += partId
        return onPart?.invoke(id, partId, maxBytes) ?: error("Unexpected part read")
    }

    override suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) {
        onDownloadPart?.invoke(id, partId, file, maxBytes) ?: error("Unexpected part download")
    }

    override fun close() = store.clear()
}

internal fun mailDiagramPng(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAABACAAAAAD3vSCjAAAAOUlEQVR4nO3OIQEAAAACIP972hkWWEB6FgEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAYF3YIvEYQCZrA6yAAAAAElFTkSuQmCC",
        )
