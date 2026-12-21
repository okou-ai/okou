package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import java.io.IOException
import java.net.UnknownHostException
import java.nio.file.Files
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
internal abstract class BuiltInToolsSettingsTestFixture {
    protected fun httpError(code: Int) = ApiFailure.Http(code, null, null, null)

    protected fun toolsTest(
        open: Boolean = true,
        catalogClock: TimeSource = TimeSource.Monotonic,
        block: ToolsEnv.() -> Unit,
    ) = runTest {
        val fixture = ToolFixture()
        val notices = mutableListOf<SettingsNotice>()
        val sessionFailures = mutableListOf<Exception>()
        val settings =
            BuiltInToolsSettings(
                backgroundScope,
                fixture,
                testIdentity,
                cache = null,
                authorized = { true },
                onSessionFailure = { sessionFailures += it },
                nowMillis = System::currentTimeMillis,
                catalogClock = catalogClock,
                notice = { notices += it },
            )
        val env = ToolsEnv(this, fixture, settings, notices, sessionFailures)
        if (open) env.showAndRun()
        env.block()
    }

    protected inner class ToolsEnv(
        val scope: TestScope,
        val fixture: ToolFixture,
        val settings: BuiltInToolsSettings,
        val notices: List<SettingsNotice>,
        val sessionFailures: List<Exception>,
    ) {
        val ui
            get() = settings.state.value

        val testScheduler
            get() = scope.testScheduler

        fun runCurrent() = scope.runCurrent()

        fun advance(ms: Long) {
            scope.advanceTimeBy(ms)
            scope.runCurrent()
        }

        fun showAndRun() {
            settings.show()
            scope.runCurrent()
        }

        fun reopen() {
            settings.hidePage()
            showAndRun()
        }

        fun toggleAndRun(id: String, enabled: Boolean) {
            settings.toggle(id, enabled)
            scope.runCurrent()
        }

        fun chooseAndRun(id: String) {
            settings.chooseImage(id)
            scope.runCurrent()
        }

        fun refreshAndRun() {
            settings.refresh()
            scope.runCurrent()
        }

        fun <T> release(deferred: CompletableDeferred<T>, value: T) {
            val _ = deferred.complete(value)
            scope.runCurrent()
        }

        fun release(deferred: CompletableDeferred<Unit>) = release(deferred, Unit)
    }

    protected class ToolFixture : BuiltInToolsService {
        val families =
            listOf(DataToolFamily("finance", emptyMap()), DataToolFamily("social", emptyMap()))
        val imageWrites = mutableListOf<String>()
        val toolWrites = mutableListOf<Boolean>()
        var disabledReads = 0
            private set

        var imageReads = 0
            private set

        var failImage = false
        var loseImageResponse = false
        var paidModels = true
        var catalogOverride: (suspend () -> List<DataToolFamily>)? = null
        var disabledToolsOverride: (suspend () -> Set<String>)? = null
        var setEnabledOverride: (suspend (String, Boolean) -> Boolean)? = null
        var imageModelOverride: (suspend () -> String?)? = null
        var paidModelsOverride: (suspend () -> Boolean)? = null
        var selectImageOverride: (suspend (String) -> String)? = null
        private var disabled = emptySet<String>()
        private var image = initialImage

        fun defaultDisabledTools() = disabled

        fun defaultImageModel() = image

        fun applyEnabled(id: String, enabled: Boolean): Boolean {
            disabled = if (enabled) disabled - id else disabled + id
            return enabled
        }

        fun applyImageModel(id: String): String {
            if (failImage) throw ApiFailure.Http(400, null, null, null)
            image = id
            if (loseImageResponse) throw ApiFailure.Http(503, null, null, null)
            return image
        }

        override suspend fun catalog() = catalogOverride?.invoke() ?: families

        override suspend fun disabledTools(): Set<String> {
            disabledReads++
            return disabledToolsOverride?.invoke() ?: disabled
        }

        override suspend fun setEnabled(id: String, enabled: Boolean): Boolean {
            toolWrites += enabled
            return setEnabledOverride?.invoke(id, enabled) ?: applyEnabled(id, enabled)
        }

