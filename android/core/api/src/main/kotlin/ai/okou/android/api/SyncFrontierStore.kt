package ai.okou.android.api

import ai.okou.android.api.generated.SyncFrontierResponse
import ai.okou.android.api.generated.SyncFrontierStream
import kotlinx.coroutines.CompletableDeferred

data class SyncFrontierCursors(
    val chatThreads: Long? = null,
    val projects: Long? = null,
    val artifacts: Long? = null,
    val artifactFavorites: Long? = null,
    val connectorAccounts: Long? = null,
    val connectorPermissions: Long? = null,
    val devices: Long? = null,
)

/**
 * Coordinates one consolidated `GET /api/sync/frontier` response across all member
 * event-sourcing streams on startup and reconnect. Each reader consumes its decision once.
 */
class SyncFrontierStore {
    private val lock = Any()
    private var pending: CompletableDeferred<Unit>? = null
    private var chatThreads: SyncFrontierStream? = null
    private var projects: SyncFrontierStream? = null
    private var artifacts: Pair<SyncFrontierStream, SyncFrontierStream>? = null
    private var connectors: Pair<SyncFrontierStream, SyncFrontierStream>? = null
    private var devices: SyncFrontierStream? = null

    fun begin() {
        synchronized(lock) {
            if (pending?.isActive != true) {
                pending = CompletableDeferred()
            }
        }
    }

    fun publish(response: SyncFrontierResponse) {
        val gate =
            synchronized(lock) {
                chatThreads = response.chatThreads
                projects = response.projects
                artifacts = response.artifacts to response.artifactFavorites
                connectors = response.connectorAccounts to response.connectorPermissions
                devices = response.devices
                pending.also { pending = null }
            }
        gate?.complete(Unit)
    }

    fun release() {
        val gate =
            synchronized(lock) {
                pending.also { pending = null }
            }
        gate?.complete(Unit)
    }

    private suspend fun awaitGate() {
        val gate = synchronized(lock) { pending }
        gate?.await()
    }

    suspend fun takeChatThreads(): SyncFrontierStream? {
        awaitGate()
        return synchronized(lock) { chatThreads.also { chatThreads = null } }
    }

    suspend fun takeProjects(): SyncFrontierStream? {
        awaitGate()
        return synchronized(lock) { projects.also { projects = null } }
    }

    suspend fun takeArtifacts(): Pair<SyncFrontierStream, SyncFrontierStream>? {
        awaitGate()
        return synchronized(lock) { artifacts.also { artifacts = null } }
    }

    suspend fun takeConnectors(): Pair<SyncFrontierStream, SyncFrontierStream>? {
        awaitGate()
        return synchronized(lock) { connectors.also { connectors = null } }
    }

    suspend fun takeDevices(): SyncFrontierStream? {
        awaitGate()
        return synchronized(lock) { devices.also { devices = null } }
    }
}
