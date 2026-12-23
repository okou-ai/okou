package ai.okou.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

/**
 * The touch feedback iOS gives through `sensoryFeedback`, named by meaning. Android plays the
 * nearest system effect, so the phone's own touch feedback setting stays in charge.
 */
enum class OkouHaptic(internal val type: HapticFeedbackType) {
    /** iOS `.impact(weight: .light)`: a message leaves the composer. */
    Send(HapticFeedbackType.ContextClick),
    /** iOS `.impact(weight: .medium)`: a run is asked to stop. */
    Stop(HapticFeedbackType.VirtualKey),
    /** iOS `.selection`: a value was picked or a suggestion accepted. */
    Selection(HapticFeedbackType.TextHandleMove),
    /** iOS `.success`: a copy or another short action finished. */
    Success(HapticFeedbackType.Confirm),
    /** iOS `.error`: a problem appeared that the reader has to act on. */
    Error(HapticFeedbackType.Reject),
    /** iOS `.start`: the microphone began recording. */
    RecordStart(HapticFeedbackType.LongPress),
}

/** Plays an [OkouHaptic]; call it from the action itself, never from recomposition. */
@Composable
fun rememberOkouHaptics(): (OkouHaptic) -> Unit {
    val feedback = LocalHapticFeedback.current
    return remember(feedback) { { haptic -> feedback.performHapticFeedback(haptic.type) } }
}
