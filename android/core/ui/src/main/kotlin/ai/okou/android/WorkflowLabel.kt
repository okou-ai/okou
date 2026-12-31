package ai.okou.android

import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.compositionLocalOf

/** The current workspace's server-confirmed terminology. Only affects app-owned labels. */
val LocalWorkflowAsSkills = compositionLocalOf { false }

@Composable
@ReadOnlyComposable
@StringRes
fun workflowLabel(@StringRes workflow: Int, @StringRes skill: Int): Int =
    if (LocalWorkflowAsSkills.current) skill else workflow
