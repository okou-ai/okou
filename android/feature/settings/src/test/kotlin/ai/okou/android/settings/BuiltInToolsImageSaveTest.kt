package ai.okou.android.settings

import ai.okou.android.MockApiCommands
import ai.okou.android.api.SESSION_TOKEN_EXPIRED_HEADER
import ai.okou.android.api.httpError
import ai.okou.android.completeOnExit
import ai.okou.android.jsonBody
import ai.okou.android.str
import ai.okou.android.toJsonResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
internal class BuiltInToolsImagePlanTest(private val plan: Plan) : BuiltInToolsSettingsFixture() {
    enum class Plan {
        Paid,
        Free,
        Unavailable,
        Denied,
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}") fun plans() = Plan.entries
    }

    @Test
    fun planChangeWhileQueuedPreservesTheEarlierReceipt() = toolsTest {
        val first = CompletableDeferred<Unit>()
        fixture.selectImageOverride = { id ->
            first.await()
            fixture.applyImageModel(id)
        }
        chooseAndRun(seedreamImage)
        chooseAndRun(otherImage)
        checkPlanChange()
        settings.invalidateImagePreference()
        runCurrent()
        assertEquals(1, fixture.imageReads)
        assertEquals(listOf(seedreamImage), fixture.imageWrites)

        release(first)
        checkSaved(first = seedreamImage, previous = seedreamImage)
        assertEquals(2, fixture.imageReads)
    }

    @Test
    fun planChangeDuringBackoffCannotReviveAWithdrawnChoiceOrMoveTheDeadline() = toolsTest {
        fixture.selectImageOverride = { id ->
            if (fixture.imageWrites.size == 1) throw httpError(429, retryAfter = 9)
            fixture.applyImageModel(id)
        }
        chooseAndRun(otherImage)
        advance(1_000)
        checkPlanChange()
        advance(7_999)
        assertEquals(listOf(otherImage), fixture.imageWrites)

        advance(1)
        checkSaved(first = otherImage, previous = initialImage)
    }

    private fun ToolsEnv.checkPlanChange() {
        assertEquals(otherImage, ui.pendingImage?.id)
        assertEquals(otherImage, ui.displayedImage)
        fixture.paidModelsOverride = {
            when (plan) {
                Plan.Paid -> true
                Plan.Free -> false
                Plan.Unavailable -> throw httpError(400)
                Plan.Denied -> throw httpError(403)
            }
        }
        settings.invalidateBilling()
        runCurrent()
        assertEquals(initialImage, ui.confirmedImage)
        assertEquals(if (plan == Plan.Paid) otherImage else null, ui.pendingImage?.id)
        val visible =
            when (plan) {
                Plan.Paid -> otherImage
                Plan.Free -> nanoBananaImage
                Plan.Unavailable,
                Plan.Denied -> initialImage
            }
        assertEquals(visible, ui.displayedImage)
        val expectedNotices =
            if (plan == Plan.Paid) emptyList() else listOf(SettingsNotice.ImageModelSaveFailed)
        assertEquals(expectedNotices, notices)

        fixture.paidModelsOverride = null
        settings.invalidateBilling()
        runCurrent()
        assertEquals(true, ui.paidImageModelsAvailable)
        assertFalse(ui.imagePlanUnavailable)
        assertEquals(if (plan == Plan.Paid) otherImage else initialImage, ui.displayedImage)
    }

    private fun ToolsEnv.checkSaved(first: String, previous: String) {
        val sent = if (plan == Plan.Paid) listOf(first, otherImage) else listOf(first)
        assertEquals(sent, fixture.imageWrites)
        val confirmed = if (plan == Plan.Paid) otherImage else previous
        assertEquals(confirmed, ui.confirmedImage)
        assertEquals(confirmed, ui.displayedImage)
        assertNull(ui.pendingImage)
    }
}

internal class BuiltInToolsImageSaveTest : BuiltInToolsSettingsFixture() {
    @Test fun downgradeDuringTokenLookupWithdrawsTheUnsentChoice() = checkTokenWait(renew = false)

    @Test fun downgradeDuringTokenRenewalWithdrawsTheRejectedChoice() = checkTokenWait(renew = true)

