package ai.okou.android

import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.Dp

internal typealias UpdateToolbarContent = @Composable (Dp) -> Unit

internal class AppUpdateControls(
    val settings: @Composable (SnackbarHostState) -> Unit,
    val toolbar: UpdateToolbarContent? = null,
    val dismiss: () -> Unit = {},
)
