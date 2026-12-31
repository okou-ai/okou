package ai.okou.android.connectors

import ai.okou.android.ContentReadFeedback
import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouActionButton
import ai.okou.android.OkouActionTreatment
import ai.okou.android.OkouFormActions
import ai.okou.android.OkouFormFooter
import ai.okou.android.OkouFormLayout
import ai.okou.android.OkouMonoFontFamily
import ai.okou.android.OkouOutlinedSecureTextField
import ai.okou.android.OkouOutlinedTextField
import ai.okou.android.RenameFieldError
import ai.okou.android.RenameForm
import ai.okou.android.RenameTextField
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.chat.trimJsWhitespace
import ai.okou.android.core.actioncards.R as CardsR
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.currentSettingsSheetBodyHeight
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.feature.connectors.R
import ai.okou.android.okouFormFooterAllowance
import ai.okou.android.openWebLink
import ai.okou.android.rememberContentReadSkeleton
import android.content.ActivityNotFoundException
import android.content.IntentSender
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.time.TimeMark
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl

@Composable
fun ConnectorRenameSheet(
    editor: ConnectorRenameEditor,
    confirmedLabel: String?,
    canModify: Boolean,
    action: ConnectorAction?,
    save: (RenameForm) -> Unit,
    cancel: () -> Unit,
    readFeedback: SnackbarHostState,
) {
    val draft = editor.draft
    val saving = action?.busy == true
    val acknowledged = !saving && action?.result == ConnectorResult.Renamed
    LaunchedEffect(editor, confirmedLabel, saving, acknowledged) {
        if (confirmedLabel != null && !acknowledged) {
            editor.receive(confirmedLabel, readOnly = saving)
        }
    }
    if (acknowledged && editor.matchesSubmitted) return
    val form = draft.form(confirmedLabel, canModify && !saving, CONNECTOR_ACCOUNT_NAME_LIMIT)
    val required = stringResource(R.string.connector_rename_required)
    val tooLong = stringResource(R.string.connector_rename_too_long, CONNECTOR_ACCOUNT_NAME_LIMIT)
    val errorMessage =
        when (form.error) {
            RenameFieldError.Required -> required
            RenameFieldError.TooLong -> tooLong
            null -> null
        }
    val problem =
        action?.problem?.takeUnless {
            editor.submitted != null &&
                confirmedLabel != null &&
                editor.submitted == confirmedLabel.trimJsWhitespace()
        }
    val saveFailureMessage = stringResource(UiR.string.chat_rename_save_failed)
    val feedback =
        when {
            problem == ConnectorProblem.Failed -> saveFailureMessage
            problem != null -> stringResource(connectorActionProblemMessage(problem))
            else -> null
        }
    val saveLabel = stringResource(UiR.string.instructions_save)
    val savingLabel = stringResource(UiR.string.settings_saving)
    val submit = { save(form) }
    SettingsSheet(
        stringResource(R.string.connector_rename_title),
        cancel,
        modifier = Modifier.testTag("connector-sheet"),
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        dismissible = action?.busy != true,
        feedback =
            SettingsSheetFeedback(
                readFeedback,
                SettingsSheetFeedbackPlacement.OutsidePanel,
                manageTimeout = false,
            ),
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.settings_cancel),
                confirmLabel = if (saving) savingLabel else saveLabel,
                cancel = cancel,
                confirm = submit,
                confirmEnabled = form.canSave,
                modifier = Modifier.padding(top = OkouFormLayout.ActionGap),
                cancelEnabled = action?.busy != true,
                confirmLayoutLabels = listOf(saveLabel, savingLabel),
                confirmPending = saving,
            )
        },
    ) {
        val message = errorMessage ?: feedback
        RenameTextField(
            draft.input,
            stringResource(R.string.connector_account_name),
            retainedSelection = { editor.focusedSelection },
            retainSelection = {
                editor.focusedSelection = it
            }, // Keeping the field editable during save retains its IME session.
            readOnly = !canModify && !saving,
            message = message,
            hasError = message != null,
            supportReferences = listOf(required, tooLong, saveFailureMessage),
            submit = submit,
            modifier = Modifier.testTag("connector-input"),
        )
    }
}

internal class ConnectorSheetSpec(
    val title: String,
    val onDismiss: () -> Unit,
    val contentKey: Any,
    val dismissible: Boolean,
    val secure: Boolean = false,
    val actionStatusHeight: Dp = 0.dp,
    val feedback: SettingsSheetFeedback? = null,
    val actions: (@Composable () -> Unit)? = null,
    val content: @Composable ColumnScope.() -> Unit,
)

