package ai.okou.android.chat

import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBatchBulkTest : MailReviewPanelFixture() {
    private val inPanel = hasAnyAncestor(hasTestTag("mail-review-panel"))

    @Test
    fun statusFiltersShowFullBatchCountsPreserveBouncesAndRenderEmptyStates() {
        val bouncedSent =
            mailDraft("Already sent")
                .copy(
                    status = MailDraftStatus.SENT,
                    bounces = listOf(mailBounce),
                )
        val fixture = Fixture(batchEnabled = true, draft = bouncedSent)
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)

            compose
                .onNodeWithTag("mail-review-filter-all")
                .assert(hasText("All 3"))
                .assertIsSelected()
            compose.onNodeWithTag("mail-review-filter-drafts").assert(hasText("Drafts 1"))
            compose.onNodeWithTag("mail-review-filter-sent").assert(hasText("Sent 1"))

            // Sent/bounced and unavailable rows omit selection checkboxes.
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertDoesNotExist()
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$unavailableMailId")
                .assertDoesNotExist()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").assertIsEnabled()

            // Bounced email remains visible in All and Sent.
            compose
                .onNode(
                    hasTestTag("mail-review-batch-row") and
                        hasText("Already sent") and
                        hasText("Bounced"),
                )
                .assertIsDisplayed()
            compose.onNodeWithTag("mail-review-filter-sent").performClick()
            compose.onNodeWithTag("mail-review-select-all").assertDoesNotExist()
            compose
                .onNode(
                    hasTestTag("mail-review-batch-row") and
                        hasText("Already sent") and
                        hasText("Bounced"),
                )
                .assertIsDisplayed()
            compose
                .onNode(hasTestTag("mail-review-batch-row") and hasText("Quarterly follow-up"))
                .assertDoesNotExist()

            // Drafts filter shows only drafts, then No drafts left when all remaining become
            // Sent/Deleted.
            compose.onNodeWithTag("mail-review-filter-drafts").performClick()
            compose
                .onNode(hasTestTag("mail-review-batch-row") and hasText("Quarterly follow-up"))
                .assertIsDisplayed()
            compose
                .onNode(hasTestTag("mail-review-batch-row") and hasText("Already sent"))
                .assertDoesNotExist()
            compose
                .onNode(hasTestTag("mail-review-batch-row") and hasText("Email draft unavailable"))
                .assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun draftsFilterShowsNoDraftsLeftWhenAllMembersAreSent() {
        val allSent =
            Fixture(
                batchEnabled = true,
                draft = mailDraft("Sent only").copy(status = MailDraftStatus.SENT),
                singleMemberBatch = true,
            )
        try {
            content(allSent)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasTestTag("mail-review-filter-drafts"), 10_000)
            compose
                .onNodeWithTag("mail-review-filter-drafts")
                .assert(hasText("Drafts 0"))
                .performClick()
            compose.onNode(inPanel and hasText("No drafts left")).assertIsDisplayed()
        } finally {
            compose.runOnIdle { allSent.close() }
        }
    }

    @Test
    fun selectionPersistsAcrossPagesAndFiltersWithoutEagerlyReadingUnselectedPages() {
        val extraIds = (1..20).map { i -> "00000000-0000-4000-8000-%012d".format(i) }
        val extraDrafts =
            extraIds.mapIndexed { index, id -> id to mailDraft("Extra draft ${index + 1}") }.toMap()
        val fixture = Fixture(batchEnabled = true, moreDrafts = extraDrafts)
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Page 1 of 2"), 10_000)
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-checkbox-$firstMailId"),
                10_000,
            )
            // Initial page read loads only page 1 (20 drafts), not page 2.
            val page2DraftId = extraIds[18]
            compose.runOnIdle { assertTrue(page2DraftId !in fixture.reads) }

            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()
            compose
                .onNodeWithTag("mail-review-select-all")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.Indeterminate,
                    ),
                )
            compose.onNode(inPanel and hasText("1 selected")).assertIsDisplayed()
            compose.onNode(inPanel and hasText("Send 1")).assertIsEnabled()

            // Navigate to page 2: page 1 selection stays verified and selected.
            compose.onNode(inPanel and hasText("Next")).performClick()
            compose.waitUntilAtLeastOneExists(hasText("Page 2 of 2"), 10_000)
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-checkbox-$page2DraftId"),
                10_000,
            )
            compose.onNode(inPanel and hasText("Send 1")).assertIsEnabled()
            compose.onNodeWithTag("mail-review-batch-checkbox-$page2DraftId").performClick()
            compose.onNode(inPanel and hasText("2 selected")).assertIsDisplayed()
            compose.onNode(inPanel and hasText("Send 2")).assertIsEnabled()

            // Switching to empty Sent filter and back preserves cross-page selection.
            compose.onNodeWithTag("mail-review-filter-sent").performClick()
            compose.onNode(inPanel and hasText("No matching emails")).assertIsDisplayed()
            compose.onNode(inPanel and hasText("Send 2")).assertIsEnabled()
            compose.onNodeWithTag("mail-review-filter-drafts").performClick()
            compose.onNode(inPanel and hasText("2 selected")).assertIsDisplayed()

            // Select all ready toggles all loaded ready drafts on then off.
            compose.onNodeWithTag("mail-review-select-all").performClick()
            compose
                .onNodeWithTag("mail-review-select-all")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.On,
                    ),
                )
            compose.onNodeWithTag("mail-review-select-all").performClick()
            compose
                .onNodeWithTag("mail-review-select-all")
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.ToggleableState,
                        ToggleableState.Off,
                    ),
                )
            compose.onNode(inPanel and hasText("Send")).assertIsNotEnabled()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun nonReadyAndTransitioningDraftsAreExcludedWhileRowClickOpensDetail() {
        val noRecipientsId = "00000000-0000-4000-8000-000000000021"
        val reconnectId = "00000000-0000-4000-8000-000000000022"
        val queuedId = "00000000-0000-4000-8000-000000000023"
        val fixture =
            Fixture(
                batchEnabled = true,
                moreDrafts =
                    mapOf(
                        noRecipientsId to mailDraft("Empty recipients").copy(to = emptyList()),
                        reconnectId to
                            mailDraft("Needs auth")
                                .copy(
                                    accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                                ),
                        queuedId to mailDraft("Queued draft").copy(status = MailDraftStatus.QUEUED),
                    ),
            )
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Queued draft"), 10_000)

            compose
                .onNode(
                    hasTestTag("mail-review-batch-row") and
                        hasText("Empty recipients") and
                        hasText("No recipients"),
                )
                .assertIsDisplayed()
            compose.onNodeWithTag("mail-review-batch-checkbox-$noRecipientsId").assertIsNotEnabled()
            compose.onNodeWithTag("mail-review-batch-checkbox-$reconnectId").assertIsNotEnabled()
            compose.onNodeWithTag("mail-review-batch-checkbox-$queuedId").assertIsNotEnabled()

            // Selecting draft 1 still allows clicking its row to inspect detail.
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$firstMailId")
                .performClick()
                .assertIsOn()
            compose
                .onNode(hasTestTag("mail-review-batch-row") and hasText("Release review"))
                .assertHasClickAction()
                .performClick()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertIsOn()

            // When draft 1 transitions to QUEUED, selection excludes it automatically.
            compose.runOnIdle {
                fixture.replaceFirstDraft(mailDraft().copy(status = MailDraftStatus.QUEUED))
            }
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-row") and
                    hasText("Release review") and
                    hasText("Queued"),
                10_000,
            )
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$firstMailId")
                .assertIsOff()
                .assertIsNotEnabled()
            compose.onNode(inPanel and hasText("Send")).assertIsNotEnabled()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun bulkSendConfirmationRechecksSwitchAndAbortsWithoutSendingWhenDisabled() {
        val fixture = Fixture(batchEnabled = true)
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            compose.onNode(inPanel and hasText("Send 2")).performClick()

            compose.onNodeWithText("Send 2 emails?").assertIsDisplayed()
            compose.onNodeWithText("Each email will be sent separately.").assertIsDisplayed()

            fixture.batchEnabled = false
            compose.onNode(hasText("Send 2") and !inPanel).performClick()
            compose.waitUntilDoesNotExist(hasTestTag("mail-review-panel"), 10_000)
            compose.runOnIdle { assertTrue(fixture.batchSends.isEmpty()) }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun bulkSendReportsPartialSentAndQueuedOutcomeAndUpdatesSelection() {
        val fixture = Fixture(batchEnabled = true)
        fixture.onSendBatch = {
            SendMailDraftsResponse(
                listOf(
                    MailDraftBatchSendResult(
                        firstMailId,
                        MailDraftBatchSendOutcome.SENT,
                        mailDraft().copy(status = MailDraftStatus.SENT),
                    ),
                    MailDraftBatchSendResult(secondMailId, MailDraftBatchSendOutcome.QUEUED),
                ),
            )
        }
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            val readsBefore = compose.runOnIdle { fixture.reads.size }

            compose.onNode(inPanel and hasText("Send 2")).performClick()
            compose.onNodeWithText("Send 2 emails?").assertIsDisplayed()
            compose.onNode(hasText("Send 2") and !inPanel).performClick()

            compose.waitUntilAtLeastOneExists(hasText("1 sent · 1 queued"), 10_000)
            compose
                .onNodeWithText("1 sent · 1 queued")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            compose.runOnIdle {
                assertEquals(listOf(listOf(firstMailId, secondMailId)), fixture.batchSends)
                // Queued item must not trigger an extra GET storm.
                assertEquals(readsBefore, fixture.reads.size)
            }
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertDoesNotExist()
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$secondMailId")
                .assertIsOff()
                .assertIsNotEnabled()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun bulkSendDialogPreviewsSingleRecipientsAndTruncatesLongMultiSelection() {
        val thirdId = "00000000-0000-4000-8000-000000000031"
        val fourthId = "00000000-0000-4000-8000-000000000032"
        val fixture =
            Fixture(
                batchEnabled = true,
                draft = mailDraft("Single preview").copy(cc = listOf("cc@example.com")),
                moreDrafts =
                    mapOf(
                        thirdId to mailDraft("Third note"),
                        fourthId to mailDraft("Fourth note"),
                    ),
            )
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Fourth note"), 10_000)

            // 1 selected draft shows To/Cc lines.
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()
            compose.onNode(inPanel and hasText("Send 1")).performClick()
            compose.onNodeWithText("Send 1 email?").assertIsDisplayed()
            compose.onNodeWithText("To: recipient@example.com").assertIsDisplayed()
            compose.onNodeWithText("Cc: cc@example.com").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()

            // 4 selected drafts show 3 previews + "+1 more email" + separate-send note.
            compose.onNodeWithTag("mail-review-select-all").performClick()
            compose.onNode(inPanel and hasText("Send 4")).performClick()
            compose.onNodeWithText("Send 4 emails?").assertIsDisplayed()
            compose.onNodeWithText("+1 more email").assertIsDisplayed()
            compose.onNodeWithText("Each email will be sent separately.").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h560dp", fontScale = 2.0f)
    fun bulkDiscardReportsPartialOutcomeAndWrapsAtNarrow200PercentScale() {
        val fixture = Fixture(batchEnabled = true)
        fixture.deleteFailure = { id ->
            if (id == secondMailId) ApiFailure.Http(400, null, null, null) else null
        }
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-checkbox-$firstMailId"),
                10_000,
            )
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$firstMailId")
                .performScrollTo()
                .performClick()
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$secondMailId")
                .performScrollTo()
                .performClick()

            compose.onNode(inPanel and hasText("Discard")).performClick()
            compose.onNodeWithText("Discard 2 drafts?").assertIsDisplayed()
            compose
                .onNodeWithText(
                    "This removes the selected drafts from your mail account. Sent emails aren’t affected.",
                )
                .assertIsDisplayed()
            compose.onNode(hasText("Discard") and !inPanel).performClick()

            compose.waitUntilAtLeastOneExists(hasText("1 discarded · 1 failed"), 10_000)
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            compose
                .onNodeWithText("1 discarded · 1 failed")
                .assertIsDisplayed()
                .assertTextColor(colors.error)
            // Failed draft remains selected for retry with a Failed status row.
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$secondMailId")
                .performScrollTo()
                .assertIsOn()
            compose
                .onNode(
                    hasTestTag("mail-review-batch-row") and
                        hasText("Quarterly follow-up") and
                        hasText("Failed"),
                )
                .assertIsDisplayed()
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").assertDoesNotExist()
            compose
                .onNode(hasTestTag("mail-review-batch-row") and hasText("Email draft unavailable"))
                .assert(!hasClickAction())

            // Manual selection toggle clears the previous partial outcome notice.
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$secondMailId")
                .performScrollTo()
                .performClick()
                .assertIsOff()
            compose.onNodeWithText("1 discarded · 1 failed").assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun bulkSendConfirmationSurfacesSwitchCheckFailureWithoutSending() {
        val fixture = Fixture(batchEnabled = true)
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()
            compose.onNode(inPanel and hasText("Send 1")).performClick()
            compose.onNodeWithText("Send 1 email?").assertIsDisplayed()

            fixture.switchFailure = ApiFailure.Network(IOException("offline"))
            compose.onNode(hasText("Send 1") and !inPanel).performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Couldn’t verify batch sending availability. Try again."),
                10_000,
            )
            compose.runOnIdle { assertTrue(fixture.batchSends.isEmpty()) }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun batchFooterDiscardUsesDefaultColorWhileConfirmationRemainsDestructive() {
        val fixture = Fixture(batchEnabled = true)
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-checkbox-$firstMailId"),
                10_000,
            )
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()

            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            val footerDiscard = compose.onNode(inPanel and hasText("Discard"))
            val footerPixels = footerDiscard.captureToImage().toPixelMap()
            assertFalse(
                "Pre-confirmation batch Discard should not use Error color",
                containsColor(footerPixels, colors.error),
            )
            assertTrue(
                "Pre-confirmation batch Discard should use default primary TextButton color",
                containsColor(footerPixels, colors.primary),
            )

            footerDiscard.performClick()
            val confirmDiscard = compose.onNode(hasText("Discard") and !inPanel)
            confirmDiscard.assertIsDisplayed()
            assertTrue(
                "Confirmation dialog Discard should render in Error color",
                containsColor(confirmDiscard.captureToImage().toPixelMap(), colors.error),
            )
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun bulkSendAndDiscardRetainKeyboardFocusWhileInFlight() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val sendGate = CompletableDeferred<Unit>()
        val discardGate = CompletableDeferred<Unit>()
        val fixture = Fixture(batchEnabled = true)
        fixture.onSendBatch = { ids ->
            sendGate.await()
            SendMailDraftsResponse(
                ids.map { id ->
                    val updated = mailDraft().copy(status = MailDraftStatus.SENT)
                    MailDraftBatchSendResult(id, MailDraftBatchSendOutcome.SENT, updated)
                },
            )
        }
        try {
            compose.activityRule.scenario.recreate()
            content(fixture, keyboard = true)
            openBatch()
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-checkbox-$firstMailId"),
                10_000,
            )
            compose.onNodeWithTag("mail-review-batch-checkbox-$firstMailId").performClick()

            val sendButton = inPanel and hasText("Send 1") and hasClickAction()
            val discardButton = inPanel and hasText("Discard") and hasClickAction()
            compose.onNode(sendButton).performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            compose.onNode(sendButton).assertIsFocused().performClick()
            compose.onNode(hasText("Send 1") and !inPanel).performClick()

            compose.waitUntilAtLeastOneExists(inPanel and hasText("Sending…"), 10_000)
            compose.onNode(sendButton).assertIsNotEnabled().assertIsFocused()
            compose.onNode(discardButton).assertIsNotEnabled().assert(isNotFocusable())
            sendGate.complete(Unit)
            compose.waitUntilAtLeastOneExists(hasText("1 sent"), 10_000)

            fixture.deleteGate = discardGate
            compose.onNodeWithTag("mail-review-batch-checkbox-$secondMailId").performClick()
            compose.onNode(discardButton).performSemanticsAction(SemanticsActions.RequestFocus) {
                assertTrue(it())
            }
            compose.onNode(discardButton).assertIsFocused().performClick()
            compose.onNode(hasText("Discard") and !inPanel).performClick()

            compose.waitUntilAtLeastOneExists(inPanel and hasText("Discarding 1 of 1…"), 10_000)
            compose.onNode(discardButton).assertIsNotEnabled().assertIsFocused()
            compose
                .onNode(inPanel and hasText("Send") and hasClickAction())
                .assertIsNotEnabled()
                .assert(isNotFocusable())
            discardGate.complete(Unit)
            compose.waitUntilAtLeastOneExists(hasText("1 discarded"), 10_000)
        } finally {
            sendGate.complete(Unit)
            discardGate.complete(Unit)
            compose.runOnIdle { fixture.close() }
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h420dp", fontScale = 2.0f)
    fun batchFooterScrollsInShortWindowWithMultiLineRateLimitedOutcome() {
        val fixture = Fixture(batchEnabled = true)
        fixture.onSendBatch = {
            SendMailDraftsResponse(
                listOf(
                    MailDraftBatchSendResult(firstMailId, MailDraftBatchSendOutcome.FAILED),
                    MailDraftBatchSendResult(secondMailId, MailDraftBatchSendOutcome.RATE_LIMITED),
                ),
            )
        }
        try {
            content(fixture)
            openBatch()
            compose.waitUntilAtLeastOneExists(
                hasTestTag("mail-review-batch-checkbox-$firstMailId"),
                10_000,
            )
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$firstMailId")
                .performScrollTo()
                .performClick()
            compose
                .onNodeWithTag("mail-review-batch-checkbox-$secondMailId")
                .performScrollTo()
                .performClick()
            compose.onNode(inPanel and hasText("Send 2")).performClick()
            compose.onNode(hasText("Send 2") and !inPanel).performClick()

            compose.waitUntilAtLeastOneExists(hasText("1 failed · 1 not sent"), 10_000)
            compose
                .onNodeWithText("Your email provider is limiting requests. Try again later.")
                .performScrollTo()
                .assertIsDisplayed()
            val footerSend = compose.onNode(inPanel and hasText("Send 2"))
            footerSend.assertIsDisplayed().assertIsEnabled()
            val panelBounds = compose.onNodeWithTag("mail-review-panel").getUnclippedBoundsInRoot()
            val sendBounds = footerSend.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected footer action (${sendBounds.bottom}) within panel (${panelBounds.bottom})",
                sendBounds.bottom <= panelBounds.bottom,
            )
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun containsColor(pixels: PixelMap, target: Color): Boolean {
        for (y in 0 until pixels.height) {
            for (x in 0 until pixels.width) {
                val pixel = pixels[x, y]
                if (
                    abs(pixel.red - target.red) <= 0.05f &&
                        abs(pixel.green - target.green) <= 0.05f &&
                        abs(pixel.blue - target.blue) <= 0.05f
                ) {
                    return true
                }
            }
        }
        return false
    }
}
