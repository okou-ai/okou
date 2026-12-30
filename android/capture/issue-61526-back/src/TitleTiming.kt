package ai.okou.android.capture

import ai.okou.android.*
import ai.okou.android.designsystem.foundations.OkouMotion
import android.app.Activity
import android.os.Debug
import android.util.Log
import android.view.View.MeasureSpec
import android.view.ViewGroup
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal fun timeTitles(activity: Activity, round: Int, old: Boolean) {
    val parent = checkNotNull(activity.findViewById<ViewGroup>(android.R.id.content))
    val width = MeasureSpec.makeMeasureSpec(parent.width, MeasureSpec.EXACTLY)
    val height = MeasureSpec.makeMeasureSpec(parent.height, MeasureSpec.AT_MOST)
    val view = ComposeView(activity)
    view.setContent {
        OkouTheme {
            Column {
                repeat(12) { index ->
                    Row(
                        Modifier.fillMaxWidth().height(48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val title = "Reading notes ${32 - index}"
                        val style = MaterialTheme.typography.bodyLarge
                        if (old) {
                            OriginalTitle(title, index, Modifier.weight(1f), style = style)
                        } else {
                            AnimatedTitleText(title, index, Modifier.weight(1f), style = style)
                        }
                    }
                }
            }
        }
    }
    val start = System.nanoTime()
    val cpu = Debug.threadCpuTimeNanos()
    try {
        parent.addView(view)
        view.measure(width, height)
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        val elapsed = Debug.threadCpuTimeNanos() - cpu
        val wall = System.nanoTime() - start
        val expected = 12 * (48 * activity.resources.displayMetrics.density + 0.5f).toInt()
        check(view.height == expected && view.width == parent.width)
        Log.i("TitleTiming", "mount $round $old $elapsed $wall ${view.width} ${view.height}")
    } finally {
        parent.removeView(view)
    }
}

// Copy from bf053caddf75a4a90ea91439b4e8a417e37a7edd with a distinct name, only for this capture.
private const val TitleExitFadeMillis = 75
private const val TitleEnterDelayMillis = 40
private const val TitleEnterFadeMillis = 150
private val TitleTransitionDrift = 5.dp

@Composable
private fun OriginalTitle(
    text: String,
    transitionKey: Any?,
    modifier: Modifier = Modifier,
    textModifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    fontWeight: FontWeight? = null,
    maxLines: Int = 1,
    overflow: TextOverflow = TextOverflow.Ellipsis,
) {
    val reducedMotion = rememberReducedMotion()
    if (transitionKey == null || reducedMotion) {
        Text(
            text,
            modifier = modifier.then(textModifier),
            style = style,
            color = color,
            fontWeight = fontWeight,
            maxLines = maxLines,
            overflow = overflow,
        )
        return
    }
    val viewport = LocalWindowInfo.current.containerSize
    val transition =
        key(transitionKey, viewport) { updateTransition(text, label = "Chat title transition") }
    val driftPx = with(LocalDensity.current) { TitleTransitionDrift.roundToPx() }
    val container =
        if (transition.isRunning || transition.currentState != transition.targetState)
            modifier.clipToBounds()
        else modifier
    transition.AnimatedContent(
        modifier = container,
        transitionSpec = {
            val enter =
                fadeIn(tween(TitleEnterFadeMillis, TitleEnterDelayMillis, OkouMotion.decelerate)) +
                    slideInVertically(
                        tween(TitleEnterFadeMillis, TitleEnterDelayMillis, OkouMotion.decelerate),
                    ) {
                        minOf(driftPx, it / 3)
                    }
            val exit =
                fadeOut(tween(TitleExitFadeMillis, easing = OkouMotion.accelerate)) +
                    slideOutVertically(tween(TitleExitFadeMillis, easing = OkouMotion.accelerate)) {
                        -minOf(driftPx, it / 3)
                    }
            (enter togetherWith exit).using(SizeTransform(clip = false) { _, _ -> snap() })
        },
        contentAlignment = Alignment.CenterStart,
    ) { displayed ->
        val active = displayed == transition.targetState
        Text(
            displayed,
            modifier =
                if (active) textModifier
                else Modifier.clearAndSetSemantics { hideFromAccessibility() },
            style = style,
            color = color,
            fontWeight = fontWeight,
            maxLines = maxLines,
            overflow = overflow,
        )
    }
}
