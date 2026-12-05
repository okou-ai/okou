package ai.okou.android

import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

internal class DefaultModelApiFixture(
    api: ChatListApiFixture,
    private val piUltra: Boolean = false,
    private val gptModel: String = "gpt-test",
    private val gptLabel: String = "GPT 5.6 Sol",
) {
    val writes = CopyOnWriteArrayList<JsonObject>()
    @Volatile var codexExecution = false
    @Volatile var gptSortOrder = 1
    @Volatile var gptFastAvailable = true
    @Volatile var gptUltrafastAvailable = false
    @Volatile var gptFastMultiplier: Double? = 2.5
    @Volatile var planRestricted = false
    @Volatile var reconnectRequired = false
    @Volatile var onlyAuto = false
    @Volatile var beforeCatalogReturn: (() -> Unit)? = null
    @Volatile
    var preference =
        Json.parseToJsonElement(
                """{"selectedModel":"$gptModel","serviceTier":null,"modelSettings":{"claude-test":{"effort":"high"}},"selectedImageModel":null,"updatedAt":null}""",
            )
            .jsonObject

    init {
        val previous = api.commandResponse
        api.commandResponse = { request ->
            when (request.requestUrl?.encodedPath) {
                "/api/v2/models" -> {
                    beforeCatalogReturn?.invoke()
                    jsonResponse(v2Models)
                }
                "/api/feature-switches/enabled" ->
                    jsonResponse(
                        if (codexExecution) """{"enabled":["_codexExecution"]}"""
                        else """{"enabled":[]}""",
                    )
                "/api/user-model-preference" -> {
                    if (request.method == "PUT") {
                        val update =
                            Json.parseToJsonElement(request.body.clone().readUtf8()).jsonObject
                        writes += update
                        val selectedModel =
                            update.getValue("selectedModel").takeUnless { it == JsonNull }
                                ?: JsonPrimitive("auto")
                        val patch = update["modelSettingsPatch"]?.jsonObject
                        val settings = preference.getValue("modelSettings").jsonObject
                        preference =
                            JsonObject(
                                preference +
                                    mapOf(
                                        "selectedModel" to selectedModel,
                                        "serviceTier" to update.getValue("serviceTier"),
                                        "modelSettings" to
                                            if (patch == null) settings
                                            else
                                                JsonObject(
                                                    settings +
                                                        ((patch.getValue("model") as JsonPrimitive)
                                                            .content to
                                                            JsonObject(
                                                                mapOf(
                                                                    "effort" to
                                                                        patch.getValue("effort"),
                                                                ),
                                                            )),
                                                ),
                                    ),
                            )
                    }
                    jsonResponse(preference.toString())
                }
                else -> previous(request)
            }
        }
    }

    fun selectAutoElsewhere() {
        preference =
            JsonObject(
                preference +
                    mapOf("selectedModel" to JsonPrimitive("auto"), "serviceTier" to JsonNull),
            )
    }

    private val v2Models
        get(): String {
            val autoItem = """{"id":"auto","name":"Auto","provider":"built-in"}"""
            if (onlyAuto) {
                return """{"preference":$preference,"models":[$autoItem]}"""
            }
            val availabilityField =
                when {
                    planRestricted -> ""","availability":"plan_restricted""""
                    reconnectRequired -> ""","availability":"reconnect_required""""
                    else -> ""
                }
            val gptEfforts =
                if (piUltra && codexExecution) """["medium","high","ultra"]"""
                else """["medium","high"]"""
            val tiers = buildList {
                if (gptFastAvailable) add(JsonPrimitive("priority"))
                if (gptUltrafastAvailable) add(JsonPrimitive("ultrafast"))
            }
            val tiersField = if (tiers.isEmpty()) "" else ""","tiers":${JsonArray(tiers)}"""
            val fastMultiplierField =
                if (gptFastAvailable && gptFastMultiplier != null)
                    ""","fastMultiplier":$gptFastMultiplier"""
                else ""
            val gptItem =
                """{"id":"$gptModel","name":"$gptLabel","provider":"codex"$availabilityField,"efforts":$gptEfforts,"defaultEffort":"medium"$tiersField$fastMultiplierField}"""
            val claudeItem =
                """{"id":"claude-test","name":"Claude Sonnet 5","provider":"claude"$availabilityField,"efforts":["medium","high"],"defaultEffort":"medium"}"""
            val ordered =
                if (gptSortOrder <= 2) listOf(autoItem, gptItem, claudeItem)
                else listOf(autoItem, claudeItem, gptItem)
            return """{"preference":$preference,"models":[${ordered.joinToString(",")}]}"""
        }
}
