package ai.okou.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.LocalRippleThemeConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.RippleThemeConfiguration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Material buttons use the ripple's inset ring to preserve its clipping and state layers. */
@Composable
fun WithButtonFocusOutline(
    color: Color,
    inset: Dp = 1.dp,
    content: @Composable () -> Unit,
) = WithButtonFocusOutlineOrSuppressedRipple(color, suppressRipple = false, inset = inset, content)

@Composable
internal fun WithButtonFocusOutlineOrSuppressedRipple(
    color: Color,
    suppressRipple: Boolean,
    inset: Dp = 1.dp,
    content: @Composable () -> Unit,
) {
    val theme =
        remember(inset) {
            RippleThemeConfiguration(
                focus =
                    RippleThemeConfiguration.Focus.InsetRing(
                        outerStrokeInset = inset,
                        outerStrokeWidth = 2.dp,
                        innerStrokeInset = 0.dp,
                        innerStrokeWidth = 0.dp,
                    ),
            )
        }
    CompositionLocalProvider(
        LocalRippleThemeConfiguration provides theme,
        LocalRippleConfiguration provides
            if (suppressRipple) null
            else
                RippleConfiguration(
                    focus =
                        RippleConfiguration.Focus.InsetRing(
                            outerStrokeColor = color,
                            innerStrokeColor = Color.Transparent,
                        ),
                ),
        content = content,
    )
}

@Composable
internal fun Modifier.pendingFocusOutline(
    shape: Shape,
    color: Color,
    active: Boolean,
    outlineInset: Dp = 2.dp,
): Modifier {
    val focused = remember { mutableStateOf(false) }
    return onFocusChanged { focused.value = it.isFocused }
        .drawFocusOutline(shape, color, outlineInset) { active && focused.value }
}

/** Custom surfaces can draw an inset focus outline without clipping ripples or content. */
@Composable
fun Modifier.updateFocusOutline(
    shape: Shape,
    color: Color,
    keyboardOnly: Boolean = false,
    outlineInset: Dp = 2.dp,
): Modifier {
    val focused = remember { mutableStateOf(false) }
    val showOutline = !keyboardOnly || LocalInputModeManager.current.inputMode == InputMode.Keyboard
    return onFocusChanged { focused.value = it.isFocused }
        .drawFocusOutline(shape, color, outlineInset) { focused.value && showOutline }
}

@Composable
fun Modifier.keyboardReadingScroll(scroll: ScrollState): Modifier {
    val focused = remember { mutableStateOf(false) }
    val scrollable = scroll.canScrollForward || scroll.canScrollBackward
    val color = MaterialTheme.colorScheme.onSurface
    return drawFocusOutline(RectangleShape, color, 2.dp) { focused.value && scrollable }
        .verticalScroll(scroll)
        .onFocusChanged { focused.value = it.isFocused }
        .focusable(scrollable)
}

private fun Modifier.drawFocusOutline(
    shape: Shape,
    color: Color,
    outlineInset: Dp,
    visible: () -> Boolean,
): Modifier = drawWithContent {
    drawContent()
    if (visible()) {
        val width = 2.dp.toPx()
        inset(outlineInset.toPx()) {
            drawOutline(
                shape.createOutline(size, layoutDirection, this),
                color,
                style = Stroke(width),
            )
        }
    }
}
