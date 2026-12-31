package ai.okou.android.settings

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.*

internal val testAccountProfile: @Composable (onDismiss: () -> Unit) -> Unit = { onDismiss ->
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Button(onClick = onDismiss) { Text("Close profile") }
    }
}
