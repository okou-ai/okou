package ai.okou.android.state

import ai.okou.android.connectors.ConnectorTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

enum class ConnectorDirectoryScope {
    All,
    Connected,
    Custom,
}

class ConnectorDirectoryState(
    target: ConnectorTarget? = null,
    category: String? = null,
    scope: ConnectorDirectoryScope = ConnectorDirectoryScope.All,
) {
    var target by mutableStateOf(target)
    var category by mutableStateOf(category)
    var scope by mutableStateOf(scope)

    fun reset() {
        target = null
        category = null
        scope = ConnectorDirectoryScope.All
    }
}

@Composable
fun rememberConnectorDirectory(
    initialTarget: ConnectorTarget? = null,
): ConnectorDirectoryState =
    rememberSaveable(
        initialTarget,
        saver =
            listSaver<ConnectorDirectoryState, Any>(
                save = {
                    listOf(
                        it.target?.wireKey.orEmpty(),
                        it.category.orEmpty(),
                        it.scope.name,
                    )
                },
                restore = {
                    ConnectorDirectoryState(
                        target = ConnectorTarget.parseWireKey(it[0] as String),
                        category = (it[1] as String).ifEmpty { null },
                        scope =
                            ConnectorDirectoryScope.entries.firstOrNull { entry ->
                                entry.name == it[2] as? String
                            } ?: ConnectorDirectoryScope.All,
                    )
                },
            ),
    ) {
        ConnectorDirectoryState(target = initialTarget)
    }

@Composable
internal fun rememberConnectorPermissionsOpen(targetKey: String): MutableState<Boolean> =
    rememberSaveable(targetKey) { mutableStateOf(false) }

@Composable
internal fun rememberConnectorEditorDiscardConfirmation(
    editorKey: String,
    active: Boolean,
): MutableState<Boolean> = rememberSaveable(editorKey, active) { mutableStateOf(false) }
