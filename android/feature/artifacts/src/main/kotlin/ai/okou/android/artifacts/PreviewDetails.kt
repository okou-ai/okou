package ai.okou.android.artifacts

import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.artifacts.R
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource

internal class PreviewDetail(@param:StringRes val label: Int, val value: String)

/**
 * What the file is, kept behind Details in the preview's menu. The page itself starts with the
 * content, and only the bar names the file, as on iOS.
 */
@Composable
internal fun PreviewDetailsAction(filename: String?, details: List<PreviewDetail>) {
    val open = remember { mutableStateOf(false) }
    val title = stringResource(R.string.artifact_details)
    ViewerDetailsAction(title, panelOpen = open) { open.value = true }
    if (!open.value) return
    SettingsSheet(title = title, onDismiss = { open.value = false }, keyboardReadingBody = true) {
        filename?.takeIf { it.isNotBlank() }?.let { SettingsSheetDescription(it) }
        SettingsGroup {
            Column(
                Modifier.padding(OkouSpace.lg),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            ) {
                details.forEach { SettingsDetailRow(stringResource(it.label), it.value) }
            }
        }
    }
}