@Composable
internal fun ConnectorSheetHost(spec: ConnectorSheetSpec) {
    SettingsSheet(
        title = spec.title,
        onDismiss = spec.onDismiss,
        modifier = Modifier.testTag("connector-sheet"),
        contentKey = spec.contentKey,
        pinActions = true,
        animateSize = true,
        fullScreenInShortWindow = true,
        dismissible = spec.dismissible,
        secure = spec.secure,
        actionStatusHeight = spec.actionStatusHeight,
        feedback = spec.feedback,
        actions =
            spec.actions?.let { renderActions -> { key(spec.contentKey) { renderActions() } } },
    ) {
        key(spec.contentKey) { spec.content(this) }
    }
}

@Composable
internal fun verificationOnlySheetSpec(
    cancel: () -> Unit,
    canDismiss: Boolean,
    busy: Boolean,
    verify: (() -> Unit)?,
): ConnectorSheetSpec =
    ConnectorSheetSpec(
        title = stringResource(CardsR.string.conversation_action_unavailable_title),
        onDismiss = cancel,
        contentKey = Unit,
        dismissible = canDismiss,
        actions = {
            OkouFormActions(
                cancelLabel = stringResource(UiR.string.settings_cancel),
                confirmLabel =
                    verify?.let { stringResource(R.string.connector_verify_authorization) },
                cancel = cancel,
                cancelEnabled = canDismiss,
                confirm = { verify?.invoke() },
                confirmEnabled = !busy,
            )
        },
    ) {
        SettingsSheetDescription(
            stringResource(
                if (busy) UiR.string.chat_project_checking
                else R.string.connector_waiting_authorization,
            ),
        )
    }

@Composable
fun ConnectorAuthorizationSheet(
    model: ConnectorModel,
    service: String?,
    detail: ConnectorRead<ConnectorServiceDetail>,
    account: ConnectorSavedAccount?,
    addingAccount: Boolean,
    canModify: Boolean,
    action: ConnectorAction?,
    cancel: () -> Unit,
    readFeedback: SnackbarHostState,
    allowDismiss: Boolean = true,
    reauthorizing: Boolean = account != null,
    waitingForAccount: Boolean = false,
    accountUnavailable: Boolean = false,
    accountsFailed: Boolean = false,
    loadingStartedAt: TimeMark? = detail.startedAt,
    contentKey: Any? = null,
    accessLost: State<Boolean>? = null,
) {
    ConnectorSheetHost(
        rememberBuiltinConnectorAuthorizationSheetSpec(
            model = model,
            service = service,
            detail = detail,
            account = account,
            addingAccount = addingAccount,
            canModify = canModify,
            action = action,
            cancel = cancel,
            readFeedback = readFeedback,
            allowDismiss = allowDismiss,
            reauthorizing = reauthorizing,
            waitingForAccount = waitingForAccount,
            accountUnavailable = accountUnavailable,
            accountsFailed = accountsFailed,
            loadingStartedAt = loadingStartedAt,
            contentKey = contentKey,
            accessLost = accessLost,
        ),
    )
}

internal fun ConnectorAuthMethod.canStartWithoutForm(): Boolean =
    manualFields.isEmpty() &&
        startOptions.isEmpty() &&
        when (grantKind) {
            ConnectorAuthGrantKind.None,
            ConnectorAuthGrantKind.OpenIdAuth,
            ConnectorAuthGrantKind.AuthCode,
            ConnectorAuthGrantKind.Automatic -> true
            else -> false
        }

