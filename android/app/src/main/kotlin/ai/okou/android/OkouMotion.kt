package ai.okou.android

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntSize

internal object OkouMotion {
    const val Short3 = 150
    const val Short4 = 200
    const val Medium1 = 250

    val Standard = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val Enter = CubicBezierEasing(0f, 0f, 0f, 1f)
    val Exit = CubicBezierEasing(0.3f, 0f, 1f, 1f)
    val ContentSize = tween<IntSize>(Medium1, easing = Standard)
}

internal val LocalPlatformAnimationScale = compositionLocalOf<FloatState?> { null }

@Composable
internal fun rememberPlatformAnimationScale(): FloatState {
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
internal fun rememberSystemAnimationScale(): Float =
    (LocalPlatformAnimationScale.current ?: rememberPlatformAnimationScale()).floatValue

@Composable
internal fun rememberReducedMotion(): Boolean =
    rememberSystemAnimationScale() == 0f ||
        rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor == 0f

private class ContentFade(var target: Any) {
    var opacity: Animatable<Float, AnimationVector1D>? = null
}

/** Fade replacement content in place, keeping only the current body live. */
@Composable
internal fun rememberContentFade(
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
    if (opacity == null) return Modifier
    LaunchedEffect(opacity) {
        opacity.animateTo(1f, tween(OkouMotion.Short3, easing = OkouMotion.Standard))
    }
    return Modifier.graphicsLayer { alpha = opacity.value }
}
