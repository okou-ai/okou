package ai.okou.android.remotedevices

import ai.okou.android.ContentEmpty
import ai.okou.android.ContentReadFailure
import ai.okou.android.LiveDestinationBackHandler
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouLinearProgressIndicator
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.OkouSkeletonLine
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsPage
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsRowPlaceholder
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.WorkspaceDetailTopBar
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.foundations.LocalOkouColors
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.remotedevices.R
import ai.okou.android.pageBottomInset
import ai.okou.android.pageGround
import ai.okou.android.rememberPreparationSkeleton
import ai.okou.android.state.rememberSavedKey
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun PhoneFilesRow(files: PhoneFolders, enabled: Boolean, open: () -> Unit) {
    val state by files.state.collectAsStateWithLifecycle()
    val count = state.entries?.size
    SettingsRow(
        title = stringResource(R.string.phone_files),
        leading = { SettingsIcon(UiR.drawable.okou_ic_folder) },
        value =
            when {
                state.failed || count == null -> null
                count == 0 -> stringResource(R.string.phone_files_none)
                else -> pluralStringResource(R.plurals.phone_files_count, count, count)
            },
        enabled = enabled,
        onClick = open,
    )
}

@Composable
private fun FolderAccessStatus(
    status: AndroidNodeHostStatus,
    policy: RemoteDeviceControlPolicy?,
    enabled: Boolean,
    onBack: () -> Unit,
    onAccess: () -> Unit,
) {
    when (status) {
        AndroidNodeHostStatus.Idle,
        AndroidNodeHostStatus.Paused,
        AndroidNodeHostStatus.Error ->
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.phone_title),
                    leading = { SettingsIcon(UiR.drawable.okou_ic_smartphone) },
                    value = stringResource(status.phoneLabel()),
                    supportingText = stringResource(R.string.phone_files_stopped),
                    enabled = enabled,
                    onClick = onBack,
                )
            }
        AndroidNodeHostStatus.Online -> {
            val label =
                when (policy) {
                    is RemoteDeviceControlPolicy.Saved -> policy.label()
                    RemoteDeviceControlPolicy.Deny -> R.string.computers_policy_blocked
                    RemoteDeviceControlPolicy.Ask -> UiR.string.okou_access_ask_each_time
                    else -> return
                }
            SettingsGroup {
                SettingsRow(
                    title = stringResource(R.string.computers_agent_access),
                    leading = { SettingsIcon(UiR.drawable.okou_ic_shield_check) },
                    value = stringResource(label),
                    enabled = enabled,
                    onClick = onAccess,
                )
            }
        }
        else -> Unit
    }
}

@StringRes
private fun FolderEntry.label() =
    when {
        mode == FolderMode.Lost -> R.string.phone_files_lost
        mode == FolderMode.Unavailable -> R.string.phone_files_unavailable
        writable -> R.string.phone_files_write
        else -> R.string.phone_files_read
    }

