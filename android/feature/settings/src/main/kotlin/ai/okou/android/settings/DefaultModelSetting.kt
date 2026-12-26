package ai.okou.android.settings

import ai.okou.android.LaunchedWhenInteractive
import ai.okou.android.OkouHaptic
import ai.okou.android.OkouSkeletonBlock
import ai.okou.android.SettingsChoiceFocus
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheet
import ai.okou.android.SettingsSheetFeedback
import ai.okou.android.SettingsSheetFeedbackPlacement
import ai.okou.android.SettingsTrigger
import ai.okou.android.chat.isAutoDefaultModel
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouCheckRow
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.listsandrows.OkouSectionHeader
import ai.okou.android.designsystem.components.listsandrows.OkouSectionNote
import ai.okou.android.designsystem.components.listsandrows.OkouValueRow
import ai.okou.android.designsystem.components.selectionandinput.OkouValuePicker
import ai.okou.android.designsystem.foundations.OkouIconSize
import ai.okou.android.designsystem.foundations.OkouRadius
import ai.okou.android.designsystem.foundations.OkouSpace
import ai.okou.android.feature.settings.R
import ai.okou.android.okouAnimateContentSize
import ai.okou.android.rememberContentReadSkeleton
import ai.okou.android.rememberOkouHaptics
import ai.okou.android.restoreFocusIfKeyboard
import ai.okou.android.state.rememberSavedEnum
import ai.okou.android.state.rememberSavedKey
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Icon
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.key
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.NumberFormat
import kotlin.time.TimeMark

@Composable
fun DefaultModelSetting(
    model: DefaultModelSettings?,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    fallbackFocus: FocusRequester? = null,
) {
    // The row leaves once the read says there is nothing to choose: the rows below glide up.
    Column(Modifier.okouAnimateContentSize()) {
        DefaultModelContent(model, snackbar, onFeedbackInOverlay, fallbackFocus)
    }
}

@Composable
private fun DefaultModelContent(
    model: DefaultModelSettings?,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    fallbackFocus: FocusRequester?,
) {
    val title = stringResource(R.string.settings_default_model)
    val auto = stringResource(R.string.settings_auto_model)
    if (model == null) {
        DefaultModelUnavailableRow(title, value = null)
        return
    }
    val state by model.state.collectAsStateWithLifecycle()
    val options = state.options
    val record = state.record
    if (options == null || record == null) {
        val status =
            when {
                state.catalogUnavailable -> stringResource(UiR.string.chat_list_first_load_failed)
                else -> null
            }
        val value =
            record
                ?.takeIf { state.confirmedSelectionKnown }
                ?.let {
                    if (isAutoDefaultModel(it.confirmed.selectedModel)) auto
                    else it.confirmedLabel ?: it.confirmed.selectedModel
                }
        DefaultModelUnavailableRow(title, value, status)
        return
    }
    val selectedId = state.selectedModel
    val usingAuto = isAutoDefaultModel(selectedId)
    val confirmedAuto = isAutoDefaultModel(record.confirmed.selectedModel)
    val value =
        if (usingAuto) auto
        else
            state.selected?.label
                ?: record.confirmedLabel?.takeIf { record.confirmed.selectedModel == selectedId }
                ?: selectedId
    SettingsTrigger(
        visible = !usingAuto || !confirmedAuto || options.choices.any { it.canSelect },
        fallbackFocus = fallbackFocus,
        keepOpenWhenHidden = true,
        content = { dismiss ->
            DefaultModelSheet(title, state, model, snackbar, onFeedbackInOverlay, dismiss)
        },
    ) { modifier, open ->
        SettingsRow(
            title,
            leading = { SettingsIcon(UiR.drawable.okou_ic_memory) },
            modifier = modifier,
            value = value,
            onClick = open,
        )
        SettingsDivider()
    }
}

@Composable
private fun DefaultModelUnavailableRow(title: String, value: String?, status: String? = null) {
    val placeholder: @Composable () -> Unit = {
        OkouSkeletonBlock(Modifier.width(64.dp).height(12.dp), cornerRadius = OkouRadius.inline)
    }
    SettingsRow(
        title,
        leading = { SettingsIcon(UiR.drawable.okou_ic_memory) },
        modifier =
            if (status == null) Modifier
            else Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        value = value ?: "".takeIf { status == null },
        valueLeading = placeholder.takeIf { value == null && status == null },
        supportingText = status,
        enabled = false,
    )
    SettingsDivider()
}