@Composable
internal fun rememberBuiltinConnectorAuthorizationSheetSpec(
    model: ConnectorModel,
    service: String?,
    detail: ConnectorRead<ConnectorServiceDetail>,
    account: ConnectorSavedAccount?,
    addingAccount: Boolean,
    canModify: Boolean,
    action: ConnectorAction?,
    cancel: () -> Unit,
    readFeedback: SnackbarHostState,
    allowDismiss: Boolean = true,
    reauthorizing: Boolean = account != null,
    waitingForAccount: Boolean = false,
    accountUnavailable: Boolean = false,
    accountsFailed: Boolean = false,
    loadingStartedAt: TimeMark? = detail.startedAt,
    contentKey: Any? = null,
    accessLost: State<Boolean>? = null,
): ConnectorSheetSpec {
    val targetReady =
        !waitingForAccount &&
            !accountUnavailable &&
            !accountsFailed &&
            (!reauthorizing || account != null)
    val step =
        action?.authorization.takeIf {
            (targetReady && detail.data != null) || it is ConnectorAuthorization.Receipt
        }
    // Keep the registered Google result callback at the same call site across access loss.
    ConnectorOAuthLaunch(model, action, step, accessLost)
    if (accessLost?.value == true) {
        return verificationOnlySheetSpec(
            cancel = cancel,
            canDismiss = allowDismiss,
            busy = action?.busy == true,
            verify =
                when (action?.pendingVerification) {
                    PendingVerification.CheckExternalReceipt -> model::checkExternalAuthorization
                    PendingVerification.CheckAuthorization -> model::checkAuthorization
                    PendingVerification.AwaitProvider,
                    null -> null
                },
        )
    }
    val actionLabel =
        remember(account?.id, account?.scopeMismatch, reauthorizing, addingAccount) {
            when {
                account?.scopeMismatch == true -> R.string.connector_update_permissions
                account != null || reauthorizing -> UiR.string.okou_action_reconnect
                addingAccount -> R.string.connector_add
                else -> R.string.connector_connect
            }
        }
    val verb = stringResource(actionLabel)
    val title =
        if (service != null) stringResource(UiR.string.okou_metadata, verb, service) else verb
    val accountLabel = account?.label()
    val idle = action?.busy != true
    val canDismiss = idle && allowDismiss
    val methods =
        if (targetReady) {
            detail.data?.methods.orEmpty().filter { account == null || it.id == account.authMethod }
        } else emptyList()
    var selectedId by remember(service, account?.id) { mutableStateOf<String?>(null) }
    val method = methods.firstOrNull { it.id == selectedId } ?: methods.firstOrNull()
    val builtinSlug = (detail.data?.entry?.target as? ConnectorTarget.Builtin)?.slug
    val reviewScopes = account?.scopeMismatch == true
    var changes by
        remember(builtinSlug, account?.id, reviewScopes) {
            mutableStateOf(ConnectorRead<ConnectorScopeChanges>())
        }
    if (reviewScopes && builtinSlug != null && step == null && targetReady) {
        LaunchedWhenInteractive(builtinSlug, account.id) {
            changes = model.readScopeChanges(builtinSlug, account.id)
        }
    }
    val methodReceipt = step is ConnectorAuthorization.Receipt && step.fromMethodForm
    val showMethodForm = step == null || methodReceipt
    val methodSubmitLabel =
        when (method?.grantKind) {
            null -> null
            ConnectorAuthGrantKind.None,
            ConnectorAuthGrantKind.Manual -> actionLabel
            else -> R.string.connector_continue_provider
        }
    val directSubmission =
        when (method?.grantKind) {
            ConnectorAuthGrantKind.None,
            ConnectorAuthGrantKind.Manual,
            ConnectorAuthGrantKind.Automatic -> true
            else -> false
        }
    val chosenOptions = remember(method?.id) { mutableStateMapOf<String, String>() }
    val options =
        method
            ?.startOptions
            .orEmpty()
            .mapNotNull { option ->
                val value = chosenOptions[option.id] ?: option.defaultValue
                option.options.find { it.value == value }?.let { option.id to it.value }
            }
            .toMap()
    val fields =
        if (showMethodForm) {
            val fieldIds = method?.manualFields.orEmpty().map { it.id }
            remember(method?.id, fieldIds) { fieldIds.associateWith { TextFieldState() } }
        } else emptyMap()
    DisposableEffect(fields) {
        onDispose {
            for (fieldState in fields.values) {
                fieldState.edit { replace(0, length, "") }
            }
        }
    }
    val context = LocalContext.current
    val continueInBrowser = { model.openBrowser { openWebLink(context, it) } }
    val browserOpened = action?.browserOpened == true
    val canContinue = idle && action?.reconciling != true
    val googleNativeAuthorizer = LocalGoogleNativeAuthorizer.current
    val stravaNativeAuthorizer = LocalStravaNativeAuthorizer.current
    val openStrava = { attemptId: String ->
        model.openStravaNative(attemptId) { stravaNativeAuthorizer.launch(context, it) }
    }
    fun start(method: ConnectorAuthMethod, values: Map<String, String>) {
        val allowNativeApp =
            when {
                builtinSlug == null ||
                    method.grantKind != ConnectorAuthGrantKind.AuthCode ||
                    method.id != "oauth" -> false
                isStravaNativeConnector(builtinSlug) -> stravaNativeAuthorizer.isAvailable(context)
                else -> googleNativeAuthorizer.isAvailable(context)
            }
        model.startAuthorization(account?.id, method.id, values, allowNativeApp = allowNativeApp)
    }
    if (step is ConnectorAuthorization.StravaNative) {
        LaunchedWhenInteractive(step, canContinue, browserOpened, action?.problem) {
            if (canContinue && !browserOpened && action?.problem == null) {
                openStrava(step.attemptId)
            }
        }
    }
    val externalCodeSessionId =
        when (step) {
            is ConnectorAuthorization.External -> step.sessionId
            is ConnectorAuthorization.Receipt -> step.externalCodeSessionId
            else -> null
        }
    val code = remember(externalCodeSessionId) { TextFieldState() }
    DisposableEffect(code) { onDispose { code.edit { replace(0, length, "") } } }
    val codeLength = code.text.trim().length
    val hasSecretField =
        externalCodeSessionId != null ||
            (showMethodForm &&
                method?.grantKind == ConnectorAuthGrantKind.Manual &&
                method.manualFields.any {
                    it.inputType == ConnectorManualFieldInputType.Password
                })
    val browserVerification =
        (step is ConnectorAuthorization.Browser || step is ConnectorAuthorization.StravaNative) &&
            browserOpened
    val browserReceipt = step is ConnectorAuthorization.Receipt && step.fromBrowser
    val deviceCode =
        when (step) {
            is ConnectorAuthorization.Device -> step.code
            is ConnectorAuthorization.Receipt -> step.deviceCode
            else -> null
        }
    val waitingForDevice = step is ConnectorAuthorization.Device && browserOpened
    val checkingAuthorization =
        !idle &&
            (browserVerification ||
                externalCodeSessionId != null ||
                waitingForDevice ||
                step is ConnectorAuthorization.GoogleNative ||
                step is ConnectorAuthorization.GoogleNativeVerification ||
                step is ConnectorAuthorization.DeviceVerification ||
                step == null && directSubmission ||
                step is ConnectorAuthorization.Receipt)
    val startingAuthorization = !idle && !checkingAuthorization && (step != null || method != null)
    val awaitingExternalReceipt = action?.awaitingExternalReceipt == true
    val submitLabel =
        when (step) {
            is ConnectorAuthorization.Browser,
            is ConnectorAuthorization.StravaNative ->
                when {
                    checkingAuthorization -> UiR.string.chat_project_checking
                    startingAuthorization -> UiR.string.okou_action_submitting
                    browserOpened -> R.string.connector_verify_authorization
                    else -> R.string.connector_open_provider
                }
            is ConnectorAuthorization.GoogleNative ->
                if (checkingAuthorization) UiR.string.chat_project_checking
                else R.string.connector_waiting_authorization
            is ConnectorAuthorization.Device ->
                when {
                    checkingAuthorization -> UiR.string.chat_project_checking
                    startingAuthorization -> UiR.string.okou_action_submitting
                    waitingForDevice -> R.string.connector_waiting_authorization
                    else -> R.string.connector_continue_provider
                }
            is ConnectorAuthorization.External ->
                when {
                    checkingAuthorization -> UiR.string.chat_project_checking
                    awaitingExternalReceipt -> R.string.connector_verify_authorization
                    else -> R.string.connector_submit_code
                }
            is ConnectorAuthorization.Receipt,
            is ConnectorAuthorization.GoogleNativeVerification,
            is ConnectorAuthorization.DeviceVerification ->
                if (checkingAuthorization) UiR.string.chat_project_checking
                else R.string.connector_verify_authorization
            null ->
                when {
                    checkingAuthorization -> UiR.string.chat_project_checking
                    startingAuthorization -> UiR.string.okou_action_submitting
                    else -> methodSubmitLabel
                }
        }
    val canSubmit =
        when (step) {
            is ConnectorAuthorization.Receipt,
            is ConnectorAuthorization.GoogleNativeVerification,
            is ConnectorAuthorization.DeviceVerification -> idle
            is ConnectorAuthorization.GoogleNative -> false
            is ConnectorAuthorization.Device -> canContinue && !browserOpened
            is ConnectorAuthorization.External ->
                canContinue &&
                    (awaitingExternalReceipt || codeLength in 1..CONNECTOR_EXTERNAL_CODE_LIMIT)
            null ->
                canModify &&
                    (!reviewScopes || changes.data != null) &&
                    action?.problem != ConnectorProblem.AuthorizationUnconfirmed &&
                    method != null &&
                    method.manualFields.all {
                        !it.required || fields.getValue(it.id).text.isNotBlank()
                    } &&
                    method.startOptions.all { !it.required || !options[it.id].isNullOrBlank() }
            else -> canContinue
        }
    // Only a fresh, user-opened panel may initiate a request. Subsequent attempts are explicit.
    var started by remember(contentKey, builtinSlug, account?.id) { mutableStateOf(false) }
    val direct =
        methods.singleOrNull()?.takeIf {
            it.canStartWithoutForm() && !reviewScopes && detail.data?.showGoogleWarning != true
        }
    val startingDirectly = direct != null && canSubmit && action == null && !started
    if (startingDirectly) {
        LaunchedWhenInteractive(direct.id, account?.id) {
            if (accessLost?.value != true) {
                started = true
                start(direct, emptyMap())
            }
        }
    }
    var helpProblem by
        remember(service, account?.id, method?.id, step, idle) {
            mutableStateOf<ConnectorProblem?>(null)
        }
    val usesFooterStatus = externalCodeSessionId == null && submitLabel != null
    return ConnectorSheetSpec(
        title = title,
        onDismiss = cancel,
        contentKey = contentKey ?: ((service ?: actionLabel) to account?.id),
        dismissible = canDismiss,
        secure = hasSecretField,
        actionStatusHeight = if (usesFooterStatus) okouFormFooterAllowance() else 0.dp,
        feedback =
            SettingsSheetFeedback(
                readFeedback,
                SettingsSheetFeedbackPlacement.OutsidePanel,
                manageTimeout = false,
            ),
        actions = {
            OkouFormFooter(
                statusLabels =
                    if (usesFooterStatus) connectorAuthorizationStatusLabels else emptyList(),
                modifier = Modifier.testTag("connector-authorization-actions"),
                status = {
                    val problem = action?.problem ?: helpProblem
                    if (usesFooterStatus && idle && problem != null) {
                        ConnectorAuthorizationFeedback(
                            problem,
                            Modifier.padding(top = OkouFormLayout.ActionGap),
                        )
                    }
                },
            ) {
                OkouFormActions(
                    cancelLabel = stringResource(UiR.string.settings_cancel),
                    confirmLabel = submitLabel?.let { stringResource(it) },
                    cancel = cancel,
                    confirm = {
                        when (step) {
                            is ConnectorAuthorization.Browser ->
                                if (browserOpened) model.checkAuthorization()
                                else continueInBrowser()
                            is ConnectorAuthorization.StravaNative ->
                                if (browserOpened) model.checkAuthorization()
                                else openStrava(step.attemptId)
                            is ConnectorAuthorization.GoogleNative -> Unit
                            is ConnectorAuthorization.Device -> continueInBrowser()
                            is ConnectorAuthorization.External ->
                                if (awaitingExternalReceipt) model.checkExternalAuthorization()
                                else model.completeExternal(code.text.toString())
                            is ConnectorAuthorization.GoogleNativeVerification,
                            is ConnectorAuthorization.DeviceVerification,
                            is ConnectorAuthorization.Receipt -> model.checkAuthorization()
                            null ->
                                if (method != null) {
                                    val values =
                                        options + fields.mapValues { it.value.text.toString() }
                                    start(method, values.filterValues { it.isNotBlank() })
                                }
                        }
                    },
                    confirmEnabled = canSubmit && !startingDirectly,
                    cancelEnabled = canDismiss,
                    confirmLayoutLabels =
                        when {
                            showMethodForm && (directSubmission || methodReceipt) ->
                                listOfNotNull(
                                    methodSubmitLabel?.let { stringResource(it) },
                                    stringResource(UiR.string.chat_project_checking),
                                    stringResource(R.string.connector_verify_authorization),
                                )
                            showMethodForm && method != null ->
                                listOfNotNull(
                                    methodSubmitLabel?.let { stringResource(it) },
                                    stringResource(UiR.string.okou_action_submitting),
                                )
                            externalCodeSessionId != null ->
                                listOf(
                                    stringResource(R.string.connector_submit_code),
                                    stringResource(UiR.string.chat_project_checking),
                                    stringResource(R.string.connector_verify_authorization),
                                )
                            deviceCode != null ->
                                listOf(
                                    stringResource(R.string.connector_continue_provider),
                                    stringResource(UiR.string.okou_action_submitting),
                                    stringResource(R.string.connector_waiting_authorization),
                                    stringResource(UiR.string.chat_project_checking),
                                    stringResource(R.string.connector_verify_authorization),
                                )
                            (step is ConnectorAuthorization.Browser ||
                                step is ConnectorAuthorization.StravaNative) && !browserOpened ->
                                listOf(
                                    stringResource(R.string.connector_open_provider),
                                    stringResource(UiR.string.okou_action_submitting),
                                )
                            step is ConnectorAuthorization.GoogleNative ->
                                listOf(
                                    stringResource(R.string.connector_waiting_authorization),
                                    stringResource(UiR.string.chat_project_checking),
                                    stringResource(R.string.connector_verify_authorization),
                                )
                            browserVerification ||
                                step is ConnectorAuthorization.Receipt ||
                                step is ConnectorAuthorization.GoogleNativeVerification ||
                                step is ConnectorAuthorization.DeviceVerification ->
                                listOf(
                                    stringResource(UiR.string.chat_project_checking),
                                    stringResource(R.string.connector_verify_authorization),
                                )
                            else -> emptyList()
                        },
                    confirmPending =
                        startingDirectly ||
                            !idle ||
                            waitingForDevice ||
                            step is ConnectorAuthorization.GoogleNative,
                    secondaryAction = {
                        if (browserVerification || browserReceipt)
                            OkouActionButton(
                                stringResource(R.string.connector_open_provider),
                                onClick =
                                    if (step is ConnectorAuthorization.StravaNative) {
                                        { openStrava(step.attemptId) }
                                    } else continueInBrowser,
                                treatment = OkouActionTreatment.Outline,
                                enabled = canContinue,
                            )
                    },
                )
            }
        },
    ) {
        ConnectorAuthorizationAccount(accountLabel)
        if (step == null && detail.data?.showGoogleWarning == true) {
            SettingsSheetDescription(stringResource(R.string.connector_google_warning))
        }
        if (step == null && reviewScopes) {
            ConnectorScopeReview(changes)
        }
        if (
            step is ConnectorAuthorization.Browser ||
                step is ConnectorAuthorization.StravaNative ||
                browserReceipt
        )
            SettingsSheetDescription(stringResource(R.string.connector_return_browser))
        if (deviceCode != null) {
            SettingsSheetDescription(stringResource(R.string.connector_device_code))
            SelectionContainer(Modifier.padding(horizontal = OkouListDefaults.RowEdge)) {
                Text(
                    deviceCode,
                    style =
                        MaterialTheme.typography.titleLarge.copy(fontFamily = OkouMonoFontFamily),
                )
            }
        }
        when (step.takeUnless { methodReceipt }) {
            null ->
                if (method == null) {
                    when {
                        accountUnavailable ->
                            ConnectorStatusBanner(R.string.connector_account_unavailable)
                        detail.failure != null || accountsFailed ->
                            ContentReadFeedback(R.string.connector_load_failed)
                        targetReady && detail.data != null ->
                            ConnectorStatusBanner(R.string.connector_unavailable)
                        else ->
                            ConnectorSkeleton(
                                stringResource(R.string.connector_loading),
                                rows = 1,
                                visible = rememberContentReadSkeleton(loadingStartedAt),
                            )
                    }
                } else {
                    if (methods.size > 1) {
                        ConnectorChoices(
                            methods.map { it.id to it.label },
                            selected = method.id,
                            enabled = canModify,
                        ) {
                            selectedId = it
                        }
                    }
                    ConnectorMethodFields(
                        method,
                        canModify,
                        fields,
                        options,
                        onChooseOption = { id, value -> chosenOptions[id] = value },
                        openGuide = { url ->
                            helpProblem =
                                if (openWebLink(context, url)) null
                                else ConnectorProblem.BrowserUnavailable
                        },
                    )
                }
            is ConnectorAuthorization.External,
            is ConnectorAuthorization.Receipt ->
                if (externalCodeSessionId != null) {
                    ConnectorExternalCodeForm(
                        code,
                        tooLong = codeLength > CONNECTOR_EXTERNAL_CODE_LIMIT,
                        editable =
                            step is ConnectorAuthorization.External &&
                                canContinue &&
                                !awaitingExternalReceipt,
                        problem = action?.problem.takeIf { idle },
                        openProvider = continueInBrowser,
                    )
                }
            is ConnectorAuthorization.Browser,
            is ConnectorAuthorization.StravaNative,
            is ConnectorAuthorization.GoogleNative,
            is ConnectorAuthorization.GoogleNativeVerification,
            is ConnectorAuthorization.Device,
            is ConnectorAuthorization.DeviceVerification -> Unit
        }
    }
}

