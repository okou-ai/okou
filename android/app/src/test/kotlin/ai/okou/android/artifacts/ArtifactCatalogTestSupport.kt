package ai.okou.android.artifacts

import ai.okou.android.*
import androidx.compose.foundation.*
import androidx.compose.foundation.text.selection.SelectionState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelStore
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import java.io.*
import java.util.zip.*
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.*
import org.junit.rules.TemporaryFolder

@Composable
internal fun TestArtifactPreview(
    preview: ArtifactPreviewState,
    textSelectionModifier: (@Composable (SelectionState) -> Modifier)? = null,
    documentActions: ArtifactDocumentActions? = null,
    position: ScrollState = rememberScrollState(),
    active: Boolean = true,
    paging: Boolean = false,
) =
    ArtifactPreview(
        source = ViewerMediaSource.Artifact(preview, model = null),
        position = position,
        wide = false,
        chrome = ViewerPageChrome(),
        active = active,
        paging = paging,
        documentActions = documentActions,
        textSelectionModifier = textSelectionModifier,
    )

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
    BundledSQLiteDriver().open(file.path).use { for (sql in statements) it.execSQL(sql) }
    return file
}

internal fun ChatListApiFixture.installArtifactFiles(setup: ArtifactFileRoutes.() -> Unit) {
    val files = ArtifactFileRoutes(server, CHAT_PERSONAL).apply(setup)
    interceptCommand(files::resolve)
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
                val artifactCatalogModel =
                    ArtifactCatalogModel(
                        api.service.artifacts,
                        unavailableThreads = unavailableThreads,
                        sessionFailure = onSessionFailure,
                    )
                val model = owners.own("catalog", artifactCatalogModel)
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
    setup: ArtifactFileRoutes.() -> Unit,
    unavailableThreads: Flow<Set<String>> = emptyFlow(),
    query: ArtifactQuery? = null,
    seedCache: suspend (ArtifactService) -> Unit = {},
    block: suspend TestScope.(ArtifactCatalogModel) -> Unit,
) =
    withArtifactCatalogFixture(
        unavailableThreads = unavailableThreads,
        query = query,
        configure = { api, _ -> api.installArtifactFiles(setup) },
    ) { api, _, model ->
        seedCache(api.service.artifacts)
        block(model)
    }

internal fun ArtifactApiFixture.Item.asItem(kind: ArtifactKind = ArtifactKind.File) =
    ArtifactItem(id, title, kind, null)

internal fun ArtifactCatalogModel.pauseAndResume() {
    pause()
    resume()
}
