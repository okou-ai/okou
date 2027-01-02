package ai.okou.android.settings

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouCircularProgressIndicator
import ai.okou.android.OkouConfirmationDialog
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouRowLeading
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberModalOpener
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

@Composable
internal fun ConnectAccountPicker(
    state: WorkspaceSettingsState,
    enabled: Boolean,
    holdFocusReturn: Boolean,
    connect: (ModelAccountProvider) -> Unit,
) {
    val title = stringResource(R.string.settings_account_connect)
    SettingsMenuTrigger(
        enabled = enabled,
        holdFocusReturn = holdFocusReturn,
        menu = { expanded, dismiss ->
            if (!expanded) return@SettingsMenuTrigger
            SettingsSheet(title, dismiss) {
                SettingsGroup {
                    ModelAccountProvider.entries.filter(state::canAdd).forEachIndexed {
                        index,
                        provider ->
                        if (index > 0) SettingsDivider()
                        SettingsRow(
                            stringResource(provider.title),
                            leading = {
                                OkouRowLeading {
                                    Icon(
                                        painterResource(modelAccountProviderIcon(provider)),
                                        null,
                                        Modifier.size(OkouIconSize.providerMark),
                                    )
                                }
                            },
                            onClick = {
                                dismiss()
                                connect(provider)
                            },
                            enabled = enabled,
                            showChevron = false,
                        )
                    }
                }
            }
        },
    ) { modifier, open ->
        OkouActionButton(title, open, modifier, enabled = enabled)
    }
}

@Composable
internal fun ConnectModelAccountRow(
    provider: String,
    atLimit: Boolean,
    enabled: Boolean,
    holdFocusReturn: Boolean,
    connect: () -> Unit,
) {
    val focus = remember(provider) { FocusRequester() }
    val label = stringResource(R.string.settings_account_connect)
    val description = stringResource(UiR.string.okou_metadata, label, provider)
    val limitMessage =
        if (atLimit) {
            stringResource(
                R.string.settings_account_limit_reached,
                MODEL_ACCOUNT_LIMIT_PER_PROVIDER,
            )
        } else null
    SettingsRow(
        title = label,
        leading = { SettingsIcon(UiR.drawable.okou_ic_add) },
        modifier =
            Modifier.focusRequester(focus).semantics {
                contentDescription = description
                if (limitMessage != null) stateDescription = limitMessage
            },
        onClick = rememberModalOpener(focus, holdFocusReturn, connect),
        enabled = enabled && !atLimit,
        showChevron = false,
        supportingText = limitMessage,
    )
}

@Composable
internal fun AccountMenu(
    provider: String,
    name: String,
    enabled: Boolean,
    holdFocusReturn: Boolean,
    reconnect: () -> Unit,
    disconnect: () -> Unit,
) {
    Box {
        SettingsMenuTrigger(
            enabled = enabled,
            holdFocusReturn = holdFocusReturn,
            menu = { expanded, dismiss ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        listOf(
                            // iOS draws the account menu's actions with their Lucide marks.
                            WorkspaceMenuItem(
                                stringResource(UiR.string.okou_action_reconnect),
                                icon = UiR.drawable.okou_ic_update,
                            ) {
                                dismiss()
                                reconnect()
                            },
                            WorkspaceMenuItem(
                                stringResource(R.string.settings_account_disconnect),
                                icon = UiR.drawable.okou_ic_log_out,
                                destructive = true,
                            ) {
                                dismiss()
                                disconnect()
                            },
                        ),
                    close = dismiss,
                )
            },
        ) { modifier, open ->
            IconButton(onClick = open, modifier = modifier, enabled = enabled) {
                // iOS draws the account's ellipsis in supporting grey, behind the account's name.
                Icon(
                    painterResource(UiR.drawable.okou_ic_more_vert),
                    stringResource(R.string.settings_account_more, provider, name),
                    Modifier.size(OkouIconSize.standard),
                    tint =
                        if (enabled) MaterialTheme.colorScheme.onSurfaceVariant
                        else LocalContentColor.current,
                )
            }
        }
    }
}

@Composable
internal fun ModelAccountDialogs(
    model: WorkspaceSettingsModel,
    current: AccountPrompt,
    state: WorkspaceSettingsState,
) {
    val access = model.accountAccess
    when (current) {
        is AccountPrompt.Link -> key(current.attempt) { LinkAccountSheet(current, access) }
        is AccountPrompt.Reset -> {
            val account =
                state.accounts.value?.find { it.matchesReviewedAccount(current.account) } ?: return
            val credits = account.availableResetCredits() ?: return
            val provider = account.provider ?: return
            val name = account.visibleName ?: stringResource(provider.title)
            val locale = LocalLocale.current.platformLocale
            val remaining =
                remember(locale) { NumberFormat.getIntegerInstance(locale) }.format(credits)
            OkouConfirmationDialog(
                title = stringResource(R.string.settings_account_reset_title),
                confirm = stringResource(R.string.settings_account_reset_action),
                onDismiss = { access.dismissReset(current) },
                onConfirm = { model.reset(current) },
                confirmEnabled =
                    account.id !in state.resetting && state.switching[provider] != account.id,
                destructive = true,
            ) {
                Text(stringResource(R.string.settings_account_reset_confirm, name, remaining))
            }
        }
        is AccountPrompt.Disconnect -> {
            val provider = current.account.provider ?: return
            val name = current.account.visibleName ?: stringResource(provider.title)
            OkouConfirmationDialog(
                title =
                    stringResource(
                        R.string.settings_account_disconnect_title,
                        stringResource(provider.title),
                    ),
                confirm = stringResource(R.string.settings_account_disconnect),
                pendingConfirmLabel = stringResource(R.string.settings_account_disconnecting),
                confirmPending = current.pending,
                confirmEnabled = !current.pending,
                dismissEnabled = !current.pending,
                destructive = true,
                onDismiss = { access.dismissDisconnect(current) },
                onConfirm = { access.disconnect(current) },
                actionStatus =
                    if (current.failed) {
                        {
                            AccountError(
                                stringResource(R.string.settings_account_disconnect_failed),
                            )
                        }
                    } else null,
            ) {
                Text(stringResource(R.string.settings_account_disconnect_body, name))
            }
        }
    }
}