private val connectorAuthorizationStatusLabels =
    listOf(
            ConnectorProblem.Failed,
            ConnectorProblem.Network,
            ConnectorProblem.ConnectorUnavailable,
            ConnectorProblem.BrowserUnavailable,
            ConnectorProblem.AuthorizationIncomplete,
            ConnectorProblem.DeviceAuthorizationDenied,
            ConnectorProblem.DeviceCodeExpired,
            ConnectorProblem.DeviceAuthorizationFailed,
            ConnectorProblem.AuthorizationUnconfirmed,
            ConnectorProblem.VerificationPending,
            ConnectorProblem.VerificationNetwork,
        )
        .map(::connectorActionProblemMessage)

@Composable
private fun ConnectorScopeReview(read: ConnectorRead<ConnectorScopeChanges>) {
    val changes = read.data
    if (changes == null) {
        SettingsSheetDescription(
            stringResource(
                if (read.failure == null) R.string.connector_loading_permissions
                else R.string.connector_permissions_failed,
            ),
        )
        return
    }
    if (changes.added.isNotEmpty()) {
        SettingsSheetDescription(stringResource(R.string.connector_scopes_added))
        SettingsSheetDescription(changes.added.joinToString("\n") { "+ $it" })
    }
    if (changes.removed.isNotEmpty()) {
        SettingsSheetDescription(stringResource(R.string.connector_scopes_removed))
        SettingsSheetDescription(changes.removed.joinToString("\n") { "− $it" })
    }
}

