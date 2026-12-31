package ai.okou.android

import android.graphics.*
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.*
import okhttp3.mockwebserver.*
import okio.Buffer
import org.junit.Assert.*

internal class ArtifactApiFixture(
    private val api: ChatListApiFixture,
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
    data class Item(val id: String, val kind: String, val title: String, val date: String)

    private fun item(number: Int, kind: String, title: String, date: String) =
        Item("10000000-1000-4000-8000-" + number.toString().padStart(12, '0'), kind, title, date)

    val sourceTitle = "Review release copy and assets"
    private val calendar = Calendar.getInstance()
    val checklist = item(1, "file", "Release checklist", date(0))
    val summary = item(2, "file", "Product launch summary", date(-1, 17, 40))
    val site = item(3, "hosted-site", siteTitle ?: "Product launch site", date(-1, 14, 15))
    val slides = item(4, "presentation", "Launch presentation", date(-4))
    val coverlessSite = item(11, "hosted-site", "Launch preview without a cover", date(-1, 13, 0))
    val image = item(5, "image", "Launch avatar", date(-5))
    val video = item(6, "file", "Release walkthrough", date(-6))
    val galleryImages =
        if (includeGalleryImages)
            listOf(
                item(9, "file", "Launch chart", date(-3)),
                item(10, "image", "Review chart", date(-7)),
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
        "1. Check the release notes\n2. Approve the website copy\n3. Confirm the launch owner"
    val summaryBody =
        "1. Positioning: help teams move ongoing work forward\n2. Audience: founders and business teams\n3. Channels: website, email, and community"
    var beforeSync: (RecordedRequest) -> Unit = {}
    var beforeDownload: () -> Unit = {}
    @Volatile var beforeSitePreview: () -> Unit = {}
    private val siteCoverUrl: String? = websiteCover?.let {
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

    @Volatile var imageUpdatedAt = image.date
    @Volatile var imageGrantUrl: (String) -> String = { it }
    @Volatile var imageGrantThumbnailUrl: String? = null

    @Volatile
    var imageResponse: () -> MockResponse = {
        MockResponse().setBody(Buffer().write(imageBody ?: sampleImage()))
    }
    @Volatile var workspaceId = api.identity.workspaceId
    @Volatile var removedCatalogIds: Set<String> = emptySet()
    @Volatile var favoriteIds: Set<String> = emptySet()
    @Volatile var syncFavorites = false
    @Volatile var editorIds: Set<String> = emptySet()
    var downloadGranted = true
    val syncReads = java.util.concurrent.atomic.AtomicInteger()
    val requestedDownloads = CopyOnWriteArrayList<String>()
    val requestedReferences = CopyOnWriteArrayList<String>()
    val requestedSiteGrants = CopyOnWriteArrayList<String>()
    val requestedSiteCovers = CopyOnWriteArrayList<String>()

    fun showOnlyFiles() {
        removedCatalogIds = allItems.filter { it.kind != "file" }.mapTo(mutableSetOf()) { it.id }
    }

    fun installInlineHistory() {
        val intro = "The release summary is ready."
        api.historyReply = "$intro\n\n[${summary.title}](/artifacts/artifacts2.md)"
    }

    fun install() {
        val chatEvents = api.events
        api.events = { request ->
            if (request.requestUrl?.queryParameter("sinceSeqId") == null) {
                """{"events":[${chatEventWire(title = sourceTitle)}],"hasMore":false}"""
                    .toJsonResponse()
            } else chatEvents(request)
        }
        api.interceptCommand { request ->
            when (val path = checkNotNull(request.requestUrl).encodedPath) {
                "/api/artifacts/sync" -> sync(request)
                "/api/artifact-favorites/status" -> {
                    val ids =
                        checkNotNull(request.requestUrl?.queryParameter("artifactIds")).split(",")
                    val statuses = buildJsonObject { ids.forEach { put(it, it in favoriteIds) } }
                    """{"favorites":$statuses}""".toJsonResponse()
                }
                "/api/artifact-favorites" -> {
                    if (request.method == "POST") {
                        val id = parseJsonObject(request.body.readUtf8()).str("artifactId")

                        favoriteIds = setOf(id) + favoriteIds
                        """{"artifactId":"$id","favorited":true}""".toJsonResponse()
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
                        """{"favorites":${JsonArray(favorites)},"nextCursor":null}"""
                            .toJsonResponse()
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
                    """{"url":"$grant","expiresAt":null$cover}""".toJsonResponse()
                }
                "/api/host/sites/coverless/preview" -> {
                    val expectedText = "coverless.okou.app"
                    assertEquals(expectedText, request.requestUrl?.queryParameter("hostname"))
                    val grant =
                        api.server
                            .url("/artifact-bytes/site")
                            .newBuilder()
                            .addQueryParameter("grant", UUID.randomUUID().toString())
                            .build()
                    """{"url":"$grant","expiresAt":null,"previewImageUrl":null}""".toJsonResponse()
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
                            """{"artifactId":"${favorite.id}","favorited":false}""".toJsonResponse()
                        }
                        favorite != null -> detail(favorite, favorite = true)
                        detail != null && request.method == "DELETE" -> {
                            removedCatalogIds = removedCatalogIds + detail.id
                            """{"deleted":true}""".toJsonResponse()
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
                                """{"kind":"file","filename":"checklist.md","contentType":"text/markdown","url":"${api.server.url("/artifact-bytes/checklist")}"}"""
                                    .toJsonResponse()
                            else errorResponse("PAYMENT_REQUIRED", "Unavailable", 402)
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

    private fun sync(request: RecordedRequest): MockResponse {
        assertEquals("Bearer fixture-token", request.getHeader("Authorization"))
        beforeSync(request)
        val removed = removedCatalogIds
        val rows =
            allItems
                .filter { it.id !in removed }
                .map { item ->
                    buildJsonObject {
                        put(
                            "threadId",
                            if (item == image) JsonNull else JsonPrimitive(CHAT_PERSONAL),
                        )
                        put("artifact", wire(item))
                    }
                }
        return buildJsonObject {
            put("userId", api.identity.userId)
            put("orgId", workspaceId)
            put("reset", true)
            put("throughSeq", syncReads.incrementAndGet())
            put("more", false)
            put("deletes", JsonArray(emptyList()))
            put("upserts", JsonArray(rows))
            if (syncFavorites && request.requestUrl?.queryParameter("favoritesSince") != null) {
                putJsonObject("favorites") {
                    put("reset", true)
                    put("throughSeq", syncReads.get())
                    put("more", false)
                    put("deletes", JsonArray(emptyList()))
                    putJsonArray("upserts") {
                        favoriteIds.forEach { id ->
                            addJsonObject {
                                put("artifactId", id)
                                put("createdAt", checklist.date.removeSuffix("Z") + "000Z")
                            }
                        }
                    }
                }
            }
        }
            .toString()
            .toJsonResponse()
    }

    private fun wire(item: Item) = buildJsonObject {
        if (item.id in editorIds) put("accessRole", "editor")
        put("id", item.id)
        put("title", item.title)
        put("kind", item.kind)
        put("createdAt", item.date)
        put("updatedAt", if (item == image) imageUpdatedAt else item.date)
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
        (buildJsonObject {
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
                        if (favorite)
                            put("sourceUrl", if (item.id in editorIds) preview else source)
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
                .toString())
            .toJsonResponse()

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
        return """{"artifactId":"${item.id}","url":"$preview","expiresAt":"${date(1)}","downloadUrl":"$original","downloadAllowed":$downloadAllowed,"filename":"$filename","contentType":"$type","target":{"kind":"file","id":"${item.id}"}$cover}"""
            .toJsonResponse()
    }
}
