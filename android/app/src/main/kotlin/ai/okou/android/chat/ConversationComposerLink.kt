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
 * What the open conversation offers its composer: stopping the current run, and the suggested next
 * message. The transcript publishes both. The run controls change with every streamed chunk, so the
 * composer reads only the answers it draws and does not recompose with the text.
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
}
