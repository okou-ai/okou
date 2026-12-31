package ai.okou.android.chat

enum class RemoteDeviceAccessTarget {
    CONTROL,
    EXEC,
    FS,
    FORWARD,
    DESKTOP,
    RESOURCES,
    MAC,
}

enum class RemoteDevicePolicyService {
    EXEC,
    FS,
    FORWARD,
    DESKTOP,
}

enum class RemoteDevicePolicyAction {
    ASK,
    ALLOW,
    DENY,
}

data class RemoteDeviceServicePolicy(
    val service: RemoteDevicePolicyService,
    val action: RemoteDevicePolicyAction,
    val expiresAt: String? = null,
)

data class RemoteDeviceResourcePolicy(
    val action: RemoteDevicePolicyAction,
    val expiresAt: String? = null,
)