@Composable
private fun AccountError(message: String) {
    Text(
        message,
        Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
    )
}

@Composable
internal fun LinkAccountSheet(link: AccountPrompt.Link, access: ModelAccountAccess) {
    val provider = stringResource(link.provider.title)
    val title =
        stringResource(
            if (link.account == null) R.string.settings_account_connect_title
            else R.string.settings_account_reconnect_title,
            provider,
        )
    val session = link.session
    val submitting = link.phase == LinkPhase.Submitting
    val dismiss = { access.dismissLink(link) }
    val failureMessage =
        when (link.phase) {
            LinkPhase.Expired -> R.string.settings_account_expired
            LinkPhase.UnsupportedRegion -> R.string.settings_account_region_unavailable
            LinkPhase.Failed -> R.string.settings_account_link_failed
            else -> null
        }
    val restart = failureMessage != null
    val device = session?.verificationCode != null
    // Do not let a pasted authorization code or redirect URL enter a saved-state bundle.
    val field = remember(session) { TextFieldState() }
    val snackbar = remember(session) { SnackbarHostState() }
    val openBrowser = session?.let { settingsWebClick(it.browserUrl, snackbar) }
    val open = stringResource(R.string.settings_account_open, provider)
    val confirm = stringResource(R.string.settings_account_finish)
    val checking = stringResource(UiR.string.chat_project_checking)
    SettingsSheet(
        title = title,
        onDismiss = dismiss,
        pinActions = true,
        secure = true,
        animateSize = true,
        dismissible = !submitting,
        feedback = SettingsSheetFeedback(snackbar),
        actionSpacing = OkouFormLayout.GroupGap,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.settings_cancel),
                cancel = dismiss,
                cancelEnabled = !submitting,
                confirmLabel =
                    when {
                        restart -> stringResource(UiR.string.okou_retry)
                        session == null -> null
                        device -> open
                        submitting -> checking
                        else -> confirm
                    },
                confirm = {
                    when {
                        restart -> access.restart(link)
                        device -> openBrowser?.invoke()
                        else -> access.submit(link, field.text.toString())
                    }
                },
                confirmLayoutLabels =
                    if (device || restart) emptyList() else listOf(confirm, checking),
                confirmEnabled =
                    restart ||
                        (!submitting && session != null && (device || field.text.isNotBlank())),
                confirmPending = submitting,
            )
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(OkouFormLayout.ActionGap)) {
            if (link.account != null) {
                Text(
                    stringResource(
                        R.string.settings_account_replace,
                        link.account.visibleName ?: provider,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            when {
                failureMessage != null -> AccountError(stringResource(failureMessage))
                session == null ->
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // iOS `OkouLoadingRow`: a small muted spinner and what is loading.
                        OkouCircularProgressIndicator(
                            Modifier.size(OkouIconSize.standard),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            strokeWidth = 2.dp,
                        )
                        Text(
                            stringResource(R.string.settings_account_starting),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                session.verificationCode != null -> {
                    Text(
                        stringResource(R.string.settings_account_device_help, provider),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    SelectionContainer {
                        Text(
                            session.verificationCode,
                            style =
                                MaterialTheme.typography.titleLarge.copy(
                                    fontFamily = OkouMonoFontFamily,
                                ),
                        )
                    }
                }
                else -> {
                    val google = link.provider == ModelAccountProvider.GoogleAi
                    val invalid = link.phase == LinkPhase.InvalidCode
                    val fieldFocus = remember { FocusRequester() }
                    LaunchedWhenInteractive(invalid) { if (invalid) fieldFocus.requestFocus() }
                    Text(
                        stringResource(
                            if (google) R.string.settings_account_google_help
                            else R.string.settings_account_claude_help,
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    val canRestart = link.canRestart
                    val startAgain = stringResource(R.string.settings_account_restart)
                    OkouActionButton(
                        if (canRestart) startAgain else open,
                        { if (canRestart) access.restart(link) else openBrowser?.invoke() },
                        Modifier.fillMaxWidth(),
                        enabled = !submitting,
                        treatment = OkouActionTreatment.Outline,
                        layoutLabels = if (google) emptyList() else listOf(open, startAgain),
                        leadingIcon =
                            if (canRestart) null
                            else {
                                {
                                    Icon(
                                        painterResource(UiR.drawable.okou_ic_open_in_new),
                                        null,
                                        Modifier.size(18.dp),
                                    )
                                }
                            },
                    )
                    val message = stringResource(R.string.settings_account_invalid_code)
                    OkouOutlinedSecureTextField(
                        state = field,
                        modifier = Modifier.focusRequester(fieldFocus),
                        label =
                            stringResource(
                                if (google) R.string.settings_account_redirect
                                else R.string.settings_account_code,
                            ),
                        enabled = !submitting,
                        isError = invalid,
                        supportingText = message.takeIf { invalid },
                        supportingReferences = listOf(message),
                    )
                }
            }
        }
    }
}
