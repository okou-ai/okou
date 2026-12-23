package ai.okou.android.updates

import ai.okou.android.api.ApiClient
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.WorkspaceTokenProvider
import ai.okou.android.api.expectFailure
import ai.okou.android.requireRequest
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow

@Implements(PackageInstaller.SessionInfo::class)
class UpdateSessionInfoShadow {
    var submitted = false

    @Implementation fun isSealed() = submitted
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidUpdateClientTest {
    @get:Rule val files = TemporaryFolder()

    @Test
    fun releaseNotesRetainSupplementaryCharactersAtTheCanonicalLimit() = runBlocking {
        withUpdateServer { server, directory ->
            val notes = "\uD83D\uDE80".repeat(8_000)
            val release = updateRelease().copy(notes = notes)
            server.enqueue(
                MockResponse().setBody(Json.encodeToString(UpdateInfo(null, release))),
            )
            server.enqueue(
                MockResponse()
                    .setBody(
                        Json.encodeToString(
                            UpdateInfo(null, release.copy(notes = notes + "!")),
                        ),
                    ),
            )
            updateClient(server, directory).use { updater ->
                assertEquals(notes, updater.check().release.notes)
                assertUpdateFailure(
                    UpdateProblem.Check,
                    "Expected the canonical release-note limit",
                ) {
                    updater.check()
                }
            }
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun discoveryRetryUsesTheServerDelayThroughThePublicClient() = runTest {
        withUpdateServer { server, directory ->
            val info = UpdateInfo(null, updateRelease())
            server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "1"))
            server.enqueue(MockResponse().setBody(Json.encodeToString(info)))
            val client = updateClient(server, directory)
            AppUpdates(
                    client,
                    FileUpdateStore(directory),
                    "0.12.0",
                    35,
                    StandardTestDispatcher(testScheduler),
                )
                .use { owner ->
                    owner.check()
                    val rejected =
                        owner.state.first {
                            it.check == UpdateCheck.Waiting || it.check == UpdateCheck.Failed
                        }
                    assertEquals(UpdateCheck.Waiting, rejected.check)
                    advanceTimeBy(999)
                    runCurrent()
                    assertEquals(1, server.requestCount)

                    advanceTimeBy(1)
                    val confirmed =
                        owner.state.first {
                            it.check == UpdateCheck.Checked || it.check == UpdateCheck.Failed
                        }
                    assertEquals(UpdateCheck.Checked, confirmed.check)
                    assertEquals(info.release, confirmed.candidate)
                    assertEquals(2, server.requestCount)
                    assertEquals(1_000L, testScheduler.currentTime)
                }
        }
    }

    @Test
    fun rejectedApkRequestBecomesRecoverableDownloadFailure() = runBlocking {
        assertDownloadFailure(MockResponse().setResponseCode(404))
    }

    @Test
    fun disconnectedApkStreamReportsDownloadFailure() = runBlocking {
        assertDownloadFailure(
            MockResponse()
                .setBody("partial download")
                .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY),
        )
    }

    private suspend fun assertDownloadFailure(response: MockResponse) {
        withUpdateServer { server, directory ->
            val release = releaseOn(server)
            server.enqueue(
                MockResponse().setBody(Json.encodeToString(UpdateInfo(null, release))),
            )
            server.enqueue(response)
            val client = updateClient(server, directory, useServerArtifacts = true)
            AppUpdates(client, FileUpdateStore(directory), "0.12.0", 35, Dispatchers.Default).use {
                owner ->
                owner.check()
                withTimeout(10_000) { owner.state.first { it.check == UpdateCheck.Checked } }
                owner.download(release)
                val failed =
                    withTimeout(10_000) {
                        owner.state.first { it.transfer == UpdateTransfer.Failed }
                    }
                assertEquals(UpdateProblem.Download, failed.problem)
                assertEquals("0.13.0", failed.displayedRelease!!.version)
                assertTrue(
                    directory.listFiles()!!.none {
                        it.name.endsWith(".apk") || it.name.endsWith(".part")
                    },
                )
            }
        }
    }

