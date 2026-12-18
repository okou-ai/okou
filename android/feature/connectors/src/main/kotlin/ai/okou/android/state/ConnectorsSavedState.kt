package ai.okou.android.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

class ConnectorDirectoryState(
    slug: String? = null,
    category: String? = null,
    connected: Boolean = false,
) {
    var slug by mutableStateOf(slug)
    var category by mutableStateOf(category)
    var connected by mutableStateOf(connected)

    fun reset() {
        slug = null
        category = null
        connected = false
    }
}

@Composable
fun rememberConnectorDirectory(initialSlug: String? = null): ConnectorDirectoryState =
    rememberSaveable(
        initialSlug,
        saver =
            listSaver<ConnectorDirectoryState, Any>(
                save = { listOf(it.slug.orEmpty(), it.category.orEmpty(), it.connected) },
                restore = {
                    ConnectorDirectoryState(
                        (it[0] as String).ifEmpty { null },
                        (it[1] as String).ifEmpty { null },
                        it[2] as Boolean,
                    )
                },
            ),
    ) {
        ConnectorDirectoryState(slug = initialSlug)
    }

@Composable
internal fun rememberConnectorPermissionsOpen(slug: String): MutableState<Boolean> =
    rememberSaveable(slug) { mutableStateOf(false) }