@Composable
private fun FolderProblem.Note() {
    Text(
        stringResource(
            when (this) {
                FolderProblem.Duplicate -> R.string.phone_files_duplicate
                FolderProblem.Overlap -> R.string.phone_files_overlap
                FolderProblem.Different -> R.string.phone_files_different
                FolderProblem.Storage -> R.string.phone_files_error
            },
        ),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
internal fun PhoneFilesPage(
    files: PhoneFolders,
    modifier: Modifier,
    enabled: Boolean,
    status: AndroidNodeHostStatus,
    policy: RemoteDeviceControlPolicy?,
    onBack: () -> Unit,
    onAccess: () -> Unit,
) {
    val state by files.state.collectAsStateWithLifecycle()
    val transfers by files.activity.collectAsStateWithLifecycle()
    val rows = state.entries
    val scope = rememberCoroutineScope()
    var selected by remember(files) { mutableStateOf<String?>(null) }
    var restoring by rememberSavedKey(maxChars = 36)
    var candidate by remember(files) { mutableStateOf<FolderSelection?>(null) }
    var problem by remember(files) { mutableStateOf<FolderProblem?>(null) }
    var pending by remember(files) { mutableStateOf(false) }
    val entry = candidate?.entry ?: rows?.find { it.folder.mount == selected }
    var confirmingRemoval by remember(entry?.folder?.mount) { mutableStateOf(false) }

    fun dismiss() {
        selected = null
        candidate = null
        problem = null
    }
    fun runAction(action: suspend () -> Unit) {
        if (!enabled || pending) return
        pending = true
        problem = null
        scope.launch {
            try {
                action()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                problem = (error as? FolderFailure)?.problem ?: FolderProblem.Storage
            } finally {
                pending = false
            }
        }
    }

    val picker =
        rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result
            ->
            val old = restoring
            restoring = null
            val data = result.data
            val tree = data?.data
            if (result.resultCode == Activity.RESULT_OK && data != null && tree != null) {
                runAction { candidate = files.inspectSelection(tree, data.flags, old) }
            }
        }
    fun pick(previous: PhoneFolder? = null) {
        restoring = previous?.mount
        problem = null
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        if (previous != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, previous.uri)
        try {
            picker.launch(intent)
        } catch (_: ActivityNotFoundException) {
            problem = FolderProblem.Storage
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { scope.launch { files.refresh() } }
    LiveDestinationBackHandler(onBack = onBack)
    val ground = LocalOkouColors.current.groupedBackground
    val active = enabled && !pending
    val add: @Composable (Modifier) -> Unit = { style ->
        OkouActionButton(
            stringResource(R.string.phone_files_add),
            { pick() },
            style,
            enabled = active && rows != null,
            pending = pending && entry == null,
            leadingIcon = { Icon(painterResource(UiR.drawable.okou_ic_add), null) },
        )
    }
    Column(
        modifier.fillMaxSize().pageGround(ground),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        WorkspaceDetailTopBar(
            stringResource(R.string.phone_files),
            onBack = onBack,
            containerColor = ground,
        )
        if (state.failed) {
            ContentReadFailure(
                R.string.phone_files_read_failed,
                action = {
                    OkouActionButton(
                        stringResource(UiR.string.okou_retry),
                        { runAction { files.refresh() } },
                        enabled = active,
                        treatment = OkouActionTreatment.Outline,
                    )
                },
            )
            return@Column
        }
        Column(Modifier.weight(1f)) {
            SettingsPage(rememberScrollState()) { height ->
                if (entry == null) problem?.Note()
                if (!rows.isNullOrEmpty()) {
                    FolderAccessStatus(status, policy, active, onBack, onAccess)
                }
                if (rows == null && !rememberPreparationSkeleton(preparing = true))
                    return@SettingsPage
                if (rows?.isEmpty() == true) {
                    ContentEmpty(
                        message = R.string.phone_files_empty,
                        viewportHeight = height,
                        supportingText = R.string.phone_files_intro,
                        icon = UiR.drawable.okou_ic_folder,
                        picture = {
                            Image(
                                painterResource(R.drawable.okou_phone_folder),
                                null,
                                Modifier.height(144.dp),
                            )
                        },
                        action = { add(Modifier) },
                    )
                } else {
                    SettingsSection(
                        stringResource(R.string.phone_files_list),
                        footer = stringResource(R.string.phone_files_scope),
                    ) {
                        SettingsGroup {
                            if (rows == null) {
                                repeat(3) { index ->
                                    if (index > 0) SettingsDivider()
                                    SettingsRowPlaceholder(
                                        leading = true,
                                        value = {
                                            OkouSkeletonLine(
                                                MaterialTheme.typography.bodyLarge.lineHeight,
                                                Modifier.width(64.dp),
                                            )
                                        },
                                    ) {
                                        OkouSkeletonBlock(Modifier.size(OkouIconSize.inline))
                                    }
                                }
                            } else
                                rows.forEachIndexed { index, row ->
                                    if (index > 0) SettingsDivider()
                                    SettingsRow(
                                        title = row.folder.name,
                                        leading = {
                                            SettingsIcon(
                                                if (row.visible) UiR.drawable.okou_ic_folder
                                                else UiR.drawable.okou_ic_file_warning,
                                            )
                                        },
                                        value = stringResource(row.label()),
                                        supportingText =
                                            transfers[row.folder.mount]?.let { writing ->
                                                stringResource(
                                                    if (writing) R.string.phone_files_writing
                                                    else R.string.phone_files_reading,
                                                )
                                            } ?: row.folder.source,
                                        enabled = active,
                                        onClick = {
                                            problem = null
                                            selected = row.folder.mount
                                        },
                                    )
                                }
                        }
                    }
                }
            }
        }
        if (rows == null || rows.isNotEmpty())
            add(
                Modifier.widthIn(max = 720.dp)
                    .pageBottomInset()
                    .padding(OkouSpace.lg)
                    .fillMaxWidth(),
            )
    }

    if (entry == null) return
    val selection = candidate
    val folder = entry.folder
    if (confirmingRemoval) {
        OkouConfirmationDialog(
            title = stringResource(R.string.phone_files_remove_title, folder.name),
            confirm = stringResource(R.string.phone_files_remove),
            destructive = true,
            confirmEnabled = active,
            dismissEnabled = !pending,
            confirmPending = pending,
            onDismiss = { if (!pending) confirmingRemoval = false },
            actionStatus = { problem?.Note() },
            onConfirm = {
                runAction {
                    files.remove(folder.mount)
                    dismiss()
                }
            },
        ) {
            Text(stringResource(R.string.phone_files_remove_note))
        }
        return
    }
    var draftReadOnly by remember(folder.mount) { mutableStateOf(folder.readOnly) }
    val readOnly = if (selection != null) draftReadOnly else folder.readOnly
    SettingsSheet(
        title =
            stringResource(
                if (selection != null) R.string.phone_files_add else R.string.phone_files_details,
            ),
        onDismiss = { if (!pending) dismiss() },
        dismissible = !pending,
        pinActions = true,
        actions =
            if (selection == null) null
            else {
                {
                    OkouActionButton(
                        stringResource(
                            if (selection.restoring == null) R.string.phone_files_add
                            else R.string.phone_files_restore,
                        ),
                        {
                            runAction {
                                files.add(selection, draftReadOnly)
                                dismiss()
                            }
                        },
                        Modifier.fillMaxWidth(),
                        enabled = active,
                        pending = pending,
                    )
                }
            },
    ) {
        if (selection != null)
            SettingsSheetDescription(stringResource(R.string.phone_files_confirm))
        SettingsGroup {
            SettingsRow(
                title = folder.name,
                leading = { SettingsIcon(UiR.drawable.okou_ic_folder) },
                supportingText = folder.source,
            )
        }
        transfers[folder.mount]?.let { writing ->
            SettingsSheetDescription(
                stringResource(
                    if (writing) R.string.phone_files_writing else R.string.phone_files_reading,
                ),
            )
            OkouLinearProgressIndicator(Modifier.fillMaxWidth())
        }
        when (entry.mode) {
            FolderMode.Lost,
            FolderMode.Unavailable -> {
                val lost = entry.mode == FolderMode.Lost
                SettingsSheetDescription(stringResource(entry.label()))
                OkouActionButton(
                    stringResource(
                        if (lost) R.string.phone_files_restore else UiR.string.okou_retry,
                    ),
                    { if (lost) pick(folder) else runAction { files.refresh() } },
                    Modifier.fillMaxWidth(),
                    enabled = active,
                    treatment = OkouActionTreatment.Outline,
                )
            }
            FolderMode.Writable ->
                SettingsSection(
                    stringResource(R.string.computers_agent_access),
                    footer =
                        stringResource(
                            if (readOnly) R.string.phone_files_read_note
                            else R.string.phone_files_write_note,
                        ),
                ) {
                    SettingsGroup {
                        SettingsSwitchRow(
                            title = stringResource(R.string.phone_files_read),
                            leading = null,
                            checked = readOnly,
                            onCheckedChange =
                                if (!active) null
                                else
                                    { value ->
                                        if (selection != null) draftReadOnly = value
                                        else runAction { files.setReadOnly(folder.mount, value) }
                                    },
                        )
                    }
                }
            FolderMode.ReadOnly,
            FolderMode.NoAtomicWrite ->
                SettingsGroup {
                    SettingsRow(
                        title = stringResource(R.string.phone_files_read),
                        leading = { SettingsIcon(UiR.drawable.okou_ic_lock) },
                        supportingText =
                            stringResource(
                                if (entry.mode == FolderMode.NoAtomicWrite)
                                    R.string.phone_files_unsafe
                                else R.string.phone_files_system,
                            ),
                    )
                }
        }
        problem?.Note()
        if (selection == null)
            OkouActionButton(
                stringResource(R.string.phone_files_remove),
                {
                    problem = null
                    confirmingRemoval = true
                },
                Modifier.fillMaxWidth(),
                destructive = true,
                enabled = active,
                treatment = OkouActionTreatment.Text,
            )
    }
}
