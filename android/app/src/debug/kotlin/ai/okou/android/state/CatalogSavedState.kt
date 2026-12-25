package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable

/** The catalog pages open over its index, in order. */
@Composable
internal fun <T : Enum<T>> rememberCatalogPages(): MutableState<List<T>> = rememberSaveable {
    mutableStateOf(emptyList())
}
