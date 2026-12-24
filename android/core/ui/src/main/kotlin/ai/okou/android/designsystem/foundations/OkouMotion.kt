package ai.okou.android.designsystem.foundations

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.ui.unit.dp

/**
 * Okou's one motion vocabulary, named and timed as on iOS `OkouMotion`. A state that fades or tints
 * uses [press], one that moves or resizes a row or a panel uses [transition], a whole page uses
 * [page], and one that unfolds uses [disclosure]. Sheets, predictive back and ripples stay
 * Android's own; every animation that moves content also checks reduced motion
 * (`rememberReducedMotion`).
 */
object OkouMotion {
    /** A press, a hover or a small state change: iOS `press`, 150 ms ease-out. */
    const val pressMillis = 150
    /** A page, panel or content change: iOS `transition`, 250 ms ease-in-out. */
    const val transitionMillis = 250
    /**
     * One whole page sliding over another, which iOS leaves to UIKit's navigation push. A page
     * travels the full width, so it takes longer than a [transition] inside a page, and it eases in
     * for long enough to be seen leaving the edge.
     */
    const val pageMillis = 360
    val pageEasing = CubicBezierEasing(0.35f, 0f, 0.1f, 1f)

    fun <T> page() = tween<T>(pageMillis, easing = pageEasing)

    /** How far a floating control gives under a finger, as iOS interactive glass does. */
    const val pressedScale = 0.95f

    /**
     * Android chrome iOS leaves to UIKit: the levels inside a sheet and a changing title. Page
     * content takes [press], [transition] or [disclosure] instead.
     */
    const val chromeMillis = 200
    /** Material's standard, decelerating and accelerating curves, for that chrome. */
    val standard = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val decelerate = CubicBezierEasing(0f, 0f, 0f, 1f)
    val accelerate = CubicBezierEasing(0.3f, 0f, 1f, 1f)
    /** iOS `press`'s curve, SwiftUI `easeOut`. */
    val pressEasing = CubicBezierEasing(0f, 0f, 0.58f, 1f)
    /** iOS `transition`'s curve, SwiftUI `easeInOut`. */
    val transitionEasing = CubicBezierEasing(0.42f, 0f, 0.58f, 1f)

    /** iOS `press`: 150 ms ease-out. */
    fun <T> press() = tween<T>(pressMillis, easing = pressEasing)

    /** iOS `transition`: 250 ms ease-in-out. */
    fun <T> transition() = tween<T>(transitionMillis, easing = transitionEasing)

    /**
     * iOS `disclosure`'s stiffness: SwiftUI `spring(response: 0.35)` is a unit-mass spring of (2π /
     * 0.35)² ≈ 322.
     */
    const val disclosureStiffness = 322.27f

    /** Unfolding a project or a disclosure: a soft spring with no bounce (iOS 0.35 s response). */
    fun <T> disclosure() =
        spring<T>(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = disclosureStiffness)

    /** iOS For you `dockMotion`'s stiffness: `spring(response: 0.38)`, (2π / 0.38)² ≈ 273.4. */
    const val dockStiffness = 273.4f

    /** iOS For you `dockMotion`'s damping fraction, 0.86: a slight settle, no visible bounce. */
    const val dockDampingRatio = 0.86f

    /** The For you deck docking and the composer under it: iOS `dockMotion`. */
    fun <T> dock() = spring<T>(dampingRatio = dockDampingRatio, stiffness = dockStiffness)

    /**
     * The composer card opening and folding: iOS `ConversationSendTransition`, 220 ms ease-in-out.
     */
    const val composerMillis = 220

    fun <T> composer() = tween<T>(composerMillis, easing = transitionEasing)

    /**
     * A sent message leaving the composer for its bubble. The transcript and the folding composer
     * share this one progress, so nothing arrives before the text does.
     */
    const val sendMillis = 200
    val sendEasing = CubicBezierEasing(0.2f, 0.4f, 0.4f, 1f)

    fun <T> send() = tween<T>(sendMillis, easing = sendEasing)

    /** The activity line fading in once the sent message has landed. */
    const val activityMillis = 160
    /** A message still unconfirmed after this long shows its sending mark. */
    const val sendingIndicatorDelayMillis = 2000

    /** The greeting's words: each rises 14 dp and unblurs 8 dp over 720 ms, 70 ms apart. */
    const val greetingWordMillis = 720
    const val greetingWordStepMillis = 70
    val greetingRise = 14.dp
    val greetingBlur = 8.dp
    /** Web `chat-greeting-token`'s curve, iOS `greetingWord`. */
    val greetingWordEasing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)

    /** The hold-to-talk panel opening from the button, which iOS does not have. */
    const val holdRevealMillis = 400

    /** One dictation level sample; the waveform scrolls one bar per sample. */
    const val waveformSampleMillis = 50

    /** One sweep of a skeleton's shimmer. */
    const val shimmerMillis = 1600
    /**
     * The shimmer band's width as a share of the group's, how much it lifts the grey, its slant.
     */
    const val shimmerBand = 0.4f
    const val shimmerStrength = 0.6f
    const val shimmerSlantDegrees = 12f
    /**
     * A skeleton's breath under reduced motion (Web `okou-skeleton-pulse`), and how far it dims.
     */
    const val skeletonPulseMillis = 2000
    const val skeletonDim = 0.7f

    /** One breath of a running mark, and one turn of the running spinner. */
    const val runningCycleMillis = 2400
    const val runningSpinMillis = 1000
    /** Frames per second of an animated Okou avatar (Web's shared avatar clock). */
    const val avatarFramesPerSecond = 30
    /** Streamed text is published at most this often. */
    const val streamFlushMillis = 120
    /** Routine sync finishes sooner; only a slow sync shows its banner. */
    const val syncBannerDelayMillis = 2500
    /** How long a "Copied" check replaces the copy glyph. */
    const val confirmationMillis = 1500
}
