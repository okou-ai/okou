package ai.okou.android.chat

import ai.okou.android.R
import ai.okou.android.SettingsDetailRow
import ai.okou.android.SettingsSheet
import ai.okou.android.api.generated.SettledRunUsage
import ai.okou.android.api.generated.imageToolOptions
import ai.okou.android.core.ui.R as UiR
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.text.NumberFormat

@Composable
internal fun formatRunCredits(credits: Long): String {
    val locale = LocalLocale.current.platformLocale
    val format = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    return remember(credits, format) { format.format(credits) }
}

@Composable
internal fun ConversationUsagePanel(usage: SettledRunUsage, onDismiss: () -> Unit) {
    val rows = remember(usage) { creditUsageRows(usage) }
    val inputMode = LocalInputModeManager.current
    val titleFocus = remember { FocusRequester() }
    SettingsSheet(
        title = stringResource(R.string.conversation_credit_usage),
        onDismiss = onDismiss,
        fullScreenInShortWindow = true,
        titleFocus = titleFocus,
        keyboardReadingBody = true,
        modifier = Modifier.testTag("conversation_credit_usage_panel"),
    ) {
        LaunchedEffect(Unit) {
            if (inputMode.inputMode == InputMode.Keyboard) titleFocus.requestFocus()
        }
        SettingsDetailRow(
            stringResource(R.string.conversation_total_credits),
            formatRunCredits(usage.totalCredits),
        )
        if (rows.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                rows.forEach { row ->
                    SettingsDetailRow(
                        when (val label = row.label) {
                            is CreditUsageLabel.Resource -> stringResource(label.id)
                            is CreditUsageLabel.Name -> label.value
                        },
                        formatRunCredits(row.credits),
                    )
                }
            }
        }
    }
}

internal sealed interface CreditUsageLabel {
    data class Resource(@StringRes val id: Int) : CreditUsageLabel

    data class Name(val value: String) : CreditUsageLabel
}

internal data class CreditUsageRow(val label: CreditUsageLabel, val credits: Long)

/** Match the Web UsageChip's grouping and order for the settled ledger's kinds. */
internal fun creditUsageRows(usage: SettledRunUsage): List<CreditUsageRow> {
    val rows = linkedMapOf<String, CreditUsageRow>()
    for (kind in usage.breakdown) {
        for (entry in kind.providers) {
            val (displayKind, recordedProvider) = usageIdentity(kind.kind, entry.provider)
            val provider = recordedProvider.trim()
            val base = displayKind.substringBefore('/')
            val managed = managedUsageLabel(base)
            val displayName = entry.displayName?.takeIf { it.isNotBlank() }
            val auto = base == "model" && provider.isAutoUsageModel()
            val identity =
                if (base == "model") {
                    if (auto) "auto" else displayName ?: provider
                } else recordedProvider
            val key = if (managed != null) "kind:$managed" else "$displayKind:$identity"
            val label =
                when {
                    managed != null -> CreditUsageLabel.Resource(managed)
                    provider.isEmpty() || provider == "unknown" -> usageName(displayKind)
                    base in ModelKinds -> modelUsageLabel(base, provider, displayName, auto)
                    else -> usageName(provider)
                }
            rows[key] = CreditUsageRow(label, (rows[key]?.credits ?: 0L) + entry.credits)
        }
    }
    return rows.values.toList()
}

/** Newer ledger kinds encode the full provider identity before a usage category. */
private fun usageIdentity(kind: String, provider: String): Pair<String, String> {
    val base = kind.substringBefore('/')
    if (base !in ModelKinds || base == kind) return kind to provider
    val parts = kind.substringAfter('/').split('/')
    val end =
        (1 until parts.size).firstOrNull {
            parts[it].startsWith("tokens.") || parts[it].startsWith("output_")
        } ?: parts.size
    val embedded = parts.take(end).joinToString("/")
    return if (embedded.isEmpty()) kind to provider else base to embedded
}

private fun managedUsageLabel(kind: String): Int? =
    when (kind) {
        "finance",
        "maps",
        "weather",
        "seo",
        "social",
        "commerce",
        "scrape",
        "web-search",
        "people-search",
        "data-search" -> R.string.conversation_usage_data_search
        "image-recognition" -> R.string.conversation_usage_image_recognition
        "translation" -> R.string.conversation_usage_translation
        else -> null
    }