    @Test
    fun publicGeneratedTransportWorksAfterBusinessClientIsExcludedWithoutCredentials() =
        runBlocking {
            withUpdateServer { server, directory ->
                val release = releaseOn(server)
                server.enqueue(
                    MockResponse()
                        .setResponseCode(426)
                        .setBody(
                            """{"error":{"code":"ANDROID_UPDATE_REQUIRED","message":"Update"},"minimumSupportedVersion":"0.13.0"}""",
                        ),
                )
                server.enqueue(
                    MockResponse().setBody(Json.encodeToString(UpdateInfo("0.13.0", release))),
                )
                val requirements = mutableListOf<String?>()
                ApiClient(
                        server.url("/"),
                        WorkspaceTokenProvider { "workspace-secret" },
                        version = "0.12.0",
                        onUpdateRequired = { requirements += it.minimumSupportedVersion },
                        allowLoopbackCleartext = true,
                    )
                    .use { business ->
                        expectFailure<ApiFailure.UpdateRequired>("Expected exclusion") {
                            business.organization()
                        }
                        updateClient(server, directory, useServerArtifacts = true).use { updater ->
                            assertEquals(UpdateInfo("0.13.0", release), updater.check())
                        }
                        assertEquals(listOf("0.13.0"), requirements)
                        assertEquals(
                            "Bearer workspace-secret",
                            server.requireRequest().getHeader("Authorization"),
                        )
                        val request = server.requireRequest()
                        assertEquals("/api/android/updates", request.path)
                        assertNull(request.getHeader("Authorization"))
                        assertNull(request.getHeader("Cookie"))
                        assertEquals("Android", request.getHeader("X-Client-Type"))
                        expectFailure<ApiFailure.UpdateRequired>("Expected retained exclusion") {
                            business.organization()
                        }
                        assertEquals(2, server.requestCount)
                    }
            }
        }

    @Test
    fun tamperedAndTruncatedTransfersNeverPublishAnInstallableFile() = runBlocking {
        withUpdateServer { server, directory ->
            val release = releaseOn(server).copy(size = 4)
            updateClient(server, directory, useServerArtifacts = true).use { updater ->
                for (bytes in listOf("bad!", "bad", "oversized")) {
                    server.enqueue(MockResponse().setBody(bytes))
                    assertUpdateFailure(
                        UpdateProblem.Integrity,
                        "Expected integrity rejection",
                    ) {
                        updater.download(release) {}
                    }
                    assertTrue(directory.listFiles()!!.isEmpty())
                    val request = server.requireRequest()
                    assertNull(request.getHeader("Authorization"))
                    assertNull(request.getHeader("X-Client-Type"))
                }
            }
        }
    }

    @Test
    fun privateStateRoundTripsOutsideSavedInstanceState() =
        runBlocking<Unit> {
            val directory = files.newFolder()
            val record =
                UpdateRecord(
                    installedVersion = "0.12.0",
                    info = UpdateInfo(null, updateRelease()),
                    blocked = true,
                    minimum = "0.13.0",
                    checkedAt = 12345,
                    target = updateRelease(),
                )
            val store = FileUpdateStore(directory)
            val stateFile = File(directory, "state.json")
            val digest = "a".repeat(64)
            val previousRelease =
                """{"version":"0.13.0","minimumSdk":24,"size":1234,"sha256":"$digest","url":"https://static.okou.io/android-updates/releases/0.13.0/$digest.apk","notes":"A useful update"}"""
            stateFile.writeText(
                """{"installedVersion":"0.12.0","info":{"minimumSupportedVersion":null,"release":$previousRelease},"blocked":true,"minimum":"0.13.0","checkedAt":12345,"target":$previousRelease}""",
            )
            assertEquals(record, store.load())
            store.save(record)
            assertEquals(record, store.load())
            stateFile.writeText(stateFile.readText().replaceFirst("{", "{\"deferred\":\"0.13.0\","))
            assertEquals(record, store.load())
            stateFile.writeBytes(ByteArray(131_073))
            expectFailure<java.io.IOException>("Expected bounded read") { store.load() }
        }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun startupAfterUpgradeRemovesTheDownloadedApk() = runTest {
        val directory = files.newFolder()
        val release = updateRelease()
        val downloaded = File(directory, "${release.sha256}.apk").apply { writeText("APK") }
        val unrelated = File(directory, "unmanaged.apk").apply { writeText("keep") }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val store = FileUpdateStore(directory, dispatcher)
        store.save(UpdateRecord("0.12.0", target = release))
        val client =
            AndroidUpdateClient(
                ApplicationProvider.getApplicationContext(),
                "https://api.okou.ai/".toHttpUrl(),
                release.version,
                directory,
                dispatcher,
            )

        AppUpdates(client, store, release.version, 35, dispatcher).use { owner ->
            advanceUntilIdle()
            assertEquals(UpdateTransfer.Idle, owner.state.value.transfer)
            assertFalse(downloaded.exists())
            assertEquals("keep", unrelated.readText())
        }
    }

