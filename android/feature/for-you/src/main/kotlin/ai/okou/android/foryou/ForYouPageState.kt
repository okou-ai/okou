package ai.okou.android.foryou

import ai.okou.android.state.RecentPageState
import ai.okou.android.state.SavedStatePolicy
import ai.okou.android.state.rememberRecentPageState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.remember

internal enum class ForYouFocusReturn {
    Source,
    Feedback,
    Direction,
}

@Stable
class ForYouPageState
internal constructor(
    internal val cardPositions: RecentPageState,
    internal val editorState: RecentPageState,
) {
    val lastCardId: String?
        get() = cardPositions.lastId

    fun open(cardId: String) {
        cardPositions.open(cardId)
        editorState.open(cardId)
    }
}

@Composable
fun rememberForYouPageState(): ForYouPageState {
    val cardPositions =
        rememberRecentPageState(SavedStatePolicy.FOR_YOU_CARD_STATES, saveOnlyOpened = true)
    val editorState = rememberRecentPageState(SavedStatePolicy.FOR_YOU_CARD_STATES)
    return remember(cardPositions, editorState) { ForYouPageState(cardPositions, editorState) }
}