    private fun checkTokenWait(renew: Boolean) {
        val tokens = GatedModelTokens()
        val commands = MockApiCommands()
        val attempts = CopyOnWriteArrayList<String>()
        commands.interceptCommandPath("/api/user-model-preference", "PATCH") {
            val model = it.jsonBody().str("selectedImageModel")
            attempts += model
            if (renew && attempts.size == 1)
                "{}".toJsonResponse(401).setHeader(SESSION_TOKEN_EXPIRED_HEADER, "1")
            else
                """{"selectedModel":null,"serviceTier":null,"modelSettings":{},"selectedImageModel":"$model"}"""
                    .toJsonResponse()
        }
        runSettingsApiTest({ commands.commandResponse(it) }, tokens = tokens) { api ->
            val fixture = ToolFixture()
            val service =
                object : BuiltInToolsService by fixture {
                    override suspend fun selectImageModel(
                        onAttemptFailed: () -> Unit,
                        prepare: () -> String?,
                    ) = api.service.builtInTools.selectImageModel(onAttemptFailed, prepare)
                }
            val settings =
                BuiltInToolsSettings(
                    backgroundScope,
                    service,
                    api.identity,
                    null,
                    { true },
                    { throw it },
                    catalogClock = TimeSource.Monotonic,
                ) {}
            runStep { settings.show() }
            completeOnExit(tokens.held.release) {
                tokens.holdLookup.set(!renew)
                settings.chooseImage(otherImage)
                tokens.held.started.await()
                fixture.paidModels = false
                runStep { settings.invalidateBilling() }
                assertNull(settings.state.value.pendingImage)
                settings.chooseImage(seedreamImage)
            }
            val saved = settings.state.first { it.pendingImage == null }
            assertEquals(seedreamImage, saved.confirmedImage)
            assertEquals(seedreamImage, saved.displayedImage)
            assertEquals(
                if (renew) listOf(otherImage, seedreamImage) else listOf(seedreamImage),
                attempts,
            )
        }
    }

    @Test
    fun cancellationAfterDispatchDoesNotReplayTheRequest() = toolsTest {
        fixture.selectImageOverride = { id ->
            if (fixture.imageWrites.size == 1) throw CancellationException()
            fixture.applyImageModel(id)
        }
        chooseAndRun(otherImage)
        assertEquals(listOf(otherImage), fixture.imageWrites)
        assertNull(ui.pendingImage)
        assertEquals(initialImage, ui.confirmedImage)
    }

    @Test
    fun downgradeWhileSavingHonorsTheReceiptWithoutSavingTheFallback() =
        toolsTest(open = false, withCache = true) {
            settings.show()
            val _ =
                settings.state.first {
                    it.disabled != null &&
                        it.confirmedImage != null &&
                        it.paidImageModelsAvailable == true
                }
            val first = CompletableDeferred<Unit>()
            fixture.selectImageOverride = { id ->
                first.await()
                fixture.applyImageModel(id)
            }
            chooseAndRun(otherImage)
            downgrade()
            assertEquals(otherImage, ui.pendingImage?.id)
            release(first)
            assertEquals(otherImage, ui.confirmedImage)
            assertEquals(otherImage, cachedImage()?.value)
            assertEquals(nanoBananaImage, ui.displayedImage)
            assertNull(ui.pendingImage)
            assertTrue(notices.isEmpty())

            fixture.paidModels = true
            settings.invalidateBilling()
            runCurrent()
            assertEquals(otherImage, ui.displayedImage)
            assertEquals(listOf(otherImage), fixture.imageWrites)
        }

    @Test
    fun aDowngradedAttemptThatReturns429CannotRetry() = toolsTest {
        val first = CompletableDeferred<Unit>()
        fixture.selectImageOverride = {
            first.await()
            throw httpError(429, retryAfter = 9)
        }
        chooseAndRun(otherImage)
        downgrade()
        release(first)
        assertNull(ui.pendingImage)
        assertEquals(initialImage, ui.confirmedImage)
        assertEquals(nanoBananaImage, ui.displayedImage)
        advance(9_000)
        assertEquals(listOf(otherImage), fixture.imageWrites)
        assertEquals(listOf(SettingsNotice.ImageModelSaveFailed), notices)
    }

    @Test
    fun withdrawingAReselectionKeepsANewerFreeEditSerializedAndToolsIndependent() = toolsTest {
        val first = CompletableDeferred<Unit>()
        fixture.selectImageOverride = { id ->
            first.await()
            fixture.applyImageModel(id)
        }
        chooseAndRun(otherImage)
        chooseAndRun(seedreamImage)
        chooseAndRun(otherImage)
        downgrade()
        assertNull(ui.pendingImage)
        chooseAndRun(seedreamImage)
        toggleAndRun(webSearchTool, false)
        assertEquals(false, ui.enabled(webSearchTool))
        assertEquals(seedreamImage, ui.displayedImage)
        assertEquals(listOf(otherImage), fixture.imageWrites)

        release(first)
        assertEquals(listOf(otherImage, seedreamImage), fixture.imageWrites)
        assertEquals(seedreamImage, ui.confirmedImage)
        assertEquals(seedreamImage, ui.displayedImage)
        assertNull(ui.pendingImage)
    }

    private fun ToolsEnv.downgrade() {
        fixture.paidModels = false
        settings.invalidateBilling()
        runCurrent()
    }
}
