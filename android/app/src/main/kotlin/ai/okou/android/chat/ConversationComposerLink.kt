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
 * it draws and does not recompose with each streamed chunk. In return it lets conversation actions
 * check the current panels and open the same model picker as the toolbar.
 */
@Stable
internal class ConversationComposerLink {
    private var controls by
        mutableStateOf<ConversationRunControls?>(null, referentialEqualityPolicy())

    var followup by mutableStateOf<String?>(null)
        private set

    val canStop by derivedStateOf { controls?.canStop == true }
    val stopping by derivedStateOf { controls?.stopping == true }

    fun publish(controls: ConversationRunControls?, followup: String?) {
        this.controls = controls
        this.followup = followup?.takeIf { it.isNotBlank() }
    }

    fun stop() {
        controls?.stop()
    }

    private var covered: (() -> Boolean)? = null
    private var changeModel: (() -> Unit)? = null

    fun bindEditor(covered: (() -> Boolean)?, changeModel: (() -> Unit)?) {
        this.covered = covered
        this.changeModel = changeModel
    }

    fun editorCovered() = covered?.invoke() == true

    fun openModel() {
        changeModel?.invoke()
    }
}
