package ai.okou.android.widget

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

internal class FaultInjectingDataStore(private val delegate: DataStore<Preferences>) :
    DataStore<Preferences> {
    @Volatile var failReads = false
    @Volatile var failWrites = false
    @Volatile var beforeUpdate: suspend (Int) -> Unit = {}
    var updateCalls = 0
        private set

    override val data: Flow<Preferences> = flow {
        if (failReads) throw IOException("Injected read failure")
        emitAll(delegate.data)
    }

    override suspend fun updateData(
        transform: suspend (Preferences) -> Preferences,
    ): Preferences {
        val call = ++updateCalls
        beforeUpdate(call)
        if (failWrites) throw IOException("Injected write failure")
        return delegate.updateData(transform)
    }
}

internal class InMemoryWidgetSnapshotStore(
    private val beforeWrite: suspend (StatusChatsWidgetSnapshot) -> Unit = {},
) : WidgetSnapshotStore {
    @Volatile private var current: StatusChatsWidgetSnapshot? = null
    @Volatile var afterCacheUpdate: suspend (StatusChatsWidgetSnapshot) -> Unit = {}
    var writeCount = 0
    var clearCount = 0

    override val hasCachedValue: Boolean = true

    override fun peekCached(): StatusChatsWidgetSnapshot? = current

    override suspend fun read(): StatusChatsWidgetSnapshot? = current

    override suspend fun write(snapshot: StatusChatsWidgetSnapshot): Boolean {
        beforeWrite(snapshot)
        current = snapshot
        writeCount++
        afterCacheUpdate(snapshot)
        return true
    }

    override suspend fun clear(): Boolean {
        current = null
        clearCount++
        return true
    }
}
