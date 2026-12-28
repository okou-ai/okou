package ai.okou.android.chat

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

const val ComputerReferenceType = "remote_device"
const val MaxComputerChromeProfiles = 32
const val MaxComputerChromeProfileNameCodePoints = 80
const val MaxComputerReferenceNameCodePoints = 120

// A computer name or profile snapshot must be valid Unicode and storable in JSONB.
private val invalidComputerLabel = Regex("[\\x00\\p{Cs}]")

fun String.isValidComputerLabel(): Boolean = !invalidComputerLabel.containsMatchIn(this)

/** Saved Chrome profile snapshot carried on a computer mention in drafts and message history. */
@Serializable
data class ComputerChromeProfile(val profileId: String, val name: String) {
    val isValid: Boolean
        get() =
            isStrictUuid(profileId) &&
                name.isNotEmpty() &&
                name.hasAtMostCodePoints(MaxComputerChromeProfileNameCodePoints) &&
                name.isValidComputerLabel()
}

/** UI-free saved computer reference shared by drafts and conversation history. */
@Serializable
data class ComputerReference(
    val deviceId: String,
    val nameSnapshot: String,
    val chromeProfiles: List<ComputerChromeProfile> = emptyList(),
) {
    val isValid: Boolean
        get() =
            isStrictUuid(deviceId) &&
                nameSnapshot.isNotEmpty() &&
                nameSnapshot.hasAtMostCodePoints(MaxComputerReferenceNameCodePoints) &&
                nameSnapshot.isValidComputerLabel() &&
                chromeProfiles.size <= MaxComputerChromeProfiles &&
                chromeProfiles.all(ComputerChromeProfile::isValid)

    fun toMessagePart(): JsonObject = buildJsonObject {
        put("type", JsonPrimitive(ComputerReferenceType))
        put("deviceId", JsonPrimitive(deviceId))
        put("nameSnapshot", JsonPrimitive(nameSnapshot))
        if (chromeProfiles.isNotEmpty()) {
            put("chromeProfiles", Json.encodeToJsonElement(chromeProfiles))
        }
    }
}

@Serializable
private data class ComputerReferenceWire(
    val type: String,
    val deviceId: String,
    val nameSnapshot: String,
    val chromeProfiles: List<ComputerChromeProfile> = emptyList(),
)

/**
 * Strictly decodes a `remote_device` message part. Absent `chromeProfiles` represents an ordinary
 * computer reference, whereas an explicit empty or null `chromeProfiles` field is malformed.
 */
fun JsonObject.decodeComputerReference(): ComputerReference? {
    val type = (this["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (type != ComputerReferenceType) return null
    val decoded =
        try {
            Json.decodeFromJsonElement<ComputerReferenceWire>(this)
        } catch (_: IllegalArgumentException) {
            return null
        }
    // The contract omits an unscoped selection. An explicit empty list is malformed.
    if (decoded.chromeProfiles.isEmpty() && "chromeProfiles" in this) return null
    return ComputerReference(decoded.deviceId, decoded.nameSnapshot, decoded.chromeProfiles)
        .takeIf(ComputerReference::isValid)
}

fun String.withChromeProfileNames(profiles: List<ComputerChromeProfile>): String =
    if (profiles.isEmpty()) this
    else this + profiles.joinToString(prefix = " · ", separator = " · ") { it.name }
