package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder

@Composable
internal fun rememberUpdateWorkspaceState(): SaveableStateHolder = rememberSaveableStateHolder()
