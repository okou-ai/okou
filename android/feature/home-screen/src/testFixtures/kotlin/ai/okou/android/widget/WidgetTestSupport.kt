package ai.okou.android.widget

import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext

class FaultInjectingDataStore(scope: CoroutineScope, file: File) : DataStore<Preferences> {
    private val delegate =
        PreferenceDataStoreFactory.create(
            corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
            scope = scope,
            produceFile = { file },
        )
    val snapshots = DataStoreWidgetSnapshotStore(this)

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

private suspend fun TestScope.withStorageScope(block: suspend (CoroutineScope) -> Unit) {
    val job = SupervisorJob(backgroundScope.coroutineContext[Job])
    try {
        block(CoroutineScope(backgroundScope.coroutineContext + job))
    } finally {
        withContext(NonCancellable) { job.cancelAndJoin() }
    }
}

suspend fun TestScope.withWidgetStore(
    file: File,
    block: suspend (DataStoreWidgetSnapshotStore) -> Unit,
) = withStorageScope { scope -> block(DataStoreWidgetSnapshotStore.create(scope) { file }) }

suspend fun TestScope.withFaultStore(
    file: File,
    block: suspend (FaultInjectingDataStore, DataStoreWidgetSnapshotStore) -> Unit,
) = withStorageScope { scope ->
    val faults = FaultInjectingDataStore(scope, file)
    block(faults, faults.snapshots)
}

class InMemoryWidgetSnapshotStore(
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
