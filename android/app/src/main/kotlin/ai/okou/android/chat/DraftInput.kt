package ai.okou.android.chat

/**
 * The next draft of one ordinary first send. The composer retains it with the pending request
 * across owner replacement. Only the main-thread composer and its inputs mutate it.
 */
internal class FollowUpDraft(
    private val origin: String,
    val sync: DraftSyncSession = DraftSyncSession(),
) {
    private val inputs = mutableSetOf<DraftInput>()
    private var keepInNewChat = false
    // On rejection an explicit clear must win over the original choice.
    var visualizationEdited = false
    var destination: ComposerTarget? = null
        private set

    fun start(input: DraftInput) {
        inputs += input
    }

    fun finish(input: DraftInput) {
        inputs -= input
    }

    fun editedFrom(source: String) {
        if (source != origin) keepInNewChat = true
    }

    fun attached(input: DraftInput) {
        // The same entry can already be composing a different follow-up when a result arrives.
        if (input !in inputs) keepInNewChat = true else editedFrom(input.source)
    }

    // Resolve once, including inputs whose bytes or transcript have not arrived yet.
    fun moveTo(threadId: String): Boolean {
        if (keepInNewChat || inputs.any { it.source != origin }) return false
        destination = ComposerTarget(threadId)
        return true
    }
}

/** A live result follows the draft it started in. Saved keys can bind after journal restoration. */
internal class DraftInput(private val originalKey: String, val source: String = originalKey) :
    AutoCloseable {
    private var bound = false
    private var followUp: FollowUpDraft? = null
    private var created: ComposerTarget? = null

    fun bind(threadId: String?, sharedDraft: FollowUpDraft?) {
        if (bound) return
        bound = true
        if (threadId != null && (originalKey == "new:" || originalKey == "thread:$threadId")) {
            created = ComposerTarget(threadId)
        } else if (originalKey == "new:") {
            followUp = sharedDraft
            followUp?.start(this)
        }
    }

    override fun close() {
        followUp?.finish(this)
    }

    private val destination: ComposerTarget?
        get() = created ?: followUp?.destination

    val key: String
        get() = destination?.key ?: originalKey

    fun editorTarget(state: ComposerState, editor: ComposerTarget): ComposerTarget? =
        destination ?: editor.takeIf { state.draftKey(it) == key }
}
