package ai.okou.android.updates

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.bounded
import ai.okou.android.api.closeTransport
import ai.okou.android.api.generated.AndroidUpdates
import ai.okou.android.api.generated.AndroidUpdatesRelease
import ai.okou.android.api.generated.ApiHeaders
import ai.okou.android.api.generated.CanonicalApi
import ai.okou.android.api.httpClient
import ai.okou.android.api.httpRejection
import ai.okou.android.api.retryAfter
import ai.okou.android.api.validateTransportUrl
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

/** The updater cannot resolve bearer tokens or reuse a rejected business transport. */
class AndroidUpdateClient(
    private val context: Context,
    origin: HttpUrl,
    private val version: String,
    private val directory: File,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val artifactOrigin: HttpUrl = "https://static.okou.io/".toHttpUrl(),
    private val allowLoopbackCleartext: Boolean = false,
) : UpdateService {
    private val json = Json { ignoreUnknownKeys = true }
    private val apkFileName = Regex("[a-f0-9]{64}\\.apk")
    private val sessionId = UUID.randomUUID().toString()
    private val closed = AtomicBoolean(false)
    private val transfers =
        SignedTransferClient(
            dispatcher,
            10.minutes,
            allowLoopbackCleartext = allowLoopbackCleartext,
        )
    private val http =
        httpClient()
            .addInterceptor { chain ->
                val response =
                    chain.proceed(
                        chain
                            .request()
                            .newBuilder()
                            .header(ApiHeaders.TYPE_HEADER, ApiHeaders.CLIENT_TYPE)
                            .header(ApiHeaders.VERSION_HEADER, version)
                            .header(ApiHeaders.SESSION_HEADER, sessionId)
                            .header(ApiHeaders.REQUEST_HEADER, UUID.randomUUID().toString())
                            .build(),
                    )
                response.newBuilder().body(response.body.bounded(65_536)).build()
            }
            .build()
    private val api: CanonicalApi

    init {
        validateTransportUrl(origin, allowLoopbackCleartext = allowLoopbackCleartext)
        validateTransportUrl(artifactOrigin, allowLoopbackCleartext = allowLoopbackCleartext)
        require(origin.encodedPath == "/" && origin.query == null && origin.fragment == null)
        require(
            artifactOrigin.encodedPath == "/" &&
                artifactOrigin.query == null &&
                artifactOrigin.fragment == null,
        )
        api =
            Retrofit.Builder()
                .baseUrl(origin)
                .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
                .client(http)
                .build()
                .create(CanonicalApi::class.java)
    }

    override suspend fun check(): AndroidUpdates =
        withContext(dispatcher) {
            val info =
                try {
                    api.androidUpdates().body()
                } catch (error: IOException) {
                    currentCoroutineContext().ensureActive()
                    val rejection = error.httpRejection() ?: throw error
                    throw ApiFailure.Http(
                        rejection.status,
                        null,
                        null,
                        retryAfter(rejection.retryAfter),
                    )
                } ?: throw IOException("Empty Android update response")
            validateRelease(info.release)
            val minimum = info.minimumSupportedVersion
            if (minimum != null && !isAndroidVersion(minimum)) {
                throw UpdateException(UpdateProblem.Check)
            }
            info
        }

    private fun validateRelease(release: AndroidUpdatesRelease) {
        val expected =
            artifactOrigin
                .newBuilder()
                .addPathSegments(
                    "android-updates/releases/${release.version}/${release.sha256}.apk",
                )
                .build()
                .toString()
        if (
            !isAndroidVersion(release.version) ||
                !Regex("[a-f0-9]{64}").matches(release.sha256) ||
                release.url != expected ||
                release.size !in 1..Int.MAX_VALUE.toLong() ||
                release.minimumSdk !in 24..10_000 ||
                release.notes.codePointCount(0, release.notes.length) > 8_000
        )
            throw UpdateException(UpdateProblem.Check)
    }

    override suspend fun initialize(retainedRelease: AndroidUpdatesRelease?) =
        withContext(dispatcher) {
            ensureDirectory()
            val files = directory.listFiles() ?: throw IOException("Cannot list update files")
            for (file in files) {
                if (Regex("[a-f0-9-]{36}\\.part").matches(file.name) && !file.delete())
                    throw IOException("Cannot remove an interrupted update")
            }
            deleteOtherApks(files, retainedRelease?.let { "${it.sha256}.apk" })
        }

    private fun deleteOtherApks(files: Array<File>, retainedName: String?) {
        files
            .filter { it.name != retainedName && apkFileName.matches(it.name) }
            .forEach { it.delete() }
    }

    // A process killed before commit can leave a second APK occupying the space needed
    // for a replacement download. Sweep once, before this process can stage an APK.
    private val sessionCleanup = lazy {
        try {
            val installer = context.packageManager.packageInstaller
            for (session in installer.mySessions) {
                if (session.appPackageName == context.packageName && !session.isSealed) {
                    installer.abandonSession(session.sessionId)
                }
            }
        } catch (_: SecurityException) {
            throw UpdateException(UpdateProblem.Install)
        }
    }

    private fun preparePackage(release: AndroidUpdatesRelease): File {
        validateRelease(release)
        sessionCleanup.value
        ensureDirectory()
        return File(directory, "${release.sha256}.apk")
    }

    override suspend fun recover(release: AndroidUpdatesRelease): File? =
        withContext(dispatcher) {
            val file = preparePackage(release)
            if (!file.isFile) return@withContext null
            try {
                verify(file, release)
                file
            } catch (error: UpdateException) {
                file.delete()
                throw error
            }
        }

    override suspend fun download(release: AndroidUpdatesRelease, progress: (Long) -> Unit): File =
        withContext(dispatcher) {
            val destination = preparePackage(release)
            val active = currentCoroutineContext()
            val temporary = File(directory, "${UUID.randomUUID()}.part")
            try {
                transfers.download(release.url.toHttpUrl()) { input ->
                    ApkOutput(temporary).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var total = 0L
                        var percent = -1L
                        while (true) {
                            active.ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > release.size) throw UpdateException(UpdateProblem.Integrity)
                            output.write(buffer, count)
                            val next = total * 100 / release.size
                            if (next != percent) {
                                percent = next
                                progress(total)
                            }
                        }
                        output.sync()
                    }
                }
                active.ensureActive()
                apkStorage { verify(temporary, release) }
                active.ensureActive()
                if (!temporary.renameTo(destination)) throw UpdateException(UpdateProblem.Storage)
                directory.listFiles()?.let { deleteOtherApks(it, destination.name) }
                destination
            } finally {
                temporary.delete()
            }
        }

    private fun ensureDirectory() {
        if (!directory.isDirectory && !directory.mkdirs())
            throw UpdateException(UpdateProblem.Storage)
    }

    private fun verify(file: File, release: AndroidUpdatesRelease) {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            if (input.channel.size() != release.size) throw UpdateException(UpdateProblem.Integrity)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        if (digest.digest().joinToString("") { "%02x".format(it) } != release.sha256)
            throw UpdateException(UpdateProblem.Integrity)
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        val archive =
            context.packageManager.getPackageArchiveInfo(file.path, flags)
                // An open stream can finish hashing even if the cache path was evicted.
                ?: throw UpdateException(
                    if (file.isFile) UpdateProblem.Identity else UpdateProblem.Storage,
                )
        if (
            archive.packageName != context.packageName ||
                archive.versionName != release.version ||
                PackageInfoCompat.getLongVersionCode(archive) <=
                    PackageInfoCompat.getLongVersionCode(installed) ||
                release.minimumSdk > Build.VERSION.SDK_INT ||
                certificates(installed).isEmpty() ||
                certificates(installed) != certificates(archive)
        ) {
            throw UpdateException(UpdateProblem.Identity)
        }
    }

    private fun certificates(info: PackageInfo): Set<String> {
        return info.signingInfo
            ?.apkContentsSigners
            ?.map { signature ->
                MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString(
                    "",
                ) {
                    "%02x".format(it)
                }
            }
            ?.toSet()
            .orEmpty()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        transfers.close()
        http.closeTransport()
    }
}

// Keep response reads outside the storage boundary, including when closing the file fails.
private class ApkOutput(file: File) : Closeable {
    private val stream = apkStorage { file.outputStream() }

    fun write(buffer: ByteArray, count: Int) = apkStorage { stream.write(buffer, 0, count) }

    fun sync() = apkStorage { stream.fd.sync() }

    override fun close() = apkStorage { stream.close() }
}

private inline fun <T> apkStorage(operation: () -> T): T =
    try {
        operation()
    } catch (error: UpdateException) {
        throw error
    } catch (error: IOException) {
        throw UpdateException(UpdateProblem.Storage, error)
    }
