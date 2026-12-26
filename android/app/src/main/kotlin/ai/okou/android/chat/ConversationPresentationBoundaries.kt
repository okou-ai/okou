package ai.okou.android.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import java.io.File
import kotlinx.serialization.json.JsonElement

/**
 * Current-thread unread and cached-read eligibility supplied by the workspace host. List policy and
 * unread-intent rules stay with the chat list owner.
 */
@Stable
internal interface ConversationThreadState {
    val unread: Boolean

    fun canConfirmCachedRead(boundary: HistoryReadBoundary?): Boolean
}

internal object EmptyConversationThreadState : ConversationThreadState {
    override val unread: Boolean = false

    override fun canConfirmCachedRead(boundary: HistoryReadBoundary?): Boolean = false
}

@Stable
internal class StaticConversationThreadState(
    unread: Boolean = false,
    private val confirmCachedRead: (HistoryReadBoundary?) -> Boolean = { false },
) : ConversationThreadState {
    override var unread: Boolean by mutableStateOf(unread)

    override fun canConfirmCachedRead(boundary: HistoryReadBoundary?): Boolean =
        confirmCachedRead(boundary)
}

internal data class ConversationToolbarActionState(
    val canManage: Boolean = false,
    val busy: Boolean = false,
)

internal enum class ConversationLocalMessageDisposition {
    Pending,
    Rejected,
    Revoked,
    Settled,
}

internal data class ConversationLocalMessage(
    val eventId: String,
    val text: String,
    val disposition: ConversationLocalMessageDisposition? = null,
    val sending: Boolean = false,
    val canRetry: Boolean = false,
    val attachments: List<ChatAttachmentReference> = emptyList(),
    val attachmentFiles: Map<String, File> = emptyMap(),
    val structuredUserMessage: JsonElement? = null,
    val visualization: VisualizationSelection? = null,
)

internal data class ConversationSelectionRange(val start: Int, val end: Int)

internal data class ConversationSelectionQuote(
    val quote: String,
    val eventId: String? = null,
    val range: ConversationSelectionRange? = null,
)

/**
 * Host sink receiving the active conversation's Stop control and suggested follow-up. Concrete
 * editor mounting and composer actions remain with the workspace host.
 */
@Stable
internal interface ConversationRunControlHost {
    fun publish(controls: ConversationRunControls?, followup: String?)
}

/**
 * Isolates Stop and suggested-follow-up reads from streamed transcript chunks. Only changes to
 * [canStop], [stopping], or [followup] invalidate readers.
 */
@Stable
internal class ConversationRunControlBridge : ConversationRunControlHost {
    private var controls by
        mutableStateOf<ConversationRunControls?>(null, referentialEqualityPolicy())

    var followup by mutableStateOf<String?>(null)
        private set

    val canStop by derivedStateOf { controls?.canStop == true }
    val stopping by derivedStateOf { controls?.stopping == true }

    override fun publish(controls: ConversationRunControls?, followup: String?) {
        this.controls = controls
        this.followup = followup?.takeIf { it.isNotBlank() }
    }

    fun stop() {
        controls?.stop()
    }
}
