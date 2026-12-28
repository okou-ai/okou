package ai.okou.android.remotedevices

import ai.okou.android.RenameDraft
import ai.okou.android.chat.trimJsWhitespace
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
        val draft = RenameDraft(name, normalize = String::trimJsWhitespace)
        var selection = draft.input.selection

        fun finish(submitted: String, outcome: RemoteDeviceMutationResult) {
            if (
                outcome == RemoteDeviceMutationResult.Succeeded && draft.normalizedName != submitted
            ) {
                draft.receive(submitted, readOnly = true)
            } else {
                result = outcome
            }
        }
    }

    class Sharing(deviceId: String, val currentUserId: String? = null) : ComputerEditor(deviceId) {
        // Only an outstanding request needs its draft preserved until the response arrives.
        var writeInFlight = false
        var draft by mutableStateOf<SharingDraft?>(null)
            private set

        fun form(
            confirmed: RemoteDeviceSharingAudience,
            visibleMemberIds: Set<String>?,
            enabled: Boolean,
        ): SharingForm = sharingForm(draft, confirmed, visibleMemberIds, enabled)

        fun selectMode(
            mode: SharingAudienceMode,
            confirmed: RemoteDeviceSharingAudience,
            visibleMemberIds: Set<String>?,
        ) {
            updateDraft(
                SharingDraft(mode, currentSelectedIds(confirmed, visibleMemberIds)),
                confirmed,
                visibleMemberIds,
            )
        }

        fun toggleMember(
            userId: String,
            checked: Boolean,
            confirmed: RemoteDeviceSharingAudience,
            visibleMemberIds: Set<String>?,
        ) {
            val current = currentSelectedIds(confirmed, visibleMemberIds)
            val next = if (checked) current + userId else current - userId
            updateDraft(
                SharingDraft(SharingAudienceMode.Members, next),
                confirmed,
                visibleMemberIds,
            )
        }

        fun reconcile(
            confirmed: RemoteDeviceSharingAudience,
            visibleMemberIds: Set<String>?,
        ) {
            val current = draft ?: return
            if (!sharingForm(current, confirmed, visibleMemberIds, enabled = true).changed) {
                draft = null
            }
        }

        private fun currentSelectedIds(
            confirmed: RemoteDeviceSharingAudience,
            visibleMemberIds: Set<String>?,
        ): Set<String> =
            effectiveSharingMemberIds(
                (draft ?: SharingDraft(confirmed)).selectedIds,
                visibleMemberIds,
            )

        private fun updateDraft(
            next: SharingDraft,
            confirmed: RemoteDeviceSharingAudience,
            visibleMemberIds: Set<String>?,
        ) {
            result = null
            draft = next.takeIf {
                sharingForm(it, confirmed, visibleMemberIds, enabled = true).changed
            }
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

internal data class SharingForm(
    val mode: SharingAudienceMode,
    val selectedIds: Set<String>,
    val audience: RemoteDeviceSharingAudience,
    val confirmed: RemoteDeviceSharingAudience,
    private val enabled: Boolean,
) {
    val changed = audience != confirmed
    val valid =
        audience !is RemoteDeviceSharingAudience.Members ||
            audience.userIds.size in 1..RemoteDeviceSharingMaxMembers
    val canSave = enabled && changed && valid
}

internal fun visibleSharingMembers(
    members: List<WorkspaceMemberSummary>?,
    currentUserId: String?,
): List<WorkspaceMemberSummary> =
    members.orEmpty().filterNot { currentUserId != null && it.userId == currentUserId }

internal fun visibleSharingMemberIds(
    members: List<WorkspaceMemberSummary>?,
    currentUserId: String?,
): Set<String>? =
    if (members == null) null
    else visibleSharingMembers(members, currentUserId).mapTo(mutableSetOf()) { it.userId }

internal fun effectiveSharingMemberIds(
    userIds: Iterable<String>,
    visibleMemberIds: Set<String>?,
): Set<String> =
    if (visibleMemberIds == null) userIds.toSet()
    else userIds.filterTo(mutableSetOf()) { it in visibleMemberIds }

internal fun sharingForm(
    draft: SharingDraft?,
    confirmed: RemoteDeviceSharingAudience,
    visibleMemberIds: Set<String>?,
    enabled: Boolean,
): SharingForm {
    val active = draft ?: SharingDraft(confirmed)
    val selectedIds =
        when (active.mode) {
            SharingAudienceMode.Members ->
                effectiveSharingMemberIds(active.selectedIds, visibleMemberIds)
            SharingAudienceMode.Private,
            SharingAudienceMode.Organization -> emptySet()
        }
    val audience =
        when (active.mode) {
            SharingAudienceMode.Private -> RemoteDeviceSharingAudience.Private
            SharingAudienceMode.Organization -> RemoteDeviceSharingAudience.Organization
            SharingAudienceMode.Members -> RemoteDeviceSharingAudience.Members(selectedIds.sorted())
        }
    return SharingForm(
        mode = active.mode,
        selectedIds = selectedIds,
        audience = audience,
        confirmed = confirmed.effectiveSharingAudience(visibleMemberIds),
        enabled = enabled,
    )
}

private fun RemoteDeviceSharingAudience.effectiveSharingAudience(
    visibleMemberIds: Set<String>?,
): RemoteDeviceSharingAudience =
    when (this) {
        RemoteDeviceSharingAudience.Private -> RemoteDeviceSharingAudience.Private
        RemoteDeviceSharingAudience.Organization -> RemoteDeviceSharingAudience.Organization
        is RemoteDeviceSharingAudience.Members ->
            RemoteDeviceSharingAudience.Members(
                effectiveSharingMemberIds(userIds, visibleMemberIds).sorted(),
            )
    }