    private fun PackageInstaller.stage(packageName: String) =
        createSession(
            PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                setAppPackageName(packageName)
            },
        )

    @Test
    @Config(shadows = [UpdateSessionInfoShadow::class])
    fun recoveryReleasesInterruptedStagingEvenWhenTheCachedApkIsMissing() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val installer = context.packageManager.packageInstaller
        installer.stage(context.packageName)
        val submitted = installer.stage(context.packageName)
        val unrelated = installer.stage("com.example.other")
        val info = checkNotNull(installer.getSessionInfo(submitted))
        Shadow.extract<UpdateSessionInfoShadow>(info).submitted = true

        val release = updateRelease()
        AndroidUpdateClient(
                context,
                "https://api.okou.ai/".toHttpUrl(),
                "0.12.0",
                files.newFolder(),
            )
            .use { updater ->
                updater.initialize(release)
                assertNull(updater.recover(release))
                assertEquals(
                    setOf(submitted, unrelated),
                    installer.mySessions.map { it.sessionId }.toSet(),
                )
            }
    }

    @Test
    fun freshDownloadReleasesInterruptedStagingByTheFirstProgressUpdate() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val installer = context.packageManager.packageInstaller
        val interrupted = installer.stage(context.packageName)
        withUpdateServer { server, directory ->
            val release = releaseOn(server)
            server.enqueue(MockResponse().setBody("partial"))
            updateClient(server, directory, useServerArtifacts = true).use { updater ->
                updater.initialize(null)
                assertNotNull(installer.getSessionInfo(interrupted))
                var transferred = 0L
                assertUpdateFailure(UpdateProblem.Integrity, "Expected a truncated APK") {
                    updater.download(release) { bytes ->
                        assertNull(installer.getSessionInfo(interrupted))
                        transferred = bytes
                    }
                }
                assertEquals(7L, transferred)
            }
        }
    }

    @Test
    fun cachedPackageRequiresTheInstalledSigningIdentityAndVersion() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = files.newFolder()
        val bytes = "verified APK fixture".toByteArray()
        val digest =
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it)
            }
        val release =
            updateRelease()
                .copy(
                    size = bytes.size.toLong(),
                    sha256 = digest,
                    url = "https://static.okou.io/android-updates/releases/0.13.0/$digest.apk",
                )
        val file = File(directory, "$digest.apk").apply { writeBytes(bytes) }
        val previous = File(directory, "${"f".repeat(64)}.apk").apply { writeText("old APK") }
        fun setSigners(info: PackageInfo, signature: String) {
            val signers = arrayOf(Signature(signature))
            info.signingInfo = SigningInfo().apply { shadowOf(this).setSignatures(signers) }
        }
        val manager = shadowOf(context.packageManager)
        val flags =
            PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES.toLong())
        val installed = context.packageManager.getPackageInfo(context.packageName, flags)
        installed.longVersionCode = 401L
        setSigners(installed, "1234")
        manager.installPackage(installed)
        val archive =
            PackageInfo().apply {
                packageName = context.packageName
                versionName = "0.13.0"
                longVersionCode = 402L
                setSigners(this, "1234")
            }
        manager.setPackageArchiveInfo(file.path, archive)
        AndroidUpdateClient(context, "https://api.okou.ai/".toHttpUrl(), "0.12.0", directory).use {
            updater ->
            updater.initialize(release)
            assertFalse(previous.exists())
            assertEquals(file, updater.recover(release))
            archive.longVersionCode = installed.longVersionCode
            manager.setPackageArchiveInfo(file.path, archive)
            assertUpdateFailure(
                UpdateProblem.Identity,
                "Expected non-increasing APK code rejection",
            ) {
                updater.recover(release)
            }
            assertFalse(file.exists())
            file.writeBytes(bytes)
            archive.longVersionCode = 402L
            setSigners(archive, "5678")
            manager.setPackageArchiveInfo(file.path, archive)
            assertUpdateFailure(UpdateProblem.Identity, "Expected signer rejection") {
                updater.recover(release)
            }
            assertFalse(file.exists())
        }
    }

    @Test
    fun loopbackCleartextOriginsRequireExplicitOptIn() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val directory = files.newFolder()
        assertThrows(IllegalArgumentException::class.java) {
            AndroidUpdateClient(context, "http://127.0.0.1/".toHttpUrl(), "0.12.0", directory)
        }
        assertThrows(IllegalArgumentException::class.java) {
            AndroidUpdateClient(
                context,
                "https://api.okou.ai/".toHttpUrl(),
                "0.12.0",
                directory,
                artifactOrigin = "http://127.0.0.1/".toHttpUrl(),
            )
        }
    }

    private suspend fun withUpdateServer(block: suspend (MockWebServer, File) -> Unit): Unit =
        MockWebServer().use { server ->
            server.start()
            block(server, files.newFolder())
        }

    private fun updateClient(
        server: MockWebServer,
        directory: File,
        useServerArtifacts: Boolean = false,
    ) =
        if (useServerArtifacts) {
            AndroidUpdateClient(
                ApplicationProvider.getApplicationContext(),
                server.url("/"),
                "0.12.0",
                directory,
                artifactOrigin = server.url("/"),
                allowLoopbackCleartext = true,
            )
        } else {
            AndroidUpdateClient(
                ApplicationProvider.getApplicationContext(),
                server.url("/"),
                "0.12.0",
                directory,
                allowLoopbackCleartext = true,
            )
        }

    private fun releaseOn(server: MockWebServer) =
        updateRelease()
            .copy(
                url =
                    server.url("/android-updates/releases/0.13.0/${"a".repeat(64)}.apk").toString(),
            )

    private suspend fun assertUpdateFailure(
        problem: UpdateProblem,
        message: String,
        action: suspend () -> Any?,
    ) {
        try {
            val _ = action()
            fail(message)
        } catch (error: UpdateException) {
            assertEquals(problem, error.problem)
        }
    }

    private val blockedRecord = UpdateRecord("0.12.0", blocked = true, minimum = "0.13.0")

    private fun migrationDirs(): Pair<File, File> {
        val root = files.newFolder()
        return root.resolve("files/updates") to root.resolve("no_backup/updates")
    }

    private fun File.seedRecord(record: UpdateRecord = blockedRecord, name: String = "state.json") {
        assertTrue(isDirectory || mkdirs())
        resolve(name).writeText(Json.encodeToString(record))
    }

    @Test
    fun migratesLegacyStateAndBackupsAndPreservesExistingTargets() = runBlocking {
        // Migrates required decision and cleans disposable legacy APK/part files.
        val (legacy1, target1) = migrationDirs()
        legacy1.seedRecord()
        legacy1.resolve("old.apk").writeText("disposable APK")
        legacy1.resolve("unfinished.part").writeText("disposable transfer")
        assertEquals(blockedRecord, FileUpdateStore(target1, legacyDirectory = legacy1).load())
        assertFalse(legacy1.exists())
        assertEquals(blockedRecord, FileUpdateStore(target1).load())

        // Migrates a legacy atomic-file backup.
        val (legacy2, target2) = migrationDirs()
        legacy2.seedRecord(name = "state.json.bak")
        assertEquals(blockedRecord, FileUpdateStore(target2, legacyDirectory = legacy2).load())
        assertFalse(legacy2.exists())
        assertEquals(blockedRecord, FileUpdateStore(target2).load())

        // Existing target takes precedence and cleans legacy files.
        val (legacy3, target3) = migrationDirs()
        legacy3.seedRecord()
        val current = UpdateRecord("0.12.0", checkedAt = 1234)
        val store3 = FileUpdateStore(target3, legacyDirectory = legacy3)
        store3.save(current)
        assertEquals(current, store3.load())
        assertFalse(legacy3.exists())

        // Target backup takes precedence over legacy state.
        val (legacy4, target4) = migrationDirs()
        legacy4.seedRecord()
        val backedUp = UpdateRecord("0.12.0", checkedAt = 5678)
        target4.seedRecord(backedUp, name = "state.json.bak")
        assertEquals(backedUp, FileUpdateStore(target4, legacyDirectory = legacy4).load())
        assertFalse(legacy4.exists())
        assertEquals(backedUp, FileUpdateStore(target4).load())
    }

    @Test
    fun removesCorruptLegacyStateAndKeepsLegacyDecisionOnFailedCommit() = runBlocking {
        val (legacyCorrupt, targetCorrupt) = migrationDirs()
        assertTrue(legacyCorrupt.mkdirs())
        legacyCorrupt.resolve("state.json").writeText("""{"installedVersion":""")
        val store = FileUpdateStore(targetCorrupt, legacyDirectory = legacyCorrupt)
        assertNull(store.load())
        assertFalse(legacyCorrupt.exists())
        store.save(blockedRecord)
        assertEquals(blockedRecord, FileUpdateStore(targetCorrupt).load())

        val (legacyObstructed, targetObstructed) = migrationDirs()
        legacyObstructed.seedRecord()
        val obstruction = targetObstructed.resolve("state.json")
        assertTrue(obstruction.mkdirs())
        assertEquals(
            blockedRecord,
            FileUpdateStore(targetObstructed, legacyDirectory = legacyObstructed).load(),
        )
        assertTrue(legacyObstructed.resolve("state.json").isFile)

        assertTrue(obstruction.delete())
        assertEquals(
            blockedRecord,
            FileUpdateStore(targetObstructed, legacyDirectory = legacyObstructed).load(),
        )
        assertFalse(legacyObstructed.exists())
        assertEquals(blockedRecord, FileUpdateStore(targetObstructed).load())
    }
}