@Composable
internal fun ConnectorAuthorizationFeedback(
    problem: ConnectorProblem,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val color = if (problem.isError) colors.error else colors.onSurfaceVariant
    Text(
        stringResource(connectorActionProblemMessage(problem)),
        modifier.semantics { liveRegion = LiveRegionMode.Polite },
        color = color,
        style = connectorFeedbackType(),
    )
}

@Composable
private fun ConnectorExternalCodeForm(
    code: TextFieldState,
    tooLong: Boolean,
    editable: Boolean,
    problem: ConnectorProblem?,
    openProvider: () -> Unit,
) {
    val lengthError =
        stringResource(R.string.connector_external_code_too_long, CONNECTOR_EXTERNAL_CODE_LIMIT)
    val errorMessage =
        when {
            tooLong -> lengthError
            problem == ConnectorProblem.Failed ->
                stringResource(R.string.connector_external_code_failed)
            problem == ConnectorProblem.Network || problem == ConnectorProblem.BrowserUnavailable ->
                stringResource(connectorActionProblemMessage(problem))
            else -> null
        }
    SettingsSheetDescription(stringResource(R.string.connector_external_instructions))
    OkouActionButton(
        stringResource(R.string.connector_open_provider),
        openProvider,
        treatment = OkouActionTreatment.Outline,
        enabled = editable,
    )
    ConnectorInput(
        stringResource(R.string.connector_external_code),
        code,
        readOnly = !editable,
        secret = true,
        supportingText =
            errorMessage ?: problem?.let { stringResource(connectorActionProblemMessage(it)) },
        reserveSupportingSpace = true,
        supportingReferences = listOf(lengthError),
        isError = errorMessage != null,
    )
}

