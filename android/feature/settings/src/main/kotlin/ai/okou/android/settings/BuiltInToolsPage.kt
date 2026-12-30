package ai.okou.android.settings

import ai.okou.android.ContentReadProgress
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsChoiceSheet
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsPickerRow
import ai.okou.android.SettingsSection
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.api.generated.settings.ImageToolOption
import ai.okou.android.api.generated.settings.imageToolOptions
import ai.okou.android.api.generated.settings.publicImageToolOptions
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.feature.settings.R
import ai.okou.android.rememberContentPresentationSkeleton
import ai.okou.android.rememberDestinationActivated
import ai.okou.android.rememberDestinationResumed
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun ColumnScope.BuiltInToolsPage(
    workspace: String,
    model: BuiltInToolsSettings?,
    snackbar: SnackbarHostState,
    actionsEnabled: Boolean = true,
    startupReadFailed: Boolean = false,
    qwenImage35: Boolean = false,
    onFeedbackInOverlay: (Boolean) -> Unit,
) {
    val modelState = model?.state?.collectAsStateWithLifecycle()
    val state = modelState?.value ?: remember { BuiltInToolsState() }
    val activated = rememberDestinationActivated(model)
    val active = rememberDestinationResumed()
    if (activated) {
        DisposableEffect(model) { onDispose { model?.hidePage() } }
        DisposableEffect(model, active) {
            if (active) model?.show(foreground = true) else model?.setForeground(false)
            onDispose { model?.setForeground(false) }
        }
    }
    SettingsDetailStatus(stringResource(R.string.settings_tool_scope, workspace))
    // iOS: a switch's explanation is the note under its card, not a line inside the row.
    SettingsSection(
        stringResource(R.string.settings_common_tools),
        footer =
            stringResource(R.string.settings_tool_web_search_detail) +
                "\n" +
                stringResource(R.string.settings_tool_image_generation_detail),
    ) {
        SettingsGroup {
            ToolSwitch(
                webSearchTool,
                stringResource(R.string.settings_tool_web_search),
                UiR.drawable.okou_ic_search,
                state,
                model,
                actionsEnabled,
            )
            SettingsDivider()
            val generationFocus = remember { FocusRequester() }
            ToolSwitch(
                imageGenerationTool,
                stringResource(R.string.settings_tool_image_generation),
                R.drawable.okou_ic_add_photo_alternate,
                state,
                model,
                actionsEnabled,
                modifier = Modifier.focusRequester(generationFocus),
            )
            SettingsDivider()
            ImageModelPicker(
                state,
                model,
                snackbar,
                onFeedbackInOverlay,
                actionsEnabled,
                generationFocus,
                qwenImage35,
            )
        }
        if (state.enabled(imageGenerationTool) == true) {
            if (state.imageUnavailable) {
                SettingsDetailStatus(stringResource(R.string.settings_tools_unavailable))
            } else if (state.imagePlanUnavailable) {
                SettingsDetailStatus(
                    stringResource(R.string.settings_tool_image_plan_unavailable),
                )
            }
        }
    }
    SettingsSection(stringResource(R.string.settings_data_tools)) {
        val families = state.catalog.value
        val locale = LocalConfiguration.current.locales[0].toLanguageTag()
        if (families == null) {
            if (startupReadFailed || state.catalog.initialFailure) SettingsReadError()
            else if (
                rememberContentPresentationSkeleton(
                    state.catalog.initialReadStartedAt,
                    preparing = model == null,
                )
            ) {
                val label = stringResource(R.string.settings_data_tools)
                Box(Modifier.semantics { contentDescription = label }) {
                    SettingsSwitchGroupPlaceholder(leading = true)
                }
            }
        } else {
            Box(Modifier.fillMaxWidth()) {
                if (families.isNotEmpty())
                    SettingsGroup {
                        families.forEachIndexed { index, family ->
                            key(family.id) {
                                if (index > 0) SettingsDivider()
                                ToolSwitch(
                                    family.id,
                                    family.title[locale] ?: family.title["en-US"] ?: family.id,
                                    familyIcon(family.id),
                                    state,
                                    model,
                                    actionsEnabled,
                                    supportingText =
                                        family.description[locale] ?: family.description["en-US"],
                                )
                            }
                        }
                    }
                // An empty confirmed catalog has no rows to give this overlay height.
                ContentReadProgress(
                    R.string.settings_data_tools,
                    visible = state.catalog.refreshing,
                    modifier =
                        Modifier.matchParentSize()
                            .wrapContentHeight(Alignment.Top, unbounded = true),
                )
            }
        }
    }
    if ((startupReadFailed || state.preferencesUnavailable) && state.disabled == null)
        SettingsDetailStatus(stringResource(R.string.settings_tools_unavailable))
}

