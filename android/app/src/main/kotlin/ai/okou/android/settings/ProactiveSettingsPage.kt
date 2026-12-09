package ai.okou.android.settings

import ai.okou.android.LocalWorkspacePaneInteractive
import ai.okou.android.R
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsRow
import ai.okou.android.SettingsSheetDescription
import ai.okou.android.SettingsSwitchRow
import ai.okou.android.SettingsTrigger
import ai.okou.android.chat.ChatSkeletonBlock
import ai.okou.android.preferences.MemberPreferencesModel
import ai.okou.android.preferences.TimezonePicker
import ai.okou.android.preferences.TimezoneScheduleFeedback
import ai.okou.android.rememberContentPresentationSkeleton
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map

private data class SourceRow(
    val setting: ProactiveSetting,
    @DrawableRes val icon: Int,
    @StringRes val title: Int,
    @StringRes val description: Int,
)

private val forYouSourceRows =
    listOf(
        SourceRow(
            ProactiveSetting.WhatsNew,
            R.drawable.ic_newspaper,
            R.string.settings_whats_new,
            R.string.settings_whats_new_detail,
        ),
        SourceRow(
            ProactiveSetting.Offers,
            R.drawable.ic_sell,
            R.string.settings_offers,
            R.string.settings_offers_detail,
        ),
        SourceRow(
            ProactiveSetting.SystemUpdates,
            R.drawable.ic_notifications,
            R.string.settings_system_updates,
            R.string.settings_system_updates_detail,
        ),
    )

@Composable
internal fun ProactiveSettingsPage(
    workspace: String,
    model: ProactiveSettingsModel?,
    preferences: MemberPreferencesModel?,
    actionsEnabled: Boolean = true,
    startupReadFailed: Boolean = false,
) {
    if (LocalWorkspacePaneInteractive.current) {
        LifecycleResumeEffect(model) {
            model?.show()
            onPauseOrDispose { model?.hidePage() }
        }
        LaunchedEffect(preferences, model) {
            val preferences = preferences ?: return@LaunchedEffect
            preferences.uiState
                .map { it.timezoneConfirmation }
                .distinctUntilChanged()
                .drop(1)
                .collect { model?.refresh() }
        }
    }

    val pending = remember { ProactiveSettingState() }
    val morningRead = model?.morningBrief?.state?.collectAsStateWithLifecycle()?.value ?: pending
    val suggestionsRead = model?.suggestions?.state?.collectAsStateWithLifecycle()?.value ?: pending
    val morning = if (startupReadFailed) morningRead.copy(readFailed = true) else morningRead
    val suggestions =
        if (startupReadFailed) suggestionsRead.copy(readFailed = true) else suggestionsRead
    val morningNeedsTimezone = morning.confirmed?.needsTimezone == true
    val needsTimezone = morningNeedsTimezone || suggestions.confirmed?.needsTimezone == true
    val relatedFocus = remember { FocusRequester() }
    var timezoneSetting by remember { mutableStateOf(ProactiveSetting.MorningBrief) }
    // Keep the last related row as the settings refresh and the timezone entry disappears.
    SideEffect {
        if (needsTimezone) {
            timezoneSetting =
                if (morningNeedsTimezone) ProactiveSetting.MorningBrief
                else ProactiveSetting.Suggestions
        }
    }
    val showSuggestions =
        !suggestions.hidden && (suggestions.confirmed != null || suggestions.loading)
    val morningFocusable = actionsEnabled && morning.canChoose && !morningNeedsTimezone
    val suggestionsFocusable = actionsEnabled && showSuggestions && suggestions.canChoose
    val focusTarget =
        when {
            timezoneSetting == ProactiveSetting.Suggestions && suggestionsFocusable ->
                ProactiveSetting.Suggestions
            morningFocusable -> ProactiveSetting.MorningBrief
            suggestionsFocusable -> ProactiveSetting.Suggestions
            else -> null
        }
    fun focusFor(setting: ProactiveSetting) =
        if (focusTarget == setting) Modifier.focusRequester(relatedFocus) else Modifier
    val current = preferences?.uiState?.collectAsStateWithLifecycle()?.value
    val canSelect = actionsEnabled && needsTimezone && current?.pending?.timezoneToWrite == null
    val select: (String) -> Unit = { preferences?.selectTimezone(it, missingOnServer = true) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        ProactiveDetail(stringResource(R.string.settings_proactive_scope, workspace))
        SettingsGroup {
            if (morning.loading)
                ProactiveSettingPlaceholder(
                    rememberContentPresentationSkeleton(
                        morning.initialReadStartedAt,
                        preparing = model == null,
                    ),
                )
            else
                MorningBriefRow(
                    morning,
                    model?.morningBrief?.takeIf { actionsEnabled }?.let { it::choose },
                    focusFor(ProactiveSetting.MorningBrief),
                )
            if (showSuggestions) {
                HorizontalDivider()
                if (suggestions.loading)
                    ProactiveSettingPlaceholder(
                        rememberContentPresentationSkeleton(
                            suggestions.initialReadStartedAt,
                            preparing = model == null,
                        ),
                    )
                else {
                    SuggestionsRow(
                        suggestions,
                        model?.suggestions?.takeIf { actionsEnabled }?.let { it::choose },
                        focusFor(ProactiveSetting.Suggestions),
                    )
                }
            }
            if (needsTimezone) HorizontalDivider()
            TimezonePicker(
                current?.timezone.takeIf { needsTimezone },
                select.takeIf { canSelect },
                visible = needsTimezone,
                fallbackFocus = relatedFocus.takeIf { focusTarget != null },
                awaitFallbackFocus =
                    actionsEnabled && (morning.loading || (showSuggestions && suggestions.loading)),
            )
            if (current != null && (needsTimezone || current.timezoneScheduleUpdatePending)) {
                TimezoneScheduleFeedback(
                    current,
                    Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp),
                )
            }
            for (source in forYouSourceRows) {
                key(source.setting) {
                    HorizontalDivider()
                    val owner = model?.get(source.setting)
                    val read = owner?.state?.collectAsStateWithLifecycle()?.value ?: pending
                    val state = if (startupReadFailed) read.copy(readFailed = true) else read
                    if (state.loading) {
                        ProactiveSettingPlaceholder(
                            rememberContentPresentationSkeleton(
                                state.initialReadStartedAt,
                                preparing = model == null,
                            ),
                        )
                    } else {
                        SettingsSwitchRow(
                            title = stringResource(source.title),
                            leading = { SettingsIcon(source.icon) },
                            checked = state.enabled,
                            onCheckedChange = owner?.takeIf { actionsEnabled }?.let { it::choose },
                            supportingText = stringResource(state.detail(source.description)),
                        )
                    }
                }
            }
        }
        if (suggestions.readFailed && suggestions.confirmed == null) {
            ProactiveDetail(stringResource(R.string.settings_proactive_read_failed))
        }
        ProactiveDetail(stringResource(R.string.settings_for_you_sources_hint))
    }
}

