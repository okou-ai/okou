@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.api.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.cancelAndJoinFixtureJobs
import ai.okou.android.settings.SettingsNotice as Notice
import kotlin.time.TimeSource
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import kotlinx.serialization.builtins.SetSerializer
import kotlinx.serialization.builtins.serializer
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder

internal class BuiltInToolsSettingsTest : BuiltInToolsSettingsFixture() {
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
        assertEquals(listOf(Notice.ToolSaveFailed), notices)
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
        assertEquals(listOf(Notice.ToolSaveUnconfirmed), notices)

        refreshAndRun()
        assertEquals(2, fixture.disabledReads)
        assertEquals(listOf(false), fixture.toolWrites)
        assertEquals(false, ui.enabled(webSearchTool))
        assertEquals(listOf(Notice.ToolSaveUnconfirmed), notices)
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
        assertEquals(listOf(Notice.ToolSaveFailed), notices)
    }
}

internal class BuiltInToolsRetryTest : BuiltInToolsSettingsFixture() {
    @Test
    fun foregroundPausesKeepTheDeadlineAndBudgetForEveryRead() {
        for (case in ReadRetryPause.cases) {
            toolsTest(open = false) {
                val attempts = showThrottled()
                val started = checkNotNull(ui.catalog.initialReadStartedAt)
                advance(case.pauseAtMillis)
                settings.setForeground(false)
                val beforePause = attempts.map { it.toList() }
                advance(case.resumeAtMillis - case.pauseAtMillis)
                assertEquals(beforePause, attempts)
                assertSame(started, ui.catalog.initialReadStartedAt)

                showAndRun()
                val untilFailure = case.expectedAttemptsMillis.last() - case.resumeAtMillis
                if (untilFailure > 0) assertSame(started, ui.catalog.initialReadStartedAt)
                advance(untilFailure)
                assertTrue(ui.catalog.initialFailure)
                assertTrue(ui.preferencesUnavailable)
                assertTrue(ui.imageUnavailable)
                assertTrue(ui.imagePlanUnavailable)
                advance(20_000)
                attempts.forEach { assertEquals(case.expectedAttemptsMillis, it) }
            }
        }
    }

    @Test
    fun overdueRetriesServeABillingChangeOnceOnForegroundReturn() =
        toolsTest(open = false) {
            val attempts = showThrottled()
            advance(1_000)
            settings.setForeground(false)
            advance(10_000)
            settings.invalidateBilling()
            runCurrent()
            assertEquals(List(4) { listOf(0L) }, attempts)

            fixture.catalogOverride = null
            fixture.disabledToolsOverride = null
            fixture.imageModelOverride = null
            val planReads = mutableListOf<Long>()
            fixture.paidModelsOverride = {
                planReads += testScheduler.currentTime
                false
            }
            showAndRun()
            assertEquals(fixture.families, ui.catalog.value)
            assertEquals(true, ui.enabled(webSearchTool))
            assertEquals(initialImage, ui.confirmedImage)
            assertEquals(false, ui.paidImageModelsAvailable)
            advance(20_000)
            assertEquals(listOf(11_000L), planReads)
        }

    @Test
    fun leavingThePausedPageGivesTheNextVisitAFreshBudget() =
        toolsTest(open = false) {
            val attempts = showThrottled()
            advance(1_000)
            settings.setForeground(false)
            settings.leaveSettings()
            assertNull(ui.catalog.initialReadStartedAt)
            showAndRun()
            advance(30_000)
            assertEquals(List(4) { listOf(0L, 1_000L, 10_000L, 19_000L) }, attempts)
            assertTrue(ui.catalog.initialFailure)
        }

    private fun ToolsEnv.showThrottled(): List<List<Long>> {
        val catalog = mutableListOf<Long>()
        val disabled = mutableListOf<Long>()
        val image = mutableListOf<Long>()
        val plan = mutableListOf<Long>()
        fun reject(attempts: MutableList<Long>): Nothing {
            attempts += testScheduler.currentTime
            throw httpError(429, retryAfter = ReadRetryPause.retryAfterSeconds)
        }
        fixture.catalogOverride = {
            catalog += testScheduler.currentTime
            throw HttpRejection(429, ReadRetryPause.retryAfterSeconds.toString(), null)
        }
        fixture.disabledToolsOverride = { reject(disabled) }
        fixture.imageModelOverride = { reject(image) }
        fixture.paidModelsOverride = { reject(plan) }
        showAndRun()
        return listOf(catalog, disabled, image, plan)
    }
}

internal class BuiltInToolsAccessTest : BuiltInToolsSettingsFixture() {
    @Test
    fun read403EvictsToolAndImagePreferencesFromMemoryAndDiskCache() =
        toolsTest(open = false, withCache = true) {
            fixture.disabledToolsOverride = { setOf(webSearchTool) }
            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable != null
                }
            runCurrent()
            assertEquals(setOf(webSearchTool), ui.disabled)
            assertEquals(initialImage, ui.confirmedImage)
            assertEquals(true, ui.paidImageModelsAvailable)
            assertEquals(setOf(webSearchTool), cachedDisabled()?.value)
            assertEquals(initialImage, cachedImage()?.value)

            fixture.disabledToolsOverride = { throw httpError(403) }
            fixture.imageModelOverride = { throw httpError(403) }
            settings.refresh()
            val evicted = settings.state.first { it.preferencesUnavailable && it.imageUnavailable }
            runCurrent()