private fun familyIcon(id: String): Int =
    when (id) {
        "web-extraction" -> UiR.drawable.okou_ic_description
        "company-contacts" -> R.drawable.okou_ic_contacts
        "website-traffic" -> UiR.drawable.okou_ic_monitoring
        "keywords-rankings" -> R.drawable.okou_ic_format_list_numbered
        "ad-creatives" -> R.drawable.okou_ic_campaign
        "creators-partners" -> R.drawable.okou_ic_handshake
        "social" -> UiR.drawable.okou_ic_share
        "product-research" -> R.drawable.okou_ic_shopping_bag
        "finance" -> UiR.drawable.okou_ic_bar_chart
        "places-weather" -> R.drawable.okou_ic_location_on
        else -> R.drawable.okou_ic_build
    }

@Composable
private fun ToolSwitch(
    id: String,
    title: String,
    icon: Int,
    state: BuiltInToolsState,
    model: BuiltInToolsSettings?,
    actionsEnabled: Boolean,
    modifier: Modifier = Modifier,
    supportingText: String? = null,
) {
    SettingsSwitchRow(
        title,
        leading = { SettingsIcon(icon) },
        checked = state.enabled(id),
        modifier = modifier,
        supportingText = supportingText,
        onCheckedChange =
            if (actionsEnabled && state.enabled(id) != null) ({ model?.toggle(id, it) }) else null,
    )
}

private fun ImageToolOption.forQwenRollout(enabled: Boolean): ImageToolOption {
    val previous = "alibaba/qwen-image-3/text-to-image"
    val replacement = "alibaba/qwen-image-3.5"
    if (id != previous && id != replacement) return this
    val target = if (enabled) replacement else previous
    return imageToolOptions.single { it.id == target }
}

@Composable
private fun ImageModelPicker(
    state: BuiltInToolsState,
    model: BuiltInToolsSettings?,
    snackbar: SnackbarHostState,
    onFeedbackInOverlay: (Boolean) -> Unit,
    actionsEnabled: Boolean,
    generationFocus: FocusRequester,
    qwenImage35: Boolean,
) {
    val title = stringResource(R.string.settings_tool_image_model)
    val imageEnabled = state.enabled(imageGenerationTool) == true
    val selectedModel = if (imageEnabled) state.displayedImage else state.confirmedImage
    val selected =
        imageToolOptions.firstOrNull { it.id == selectedModel }?.forQwenRollout(qwenImage35)
    val value = selected?.title ?: selectedModel
    val enabled = actionsEnabled && selectedModel != null && imageEnabled
    SettingsPickerRow(
        title,
        value = value,
        leading = { SettingsIcon(UiR.drawable.okou_ic_memory) },
        enabled = enabled,
        fallbackFocus = generationFocus,
        // Title and model name are both long; side by side they wrap in every language.
        valueBelowTitle = true,
    ) { dismiss ->
        val routeFeedback by rememberUpdatedState(onFeedbackInOverlay)
        DisposableEffect(Unit) {
            routeFeedback(true)
            onDispose { routeFeedback(false) }
        }
        // Keep an older saved model available until its replacement is confirmed.
        val legacy = imageToolOptions.firstOrNull {
            it.showWhenSaved &&
                it !in publicImageToolOptions &&
                (it.id == selectedModel ||
                    (it.id == state.confirmedImage && state.canChooseImage(it)))
        }
        val catalog = publicImageToolOptions.map { it.forQwenRollout(qwenImage35) }
        val options = if (legacy == null) catalog else catalog + legacy
        SettingsChoiceSheet(
            title,
            dismiss,
            options,
            options.indexOf(selected?.takeIf(state::canChooseImage)),
            { it.id },
            snackbar = snackbar,
            dividerInset = OkouListDefaults.DividerInsetWithLeading,
        ) { option, position ->
            val canChoose = state.canChooseImage(option)
            val rowModifier =
                if (canChoose) position
                else {
                    val paidPlan = stringResource(R.string.settings_tool_paid_plan_required)
                    position.semantics { stateDescription = paidPlan }
                }
            SettingsChoiceRow(
                option.title,
                selected = option.id == selected?.id,
                enabled = canChoose,
                onClick = {
                    dismiss()
                    model?.chooseImage(option.id)
                },
                modifier = rowModifier,
                leading = option.vendor?.let { { SettingsIcon(imageToolVendorIcon(it)) } },
                trailing = { foreground ->
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            option.price,
                            color = foreground,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        if (!canChoose) {
                            Text(
                                stringResource(R.string.settings_tool_pro),
                                modifier = Modifier.clearAndSetSemantics {},
                                color = foreground,
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                },
            )
        }
    }
}
