package ai.okou.android.api

data class SyncFrontierCursors(
    val chatThreads: Long? = null,
    val projects: Long? = null,
    val artifacts: Long? = null,
    val artifactFavorites: Long? = null,
    val connectorAccounts: Long? = null,
    val connectorPermissions: Long? = null,
    val devices: Long? = null,
)
