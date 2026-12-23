package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable

/** A yes-or-no choice in the design system catalog, such as an open sheet or its dark theme. */
@Composable
internal fun rememberCatalogFlag(initial: Boolean = false): MutableState<Boolean> =
    rememberSaveable {
        mutableStateOf(initial)
    }

/** The filter chosen in the catalog's sample search. */
@Composable
internal fun rememberCatalogFilter(initial: String): MutableState<String> = rememberSaveable {
    mutableStateOf(initial)
}

/** The catalog pages open over its index, in order. */
@Composable
internal fun <T : Enum<T>> rememberCatalogPages(): MutableState<List<T>> = rememberSaveable {
    mutableStateOf(emptyList())
}
