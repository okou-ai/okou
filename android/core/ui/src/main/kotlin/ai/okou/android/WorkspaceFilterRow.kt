package ai.okou.android

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.components.selectionandinput.OkouChip
import ai.okou.android.designsystem.components.selectionandinput.OkouChipDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * The app's filter chip: [OkouChip] (Material's FilterChip themed as iOS `OkouChip`). A
 * [multiSelect] chip reserves Material's 18 dp leading slot for its check, so selecting it does not
 * shift the label. [grouped] is [OkouChip]'s: the chip stands on the grouped ground.
 */
@Composable
fun OkouFilterChip(
    selected: Boolean,
    onClick: () -> Unit,
    label: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    multiSelect: Boolean = false,
    grouped: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    WithButtonFocusOutline(if (selected) colors.onSecondaryContainer else colors.onSurface) {
        OkouChip(
            selected = selected,
            onClick = onClick,
            label = label,
            modifier = modifier,
            enabled = enabled,
            grouped = grouped,
            leadingIcon =
                if (multiSelect) {
                    {
                        Box(Modifier.size(OkouChipDefaults.IconSize)) {
                            if (selected) {
                                Icon(painterResource(R.drawable.okou_ic_check), null)
                            }
                        }
                    }
                } else null,
        )
    }
}

/**
 * A sideways-scrolling single choice of [OkouFilterChip]s. [ground] is the surface the row stands
 * on: its two scrolled edges fade into it, and on the grouped ground the chips take their grouped
 * colours.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun <T : Any> WorkspaceFilterRow(
    options: List<T>,
    selected: T,
    role: Role,
    label: @Composable (T) -> String,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    optionModifier: (T) -> Modifier = { Modifier },
    enabled: Boolean = true,
    ground: Color = MaterialTheme.colorScheme.background,
    onSelect: (T) -> Unit,
) {
    val grouped = ground == LocalOkouColors.current.groupedBackground
    val scroll = rememberScrollState()
    val reveal = remember(options) { options.associateWith { BringIntoViewRequester() } }
    var focused by remember { mutableStateOf<T?>(null) }
    val fade = with(LocalDensity.current) { 16.dp.toPx() }
    val defaultSpec = LocalBringIntoViewSpec.current
    val revealEnabled by rememberUpdatedState(enabled)
    val revealSpec =
        remember(defaultSpec, scroll, fade) {
            object : BringIntoViewSpec by defaultSpec {
                override fun calculateScrollDistance(
                    offset: Float,
                    size: Float,
                    containerSize: Float,
                ): Float {
                    if (!revealEnabled || scroll.maxValue == 0) return 0f
                    val margin = ((containerSize - size) / 2).coerceIn(0f, fade)
                    return defaultSpec.calculateScrollDistance(
                        offset - margin,
                        size + 2 * margin,
                        containerSize,
                    )
                }
            }
        }
    val visibleOption = focused ?: selected
    // Keep the user's offset when an adjacent pane toggles whether the filters are available, but
    // catch up on a choice that changed while they were not.
    val revealed = remember { arrayOfNulls<Any>(1) }
    LaunchedEffect(visibleOption, scroll.maxValue, enabled) {
        val target = visibleOption to scroll.maxValue
        if (enabled && revealed[0] != target) {
            reveal.getValue(visibleOption).bringIntoView()
            revealed[0] = target
        }
    }
    CompositionLocalProvider(LocalBringIntoViewSpec provides revealSpec) {
        Row(
            modifier
                .drawWithCache {
                    if (size.width <= 0f || size.height <= 0f) {
                        return@drawWithCache onDrawWithContent { drawContent() }
                    }
                    val transparent = ground.copy(alpha = 0f)
                    val fadeWidth = fade.coerceAtMost(size.width)
                    val leadingBrush =
                        Brush.horizontalGradient(listOf(ground, transparent), endX = fadeWidth)
                    val trailingX = size.width - fadeWidth
                    val trailingBrush =
                        Brush.horizontalGradient(
                            listOf(transparent, ground),
                            startX = trailingX,
                            endX = size.width,
                        )
                    val fadeSize = Size(fadeWidth, size.height)
                    val trailingOffset = Offset(trailingX, 0f)
                    onDrawWithContent {
                        drawContent()
                        val rtl = layoutDirection == LayoutDirection.Rtl
                        if (if (rtl) scroll.canScrollForward else scroll.canScrollBackward) {
                            drawRect(leadingBrush, size = fadeSize)
                        }
                        if (if (rtl) scroll.canScrollBackward else scroll.canScrollForward) {
                            drawRect(trailingBrush, topLeft = trailingOffset, size = fadeSize)
                        }
                    }
                }
                .horizontalScroll(scroll, enabled = enabled)
                .padding(contentPadding)
                .selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(OkouChipDefaults.Spacing),
        ) {
            for (option in options) {
                val checked = option == selected
                OkouFilterChip(
                    selected = checked,
                    onClick = { onSelect(option) },
                    label = {
                        Box(
                            Modifier.widthIn(min = 16.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(label(option), maxLines = 1)
                        }
                    },
                    modifier =
                        LocalListPaneFocusObserver.current
                            .then(optionModifier(option))
                            .semantics { this.role = role }
                            .bringIntoViewRequester(reveal.getValue(option))
                            .onFocusChanged {
                                if (it.isFocused) focused = option
                                else if (focused == option) focused = null
                            },
                    enabled = enabled,
                    grouped = grouped,
                )
            }
        }
    }
}
