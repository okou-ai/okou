package ai.okou.android

import android.content.ClipData
import android.os.Build
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard

internal val hasSystemClipboardFeedback: Boolean
    get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

internal suspend fun Clipboard.copyPlainText(text: String) {
    setClipEntry(ClipEntry(ClipData.newPlainText(null, text)))
}
