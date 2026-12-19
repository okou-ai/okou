package ai.okou.android.chat

import ai.okou.android.OkouColorPalette
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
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
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
                .copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
        withBatch(
            Fixture(batchEnabled = true, draft = bouncedSent),
            hasText("Quarterly follow-up"),
        ) {
            filterChip("all").assert(hasText("All 3")).assertIsSelected()
            filterChip("drafts").assert(hasText("Drafts 1"))
            filterChip("sent").assert(hasText("Sent 1"))

            // Sent/bounced and unavailable rows omit selection checkboxes.
            checkbox(firstMailId).assertDoesNotExist()
            checkbox(unavailableMailId).assertDoesNotExist()
            checkbox(secondMailId).assertIsEnabled()

            // Bounced email remains visible in All and Sent.
            compose.onNode(batchRow("Already sent", "Bounced")).assertIsDisplayed()
            filterChip("sent").performClick()
            selectAll().assertDoesNotExist()
            compose.onNode(batchRow("Already sent", "Bounced")).assertIsDisplayed()
            compose.onNode(batchRow("Quarterly follow-up")).assertDoesNotExist()

            // Drafts filter shows only drafts, then No drafts left when all remaining become
            // Sent/Deleted.
            filterChip("drafts").performClick()
            compose.onNode(batchRow("Quarterly follow-up")).assertIsDisplayed()
            compose.onNode(batchRow("Already sent")).assertDoesNotExist()
            compose.onNode(batchRow("Email draft unavailable")).assertDoesNotExist()
        }
    }

    @Test
    fun draftsFilterShowsNoDraftsLeftWhenAllMembersAreSent() {
        withBatch(
            Fixture(
                batchEnabled = true,
                draft = mailDraft("Sent only").copy(status = MailDraftStatus.SENT),
                singleMemberBatch = true,
            ),
            hasTestTag("mail-review-filter-drafts"),
        ) {
            filterChip("drafts").assert(hasText("Drafts 0")).performClick()
            inPanelText("No drafts left").assertIsDisplayed()
        }
    }

    @Test
    fun selectionPersistsAcrossPagesAndFiltersWithoutEagerlyReadingUnselectedPages() {
        val extraIds = (1..20).map { i -> "00000000-0000-4000-8000-%012d".format(i) }
        val extraDrafts =
            extraIds.mapIndexed { index, id -> id to mailDraft("Extra draft ${index + 1}") }.toMap()
        withBatch(Fixture(batchEnabled = true, moreDrafts = extraDrafts), hasText("Page 1 of 2")) {
            fixture ->
            waitMatcher(checkboxTag(firstMailId))
            // Streaming review populates headers across all pages without eager per-draft GETs.
            val page2DraftId = extraIds[18]
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
                assertTrue(secondMailId !in fixture.reads)
                assertTrue(page2DraftId !in fixture.reads)
            }

            checkbox(firstMailId).performClick()
            selectAll().assertToggle(ToggleableState.Indeterminate)
            inPanelText("1 selected").assertIsDisplayed()
            inPanelText("Send 1").assertIsEnabled()

            // Navigate to page 2: page 1 selection stays verified and selected.
            inPanelText("Next").performClick()
            waitText("Page 2 of 2")
            waitMatcher(checkboxTag(page2DraftId))
            inPanelText("Send 1").assertIsEnabled()
            checkbox(page2DraftId).performClick()
            inPanelText("2 selected").assertIsDisplayed()
            inPanelText("Send 2").assertIsEnabled()

            // Switching to empty Sent filter and back preserves cross-page selection.
            filterChip("sent").performClick()
            inPanelText("No matching emails").assertIsDisplayed()
            inPanelText("Send 2").assertIsEnabled()
            filterChip("drafts").performClick()
            inPanelText("2 selected").assertIsDisplayed()

            // Select all ready toggles all loaded ready drafts on then off.
            selectAll().performClick().assertToggle(ToggleableState.On)
            selectAll().performClick().assertToggle(ToggleableState.Off)
            inPanelText("Send").assertIsNotEnabled()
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
        withBatch(fixture, hasText("Queued draft")) {
            compose.onNode(batchRow("Empty recipients", "No recipients")).assertIsDisplayed()
            checkbox(noRecipientsId).assertIsNotEnabled()
            checkbox(reconnectId).assertIsNotEnabled()
            checkbox(queuedId).assertIsNotEnabled()

            // Selecting draft 1 still allows clicking its row to inspect detail.
            checkbox(firstMailId).performClick().assertIsOn()
            compose.onNode(batchRow("Release review")).assertHasClickAction().performClick()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            checkbox(firstMailId).assertIsOn()

            // When draft 1 transitions to QUEUED, selection excludes it automatically.
            compose.runOnIdle {
                fixture.replaceFirstDraft(mailDraft().copy(status = MailDraftStatus.QUEUED))
            }
            waitMatcher(batchRow("Release review", "Queued"))
            checkbox(firstMailId).assertIsOff().assertIsNotEnabled()
            inPanelText("Send").assertIsNotEnabled()
        }
    }

    @Test
    fun bulkSendConfirmationRechecksSwitchAndAbortsWithoutSendingWhenDisabled() {
        withBatch(waitFor = hasText("Quarterly follow-up")) { fixture ->
            checkbox(firstMailId).performClick()
            checkbox(secondMailId).performClick()
            inPanelText("Send 2").performClick()

            compose.onNodeWithText("Send 2 emails?").assertIsDisplayed()
            compose.onNodeWithText("Each email will be sent separately.").assertIsDisplayed()

            fixture.batchEnabled = false
            dialogAction("Send 2").performClick()
            compose.waitUntilDoesNotExist(hasTestTag("mail-review-panel"), 10_000)
            compose.runOnIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }
    }

    @Test
    fun bulkSendReportsPartialSentAndQueuedOutcomeAndUpdatesSelection() {
        val fixture =
            Fixture(batchEnabled = true).apply {
                onSendBatch = {
                    SendMailDraftsResponse(
                        listOf(
                            MailDraftBatchSendResult(
                                firstMailId,
                                MailDraftBatchSendOutcome.SENT,
                                mailDraft().copy(status = MailDraftStatus.SENT),
                            ),
                            MailDraftBatchSendResult(
                                secondMailId,
                                MailDraftBatchSendOutcome.QUEUED,
                            ),
                        ),
                    )
                }
            }
        withBatch(fixture, hasText("Quarterly follow-up")) {
            checkbox(firstMailId).performClick()
            checkbox(secondMailId).performClick()
            val readsBefore = compose.runOnIdle { fixture.reads.size }

            inPanelText("Send 2").performClick()
            compose.onNodeWithText("Send 2 emails?").assertIsDisplayed()
            dialogAction("Send 2").performClick()

            waitText("1 sent · 1 queued")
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
            checkbox(firstMailId).assertDoesNotExist()
            checkbox(secondMailId).assertIsOff().assertIsNotEnabled()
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
                    mapOf(thirdId to mailDraft("Third note"), fourthId to mailDraft("Fourth note")),
            )
        withBatch(fixture, hasText("Fourth note")) {
            // 1 selected draft shows To/Cc lines.
            checkbox(firstMailId).performClick()
            inPanelText("Send 1").performClick()
            compose.onNodeWithText("Send 1 email?").assertIsDisplayed()
            compose.onNodeWithText("To: recipient@example.com").assertIsDisplayed()
            compose.onNodeWithText("Cc: cc@example.com").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()

            // 4 selected drafts show 3 previews + "+1 more email" + separate-send note.
            selectAll().performClick()
            inPanelText("Send 4").performClick()
            compose.onNodeWithText("Send 4 emails?").assertIsDisplayed()
            compose.onNodeWithText("+1 more email").assertIsDisplayed()
            compose.onNodeWithText("Each email will be sent separately.").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h560dp", fontScale = 2.0f)
    fun bulkDiscardReportsPartialOutcomeAndWrapsAtNarrow200PercentScale() {
        val fixture =
            Fixture(batchEnabled = true).apply {
                deleteFailure = { id ->
                    if (id == secondMailId) ApiFailure.Http(400, null, null, null) else null
                }
            }
        withBatch(fixture, checkboxTag(firstMailId)) {
            checkbox(firstMailId).performScrollTo().performClick()
            checkbox(secondMailId).performScrollTo().performClick()

            inPanelText("Discard").performClick()
            compose.onNodeWithText("Discard 2 drafts?").assertIsDisplayed()
            compose
                .onNodeWithText(
                    "This removes the selected drafts from your mail account. Sent emails aren’t affected.",
                )
                .assertIsDisplayed()
            dialogAction("Discard").performClick()

            waitText("1 discarded · 1 failed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            compose
                .onNodeWithText("1 discarded · 1 failed")
                .assertIsDisplayed()
                .assertTextColor(colors.error)
            // Failed draft remains selected for retry with a Failed status row.
            checkbox(secondMailId).performScrollTo().assertIsOn()
            compose.onNode(batchRow("Quarterly follow-up", "Failed")).assertIsDisplayed()
            checkbox(firstMailId).assertDoesNotExist()
            compose.onNode(batchRow("Email draft unavailable")).assert(!hasClickAction())

            // Manual selection toggle clears the previous partial outcome notice.
            checkbox(secondMailId).performScrollTo().performClick().assertIsOff()
            compose.onNodeWithText("1 discarded · 1 failed").assertDoesNotExist()
        }
    }

    @Test
    fun bulkSendConfirmationSurfacesSwitchCheckFailureWithoutSending() {
        withBatch(waitFor = hasText("Quarterly follow-up")) { fixture ->
            checkbox(firstMailId).performClick()
            inPanelText("Send 1").performClick()
            compose.onNodeWithText("Send 1 email?").assertIsDisplayed()

            fixture.switchFailure = ApiFailure.Network(IOException("offline"))
            dialogAction("Send 1").performClick()
            waitText("Couldn’t verify batch sending availability. Try again.")
            compose.runOnIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun batchFooterDiscardUsesDefaultColorWhileConfirmationRemainsDestructive() {
        withBatch(waitFor = checkboxTag(firstMailId)) {
            checkbox(firstMailId).performClick()

            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            val footerDiscard = inPanelText("Discard")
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
            val confirmDiscard = dialogAction("Discard").assertIsDisplayed()
            assertTrue(
                "Confirmation dialog Discard should render in Error color",
                containsColor(confirmDiscard.captureToImage().toPixelMap(), colors.error),
            )
        }
    }

    @Test
    fun bulkSendAndDiscardRetainKeyboardFocusWhileInFlight() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val sendGate = CompletableDeferred<Unit>()
        val discardGate = CompletableDeferred<Unit>()
        try {
            compose.activityRule.scenario.recreate()
            val fixture =
                Fixture(batchEnabled = true).apply {
                    onSendBatch = { ids ->
                        sendGate.await()
                        SendMailDraftsResponse(
                            ids.map { id ->
                                MailDraftBatchSendResult(
                                    id,
                                    MailDraftBatchSendOutcome.SENT,
                                    mailDraft().copy(status = MailDraftStatus.SENT),
                                )
                            },
                        )
                    }
                }
            withBatch(
                fixture,
                checkboxTag(firstMailId),
                keyboard = true,
                onFinally = {
                    sendGate.complete(Unit)
                    discardGate.complete(Unit)
                },
            ) {
                checkbox(firstMailId).performClick()

                val sendButton = inPanel and hasText("Send 1") and hasClickAction()
                val discardButton = inPanel and hasText("Discard") and hasClickAction()
                focusAndClick(sendButton)
                dialogAction("Send 1").performClick()

                val sendingFooterButton =
                    inPanel and
                        hasText("Sending…") and
                        hasClickAction() and
                        !hasTestTag("mail-review-batch-row")
                waitMatcher(sendingFooterButton)
                compose.onNode(sendingFooterButton).assertIsNotEnabled().assertIsFocused()
                compose.onNode(discardButton).assertIsNotEnabled().assert(isNotFocusable())
                sendGate.complete(Unit)
                waitText("1 sent")

                fixture.deleteGate = discardGate
                checkbox(secondMailId).performClick()
                focusAndClick(discardButton)
                dialogAction("Discard").performClick()

                waitMatcher(inPanel and hasText("Discarding 1 of 1…"))
                compose
                    .onNode(
                        inPanel and
                            hasText("Discarding…") and
                            hasClickAction() and
                            !hasTestTag("mail-review-batch-row"),
                    )
                    .assertIsNotEnabled()
                    .assertIsFocused()
                compose
                    .onNode(inPanel and hasText("Send") and hasClickAction())
                    .assertIsNotEnabled()
                    .assert(isNotFocusable())
                discardGate.complete(Unit)
                waitText("1 discarded")
            }
        } finally {
            sendGate.complete(Unit)
            discardGate.complete(Unit)
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h420dp", fontScale = 2.0f)
    fun batchFooterScrollsInShortWindowWithMultiLineRateLimitedOutcome() {
        val fixture =
            Fixture(batchEnabled = true).apply {
                onSendBatch = {
                    SendMailDraftsResponse(
                        listOf(
                            MailDraftBatchSendResult(firstMailId, MailDraftBatchSendOutcome.FAILED),
                            MailDraftBatchSendResult(
                                secondMailId,
                                MailDraftBatchSendOutcome.RATE_LIMITED,
                            ),
                        ),
                    )
                }
            }
        withBatch(fixture, checkboxTag(firstMailId)) {
            checkbox(firstMailId).performScrollTo().performClick()
            checkbox(secondMailId).performScrollTo().performClick()
            inPanelText("Send 2").performClick()
            dialogAction("Send 2").performClick()

            waitText("1 failed · 1 not sent")
            compose
                .onNodeWithText("Your email provider is limiting requests. Try again later.")
                .performScrollTo()
                .assertIsDisplayed()
            val footerSend = inPanelText("Send 2").assertIsDisplayed().assertIsEnabled()
            val panelBounds = compose.onNodeWithTag("mail-review-panel").getUnclippedBoundsInRoot()
            val sendBounds = footerSend.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected footer action (${sendBounds.bottom}) within panel (${panelBounds.bottom})",
                sendBounds.bottom <= panelBounds.bottom,
            )
        }
    }

    @Test
    fun selectAllRowUsesM3MetricsAlignsWithBatchCheckboxesAndDimsDisabledCount() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        val discardGate = CompletableDeferred<Unit>()
        val fixture = Fixture(batchEnabled = true).apply { deleteGate = discardGate }
        try {
            withBatch(
                fixture,
                checkboxTag(firstMailId),
                onFinally = { discardGate.complete(Unit) },
            ) {
                selectAll().assertHeightIsAtLeast(56.dp)
                val titleNode =
                    compose.onNode(
                        inPanel and hasText("Select all ready"),
                        useUnmergedTree = true,
                    )
                val titleLayouts = mutableListOf<TextLayoutResult>()
                titleNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                    assertTrue(it(titleLayouts))
                }
                assertEquals(16.sp, titleLayouts.single().layoutInput.style.fontSize)

                val selectAllBounds = selectAll().getUnclippedBoundsInRoot()
                val rowCheckboxBounds = checkbox(firstMailId).getUnclippedBoundsInRoot()
                val rowCheckboxCenterX = (rowCheckboxBounds.left + rowCheckboxBounds.right) / 2f
                val selectAllCheckboxCenterX = selectAllBounds.left + 24.dp
                assertTrue(
                    "Expected select-all checkbox center ($selectAllCheckboxCenterX) to align " +
                        "with batch checkbox center ($rowCheckboxCenterX)",
                    abs((selectAllCheckboxCenterX - rowCheckboxCenterX).value) <= 1f,
                )
                val selectAllTitleBounds = titleNode.getUnclippedBoundsInRoot()
                val batchTitleBounds =
                    compose
                        .onNode(inPanel and hasText("Release review"), useUnmergedTree = true)
                        .getUnclippedBoundsInRoot()
                assertTrue(
                    "Expected select-all label (${selectAllTitleBounds.left}) to align " +
                        "with batch row title (${batchTitleBounds.left})",
                    abs((selectAllTitleBounds.left - batchTitleBounds.left).value) <= 1f,
                )

                checkbox(firstMailId).performClick()
                checkbox(secondMailId).performClick()
                compose
                    .onNode(inPanel and hasText("Select all ready"), useUnmergedTree = true)
                    .assertTextColor(colors.onSurface)
                compose
                    .onNode(inPanel and hasText("2 selected"), useUnmergedTree = true)
                    .assertTextColor(colors.onSurfaceVariant)

                compose.runOnIdle { fixture.model.discardBatch(mailBatchId, listOf(firstMailId)) }
                waitMatcher(inPanel and hasText("Discarding 1 of 1…"))
                compose
                    .onNode(inPanel and hasText("Select all ready"), useUnmergedTree = true)
                    .assertTextColor(colors.onSurface.copy(alpha = 0.38f))
                compose
                    .onNode(inPanel and hasText("1 selected"), useUnmergedTree = true)
                    .assertTextColor(colors.onSurface.copy(alpha = 0.38f))
                discardGate.complete(Unit)
                waitText("1 discarded")
            }
        } finally {
            discardGate.complete(Unit)
        }
    }

    private fun withBatch(
        fixture: Fixture = Fixture(batchEnabled = true),
        waitFor: SemanticsMatcher? = null,
        keyboard: Boolean = false,
        onFinally: () -> Unit = {},
        block: (Fixture) -> Unit,
    ) {
        try {
            if (keyboard) content(fixture, keyboard = true) else content(fixture)
            openBatch()
            if (waitFor != null) waitMatcher(waitFor)
            block(fixture)
        } finally {
            onFinally()
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun checkboxTag(id: String) = hasTestTag("mail-review-batch-checkbox-$id")

    private fun checkbox(id: String) = compose.onNodeWithTag("mail-review-batch-checkbox-$id")

    private fun filterChip(name: String) = compose.onNodeWithTag("mail-review-filter-$name")

    private fun selectAll() = compose.onNodeWithTag("mail-review-select-all")

    private fun batchRow(vararg texts: String) =
        texts.fold(hasTestTag("mail-review-batch-row")) { acc, text -> acc and hasText(text) }

    private fun inPanelText(text: String) = compose.onNode(inPanel and hasText(text))

    private fun dialogAction(text: String) = compose.onNode(hasText(text) and !inPanel)

    private fun waitText(text: String) = waitMatcher(hasText(text))

    private fun waitMatcher(matcher: SemanticsMatcher) =
        compose.waitUntilAtLeastOneExists(matcher, 10_000)

    private fun focusAndClick(matcher: SemanticsMatcher) {
        compose.onNode(matcher).performSemanticsAction(SemanticsActions.RequestFocus) {
            assertTrue(it())
        }
        compose.onNode(matcher).assertIsFocused().performClick()
    }

    private fun SemanticsNodeInteraction.assertToggle(state: ToggleableState) =
        assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, state))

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
