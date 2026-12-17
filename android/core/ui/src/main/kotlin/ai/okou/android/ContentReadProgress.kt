package ai.okou.android

import androidx.annotation.StringRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.progressSemantics
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

private val ReadProgressEnter = tween<Float>(OkouMotion.Short3, easing = OkouMotion.Enter)
private val ReadProgressExit = tween<Float>(OkouMotion.Short3, easing = OkouMotion.Exit)

@Composable
fun ContentReadProgress(
    @StringRes label: Int,
    visible: Boolean,
    modifier: Modifier = Modifier,
) {
    val opacity = remember { Animatable(0f) }
    val hasOpacity by remember { derivedStateOf { opacity.value > 0f } }
    if (!visible && !hasOpacity) return

    val reducedMotion = rememberReducedMotion()
    LaunchedEffect(visible, reducedMotion) {
        val target = if (visible) 1f else 0f
        if (opacity.value == target) return@LaunchedEffect
        // Keep the tween when retargeting. AnimatedVisibility switches to a spring on interruption.
        if (reducedMotion) opacity.snapTo(target)
        else opacity.animateTo(target, if (visible) ReadProgressEnter else ReadProgressExit)
    }
    if (!visible && reducedMotion) return

    Box(if (reducedMotion) modifier else modifier.graphicsLayer { alpha = opacity.value }) {
        ReadProgressIndicator(label, announce = visible, reducedMotion = reducedMotion)
    }
}

@Composable
private fun ReadProgressIndicator(
    @StringRes label: Int,
    announce: Boolean,
    reducedMotion: Boolean,
) {
    val bounds = Modifier.fillMaxWidth().height(4.dp)
    val modifier =
        if (announce) {
            val description = stringResource(label)
            bounds.semantics { contentDescription = description }
        } else {
            bounds.clearAndSetSemantics { hideFromAccessibility() }
        }
    OkouLinearProgressIndicator(modifier, reducedMotion = reducedMotion)
}

@Composable
fun OkouLinearProgressIndicator(
    modifier: Modifier,
    reducedMotion: Boolean = rememberReducedMotion(),
) {
    if (!reducedMotion) {
        LinearProgressIndicator(
            modifier = modifier,
            strokeCap = StrokeCap.Round,
        )
    } else {
        val trackColor = ProgressIndicatorDefaults.linearTrackColor
        val indicatorColor = ProgressIndicatorDefaults.linearColor
        Box(
            modifier.defaultMinSize(minHeight = 4.dp).progressSemantics().drawBehind {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                val indicatorWidth = size.width * 0.3f
                val startX =
                    if (layoutDirection == LayoutDirection.Rtl) size.width - indicatorWidth else 0f
                drawRoundRect(color = trackColor, cornerRadius = radius)
                drawRoundRect(
                    color = indicatorColor,
                    topLeft = Offset(startX, 0f),
                    size = Size(indicatorWidth, size.height),
                    cornerRadius = radius,
                )
            },
        )
    }
}