            assertNull(evicted.disabled)
            assertTrue(evicted.preferencesUnavailable)
            assertNull(evicted.confirmedImage)
            assertTrue(evicted.imageUnavailable)
            assertNull(cachedDisabled())
            assertNull(cachedImage())
        }

    @Test
    fun readImagePlan403ClearsPaidFlagWhileKeepingUnrestrictedPreferencesUsable() =
        toolsTest(open = false) {
            fixture.disabledToolsOverride = { setOf(webSearchTool) }
            showAndRun()
            assertEquals(true, ui.paidImageModelsAvailable)
            assertFalse(ui.imagePlanUnavailable)

            fixture.paidModelsOverride = { throw httpError(403) }
            refreshAndRun()

            assertNull(ui.paidImageModelsAvailable)
            assertTrue(ui.imagePlanUnavailable)
            assertEquals(setOf(webSearchTool), ui.disabled)
            assertEquals(initialImage, ui.confirmedImage)
            assertFalse(ui.imageUnavailable)

            chooseAndRun(otherImage)
            assertTrue(fixture.imageWrites.isEmpty())
            val unrestricted = "bytedance-seed/seedream-5-5"
            chooseAndRun(unrestricted)
            assertEquals(listOf(unrestricted), fixture.imageWrites)
            assertEquals(unrestricted, ui.confirmedImage)
        }

    @Test
    fun write403EvictsToolAndImagePreferencesFromMemoryAndDiskCache() =
        toolsTest(open = false, withCache = true) {
            fixture.disabledToolsOverride = { setOf(webSearchTool) }
            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable != null
                }
            runCurrent()
            assertEquals(true, ui.enabled(imageGenerationTool))

            fixture.setEnabledOverride = { _, _ -> throw httpError(403) }
            fixture.selectImageOverride = { _ -> throw httpError(403) }

            settings.chooseImage(otherImage)
            val _ = settings.state.first { it.imageUnavailable && it.pendingImage == null }
            runCurrent()
            assertNull(ui.confirmedImage)
            assertNull(ui.pendingImage)
            assertTrue(ui.imageUnavailable)
            assertNull(cachedImage())
            assertEquals(listOf(Notice.ImageModelSaveFailed), notices)

            settings.toggle(webSearchTool, true)
            val _ = settings.state.first { it.preferencesUnavailable && it.savingTools.isEmpty() }
            runCurrent()
            assertNull(ui.disabled)
            assertTrue(ui.savingTools.isEmpty())
            assertTrue(ui.preferencesUnavailable)
            assertNull(cachedDisabled())
            assertEquals(listOf(Notice.ImageModelSaveFailed, Notice.ToolSaveFailed), notices)
        }
}

internal abstract class BuiltInToolsSettingsFixture {
    @get:Rule val temporary = TemporaryFolder()

    protected fun toolsTest(
        open: Boolean = true,
        catalogClock: TimeSource = TimeSource.Monotonic,
        withCache: Boolean = false,
        block: suspend ToolsEnv.() -> Unit,
    ) = runTest {
        val dir = if (withCache) temporary.newFolder() else null
        try {
            val cache = dir?.let {
                WorkspaceSettingsCache.create(backgroundScope) {
                    it.resolve("settings.preferences_pb")
                }
            }
            val fixture = ToolFixture()
            val notices = mutableListOf<Notice>()
            val sessionFailures = mutableListOf<Exception>()
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    fixture,
                    testIdentity,
                    cache = cache,
                    authorized = { true },
                    onSessionFailure = { sessionFailures += it },
                    catalogClock = catalogClock,
                    notice = { notices += it },
                )
            val env = ToolsEnv(this, fixture, settings, cache, notices, sessionFailures)
            if (open) env.showAndRun()
            env.block()
        } finally {
            if (withCache) cancelAndJoinFixtureJobs(listOf(backgroundScope.coroutineContext.job))
        }
    }

    protected class ToolsEnv(
        val scope: TestScope,
        val fixture: ToolFixture,
        val settings: BuiltInToolsSettings,
        private val cache: WorkspaceSettingsCache?,
        val notices: List<Notice>,
        val sessionFailures: List<Exception>,
    ) {
        suspend fun cachedDisabled() =
            checkNotNull(cache).load(testIdentity, "built-in-tools-disabled", disabledSerializer)

        suspend fun cachedImage() =
            checkNotNull(cache).load(testIdentity, "image-generation-model", String.serializer())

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
        var image = initialImage

        fun defaultDisabledTools() = disabled

        fun defaultImageModel() = image

        fun applyEnabled(id: String, enabled: Boolean): Boolean {
            disabled = if (enabled) disabled - id else disabled + id
            return enabled
        }

        fun applyImageModel(id: String): String {
            if (failImage) throw httpError(400)
            image = id
            if (loseImageResponse) throw httpError(503)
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

    companion object {
        val testIdentity = WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a")
        val disabledSerializer = SetSerializer(String.serializer())
        const val initialImage = "openai/gpt-image-2.6-sunburst"
        const val otherImage = "recraft/recraft-v4.1-vector"
        const val nanoBananaImage = "google/gemini-nano-banana-3"
        const val seedreamImage = "bytedance-seed/seedream-5-5"
    }
}
