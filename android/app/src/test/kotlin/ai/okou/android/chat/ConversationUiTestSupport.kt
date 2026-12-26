package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.artifacts.*
import ai.okou.android.chat.ConversationActionBlock as ActionBlock
import ai.okou.android.chat.ExternalConversationActionBlock as ExternalBlock
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Base64
import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.Dp
import java.util.TimeZone
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.commonmark.node.Node
import org.junit.Assert.*

internal fun testAnimatedGifBytes(): ByteArray =
    Base64.decode(
        "R0lGODlhAQABAIAAAP8AAAAA/yH5BAAKAAAALAAAAAABAAEAAAICRAEAIfkEAAoAAAAsAAAAAAEAAQAAAgJMAQA7",
        Base64.DEFAULT,
    )

internal fun historyWithInput(
    threadId: String,
    eventId: String,
    outcome: FollowupDelivery = FollowupDelivery.Sent,
) =
    ConversationUiState(
        thread = testConfirmedChat(threadId),
        transcript =
            HistoryTranscript(
                listOf(
                    HistoryMessage(eventId, null, HistoryRole.User, emptyList(), sourceSeqId = 1),
                ),
                HistoryExecution.Idle,
                0,
                persistedIds = setOf(eventId),
                pendingInputIds =
                    if (outcome == FollowupDelivery.Sent) setOf(eventId) else emptySet(),
                inputReceipts = mapOf(eventId to outcome),
            ),
    )

internal fun assertApproxDp(expected: Dp, actual: Dp) =
    assertEquals(expected.value, actual.value, 1f)

internal fun ComposeRuleFixture.checkTimestampRefresh(context: Context, mount: () -> Unit) {
    val setting = Settings.System.TIME_12_24
    val previousHourCycle = Settings.System.getString(context.contentResolver, setting)
    val previousZone = TimeZone.getDefault()
    try {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        Settings.System.putString(context.contentResolver, setting, "24")
        mount()
        text("18:30", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            context.sendBroadcast(Intent(Intent.ACTION_TIMEZONE_CHANGED))
        }
        waitExists(hasText("10:30", substring = true), 3_000)
        compose.runOnIdle { Settings.System.putString(context.contentResolver, setting, "12") }
        waitExists(hasText("AM", substring = true), 3_000)
    } finally {
        Settings.System.putString(context.contentResolver, setting, previousHourCycle)
        TimeZone.setDefault(previousZone)
    }
}

internal abstract class ConversationLinkFixture {
    protected val threadId = "01a24a49-3810-796a-a869-67ff8a19c3ee"
    protected val otherThreadId = "01a24a49-3810-796a-a869-67ff8a19c3ff"
    protected val deviceId = "11111111-1111-4111-8111-111111111111"
    protected val actionId = "22222222-2222-4222-8222-222222222222"
    protected val accountId = "33333333-3333-4333-8333-333333333333"
    protected val requestId = "44444444-4444-4444-8444-444444444444"
    protected val authorizeUrl =
        "/connectors/github/connect?threadId=$threadId&callbackPrompt=Continue"
    protected val customConnectUrl = "/connectors/_my-conn/connect?threadId=$threadId"
    protected val reconnectUrl =
        "/connectors/custom:$accountId/reconnect/$deviceId?threadId=$threadId"
    protected val permissionsUrl =
        "/connectors/permissions?ref=github&permission=read&orgId=org_1&userId=user_1&threadId=$threadId&callbackPrompt=Check+tax+%2B+fees&method=GET&path=%2Ffiles&reason=Review"
    protected val actionContext =
        ConversationActionContext(threadId, orgId = "org_1", userId = "user_1")

    protected fun markdownNodes(source: String): List<Node> {
        fun descend(parent: Node): Sequence<Node> =
            sequenceOf(parent) + generateSequence(parent.firstChild) { it.next }.flatMap(::descend)
        return descend(parseConversationMarkdownWithLinks(source)).toList()
    }

    protected fun bareLinks(source: String): List<BareConversationLink> =
        markdownNodes(source).filterIsInstance<BareConversationLink>()

    protected fun assertWebPath(path: String) {
        val url = if (path.startsWith("/")) "${BuildConfig.WEB_ORIGIN}$path" else path
        assertEquals(path, ConversationLink.Web(url.toHttpUrl()), conversationLink(path))
    }

    protected fun action(url: String) = classifyConversationActionUrl(url, actionContext)

    protected fun assertRemoteRequest(url: String, request: RemoteDeviceRequest) =
        assertEquals(url, ExternalBlock.RemoteDevice(url, request), action(url))

    protected fun assertUnavailable(url: String) =
        assertEquals(url, ActionBlock.Unavailable(url), action(url))

    protected fun assertUnavailable(urls: List<String>) = urls.forEach(::assertUnavailable)
}

@Composable
internal fun DraftAttachmentPreviewHost(
    model: ChatComposerModel,
    attachments: List<DraftChatAttachment>,
    progress: Map<String, Int> = emptyMap(),
    threadId: String = "",
    openUploaded: ((ChatAttachmentReference) -> Unit)? = null,
    previewTarget: ComposerTarget? = null,
    wide: Boolean = false,
    openLocalPreview: (ChatDraftPreviewTarget) -> Unit = { preview ->
        if (previewTarget != null) {
            val chatDraftPreviewVisit =
                ChatDraftPreviewVisit(
                    composerTarget = previewTarget,
                    draftKey = ServerDraftTarget().key,
                    target = preview,
                    restoreKeyboard = false,
                )
            model.showDraftPreview(chatDraftPreviewVisit)
        } else {
            error("Unexpected local preview")
        }
    },
) {
    val previews =
        rememberWorkspaceComposerAttachmentPreviews(
            model = model,
            target = previewTarget ?: ComposerTarget(),
            threadId = threadId,
            inlineImages = null,
            openUploadedAttachment = openUploaded,
        )
    ChatDraftAttachments(
        model = model,
        attachments = attachments,
        progress = progress,
        reselect = {},
        previews = previews,
        openLocalPreview = openLocalPreview,
        restoreImage = null,
        onImageFocusRestored = {},
    )
    if (previewTarget != null)
        model.draftPreviewVisit?.let { visit ->
            ChatDraftPreviewViewer(
                model = model,
                target = previewTarget,
                visit = visit,
                attachments = attachments,
                wide = wide,
                onBack = { model.showDraftPreview(null) },
            )
        }
}

internal val inResults = inTag("chat_search_results")

internal fun ComposeRuleFixture.assertSearchCount(
    domain: String,
    count: Int?,
    hasMore: Boolean = false,
) {
    val heading = hasText(domain) and inResults
    if (count == null) {
        node(heading and SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription))
            .assertDoesNotExist()
        return
    }
    val announcement = if (hasMore) "At least $count results" else "Results: $count"
    awaitMatch(heading and stateDesc(announcement)).assertIsDisplayed()
    val label = if (hasMore) "$count+" else count.toString()
    node(hasText(label) and inResults, useUnmergedTree = true).assertIsDisplayed()
    node(hasText(label) and inResults).assertDoesNotExist()
}