@Composable
private fun ConnectorMethodFields(
    method: ConnectorAuthMethod,
    enabled: Boolean,
    fields: Map<String, TextFieldState>,
    options: Map<String, String>,
    onChooseOption: (String, String) -> Unit,
    openGuide: (HttpUrl) -> Unit,
) {
    val manual = method.grantKind == ConnectorAuthGrantKind.Manual
    val hasFields = manual && method.manualFields.isNotEmpty()
    if (hasFields) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            for (field in method.manualFields) {
                key(field.id) {
                    val hint =
                        stringResource(
                            if (field.required) R.string.connector_field_required
                            else R.string.connector_field_optional,
                        )
                    val example = field.placeholder
                    val reveal = remember { BringIntoViewRequester() }
                    var focused by remember { mutableStateOf(false) }
                    if (focused) {
                        // The IME can leave the caret visible but clip the field at the pinned
                        // footer.
                        LaunchedEffect(currentSettingsSheetBodyHeight()) { reveal.bringIntoView() }
                    }
                    ConnectorInput(
                        field.label,
                        fields.getValue(field.id),
                        readOnly = !enabled,
                        modifier =
                            Modifier.bringIntoViewRequester(reveal).onFocusChanged {
                                focused = it.hasFocus
                            },
                        secret = field.inputType == ConnectorManualFieldInputType.Password,
                        placeholder =
                            if (example.isNullOrBlank()) hint
                            else stringResource(UiR.string.okou_metadata, hint, example),
                    )
                }
            }
        }
    }
    val description = method.description
    if (!description.isNullOrBlank()) {
        key(method.id) { ConnectorSetupInstructions(description, hasFields, openGuide) }
    }
    when (method.grantKind) {
        ConnectorAuthGrantKind.Manual -> Unit
        ConnectorAuthGrantKind.None ->
            SettingsSheetDescription(stringResource(R.string.connector_authorize_no_auth))
        else -> {
            SettingsSheetDescription(stringResource(R.string.connector_authorize_browser))
            for (option in method.startOptions) {
                SettingsSection(option.label) {
                    ConnectorChoices(
                        option.options.map { it.value to it.label },
                        selected = options[option.id],
                        enabled = enabled,
                    ) {
                        onChooseOption(option.id, it)
                    }
                }
            }
        }
    }
}

