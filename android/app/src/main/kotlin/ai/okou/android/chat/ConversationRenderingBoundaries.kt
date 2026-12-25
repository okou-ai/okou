package ai.okou.android.chat

import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SettledRunUsage
import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import java.io.File
import okio.ByteString.Companion.encodeUtf8
import org.commonmark.node.Node

internal data class ConversationInputObservation(
    val threadId: String,
    val eventId: String,
    val disposition: TextDisposition?,
)

/** Narrow structured continuation boundary for built-in options and question forms. */
internal interface ConversationDocumentContinuation : ConversationActionContinuation {
    suspend fun sendDocument(
        threadId: String,
        actionId: String,
        prompt: String,
        userMessage: SendRequestVariant1UserMessage,
        sortEventId: String = actionId,
    ): FollowupDelivery

    suspend fun observeInput(threadId: String, eventId: String): ConversationInputObservation
}

/** Pure artifact URL parsing hooks used during conversation markdown parsing and deduplication. */
@Stable
internal interface ConversationArtifactParser {
    val cacheKey: Any
        get() = this

    fun parseArtifact(destination: String): MarkdownArtifactMatch? = null

    fun resolveInlineImage(source: String): String? = null

    fun replyArtifactIdentity(source: String): String? = null
}

/** Conversation-owned identity for an earlier reply artifact moved into the turn footer. */
internal data class ConversationReplyArtifact(
    val link: String,
    val title: String,
    val identity: String,
) {
    // The footer keeps the first link for each artifact, which can have a different fragment.
    // Use the same identity for focus without putting a capability URL into saved state.
    val focusId: String = identity.encodeUtf8().sha256().hex()

    fun turnFocusKey(turnKey: String): String = turnCardFocusKey(turnKey, focusId)
}

internal fun turnCardFocusKey(turnKey: String, focusId: String): String =
    "$turnKey/artifact/$focusId"

internal enum class ConversationRemoteVisualStatus(val failed: Boolean = false) {
    Loading,
    Ready,
    Failed(true),
    Unavailable(true),
}

internal data class ConversationRemoteVisual(
    val bitmap: Bitmap?,
    val isAnimated: Boolean,
    val status: ConversationRemoteVisualStatus,
)

/** Narrow uploaded-attachment thumbnail observer shared by user bubbles and composer previews. */
@Stable
internal interface ConversationAttachmentVisualSource {
    fun canUseUploadedVisual(attachment: ChatAttachmentReference): Boolean

    @Composable
    fun observeRemoteVisual(
        attachment: ChatAttachmentReference,
        widthPx: Int,
        fetch: Boolean,
    ): ConversationRemoteVisual?

    fun retryFailedVisual(attachment: ChatAttachmentReference)
}

/** Host-supplied presentation and actions for artifacts, inline media, and user attachments. */
@Stable
internal interface ConversationArtifactPresentation {
    val parser: ConversationArtifactParser
    val threadId: String?
        get() = null

    val visualSource: ConversationAttachmentVisualSource?
        get() = null

    val hasInlineImages: Boolean
        get() = visualSource != null

    val mediaGalleryEnabled: Boolean
        get() = false

    val canOpenPreview: Boolean
        get() = false

    val restoreKey: String?
        get() = null

    val restoreReply: (() -> Unit)?
        get() = null

    fun restored() {}

    fun withRestoreKey(key: String?): ConversationArtifactPresentation

    fun withoutRestoreKey(): ConversationArtifactPresentation =
        if (restoreKey == null) this else withRestoreKey(null)

    fun withRestoreReply(restore: () -> Unit): ConversationArtifactPresentation = this

    fun withReplyCardFocus(entry: ConversationMessage): ConversationArtifactPresentation {
        val focus = restoreKey ?: return this
        val reply = imageFocusReply(focus) ?: return this
        if ("/card/" !in focus || entry.work.none { it.id == reply }) return this
        // A newer reply moved the card out of the body. Keep its artifact identity.
        return withRestoreKey(turnCardFocusKey(entry.key, focus.substringAfterLast('/')))
    }

    fun authorizedCopyImageNames(): Map<String, String> = emptyMap()

