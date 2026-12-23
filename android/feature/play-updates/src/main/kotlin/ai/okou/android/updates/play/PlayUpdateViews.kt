package ai.okou.android.updates.play

import ai.okou.android.OkouActionButton
import ai.okou.android.RequiredUpdateLayout
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.openAppLink
import ai.okou.android.showFeedbackFailure
import android.content.Context
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

private fun openListing(context: Context, packageName: String) =
    openAppLink(
        context,
        "https://play.google.com/store/apps/details?id=$packageName",
        "com.android.vending",
    )

@Composable
fun PlayUpdateSettings(packageName: String, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val unavailable = stringResource(UiR.string.browser_unavailable)
    SettingsRow(
        stringResource(UiR.string.updates_title),
        leading = { SettingsIcon(UiR.drawable.okou_ic_update) },
        onClick = {
            if (!openListing(context, packageName)) {
                scope.launch { snackbar.showFeedbackFailure(unavailable) }
            }
        },
    )
}

@Composable
fun RequiredPlayUpdate(packageName: String, installedVersion: String) {
    val context = LocalContext.current
    var unavailable by remember { mutableStateOf(false) }
    RequiredUpdateLayout(
        title = { short ->
            stringResource(
                if (short) UiR.string.updates_required_short else UiR.string.updates_required,
            )
        },
        details = { short ->
            Text(
                stringResource(UiR.string.updates_required_description),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Text(
                stringResource(UiR.string.updates_installed, installedVersion),
                modifier = Modifier.padding(top = if (short) 12.dp else 16.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            if (unavailable) {
                Text(
                    stringResource(UiR.string.browser_unavailable),
                    modifier = Modifier.padding(top = 8.dp),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                )
            }
        },
    ) {
        OkouActionButton(
            label = stringResource(UiR.string.updates_toolbar),
            onClick = { unavailable = !openListing(context, packageName) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        )
    }
}
