package ai.okou.android.remotedevices

import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.rememberModalOpener
import ai.okou.android.settingsDetailsStacked
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.lifecycle.compose.collectAsStateWithLifecycle

internal fun phoneEntry(name: String) =
    RemoteDeviceItem(ThisPhoneId, name, accessAllowed = false, isAndroidHost = true)

internal class PhoneUiState(
    val phone: ThisPhone,
    val link: PhoneLink,
    val status: AndroidNodeHostStatus,
    val activeSessions: Int,
    val error: AndroidNodeHostError?,
) {
    val available = link != PhoneLink.Loading
}

@Composable
internal fun ThisPhone.uiState(): PhoneUiState {
    val current by state.collectAsStateWithLifecycle()
    val association by link.collectAsStateWithLifecycle()
    return PhoneUiState(
        this,
        association,
        if (promoting) AndroidNodeHostStatus.Starting else current.status,
        current.activeSessions,
        current.error,
    )
}

@StringRes
internal fun AndroidNodeHostStatus.phoneLabel(): Int =
    when (this) {
        AndroidNodeHostStatus.Idle,
        AndroidNodeHostStatus.Error -> R.string.computers_status_offline
        AndroidNodeHostStatus.Starting,
        AndroidNodeHostStatus.Connecting -> R.string.phone_starting
        AndroidNodeHostStatus.Online -> R.string.computers_status_online
        AndroidNodeHostStatus.Offline -> R.string.phone_reconnecting
        AndroidNodeHostStatus.Paused -> R.string.phone_paused
        AndroidNodeHostStatus.Stopping -> R.string.phone_stopping
    }

@Composable
internal fun PhoneUiState.dotColor() =
    if (status == AndroidNodeHostStatus.Online) LocalOkouColors.current.success
    else MaterialTheme.colorScheme.onSurfaceVariant

private enum class PhoneStartMode(@StringRes val description: Int) {
    Background(R.string.phone_background),
    InApp(R.string.phone_visible_only),
}

@Composable
internal fun PhoneActions(
    state: PhoneUiState,
    model: RemoteDeviceDirectoryModel,
    enabled: Boolean,
) {
    val phone = state.phone
    val link = state.link
    val context = LocalContext.current
    var confirm by remember(phone, phone.deadline, link) { mutableStateOf<PhoneStartMode?>(null) }
    var requesting by remember(phone, phone.deadline) { mutableStateOf<PhoneLink?>(null) }
    val permission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val requested = requesting
            requesting = null
            if (requested != null) {
                val current = phone.link.value
                when {
                    !granted -> phone.notificationDenied()
                    requested == current ->
                        model.startPhone(current, PhoneServiceConnection(context))
                    current.needsConfirmation(inApp = false) -> confirm = PhoneStartMode.Background
                }
            }
        }
    fun start(mode: PhoneStartMode) {
        if (mode == PhoneStartMode.InApp) {
            model.startPhone(link, null)
        } else if (
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
        ) {
            requesting = link
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else model.startPhone(link, PhoneServiceConnection(context))
    }

    fun requestStart(mode: PhoneStartMode) {
        if (link.needsConfirmation(inApp = mode == PhoneStartMode.InApp)) confirm = mode
        else start(mode)
    }

    val canStart = enabled && link.canStart && requesting == null
    val goOnline = { requestStart(PhoneStartMode.Background) }
    val status = state.status
    val paused = status == AndroidNodeHostStatus.Paused
    val active = status == AndroidNodeHostStatus.Online || status == AndroidNodeHostStatus.Offline
    when {
        status == AndroidNodeHostStatus.Starting || status == AndroidNodeHostStatus.Connecting ->
            OkouActionButton(
                stringResource(UiR.string.settings_cancel),
                { phone.stop() },
                Modifier.fillMaxWidth(),
            )
        status == AndroidNodeHostStatus.Stopping ->
            OkouActionButton(
                stringResource(R.string.phone_stop),
                {},
                Modifier.fillMaxWidth(),
                enabled = false,
                pending = true,
            )
        paused || active -> {
            val toggle: @Composable (Modifier) -> Unit = { modifier ->
                OkouActionButton(
                    stringResource(if (paused) R.string.phone_resume else R.string.phone_pause),
                    if (paused) goOnline else phone::pause,
                    modifier,
                    enabled = !paused || canStart,
                    treatment =
                        if (paused) OkouActionTreatment.Primary else OkouActionTreatment.Outline,
                )
            }
            val stop: @Composable (Modifier) -> Unit = { modifier ->
                OkouActionButton(
                    stringResource(R.string.phone_stop),
                    { phone.stop() },
                    modifier,
                    treatment =
                        if (paused) OkouActionTreatment.Outline else OkouActionTreatment.Primary,
                )
            }
            if (settingsDetailsStacked()) {
                toggle(Modifier.fillMaxWidth())
                stop(Modifier.fillMaxWidth())
            } else {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(OkouSpace.sm),
                ) {
                    toggle(Modifier.weight(1f))
                    stop(Modifier.weight(1f))
                }
            }
        }
        link == PhoneLink.ReadFailed ->
            OkouActionButton(
                stringResource(UiR.string.okou_retry),
                phone::prepare,
                Modifier.fillMaxWidth(),
                enabled,
            )
        link.canStart ->
            OkouActionButton(
                stringResource(R.string.phone_start),
                goOnline,
                Modifier.fillMaxWidth(),
                enabled = canStart,
            )
    }
    if (phone.notice == PhoneNotice.Background) {
        PhoneNote(R.string.phone_no_background)
        OkouActionButton(
            stringResource(R.string.phone_foreground),
            { requestStart(PhoneStartMode.InApp) },
            Modifier.fillMaxWidth(),
            enabled = canStart,
            treatment = OkouActionTreatment.Outline,
        )
    }
    confirm?.let { mode ->
        SettingsSheet(
            title = stringResource(R.string.phone_start_title),
            onDismiss = { confirm = null },
            actions = {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = stringResource(R.string.phone_start),
                    cancel = { confirm = null },
                    confirm = {
                        confirm = null
                        start(mode)
                    },
                    confirmEnabled = canStart,
                )
            },
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(OkouSpace.md)) {
                SettingsSheetDescription(stringResource(R.string.phone_first))
                if (phone.deadline == null) DurationOptions(phone.minutes, phone::chooseDuration)
                SettingsSheetDescription(stringResource(mode.description))
            }
        }
    }
}