    fun copyHooks(
        imageLabel: String,
        authorizedNames: Map<String, String> = emptyMap(),
    ): MarkdownCopyHooks = MarkdownCopyHooks(imageLabel, authorizedNames)

    fun openArtifactReference(artifactId: String, focusKey: String) {}

    fun openMessageAttachments(
        attachments: List<ChatAttachmentReference>,
        index: Int,
        localFiles: Map<String, File>,
        focusKey: String,
    ) {}

    @Composable
    fun rememberTurnPresentation(turnKey: String): ConversationArtifactPresentation = this

    @Composable
    fun rememberReplyScope(
        artifactTurnKey: String,
        messageId: String,
        markdown: ReplyMarkdown?,
        links: ConversationLinkActions?,
    ): Pair<ConversationArtifactPresentation, ConversationLinkActions?> = this to links

    @Composable
    fun rememberMarkdownEmbeds(
        blocks: List<MarkdownBlock>,
        compactReply: Boolean,
        focusPrefix: String,
        artifactTurnKey: String,
        links: ConversationLinkActions?,
        highlight: ConversationFindHighlight?,
        findImage: String?,
        renderAction: MarkdownActionSlot,
    ): MarkdownEmbedSlots

    @Composable
    fun RemainingArtifacts(
        cards: List<ConversationReplyArtifact>,
        turnKey: String,
        modifier: Modifier = Modifier,
    ) {}
}

/** Per-reply single-link matcher for external actions that inspect a full reply body. */
internal fun interface ConversationReplyExternalAction {
    fun match(blockText: String, destination: String, node: Node): ConversationActionBlock.External?
}

/** Host-supplied classification and rendering for external feature action links and cards. */
@Stable
internal interface ConversationExternalActions {
    /** Value-equal key embedded in [ReplyMarkdownCache.Key] when external capabilities change. */
    val cacheKey: Any

    fun prepareReply(
        blocks: List<HistoryBlock>,
        context: ConversationActionContext,
        messageId: String,
        isOutputReply: Boolean,
        hasSourceSeqId: Boolean,
    ): ConversationReplyExternalAction? = null

    fun classifyUrl(
        value: String,
        context: ConversationActionContext,
    ): ConversationActionBlock? = null

    fun classifyStandaloneUrl(value: String): ConversationActionBlock.External? = null

    val resolveRootQuery: ((String) -> String?)?
        get() = null

    @Composable
    fun Card(
        action: ConversationActionBlock.External,
        messageBlock: String,
        focusPrefix: String,
        links: ConversationLinkActions?,
        modifier: Modifier,
        inlineText: @Composable () -> Unit,
    )
}

/** Host-supplied native link interception and overlay presentation (e.g. mail draft review). */
@Stable
internal interface ConversationExternalLinkHost {
    val hasNativeLinks: Boolean
        get() = false

    val restoreKey: String?
        get() = null

    fun restored() {}

    @Composable
    fun rememberActions(
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
        readingAnchor: () -> ConversationAnchor?,
        restoreKey: String?,
        restored: () -> Unit,
        canOpenTrigger: (ConversationLink) -> Boolean,
    ): ConversationLinkActions

    @Composable
    fun Overlay(
        missing: Boolean,
        onLink: ((ConversationLink, ConversationLinkSource) -> Unit)?,
    ) {}
}

/** Host-supplied playback for voice message blocks in the transcript. */
@Stable
internal interface ConversationVoicePlayback {
    @Composable fun MessagePlayer(clipIds: List<String>)
}

internal val LocalConversationVoicePlayback =
    staticCompositionLocalOf<ConversationVoicePlayback?> { null }

/**
 * Connector slug -> display name lookup for workflow recaps without importing connector UI state.
 */
@Stable
internal fun interface WorkflowRecapConnectorNames {
    @Composable fun collectNames(): Map<String, String>
}

internal val LocalWorkflowRecapConnectorNames =
    staticCompositionLocalOf<WorkflowRecapConnectorNames?> { null }

@Immutable
internal data class ConversationUsageRow(
    val key: String,
    val label: String,
    val credits: Long,
)

internal typealias ConversationUsageRowsFormatter =
    @Composable (SettledRunUsage) -> List<ConversationUsageRow>