private fun modelUsageLabel(
    kind: String,
    provider: String,
    displayName: String?,
    auto: Boolean,
): CreditUsageLabel {
    when (provider) {
        "heygen-avatar-iii",
        "joggai-talking-avatar" ->
            return CreditUsageLabel.Resource(R.string.conversation_usage_avatar)
        "google/gemini-3.5-flash" ->
            return CreditUsageLabel.Resource(R.string.conversation_usage_image_recognition)
    }
    if (kind == "model") {
        return if (auto) CreditUsageLabel.Resource(UiR.string.app_name)
        else CreditUsageLabel.Name(displayName ?: provider)
    }
    val stripped = stripUsageProviderPrefix(provider)
    val name = generationModelName(provider) ?: generationModelName(stripped)
    return if (name != null) CreditUsageLabel.Name(name) else usageName(stripped)
}

private fun stripUsageProviderPrefix(provider: String): String =
    when {
        provider.startsWith("fal-ai/") -> provider.removePrefix("fal-ai/")
        provider.startsWith("bytedance/") -> provider.removePrefix("bytedance/")
        provider.startsWith("dreamina-") -> provider.removePrefix("dreamina-")
        else -> provider
    }

private fun String.isAutoUsageModel() =
    this == "auto" || this == "okou-1.0" || startsWith("@preset/") && length in 9..255

private fun generationModelName(provider: String): String? =
    VideoUsageNames[provider]
        ?: imageToolOptions
            .firstOrNull {
                it.id == (ImageUsageAliases[provider] ?: provider)
            }
            ?.title

private fun usageName(raw: String): CreditUsageLabel {
    val tokens = raw.trim().split('/', '.', '_', '-').filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return CreditUsageLabel.Resource(R.string.conversation_usage_unspecified)
    return CreditUsageLabel.Name(
        tokens.joinToString(" ") {
            val upper = it.uppercase()
            if (upper in UsageAcronyms) upper else it.replaceFirstChar(Char::uppercase)
        },
    )
}

private val ModelKinds = setOf("model", "image", "video")
private val UsageAcronyms = setOf("AI", "API", "GLM", "GPT", "ID", "SQL", "URL")

private val ImageUsageAliases =
    mapOf(
        "recraft-v4.1-vector" to "recraft/recraft-v4.1-vector",
        "seedream-5.5" to "bytedance-seed/seedream-5-5",
        "krea-2-large" to "krea/krea-2-large",
        "nano-banana-2.1" to "google/gemini-nano-banana-2.1",
        "flux-3.1-image" to "black-forest-labs/flux-3-1-image",
        "gpt-image-2.6-sunburst" to "openai/gpt-image-2.6-sunburst",
        "flux-pro-1.1" to "fal-ai/flux-pro/v1.1",
        "flux-pro-1.1-ultra" to "fal-ai/flux-pro/v1.1-ultra",
        "flux-2-pro" to "fal-ai/flux-2-pro",
        "qwen-image-3" to "alibaba/qwen-image-3/text-to-image",
        "ideogram-4" to "ideogram/v4",
        "seedream4" to "fal-ai/bytedance/seedream/v4/text-to-image",
        "nano-banana-2" to "fal-ai/nano-banana-2",
        "nano-banana2" to "fal-ai/nano-banana-2",
        "nano-banana-2-lite" to "google/nano-banana-2-lite",
        "nano-banana2-lite" to "google/nano-banana-2-lite",
    )

private val VideoUsageNames =
    mapOf(
        "seedance-2-5-260628" to "Seedance 2.5",
        "seedance-2-0-260128" to "Seedance 2.0",
        "seedance-2-0-fast-260128" to "Seedance 2.0 Fast",
        "seedance-2-0-mini-260615" to "Seedance 2.0 Mini",
        "seedance-1-5-pro-251215" to "Seedance 1.5 Pro",
        "MiniMax-H3" to "MiniMax H3",
        "fal-ai/veo3.1" to "Veo 3.1",
        "fal-ai/veo3.1/fast" to "Veo 3.1 Fast",
        "fal-ai/kling-video/o3/standard/text-to-video" to "Kling O3 Standard",
        "fal-ai/kling-video/v3/4k/text-to-video" to "Kling 3 4K",
    )