@StringRes
private fun durationLabel(minutes: Int) =
    when (minutes) {
        30 -> R.string.phone_half_hour
        60 -> UiR.string.access_duration_hour
        else -> R.string.phone_four_hours
    }

@Composable
private fun DurationOptions(selected: Int?, onSelect: (Int) -> Unit) {
    SettingsGroup {
        Column(Modifier.selectableGroup()) {
            listOf(30, 60, 240).forEach { minutes ->
                if (minutes != 30) SettingsDivider(startInset = OkouListDefaults.RowEdge)
                OkouCheckRow(
                    stringResource(durationLabel(minutes)),
                    minutes == selected,
                    { onSelect(minutes) },
                )
            }
        }
    }
}

@StringRes
private fun phoneMessage(state: PhoneUiState): Int? {
    val phone = state.phone
    val link = state.link
    if (link == PhoneLink.ReadFailed) return R.string.phone_storage
    if (link == PhoneLink.Corrupt) return R.string.phone_corrupt
    if (link == PhoneLink.CleanupRequired) return R.string.phone_cleanup_failed
    if (link.retryUnlink) return R.string.phone_unlink_failed
    return when (phone.notice) {
        PhoneNotice.Expired -> R.string.phone_expired
        PhoneNotice.LeftApp -> R.string.phone_left_app
        PhoneNotice.Background -> null
        null ->
            when (state.error) {
                AndroidNodeHostError.QuotaReached -> R.string.phone_limit
                is AndroidNodeHostError.UpgradeRequired -> R.string.phone_upgrade
                AndroidNodeHostError.Authentication -> R.string.phone_sign_in
                AndroidNodeHostError.PermissionDenied -> R.string.phone_denied
                AndroidNodeHostError.Network -> R.string.phone_network
                AndroidNodeHostError.LocalCleanup -> R.string.phone_cleanup_failed
                AndroidNodeHostError.ConnectionInvalid,
                AndroidNodeHostError.InvalidTransport,
                AndroidNodeHostError.Unavailable -> R.string.phone_failed
                null ->
                    when {
                        state.status == AndroidNodeHostStatus.Paused -> R.string.phone_pause_note
                        state.status == AndroidNodeHostStatus.Offline ->
                            R.string.phone_reconnect_note
                        state.status == AndroidNodeHostStatus.Online ->
                            if (phone.inBackgroundMode) R.string.phone_background
                            else R.string.phone_visible_only
                        link.linkedId == null && state.status == AndroidNodeHostStatus.Idle ->
                            R.string.phone_first
                        else -> null
                    }
            }
    }
}

