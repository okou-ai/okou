package ai.okou.android.preferences

import ai.okou.android.LocalOkouDarkMode
import ai.okou.android.PaneFeedbackError
import ai.okou.android.PaneFeedbackFailure
import ai.okou.android.SettingsChoicePanel
import ai.okou.android.SettingsChoiceRow
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsIcon
import ai.okou.android.SettingsMenuTrigger
import ai.okou.android.SettingsPickerRow
import ai.okou.android.SettingsRadioSheet
import ai.okou.android.SettingsRow
import ai.okou.android.WorkspaceMenu
import ai.okou.android.WorkspaceMenuItem
import ai.okou.android.auth.initialTimezone
import ai.okou.android.core.ui.R as UiR
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.feature.settings.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.core.app.LocaleManagerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale

// The preference initialization endpoint uses this value when the device has no valid zone.
private const val defaultTimezone = "America/Los_Angeles"

@Composable
fun AppearanceSetting(theme: MemberTheme, onSelect: ((MemberTheme) -> Unit)?) {
    // Anchor the menu to the row and let WorkspaceMenu retain its snapshot during exit.
    Box {
        SettingsMenuTrigger(
            enabled = onSelect != null,
            menu = { expanded, dismiss ->
                WorkspaceMenu(
                    expanded = expanded,
                    items =
                        if (expanded && onSelect != null) {
                            MemberTheme.entries.map { option ->
                                WorkspaceMenuItem(
                                    stringResource(appearanceLabel(option)),
                                    selected = option == theme,
                                    key = option.name,
                                ) {
                                    dismiss()
                                    onSelect(option)
                                }
                            }
                        } else emptyList(),
                    close = dismiss,
                    showSelectedOnOpen = true,
                )
            },
        ) { triggerModifier, open ->
            SettingsRow(
                stringResource(R.string.appearance),
                leading = { SettingsIcon(R.drawable.okou_ic_brightness_6) },
                modifier = triggerModifier,
                value = stringResource(appearanceLabel(theme)),
                onClick = open,
                enabled = onSelect != null,
                trailingIcon = UiR.drawable.okou_ic_expand_more,
            )
        }
    }
}

@Composable
internal fun ColorThemeSetting(
    colorTheme: MemberColorTheme,
    onSelect: ((MemberColorTheme) -> Unit)?,
) {
    val title = stringResource(R.string.preference_color_theme)
    SettingsPickerRow(
        title,
        value = stringResource(paletteLabel(colorTheme)),
        leading = { SettingsIcon(UiR.drawable.okou_ic_palette) },
        enabled = onSelect != null,
    ) { dismiss ->
        if (onSelect != null) PaletteSelectionSheet(title, dismiss, colorTheme, onSelect)
    }
}

@Composable
internal fun LanguageSetting(
    state: MemberPreferencesState?,
    cachedPreferences: CachedMemberPreferences?,
    onSelect: ((MemberLocale) -> Unit)?,
) {
    val title = stringResource(R.string.preference_language)
    val locale =
        state?.locale
            ?: cachedPreferences?.locale
            ?: run {
                val deviceLocale = LocaleManagerCompat.getSystemLocales(LocalContext.current)[0]
                initialLocale(deviceLocale ?: Locale.ROOT)
            }
    SettingsPickerRow(
        title,
        value = stringResource(languageLabel(locale)),
        leading = { SettingsIcon(R.drawable.okou_ic_translate) },
        enabled = state != null && state.supportedLocales.size > 1,
    ) { dismiss ->
        if (state == null || onSelect == null) return@SettingsPickerRow
        SettingsRadioSheet(
            title,
            dismiss,
            options = state.supportedLocales,
            selected = state.locale,
            label = ::languageLabel,
            onSelect = onSelect,
        )
    }
}

@Composable
internal fun TimezoneSetting(
    state: MemberPreferencesState?,
    cachedPreferences: CachedMemberPreferences?,
    onSelect: ((String) -> Unit)?,
) {
    TimezonePicker(
        state?.timezone
            ?: cachedPreferences?.timezone
            ?: remember { initialTimezone() ?: defaultTimezone },
        onSelect,
    )
}

@Composable
fun TimezonePicker(
    current: String?,
    onSelect: ((String) -> Unit)?,
    visible: Boolean = true,
    fallbackFocus: FocusRequester? = null,
    awaitFallbackFocus: Boolean = false,
) {
    val title = stringResource(UiR.string.settings_timezone)
    SettingsPickerRow(
        title,
        value = current?.let { timezoneLabel(it) },
        leading = { SettingsIcon(UiR.drawable.okou_ic_schedule) },
        enabled = current != null && onSelect != null,
        visible = visible,
        fallbackFocus = fallbackFocus,
        awaitFallbackFocus = awaitFallbackFocus,
    ) { dismiss ->
        if (current == null || onSelect == null) return@SettingsPickerRow
        TimezoneSelectionSheet(current, title, dismiss, onSelect)
    }
}

