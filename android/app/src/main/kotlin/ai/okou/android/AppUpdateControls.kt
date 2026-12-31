package ai.okou.android

internal class AppUpdateControls(
    val settings: UpdateSettings,
    val updateAvailable: Boolean = false,
    val dismiss: () -> Unit = {},
)
