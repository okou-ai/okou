package ai.okou.android

import ai.okou.android.designsystem.foundations.OkouMotion
import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.withInfiniteAnimationFrameMillis
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.LongState
import androidx.compose.runtime.MutableLongState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

val LocalPlatformAnimationScale = compositionLocalOf<FloatState?> { null }

@Composable
fun rememberPlatformAnimationScale(): FloatState {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val setting = Settings.Global.ANIMATOR_DURATION_SCALE
    fun readScale() = Settings.Global.getFloat(resolver, setting, 1f)

    // Compose's cached scale can lag a change made between Android windows.
    val scale = remember(resolver) { mutableFloatStateOf(readScale()) }
    DisposableEffect(resolver) {
        val observer =
            object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    scale.floatValue = readScale()
                }
            }
        resolver.registerContentObserver(Settings.Global.getUriFor(setting), false, observer)
        scale.floatValue = readScale()
        onDispose { resolver.unregisterContentObserver(observer) }
    }
    return scale
}

// Artifact viewers forward the system scale into animation scopes that can cross windows.
@Composable
fun rememberSystemAnimationScale(): Float =
    (LocalPlatformAnimationScale.current ?: rememberPlatformAnimationScale()).floatValue

@Composable
fun rememberReducedMotion(): Boolean =
    rememberSystemAnimationScale() == 0f ||
        rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f

/** True while decorative or status animations should run: motion is enabled and visible. */
@Composable
fun rememberAnimationActive(reducedMotion: Boolean = rememberReducedMotion()): Boolean =
    !reducedMotion && rememberEffectiveLifecycleState().isAtLeast(Lifecycle.State.STARTED)

/**
 * Shared demand-driven millisecond frame clock provided by `OkouTheme`. A single frame loop runs
 * only while at least one animated consumer is attached and the host lifecycle is at least
 * [Lifecycle.State.STARTED].
 */
internal class OkouAnimationClock {
    private var activeCount = 0
    private val activeFlow = MutableStateFlow(false)

    internal val frameMillisState: MutableLongState = mutableLongStateOf(0L)

    internal val active: StateFlow<Boolean>
        get() = activeFlow

    internal val subscriberCount: Int
        get() = activeCount

    fun acquire() {
        activeCount++
        if (activeCount == 1) {
            activeFlow.value = true
        }
    }

    fun release() {
        check(activeCount > 0) { "OkouAnimationClock.release() called with no active subscribers" }
        activeCount--
        if (activeCount == 0) {
            activeFlow.value = false
            frameMillisState.longValue = 0L
        }
    }
}

internal val LocalOkouAnimationClock = staticCompositionLocalOf<OkouAnimationClock?> { null }

@Composable
internal fun OkouAnimationClockDriver(clock: OkouAnimationClock) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(clock, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            clock.active.collectLatest { isActive ->
                if (isActive) {
                    runAnimationFrameMillisLoop { clock.frameMillisState.longValue = it }
                }
            }
        }
    }
}

@Composable
internal fun rememberAnimationFrameMillis(active: Boolean): LongState {
    val sharedClock = LocalOkouAnimationClock.current
    if (sharedClock != null) {
        if (active) {
            DisposableEffect(sharedClock) {
                sharedClock.acquire()
                onDispose { sharedClock.release() }
            }
        }
        return sharedClock.frameMillisState
    }
    val localFrameMillis = remember { mutableLongStateOf(0L) }
    if (active) {
        LaunchedEffect(Unit) {
            runAnimationFrameMillisLoop { value -> localFrameMillis.longValue = value }
        }
    }
    return localFrameMillis
}

internal suspend fun runAnimationFrameMillisLoop(onFrameMillis: (Long) -> Unit) {
    while (true) {
        withInfiniteAnimationFrameMillis(onFrameMillis)
    }
}

internal fun animationCycleFraction(frameMillis: Long, periodMillis: Long): Float =
    Math.floorMod(frameMillis, periodMillis) / periodMillis.toFloat()

/** Unfold layout size changes with the one disclosure spring, honoring reduced motion. */
@Composable
fun Modifier.okouAnimateContentSize(
    alignment: Alignment = Alignment.TopStart,
    enabled: Boolean = true,
    animationSpec: FiniteAnimationSpec<IntSize> = OkouMotion.disclosure(),
): Modifier =
    if (enabled && !rememberReducedMotion()) {
        animateContentSize(animationSpec = animationSpec, alignment = alignment)
    } else this

private class ContentFade(var target: Any) {
    var opacity: Animatable<Float, AnimationVector1D>? = null
}

/** Fade replacement content in place, keeping only the current body live. */
@Composable
fun Modifier.contentFade(
    target: Any,
    resetKey: Any? = null,
    enabled: Boolean = true,
): Modifier {
    val viewport = LocalWindowInfo.current.containerSize
    val animate = enabled && !rememberReducedMotion()
    val fade = remember(viewport, resetKey, animate) { ContentFade(target) }
    val opacity =
        remember(fade, target) {
            if (!animate || fade.target == target) null
            else Animatable(fade.opacity?.value?.takeIf { it < 1f } ?: 0.7f)
        }
    SideEffect {
        fade.target = target
        fade.opacity = opacity
    }
    if (opacity == null) return this
    LaunchedEffect(opacity) {
        opacity.animateTo(1f, OkouMotion.press())
    }
    return graphicsLayer { alpha = opacity.value }
}
