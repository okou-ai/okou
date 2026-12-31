package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceIndicator
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingRow
import ai.okou.android.feature.composer.R
import ai.okou.android.rememberDestinationResumed
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.util.Locale
import kotlinx.coroutines.flow.Flow

sealed interface ComposerChromeProfileRead {
    data object Loading : ComposerChromeProfileRead

    data class Available(
        val profiles: List<ComputerChromeProfile>,
        val isCurrent: () -> Boolean,
    ) : ComposerChromeProfileRead

    data object Unavailable : ComposerChromeProfileRead
}

interface ComposerChromeProfiles {
    val enabled: Flow<Boolean>

    fun isEnabledNow(): Boolean

    suspend fun ensureEnabled()

    fun observeProfiles(
        deviceId: String,
        isRequestCurrent: () -> Boolean = { true },
    ): Flow<ComposerChromeProfileRead>
}

internal class ChromeProfileOccurrence(
    val blockId: String?,
    val content: ComposerInlineContent,
    val mention: ComposerInlineMention,
) {
    val computer = mention.target as ComposerMentionTarget.Computer
}

internal fun chromeProfileOccurrences(
    blocks: List<ComposerEditorBlock>,
    plain: ComposerTextEdit?,
): List<ChromeProfileOccurrence> = buildList {
    fun collect(blockId: String?, content: ComposerInlineContent) {
        for (mention in content.mentions) {
            if (mention.target is ComposerMentionTarget.Computer)
                add(ChromeProfileOccurrence(blockId, content, mention))
        }
    }
    if (blocks.isEmpty()) plain?.let { collect(null, it.content) }
    else for (block in blocks) collect(block.id, block.content)
}

// Only the open Add sheet needs the switch. Rendering or editing a draft needs no connection.
@Composable
internal fun chromeProfileMentions(
    chrome: ComposerChromeProfiles?,
    occurrences: List<ChromeProfileOccurrence>,
): List<ChromeProfileOccurrence> {
    if (chrome == null || occurrences.isEmpty()) return emptyList()
    val enabled by chrome.enabled.collectAsStateWithLifecycle(initialValue = chrome.isEnabledNow())
    LaunchedWhileInteractive(chrome) { chrome.ensureEnabled() }
    return if (enabled && chrome.isEnabledNow()) occurrences else emptyList()
}

internal class ChromeProfileRequest(
    val occurrence: ChromeProfileOccurrence,
    val destination: MentionDestination,
) {
    fun matches(state: ComposerState, target: ComposerTarget): Boolean {
        if (
            state.sync(target) == ComposerSync.Unsupported ||
                state.entry(target).mentionDestination(target) != destination
        )
            return false
        val blockId = occurrence.blockId
        return if (blockId != null) state.draft(target)?.blockContent(blockId) == occurrence.content
        else !state.hasFeedback(target) && state.inlineContent(target) == occurrence.content
    }
}

private fun String.uuidKey(): String = lowercase(Locale.ROOT)

internal class ChromeProfileChoices(
    val available: List<ComputerChromeProfile>,
    val saved: List<ComputerChromeProfile>,
    val current: () -> Boolean,
) {
    private val availableKeys = available.mapTo(HashSet()) { it.profileId.uuidKey() }

    // Preserve the saved order and snapshots, including a profile absent from the latest list.
    val rows = (saved + available).distinctBy { it.profileId.uuidKey() }
    var selected by mutableStateOf(saved.distinctBy { it.profileId.uuidKey() })
        private set

    fun isAvailable(profile: ComputerChromeProfile): Boolean =
        profile.profileId.uuidKey() in availableKeys

    fun isSelected(profile: ComputerChromeProfile): Boolean {
        val key = profile.profileId.uuidKey()
        return selected.any { it.profileId.uuidKey() == key }
    }

    fun toggle(profile: ComputerChromeProfile) {
        if (!current()) return
        val key = profile.profileId.uuidKey()
        selected =
            if (selected.any { it.profileId.uuidKey() == key })
                selected.filterNot { it.profileId.uuidKey() == key }
            else if (selected.size < MaxComputerChromeProfiles) selected + profile else selected
    }
}

internal data class ChromeProfileResult(
    val choices: ChromeProfileChoices? = null,
    val unavailable: Boolean = false,
    val changed: Boolean = false,
)

@Composable
internal fun chromeProfileResult(
    composer: ChatComposerModel,
    target: ComposerTarget,
    request: ChromeProfileRequest,
): ChromeProfileResult {
    val chrome =
        composer.mentionSource?.chromeProfiles ?: return ChromeProfileResult(unavailable = true)
    val state by composer.uiState.collectAsStateWithLifecycle()
    val enabled by chrome.enabled.collectAsStateWithLifecycle(initialValue = chrome.isEnabledNow())
    val resumed = rememberDestinationResumed()

    if (!request.matches(state, target)) return ChromeProfileResult(changed = true)
    if (!resumed || !enabled || !chrome.isEnabledNow()) {
        return ChromeProfileResult(unavailable = true)
    }
    var result by remember(chrome, request) { mutableStateOf(ChromeProfileResult()) }
    LaunchedWhileInteractive(chrome, request) {
        result = ChromeProfileResult()
        val computer = request.occurrence.computer
        fun current() = request.matches(composer.uiState.value, target)
        chrome.observeProfiles(computer.deviceId, ::current).collect { read ->
            result =
                when (read) {
                    ComposerChromeProfileRead.Loading -> ChromeProfileResult()
                    ComposerChromeProfileRead.Unavailable -> ChromeProfileResult(unavailable = true)
                    is ComposerChromeProfileRead.Available ->
                        ChromeProfileResult(
                            ChromeProfileChoices(
                                available = read.profiles,
                                saved = computer.chromeProfiles,
                                current = { current() && read.isCurrent() },
                            ),
                        )
                }
        }
    }
    return result
}

@Composable
internal fun ChromeProfilePage(
    name: String,
    result: ChromeProfileResult,
    retry: () -> Unit,
) {
    SettingsSection(name) {
        val choices = result.choices
        when {
            result.changed -> OkouLoadErrorRow(stringResource(R.string.composer_chrome_changed))
            result.unavailable || choices?.rows?.isEmpty() == true ->
                OkouLoadErrorRow(
                    stringResource(R.string.composer_chrome_unavailable),
                    onRetry = retry,
                )
            choices == null -> OkouLoadingRow(stringResource(R.string.composer_mention_loading))
            else ->
                SettingsGroup {
                    choices.rows.forEachIndexed { index, profile ->
                        if (index > 0) SettingsDivider(startInset = OkouListDefaults.DividerInset)
                        val selected = choices.isSelected(profile)
                        val available = choices.isAvailable(profile)
                        val id = profile.profileId
                        val prefix = id.take(6)
                        val detail =
                            if (
                                choices.rows.any {
                                    it != profile &&
                                        it.profileId.startsWith(prefix, ignoreCase = true)
                                }
                            )
                                id
                            else prefix
                        OkouChoiceRow(
                            profile.name,
                            supportingText =
                                if (available) detail
                                else stringResource(R.string.composer_chrome_missing, detail),
                            selected = selected,
                            enabled = selected || choices.selected.size < MaxComputerChromeProfiles,
                            onClick = { choices.toggle(profile) },
                            multiple = true,
                            indicator = OkouChoiceIndicator.Control,
                        )
                    }
                }
        }
    }
}