@Composable
fun memberPreferenceSaveError(
    model: MemberPreferencesModel,
    snackbar: SnackbarHostState,
): PaneFeedbackError? {
    val notice = model.notices.collectAsStateWithLifecycle().value.firstOrNull() ?: return null
    return PaneFeedbackError(notice.order) {
        val message = buildList {
            if (notice.debugRunUnconfirmed)
                add(stringResource(R.string.settings_debug_run_save_failed))
            if (notice.rolledBack)
                add(
                    stringResource(
                        if (notice.timezoneOnly) R.string.settings_timezone_save_failed
                        else R.string.settings_preferences_save_failed,
                    ),
                )
            if (notice.keptAppearance) add(stringResource(R.string.settings_appearance_sync_failed))
        }
            .joinToString(" ")
        PaneFeedbackFailure(snackbar, notice.order, message) { model.dismissNotice(notice.order) }
    }
}

@Composable
fun TimezoneScheduleFeedback(
    state: MemberPreferencesState,
    modifier: Modifier = Modifier,
) {
    if (
        state.status != PreferenceStatus.SaveFailed ||
            state.recovering ||
            !state.timezoneScheduleUpdatePending
    )
        return
    Text(
        stringResource(R.string.settings_timezone_schedule_update_failed),
        modifier.fillMaxWidth().padding(horizontal = OkouListDefaults.RowEdge).semantics {
            liveRegion = LiveRegionMode.Polite
        },
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
fun PaletteSelectionSheet(
    title: String,
    dismiss: () -> Unit,
    selected: MemberColorTheme,
    onSelect: (MemberColorTheme) -> Unit,
) {
    val palettes = MemberColorTheme.entries
    val labels = palettes.map { stringResource(paletteLabel(it)) }
    val measurer = rememberTextMeasurer()
    val labelStyle = MaterialTheme.typography.bodyLarge
    val density = LocalDensity.current
    val minTwoColumnWidth =
        remember(labels, labelStyle, measurer, density) {
            val widestWordPx =
                labels
                    .asSequence()
                    .flatMap { it.splitToSequence(' ') }
                    .filter { it.isNotEmpty() }
                    .maxOfOrNull { word ->
                        measurer.measure(word, style = labelStyle, softWrap = false).size.width
                    } ?: 0
            val widestWordDp = with(density) { widestWordPx.toDp() }
            // Each SettingsChoiceRow uses 16dp*2 padding + 24dp swatch + 12dp*2 gaps + 24dp check =
            // 104dp.
            maxOf(352.dp, (widestWordDp + 104.dp) * 2 + 8.dp)
        }
    val scroll = rememberLazyGridState(initialFirstVisibleItemIndex = selected.ordinal)
    SettingsChoicePanel(
        title,
        dismiss,
        initialKey = selected.name,
        isAvailable = { name -> palettes.any { it.name == name } },
    ) { position ->
        SettingsGroup {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = if (maxWidth < minTwoColumnWidth || density.fontScale > 1.3f) 1 else 2
                LazyVerticalGrid(
                    columns = GridCells.Fixed(columns),
                    modifier = Modifier.fillMaxWidth().selectableGroup(),
                    state = scroll,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(palettes, key = { it.name }) { palette ->
                        SettingsChoiceRow(
                            labels[palette.ordinal],
                            selected = palette == selected,
                            enabled = true,
                            onClick = {
                                dismiss()
                                onSelect(palette)
                            },
                            modifier = position(palette.name),
                            leading = { PaletteSwatch(palette) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PaletteSwatch(palette: MemberColorTheme) {
    val accent = okouColors(LocalOkouDarkMode.current, palette.toUiColorPalette()).primaryAction
    // Keep pale fills such as Citrus Spark visible on the white picker.
    Box(
        Modifier.size(24.dp)
            .background(accent, CircleShape)
            .border(1.dp, MaterialTheme.colorScheme.outline, CircleShape),
    )
}

private fun appearanceLabel(theme: MemberTheme): Int =
    when (theme) {
        MemberTheme.SYSTEM -> R.string.appearance_system
        MemberTheme.LIGHT -> R.string.appearance_light
        MemberTheme.DARK -> R.string.appearance_dark
    }

private fun paletteLabel(palette: MemberColorTheme): Int =
    when (palette) {
        MemberColorTheme.DEFAULT -> R.string.palette_default
        MemberColorTheme.GOLDEN_HOUR -> R.string.palette_golden_hour
        MemberColorTheme.CITRUS_SPARK -> R.string.palette_citrus_spark
        MemberColorTheme.BERRY_BLUSH -> R.string.palette_berry_blush
        MemberColorTheme.COTTON_SKY -> R.string.palette_cotton_sky
        MemberColorTheme.BLUE_HORIZON -> R.string.palette_blue_horizon
        MemberColorTheme.DAYDREAM -> R.string.palette_daydream
        MemberColorTheme.DEEP_LAGOON -> R.string.palette_deep_lagoon
    }

private fun languageLabel(locale: MemberLocale): Int =
    when (locale) {
        MemberLocale.EN_US -> R.string.language_en_us
        MemberLocale.PT_BR -> R.string.language_pt_br
        MemberLocale.JA_JP -> R.string.language_ja_jp
        MemberLocale.KO_KR -> R.string.language_ko_kr
        MemberLocale.ID_ID -> R.string.language_id_id
        MemberLocale.DE_DE -> R.string.language_de_de
        MemberLocale.ES_ES -> R.string.language_es_es
        MemberLocale.IT_IT -> R.string.language_it_it
        MemberLocale.FR_FR -> R.string.language_fr_fr
        MemberLocale.HI_IN -> R.string.language_hi_in
        MemberLocale.ZH_HANS -> R.string.language_zh_hans
        MemberLocale.ZH_HANT -> R.string.language_zh_hant
    }
