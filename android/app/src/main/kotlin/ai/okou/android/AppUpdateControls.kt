package ai.okou.android

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable

internal class AppUpdateControls(
    val settings: @Composable (SnackbarHostState) -> Unit,
    val updateAvailable: Boolean = false,
    val dismiss: () -> Unit = {},
)
