package ai.okou.android.chat

import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.generated.BuiltinTemplates
import ai.okou.android.api.generated.UserTemplates
import ai.okou.android.api.generated.UserTemplatesItemKind
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class ComposerTemplateService
internal constructor(
    internal val builtins: suspend () -> BuiltinTemplates,
    internal val workspace: suspend () -> UserTemplates,
)

internal enum class TemplateKind(val wireType: String, val identityField: String) {
    Presentation("presentation", "templateId"),
    Document("document", "documentTemplateId"),
    Illustration("illustration", "illustrationStyleId"),
    Website("website", "websiteTemplateId"),
    Workflow("workflow", "workflowTemplateId"),
}

internal data class ComposerTemplate(
    val kind: TemplateKind,
    val id: String,
    val title: String,
    val custom: Boolean = false,
    val owner: String? = null,
    val previewUrl: String? = null,
    val themes: List<String> = emptyList(),
) {
    val configurable
        get() = !custom && kind == TemplateKind.Presentation

    val key
        get() = if (custom) "custom:$id" else "${kind.wireType}:$id"

    fun reference(
        pptx: Boolean = false,
        theme: String? = themes.firstOrNull(),
    ): ComposerMentionTarget.Template {
        val template = buildJsonObject {
            put("type", if (custom) "custom" else kind.wireType)
            putJsonObject("selection") {
                put(if (custom) "userTemplateId" else kind.identityField, id)
                if (configurable) {
                    put("previewUrl", checkNotNull(previewUrl))
                    put("outputFormat", if (pptx) "pptx" else "html")
                    if (theme != null) put("colorSystemId", "color-system:$theme")
                }
            }
        }
        return ComposerMentionTarget.Template(title, template)
    }
}

internal fun BuiltinTemplates.choices(): List<ComposerTemplate> = buildList {
    for (item in presentations) {
        if (item.embedUrl.toHttpUrlOrNull()?.isHttps != true) continue
        val themes = item.cardPreviewImagesByTheme.keys.filter { it.isNotBlank() }
        val default = item.colorSystemId.removePrefix("color-system:")
        if (themes.isNotEmpty() && default !in themes) continue
        add(
            ComposerTemplate(
                TemplateKind.Presentation,
                item.templateId,
                if (item.slug.startsWith("ambient-")) item.title.removePrefix("Ambient ")
                else item.title,
                previewUrl = item.embedUrl,
                themes =
                    if (themes.isEmpty()) emptyList() else listOf(default) + (themes - default),
            ),
        )
    }
    documents.forEach { add(ComposerTemplate(TemplateKind.Document, it.id, it.title)) }
    fun image(style: String, title: String) {
        add(ComposerTemplate(TemplateKind.Illustration, style, title))
    }
    illustrations.forEach { image(it.illustrationStyleId, it.title) }
    posters.forEach { image(it.illustrationStyleId, it.title) }
    technicalImages.forEach { image(it.illustrationStyleId, it.title) }
    productMaterialImages.forEach { image(it.illustrationStyleId, it.title) }
    websites.forEach { add(ComposerTemplate(TemplateKind.Website, it.id, it.title)) }
    workflows.forEach { add(ComposerTemplate(TemplateKind.Workflow, it.id, it.title)) }
}
    .filter { it.title.isNotBlank() && it.id.isNotBlank() }
    .distinctBy { it.key }

internal fun UserTemplates.choices(): List<ComposerTemplate> = mapNotNull {
    if (!isStrictUuid(it.id) || it.title.isBlank()) return@mapNotNull null
    val kind =
        when (it.kind) {
            UserTemplatesItemKind.PRESENTATION -> TemplateKind.Presentation
            UserTemplatesItemKind.ILLUSTRATION -> TemplateKind.Illustration
            UserTemplatesItemKind.DOCUMENT -> TemplateKind.Document
        }
    ComposerTemplate(kind, it.id, it.title, custom = true, owner = it.ownerDisplayName)
}

internal data class TemplateList(
    val items: List<ComposerTemplate> = emptyList(),
    val loading: Boolean = true,
    val failed: Boolean = false,
)

/** Lives with the authorized composer. Only an open picker owns catalog reads. */
internal class ComposerTemplateCatalog(
    service: ComposerTemplateService,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
) {
    private var open = false
    var builtins by mutableStateOf(TemplateList())
        private set

    var workspace by mutableStateOf(TemplateList())
        private set

    private fun source(
        read: suspend () -> List<ComposerTemplate>,
        publish: (TemplateList) -> Unit,
    ) =
        CoalescedRead(
            scope = scope,
            canRead = { open && current() },
            read = read,
            onSuccess = { publish(TemplateList(it, loading = false)) },
            onFailure = { _, _ -> publish(TemplateList(loading = false, failed = true)) },
            onSessionFailure = onSessionFailure,
        )

    private val builtinRead = source({ service.builtins().choices() }) { builtins = it }
    private val workspaceRead = source({ service.workspace().choices() }) { workspace = it }

    fun show() {
        open = true
        builtinRead.join()
        workspaceRead.join()
    }

    fun refreshWorkspace() {
        if (!open) return
        workspace = workspace.copy(loading = true, failed = false)
        workspaceRead.replace()
    }

    fun close() {
        open = false
        builtinRead.cancel()
        workspaceRead.cancel()
        builtins = TemplateList()
        workspace = TemplateList()
    }

    fun available(item: ComposerTemplate): Boolean {
        val source = if (item.custom) workspace else builtins
        return open && current() && !source.loading && item in source.items
    }
}
