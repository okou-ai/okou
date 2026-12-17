package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable

@Composable
internal fun rememberConnectorPermissionsOpen(slug: String): MutableState<Boolean> =
    rememberSaveable(slug) { mutableStateOf(false) }
