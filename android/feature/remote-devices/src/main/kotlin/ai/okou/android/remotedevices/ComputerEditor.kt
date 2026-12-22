package ai.okou.android.remotedevices

import ai.okou.android.RenameDraft
import ai.okou.android.normalizedRenameName
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** One open detail panel, retained by the directory across configuration changes. */
internal sealed class ComputerEditor(val deviceId: String) {
    var result by mutableStateOf<RemoteDeviceMutationResult?>(null)
    val saveError
        get() = (result as? RemoteDeviceMutationResult.Failed)?.kind

    fun availableFor(device: RemoteDeviceItem?): Boolean =
        device?.id == deviceId &&
            when (this) {
                is Rename -> device.canManage
                is Sharing -> device.canShare
            }

    class Rename(deviceId: String, name: String) : ComputerEditor(deviceId) {
        val draft = RenameDraft(name)
        var selection = draft.input.selection

        fun finish(submitted: String, outcome: RemoteDeviceMutationResult) {
            if (
                outcome == RemoteDeviceMutationResult.Succeeded &&
                    normalizedRenameName(draft.input.text) != submitted
            ) {
                draft.receive(submitted, readOnly = true)
            } else {
                result = outcome
            }
        }
    }

    class Sharing(deviceId: String) : ComputerEditor(deviceId) {
        var draft by mutableStateOf<SharingDraft?>(null)
            private set

        fun edit(next: SharingDraft) {
            result = null
            draft = next
        }
    }
}

internal enum class SharingAudienceMode {
    Private,
    Organization,
    Members,
}

internal data class SharingDraft(val mode: SharingAudienceMode, val selectedIds: Set<String>) {
    constructor(
        audience: RemoteDeviceSharingAudience,
    ) : this(
        when (audience) {
            RemoteDeviceSharingAudience.Private -> SharingAudienceMode.Private
            RemoteDeviceSharingAudience.Organization -> SharingAudienceMode.Organization
            is RemoteDeviceSharingAudience.Members -> SharingAudienceMode.Members
        },
        (audience as? RemoteDeviceSharingAudience.Members)?.userIds?.toSet().orEmpty(),
    )
}
