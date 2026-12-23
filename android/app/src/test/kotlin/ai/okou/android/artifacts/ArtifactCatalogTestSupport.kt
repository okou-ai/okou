package ai.okou.android.artifacts

import ai.okou.android.ArtifactApiFixture
import ai.okou.android.CHAT_PERSONAL
import ai.okou.android.ChatListApiFixture
import ai.okou.android.drainScopeJobs
import ai.okou.android.jsonResponse
import ai.okou.android.own
import ai.okou.android.viewModelScopeJobs
import ai.okou.android.withTestMain
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okio.Buffer
import org.junit.rules.TemporaryFolder

@Composable
internal fun TestArtifactPreview(
    preview: ArtifactPreviewState,
    textSelectionModifier: (@Composable (SelectionState) -> Modifier)? = null,
    documentActions: ArtifactDocumentActions? = null,
    position: ScrollState = rememberScrollState(),
    active: Boolean = true,
    paging: Boolean = false,
) {
    ArtifactPreview(
        source = ViewerMediaSource.Artifact(preview, model = null),
        position = position,
        wide = false,
        sourceChat = null,
        restoreSourceFocus = false,
        onSourceFocusRestored = {},
        onSource = {},
        chrome = ViewerPageChrome(),
        onBrowserLaunchFailure = null,
        active = active,
        paging = paging,
        documentActions = documentActions,
        textSelectionModifier = textSelectionModifier,
    )
}

internal fun buildZipBytes(vararg entries: Pair<String, ByteArray>) =
    buildZipBytes(entries.asList())

internal fun buildZipBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zos ->
        for ((name, bytes) in entries) {
            zos.putNextEntry(ZipEntry(name))
            if (!name.endsWith("/")) zos.write(bytes)
            zos.closeEntry()
        }
    }
    return out.toByteArray()
}

internal fun textZip(vararg entries: Pair<String, String>): ByteArray =
    buildZipBytes(entries.map { (name, text) -> name to text.toByteArray(Charsets.UTF_8) })

internal fun buildTarHeader(name: String, size: Long): ByteArray {
    val header = ByteArray(512)
    val nameBytes = name.toByteArray(Charsets.UTF_8)
    nameBytes.copyInto(header, 0, 0, minOf(nameBytes.size, 100))
    "0000644\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 100)
    "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 108)
    "0000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 116)
    (size.toString(8).padStart(11, '0') + "\u0000")
        .toByteArray(Charsets.US_ASCII)
        .copyInto(header, 124)
    "00000000000\u0000".toByteArray(Charsets.US_ASCII).copyInto(header, 136)
    for (i in 148 until 156) header[i] = ' '.code.toByte()
    header[156] = '0'.code.toByte()
    "ustar\u000000".toByteArray(Charsets.US_ASCII).copyInto(header, 257)
    var sum = 0L
    for (b in header) sum += (b.toInt() and 0xFF).toLong()
    (sum.toString(8).padStart(6, '0') + "\u0000 ")
        .toByteArray(Charsets.US_ASCII)
        .copyInto(header, 148)
    return header
}

internal fun buildTarBytes(entries: List<Pair<String, ByteArray>>): ByteArray {
    val out = ByteArrayOutputStream()
    for ((name, payload) in entries) {
        out.write(buildTarHeader(name, payload.size.toLong()))
        if (payload.isNotEmpty()) {
            out.write(payload)
            val rem = payload.size % 512
            if (rem != 0) out.write(ByteArray(512 - rem))
        }
    }
    out.write(ByteArray(1024))
    return out.toByteArray()
}

internal fun gzipBytes(raw: ByteArray): ByteArray =
    ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(raw) } }.toByteArray()

internal fun buildTarGzBytes(entries: List<Pair<String, ByteArray>>): ByteArray =
    gzipBytes(buildTarBytes(entries))

internal fun buildDeclaredBombTarGzBytes(): ByteArray =
    gzipBytes(buildTarHeader("bomb.bin", 200L * 1024 * 1024))

internal fun TemporaryFolder.createSqliteFile(name: String, vararg statements: String): File {
    val file = File(newFolder(), name)
    BundledSQLiteDriver().open(file.path).use { connection ->
        for (sql in statements) {
            connection.execSQL(sql)
        }
    }
    return file
}

internal fun TemporaryFolder.createSqliteBytes(vararg statements: String): ByteArray =
    createSqliteFile("fixture.sqlite", *statements).readBytes()

internal fun bytesResponse(bytes: ByteArray): MockResponse =
    MockResponse().setBody(Buffer().write(bytes))

internal class ArtifactFileRoutes(private val api: ChatListApiFixture) {
    private val routes = ConcurrentHashMap<String, () -> MockResponse>()

