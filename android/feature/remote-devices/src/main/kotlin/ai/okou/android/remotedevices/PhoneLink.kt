package ai.okou.android.remotedevices

// The installation is the navigation target. Only a linked device has a server action target.
internal const val ThisPhoneId = "local:this-phone"

internal sealed interface PhoneLink {
    data object Loading : PhoneLink

    data object ReadFailed : PhoneLink

    data object Corrupt : PhoneLink

    data object Unlinked : PhoneLink

    data class Linked(val id: String, val unlinkFailed: Boolean = false) : PhoneLink

    data class Removed(val previousId: String) : PhoneLink

    data object CleanupRequired : PhoneLink

    val linkedId: String?
        get() = (this as? Linked)?.id

    val savedId: String?
        get() = if (this is Removed) previousId else linkedId

    val canUnlink: Boolean
        get() = this is Linked || this == Corrupt

    val retryUnlink: Boolean
        get() = this == CleanupRequired || (this is Linked && unlinkFailed)

    val canStart: Boolean
        get() = this == Unlinked || this is Removed || (this is Linked && !unlinkFailed)

    fun available(activationEnabled: Boolean): Boolean =
        when (this) {
            Loading -> false
            Unlinked,
            is Removed -> activationEnabled
            else -> true
        }

    // First-time activation already confirmed the slot before asking for notifications.
    // A removed phone may have lost its link while the in-app option was visible.
    fun needsConfirmation(inApp: Boolean): Boolean = this is Removed || (this == Unlinked && !inApp)

    fun confirmedBy(devices: List<RemoteDeviceItem>): PhoneLink {
        val id = savedId ?: return this
        val found = devices.any { it.isOwnedPhone(id) }
        return when {
            found && this is Removed -> Linked(id)
            !found && this is Linked -> Removed(id)
            else -> this
        }
    }

    fun deviceIn(directory: RemoteDeviceDirectoryUiState): RemoteDeviceItem? =
        directory.deviceById(linkedId)?.takeIf { it.isOwnedPhone(linkedId) }

    fun resolveRoute(selected: String, directory: RemoteDeviceDirectoryUiState): String {
        if (selected != savedId) return selected
        val row = directory.deviceById(selected)
        return if (row == null || row.isOwnedPhone(selected)) ThisPhoneId else selected
    }
}

// A cached Android row can always revoke access. Wait for identity before remote management.
internal fun PhoneLink?.canManageRemotely(device: RemoteDeviceItem): Boolean =
    !device.isAndroidHost ||
        this == null ||
        (this != PhoneLink.Loading && this != PhoneLink.ReadFailed && device.id != this.savedId)

internal fun PhoneLink?.allowsGrants(device: RemoteDeviceItem): Boolean =
    device.canManage &&
        canManageRemotely(device) &&
        (!device.isAndroidHost || this != PhoneLink.Corrupt)

private fun RemoteDeviceItem.isOwnedPhone(id: String?): Boolean =
    this.id == id && canManage && isAndroidHost

internal fun RemoteDeviceItem.routeId(link: PhoneLink?): String =
    if (isOwnedPhone(link?.linkedId)) ThisPhoneId else id
