package ai.okou.android.chat

import ai.okou.android.api.CoalescedRead
import ai.okou.android.api.generated.BuiltinTemplates
import ai.okou.android.api.generated.BuiltinTemplatesPresentationsItemSupportedFormatsItem as PresentationFormat
import ai.okou.android.api.generated.UserTemplates
import ai.okou.android.api.generated.UserTemplatesItemKind
import ai.okou.android.api.rerunWhileRetriesRemain
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class ComposerTemplateService(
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
    val supportsPptx: Boolean = false,
    val requiresImageCategories: Boolean = false,
) {
    val configurable
        get() = !custom && kind == TemplateKind.Presentation

    val key
        get() = if (custom) "custom:$id" else "${kind.wireType}:$id"

    fun usePptx(requested: Boolean) = requested && supportsPptx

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
                    put("outputFormat", if (usePptx(pptx)) "pptx" else "html")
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
                supportsPptx = item.supportedFormats?.contains(PresentationFormat.PPTX) != false,
            ),
        )
    }
    documents.forEach { add(ComposerTemplate(TemplateKind.Document, it.id, it.title)) }
    illustrations.forEach {
        add(ComposerTemplate(TemplateKind.Illustration, it.illustrationStyleId, it.title))
    }
    fun extraImage(style: String, title: String) {
        add(
            ComposerTemplate(
                TemplateKind.Illustration,
                style,
                title,
                requiresImageCategories = true,
            ),
        )
    }
    posters.forEach { extraImage(it.illustrationStyleId, it.title) }
    technicalImages.forEach { extraImage(it.illustrationStyleId, it.title) }
    productMaterialImages.forEach { extraImage(it.illustrationStyleId, it.title) }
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

internal data class TemplateCatalogState(
    val builtins: TemplateList,
    val workspace: TemplateList,
    val complete: Boolean,
) {
    val failureCount = listOf(workspace, builtins).count { it.failed }

    fun sourceFor(item: ComposerTemplate) = if (item.custom) workspace else builtins

    fun matching(query: String) =
        (workspace.items + builtins.items).filter {
            it.title.contains(query, ignoreCase = true) ||
                it.owner?.contains(query, ignoreCase = true) == true
        }
}

/** Lives with the authorized composer. Only an open picker owns catalog reads. */
internal class ComposerTemplateCatalog(
    service: ComposerTemplateService,
    private val scope: CoroutineScope,
    private val current: () -> Boolean,
    private val onSessionFailure: (Exception) -> Unit,
    readImageCategories: suspend () -> Boolean,
) {
    private var open = false
    private var imageCategories by mutableStateOf<Boolean?>(null)
    private var allBuiltins by mutableStateOf(TemplateList())
    private var workspace by mutableStateOf(TemplateList())

    // The switch can add results without blocking already available rows.
    val state by derivedStateOf {
        val visible =
            if (imageCategories == true) allBuiltins
            else
                allBuiltins.copy(items = allBuiltins.items.filterNot { it.requiresImageCategories })
        val pendingImages = imageCategories == null && visible.items.size < allBuiltins.items.size
        TemplateCatalogState(
            visible,
            workspace,
            complete = !allBuiltins.loading && !workspace.loading && !pendingImages,
        )
    }

    private fun <T : Any> source(
        read: suspend () -> T,
        publish: (T?) -> Unit,
    ) =
        CoalescedRead<T>(
            scope = scope,
            canRead = { open && current() },
            read = read,
            onSuccess = publish,
            onFailure = { _, _ -> publish(null) },
            onSessionFailure = onSessionFailure,
            rerunPendingOnFailure = ::rerunWhileRetriesRemain,
        )

    private fun result(items: List<ComposerTemplate>?) =
        TemplateList(items.orEmpty(), loading = false, failed = items == null)

    private val builtinRead = source({ service.builtins().choices() }) { allBuiltins = result(it) }
    private val workspaceRead: CoalescedRead<List<ComposerTemplate>> =
        source({ service.workspace().choices() }) {
            if (!workspaceRead.pending) workspace = result(it)
        }
    private val categoryRead = source(readImageCategories) { imageCategories = it == true }

    fun show() {
        open = true
        builtinRead.join()
        workspaceRead.join()
        categoryRead.join()
    }

    fun refreshWorkspace() {
        if (!open) return
        workspace = workspace.copy(loading = true, failed = false)
        workspaceRead.refresh()
    }

    fun close(keepScheduledRetry: Boolean = false) {
        open = false
        val keep = keepScheduledRetry && current()
        builtinRead.cancel(keep)
        workspaceRead.cancel(keep)
        categoryRead.cancel(keep)
        imageCategories = null
        allBuiltins = TemplateList()
        workspace = TemplateList()
    }

    fun available(item: ComposerTemplate): Boolean {
        val source = state.sourceFor(item)
        return open && current() && !source.loading && item in source.items
    }
}
