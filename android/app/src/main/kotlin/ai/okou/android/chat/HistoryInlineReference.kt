package ai.okou.android.chat

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

// Keep the target alongside HistoryBlock.title (the literal public snapshot). Two identical
// labels may refer to different objects, even within the same sentence.
sealed interface HistoryInlineReference {
    data class Chat(val threadId: String) : HistoryInlineReference

    data class Project(val projectId: String) : HistoryInlineReference

    data class Computer(val deviceId: String, val profiles: List<Profile>) : HistoryInlineReference

    data class Profile(val profileId: String, val name: String)

    data class Artifact(val artifactId: String) : HistoryInlineReference

    data class Template(val template: JsonObject) : HistoryInlineReference

    data class WorkspaceFile(val workspaceId: String, val path: String, val directory: Boolean) :
        HistoryInlineReference

    data class Skill(val workspaceId: String, val path: String, val scope: String) :
        HistoryInlineReference
}

internal fun HistoryBlock.referenceLabel(): String {
    val profiles = (inlineReference as? HistoryInlineReference.Computer)?.profiles
    if (profiles.isNullOrEmpty()) return title.orEmpty()
    return title.orEmpty() + profiles.joinToString(prefix = " · ", separator = " · ") { it.name }
}

internal fun JsonObject.inlineReferenceBlock(): HistoryBlock =
    validatedReference() ?: HistoryBlock(HistoryBlockKind.Unsupported, toString())

private fun JsonObject.validatedReference(): HistoryBlock? {
    fun uuid(key: String) = stringField(key)?.takeIf(::isStrictUuid)
    fun label(key: String, limit: Int = Int.MAX_VALUE) =
        stringField(key)?.takeIf { it.isNotEmpty() && it.hasAtMostCodePoints(limit) }
    fun block(title: String, reference: HistoryInlineReference) =
        HistoryBlock(HistoryBlockKind.Reference, toString(), title, inlineReference = reference)

    return when (stringField("type")) {
        "chat_thread" -> {
            if (size != 3) return null
            block(
                label("titleSnapshot") ?: return null,
                HistoryInlineReference.Chat(uuid("threadId") ?: return null),
            )
        }
        "project" -> {
            if (size != 3) return null
            block(
                label("nameSnapshot", 120) ?: return null,
                HistoryInlineReference.Project(uuid("projectId") ?: return null),
            )
        }
        "remote_device" -> {
            if (size != (if ("chromeProfiles" in this) 4 else 3)) return null
            val profiles =
                if ("chromeProfiles" in this) {
                    val list = this["chromeProfiles"] as? JsonArray ?: return null
                    if (list.size !in 1..32) return null
                    list.map {
                        val profile = it as? JsonObject ?: return null
                        if (profile.size != 2) return null
                        val id =
                            profile.stringField("profileId")?.takeIf(::isStrictUuid) ?: return null
                        val name =
                            profile.stringField("name")?.takeIf { value ->
                                value.isNotEmpty() && value.hasAtMostCodePoints(80)
                            } ?: return null
                        HistoryInlineReference.Profile(id, name)
                    }
                } else emptyList()
            block(
                label("nameSnapshot", 120) ?: return null,
                HistoryInlineReference.Computer(uuid("deviceId") ?: return null, profiles),
            )
        }
        "artifact" -> {
            if (size != 3) return null
            block(
                label("titleSnapshot") ?: return null,
                HistoryInlineReference.Artifact(uuid("artifactId") ?: return null),
            )
        }
        "template" -> {
            if (size != 3) return null
            val template = this["template"] as? JsonObject ?: return null
            if (!template.hasTemplateIdentity()) return null
            block(label("titleSnapshot") ?: return null, HistoryInlineReference.Template(template))
        }
        "workspace_file" -> {
            if (size != 4) return null
            val path = label("path", 4096) ?: return null
            val directory =
                when (stringField("entryKind")) {
                    "file" -> false
                    "directory" -> true
                    else -> return null
                }
            block(
                "@$path",
                HistoryInlineReference.WorkspaceFile(
                    uuid("workspaceId") ?: return null,
                    path,
                    directory,
                ),
            )
        }
        "workspace_skill" -> {
            if (size != 5) return null
            val name = stringField("name")?.trim(Char::isWebWhitespace) ?: return null
            if (name.isEmpty() || !name.hasAtMostCodePoints(120)) return null
            val scope = stringField("scope") ?: return null
            if (scope != "workspace" && scope != "personal") return null
            block(
                "/$name",
                HistoryInlineReference.Skill(
                    uuid("workspaceId") ?: return null,
                    label("path", 2048) ?: return null,
                    scope,
                ),
            )
        }
        else -> null
    }
}

// Only read the identity of the stored selection. Generation options stay in the snapshot.
private fun JsonObject.hasTemplateIdentity(): Boolean {
    val key =
        when (stringField("type")) {
            "presentation" -> "templateId"
            "video" -> "stylePresetId"
            "illustration" -> "illustrationStyleId"
            "workflow" -> "workflowTemplateId"
            "document" -> "documentTemplateId"
            "website" -> "websiteTemplateId"
            "custom" -> "userTemplateId"
            // Archived intro-video selections have no defined shape.
            "intro-video" -> return "selection" in this
            else -> return false
        }
    val selection = this["selection"] as? JsonObject ?: return false
    val id = selection.stringField(key) ?: return false
    return if (key == "userTemplateId") isStrictUuid(id) else id.isNotEmpty()
}