@Composable
private fun DefaultModelSheet(
    title: String,
    state: DefaultModelState,
    model: DefaultModelSettings,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    dismiss: () -> Unit,
) {
    val routeFeedback by rememberUpdatedState(onFeedbackInOverlay)
    DisposableEffect(Unit) {
        routeFeedback(true)
        onDispose { routeFeedback(false) }
    }
    ModelPickerSheet(
        title = title,
        choices = state.options?.choices,
        selectedId = state.selected?.id ?: state.selectedModel.takeUnless(::isAutoDefaultModel),
        effort = state.effort,
        fast = state.fast,
        select = model::select,
        selectEffort = model::effort,
        selectFast = model::fast,
        dismiss = dismiss,
        snackbar = snackbar,
        catalogReadStartedAt = state.catalogReadStartedAt,
    )
}

/** The two pages of iOS's model sheet: the settings form, and the list its Model row opens. */
enum class ModelPickerPage {
    Settings,
    Models,
}

enum class ModelSpeed {
    Standard,
    Fast,
    Ultrafast,
}

private val SelectableModelSpeeds = listOf(ModelSpeed.Standard, ModelSpeed.Fast)

@Composable
fun ModelPickerSheet(
    title: String,
    choices: List<DefaultModelChoice>?,
    selectedId: String?,
    effort: ModelEffort?,
    fast: Boolean,
    select: (String?) -> Unit,
    selectEffort: (ModelEffort) -> Unit,
    selectFast: (Boolean) -> Unit,
    dismiss: () -> Unit,
    catalogUnavailable: Boolean = false,
    catalogReadStartedAt: TimeMark? = null,
    snackbar: SnackbarHostState? = null,
) {
    val focusedModel = rememberSavedKey()
    val backFocus = remember { FocusRequester() }
    var page by rememberSavedEnum(ModelPickerPage.Settings)
    SettingsSheet(
        page = page,
        pageDepth = { it.ordinal },
        title =
            if (page == ModelPickerPage.Models) stringResource(R.string.settings_model_list)
            else title,
        onDismiss = dismiss,
        modifier = Modifier.testTag("model-picker"),
        animateSize = true,
        fullScreenInShortWindow = true,
        showBack = true,
        onBack = { page = ModelPickerPage.Settings }.takeIf { page == ModelPickerPage.Models },
        backFocus = backFocus,
        // The form can be a single row, too short to hold a notice of its own.
        feedback =
            snackbar?.let {
                SettingsSheetFeedback(
                    it,
                    SettingsSheetFeedbackPlacement.OutsidePanel,
                    manageTimeout = false,
                )
            },
    ) { shown ->
        ModelPickerContent(
            page = shown,
            openPage = { page = it },
            choices = choices,
            selectedId = selectedId,
            effort = effort,
            speed = if (fast) ModelSpeed.Fast else ModelSpeed.Standard,
            select = select,
            selectEffort = selectEffort,
            selectFast = selectFast,
            focusedModel = focusedModel,
            backFocus = backFocus,
            catalogUnavailable = catalogUnavailable,
            catalogReadStartedAt = catalogReadStartedAt,
        )
    }
}

/**
 * iOS `ChatModelPickerView`. The form shows the model, its thinking effort and its speed as value
 * rows, so several companies' models never crowd it; picking a model returns to the form. A choice
 * is saved as soon as it is made, so the sheet needs no Done.
 */
