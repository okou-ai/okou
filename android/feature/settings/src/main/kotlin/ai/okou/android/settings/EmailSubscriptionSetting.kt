package ai.okou.android.settings

import ai.okou.android.ContentIllustrationLayout
import ai.okou.android.ContentReadProgress
import ai.okou.android.LocalDestinationInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.PaneFeedback
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.SettingsTrigger
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun EmailSubscriptionSetting(
    model: EmailSubscriptionSettings?,
    modifier: Modifier = Modifier,
    actionsEnabled: Boolean = true,
    startupReadFailed: Boolean = false,
    openAccount: () -> Unit,
) {
    val title = stringResource(R.string.settings_email_updates)
    var dismissToken by remember { mutableIntStateOf(0) }
    SettingsTrigger(
        dismissToken = dismissToken,
        content = { dismiss ->
            EmailSubscriptionSheet(
                title,
                model,
                dismiss,
                openAccount = {
                    dismissToken++
                    openAccount()
                },
                actionsEnabled,
                startupReadFailed,
            )
        },
    ) { triggerModifier, open ->
        SettingsRow(
            title,
            leading = { SettingsIcon(UiR.drawable.okou_ic_mail) },
            modifier = modifier.then(triggerModifier),
            onClick = open,
        )
    }
}

@Composable
private fun EmailSubscriptionSheet(
    title: String,
    model: EmailSubscriptionSettings?,
    dismiss: () -> Unit,
    openAccount: () -> Unit,
    actionsEnabled: Boolean,
    startupReadFailed: Boolean,
) {
    if (!LocalDestinationInteractive.current || !rememberDestinationActivated(model)) return
    val active = rememberDestinationResumed()
    val modelState = model?.state?.collectAsStateWithLifecycle()
    val state = modelState?.value ?: remember { EmailSubscriptionState() }
    val snackbar = remember { SnackbarHostState() }
    PaneFeedback(
        listOf(
            model?.let {
                settingsRefreshError(
                    snackbar,
                    state.read.refreshFailure,
                    R.string.settings_email_refresh_failed,
                    model::dismissRefreshFailure,
                )
            },
            model?.let {
                state.saveFailure?.let { receipt ->
                    PaneFeedbackError(receipt.order) {
                        PaneFeedbackFailure(
                            snackbar,
                            receipt,
                            stringResource(R.string.settings_email_save_failed),
                        ) {
                            model.dismissSaveFailure(receipt)
                        }
                    }
                }
            },
        ),
        snackbar = snackbar,
    )
    fun close() {
        model?.setPanelOpen(false)
        dismiss()
    }
    DisposableEffect(model) {
        model?.setPanelOpen(true)
        onDispose { model?.setPanelOpen(false) }
    }
    DisposableEffect(model, active) {
        model?.visible(active)
        onDispose { model?.visible(false) }
    }
    SettingsSheet(
        title = title,
        onDismiss = ::close,
        animateSize = true,
        fullScreenInShortWindow = true,
        feedback = SettingsSheetFeedback(snackbar),
        progress = {
            ContentReadProgress(R.string.settings_email_refreshing, visible = state.read.refreshing)
        },
    ) {
        val confirmed = state.read.value
        when {
            confirmed == null && (startupReadFailed || state.read.initialFailure) ->
                SettingsReadError(ContentIllustrationLayout.Panel)
            confirmed == null -> {
                SettingsPlaceholder(
                    stringResource(R.string.settings_email_refreshing),
                    visible =
                        rememberContentPresentationSkeleton(
                            state.read.initialReadStartedAt,
                            preparing = model == null,
                        ),
                ) {
                    EmailSubscriptionSwitch(checked = null, email = "", onCheckedChange = null)
                }
            }
            else -> {
                SettingsGroup {
                    EmailSubscriptionSwitch(
                        checked = state.checked,
                        email = confirmed.email,
                        onCheckedChange =
                            if (actionsEnabled && state.canChange) model?.let { it::subscribe }
                            else null,
                    )
                }
            }
        }
        // iOS: what a switch covers is the section note under its card (the sheet has no header).
        OkouSectionNote(stringResource(R.string.settings_email_scope), Modifier.fillMaxWidth())
        if (confirmed != null) {
            if (!confirmed.canReceive) {
                SettingsDetailStatus(stringResource(R.string.settings_email_unavailable))
                OkouActionButton(
                    label = stringResource(R.string.settings_email_check_address),
                    onClick = {
                        close()
                        openAccount()
                    },
                    treatment = OkouActionTreatment.Text,
                )
            }
        }
    }
}

@Composable
private fun EmailSubscriptionSwitch(
    checked: Boolean?,
    email: String?,
    onCheckedChange: ((Boolean) -> Unit)?,
) {
    SettingsSwitchRow(
        stringResource(R.string.settings_email_receive),
        leading = { SettingsIcon(UiR.drawable.okou_ic_mail) },
        checked = checked,
        onCheckedChange = onCheckedChange,
        supportingText = email,
    )
}