private val ProactiveSettingState.loading: Boolean
    get() = confirmed == null && !readFailed

@Composable
private fun MorningBriefRow(
    state: ProactiveSettingState,
    select: ((Boolean) -> Unit)?,
    modifier: Modifier,
) {
    SettingsSwitchRow(
        stringResource(R.string.settings_morning_brief),
        leading = { SettingsIcon(R.drawable.ic_wb_twilight) },
        checked = state.enabled,
        onCheckedChange =
            select.takeIf { state.canChoose && state.confirmed?.needsTimezone == false },
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
        supportingText = stringResource(state.detail(R.string.settings_morning_brief_detail)),
    )
}

@Composable
private fun SuggestionsRow(
    state: ProactiveSettingState,
    select: ((Boolean) -> Unit)?,
    modifier: Modifier,
) {
    val title = stringResource(R.string.settings_suggestions)
    val partial = state.confirmed?.takeIf { it.partial && state.pending == null }
    SettingsTrigger(
        content = { dismiss ->
            val initialKey = if (partial == null && state.enabled == false) "disable" else "enable"
            SettingsChoicePanel(
                title = title,
                dismiss = dismiss,
                initialKey = initialKey,
                isAvailable = { it == "enable" || it == "disable" },
            ) { position ->
                val note =
                    when (partial?.enabled) {
                        true -> R.string.settings_suggestions_hourly_only
                        false -> R.string.settings_suggestions_cards_only
                        null -> R.string.settings_suggestions_detail
                    }
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SettingsSheetDescription(stringResource(note))
                    Column(Modifier.fillMaxWidth().selectableGroup()) {
                        SettingsChoiceRow(
                            stringResource(R.string.settings_suggestions_enable_both),
                            selected = partial == null && state.enabled == true,
                            enabled = select != null && state.canChoose,
                            onClick = {
                                dismiss()
                                select?.invoke(true)
                            },
                            modifier = position("enable"),
                        )
                        SettingsChoiceRow(
                            stringResource(R.string.settings_suggestions_disable_both),
                            selected = partial == null && state.enabled == false,
                            enabled = select != null && state.canChoose,
                            onClick = {
                                dismiss()
                                select?.invoke(false)
                            },
                            modifier = position("disable"),
                        )
                    }
                }
            }
        },
    ) { triggerModifier, open ->
        if (partial != null) {
            SettingsRow(
                title,
                leading = { SettingsIcon(R.drawable.ic_lightbulb) },
                modifier = modifier.then(triggerModifier),
                value = stringResource(R.string.settings_suggestions_partial),
                enabled = select != null && state.canChoose,
                onClick = open,
            )
        } else {
            SettingsSwitchRow(
                title,
                leading = { SettingsIcon(R.drawable.ic_lightbulb) },
                checked = state.enabled,
                onCheckedChange = select.takeIf { state.canChoose },
                modifier =
                    modifier.then(triggerModifier).semantics { liveRegion = LiveRegionMode.Polite },
                supportingText = stringResource(state.detail(R.string.settings_suggestions_detail)),
            )
        }
    }
}

private fun ProactiveSettingState.detail(default: Int): Int =
    when {
        confirmed?.needsTimezone == true -> R.string.settings_proactive_needs_timezone
        readFailed && confirmed == null -> R.string.settings_proactive_read_failed
        readFailed -> R.string.settings_proactive_refresh_failed
        else ->
            when (confirmed?.status) {
                ProactiveStatus.Preparing -> R.string.settings_proactive_preparing
                ProactiveStatus.Error -> R.string.settings_proactive_schedule_failed
                ProactiveStatus.Paused,
                ProactiveStatus.Enabled,
                null -> default
            }
    }

@Composable
private fun ProactiveDetail(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}

@Composable
private fun ProactiveSettingPlaceholder(visible: Boolean) {
    val label = stringResource(R.string.settings_proactive_loading)
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 72.dp)
            .alpha(if (visible) 1f else 0f)
            .semantics {
                if (visible) {
                    contentDescription = label
                    liveRegion = LiveRegionMode.Polite
                }
            }
            .padding(ListItemDefaults.ContentPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        ChatSkeletonBlock(Modifier.size(20.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ChatSkeletonBlock(Modifier.width(96.dp).height(14.dp))
            ChatSkeletonBlock(Modifier.width(164.dp).height(14.dp))
        }
        ChatSkeletonBlock(Modifier.width(52.dp).height(32.dp), cornerRadius = 16.dp)
    }
}
