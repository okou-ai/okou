package ai.okou.android.settings

import ai.okou.android.api.ApiFailure
import ai.okou.android.auth.WorkspaceIdentity
import java.io.IOException
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BuiltInToolsSettingsTest {
    @Test
    fun catalogFeedbackFollowsTheVisibleReadAndPreservesConfirmedRows() = runTest {
        var catalog = CompletableDeferred<List<DataToolFamily>>()
        val clock = TestTimeSource()
        val fixture = ToolFixture().apply { catalogOverride = { catalog.await() } }
        val settings = openedModel(fixture, catalogClock = clock)
        assertFalse(settings.state.value.catalog.refreshing)
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        val firstRead = checkNotNull(settings.state.value.catalog.initialReadStartedAt)
        settings.hidePage()
        assertNull(settings.state.value.catalog.initialReadStartedAt)
        settings.show()
        runCurrent()
        assertTrue(checkNotNull(settings.state.value.catalog.initialReadStartedAt) !== firstRead)

        catalog.completeExceptionally(httpError(400))
        runCurrent()
        assertTrue(settings.state.value.catalog.initialFailure)
        assertNull(settings.state.value.catalog.initialReadStartedAt)
        assertNull(settings.state.value.catalog.refreshFailure)

        catalog = CompletableDeferred(fixture.families)
        reopen(settings)
        assertEquals(fixture.families, settings.state.value.catalog.value)

        // Fresh re-entry revalidates silently while keeping confirmed rows visible.
        catalog = CompletableDeferred()
        reopen(settings)
        assertEquals(fixture.families, settings.state.value.catalog.value)
        assertFalse(settings.state.value.catalog.refreshing)
        assertNull(settings.state.value.catalog.initialReadStartedAt)
        catalog.complete(fixture.families)
        runCurrent()

        // Expiring while open keeps rows visible and shows refresh progress/failure.
        clock += 600_001.milliseconds
        catalog = CompletableDeferred()
        settings.refresh()
        runCurrent()
        assertTrue(settings.state.value.catalog.refreshing)
        assertEquals(fixture.families, settings.state.value.catalog.value)
        catalog.completeExceptionally(httpError(400))
        runCurrent()
        assertEquals(fixture.families, settings.state.value.catalog.value)
        assertFalse(settings.state.value.catalog.refreshing)
        assertFalse(settings.state.value.catalog.initialFailure)
        assertNotNull(settings.state.value.catalog.refreshFailure)
        settings.hidePage()
        assertNull(settings.state.value.catalog.refreshFailure)

        // Re-entering after expiry discards the expired snapshot for cold first-read feedback.
        catalog = CompletableDeferred()
        settings.show()
        runCurrent()
        assertNull(settings.state.value.catalog.value)
        assertFalse(settings.state.value.catalog.refreshing)
        assertNotNull(settings.state.value.catalog.initialReadStartedAt)
        catalog.completeExceptionally(httpError(400))
        runCurrent()
        assertNull(settings.state.value.catalog.value)
        assertTrue(settings.state.value.catalog.initialFailure)
        assertNull(settings.state.value.catalog.refreshFailure)

        catalog = CompletableDeferred(fixture.families.reversed())
        reopen(settings)
        assertEquals(fixture.families.reversed(), settings.state.value.catalog.value)
        assertNull(settings.state.value.catalog.refreshFailure)
    }

    @Test
    fun catalogRetriesNetworkIoWithoutReportingSessionFailure() = runTest {
        val attempts = mutableListOf<Long>()
        val sessionFailures = mutableListOf<Exception>()
        val fixture = ToolFixture()
        fixture.catalogOverride = {
            attempts += testScheduler.currentTime
            if (attempts.size == 1) throw IOException("Catalog read timed out")
            fixture.families
        }
        val settings = openedModel(fixture, onSessionFailure = { sessionFailures += it })
        val startedAt = checkNotNull(settings.state.value.catalog.initialReadStartedAt)
        assertEquals(listOf(0L), attempts)
        advanceTimeBy(2_999L)
        runCurrent()
        assertEquals(listOf(0L), attempts)
        assertTrue(settings.state.value.catalog.initialReadStartedAt === startedAt)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(listOf(0L, 3_000L), attempts)
        assertEquals(fixture.families, settings.state.value.catalog.value)
        assertNull(settings.state.value.catalog.initialReadStartedAt)
        assertTrue(sessionFailures.isEmpty())
    }

    @Test
    fun catalogUsesServerOrderAndDisablingImageGenerationPreservesTheModel() = runTest {
        val service = ToolFixture()
        val settings = model(service)
        assertNull(settings.state.value.catalog.value)
        settings.show()
        runCurrent()
        assertEquals(service.families, settings.state.value.catalog.value)
        assertEquals(initialImage, settings.state.value.displayedImage)

        settings.toggle(imageGenerationTool, false)
        runCurrent()
        assertEquals(false, settings.state.value.enabled(imageGenerationTool))
        settings.chooseImage(otherImage)
        runCurrent()
        assertEquals(initialImage, settings.state.value.displayedImage)
        assertTrue(service.imageWrites.isEmpty())

        settings.toggle(imageGenerationTool, true)
        runCurrent()
        assertEquals(true, settings.state.value.enabled(imageGenerationTool))
        assertEquals(initialImage, settings.state.value.displayedImage)
    }

    @Test
    fun freeWorkspaceUsesTheEffectiveDefaultAndPreservesTheSavedPaidModel() = runTest {
        val service = ToolFixture().apply { paidModels = false }
        val settings = openedModel(service)
        assertEquals(initialImage, settings.state.value.confirmedImage)
        assertEquals("gpt-image-2", settings.state.value.displayedImage)

        settings.chooseImage(otherImage)
        runCurrent()
        assertTrue(service.imageWrites.isEmpty())

        service.paidModels = true
        settings.refresh()
        runCurrent()
        assertEquals(initialImage, settings.state.value.displayedImage)
        assertTrue(service.imageWrites.isEmpty())
    }

    @Test
    fun billingFailureStillAllowsUnrestrictedImageChoices() = runTest {
        val fixture = ToolFixture().apply { paidModelsOverride = { throw httpError(403) } }
        val settings = openedModel(fixture)
        assertNull(settings.state.value.paidImageModelsAvailable)
        assertTrue(settings.state.value.imagePlanUnavailable)
        settings.chooseImage(otherImage)
        runCurrent()
        assertTrue(fixture.imageWrites.isEmpty())

        val unrestricted = "bytedance-seed/seedream-5-5"
        settings.chooseImage(unrestricted)
        runCurrent()
        assertEquals(listOf(unrestricted), fixture.imageWrites)
        assertEquals(unrestricted, settings.state.value.confirmedImage)
    }

    @Test
    fun rejectedImageChoiceRollsBackAndCanBeRetried() = runTest {
        val service = ToolFixture().apply { failImage = true }
        val notices = mutableListOf<SettingsNotice>()
        val settings = openedModel(service, notice = { notices += it })

        settings.chooseImage(otherImage)
        assertEquals(otherImage, settings.state.value.displayedImage)
        assertEquals(initialImage, settings.state.value.confirmedImage)
        runCurrent()
        assertEquals(initialImage, settings.state.value.displayedImage)
        assertNull(settings.state.value.pendingImage)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)

        service.failImage = false
        settings.chooseImage(otherImage)
        runCurrent()
        assertEquals(listOf(otherImage, otherImage), service.imageWrites)
        assertEquals(otherImage, settings.state.value.confirmedImage)
        assertNull(settings.state.value.pendingImage)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)

        service.failImage = true
        settings.chooseImage(initialImage)
        settings.leaveSettings()
        settings.show()
        runCurrent()
        assertEquals(otherImage, settings.state.value.displayedImage)
        assertNull(settings.state.value.pendingImage)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)
    }

    @Test
    fun lostImageWriteResponseRollsBackUntilNormalRefresh() = runTest {
        val service = ToolFixture().apply { loseImageResponse = true }
        val settings = openedModel(service)

        settings.chooseImage(otherImage)
        runCurrent()
        assertEquals(listOf(otherImage), service.imageWrites)
        assertEquals(initialImage, settings.state.value.confirmedImage)
        assertNull(settings.state.value.pendingImage)
        settings.refresh()
        runCurrent()
        assertEquals(otherImage, settings.state.value.confirmedImage)
        assertEquals(listOf(otherImage), service.imageWrites)
    }

    @Test
    fun reconnectRefreshesMemberSettingsWhileTheCatalogIsStillLoading() = runTest {
        val catalog = CompletableDeferred<List<DataToolFamily>>()
        var online = false
        val fixture = ToolFixture()
        fixture.catalogOverride = { catalog.await() }
        fixture.disabledToolsOverride = {
            if (!online) throw ApiFailure.Network(UnknownHostException())
            fixture.defaultDisabledTools()
        }
        fixture.imageModelOverride = {
            if (!online) throw ApiFailure.Network(UnknownHostException())
            fixture.defaultImageModel()
        }
        val settings = openedModel(fixture)
        advanceTimeBy(6_000)
        runCurrent()
        assertNull(settings.state.value.enabled(webSearchTool))
        assertNull(settings.state.value.displayedImage)

        online = true
        settings.refresh()
        runCurrent()
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertEquals(initialImage, settings.state.value.displayedImage)
        assertNull(settings.state.value.catalog.value)
    }

    @Test
    fun reopeningDuringAToolSaveRefreshesTheOtherTogglesAfterTheSave() = runTest {
        val pending = CompletableDeferred<Unit>()
        val fixture = ToolFixture()
        fixture.setEnabledOverride = { id, enabled ->
            pending.await()
            fixture.applyEnabled(id, enabled)
        }
        val settings = openedModel(fixture)
        settings.toggle(webSearchTool, false)
        runCurrent()
        settings.hidePage()
        fixture.applyEnabled(imageGenerationTool, false)
        settings.show()
        runCurrent()

        pending.complete(Unit)
        runCurrent()
        assertEquals(false, settings.state.value.enabled(webSearchTool))
        assertEquals(false, settings.state.value.enabled(imageGenerationTool))
    }

    @Test
    fun overlappingRejectedImageChoiceAndDisableRestoreIndependentValues() = runTest {
        val modelSave = CompletableDeferred<Unit>()
        val toolSave = CompletableDeferred<Unit>()
        val fixture =
            ToolFixture().apply {
                selectImageOverride = {
                    modelSave.await()
                    throw httpError(400)
                }
                setEnabledOverride = { _, _ ->
                    toolSave.await()
                    throw httpError(400)
                }
            }
        val settings = openedModel(fixture)
        settings.chooseImage(otherImage)
        settings.toggle(imageGenerationTool, false)
        runCurrent()

        modelSave.complete(Unit)
        runCurrent()
        toolSave.complete(Unit)
        runCurrent()
        assertEquals(true, settings.state.value.enabled(imageGenerationTool))
        assertEquals(initialImage, settings.state.value.confirmedImage)
        assertEquals(initialImage, settings.state.value.displayedImage)
        assertNull(settings.state.value.pendingImage)
    }

    @Test
    fun pendingImageWriteSendsOnlyTheLatestChoiceAfterConfirmation() = runTest {
        val pending = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val fixture = ToolFixture()
        fixture.selectImageOverride = { id ->
            writes += id
            if (id == otherImage) pending.await()
            fixture.applyImageModel(id)
        }
        val settings = openedModel(fixture)
        settings.chooseImage(otherImage)
        runCurrent()
        settings.chooseImage("gpt-image-2")
        settings.chooseImage(initialImage)
        assertEquals(listOf(otherImage), writes)
        assertEquals(initialImage, settings.state.value.displayedImage)

        pending.complete(Unit)
        runCurrent()
        assertEquals(listOf(otherImage, initialImage), writes)
        assertEquals(initialImage, settings.state.value.confirmedImage)
        assertNull(settings.state.value.pendingImage)
    }

    @Test
    fun aNewerImageChoiceFollowsAnAmbiguousWriteWithoutReadingBack() = runTest {
        val release = CompletableDeferred<Unit>()
        var reads = 0
        val writes = mutableListOf<String>()
        val notices = mutableListOf<SettingsNotice>()
        val fixture = ToolFixture()
        fixture.imageModelOverride = {
            reads++
            fixture.defaultImageModel()
        }
        fixture.selectImageOverride = { id ->
            writes += id
            if (id == otherImage) {
                fixture.applyImageModel(id)
                release.await()
                throw httpError(503)
            }
            fixture.applyImageModel(id)
        }
        val settings = openedModel(fixture, notice = { notices += it })
        settings.chooseImage(otherImage)
        runCurrent()
        settings.chooseImage("gpt-image-2")
        release.complete(Unit)
        runCurrent()

        assertEquals(listOf(otherImage, "gpt-image-2"), writes)
        assertEquals("gpt-image-2", settings.state.value.confirmedImage)
        assertEquals(1, reads)
        assertNull(settings.state.value.pendingImage)
        assertTrue(notices.isEmpty())
    }

    @Test
    fun pendingToolChangeOnlySendsTheLatestChoiceAfterConfirmation() = runTest {
        val pending = CompletableDeferred<Unit>()
        val writes = mutableListOf<Boolean>()
        val fixture = ToolFixture()
        fixture.setEnabledOverride = { id, enabled ->
            writes += enabled
            pending.await()
            fixture.applyEnabled(id, enabled)
        }
        val settings = openedModel(fixture)
        settings.toggle(webSearchTool, false)
        runCurrent()
        settings.toggle(webSearchTool, true)
        settings.toggle(webSearchTool, false)
        settings.toggle(webSearchTool, true)
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertEquals(listOf(false), writes)

        pending.complete(Unit)
        runCurrent()
        assertEquals(listOf(false, true), writes)
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertTrue(settings.state.value.savingTools.isEmpty())
        assertTrue(webSearchTool !in fixture.defaultDisabledTools())
    }

    @Test
    fun aNewerToolChoiceFollowsAnUndocumentedConflictWithoutReadingBack() = runTest {
        val loseResponse = CompletableDeferred<Unit>()
        val writes = mutableListOf<Boolean>()
        val notices = mutableListOf<SettingsNotice>()
        val fixture = ToolFixture()
        fixture.setEnabledOverride = { id, enabled ->
            writes += enabled
            if (!enabled) {
                fixture.applyEnabled(id, enabled)
                loseResponse.await()
                throw httpError(409)
            }
            fixture.applyEnabled(id, enabled)
        }
        val settings = openedModel(fixture, notice = { notices += it })
        settings.toggle(webSearchTool, false)
        runCurrent()
        settings.toggle(webSearchTool, true)
        loseResponse.complete(Unit)
        runCurrent()

        assertEquals(listOf(false, true), writes)
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertTrue(settings.state.value.savingTools.isEmpty())
        assertTrue(webSearchTool !in fixture.defaultDisabledTools())
        assertTrue(notices.isEmpty())
    }

    @Test
    fun latestChoiceInAReopenedSettingsVisitReceivesItsSaveFailure() = runTest {
        val release = CompletableDeferred<Unit>()
        val notices = mutableListOf<SettingsNotice>()
        val fixture =
            ToolFixture().apply {
                setEnabledOverride = { _, enabled ->
                    if (enabled) throw httpError(403)
                    release.await()
                    throw httpError(503)
                }
            }
        val settings = openedModel(fixture, notice = { notices += it })
        settings.toggle(webSearchTool, false)
        runCurrent()

        settings.leaveSettings()
        settings.show()
        settings.toggle(webSearchTool, true)
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertTrue(webSearchTool in settings.state.value.savingTools)
        assertTrue(notices.isEmpty())

        release.complete(Unit)
        runCurrent()

        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertTrue(settings.state.value.savingTools.isEmpty())
        assertEquals(listOf(SettingsNotice.ToolSaveFailed), notices)
    }

    @Test
    fun ambiguousToolSaveRollsBackAndReportsUncertainty() = runTest {
        val writes = mutableListOf<Boolean>()
        var reads = 0
        val notices = mutableListOf<SettingsNotice>()
        val fixture = ToolFixture()
        fixture.disabledToolsOverride = {
            reads++
            fixture.defaultDisabledTools()
        }
        fixture.setEnabledOverride = { id, enabled ->
            writes += enabled
            fixture.applyEnabled(id, enabled)
            throw httpError(503)
        }
        val settings = openedModel(fixture, notice = { notices += it })
        settings.toggle(webSearchTool, false)
        runCurrent()
        assertEquals(1, reads)
        assertEquals(listOf(false), writes)
        assertTrue(settings.state.value.savingTools.isEmpty())
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertEquals(listOf(SettingsNotice.ToolSaveUnconfirmed), notices)

        settings.refresh()
        runCurrent()
        assertEquals(2, reads)
        assertEquals(listOf(false), writes)
        assertEquals(false, settings.state.value.enabled(webSearchTool))
        assertEquals(listOf(SettingsNotice.ToolSaveUnconfirmed), notices)
    }

    @Test
    fun rejectedToolWriteRestoresTheConfirmedValueAndReportsFailure() = runTest {
        var settingsWriteRejected = false
        val notices = mutableListOf<SettingsNotice>()
        val fixture = ToolFixture()
        fixture.disabledToolsOverride = {
            if (settingsWriteRejected) throw httpError(403)
            fixture.defaultDisabledTools()
        }
        fixture.setEnabledOverride = { _, _ ->
            settingsWriteRejected = true
            throw httpError(403)
        }
        val settings = openedModel(fixture, notice = { notices += it })
        settings.toggle(webSearchTool, false)
        assertEquals(false, settings.state.value.enabled(webSearchTool))
        runCurrent()

        assertTrue(settings.state.value.savingTools.isEmpty())
        assertEquals(true, settings.state.value.enabled(webSearchTool))
        assertEquals(listOf(SettingsNotice.ToolSaveFailed), notices)
    }

    private fun httpError(code: Int) = ApiFailure.Http(code, null, null, null)

    private fun TestScope.reopen(settings: BuiltInToolsSettings) {
        settings.hidePage()
        settings.show()
        runCurrent()
    }

    private fun TestScope.openedModel(
        service: BuiltInToolsService,
        notice: (SettingsNotice) -> Unit = {},
        onSessionFailure: (Exception) -> Unit = {},
        catalogClock: TimeSource = TimeSource.Monotonic,
    ): BuiltInToolsSettings =
        model(service, notice, onSessionFailure, catalogClock).also {
            it.show()
            runCurrent()
        }

    private fun TestScope.model(
        service: BuiltInToolsService,
        notice: (SettingsNotice) -> Unit = {},
        onSessionFailure: (Exception) -> Unit = {},
        catalogClock: TimeSource = TimeSource.Monotonic,
    ) =
        BuiltInToolsSettings(
            backgroundScope,
            service,
            WorkspaceIdentity("https://api.okou.ai", "user-a", "session-a", "org-a"),
            cache = null,
            authorized = { true },
            onSessionFailure = onSessionFailure,
            nowMillis = System::currentTimeMillis,
            catalogClock = catalogClock,
            notice = notice,
        )

    private class ToolFixture : BuiltInToolsService {
        val families =
            listOf(DataToolFamily("finance", emptyMap()), DataToolFamily("social", emptyMap()))
        val imageWrites = mutableListOf<String>()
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
            imageWrites += id
            if (failImage) throw ApiFailure.Http(400, null, null, null)
            image = id
            if (loseImageResponse) throw ApiFailure.Http(503, null, null, null)
            return image
        }

        override suspend fun catalog() = catalogOverride?.invoke() ?: families

        override suspend fun disabledTools() = disabledToolsOverride?.invoke() ?: disabled

        override suspend fun setEnabled(id: String, enabled: Boolean) =
            setEnabledOverride?.invoke(id, enabled) ?: applyEnabled(id, enabled)

        override suspend fun imageModel(): String? {
            val override = imageModelOverride
            return if (override != null) override() else image
        }

        override suspend fun paidImageModelsAvailable() = paidModelsOverride?.invoke() ?: paidModels

        override suspend fun selectImageModel(id: String) =
            selectImageOverride?.invoke(id) ?: applyImageModel(id)
    }

    private companion object {
        const val initialImage = "gpt-image-2.5-flare"
        const val otherImage = "gpt-image-2.5-sunburst"
    }
}