@Composable
private fun PhoneNote(@StringRes text: Int) {
    Text(
        stringResource(text),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun PhoneConnection(
    state: PhoneUiState,
    enabled: Boolean,
    onUnlink: () -> Unit,
    onRetryUnlink: () -> Unit,
    unlinkOpen: Boolean = false,
) {
    val phone = state.phone
    val link = state.link
    val time = phone.deadline
    val title = stringResource(if (time == null) R.string.phone_duration else R.string.phone_cutoff)
    var choosing by remember(phone, time) { mutableStateOf(false) }
    val editable = enabled && !phone.promoting && state.status != AndroidNodeHostStatus.Stopping
    val restricted = state.backgroundRestricted()
    if (restricted && !phone.backgroundTipDismissed) {
        PhoneBackgroundWarning { phone.backgroundTipDismissed = true }
    } else {
        val note = if (restricted) R.string.phone_notification_note else phoneMessage(state)
        val showSlot =
            link is PhoneLink.Linked &&
                time == null &&
                state.status != AndroidNodeHostStatus.Stopping
        if (note != null || showSlot)
            Column(
                Modifier.padding(horizontal = OkouListDefaults.RowEdge),
                verticalArrangement = Arrangement.spacedBy(OkouSpace.sm),
            ) {
                if (note != null) PhoneNote(note)
                when {
                    link.retryUnlink && state.status != AndroidNodeHostStatus.Stopping ->
                        OkouActionButton(
                            stringResource(UiR.string.okou_retry),
                            onRetryUnlink,
                            enabled = enabled,
                            treatment = OkouActionTreatment.Outline,
                        )
                    link == PhoneLink.Corrupt || showSlot -> {
                        val focus = remember(link) { FocusRequester() }
                        val open =
                            rememberModalOpener(
                                focus,
                                unlinkOpen || !LocalWindowInfo.current.isWindowFocused,
                                onUnlink,
                                enabled = enabled,
                            )
                        val modifier = Modifier.focusRequester(focus)
                        if (showSlot) SlotNote(enabled, open, modifier)
                        else
                            OkouActionButton(
                                stringResource(R.string.phone_unlink),
                                open,
                                modifier,
                                enabled = enabled,
                                treatment = OkouActionTreatment.Outline,
                            )
                    }
                }
            }
    }
    SettingsSection(stringResource(R.string.computers_connection_details)) {
        SettingsGroup {
            SettingsRow(
                title = title,
                leading = { SettingsIcon(UiR.drawable.okou_ic_hourglass) },
                value =
                    if (time == null) stringResource(durationLabel(phone.minutes))
                    else LocalContext.current.phoneTime(time),
                onClick = if (editable) ({ choosing = true }) else null,
            )
            SettingsDivider()
            SettingsRow(
                title = stringResource(R.string.phone_count),
                leading = { SettingsIcon(UiR.drawable.okou_ic_link) },
                value = state.activeSessions.toString(),
            )
            if (restricted && phone.backgroundTipDismissed) {
                SettingsDivider()
                PhoneBackgroundRow()
            }
        }
    }
    if (choosing && editable) {
        SettingsSheet(title = title, onDismiss = { choosing = false }) {
            if (time != null) SettingsSheetDescription(stringResource(R.string.phone_from_now))
            DurationOptions(if (time == null) phone.minutes else null) {
                choosing = false
                phone.chooseDuration(it)
            }
        }
    }
}

@Composable
private fun SlotNote(enabled: Boolean, onUnlink: () -> Unit, modifier: Modifier) {
    val label = stringResource(R.string.phone_unlink)
    val note = stringResource(R.string.phone_slot, label)
    val start = note.indexOf(label)
    val style =
        TextLinkStyles(
            SpanStyle(MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline),
        )
    Text(
        buildAnnotatedString {
            append(note)
            if (enabled)
                addLink(
                    LinkAnnotation.Clickable("unlink", style) { onUnlink() },
                    start,
                    start + label.length,
                )
        },
        modifier = modifier,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}
