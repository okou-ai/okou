package ai.okou.android.foryou

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.OkouJson
import ai.okou.android.api.generated.ComposerDraft
import ai.okou.android.api.generated.ForYouCardSnapshot
import ai.okou.android.chat.ChatAttachmentReference
import ai.okou.android.chat.attachmentReferences
import ai.okou.android.chat.messageParts
import ai.okou.android.chat.stringField
import ai.okou.android.chat.withDraftFiles
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put

internal sealed interface ForYouCard {
    val id: String

    data class Suggestion(
        override val id: String,
        val content: SuggestionContent,
        val snapshot: ForYouCardSnapshot?,
        val contextVersion: String?,
    ) : ForYouCard, ForYouCustomReply {
        override val title: String
            get() = content.title

        val source: String?
            get() =
                content.options.firstNotNullOfOrNull { it.threadId }
                    ?: content.options.asSequence().flatMap { it.draft.sourceIds() }.firstOrNull()
                    ?: content.customOption.threadId

        val sources: Set<String>
            get() = buildSet {
                for (option in content.options) {
                    option.threadId?.let(::add)
                    addAll(option.draft.sourceIds())
                }
                content.customOption.threadId?.let(::add)
                addAll(content.customOption.draft.sourceIds())
            }

        override fun customMessage(
            note: List<JsonObject>,
            extraFiles: List<ChatAttachmentReference>,
        ): List<JsonObject> {
            val original = content.customOption.draft
            val version = contextVersion ?: throw ApiFailure.IncompatibleResponse()
            val background =
                original.messageParts()?.singleOrNull { it.stringField("type") == "feedback" }
                    ?: throw ApiFailure.IncompatibleResponse()
            val files = original.attachmentReferences() ?: throw ApiFailure.IncompatibleResponse()
            val context = buildJsonObject {
                put("suggestionId", id)
                put("draftId", id)
                put("optionId", "custom")
                put("titleSnapshot", content.title)
                put("rationaleSnapshot", content.rationale)
                put("contextVersion", version)
                put("attachmentIds", JsonArray(files.map { JsonPrimitive(it.id) }))
            }
            return listOf(
                    buildJsonObject {
                        put("type", "additional_info")
                        put("text", "Okou suggestion context v1:\n$context")
                    },
                    JsonObject(background + ("note" to JsonArray(note))),
                )
                .withDraftFiles((files + extraFiles).distinctBy { it.id })
        }
    }

    data class CreditExpiry(override val id: String, val content: CreditExpiryContent) : ForYouCard

    data class Automation(
        override val id: String,
        val content: AutomationContent,
        val enableConfirmed: Boolean = false,
    ) : ForYouCard
}

private fun ComposerDraft.sourceIds(): Sequence<String> =
    messageParts().orEmpty().asSequence().mapNotNull { part ->
        if (part.stringField("type") == "chat_thread") part.stringField("threadId") else null
    }

@Serializable
internal data class SuggestionContent(
    val title: String,
    val rationale: String,
    val options: List<ForYouOption>,
    val customOption: ForYouDirectionTarget,
)

@Serializable
internal data class ForYouOption(
    override val id: String,
    val label: String,
    val description: String,
    val threadId: String?,
    override val draft: ComposerDraft,
) : ForYouPreset

@Serializable
internal data class ForYouDirectionTarget(val threadId: String?, val draft: ComposerDraft)

@Serializable
internal data class CreditExpiryContent(
    val daysBeforeExpiry: Int,
    val creditExpiresAt: String,
    val remainingCredits: Long,
)

@Serializable
internal data class AutomationContent(
    val automationId: String,
    val automationName: String,
    val automationDescription: String? = null,
    val consecutiveFailures: Int,
    val recoveryScheduled: Boolean,
    val disabledAt: String? = null,
)

internal fun ForYouCardSnapshot.toForYouCard(): ForYouCard? {
    val item = JsonObject(this)
    val id = item.stringField("id") ?: throw ApiFailure.IncompatibleResponse()
    val content = item["content"] as? JsonObject ?: return null
    return when (item.stringField("type")) {
        "suggestion" ->
            ForYouCard.Suggestion(
                id,
                OkouJson.decodeFromJsonElement(content),
                takeIf { item.stringField("consumeToken") != null },
                item.stringField("customContextVersion"),
            )
        "event" ->
            when (content.stringField("eventType")) {
                "automation-disabled" ->
                    ForYouCard.Automation(id, OkouJson.decodeFromJsonElement(content))
                "purchased-credit-expiry" ->
                    ForYouCard.CreditExpiry(id, OkouJson.decodeFromJsonElement(content))
                else -> null
            }
        else -> null
    }
}
