package ai.okou.android.chat

import ai.okou.android.LaunchedWhileInteractive
import ai.okou.android.R
import ai.okou.android.SettingsDivider
import ai.okou.android.SettingsGroup
import ai.okou.android.SettingsSection
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.isWorkspaceSessionFailure
import ai.okou.android.designsystem.components.listsandrows.OkouListDefaults
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceIndicator
import ai.okou.android.designsystem.components.selectionandinput.OkouChoiceRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadErrorRow
import ai.okou.android.designsystem.components.statusandfeedback.OkouLoadingRow
import ai.okou.android.rememberDestinationResumed
import ai.okou.android.rememberExpiryClock
import ai.okou.android.remotedevices.ChromeProfile
import ai.okou.android.remotedevices.RemoteDeviceControlPolicy
import ai.okou.android.remotedevices.RemoteDeviceItem
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val ChromeSwitch = "okouChromeExtension"

// Only the open Add sheet needs the switch. Rendering or editing a draft needs no connection.
@Composable
internal fun chromeProfileMentions(
    inputs: ComposerMentions?,
    input: ComposerTextEdit?,
): List<ComposerInlineMention> {
    val chrome = inputs?.chrome ?: return emptyList()
    val switches = chrome.switches
    if (inputs.loadComputers == null || chrome.computers == null) return emptyList()
    val mentions =
        input?.content?.mentions?.filter { it.target is ComposerMentionTarget.Computer }.orEmpty()
    if (mentions.isEmpty()) return emptyList()
    val flags by switches.snapshot.collectAsStateWithLifecycle()
    LaunchedWhileInteractive(switches) {
        if (switches.snapshot.value[ChromeSwitch] == null) {
            try {
                switches.read()
            } catch (error: ApiFailure) {
                if (inputs.authorized() && error.isWorkspaceSessionFailure())
                    inputs.sessionFailure(error)
            }
        }
    }
    return if (flags[ChromeSwitch] == true) mentions else emptyList()
}

// The directory is a preflight only. The scoped ticket checks node.chrome.v2 and the live grant.
private fun RemoteDeviceItem.chromeHost(now: Instant): String? {
    if (
        !isLinkedComputer ||
            sharedWithMe ||
            !supportsTunnelV3 ||
            controlPolicy(now) !is RemoteDeviceControlPolicy.Allow
    )
        return null
    return connections.firstOrNull { it.supportsRemoteDesktop }?.id
}

internal class ChromeProfileRequest(
    val mention: ComposerInlineMention,
    val destination: MentionDestination,
) {
    val computer = mention.target as ComposerMentionTarget.Computer
}

internal class ChromeProfileChoices(
    val available: List<ChromeProfile>,
    val saved: List<ChromeProfile>,
    val current: () -> Boolean,
) {
    // Preserve the saved order and snapshots, including a profile absent from the latest list.
    val rows = (saved + available).distinctBy { it.profileId }
    var selected by mutableStateOf(saved)
        private set

    fun toggle(profile: ChromeProfile) {
        if (!current()) return
        selected =
            if (selected.any { it.profileId == profile.profileId })
                selected.filterNot { it.profileId == profile.profileId }
            else if (selected.size < 32) selected + profile else selected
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
    blockId: String?,
    input: ComposerTextEdit?,
    request: ChromeProfileRequest,
): ChromeProfileResult {
    val inputs = checkNotNull(composer.mentionSource)
    val chrome = checkNotNull(inputs.chrome)
    val flags by chrome.switches.snapshot.collectAsStateWithLifecycle()
    val state by composer.uiState.collectAsStateWithLifecycle()
    val computer = request.computer
    val resumed = rememberDestinationResumed()
    var invalidated by remember(request, resumed) { mutableStateOf(false) }
    var device by remember(request, resumed) { mutableStateOf<RemoteDeviceItem?>(null) }
    val now = rememberExpiryClock(device?.timedExpiries().orEmpty())

    fun matches(value: ComposerState): Boolean {
        if (
            input == null ||
                value.sync(target) == ComposerSync.Unsupported ||
                value.entry(target).mentionDestination(target) != request.destination
        )
            return false
        return if (blockId != null) value.draft(target)?.blockContent(blockId) == input.content
        else !value.hasFeedback(target) && value.inlineContent(target) == input.content
    }
    fun current() =
        !invalidated &&
            inputs.authorized() &&
            chrome.switches.snapshot.value[ChromeSwitch] == true &&
            matches(composer.uiState.value) &&
            device?.chromeHost(Clock.System.now()) != null

    LaunchedWhileInteractive(request) {
        inputs.invalidations.collect {
            if (it.refreshDevices) invalidated = true
        }
    }
    if (!matches(state)) return ChromeProfileResult(changed = true)
    if (
        !resumed ||
            invalidated ||
            !inputs.authorized() ||
            flags[ChromeSwitch] != true ||
            (device != null && device?.chromeHost(now) == null)
    ) {
        return ChromeProfileResult(unavailable = true)
    }
    var result by remember(request) { mutableStateOf(ChromeProfileResult()) }
    LaunchedWhileInteractive(request) {
        try {
            val directory = checkNotNull(chrome.computers).listDevices()
            currentCoroutineContext().ensureActive()
            device = directory.firstOrNull { it.id == computer.deviceId }
            val host = device?.chromeHost(Clock.System.now())
            if (host == null || !current()) {
                invalidated = true
                return@LaunchedWhileInteractive
            }
            val profiles =
                chrome.discovery.list(host) {
                    withContext(Dispatchers.Main.immediate) {
                        if (!current()) throw CancellationException("Chrome picker retired")
                    }
                }
            currentCoroutineContext().ensureActive()
            if (!current()) return@LaunchedWhileInteractive
            result =
                ChromeProfileResult(
                    ChromeProfileChoices(profiles, computer.chromeProfiles, ::current),
                )
        } catch (error: Exception) {
            // The Control handshake can also reject missing fields in a remote frame.
            if (error is CancellationException) throw error
            currentCoroutineContext().ensureActive()
            if (inputs.authorized() && error.isWorkspaceSessionFailure())
                inputs.sessionFailure(error)
            invalidated = true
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
                        val selected = choices.selected.any { it.profileId == profile.profileId }
                        val available = choices.available.any { it.profileId == profile.profileId }
                        val id = profile.profileId
                        val prefix = id.take(6)
                        val detail =
                            if (
                                choices.rows.any {
                                    it != profile && it.profileId.startsWith(prefix)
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
                            enabled = selected || choices.selected.size < 32,
                            onClick = { choices.toggle(profile) },
                            multiple = true,
                            indicator = OkouChoiceIndicator.Control,
                        )
                    }
                }
        }
    }
}
