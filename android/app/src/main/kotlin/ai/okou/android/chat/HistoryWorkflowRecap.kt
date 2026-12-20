package ai.okou.android.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

data class HistoryWorkflowRecap(
    val workflowId: String?,
    val title: String,
    val subtitle: String?,
    val icon: String?,
    val steps: List<Step>,
    val outputs: List<String>,
) {
    @Serializable
    data class Step(
        val title: String,
        val description: String? = null,
        val connectors: List<String>? = null,
    )

    val connectors = steps.flatMap { it.connectors.orEmpty() }.distinct()

    fun plainText() = buildString {
        append(title)
        if (subtitle != null) append("\n").append(subtitle)
        if (connectors.isNotEmpty())
            append("\n").append(connectors.joinToString { connectorLabel(it) })
        for ((index, step) in steps.withIndex()) {
            append("\n").append(index + 1).append(". ").append(step.title)
            if (!step.connectors.isNullOrEmpty())
                append(" (").append(step.connectors.joinToString { connectorLabel(it) }).append(")")
            if (step.description != null) append("\n").append(step.description)
        }
        for (output in outputs) append("\n✓ ").append(output)
    }
}

internal fun connectorLabel(slug: String): String =
    when (slug) {
        "github" -> "GitHub"
        "linkedin" -> "LinkedIn"
        "openai" -> "OpenAI"
        "youtube" -> "YouTube"
        "hubspot" -> "HubSpot"
        "posthog" -> "PostHog"
        "gmail" -> "Gmail"
        else -> slug.split('-').joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) }
    }

@Serializable
private data class SavedWorkflow(
    val version: JsonPrimitive,
    val workflowId: String? = null,
    val name: String,
    val displayName: String?,
    val recap: SavedRecap,
)

@Serializable
private data class SavedRecap(
    val icon: String? = null,
    val steps: List<HistoryWorkflowRecap.Step>,
    val outputs: List<String>,
    val mermaid: String,
)

private const val Opening = "```workflow-recap\n"
private const val Closing = "\n```"
private val flowchart =
    Regex(
        """^(?:flowchart|graph)[\s\p{Z}\uFEFF]+(?:TD|TB|BT|LR|RL)[\s\p{Z}\uFEFF;]+[^\s\p{Z}\uFEFF]""",
    )

// Mirror api-contracts/validators/workflow-recap.ts without rendering the diagram source.
internal fun readWorkflowRecap(content: String): HistoryWorkflowRecap? {
    if (!content.startsWith(Opening) || content.length > 24000) return null
    val text = content.trimEnd(Char::isWebWhitespace)
    if (text.length <= Opening.length + Closing.length || !text.endsWith(Closing)) return null
    val saved =
        try {
            val card =
                Json.parseToJsonElement(
                    text.substring(Opening.length, text.length - Closing.length),
                ) as? JsonObject ?: return null
            // Optional fields may be omitted. Only displayName is nullable.
            val recap = card["recap"] as? JsonObject ?: return null
            val steps = recap["steps"] as? JsonArray ?: return null
            if (
                card["workflowId"] == JsonNull ||
                    recap["icon"] == JsonNull ||
                    steps.any {
                        it is JsonObject &&
                            (it["description"] == JsonNull || it["connectors"] == JsonNull)
                    }
            )
                return null
            Json.decodeFromJsonElement<SavedWorkflow>(card)
        } catch (_: SerializationException) {
            return null
        }
    if (
        saved.version != JsonPrimitive(1) ||
            saved.name.length !in 1..64 ||
            (saved.displayName?.length ?: 0) > 256 ||
            saved.workflowId != null && !isStrictUuid(saved.workflowId)
    )
        return null
    val recap = saved.recap
    if (
        recap.icon != null && !isValidConnectorSlug(recap.icon) ||
            recap.steps.size !in 1..12 ||
            recap.outputs.size > 8
    )
        return null
    val diagram = recap.mermaid.trim(Char::isWebWhitespace)
    if (!flowchart.containsMatchIn(diagram) || "```" in diagram) return null
    val steps =
        recap.steps.map { step ->
            val title = step.title.trim(Char::isWebWhitespace)
            val description = step.description?.trim(Char::isWebWhitespace)
            val connectors = step.connectors.orEmpty()
            if (
                title.length !in 1..120 ||
                    description != null && description.length !in 1..360 ||
                    connectors.size > 8 ||
                    !connectors.all(::isValidConnectorSlug)
            )
                return null
            step.copy(title = title, description = description)
        }
    val outputs =
        recap.outputs.map { output ->
            output.trim(Char::isWebWhitespace).takeIf { it.length in 1..120 } ?: return null
        }
    val normalized = recap.copy(steps = steps, outputs = outputs, mermaid = diagram)
    if (Json.encodeToString(normalized).encodeToByteArray().size > 16384) return null
    val title = saved.displayName?.takeIf { it.isNotEmpty() } ?: saved.name
    return HistoryWorkflowRecap(
        saved.workflowId,
        title,
        saved.name.takeUnless { it == title },
        recap.icon,
        steps.map { it.copy(connectors = it.connectors?.distinct()) },
        outputs.distinct(),
    )
}
