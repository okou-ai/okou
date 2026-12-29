@file:OptIn(ExperimentalCoroutinesApi::class)

package ai.okou.android.settings

import ai.okou.android.api.*
import ai.okou.android.auth.WorkspaceIdentity
import ai.okou.android.cancelAndJoinFixtureJobs
import ai.okou.android.settings.SettingsNotice as Notice
import java.io.IOException
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TestTimeSource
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
    fun reconnectAndImageNoticesDuringBackoffShareTheOriginalRetryBudget() =
        toolsTest(open = false) {
            val catalogAttempts = mutableListOf<Long>()
            fixture.catalogOverride = {
                catalogAttempts += testScheduler.currentTime
                throw httpError(429, retryAfter = 8)
            }
            fixture.imageModelOverride = { throw httpError(429, retryAfter = 8) }
            fixture.disabledToolsOverride = { throw httpError(429, retryAfter = 8) }
            showAndRun()
            val started = checkNotNull(ui.catalog.initialReadStartedAt)
            repeat(2) { index ->
                advance(1_000)
                refreshAndRun()
                settings.invalidateImagePreference()
                advance(6_999)
                assertEquals(index + 1, fixture.imageReads)
                assertEquals(index + 1, fixture.disabledReads)
                assertSame(started, ui.catalog.initialReadStartedAt)
                advance(1)
            }
            advance(24_000)
            assertEquals(listOf(0L, 8_000L, 16_000L), catalogAttempts)
            assertEquals(3, fixture.imageReads)
            assertEquals(3, fixture.disabledReads)
            assertTrue(
                ui.catalog.initialFailure && ui.imageUnavailable && ui.preferencesUnavailable,
            )
        }

    @Test
    fun preferenceReadsRateLimitedAfterASaveStillWaitForRetryAfter() = toolsTest {
        val pending = CompletableDeferred<Unit>()
        val rateLimited: suspend () -> Nothing = {
            pending.await()
            throw httpError(429, retryAfter = 8)
        }
        fixture.disabledToolsOverride = rateLimited
        fixture.imageModelOverride = rateLimited
        refreshAndRun()
        toggleAndRun(webSearchTool, false)
        chooseAndRun(otherImage)
        fixture.disabledToolsOverride = null
        fixture.imageModelOverride = null
        release(pending)

        advance(1_000)
        refreshAndRun()
        advance(6_999)
        assertEquals(2, fixture.disabledReads)
        assertEquals(2, fixture.imageReads)
        assertEquals(false, ui.enabled(webSearchTool))
        assertEquals(otherImage, ui.confirmedImage)
        advance(1)
        assertEquals(3, fixture.disabledReads)
        assertEquals(3, fixture.imageReads)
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
    fun rejectedImageChoiceRollsBackAndCanBeRetried() = toolsTest {
        fixture.failImage = true
        settings.chooseImage(otherImage)
        assertEquals(otherImage, ui.displayedImage)
        assertEquals(initialImage, ui.confirmedImage)
        runCurrent()
        assertEquals(initialImage, ui.displayedImage)
        assertNull(ui.pendingImage)
        assertEquals(listOf(Notice.ImageModelSaveFailed), notices)

        fixture.failImage = false
        chooseAndRun(otherImage)
        assertEquals(listOf(otherImage, otherImage), fixture.imageWrites)
        assertEquals(otherImage, ui.confirmedImage)
        assertNull(ui.pendingImage)
        assertEquals(listOf(Notice.ImageModelSaveFailed), notices)

        fixture.failImage = true
        settings.chooseImage(initialImage)
        settings.leaveSettings()
        showAndRun()
        assertEquals(otherImage, ui.displayedImage)
        assertNull(ui.pendingImage)
        assertEquals(listOf(Notice.ImageModelSaveFailed), notices)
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
        refreshAndRun()
        assertEquals(1, fixture.disabledReads)

        release(pending)
        assertEquals(2, fixture.disabledReads)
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
    fun planChangeDuringPendingImageWritePreservesLatestEligibleChoice() {
        verifyPlanChange(FirstImageWrite.Success, chooseFallback = true)
        verifyPlanChange(FirstImageWrite.Rejected, chooseFallback = true)
        verifyPlanChange(FirstImageWrite.Unresolved, chooseFallback = true)
        verifyPlanChange(FirstImageWrite.Success, chooseFallback = false)
        verifyPlanChange(FirstImageWrite.Rejected, chooseFallback = false)
        verifyPlanChange(FirstImageWrite.Unresolved, chooseFallback = false)
    }

    private fun verifyPlanChange(firstWrite: FirstImageWrite, chooseFallback: Boolean) {
        toolsTest(open = false) {
            fixture.image = seedreamImage
            fixture.paidModels = true
            showAndRun()
            assertEquals(true, ui.enabled(imageGenerationTool))
            assertEquals(true, ui.paidImageModelsAvailable)
            assertEquals(seedreamImage, ui.confirmedImage)
            assertEquals(seedreamImage, ui.displayedImage)

            val gate = CompletableDeferred<Unit>()
            fixture.selectImageOverride = { id ->
                if (id == initialImage) {
                    if (firstWrite == FirstImageWrite.Unresolved) {
                        val _ = fixture.applyImageModel(id)
                    }
                    gate.await()
                    when (firstWrite) {
                        FirstImageWrite.Success -> fixture.applyImageModel(id)
                        FirstImageWrite.Rejected -> throw httpError(400)
                        FirstImageWrite.Unresolved -> throw httpError(503)
                    }
                } else {
                    fixture.applyImageModel(id)
                }
            }

            chooseAndRun(initialImage)
            assertEquals(listOf(initialImage), fixture.imageWrites)
            assertEquals(initialImage, ui.displayedImage)
            assertEquals(initialImage, ui.pendingImage?.id)
            assertEquals(seedreamImage, ui.confirmedImage)

            fixture.paidModels = false
            settings.invalidateBilling()
            runCurrent()
            assertEquals(false, ui.paidImageModelsAvailable)
            assertEquals(initialImage, ui.displayedImage)
            assertEquals(initialImage, ui.pendingImage?.id)
            assertEquals(seedreamImage, ui.confirmedImage)
            assertEquals(listOf(initialImage), fixture.imageWrites)

            // Eligibility change still blocks new paid selections while a write is pending.
            chooseAndRun(otherImage)
            assertEquals(initialImage, ui.displayedImage)
            assertEquals(initialImage, ui.pendingImage?.id)
            assertEquals(listOf(initialImage), fixture.imageWrites)

            if (chooseFallback) {
                chooseAndRun(nanoBananaImage)
                assertEquals(nanoBananaImage, ui.displayedImage)
                assertEquals(nanoBananaImage, ui.pendingImage?.id)
                assertEquals(listOf(initialImage), fixture.imageWrites)
            }

            release(gate)

            if (chooseFallback) {
                assertEquals(listOf(initialImage, nanoBananaImage), fixture.imageWrites)
                assertEquals(nanoBananaImage, ui.confirmedImage)
                assertEquals(nanoBananaImage, ui.displayedImage)
                assertEquals(nanoBananaImage, fixture.defaultImageModel())
                assertNull(ui.pendingImage)
                assertTrue(notices.isEmpty())

                fixture.paidModels = true
                settings.invalidateBilling()
                runCurrent()
                assertEquals(true, ui.paidImageModelsAvailable)
                assertEquals(nanoBananaImage, ui.confirmedImage)
                assertEquals(nanoBananaImage, ui.displayedImage)
                assertEquals(listOf(initialImage, nanoBananaImage), fixture.imageWrites)
                return@toolsTest
            }

            assertEquals(listOf(initialImage), fixture.imageWrites)
            assertNull(ui.pendingImage)
            when (firstWrite) {
                FirstImageWrite.Success -> {
                    assertEquals(initialImage, ui.confirmedImage)
                    assertEquals(nanoBananaImage, ui.displayedImage)
                    assertTrue(notices.isEmpty())
                }
                FirstImageWrite.Rejected,
                FirstImageWrite.Unresolved -> {
                    assertEquals(seedreamImage, ui.confirmedImage)
                    assertEquals(seedreamImage, ui.displayedImage)
                    assertEquals(listOf(Notice.ImageModelSaveFailed), notices)
                }
            }

            fixture.paidModels = true
            settings.invalidateBilling()
            runCurrent()
            assertEquals(true, ui.paidImageModelsAvailable)
            assertEquals(listOf(initialImage), fixture.imageWrites)
            val expectedAfterPaidReturn =
                if (firstWrite == FirstImageWrite.Success) initialImage else seedreamImage
            assertEquals(expectedAfterPaidReturn, ui.confirmedImage)
            assertEquals(expectedAfterPaidReturn, ui.displayedImage)

            if (firstWrite == FirstImageWrite.Unresolved) {
                refreshAndRun()
                assertEquals(initialImage, ui.confirmedImage)
                assertEquals(initialImage, ui.displayedImage)
                assertEquals(listOf(initialImage), fixture.imageWrites)

                fixture.paidModels = false
                settings.invalidateBilling()
                runCurrent()
                assertEquals(initialImage, ui.confirmedImage)
                assertEquals(nanoBananaImage, ui.displayedImage)
                assertEquals(listOf(initialImage), fixture.imageWrites)
            }
        }
    }

    private enum class FirstImageWrite {
        Success,
        Rejected,
        Unresolved,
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
    fun resumingBeforeRetryAfterKeepsTheDeadlineAndBudgetForEveryRead() =
        toolsTest(open = false) {
            val attempts = showThrottled()
            val started = checkNotNull(ui.catalog.initialReadStartedAt)
            advance(500)
            settings.setForeground(false)
            advance(500)
            showAndRun()
            val resumed = ui.catalog.initialReadStartedAt

            advance(24_000)
            assertEquals(List(4) { listOf(0L, 8_000L, 16_000L) }, attempts)
            assertSame(started, resumed)
            assertTrue(ui.catalog.initialFailure)
            assertTrue(ui.preferencesUnavailable)
            assertTrue(ui.imageUnavailable)
            assertTrue(ui.imagePlanUnavailable)
        }

    @Test
    fun retriesDueWhilePausedWaitForForegroundRecovery() =
        toolsTest(open = false) {
            val attempts = showThrottled()
            advance(500)
            settings.setForeground(false)
            advance(8_000)
            assertEquals(List(4) { listOf(0L) }, attempts)
            assertNull(ui.catalog.initialReadStartedAt)
            showAfterRecovery()
        }

    @Test
    fun leavingThePausedPageDiscardsItsScheduledRetries() =
        toolsTest(open = false) {
            showThrottled()
            settings.setForeground(false)
            settings.hidePage()
            showAfterRecovery()
        }

    private fun ToolsEnv.showThrottled(): List<List<Long>> {
        val catalog = mutableListOf<Long>()
        val disabled = mutableListOf<Long>()
        val image = mutableListOf<Long>()
        val plan = mutableListOf<Long>()
        fun reject(attempts: MutableList<Long>): Nothing {
            attempts += testScheduler.currentTime
            throw httpError(429, retryAfter = 8)
        }
        fixture.catalogOverride = {
            catalog += testScheduler.currentTime
            throw HttpRejection(429, "8", null)
        }
        fixture.disabledToolsOverride = { reject(disabled) }
        fixture.imageModelOverride = { reject(image) }
        fixture.paidModelsOverride = { reject(plan) }
        showAndRun()
        return listOf(catalog, disabled, image, plan)
    }

    private fun ToolsEnv.showAfterRecovery() {
        fixture.catalogOverride = null
        fixture.disabledToolsOverride = null
        fixture.imageModelOverride = null
        fixture.paidModelsOverride = null
        showAndRun()
        assertEquals(fixture.families, ui.catalog.value)
        assertEquals(true, ui.enabled(webSearchTool))
        assertEquals(initialImage, ui.confirmedImage)
        assertEquals(true, ui.paidImageModelsAvailable)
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
