package ai.okou.android

import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

internal class ArtifactApiFixture(
    private val api: ChatListApiFixture,
    private val chinese: Boolean = false,
    private val summaryDownloadAllowed: Boolean = false,
    private val imageBody: ByteArray? = null,
    includeVideo: Boolean = false,
    private val imageDownloadAllowed: Boolean? = null,
    imageThumbnailUrl: String? = null,
    includeGalleryImages: Boolean = false,
    websiteCover: ByteArray? = null,
    includeCoverlessSite: Boolean = false,
    siteTitle: String? = null,
    extraFiles: Int = 0,
    extraGalleryImages: Int = 0,
) {
    data class Item(
        val id: String,
        val kind: String,
        val title: String,
        val date: String,
    )

    private fun title(english: String, han: String) = if (chinese) han else english

    val sourceTitle = title("Review release copy and assets", "检查发布文案与素材")
    private val calendar = Calendar.getInstance()
    val checklist =
        Item(
            "10000000-1000-4000-8000-000000000001",
            "file",
            title("Release checklist", "发布前检查清单"),
            date(0),
        )
    val summary =
        Item(
            "10000000-1000-4000-8000-000000000002",
            "file",
            title("Product launch summary", "产品发布摘要"),
            date(-1, 17, 40),
        )
    val site =
        Item(
            "10000000-1000-4000-8000-000000000003",
            "hosted-site",
            siteTitle ?: title("Product launch site", "产品发布介绍页"),
            date(-1, 14, 15),
        )
    val slides =
        Item(
            "10000000-1000-4000-8000-000000000004",
            "presentation",
            title("Launch presentation", "发布准备分享"),
            date(-4),
        )
    val coverlessSite =
        Item(
            "10000000-1000-4000-8000-000000000011",
            "hosted-site",
            title("Launch preview without a cover", "无封面的发布预览"),
            date(-1, 13, 0),
        )
    val image =
        Item(
            "10000000-1000-4000-8000-000000000005",
            "image",
            title("Launch avatar", "发布头像示例"),
            date(-5),
        )
    val video =
        Item(
            "10000000-1000-4000-8000-000000000006",
            "file",
            title("Release walkthrough", "发布演示视频"),
            date(-6),
        )
    val galleryImages =
        if (includeGalleryImages)
            listOf(
                Item(
                    "10000000-1000-4000-8000-000000000009",
                    "file",
                    "Launch chart",
                    date(-3),
                ),
                Item(
                    "10000000-1000-4000-8000-000000000010",
                    "image",
                    "Review chart",
                    date(-7),
                ),
            ) +
                List(extraGalleryImages) { index ->
                    Item(
                        "10000000-1000-4000-8000-200000000" + index.toString().padStart(3, '0'),
                        "image",
                        "Gallery image ${index + 1}",
                        date(-8 - index),
                    )
                }
        else emptyList()
    private val olderFiles =
        List(extraFiles) { index ->
            Item(
                "10000000-1000-4000-8000-100000000" + index.toString().padStart(3, '0'),
                "file",
                "Launch reference ${index + 1}",
                date(-8 - index),
            )
        }
    val allItems =
        listOfNotNull(checklist, summary, site, coverlessSite.takeIf { includeCoverlessSite }) +
            galleryImages.take(1) +
            listOfNotNull(slides, image, video.takeIf { includeVideo }) +
            galleryImages.drop(1) +
            olderFiles
    val checklistBody =
        title(
            "1. Check the release notes\n2. Approve the website copy\n3. Confirm the launch owner",
            "1. 核对发布文案与说明\n2. 确认官网和邮件素材\n3. 汇总负责人和待确认事项",
        )
    val summaryBody =
        title(
            "1. Positioning: help teams move ongoing work forward\n2. Audience: founders and business teams\n3. Channels: website, email, and community",
            "1. 定位：帮助团队继续推进在手工作\n2. 受众：创始人和业务团队\n3. 渠道：官网长版、邮件短版和社区配图",
        )
    var beforeCatalog: (RecordedRequest) -> Unit = {}
    var beforeDownload: () -> Unit = {}
    @Volatile var beforeSitePreview: () -> Unit = {}
    @Volatile
    var siteCoverUrl: String? = websiteCover?.let {
        api.server.url("/artifact-bytes/site-cover").toString()
    }
    @Volatile
    var siteCoverResponse: () -> MockResponse = {
        if (websiteCover == null) MockResponse().setResponseCode(404)
        else
            MockResponse()
                .setHeader("Content-Type", "image/png")
                .setBody(Buffer().write(websiteCover))
    }
    @Volatile
    var imageThumbnailUrl: String? =
        imageThumbnailUrl ?: api.server.url("/artifact-bytes/image").toString()

    @Volatile var imageGrantUrl: (String) -> String = { it }
    @Volatile var imageGrantThumbnailUrl: String? = null

    @Volatile
    var imageResponse: () -> MockResponse = {
        MockResponse().setBody(Buffer().write(imageBody ?: sampleImage()))
    }
    var pageSize = 40
    @Volatile var removedCatalogIds: Set<String> = emptySet()
    @Volatile var favoriteIds: Set<String> = emptySet()
    @Volatile var editorIds: Set<String> = emptySet()
    var downloadGranted = true
    val catalogQueries = CopyOnWriteArrayList<Pair<String?, String?>>()
    val catalogScopes = CopyOnWriteArrayList<Pair<String?, String?>>()
    val requestedDownloads = CopyOnWriteArrayList<String>()
    val requestedReferences = CopyOnWriteArrayList<String>()
    val requestedSiteGrants = CopyOnWriteArrayList<String>()
    val requestedSiteCovers = CopyOnWriteArrayList<String>()

    fun installInlineHistory() {
        val intro = title("The release summary is ready.", "发布摘要已准备好。")
        api.historyReply = "$intro\n\n[${summary.title}](/artifacts/artifacts2.md)"
    }

    fun install() {
        val chatEvents = api.events
        api.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                jsonResponse(
                    """{"events":[${chatEventWire(title = sourceTitle)}],"hasMore":false}""",
                )
            } else chatEvents(request)
        }
        api.interceptCommand { request ->
            when (val path = checkNotNull(request.requestUrl).encodedPath) {
                "/api/artifacts/catalog" -> page(request)
                "/api/artifact-favorites/status" -> {
                    val ids =
                        checkNotNull(request.requestUrl?.queryParameter("artifactIds")).split(",")
                    val statuses = buildJsonObject { ids.forEach { put(it, it in favoriteIds) } }
                    jsonResponse("""{"favorites":$statuses}""")
                }
                "/api/artifact-favorites" -> {
                    if (request.method == "POST") {
                        val id =
                            Json.parseToJsonElement(request.body.readUtf8())
                                .jsonObject
                                .getValue("artifactId")
                                .jsonPrimitive
                                .content
                        favoriteIds = setOf(id) + favoriteIds
                        jsonResponse("""{"artifactId":"$id","favorited":true}""")
                    } else {
                        val favorites = favoriteIds.map { id ->
                            val item = allItems.first { it.id == id }
                            buildJsonObject {
                                put("artifactId", id)
                                put("createdAt", checklist.date)
                                put(
                                    "artifact",
                                    if (id in removedCatalogIds) JsonNull else wire(item),
                                )
                            }
                        }
                        jsonResponse("""{"favorites":${JsonArray(favorites)},"nextCursor":null}""")
                    }
                }
                "/api/host/sites/fixture/preview" -> {
                    assertEquals("fixture.okou.app", request.requestUrl?.queryParameter("hostname"))
                    val grant =
                        api.server
                            .url("/artifact-bytes/site")
                            .newBuilder()
                            .addQueryParameter("grant", UUID.randomUUID().toString())
                            .build()
                    requestedSiteGrants.add(grant.toString())
                    beforeSitePreview()
                    val cover = siteCoverUrl?.let { ""","previewImageUrl":"$it"""" }.orEmpty()
                    jsonResponse("""{"url":"$grant","expiresAt":null$cover}""")
                }
                "/api/host/sites/coverless/preview" -> {
                    assertEquals(
                        "coverless.okou.app",
                        request.requestUrl?.queryParameter("hostname"),
                    )
                    val grant =
                        api.server
                            .url("/artifact-bytes/site")
                            .newBuilder()
                            .addQueryParameter("grant", UUID.randomUUID().toString())
                            .build()
                    jsonResponse("""{"url":"$grant","expiresAt":null,"previewImageUrl":null}""")
                }
                "/artifact-bytes/site" ->
                    MockResponse()
                        .setHeader("Content-Type", "text/html; charset=utf-8")
                        .setBody("<!doctype html><title>${site.title}</title><p>${site.title}</p>")
                "/artifact-bytes/site-cover" -> {
                    assertNull(request.getHeader("Authorization"))
                    requestedSiteCovers.add(path)
                    siteCoverResponse()
                }
                "/artifact-bytes/image" -> {
                    assertNull(request.getHeader("Authorization"))
                    MockResponse().setBody(Buffer().write(imageBody ?: sampleImage()))
                }
                "/artifact-bytes/image-preview" -> {
                    assertNull(request.getHeader("Authorization"))
                    imageResponse()
                }
                "/artifact-bytes/checklist",
                "/artifact-bytes/summary" -> {
                    assertNull(request.getHeader("Authorization"))
                    MockResponse()
                        .setBody(if (path.endsWith("/summary")) summaryBody else checklistBody)
                }
                else -> {
                    val detail = allItems.firstOrNull { path == "/api/artifacts/catalog/${it.id}" }
                    val favorite = allItems.firstOrNull {
                        path == "/api/artifact-favorites/${it.id}"
                    }
                    when {
                        favorite != null && request.method == "DELETE" -> {
                            favoriteIds = favoriteIds - favorite.id
                            jsonResponse("""{"artifactId":"${favorite.id}","favorited":false}""")
                        }
                        favorite != null -> detail(favorite, favorite = true)
                        detail != null && request.method == "DELETE" -> {
                            removedCatalogIds = removedCatalogIds + detail.id
                            jsonResponse("""{"deleted":true}""")
                        }
                        detail != null -> detail(detail)
                        path == "/api/artifact-references/checklist1.md" ->
                            reference(checklist, "checklist", true)
                        path == "/api/artifact-references/artifacts2.md" -> {
                            requestedReferences.add(path)
                            reference(summary, "summary", summaryDownloadAllowed)
                        }
                        path == "/api/artifact-references/thumbnail1.png" &&
                            imageDownloadAllowed != null ->
                            reference(image, "image-preview", imageDownloadAllowed)
                        path == "/api/artifact-references/checklist1.md/download" -> {
                            requestedDownloads.add(path)
                            beforeDownload()
                            if (downloadGranted)
                                jsonResponse(
                                    """{"kind":"file","filename":"checklist.md","contentType":"text/markdown","url":"${api.server.url("/artifact-bytes/checklist")}"}""",
                                )
                            else
                                jsonResponse(
                                        """{"error":{"code":"PAYMENT_REQUIRED","message":"Unavailable"}}""",
                                    )
                                    .setResponseCode(402)
                        }
                        else -> null
                    }
                }
            }
        }
    }

    fun sampleImage(color: Int = Color.rgb(220, 190, 164)): ByteArray {
        val bitmap = Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        try {
            val output = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            return output.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun date(days: Int, hour: Int = 10, minute: Int = 20): String {
        val date =
            (calendar.clone() as Calendar)
                .apply {
                    add(Calendar.DATE, days)
                    set(Calendar.HOUR_OF_DAY, hour)
                    set(Calendar.MINUTE, minute)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                .time
        return SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
            .format(date)
    }

    private fun page(request: RecordedRequest): MockResponse {
        assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
        beforeCatalog(request)
        val url = checkNotNull(request.requestUrl)
        val keyword = url.queryParameter("keyword")
        val kind = url.queryParameter("kind")
        if (url.queryParameter("direction") != null || url.queryParameter("category") != null) {
            return MockResponse().setResponseCode(403)
        }
        val threadId = url.queryParameter("chatThreadId")
        catalogScopes.add(threadId to url.queryParameter("cursor"))
        val offset = url.queryParameter("cursor")?.toInt() ?: 0
        catalogQueries.add(kind to keyword)
        val removed = removedCatalogIds
        val items = allItems.filter {
            it.id !in removed &&
                (threadId == null || threadId == CHAT_PERSONAL && it != image) &&
                (kind == null || it.kind == kind) &&
                (keyword == null || it.title.contains(keyword, ignoreCase = true))
        }
        val selected = items.drop(offset).take(pageSize)
        return jsonResponse(
            buildJsonObject {
                put("artifacts", JsonArray(selected.map(::wire)))
                put(
                    "nextCursor",
                    (offset + selected.size)
                        .takeIf { it < items.size }
                        ?.toString()
                        ?.let(::JsonPrimitive) ?: kotlinx.serialization.json.JsonNull,
                )
            }
                .toString(),
        )
    }

    private fun wire(item: Item) = buildJsonObject {
        if (item.id in editorIds) put("accessRole", "editor")
        put("id", item.id)
        put("title", item.title)
        put("kind", item.kind)
        put("createdAt", item.date)
        put("updatedAt", item.date)
        put(
            "thumbnail",
            (when (item) {
                    image -> imageThumbnailUrl
                    site -> siteCoverUrl
                    else -> null
                })
                ?.let { url -> buildJsonObject { put("url", url) } }
                ?: kotlinx.serialization.json.JsonNull,
        )
    }

    private fun detail(item: Item, favorite: Boolean = false) =
        jsonResponse(
            buildJsonObject {
                if (favorite) put("isOwner", item.id !in editorIds)
                wire(item).forEach { (name, value) -> put(name, value) }
                if (
                    item == summary ||
                        item == site ||
                        item == coverlessSite ||
                        item == slides ||
                        item in galleryImages
                )
                    put("sourceChatThreadId", CHAT_PERSONAL)
                when (item) {
                    site,
                    coverlessSite,
                    slides -> {
                        val slug = if (item == coverlessSite) "coverless" else "fixture"
                        put(
                            "site",
                            Json.parseToJsonElement(
                                """{"id":"${item.id}","slug":"$slug","publicSlug":"$slug","url":"https://$slug.okou.app/","deploymentVersion":1,"entrypoint":"index.html","spaFallback":false}""",
                            ),
                        )
                    }
                    else -> {
                        val reference =
                            when (item) {
                                checklist -> "/artifacts/checklist1.md"
                                summary -> "/artifacts/artifacts2.md"
                                image ->
                                    "/artifacts/thumbnail1.png"
                                        .takeIf { imageDownloadAllowed != null }
                                else -> null
                            }
                        val resource =
                            when (item) {
                                checklist -> "checklist"
                                summary,
                                in olderFiles -> "summary"
                                video -> "video"
                                else -> "image"
                            }
                        val preview = api.server.url("/artifact-bytes/$resource").toString()
                        val source = reference ?: preview
                        val path = if (favorite) preview else source
                        if (favorite) {
                            put("sourceUrl", if (item.id in editorIds) preview else source)
                        }
                        val (filename, type) =
                            when {
                                item.kind == "image" || item in galleryImages ->
                                    "avatar.png" to "image/png"
                                item == video -> "walkthrough.mp4" to "video/mp4"
                                else -> "launch.md" to "text/markdown"
                            }
                        put(
                            "file",
                            Json.parseToJsonElement(
                                """{"id":"${item.id}","filename":"$filename","contentType":"$type","size":40,"url":"$path","previewImageUrl":null}""",
                            ),
                        )
                        if (item.kind == "image") {
                            put("model", kotlinx.serialization.json.JsonNull)
                            put("provider", kotlinx.serialization.json.JsonNull)
                        }
                    }
                }
            }
                .toString(),
        )

    private fun reference(item: Item, path: String, downloadAllowed: Boolean): MockResponse {
        val filename = if (item == image) "avatar.png" else "$path.md"
        val type = if (item == image) "image/png" else "text/markdown"
        val original = api.server.url("/artifact-bytes/$path").toString()
        val preview = if (item == image) imageGrantUrl(original) else original
        val cover =
            imageGrantThumbnailUrl
                ?.takeIf { item == image }
                ?.let {
                    ""","previewImageUrl":${JsonPrimitive(it)}"""
                }
                .orEmpty()
        return jsonResponse(
            """{"artifactId":"${item.id}","url":"$preview","expiresAt":"${date(1)}","downloadUrl":"$original","downloadAllowed":$downloadAllowed,"filename":"$filename","contentType":"$type","target":{"kind":"file","id":"${item.id}"}$cover}""",
        )
    }
}
