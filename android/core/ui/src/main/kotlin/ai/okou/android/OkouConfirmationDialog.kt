package ai.okou.android

import ai.okou.android.core.ui.R
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy

private val confirmationRipple =
    RippleConfiguration(
        focus =
            RippleConfiguration.Focus.InsetRing(
                outerStrokeColor = Color.Transparent,
                innerStrokeColor = Color.Transparent,
            ),
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OkouConfirmationDialog(
    title: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    confirmEnabled: Boolean = true,
    dismissEnabled: Boolean = true,
    destructive: Boolean = false,
    dismissLabel: String = stringResource(R.string.settings_cancel),
    pendingConfirmLabel: String? = null,
    confirmPending: Boolean = false,
    actionStatus: (@Composable () -> Unit)? = null,
    secure: Boolean = false,
    content: @Composable () -> Unit,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated()) return
    val resumed = rememberDestinationResumed()
    Dialog(
        onDismissRequest = onDismiss,
        properties =
            DialogProperties(
                usePlatformDefaultWidth = false,
                dismissOnBackPress = dismissEnabled && resumed,
                dismissOnClickOutside = dismissEnabled,
                securePolicy = if (secure) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
            ),
    ) {
        BoxWithConstraints {
            val compact = with(LocalDensity.current) { maxHeight < 16.sp.toDp() * 12 }
            val margin = if (compact) 12.dp else 24.dp
            val inset = if (compact) 16.dp else 24.dp
            val titleGap = if (compact) 8.dp else 16.dp
            val actionGap = if (compact) 12.dp else 24.dp
            val titleStyle =
                if (compact) MaterialTheme.typography.titleLarge
                else MaterialTheme.typography.headlineSmall
            val bodyStyle = MaterialTheme.typography.bodyMedium
            val colors = MaterialTheme.colorScheme
            val dialogWidth = minOf(360.dp, (maxWidth - margin * 2).coerceAtLeast(0.dp))
            val dialogHeight = (maxHeight - margin * 2).coerceAtLeast(0.dp)
            val contentHeight = (dialogHeight - inset * 2).coerceAtLeast(0.dp)
            Surface(
                Modifier.width(dialogWidth).heightIn(max = dialogHeight),
                shape = RoundedCornerShape(28.dp),
                color = colors.surfaceContainerHigh,
                contentColor = colors.onSurface,
            ) {
                Layout(
                    modifier = Modifier.verticalScroll(rememberScrollState()).padding(inset),
                    content = {
                        Text(
                            title,
                            Modifier.semantics { heading() },
                            style = titleStyle,
                        )
                        Surface(
                            Modifier.fillMaxWidth().keyboardReadingScroll(rememberScrollState()),
                            color = Color.Transparent,
                            contentColor = colors.onSurfaceVariant,
                        ) {
                            ProvideTextStyle(bodyStyle, content)
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            actionStatus?.invoke()
                            WithButtonFocusOutline(colors.onBackground) {
                                FlowRow(
                                    Modifier.fillMaxWidth(),
                                    horizontalArrangement =
                                        Arrangement.spacedBy(8.dp, Alignment.End),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    val buttonPadding =
                                        if (compact)
                                            PaddingValues(horizontal = 8.dp, vertical = 8.dp)
                                        else ButtonDefaults.TextButtonContentPadding
                                    TextButton(
                                        onClick = onDismiss,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        enabled = dismissEnabled,
                                        contentPadding = buttonPadding,
                                    ) {
                                        Text(dismissLabel)
                                    }
                                    // Keep the focus outline visible when the pending state removes
                                    // the ripple from the still-focused Material button.
                                    CompositionLocalProvider(
                                        LocalRippleConfiguration provides
                                            if (confirmPending) null else confirmationRipple,
                                    ) {
                                        OkouActionButton(
                                            label =
                                                if (confirmPending) pendingConfirmLabel ?: confirm
                                                else confirm,
                                            onClick = onConfirm,
                                            modifier =
                                                Modifier.heightIn(min = 48.dp)
                                                    .updateFocusOutline(
                                                        ButtonDefaults.textShape,
                                                        colors.onBackground,
                                                        keyboardOnly = true,
                                                    ),
                                            enabled = confirmEnabled && !confirmPending,
                                            treatment = OkouActionTreatment.Text,
                                            layoutLabels =
                                                if (pendingConfirmLabel == null) emptyList()
                                                else listOf(confirm, pendingConfirmLabel),
                                            retainDisabledFocus = confirmPending,
                                            contentPadding = buttonPadding,
                                            destructive = destructive,
                                        )
                                    }
                                }
                            }
                        }
                    },
                ) { children, constraints ->
                    val loose = constraints.copy(minHeight = 0)
                    val heading = children[0].measure(loose)
                    val actions = children[2].measure(loose)
                    val titleSpace = titleGap.roundToPx()
                    val actionSpace = actionGap.roundToPx()
                    val bodySpace =
                        contentHeight.roundToPx() -
                            heading.height -
                            actions.height -
                            titleSpace -
                            actionSpace
                    // Let the whole dialog scroll if there is too little room for the body.
                    val minimumBodyHeight = bodyStyle.lineHeight.toDp().roundToPx() * 2
                    val body =
                        children[1].measure(
                            loose.copy(
                                maxHeight = maxOf(bodySpace, minimumBodyHeight),
                            ),
                        )
                    val bodyTop = heading.height + titleSpace
                    val actionsTop = bodyTop + body.height + actionSpace
                    layout(constraints.maxWidth, actionsTop + actions.height) {
                        heading.placeRelative(0, 0)
                        body.placeRelative(0, bodyTop)
                        actions.placeRelative(0, actionsTop)
                    }
                }
            }
        }
    }
}