@Composable
fun ModelPickerContent(
    page: ModelPickerPage,
    openPage: (ModelPickerPage) -> Unit,
    choices: List<DefaultModelChoice>?,
    selectedId: String?,
    effort: ModelEffort?,
    speed: ModelSpeed,
    select: (String?) -> Unit,
    selectEffort: (ModelEffort) -> Unit,
    selectFast: (Boolean) -> Unit,
    focusedModel: MutableState<String?>,
    backFocus: FocusRequester,
    selectionKnown: Boolean = true,
    catalogUnavailable: Boolean = false,
    catalogReadStartedAt: TimeMark? = null,
) {
    val haptics = rememberOkouHaptics()
    if (catalogUnavailable)
        OkouSectionNote(
            stringResource(UiR.string.chat_list_first_load_failed),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
    if (choices == null) {
        if (!catalogUnavailable)
            SettingsPlaceholder(
                visible = rememberContentReadSkeleton(catalogReadStartedAt),
            )
        return
    }
    when (page) {
        ModelPickerPage.Settings ->
            ModelForm(
                choices.firstOrNull { it.id == selectedId },
                selectedId,
                effort,
                speed,
                selectionKnown,
                openModels = { openPage(ModelPickerPage.Models) },
                selectEffort = {
                    haptics(OkouHaptic.Selection)
                    selectEffort(it)
                },
                selectFast = {
                    haptics(OkouHaptic.Selection)
                    selectFast(it)
                },
                backFocus = backFocus,
            )
        ModelPickerPage.Models ->
            ModelList(choices, selectedId, selectionKnown, focusedModel) { id ->
                // A pointer activation can select a row without a keyboard focus event.
                focusedModel.value = id.orEmpty()
                haptics(OkouHaptic.Selection)
                select(id)
                openPage(ModelPickerPage.Settings)
            }
    }
}

@Composable
private fun ModelForm(
    selected: DefaultModelChoice?,
    selectedId: String?,
    effort: ModelEffort?,
    speed: ModelSpeed,
    selectionKnown: Boolean,
    openModels: () -> Unit,
    selectEffort: (ModelEffort) -> Unit,
    selectFast: (Boolean) -> Unit,
    backFocus: FocusRequester,
) {
    val model = selected?.takeIf { it.canSelect }
    val efforts = model?.efforts.orEmpty()
    val fastMultiplier = model?.fastMultiplier
    val modelFocus = remember { FocusRequester() }
    var effortFocused by remember { mutableStateOf(false) }
    var speedFocused by remember { mutableStateOf(false) }
    // With a hardware keyboard the form opens on its first row, and a pick comes back to it.
    val inputMode = LocalInputModeManager.current
    var placed by remember { mutableStateOf(false) }
    LaunchedWhenInteractive(placed) {
        if (placed) modelFocus.restoreFocusIfKeyboard(inputMode)
    }
    // Capture focus before Compose detaches a hidden control.
    val restoreFocus =
        remember(efforts.isEmpty(), fastMultiplier == null) {
            efforts.isEmpty() && effortFocused || fastMultiplier == null && speedFocused
        }
    LaunchedWhenInteractive(restoreFocus) {
        if (restoreFocus) {
            effortFocused = false
            speedFocused = false
            if (!modelFocus.restoreFocusIfKeyboard(inputMode)) {
                backFocus.restoreFocusIfKeyboard(inputMode)
            }
        }
    }
    SettingsGroup {
        OkouValueRow(
            stringResource(R.string.settings_model_row),
            value =
                when {
                    !selectionKnown -> null
                    selectedId == null -> stringResource(R.string.settings_auto_model)
                    else -> selected?.label ?: selectedId
                },
            modifier =
                Modifier.focusRequester(modelFocus)
                    .onGloballyPositioned { placed = true }
                    .testTag("chat-model-list"),
            detail =
                when {
                    selected == null -> null
                    !selected.canSelect -> stringResource(R.string.settings_model_plan_restricted)
                    selected.reconnectRequired ->
                        stringResource(UiR.string.settings_account_reconnect)
                    else -> null
                },
            onClick = openModels,
        )
        if (model != null && efforts.isNotEmpty()) {
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            OkouValuePicker(
                label = stringResource(R.string.settings_model_effort),
                options = efforts,
                selected = effort.takeIf { it in efforts } ?: model.defaultEffort ?: efforts[0],
                optionLabel = { stringResource(it.title) },
                onSelect = selectEffort,
                modifier =
                    Modifier.onFocusChanged { effortFocused = it.isFocused }
                        .testTag("chat-model-effort"),
                contentPadding = OkouListDefaults.RowContentPadding,
            )
        }
        if (fastMultiplier != null) {
            SettingsDivider(startInset = OkouListDefaults.DividerInset)
            OkouValuePicker(
                label = stringResource(R.string.settings_model_speed),
                options = SelectableModelSpeeds,
                selected = speed,
                optionLabel = { stringResource(it.title) },
                onSelect = { selectFast(it == ModelSpeed.Fast) },
                modifier =
                    Modifier.onFocusChanged { speedFocused = it.isFocused }
                        .testTag("chat-model-speed"),
                contentPadding = OkouListDefaults.RowContentPadding,
            )
        }
    }
    if (fastMultiplier != null) {
        val usage = fastMultiplier.toBigDecimal()
        val value =
            NumberFormat.getNumberInstance(LocalLocale.current.platformLocale)
                .apply { maximumFractionDigits = usage.scale().coerceAtLeast(0) }
                .format(usage)
        OkouSectionNote(stringResource(R.string.settings_model_fast_usage, value))
    }
}

/** Okou's own models first and without a header, then each company's under its mark. */
@Composable
private fun ModelList(
    choices: List<DefaultModelChoice>,
    selectedId: String?,
    selectionKnown: Boolean,
    focusedModel: MutableState<String?>,
    pick: (String?) -> Unit,
) {
    SettingsChoiceFocus(
        focusedModel,
        initialKey = choices.firstOrNull { it.id == selectedId && it.canSelect }?.id.orEmpty(),
        isAvailable = { id -> id.isEmpty() || choices.any { it.id == id && it.canSelect } },
        revealOnOpen = true,
    ) { optionFocus ->
        Column(Modifier.selectableGroup()) {
            for (provider in ModelProvider.entries) {
                val models = choices.filter { it.provider == provider }
                val builtIn = provider == ModelProvider.BUILT_IN
                if (!builtIn && models.isEmpty()) continue
                key(provider) {
                    if (!builtIn)
                        OkouSectionHeader(
                            stringResource(provider.sectionTitle),
                            Modifier.padding(
                                top = OkouSpace.xl,
                                bottom = OkouListDefaults.HeaderSpacing,
                            ),
                            leading = {
                                Icon(
                                    painterResource(modelProviderIcon(provider)),
                                    contentDescription = null,
                                    modifier = Modifier.size(OkouIconSize.inline),
                                )
                            },
                        )
                    SettingsGroup {
                        if (builtIn)
                            OkouCheckRow(
                                stringResource(R.string.settings_auto_model),
                                selected = selectionKnown && selectedId == null,
                                onClick = { pick(null) },
                                modifier = optionFocus(""),
                                detail = stringResource(R.string.settings_auto_model_detail),
                            )
                        models.forEachIndexed { index, choice ->
                            key(choice.id) {
                                if (builtIn || index > 0)
                                    SettingsDivider(startInset = OkouListDefaults.DividerInset)
                                OkouCheckRow(
                                    choice.label,
                                    selected = choice.id == selectedId,
                                    onClick = { pick(choice.id) },
                                    modifier = optionFocus(choice.id),
                                    detail =
                                        when {
                                            !choice.canSelect ->
                                                stringResource(
                                                    R.string.settings_model_plan_restricted,
                                                )
                                            choice.reconnectRequired ->
                                                stringResource(
                                                    UiR.string.settings_account_reconnect,
                                                )
                                            else -> null
                                        },
                                    enabled = choice.canSelect,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private val ModelProvider.sectionTitle: Int
    get() =
        when (this) {
            ModelProvider.BUILT_IN -> R.string.settings_auto_model
            ModelProvider.CODEX -> R.string.settings_model_provider_codex
            ModelProvider.CLAUDE -> R.string.settings_model_provider_claude
            ModelProvider.ANTIGRAVITY -> R.string.settings_account_provider_google_ai
        }

private val ModelEffort.title: Int
    get() =
        when (this) {
            ModelEffort.LOW -> R.string.settings_model_effort_low
            ModelEffort.MEDIUM -> R.string.settings_model_effort_medium
            ModelEffort.HIGH -> R.string.settings_model_effort_high
            ModelEffort.XHIGH,
            ModelEffort.EXTRA -> R.string.settings_model_effort_extra
            ModelEffort.MAX -> R.string.settings_model_effort_max
            ModelEffort.ULTRA,
            ModelEffort.ULTRACODE -> R.string.settings_model_effort_ultra
        }

private val ModelSpeed.title: Int
    get() =
        when (this) {
            ModelSpeed.Standard -> R.string.settings_model_speed_standard
            ModelSpeed.Fast -> R.string.settings_model_speed_fast
            ModelSpeed.Ultrafast -> R.string.settings_model_speed_ultrafast
        }
