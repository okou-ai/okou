package ai.okou.android

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.focusable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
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
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified

private val ActionButtonFocusTheme =
    RippleThemeConfiguration(
        focus =
            RippleThemeConfiguration.Focus.InsetRing(
                outerStrokeInset = 1.dp,
                outerStrokeWidth = 2.dp,
                innerStrokeInset = 0.dp,
                innerStrokeWidth = 0.dp,
            ),
    )

private val SuppressedFocusRipple =
    RippleConfiguration(
        focus =
            RippleConfiguration.Focus.InsetRing(
                outerStrokeColor = Color.Transparent,
                innerStrokeColor = Color.Transparent,
            ),
    )

/** Material buttons use the ripple's inset ring to preserve its clipping and state layers. */
@Composable
fun WithButtonFocusOutline(
    color: Color,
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

/**
 * Keeps Material hover/press ripples while enabled, suppresses them while pending, and suppresses
 * Material's own focus ring so [actionButtonFocusOutline] stays visible across `null` ripple
 * detachments without losing focus state on replay-0 interaction sources.
 */
@Composable
fun WithActionButtonRipple(
    suppressRipple: Boolean,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalRippleThemeConfiguration provides ActionButtonFocusTheme,
        LocalRippleConfiguration provides if (suppressRipple) null else SuppressedFocusRipple,
        content = content,
    )
}

private class ActionButtonConstraintState(var minHeightPx: Int = 0)

@Composable
fun Modifier.actionButtonFocusOutline(
    shape: Shape,
    color: Color,
    insetForTouchTarget: Boolean = false,
): Modifier {
    val focused = remember { mutableStateOf(false) }
    val keyboardMode = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    val touchTarget = LocalMinimumInteractiveComponentSize.current
    val constraintsState = remember { ActionButtonConstraintState() }
    return layout { measurable, constraints ->
        constraintsState.minHeightPx = constraints.minHeight
        val placeable = measurable.measure(constraints)
        layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
    }
        .onFocusChanged { focused.value = it.isFocused }
        .drawWithContent {
            drawContent()
            if (focused.value && keyboardMode) {
                val width = 2.dp.toPx()
                val horizontal = 2.dp.toPx()
                // Material 3 filled and outlined buttons center a 40 dp pill inside a 48 dp target
                // unless incoming constraints already enforce the full target height.
                val targetPx =
                    if (touchTarget.isSpecified && touchTarget > 0.dp) {
                        touchTarget.roundToPx().toFloat()
                    } else 0f
                val pillMinHeightPx =
                    maxOf(ButtonDefaults.MinHeight.roundToPx(), constraintsState.minHeightPx)
                        .toFloat()
                val touchMarginPx =
                    if (
                        insetForTouchTarget &&
                            targetPx > pillMinHeightPx &&
                            size.height <= targetPx + 0.5f
                    ) {
                        (size.height - pillMinHeightPx).coerceAtLeast(0f) / 2f
                    } else 0f
                val vertical = horizontal + touchMarginPx
                inset(horizontal = horizontal, vertical = vertical) {
                    drawOutline(
                        shape.createOutline(size, layoutDirection, this),
                        color,
                        style = Stroke(width),
                    )
                }
            }
        }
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
