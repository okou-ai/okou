package ai.okou.android.chat

import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant7Type
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val QuestionAnswerContextPrefix = "Okou question answer v1:\n"

internal val workspaceElicitationSource =
    Regex(
        "^(?:gmail|google-(?:gmail-mcp|workspace|drive|calendar|contacts|docs|sheets|forms|meet|slides|tasks|chat|people))$",
    )

data class HistoryQuestionAnswerItem(
    val key: String,
    val question: String,
    val answers: List<String>,
)

data class HistoryQuestionAnswer(
    val elicitationId: String,
    val items: List<HistoryQuestionAnswerItem>,
)

internal data class ChatQuestionAnswerLabels(
    val yes: String = "Yes",
    val no: String = "No",
    val skipped: String = "Skipped",
    val approved: String = "I approved this request.",
    val declined: String = "I declined this request.",
)

internal val McpElicitationPayload.isChatQuestion: Boolean
    get() =
        !requiresMemberConfirmation &&
            schema.fields.isNotEmpty() &&
            !(source != null &&
                workspaceElicitationSource.matches(source) &&
                ("decision" in schema.fields || "approval_choice" in schema.fields))

internal fun formatQuestionAnswerText(items: List<HistoryQuestionAnswerItem>): String =
    items.joinToString("\n\n") { item -> (listOf(item.question) + item.answers).joinToString("\n") }

internal fun buildChatQuestionAnswerDocument(
    request: ElicitationActionRequest,
    response: ElicitationResponse,
    labels: ChatQuestionAnswerLabels = ChatQuestionAnswerLabels(),
): SendRequestVariant1UserMessage? {
    if (!request.payload.isChatQuestion || response is ElicitationResponse.Cancel) return null
    val content = (response as? ElicitationResponse.Accept)?.content
    val items =
        request.payload.schema.fields.map { (key, field) ->
            val value = content?.get(key)
            val answers = formatFieldAnswers(field.kind, value, labels)
            HistoryQuestionAnswerItem(
                key = key,
                question = field.title ?: key,
                answers = answers.ifEmpty { listOf(labels.skipped) },
            )
        }
    val jsonItems =
        JsonArray(
            items.map { item ->
                JsonObject(
                    mapOf(
                        "key" to JsonPrimitive(item.key),
                        "question" to JsonPrimitive(item.question),
                        "answers" to JsonArray(item.answers.map(::JsonPrimitive)),
                    ),
                )
            },
        )
    val envelope =
        buildMap<String, JsonElement> {
            put("type", JsonPrimitive("ai_question_answer"))
            put("elicitationId", JsonPrimitive(request.requestId))
            put("items", jsonItems)
            put("action", JsonPrimitive(response.action))
            if (content != null) put("content", content)
        }
    return questionAnswerDocument(
        context = QuestionAnswerContextPrefix + JsonObject(envelope),
        text = formatQuestionAnswerText(items),
    )
}

internal fun questionAnswerDocument(context: String, text: String): SendRequestVariant1UserMessage =
    SendRequestVariant1UserMessage(
        CanonicalInteger1,
        listOf(
            SendRequestVariant1UserMessagePartsItemVariant7(
                SendRequestVariant1UserMessagePartsItemVariant7Type.ADDITIONAL_INFO,
                context,
            ),
            SendRequestVariant1UserMessagePartsItemVariant1(
                SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                text,
            ),
        ),
    )

internal fun ChatOptionsSelection.asQuestionAnswer(text: String): HistoryQuestionAnswer? {
    val suffix = "\n$optionLabel"
    if (!text.endsWith(suffix)) return null
    val title = text.dropLast(suffix.length)
    if (title.isBlank()) return null
    return HistoryQuestionAnswer(
        elicitationId = requestId,
        items = listOf(HistoryQuestionAnswerItem(optionId, title, listOf(optionLabel))),
    )
}

internal fun readChatQuestionAnswer(
    previousPart: JsonElement?,
    text: String,
): HistoryQuestionAnswer? {
    val context = previousPart as? JsonObject ?: return null
    if (context.stringField("type") != "additional_info") return null
    val rawText = context.stringField("text") ?: return null
    if (!rawText.startsWith(QuestionAnswerContextPrefix)) return null
    val parsed =
        try {
            Json.parseToJsonElement(rawText.removePrefix(QuestionAnswerContextPrefix))
        } catch (_: Exception) {
            return null
        }
            as? JsonObject ?: return null
    if (parsed.stringField("type") != "ai_question_answer") return null
    val elicitationId = parsed.stringField("elicitationId")?.takeIf(::isStrictUuid) ?: return null
    val rawItems = parsed["items"] as? JsonArray ?: return null
    if (rawItems.isEmpty()) return null
    val items =
        buildList(rawItems.size) {
            for (element in rawItems) {
                val obj = element as? JsonObject ?: return null
                val key = obj.stringField("key") ?: return null
                val question = obj.stringField("question") ?: return null
                val rawAnswers = obj["answers"] as? JsonArray ?: return null
                val answers =
                    buildList(rawAnswers.size) {
                        for (answer in rawAnswers) {
                            val primitive = answer as? JsonPrimitive ?: return null
                            if (!primitive.isString) return null
                            add(primitive.content)
                        }
                    }
                add(HistoryQuestionAnswerItem(key = key, question = question, answers = answers))
            }
        }
    if (formatQuestionAnswerText(items) != text) return null
    return HistoryQuestionAnswer(elicitationId = elicitationId, items = items)
}

private fun formatFieldAnswers(
    kind: ElicitationFieldKind,
    value: JsonElement?,
    labels: ChatQuestionAnswerLabels,
): List<String> {
    if (value == null) return emptyList()
    val entries = if (value is JsonArray) value.toList() else listOf(value)
    val options =
        when (kind) {
            is ElicitationFieldKind.SingleChoice -> kind.options
            is ElicitationFieldKind.MultipleChoice -> kind.options
            else -> null
        }
    return entries.map { entry ->
        when {
            entry == JsonPrimitive(true) -> labels.yes
            entry == JsonPrimitive(false) -> labels.no
            entry is JsonPrimitive -> {
                val raw = entry.content
                options?.firstOrNull { it.value == raw }?.label ?: raw
            }
            else -> entry.toString()
        }
    }
}