/** One choice of several, as iOS lists it: a card of rows, the chosen one with a checkmark. */
@Composable
private fun ConnectorChoices(
    choices: List<Pair<String, String>>,
    selected: String?,
    enabled: Boolean,
    choose: (String) -> Unit,
) {
    Column(Modifier.selectableGroup()) {
        SettingsGroup {
            choices.forEachIndexed { index, (value, label) ->
                if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                OkouCheckRow(
                    label,
                    selected = value == selected,
                    onClick = { choose(value) },
                    enabled = enabled,
                )
            }
        }
    }
}

@Composable
internal fun ConnectorAuthorizationAccount(label: String?) {
    if (label != null) SettingsSheetDescription(label)
}

@Composable
internal fun ConnectorInput(
    label: String,
    state: TextFieldState,
    readOnly: Boolean,
    modifier: Modifier = Modifier,
    secret: Boolean = false,
    placeholder: String? = null,
    supportingText: String? = null,
    reserveSupportingSpace: Boolean = false,
    supportingReferences: List<String> = emptyList(),
    isError: Boolean = false,
    testTag: String = "connector-input",
) {
    val placeholderContent: (@Composable () -> Unit)? = placeholder?.let {
        { Text(it, style = connectorBodyType()) }
    }
    val field = modifier.testTag(testTag)
    if (secret) {
        OkouOutlinedSecureTextField(
            state = state,
            label = label,
            modifier = field,
            placeholder = placeholderContent,
            supportingText = supportingText,
            reserveSupportingSpace = reserveSupportingSpace,
            supportingReferences = supportingReferences,
            isError = isError,
            inputTransformation = InputTransformation { if (readOnly) revertAllChanges() },
            textObfuscationMode = TextObfuscationMode.Hidden,
        )
    } else {
        OkouOutlinedTextField(
            state = state,
            label = label,
            modifier = field,
            readOnly = readOnly,
            placeholder = placeholderContent,
            supportingText = supportingText,
            reserveSupportingSpace = reserveSupportingSpace,
            supportingReferences = supportingReferences,
            isError = isError,
        )
    }
}

