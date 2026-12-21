package ai.okou.android.artifacts

import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.core.media.R
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.rememberReducedMotion
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun ImageDetailsAction(filename: String?, file: File?, knownSize: Long?) {
    val open = remember { mutableStateOf(false) }
    val title = stringResource(R.string.image_details_title)
    ViewerAction(title, R.drawable.okou_ic_info, panelOpen = open) { open.value = true }
    if (!open.value) return

    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val sections by
        produceState<List<ImageDetailSection>?>(null, file, knownSize, locale) {
            value = withContext(Dispatchers.IO) { readImageDetails(context, file, knownSize) }
        }
    val showLoading = rememberPreparationSkeleton(preparing = sections == null)
    SettingsSheet(
        title = title,
        onDismiss = { open.value = false },
        keyboardReadingBody = true,
    ) {
        filename?.takeIf { it.isNotBlank() }?.let { SettingsSheetDescription(it) }
        val content = sections
        if (content != null && (file == null || content.isEmpty())) {
            SettingsSheetDescription(stringResource(R.string.image_details_unavailable))
        }
        when {
            content == null -> {
                if (showLoading) {
                    if (rememberReducedMotion())
                        SettingsSheetDescription(stringResource(R.string.artifact_image_loading))
                    else
                        repeat(4) {
                            OkouSkeletonLine(MaterialTheme.typography.bodyMedium.lineHeight)
                        }
                }
            }
            else ->
                content.forEach { section ->
                    if (content.size == 1 && section.title == R.string.image_details_basic) {
                        DetailCard(section)
                    } else {
                        SettingsSection(stringResource(section.title)) { DetailCard(section) }
                    }
                }
        }
    }
}

@Composable
private fun DetailCard(section: ImageDetailSection) {
    SettingsGroup {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            section.rows.forEach { SettingsDetailRow(stringResource(it.label), it.value) }
        }
    }
}