        override suspend fun imageModel(): String? {
            imageReads++
            val override = imageModelOverride
            return if (override != null) override() else image
        }

        override suspend fun paidImageModelsAvailable() = paidModelsOverride?.invoke() ?: paidModels

        override suspend fun selectImageModel(id: String): String {
            imageWrites += id
            return selectImageOverride?.invoke(id) ?: applyImageModel(id)
        }
    }

    protected companion object {
        val testIdentity = WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a")
        val disabledSerializer = SetSerializer(String.serializer())
        const val initialImage = "openai/gpt-image-2.6-sunburst"
        const val otherImage = "recraft/recraft-v4.1-vector"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class BuiltInToolsSettingsTest : BuiltInToolsSettingsTestFixture() {
    @Test
    fun catalogFeedbackFollowsTheVisibleReadAndPreservesConfirmedRows() {
        val clock = TestTimeSource()
        toolsTest(open = false, catalogClock = clock) {
            var catalog = CompletableDeferred<List<DataToolFamily>>()
            fixture.catalogOverride = { catalog.await() }
            showAndRun()
            assertFalse(ui.catalog.refreshing)
            assertEquals(true, ui.enabled(webSearchTool))
            val firstRead = checkNotNull(ui.catalog.initialReadStartedAt)
            settings.hidePage()
            assertNull(ui.catalog.initialReadStartedAt)
            showAndRun()
            assertTrue(checkNotNull(ui.catalog.initialReadStartedAt) !== firstRead)

            val _ = catalog.completeExceptionally(httpError(400))
            runCurrent()
            assertTrue(ui.catalog.initialFailure)
            assertNull(ui.catalog.initialReadStartedAt)
            assertNull(ui.catalog.refreshFailure)

            catalog = CompletableDeferred(fixture.families)
            reopen()
            assertEquals(fixture.families, ui.catalog.value)

            // Fresh re-entry revalidates silently while keeping confirmed rows visible.
            catalog = CompletableDeferred()
            reopen()
            assertEquals(fixture.families, ui.catalog.value)
            assertFalse(ui.catalog.refreshing)
            assertNull(ui.catalog.initialReadStartedAt)
            release(catalog, fixture.families)

            // Expiring while open keeps rows visible and shows refresh progress/failure.
            clock += 600_001.milliseconds
            catalog = CompletableDeferred()
            refreshAndRun()
            assertTrue(ui.catalog.refreshing)
            assertEquals(fixture.families, ui.catalog.value)
            val _ = catalog.completeExceptionally(httpError(400))
            runCurrent()
            assertEquals(fixture.families, ui.catalog.value)
            assertFalse(ui.catalog.refreshing)
            assertFalse(ui.catalog.initialFailure)
            assertNotNull(ui.catalog.refreshFailure)
            settings.hidePage()
            assertNull(ui.catalog.refreshFailure)

            // Re-entering after expiry discards the expired snapshot for cold first-read feedback.
            catalog = CompletableDeferred()
            showAndRun()
            assertNull(ui.catalog.value)
            assertFalse(ui.catalog.refreshing)
            assertNotNull(ui.catalog.initialReadStartedAt)
            val _ = catalog.completeExceptionally(httpError(400))
            runCurrent()
            assertNull(ui.catalog.value)
            assertTrue(ui.catalog.initialFailure)
            assertNull(ui.catalog.refreshFailure)

            catalog = CompletableDeferred(fixture.families.reversed())
            reopen()
            assertEquals(fixture.families.reversed(), ui.catalog.value)
            assertNull(ui.catalog.refreshFailure)
        }
    }

    @Test
    fun catalogRetriesNetworkIoWithoutReportingSessionFailure() =
        toolsTest(open = false) {
            val attempts = mutableListOf<Long>()
            fixture.catalogOverride = {
                attempts += testScheduler.currentTime
                if (attempts.size == 1) throw IOException("Catalog read timed out")
                fixture.families
            }
            showAndRun()
            val startedAt = checkNotNull(ui.catalog.initialReadStartedAt)
            assertEquals(listOf(0L), attempts)
            advance(2_999L)
            assertEquals(listOf(0L), attempts)
            assertTrue(ui.catalog.initialReadStartedAt === startedAt)
            advance(1L)
            assertEquals(listOf(0L, 3_000L), attempts)
            assertEquals(fixture.families, ui.catalog.value)
            assertNull(ui.catalog.initialReadStartedAt)
            assertTrue(sessionFailures.isEmpty())
        }

    @Test
    fun catalogUsesServerOrderAndDisablingImageGenerationPreservesTheModel() =
        toolsTest(open = false) {
            assertNull(ui.catalog.value)
            showAndRun()
            assertEquals(fixture.families, ui.catalog.value)
            assertEquals(initialImage, ui.displayedImage)

            toggleAndRun(imageGenerationTool, false)
            assertEquals(false, ui.enabled(imageGenerationTool))
            chooseAndRun(otherImage)
            assertEquals(initialImage, ui.displayedImage)
            assertTrue(fixture.imageWrites.isEmpty())

            toggleAndRun(imageGenerationTool, true)
            assertEquals(true, ui.enabled(imageGenerationTool))
            assertEquals(initialImage, ui.displayedImage)
        }

    @Test
    fun freeWorkspaceUsesTheEffectiveDefaultAndPreservesTheSavedPaidModel() =
        toolsTest(open = false) {
            fixture.paidModels = false
            showAndRun()
            assertEquals(initialImage, ui.confirmedImage)
            assertEquals("google/gemini-nano-banana-3", ui.displayedImage)

            chooseAndRun(otherImage)
            assertTrue(fixture.imageWrites.isEmpty())

            fixture.paidModels = true
            refreshAndRun()
            assertEquals(initialImage, ui.displayedImage)
            assertTrue(fixture.imageWrites.isEmpty())
        }

    @Test
    fun billingFailureStillAllowsUnrestrictedImageChoices() =
        toolsTest(open = false) {
            fixture.paidModelsOverride = { throw httpError(403) }
            showAndRun()
            assertNull(ui.paidImageModelsAvailable)
            assertTrue(ui.imagePlanUnavailable)
            chooseAndRun(otherImage)
            assertTrue(fixture.imageWrites.isEmpty())

            val unrestricted = "bytedance-seed/seedream-5-5"
            chooseAndRun(unrestricted)
            assertEquals(listOf(unrestricted), fixture.imageWrites)
            assertEquals(unrestricted, ui.confirmedImage)
        }

    @Test
    fun rejectedImageChoiceRollsBackAndCanBeRetried() = toolsTest {
        fixture.failImage = true
        settings.chooseImage(otherImage)
        assertEquals(otherImage, ui.displayedImage)
        assertEquals(initialImage, ui.confirmedImage)
        runCurrent()
        assertEquals(initialImage, ui.displayedImage)
        assertNull(ui.pendingImage)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)

        fixture.failImage = false
        chooseAndRun(otherImage)
        assertEquals(listOf(otherImage, otherImage), fixture.imageWrites)
        assertEquals(otherImage, ui.confirmedImage)
        assertNull(ui.pendingImage)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)

        fixture.failImage = true
        settings.chooseImage(initialImage)
        settings.leaveSettings()
        showAndRun()
        assertEquals(otherImage, ui.displayedImage)
        assertNull(ui.pendingImage)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)
    }

    @Test
    fun lostImageWriteResponseRollsBackUntilNormalRefresh() = toolsTest {
        fixture.loseImageResponse = true
        chooseAndRun(otherImage)
        assertEquals(listOf(otherImage), fixture.imageWrites)
        assertEquals(initialImage, ui.confirmedImage)
        assertNull(ui.pendingImage)
        refreshAndRun()
        assertEquals(otherImage, ui.confirmedImage)
        assertEquals(listOf(otherImage), fixture.imageWrites)
    }

    @Test
    fun reconnectRefreshesMemberSettingsWhileTheCatalogIsStillLoading() =
        toolsTest(open = false) {
            val catalog = CompletableDeferred<List<DataToolFamily>>()
            var online = false
            fixture.catalogOverride = { catalog.await() }
            fixture.disabledToolsOverride = {
                if (!online) throw ApiFailure.Network(UnknownHostException())
                fixture.defaultDisabledTools()
            }
            fixture.imageModelOverride = {
                if (!online) throw ApiFailure.Network(UnknownHostException())
                fixture.defaultImageModel()
            }
            showAndRun()
            advance(6_000)
            assertNull(ui.enabled(webSearchTool))
            assertNull(ui.displayedImage)

            online = true
            refreshAndRun()
            assertEquals(true, ui.enabled(webSearchTool))
            assertEquals(initialImage, ui.displayedImage)
            assertNull(ui.catalog.value)
        }

    @Test
    fun reopeningDuringAToolSaveRefreshesTheOtherTogglesAfterTheSave() = toolsTest {
        val pending = CompletableDeferred<Unit>()
        fixture.setEnabledOverride = { id, enabled ->
            pending.await()
            fixture.applyEnabled(id, enabled)
        }
        toggleAndRun(webSearchTool, false)
        settings.hidePage()
        val _ = fixture.applyEnabled(imageGenerationTool, false)
        showAndRun()

        release(pending)
        assertEquals(false, ui.enabled(webSearchTool))
        assertEquals(false, ui.enabled(imageGenerationTool))
    }

    @Test
    fun overlappingRejectedImageChoiceAndDisableRestoreIndependentValues() = toolsTest {
        val modelSave = CompletableDeferred<Unit>()
        val toolSave = CompletableDeferred<Unit>()
        fixture.selectImageOverride = {
            modelSave.await()
            throw httpError(400)
        }
        fixture.setEnabledOverride = { _, _ ->
            toolSave.await()
            throw httpError(400)
        }
        settings.chooseImage(otherImage)
        toggleAndRun(imageGenerationTool, false)

        release(modelSave)
        release(toolSave)
        assertEquals(true, ui.enabled(imageGenerationTool))
        assertEquals(initialImage, ui.confirmedImage)
        assertEquals(initialImage, ui.displayedImage)
        assertNull(ui.pendingImage)
    }

    @Test
    fun pendingImageWriteSendsOnlyTheLatestChoiceAfterConfirmation() = toolsTest {
        val pending = CompletableDeferred<Unit>()
        fixture.selectImageOverride = { id ->
            if (id == otherImage) pending.await()
            fixture.applyImageModel(id)
        }
        chooseAndRun(otherImage)
        settings.chooseImage("google/gemini-nano-banana-3")
        settings.chooseImage(initialImage)
        assertEquals(listOf(otherImage), fixture.imageWrites)
        assertEquals(initialImage, ui.displayedImage)

        release(pending)
        assertEquals(listOf(otherImage, initialImage), fixture.imageWrites)
        assertEquals(initialImage, ui.confirmedImage)
        assertNull(ui.pendingImage)
    }

    @Test
    fun aNewerImageChoiceFollowsAnAmbiguousWriteWithoutReadingBack() = toolsTest {
        val gate = CompletableDeferred<Unit>()
        fixture.selectImageOverride = { id ->
            if (id == otherImage) {
                val _ = fixture.applyImageModel(id)
                gate.await()
                throw httpError(503)
            }
            fixture.applyImageModel(id)
        }
        chooseAndRun(otherImage)
        settings.chooseImage("google/gemini-nano-banana-3")
        release(gate)

        assertEquals(listOf(otherImage, "google/gemini-nano-banana-3"), fixture.imageWrites)
        assertEquals("google/gemini-nano-banana-3", ui.confirmedImage)
        assertEquals(1, fixture.imageReads)
        assertNull(ui.pendingImage)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun pendingToolChangeOnlySendsTheLatestChoiceAfterConfirmation() = toolsTest {
        val pending = CompletableDeferred<Unit>()
        fixture.setEnabledOverride = { id, enabled ->
            pending.await()
            fixture.applyEnabled(id, enabled)
        }
        toggleAndRun(webSearchTool, false)
        settings.toggle(webSearchTool, true)
        settings.toggle(webSearchTool, false)
        settings.toggle(webSearchTool, true)
        assertEquals(true, ui.enabled(webSearchTool))
        assertEquals(listOf(false), fixture.toolWrites)

        release(pending)
        assertEquals(listOf(false, true), fixture.toolWrites)
        assertEquals(true, ui.enabled(webSearchTool))
        assertTrue(ui.savingTools.isEmpty())
        assertTrue(webSearchTool !in fixture.defaultDisabledTools())
    }

    @Test
    fun aNewerToolChoiceFollowsAnUndocumentedConflictWithoutReadingBack() = toolsTest {
        val loseResponse = CompletableDeferred<Unit>()
        fixture.setEnabledOverride = { id, enabled ->
            if (!enabled) {
                val _ = fixture.applyEnabled(id, enabled)
                loseResponse.await()
                throw httpError(409)
            }
            fixture.applyEnabled(id, enabled)
        }
        toggleAndRun(webSearchTool, false)
        settings.toggle(webSearchTool, true)
        release(loseResponse)

        assertEquals(listOf(false, true), fixture.toolWrites)
        assertEquals(true, ui.enabled(webSearchTool))
        assertTrue(ui.savingTools.isEmpty())
        assertTrue(webSearchTool !in fixture.defaultDisabledTools())
        assertTrue(notices.isEmpty())
    }

    @Test
    fun latestChoiceInAReopenedSettingsVisitReceivesItsSaveFailure() = toolsTest {
        val gate = CompletableDeferred<Unit>()
        fixture.setEnabledOverride = { _, enabled ->
            if (enabled) throw httpError(400)
            gate.await()
            throw httpError(503)
        }
        toggleAndRun(webSearchTool, false)

        settings.leaveSettings()
        settings.show()
        settings.toggle(webSearchTool, true)
        assertEquals(true, ui.enabled(webSearchTool))
        assertTrue(webSearchTool in ui.savingTools)
        assertTrue(notices.isEmpty())

        release(gate)

        assertEquals(true, ui.enabled(webSearchTool))
        assertTrue(ui.savingTools.isEmpty())
        assertEquals(listOf(SettingsNotice.ToolSaveFailed), notices)
    }

    @Test
    fun ambiguousToolSaveRollsBackAndReportsUncertainty() = toolsTest {
        fixture.setEnabledOverride = { id, enabled ->
            val _ = fixture.applyEnabled(id, enabled)
            throw httpError(503)
        }
        toggleAndRun(webSearchTool, false)
        assertEquals(1, fixture.disabledReads)
        assertEquals(listOf(false), fixture.toolWrites)
        assertTrue(ui.savingTools.isEmpty())
        assertEquals(true, ui.enabled(webSearchTool))
        assertEquals(listOf(SettingsNotice.ToolSaveUnconfirmed), notices)

        refreshAndRun()
        assertEquals(2, fixture.disabledReads)
        assertEquals(listOf(false), fixture.toolWrites)
        assertEquals(false, ui.enabled(webSearchTool))
        assertEquals(listOf(SettingsNotice.ToolSaveUnconfirmed), notices)
    }

    @Test
    fun rejectedToolWriteRestoresTheConfirmedValueAndReportsFailure() = toolsTest {
        var settingsWriteRejected = false
        fixture.disabledToolsOverride = {
            if (settingsWriteRejected) throw httpError(400)
            fixture.defaultDisabledTools()
        }
        fixture.setEnabledOverride = { _, _ ->
            settingsWriteRejected = true
            throw httpError(400)
        }
        settings.toggle(webSearchTool, false)
        assertEquals(false, ui.enabled(webSearchTool))
        runCurrent()

        assertTrue(ui.savingTools.isEmpty())
        assertEquals(true, ui.enabled(webSearchTool))
        assertEquals(listOf(SettingsNotice.ToolSaveFailed), notices)
    }

    @Test
    fun read403EvictsToolAndImagePreferencesFromMemoryAndDiskCache() = runTest {
        val dir = Files.createTempDirectory("built-in-tools-read-403").toFile()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("settings.preferences_pb")
                }
            val service = ToolFixture().apply { disabledToolsOverride = { setOf(webSearchTool) } }
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    testIdentity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    catalogClock = TimeSource.Monotonic,
                    notice = {},
                )

            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable != null
                }
            runCurrent()
            assertEquals(setOf(webSearchTool), settings.state.value.disabled)
            assertEquals(initialImage, settings.state.value.confirmedImage)
            assertEquals(true, settings.state.value.paidImageModelsAvailable)
            assertEquals(
                setOf(webSearchTool),
                cache.load(testIdentity, "built-in-tools-disabled", disabledSerializer)?.value,
            )
            assertEquals(
                initialImage,
                cache.load(testIdentity, "image-generation-model", String.serializer())?.value,
            )

            service.disabledToolsOverride = { throw ApiFailure.Http(403, null, null, null) }
            service.imageModelOverride = { throw ApiFailure.Http(403, null, null, null) }
            settings.refresh()
            val evicted = settings.state.first { it.preferencesUnavailable && it.imageUnavailable }
            runCurrent()

            assertNull(evicted.disabled)
            assertTrue(evicted.preferencesUnavailable)
            assertNull(evicted.confirmedImage)
            assertTrue(evicted.imageUnavailable)
            assertNull(cache.load(testIdentity, "built-in-tools-disabled", disabledSerializer))
            assertNull(cache.load(testIdentity, "image-generation-model", String.serializer()))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun readImagePlan403ClearsPaidFlagWhileKeepingUnrestrictedPreferencesUsable() =
        toolsTest(open = false) {
            fixture.disabledToolsOverride = { setOf(webSearchTool) }
            showAndRun()
            assertEquals(true, ui.paidImageModelsAvailable)
            assertFalse(ui.imagePlanUnavailable)

            fixture.paidModelsOverride = { throw ApiFailure.Http(403, null, null, null) }
            refreshAndRun()

            assertNull(ui.paidImageModelsAvailable)
            assertTrue(ui.imagePlanUnavailable)
            assertEquals(setOf(webSearchTool), ui.disabled)
            assertEquals(initialImage, ui.confirmedImage)
            assertFalse(ui.imageUnavailable)
        }

    @Test
    fun write403EvictsToolAndImagePreferencesFromMemoryAndDiskCache() = runTest {
        val dir = Files.createTempDirectory("built-in-tools-write-403").toFile()
        try {
            val cache =
                WorkspaceSettingsCache.create(backgroundScope) {
                    dir.resolve("settings.preferences_pb")
                }
            val notices = mutableListOf<SettingsNotice>()
            val service = ToolFixture().apply { disabledToolsOverride = { setOf(webSearchTool) } }
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    testIdentity,
                    cache,
                    authorized = { true },
                    onSessionFailure = {},
                    catalogClock = TimeSource.Monotonic,
                    notice = { notices += it },
                )

            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable != null
                }
            runCurrent()
            assertEquals(true, settings.state.value.enabled(imageGenerationTool))

            service.setEnabledOverride = { _, _ -> throw ApiFailure.Http(403, null, null, null) }
            service.selectImageOverride = { _ -> throw ApiFailure.Http(403, null, null, null) }

            settings.chooseImage(otherImage)
            val _ = settings.state.first { it.imageUnavailable && it.pendingImage == null }
            runCurrent()
            assertNull(settings.state.value.confirmedImage)
            assertNull(settings.state.value.pendingImage)
            assertTrue(settings.state.value.imageUnavailable)
            assertNull(cache.load(testIdentity, "image-generation-model", String.serializer()))
            assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)

            settings.toggle(webSearchTool, true)
            val _ = settings.state.first { it.preferencesUnavailable && it.savingTools.isEmpty() }
            runCurrent()
            assertNull(settings.state.value.disabled)
            assertTrue(settings.state.value.savingTools.isEmpty())
            assertTrue(settings.state.value.preferencesUnavailable)
            assertNull(cache.load(testIdentity, "built-in-tools-disabled", disabledSerializer))
            assertEquals(
                listOf(SettingsNotice.ImageModelSaveFailed, SettingsNotice.ToolSaveFailed),
                notices,
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class BuiltInToolsReadLifecycleTest : BuiltInToolsSettingsTestFixture() {
    @Test
    fun billingRealtimeInvalidationPreservesInFlightCatalogAndCoalescesImagePlan() =
        toolsTest(open = false) {
            val catalogGate = CompletableDeferred<List<DataToolFamily>>()
            var catalogCalls = 0
            var paidCalls = 0
            val firstPaidGate = CompletableDeferred<Boolean>()
            fixture.catalogOverride = {
                catalogCalls++
                catalogGate.await()
            }
            fixture.paidModelsOverride = {
                if (++paidCalls == 1) firstPaidGate.await() else false
            }

            showAndRun()
            assertEquals(1, catalogCalls)
            assertEquals(1, paidCalls)

            // Billing realtime invalidation must not cancel the in-flight catalog read and must
            // coalesce a trailing paidImageModelsAvailable read.
            settings.invalidateRealtime(billing = true, resync = false)
            runCurrent()
            assertEquals(1, catalogCalls)
            assertEquals(1, paidCalls)

            release(firstPaidGate, true)
            assertEquals(1, catalogCalls)
            assertEquals(2, paidCalls)
            assertEquals(false, ui.paidImageModelsAvailable)

            // Redundant show() while already visible and foreground coalesces instead of
            // cancelling.
            settings.show()
            runCurrent()
            assertEquals(1, catalogCalls)
            release(catalogGate, fixture.families)
            assertEquals(2, catalogCalls)
            assertEquals(fixture.families, ui.catalog.value)
        }

    @Test
    fun overlappingRefreshPreservesInitialReadTimingCoalescesTrailingReadAndStopsOn403() =
        toolsTest(open = false) {
            val firstCatalogGate = CompletableDeferred<List<DataToolFamily>>()
            var catalogCalls = 0
            var catalogCancelled = false
            val updatedFamilies = fixture.families.reversed()
            fixture.catalogOverride = {
                if (++catalogCalls == 1) {
                    try {
                        firstCatalogGate.await()
                    } catch (error: CancellationException) {
                        catalogCancelled = true
                        throw error
                    }
                } else {
                    updatedFamilies
                }
            }

            showAndRun()
            assertEquals(1, catalogCalls)
            val initialStartedAt = checkNotNull(ui.catalog.initialReadStartedAt)

            // Overlapping refresh() calls must preserve the in-flight cold read and its skeleton
            // timing mark, then coalesce into exactly one trailing read.
            refreshAndRun()
            refreshAndRun()
            assertFalse(catalogCancelled)
            assertEquals(1, catalogCalls)
            assertTrue(ui.catalog.initialReadStartedAt === initialStartedAt)

            release(firstCatalogGate, fixture.families)
            assertFalse(catalogCancelled)
            assertEquals(2, catalogCalls)
            assertEquals(updatedFamilies, ui.catalog.value)
            assertNull(ui.catalog.initialReadStartedAt)

            // 403 on catalog and image plan clears any queued refresh rerun.
            val deniedCatalogGate = CompletableDeferred<Unit>()
            val deniedPlanGate = CompletableDeferred<Unit>()
            var paidCalls = 0
            fixture.catalogOverride = {
                catalogCalls++
                deniedCatalogGate.await()
                throw httpError(403)
            }
            fixture.paidModelsOverride = {
                paidCalls++
                deniedPlanGate.await()
                throw httpError(403)
            }

            refreshAndRun()
            assertEquals(3, catalogCalls)
            assertEquals(1, paidCalls)
            refreshAndRun()

            release(deniedCatalogGate)
            release(deniedPlanGate)
            assertEquals(3, catalogCalls)
            assertEquals(1, paidCalls)
            assertNull(ui.catalog.value)
            assertTrue(ui.catalog.initialFailure)
            assertNull(ui.paidImageModelsAvailable)
            assertTrue(ui.imagePlanUnavailable)
        }
}
