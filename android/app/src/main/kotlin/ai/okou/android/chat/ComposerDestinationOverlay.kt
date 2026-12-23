package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.WithButtonFocusOutline
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.selectionandinput.OkouChipDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouMotion
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.rememberReducedMotion
import androidx.annotation.DrawableRes
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.InputChipDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.focused
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.requestFocus
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp

private val DestinationEnter = tween<Float>(OkouMotion.chromeMillis, easing = OkouMotion.decelerate)
private val DestinationExit = tween<Float>(OkouMotion.chromeMillis, easing = OkouMotion.accelerate)
private val DestinationGap = 6.dp
private const val DestinationDisabledAlpha = 0.38f

internal data class ComposerDestination(
    val name: String,
    @DrawableRes val icon: Int?,
    val endInset: Dp = 0.dp,
    val onSelect: (() -> Unit)? = null,
    val selectionEnabled: Boolean = true,
    /** False for a chat outside every project, which is not a place to send to. */
    val isProject: Boolean = true,
)

@Composable
internal fun composerDestinationHeadroom(interactive: Boolean = false): Dp {
    val lineHeight =
        with(LocalDensity.current) { MaterialTheme.typography.labelLarge.lineHeight.toDp() }
    val touchHeight =
        if (interactive) LocalViewConfiguration.current.minimumTouchTargetSize.height else 0.dp
    return maxOf(InputChipDefaults.Height, lineHeight, touchHeight) + DestinationGap
}

@Composable
internal fun ComposerDestinationOverlay(
    destination: ComposerDestination?,
    composer: @Composable () -> Unit,
) {
    val reduceMotion = rememberReducedMotion()
    val visible = destination != null
    val progress = remember { Animatable(if (visible) 1f else 0f) }
    var lastDestination by remember { mutableStateOf(destination) }
    SideEffect { if (destination != null) lastDestination = destination }
    LaunchedEffect(visible, reduceMotion) {
        val target = if (visible) 1f else 0f
        if (progress.value != target) {
            if (reduceMotion) progress.snapTo(target)
            else progress.animateTo(target, if (visible) DestinationEnter else DestinationExit)
        }
        if (!visible) lastDestination = null
    }
    val label = destination ?: lastDestination.takeUnless { reduceMotion }
    val pivotX = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 0f else 1f
    Layout(
        content = {
            composer()
            if (label != null) {
                DestinationChip(
                    label,
                    visible,
                    Modifier.graphicsLayer {
                        val fraction = if (reduceMotion) 1f else progress.value
                        alpha = fraction
                        translationY = lerp(8.dp.toPx(), 0f, fraction)
                        scaleX = lerp(0.94f, 1f, fraction)
                        scaleY = scaleX
                        transformOrigin = TransformOrigin(pivotX, 1f)
                    },
                )
            }
        },
    ) { measurables, constraints ->
        val card = measurables[0].measure(constraints)
        val labelWidth = (card.width - (label?.endInset ?: 0.dp).roundToPx()).coerceAtLeast(0)
        val destinationLabel = measurables.getOrNull(1)?.measure(Constraints(maxWidth = labelWidth))
        // The composer wraps its rows, so its own top is theirs. Asking a scroller for an alignment
        // line would also leave the root positions of the nodes inside it out of date.
        layout(card.width, card.height) {
            card.placeRelative(0, 0)
            destinationLabel?.placeRelative(
                0,
                -destinationLabel.height - DestinationGap.roundToPx(),
            )
        }
    }
}

@Composable
private fun DestinationChip(
    destination: ComposerDestination,
    visible: Boolean,
    modifier: Modifier,
) {
    val select = destination.onSelect
    val picker = select.takeIf { visible }
    val enabled = picker != null && destination.selectionEnabled
    val label =
        if (destination.isProject)
            "${stringResource(R.string.composer_send_to)} ${destination.name}"
        else destination.name
    val accessibility =
        if (picker != null) {
            val focusRequester = remember { FocusRequester() }
            var chipFocused by remember { mutableStateOf(false) }
            // InputChip exposes a checked state. This action opens a picker for the named value.
            Modifier.focusRequester(focusRequester)
                .onFocusChanged { chipFocused = it.isFocused }
                .clearAndSetSemantics {
                    role = Role.Button
                    contentDescription = label
                    if (enabled) {
                        focused = chipFocused
                        requestFocus { focusRequester.requestFocus(FocusDirection.Enter) }
                        onClick {
                            picker()
                            true
                        }
                    } else disabled()
                }
        } else {
            // The editor already announces the read-only destination. The exiting chip is
            // decorative too.
            Modifier.clearAndSetSemantics { hideFromAccessibility() }
        }
    // Branded like iOS `OkouChip`: a flat capsule in the web directory's `gray-50` with a
    // `gray-400` hairline; the chosen destination reads in the text colour, its glyphs muted.
    val tokens = LocalOkouColors.current.tokens
    val defaults =
        InputChipDefaults.inputChipColors(
            selectedContainerColor = tokens.gray50,
            selectedLabelColor = tokens.foreground,
            selectedLeadingIconColor = tokens.mutedForeground,
            selectedTrailingIconColor = tokens.mutedForeground,
        )
    val edge = tokens.gray400
    val border =
        InputChipDefaults.inputChipBorder(
            enabled = enabled,
            selected = true,
            selectedBorderColor = edge,
            disabledSelectedBorderColor =
                if (picker != null) edge.copy(alpha = DestinationDisabledAlpha) else edge,
            selectedBorderWidth = OkouSpace.hairline,
        )
    val colors =
        if (picker != null) defaults
        else
            defaults.copy(
                disabledSelectedContainerColor = defaults.selectedContainerColor,
                disabledLabelColor = defaults.selectedLabelColor,
                disabledLeadingIconColor = defaults.selectedLeadingIconColor,
                disabledTrailingIconColor = defaults.selectedTrailingIconColor,
            )
    // Anchor the visible container. Compose still expands the hit area for an enabled chip.
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        WithButtonFocusOutline(MaterialTheme.colorScheme.onSecondaryContainer) {
            InputChip(
                selected = true,
                onClick = { if (enabled) picker() },
                label = {
                    Text(
                        label,
                        style = MaterialTheme.typography.labelLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                modifier = modifier.testTag("composer_destination").then(accessibility),
                enabled = enabled,
                leadingIcon = destination.icon?.let { icon -> { DestinationIcon(icon) } },
                trailingIcon =
                    if (select != null) {
                        { DestinationIcon(UiR.drawable.okou_ic_expand_more) }
                    } else null,
                shape = OkouChipDefaults.Shape,
                colors = colors,
                border = border,
            )
        }
    }
}

@Composable
private fun DestinationIcon(@DrawableRes icon: Int) {
    Icon(
        painterResource(icon),
        contentDescription = null,
        Modifier.size(InputChipDefaults.IconSize),
    )
}
