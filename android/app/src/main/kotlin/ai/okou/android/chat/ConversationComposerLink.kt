package ai.okou.android.chat

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalConversationComposerLink =
    staticCompositionLocalOf<ConversationComposerLink?> { null }

/**
 * The transcript publishes Stop and the suggested next message. The composer reads only the answers
 * it draws and does not recompose with each streamed chunk. Transcript actions go through the
 * mounted editor at click time, including when a panel opened since the last composition.
 */
@Stable
internal class ConversationComposerLink : ComposerConversationHost {
    private var controls by
        mutableStateOf<ConversationRunControls?>(null, referentialEqualityPolicy())

    override var followup by mutableStateOf<String?>(null)
        private set

    override val canStop by derivedStateOf { controls?.canStop == true }
    override val stopping by derivedStateOf { controls?.stopping == true }

    fun publish(controls: ConversationRunControls?, followup: String?) {
        this.controls = controls
        this.followup = followup?.takeIf { it.isNotBlank() }
    }

    override fun stop() {
        controls?.stop()
    }

    private var activeEditor: (() -> ChatComposerModel?)? = null
    private var changeModel: (() -> Unit)? = null

    override fun bindEditor(activeEditor: (() -> ChatComposerModel?)?, changeModel: (() -> Unit)?) {
        this.activeEditor = activeEditor
        this.changeModel = changeModel
    }

    fun retryRejectedSend(threadId: String, eventId: String) {
        activeEditor?.invoke()?.retryRejectedSend(threadId, eventId)
    }

    fun recover(target: ComposerTarget, failureId: String) {
        activeEditor?.invoke()?.recover(target, failureId)
    }

    fun checkRecoveryReset(target: ComposerTarget, failureId: String, key: String) {
        activeEditor?.invoke()?.checkRecoveryReset(target, failureId, key)
    }

    fun canOpenPanel() = activeEditor?.invoke() != null

    fun openModel() {
        if (canOpenPanel()) changeModel?.invoke()
    }
}
