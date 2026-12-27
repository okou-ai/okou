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
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.inset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val DefaultFocusRingTheme =
    RippleThemeConfiguration(
        focus =
            RippleThemeConfiguration.Focus.InsetRing(
                outerStrokeInset = 1.dp,
                outerStrokeWidth = 2.dp,
                innerStrokeInset = 0.dp,
                innerStrokeWidth = 0.dp,
            ),
    )

/**
 * Configures Material's inset focus ring for the subtree. [OkouTheme] provides `onSurface` by
 * default; call this to override the ring color or inset on filled containers or custom surfaces.
 * Set [rippleColor] when the content color would wash out the glyph during a press. Preserves a
 * null [LocalRippleConfiguration] when an enclosing caller suppresses ripples.
 */
@Composable
fun WithButtonFocusOutline(
    color: Color,
    inset: Dp = 1.dp,
    rippleColor: Color = Color.Unspecified,
    content: @Composable () -> Unit,
) {
    if (LocalRippleConfiguration.current == null) {
        content()
        return
    }
    val theme =
        remember(inset) {
            if (inset == 1.dp) DefaultFocusRingTheme
            else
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
    val configuration =
        remember(color, rippleColor) {
            RippleConfiguration(
                color = rippleColor,
                focus =
                    RippleConfiguration.Focus.InsetRing(
                        outerStrokeColor = color,
                        innerStrokeColor = Color.Transparent,
                    ),
            )
        }
    CompositionLocalProvider(
        LocalRippleThemeConfiguration provides theme,
        LocalRippleConfiguration provides configuration,
        content = content,
    )
}

/** A touch return is complete once revealed. Only keyboard navigation needs a focus transfer. */
fun FocusRequester.restoreFocusIfKeyboard(input: InputModeManager): Boolean =
    input.inputMode == InputMode.Touch || requestFocus()

/** Clear only the returning control's own focus so a Touch dismissal preserves other editors. */
fun FocusRequester.restoreOrClearFocus(
    input: InputModeManager,
    focusManager: FocusManager,
    focused: Boolean,
    enabled: Boolean = true,
) {
    if (input.inputMode == InputMode.Touch) {
        if (focused) focusManager.clearFocus()
    } else if (enabled) {
        requestFocus()
    }
}

/** Custom surfaces without Material focus indication can draw an inset 2dp focus outline. */
@Composable
fun Modifier.updateFocusOutline(
    shape: Shape,
    color: Color,
    outlineInset: Dp = 2.dp,
): Modifier {
    val focused = remember { mutableStateOf(false) }
    val input = LocalInputModeManager.current
    return onFocusChanged { focused.value = it.isFocused }
        .drawFocusOutline(shape, color, outlineInset) {
            input.inputMode.isKeyboardFocus(focused.value)
        }
}

@Composable
fun Modifier.keyboardReadingScroll(scroll: ScrollState): Modifier {
    val focused = remember { mutableStateOf(false) }
    val scrollable =
        (scroll.canScrollForward || scroll.canScrollBackward) &&
            LocalInputModeManager.current.inputMode == InputMode.Keyboard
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