/** Provider UI shared with inline approvals that already collected the account decision. */
@Composable
internal fun ConnectorOAuthLaunch(
    model: ConnectorModel,
    action: ConnectorAction?,
    step: ConnectorAuthorization? = action?.authorization,
    accessLost: State<Boolean>? = null,
) {
    val context = LocalContext.current
    val googleNativeAuthorizer = LocalGoogleNativeAuthorizer.current
    val browserOpened = action?.browserOpened == true
    val canContinue = action?.busy != true && action?.reconciling != true
    val continueInBrowser = { model.openBrowser { openWebLink(context, it) } }
    val currentGoogleStep by
        rememberUpdatedState(action?.authorization as? ConnectorAuthorization.GoogleNative)
    // A provider can return between revocation and the next frame.
    fun canLaunch() = accessLost?.value != true
    fun finishGoogle(attemptId: String, outcome: GoogleNativeAuthOutcome) {
        when {
            outcome is GoogleNativeAuthOutcome.Authorized ->
                model.completeGoogleNativeAuthorization(attemptId, outcome.serverAuthCode)
            outcome == GoogleNativeAuthOutcome.Cancelled || !canLaunch() ->
                model.cancelGoogleNativeAuthorization(attemptId)
            else -> model.fallbackNativeToBrowser(attemptId)
        }
    }
    val googleNativeLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            result ->
            val activeStep = currentGoogleStep ?: return@rememberLauncherForActivityResult
            finishGoogle(
                activeStep.attemptId,
                googleNativeAuthorizer.parseResolutionResult(
                    context,
                    result.resultCode,
                    result.data,
                ),
            )
        }
    if (step is ConnectorAuthorization.Browser) {
        LaunchedWhenInteractive(step, canContinue, browserOpened, action?.problem) {
            if (canContinue && !browserOpened && action?.problem == null && canLaunch())
                continueInBrowser()
        }
    }
    if (step is ConnectorAuthorization.GoogleNative) {
        LaunchedWhenInteractive(step.attemptId, canContinue) {
            if (
                canContinue &&
                    canLaunch() &&
                    action?.problem == null &&
                    model.beginGoogleNativeAuthorization(step.attemptId)
            ) {
                val outcome =
                    try {
                        googleNativeAuthorizer.authorize(context, step)
                    } catch (error: CancellationException) {
                        model.resetGoogleNativeLaunch(step.attemptId)
                        throw error
                    }
                if (outcome is GoogleNativeAuthOutcome.NeedsResolution && canLaunch()) {
                    try {
                        googleNativeLauncher.launch(
                            IntentSenderRequest.Builder(outcome.intentSender).build(),
                        )
                    } catch (_: IntentSender.SendIntentException) {
                        model.fallbackNativeToBrowser(step.attemptId)
                    } catch (_: ActivityNotFoundException) {
                        model.fallbackNativeToBrowser(step.attemptId)
                    } catch (_: SecurityException) {
                        model.fallbackNativeToBrowser(step.attemptId)
                    }
                } else {
                    finishGoogle(step.attemptId, outcome)
                }
            }
        }
    }
}