    fun file(
        id: String,
        filename: String,
        bytes: ByteArray,
        ref: String? = null,
        fileId: String = "file-$id",
        size: Long = bytes.size.toLong(),
        contentType: String = "application/zip",
        refContentType: String = contentType,
        date: String = "2026-12-10T10:00:00.000Z",
        path: String = "/artifact-bytes/$filename",
        downloadAllowed: Boolean = true,
        downloadPath: String? = null,
        downloadBody: (() -> MockResponse)? = null,
        deny: () -> Boolean = { false },
        body: (() -> MockResponse)? = null,
    ) {
        val fileUrl = ref?.let { "/artifacts/$it" } ?: api.server.url(path).toString()
        val detailJson =
            """{"id":"$id","title":"$filename","kind":"file","createdAt":"$date","updatedAt":"$date","sourceChatThreadId":"$CHAT_PERSONAL","thumbnail":null,"file":{"id":"$fileId","filename":"$filename","contentType":"$contentType","size":$size,"url":"$fileUrl","previewImageUrl":null}}"""
        routes["/api/artifacts/catalog/$id"] = {
            if (deny()) MockResponse().setResponseCode(403) else jsonResponse(detailJson)
        }
        if (ref != null) {
            val dl = api.server.url(path)
            val refJson =
                """{"artifactId":"$id","url":"$dl","expiresAt":"2099-01-01T00:00:00.000Z","downloadUrl":"$dl","downloadAllowed":$downloadAllowed,"filename":"$filename","contentType":"$refContentType","target":{"kind":"file","id":"$fileId"}}"""
            routes["/api/artifact-references/$ref"] = { jsonResponse(refJson) }
            if (downloadPath != null) {
                val downloadUrl = api.server.url(downloadPath)
                routes["/api/artifact-references/$ref/download"] = {
                    jsonResponse(
                        """{"kind":"file","filename":"$filename","contentType":"$refContentType","url":"$downloadUrl"}""",
                    )
                }
                routes[downloadPath] = downloadBody ?: { bytesResponse(bytes) }
            }
        }
        routes[path] = body ?: { bytesResponse(bytes) }
    }

    fun resolve(path: String?): MockResponse? = path?.let(routes::get)?.invoke()

    fun installOn(target: ChatListApiFixture = api) {
        val previous = target.commandResponse
        target.commandResponse = { request ->
            resolve(request.requestUrl?.encodedPath) ?: previous(request)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withArtifactCatalog(
    timeout: Duration = 60.seconds,
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    query: ArtifactQuery? = null,
    activate: Boolean = true,
    onSessionFailure: (Exception) -> Unit = { throw it },
    configure: suspend TestScope.(ChatListApiFixture) -> Unit = {},
    block: suspend TestScope.(ChatListApiFixture, ArtifactCatalogModel) -> Unit,
) =
    runTest(timeout = timeout) {
        withTestMain(StandardTestDispatcher(testScheduler)) {
            ChatListApiFixture().use { api ->
                configure(api)
                val owners = ViewModelStore()
                val model =
                    owners.own(
                        "catalog",
                        ArtifactCatalogModel(
                            api.service.artifacts,
                            unavailableThreads = unavailableThreads,
                            sessionFailure = onSessionFailure,
                        ),
                    )
                val jobs = owners.viewModelScopeJobs()
                try {
                    if (activate) {
                        if (query != null) model.setActive(true, query)
                        else model.setActive(true, showCatalog = false)
                    }
                    block(api, model)
                } finally {
                    backgroundScope.cancel()
                    owners.clear()
                    drainScopeJobs(jobs)
                }
            }
        }
    }

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withArtifactCatalogFixture(
    timeout: Duration = 60.seconds,
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    query: ArtifactQuery? = null,
    onSessionFailure: (Exception) -> Unit = { throw it },
    configure: suspend TestScope.(ChatListApiFixture, ArtifactApiFixture) -> Unit = { _, _ -> },
    block: suspend TestScope.(ChatListApiFixture, ArtifactApiFixture, ArtifactCatalogModel) -> Unit,
) {
    lateinit var fixture: ArtifactApiFixture
    withArtifactCatalog(
        timeout = timeout,
        unavailableThreads = unavailableThreads,
        query = query,
        activate = true,
        onSessionFailure = onSessionFailure,
        configure = { api ->
            fixture = ArtifactApiFixture(api).apply { install() }
            configure(api, fixture)
        },
        block = { api, model -> block(api, fixture, model) },
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun withArtifactFileCatalog(
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    query: ArtifactQuery? = null,
    setup: ArtifactFileRoutes.() -> Unit,
    seedCache: suspend (ArtifactService) -> Unit = {},
    block: suspend TestScope.(ArtifactCatalogModel) -> Unit,
) =
    withArtifactCatalogFixture(
        unavailableThreads = unavailableThreads,
        query = query,
        configure = { api, _ -> ArtifactFileRoutes(api).apply(setup).installOn(api) },
        block = { api, _, model ->
            seedCache(api.service.artifacts)
            block(model)
        },
    )
