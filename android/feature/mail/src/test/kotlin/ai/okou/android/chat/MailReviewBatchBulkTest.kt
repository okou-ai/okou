package ai.okou.android.chat

import ai.okou.android.GeistFontFamily
import ai.okou.android.OkouColorPalette
import ai.okou.android.api.ApiFailure
import ai.okou.android.designsystem.foundations.okouColors
import ai.okou.android.designsystem.foundations.okouTypography
import ai.okou.android.resolvePalette
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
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
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isNotFocusable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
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
@Config(sdk = [35], application = MailTestApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBatchBulkTest : MailReviewPanelFixture() {
    @Test
    fun standardSendDistinguishesRecipientsAndPreservesGoogleValues() =
        withBatch(
            draft = mailDraft().copy(gmailMessageId = "revision"),
            waitFor = hasText("Quarterly follow-up"),
            configure = { fixture ->
                fixture.reviewedGmail = true
                fixture.onReviewed = { _, _, answer ->
                    if (answer == null) {
                        val prompt = gmailPrompt()
                        prompt.copy(
                            title = "Allow Okou to use send_message for this recipient?",
                            persistent =
                                listOf(
                                    GmailChoice(
                                        "ALLOW_AUDIENCE_ALWAYS",
                                        "Always allow for this recipient",
                                    ),
                                ) + prompt.persistent,
                        )
                    } else {
                        assertEquals(GmailAnswer("first", "ALLOW_AUDIENCE_ALWAYS"), answer)
                        GmailSendResult.Declined
                    }
                }
            },
        ) {
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            dialogAction("Send 1").performClick()
            waitText("Allow Okou to send this email via Gmail?")
            text("Approve in Google Workspace").assertExists()
            panelText("More actions").performClick()
            text("Always allow for any recipient").assertExists()
            text("Always allow for this recipient only").performClick()
            waitNode(hasText("1 skipped"))
        }

    @Test
    fun draftReadBeforeSendNeverGrantsRecipientAccess() =
        withBatch(
            draft = mailDraft().copy(gmailMessageId = "revision"),
            waitFor = hasText("Quarterly follow-up"),
            configure = { fixture ->
                fixture.reviewedGmail = true
                fixture.onReviewed = { _, _, answer ->
                    if (answer == null) gmailPrompt().copy(title = "Allow Okou to use get_draft?")
                    else {
                        assertEquals(GmailAnswer("first", "ALLOW_TOOL_ALWAYS"), answer)
                        GmailSendResult.Declined
                    }
                }
            },
        ) { fixture ->
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            dialogAction("Send 1").performClick()
            waitText("Read an email draft")
            panelText("More actions").performClick()
            assertTextNotShown("Always allow for any recipient")
            assertTextNotShown("Always allow Okou to read email drafts")
            text("Always allow").performClick()
            waitNode(hasText("1 skipped"))
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }

    @Test
    fun reviewedBatchShowsRecipientsAndOffersOnlyThisChallengeScope() =
        withBatch(
            draft = mailDraft().copy(gmailMessageId = "revision"),
            waitFor = hasText("Quarterly follow-up"),
            configure = { fixture ->
                fixture.reviewedGmail = true
                fixture.onReviewed = { _, _, answer ->
                    if (answer == null) gmailPrompt()
                    else {
                        assertEquals(GmailAnswer("first", "ALLOW_TOOL_ALWAYS"), answer)
                        GmailSendResult.Declined
                    }
                }
            },
        ) { fixture ->
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            dialogAction("Send 1").performClick()
            waitText("Send this email?")
            text("sender@example.com → recipient@example.com").assertExists()
            node(batchRow("Quarterly follow-up")).performClick()
            waitText(REVIEW_BODY)
            panelText("Send").assertIsEnabled()
            assertTextNotShown("Send this email?", "Allow once", "Deny")
            clickBack()
            waitText("Send this email?")
            panelText("More actions").performClick()
            text("Always allow this tool").performClick()
            waitNode(hasText("1 skipped"))
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }

    @Test
    fun statusFiltersShowFullBatchCountsPreserveBouncesAndRenderEmptyStates() {
        val bouncedSent =
            mailDraft("Already sent")
                .copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
        withBatch(draft = bouncedSent, waitFor = hasText("Quarterly follow-up")) { fixture ->
            filterChip("all").assert(hasText("All 3")).assertIsSelected()
            filterChip("drafts").assert(hasText("Drafts 1"))
            filterChip("sent").assert(hasText("Sent 1"))

            // Sent/bounced and unavailable rows omit selection checkboxes.
            checkbox(firstMailId).assertDoesNotExist()
            checkbox(unavailableMailId).assertDoesNotExist()
            checkbox(secondMailId).assertIsEnabled()

            // Bounced email remains visible in All and Sent.
            node(batchRow("Already sent", "Bounced")).assertIsDisplayed()
            filterChip("sent").performClick()
            selectAll().assertDoesNotExist()
            node(batchRow("Already sent", "Bounced")).assertIsDisplayed()
            node(batchRow("Quarterly follow-up")).assertDoesNotExist()

            // Drafts filter shows only drafts, then No drafts left when all members are sent.
            filterChip("drafts").performClick()
            node(batchRow("Quarterly follow-up")).assertIsDisplayed()
            node(batchRow("Already sent")).assertDoesNotExist()
            node(batchRow("Email draft unavailable")).assertDoesNotExist()

            onIdle {
                fixture.setSecondDraft(
                    mailDraft("Quarterly follow-up").copy(status = MailDraftStatus.SENT),
                )
                fixture.includeUnavailable = false
                fixture.resync()
            }
            waitNode(hasTestTag("mail-review-filter-drafts") and hasText("Drafts 0"))
            panelText("No drafts left").assertIsDisplayed()
        }
    }

    @Test
    fun selectionPersistsAcrossPagesAndFiltersWithoutEagerlyReadingUnselectedPages() {
        val extraIds = (1..20).map { i -> "00000000-0000-4000-8000-%012d".format(i) }
        val extraDrafts =
            extraIds.mapIndexed { index, id -> id to mailDraft("Extra draft ${index + 1}") }.toMap()
        withBatch(moreDrafts = extraDrafts, waitFor = hasText("Page 1 of 2")) { fixture ->
            waitNode(checkboxTag(firstMailId))
            assertTextNotShown("Extra draft 19")
            // Streaming review populates headers across all pages without eager per-draft GETs.
            val page2DraftId = extraIds[18]
            onIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
                assertEquals(listOf(firstMailId), fixture.reads)
            }

            checkbox(firstMailId).performClick()
            selectAll().assertToggle(ToggleableState.Indeterminate)
            panelText("1 selected").assertIsDisplayed()
            panelText("Send 1").assertIsEnabled()

            // Navigate to page 2: page 1 selection stays verified and selected without extra reads.
            panelText("Next").performClick()
            waitText("Page 2 of 2")
            waitNode(checkboxTag(page2DraftId))
            assertTextNotShown("Extra draft 18")
            onIdle { assertEquals(listOf(firstMailId), fixture.reads) }
            panelText("Send 1").assertIsEnabled()
            checkbox(page2DraftId).performClick()
            panelText("2 selected").assertIsDisplayed()
            panelText("Send 2").assertIsEnabled()

            // Opening a page-2 row lazily loads its full detail once; Back returns to page 2.
            node(batchRow("Extra draft 19")).performScrollTo().performClick()
            waitText(REVIEW_BODY)
            onIdle { assertEquals(listOf(firstMailId, page2DraftId), fixture.reads) }
            clickBack()
            waitText("Page 2 of 2")

            // Switching to empty Sent filter and back preserves cross-page selection.
            filterChip("sent").performClick()
            panelText("No matching emails").assertIsDisplayed()
            panelText("Send 2").assertIsEnabled()
            filterChip("drafts").performClick()
            panelText("2 selected").assertIsDisplayed()

            // Select all ready toggles all loaded ready drafts on then off.
            selectAll().performClick().assertToggle(ToggleableState.On)
            selectAll().performClick().assertToggle(ToggleableState.Off)
            panelText("Send").assertIsNotEnabled()
        }
    }

    @Test
    fun nonReadyAndTransitioningDraftsAreExcludedWhileRowClickOpensDetail() {
        val noRecipientsId = "00000000-0000-4000-8000-000000000021"
        val reconnectId = "00000000-0000-4000-8000-000000000022"
        val queuedId = "00000000-0000-4000-8000-000000000023"
        withBatch(
            moreDrafts =
                mapOf(
                    noRecipientsId to mailDraft("Empty recipients").copy(to = emptyList()),
                    reconnectId to
                        mailDraft("Needs auth")
                            .copy(accessStatus = MailDraftAccessStatus.RECONNECT),
                    queuedId to mailDraft("Queued draft").copy(status = MailDraftStatus.QUEUED),
                ),
            waitFor = hasText("Queued draft"),
        ) { fixture ->
            node(batchRow("Empty recipients", "No recipients")).assertIsDisplayed()
            checkbox(noRecipientsId).assertIsNotEnabled()
            checkbox(reconnectId).assertIsNotEnabled()
            checkbox(queuedId).assertIsNotEnabled()

            // Selecting draft 1 still allows clicking its row to inspect detail.
            checkbox(firstMailId).performClick().assertIsOn()
            node(batchRow("Release review")).assertHasClickAction().performClick()
            text(REVIEW_BODY).assertIsDisplayed()
            clickBack()
            checkbox(firstMailId).assertIsOn()

            // When draft 1 transitions to QUEUED, selection excludes it automatically.
            onIdle { fixture.replaceFirstDraft(mailDraft().copy(status = MailDraftStatus.QUEUED)) }
            waitNode(batchRow("Release review", "Queued to send"))
            checkbox(firstMailId).assertIsOff().assertIsNotEnabled()
            panelText("Send").assertIsNotEnabled()
        }
    }

    @Test
    fun bulkSendReportsPartialSentAndQueuedOutcomeAndUpdatesSelection() =
        withBatch(
            waitFor = hasText("Quarterly follow-up"),
            configure = {
                it.onSendBatch = {
                    MailDraftBatchSendResponse(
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
            },
        ) { fixture ->
            checkbox(firstMailId).performClick()
            checkbox(secondMailId).performClick()
            val readsBefore = onIdle {
                assertTrue(secondMailId !in fixture.reads)
                fixture.reads.size
            }

            panelText("Send 2").performClick()
            text("Send 2 emails?").assertIsDisplayed()
            dialogAction("Send 2").performClick()

            waitText("1 sent · 1 queued")
            text("1 sent · 1 queued").assertIsDisplayed().assert(politeLiveRegion)
            onIdle {
                assertEquals(listOf(listOf(firstMailId, secondMailId)), fixture.batchSends)
                // Streamed bulk send and queued outcomes must not trigger extra GETs.
                assertEquals(readsBefore, fixture.reads.size)
                assertTrue(secondMailId !in fixture.reads)
            }
            checkbox(firstMailId).assertDoesNotExist()
            checkbox(secondMailId).assertIsOff().assertIsNotEnabled()
        }

    @Test
    fun bulkSendDialogPreviewsSingleRecipientsAndTruncatesLongMultiSelection() {
        val thirdId = "00000000-0000-4000-8000-000000000031"
        val fourthId = "00000000-0000-4000-8000-000000000032"
        withBatch(
            draft = mailDraft("Single preview").copy(cc = listOf("cc@example.com")),
            moreDrafts =
                mapOf(thirdId to mailDraft("Third note"), fourthId to mailDraft("Fourth note")),
            waitFor = hasText("Fourth note"),
        ) { fixture ->
            onIdle {
                assertTrue(secondMailId !in fixture.reads)
                assertTrue(thirdId !in fixture.reads)
            }
            // 1 selected draft shows To/Cc lines.
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            text("Send 1 email?").assertIsDisplayed()
            text("To: recipient@example.com").assertIsDisplayed()
            text("Cc: cc@example.com").assertIsDisplayed()
            text("Cancel").performClick()

            // 4 selected drafts show 3 previews + "+1 more email" + separate-send note.
            selectAll().performClick()
            panelText("Send 4").performClick()
            text("Send 4 emails?").assertIsDisplayed()
            text("To recipient@example.com · Quarterly follow-up").assertIsDisplayed()
            text("To recipient@example.com · Third note").assertIsDisplayed()
            text("+1 more email").assertIsDisplayed()
            text("Each email will be sent separately.").assertIsDisplayed()
            text("Cancel").performClick()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h560dp", fontScale = 2.0f)
    fun bulkDiscardReportsPartialOutcomeAndWrapsAtNarrow200PercentScale() =
        withBatch(
            waitFor = checkboxTag(firstMailId),
            configure = {
                it.deleteFailure = { id -> if (id == secondMailId) httpError(400) else null }
            },
        ) {
            checkbox(firstMailId).performScrollTo().performClick()
            checkbox(secondMailId).performScrollTo().performClick()

            panelText("Discard").performClick()
            text("Discard 2 drafts?").assertIsDisplayed()
            text(
                    "This removes the selected drafts from your mail account. Sent emails aren’t affected.",
                )
                .assertIsDisplayed()
            dialogAction("Discard").performClick()

            waitText("1 discarded · 1 failed")
            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            text("1 discarded · 1 failed").assertIsDisplayed().assertTextColor(colors.error)
            // Failed draft remains selected for retry with a Failed status row.
            checkbox(secondMailId).performScrollTo().assertIsOn()
            node(batchRow("Quarterly follow-up", "Failed")).assertIsDisplayed()
            checkbox(firstMailId).assertDoesNotExist()
            node(batchRow("Email draft unavailable")).assert(!hasClickAction())

            // Manual selection toggle clears the previous partial outcome notice.
            checkbox(secondMailId).performScrollTo().performClick().assertIsOff()
            assertTextNotShown("1 discarded · 1 failed")
        }

    @Test
    fun bulkSendConfirmationSurfacesGmailReviewCheckFailureWithoutSending() =
        withBatch(waitFor = hasText("Quarterly follow-up")) { fixture ->
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            text("Send 1 email?").assertIsDisplayed()

            fixture.switchFailure = ApiFailure.Network(IOException("offline"))
            dialogAction("Send 1").performClick()
            waitText("Couldn’t verify batch sending availability. Try again.")
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun batchFooterDiscardIsDestructiveLikeItsConfirmation() =
        withBatch(waitFor = checkboxTag(firstMailId)) {
            checkbox(firstMailId).performClick()

            val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
            val footerDiscard = panelText("Discard")
            val footerPixels = footerDiscard.captureToImage().toPixelMap()
            // A destructive verb keeps the outline with a red label, never amber.
            assertTrue(
                "Pre-confirmation batch Discard should use the Error color",
                containsColor(footerPixels, colors.error),
            )
            assertFalse(
                "Pre-confirmation batch Discard should not use the amber primary action color",
                containsColor(footerPixels, okouColors(dark = false).primaryAction),
            )

            footerDiscard.performClick()
            val confirmDiscard = dialogAction("Discard").assertIsDisplayed()
            assertTrue(
                "Confirmation dialog Discard should render in Error color",
                containsColor(confirmDiscard.captureToImage().toPixelMap(), colors.error),
            )
        }

    @Test
    fun bulkSendAndDiscardRetainKeyboardFocusWhileInFlight() = withKeyboardInput {
        lateinit var sendGate: CompletableDeferred<Unit>
        withBatch(
            waitFor = checkboxTag(firstMailId),
            keyboard = true,
            configure = { fixture ->
                sendGate = fixture.gate()
                fixture.onSendBatch = { ids ->
                    sendGate.await()
                    MailDraftBatchSendResponse(
                        ids.map { id ->
                            MailDraftBatchSendResult(
                                id,
                                MailDraftBatchSendOutcome.SENT,
                                mailDraft().copy(status = MailDraftStatus.SENT),
                            )
                        },
                    )
                }
            },
        ) { fixture ->
            checkbox(firstMailId).performClick()

            val sendButton = inPanel and hasText("Send 1") and hasClickAction()
            val discardButton = inPanel and hasText("Discard") and hasClickAction()
            focusAndClick(sendButton)
            dialogAction("Send 1").performClick()

            val sendingFooterButton =
                inPanel and hasText("Sending…") and hasClickAction() and !batchRow
            waitNode(sendingFooterButton)
            node(sendingFooterButton).assertIsNotEnabled().assertIsFocused()
            node(discardButton).assertIsNotEnabled().assert(isNotFocusable())
            sendGate.complete(Unit)
            waitText("1 sent")

            val discardGate = fixture.gate()
            fixture.deleteGate = discardGate
            checkbox(secondMailId).performClick()
            focusAndClick(discardButton)
            dialogAction("Discard").performClick()

            waitNode(inPanel and hasText("Discarding 1 of 1…"))
            node(inPanel and hasText("Discarding…") and hasClickAction() and !batchRow)
                .assertIsNotEnabled()
                .assertIsFocused()
            node(inPanel and hasText("Send") and hasClickAction())
                .assertIsNotEnabled()
                .assert(isNotFocusable())
            discardGate.complete(Unit)
            waitText("1 discarded")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h420dp", fontScale = 2.0f)
    fun batchFooterScrollsInShortWindowWithMultiLineRateLimitedOutcome() =
        withBatch(
            waitFor = checkboxTag(firstMailId),
            configure = {
                it.onSendBatch = {
                    MailDraftBatchSendResponse(
                        listOf(
                            MailDraftBatchSendResult(firstMailId, MailDraftBatchSendOutcome.FAILED),
                            MailDraftBatchSendResult(
                                secondMailId,
                                MailDraftBatchSendOutcome.RATE_LIMITED,
                            ),
                        ),
                    )
                }
            },
        ) {
            checkbox(firstMailId).performScrollTo().performClick()
            checkbox(secondMailId).performScrollTo().performClick()
            panelText("Send 2").performClick()
            dialogAction("Send 2").performClick()

            waitText("1 failed · 1 not sent")
            scrollDisplayedText("Your email provider is limiting requests. Try again later.")
            val footerSend = panelText("Send 2").assertIsDisplayed().assertIsEnabled()
            val panelBounds = compose.onNodeWithTag("mail-review-panel").getUnclippedBoundsInRoot()
            val sendBounds = footerSend.getUnclippedBoundsInRoot()
            assertTrue(
                "Expected footer action (${sendBounds.bottom}) within panel (${panelBounds.bottom})",
                sendBounds.bottom <= panelBounds.bottom,
            )
        }

    @Test
    fun selectAllRowUsesM3MetricsAlignsWithBatchCheckboxesAndDimsDisabledCount() {
        val colors = resolvePalette(OkouColorPalette.DEFAULT, dark = false)
        lateinit var discardGate: CompletableDeferred<Unit>
        withBatch(
            waitFor = checkboxTag(firstMailId),
            configure = {
                discardGate = it.gate()
                it.deleteGate = discardGate
            },
        ) { fixture ->
            selectAll().assertHeightIsAtLeast(56.dp)
            val titleNode =
                compose.onNode(inPanel and hasText("Select all ready"), useUnmergedTree = true)
            val titleLayouts = mutableListOf<TextLayoutResult>()
            titleNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                assertTrue(it(titleLayouts))
            }
            assertEquals(
                okouTypography(GeistFontFamily).bodyLarge.fontSize,
                titleLayouts.single().layoutInput.style.fontSize,
            )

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

            onIdle { fixture.model.discardBatch(mailBatchId, listOf(firstMailId)) }
            waitNode(inPanel and hasText("Discarding 1 of 1…"))
            compose
                .onNode(inPanel and hasText("Select all ready"), useUnmergedTree = true)
                .assertTextColor(colors.onSurface.copy(alpha = 0.38f))
            compose
                .onNode(inPanel and hasText("1 selected"), useUnmergedTree = true)
                .assertTextColor(colors.onSurface.copy(alpha = 0.38f))
            discardGate.complete(Unit)
            waitText("1 discarded")
        }
    }

    private fun withBatch(
        draft: MailDraft = mailDraft(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        waitFor: SemanticsMatcher? = null,
        keyboard: Boolean = false,
        configure: (Fixture) -> Unit = {},
        block: (Fixture) -> Unit,
    ) =
        withMailFixture(
            draft = draft,
            moreDrafts = moreDrafts,
            keyboard = keyboard,
            configure = configure,
        ) { fixture ->
            openBatch()
            if (waitFor != null) waitNode(waitFor)
            block(fixture)
        }

    private fun checkboxTag(id: String) = hasTestTag("mail-review-batch-checkbox-$id")

    private fun checkbox(id: String) = compose.onNodeWithTag("mail-review-batch-checkbox-$id")

    private fun filterChip(name: String) = compose.onNodeWithTag("mail-review-filter-$name")

    private fun selectAll() = compose.onNodeWithTag("mail-review-select-all")

    private fun dialogAction(text: String) = node(hasText(text) and !inPanel)

    private fun focusAndClick(matcher: SemanticsMatcher) {
        node(matcher).performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
        node(matcher).assertIsFocused().performClick()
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
