package ai.okou.android.designsystem.components.actions

import ai.okou.android.core.ui.R
import ai.okou.android.designsystem.foundations.OkouIconSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource

/**
 * iOS `OkouCloseButton` on Material's IconButton: the Lucide `x` at toolbar size (20 dp) in ink on
 * Material's 48 dp target, named "Close" unless [contentDescription] says what it closes. As iOS
 * `OkouCloseToolbarItem` it has one place on every sheet and full-screen viewer: the trailing end
 * of the top bar (`TopAppBar` `actions`), after the screen's own actions, never the leading side.
 */
@Composable
fun OkouCloseButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentDescription: String = stringResource(R.string.updates_close),
) {
    IconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        colors =
            IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurface,
            ),
    ) {
        Icon(
            painterResource(R.drawable.okou_ic_close),
            contentDescription = contentDescription,
            modifier = Modifier.size(OkouIconSize.toolbar),
        )
    }
}
