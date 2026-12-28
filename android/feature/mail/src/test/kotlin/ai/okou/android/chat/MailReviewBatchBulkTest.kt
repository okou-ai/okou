package ai.okou.android.chat

import ai.okou.android.*
import ai.okou.android.api.*
import ai.okou.android.chat.MailDraftBatchSendOutcome as BatchOutcome
import ai.okou.android.chat.MailDraftBatchSendResult as BatchResult
import ai.okou.android.chat.MailDraftStatus as Status
import ai.okou.android.designsystem.foundations.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.*
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.annotation.*

@Config(qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBatchBulkTest : MailReviewPanelFixture() {
    @Test
    fun standardSendDistinguishesRecipientsAndPreservesGoogleValues() =
        withReviewedDraft(
            expectedChoice = "ALLOW_AUDIENCE_ALWAYS",
            prompt =
                gmailPrompt().let { prompt ->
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
                },
        ) {
            waitText("Allow Okou to send this email via Gmail?")
            text("Approve in Google Workspace").assertExists()
            panelText("More actions").performClick()
            text("Always allow for any recipient").assertExists()
            text("Always allow for this recipient only").performClick()
            waitNode(hasText("1 skipped"))
        }

    @Test
    fun draftReadBeforeSendNeverGrantsRecipientAccess() =
        withReviewedDraft(prompt = gmailPrompt().copy(title = "Allow Okou to use get_draft?")) {
            fixture ->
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
        withReviewedDraft { fixture ->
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
            mailDraft("Already sent").copy(status = Status.SENT, bounces = listOf(mailBounce))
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
                fixture.setSecondDraft(mailDraft("Quarterly follow-up").copy(status = Status.SENT))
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
        val page2DraftId = extraIds[18]
        lateinit var releasePage2: CompletableDeferred<Unit>
        withBatch(
            moreDrafts = extraDrafts,
            waitFor = hasText("Page 1 of 2"),
            configure = { fixture ->
                releasePage2 = fixture.gate()
                fixture.reviewStreamHandler = {
                    flow {
                        emit(MailReviewItem(firstMailId.uppercase(), mailDraft().toReviewDraft()))
                        emit(
                            MailReviewItem(
                                secondMailId,
                                mailDraft("Quarterly follow-up").toReviewDraft(),
                            ),
                        )
                        for (id in extraIds.take(18)) {
                            emit(MailReviewItem(id, extraDrafts.getValue(id).toReviewDraft()))
                        }
                        releasePage2.await()
                        // Deliver page-2 rows out of order with mixed-case IDs and a duplicate.
                        emit(
                            MailReviewItem(
                                extraIds[19].uppercase(),
                                extraDrafts.getValue(extraIds[19]).toReviewDraft(),
                            ),
                        )
                        emit(
                            MailReviewItem(
                                page2DraftId.uppercase(),
                                extraDrafts.getValue(page2DraftId).toReviewDraft(),
                            ),
                        )
                        emit(MailReviewItem(firstMailId, mailDraft().toReviewDraft()))
                        emit(MailReviewItem(unavailableMailId, draft = null))
                    }
                }
            },
        ) { fixture ->
            waitNode(checkboxTag(firstMailId) and isEnabled())
            assertTextNotShown("Extra draft 19")
            // Streaming review populates page-1 headers progressively without eager per-draft GETs.
            onIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReviewStreams)
                assertEquals(listOf(firstMailId), fixture.reads)
            }
            checkbox(firstMailId).performClick()
            selectAll().assertToggle(ToggleableState.Indeterminate)
            panelText("1 selected").assertIsDisplayed()
            panelText("Send 1").assertIsEnabled()

            // Release page-2 items while page-1 selection is active.
            releasePage2.complete(Unit)
            // Navigate to page 2: page 1 selection stays verified and selected without extra reads.
            panelText("Next").performClick()
            waitText("Page 2 of 2")
            waitNode(checkboxTag(page2DraftId) and isEnabled())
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

            // Closing and reopening the panel keeps both pages' rows and actions available without
            // eager per-draft GETs.
            clickBack()
            assertPanelClosed()
            openBatch()
            waitText("Page 1 of 2")
            waitNode(checkboxTag(firstMailId) and isEnabled())
            checkbox(firstMailId).performClick()
            panelText("Send 1").assertIsEnabled()
            panelText("Next").performClick()
            waitText("Page 2 of 2")
            waitNode(checkboxTag(page2DraftId) and isEnabled())
            node(batchRow("Extra draft 19")).performScrollTo().assertIsDisplayed()
            checkbox(page2DraftId).performClick()
            panelText("2 selected").assertIsDisplayed()
            panelText("Send 2").assertIsEnabled()
            onIdle {
                assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReviewStreams)
                assertEquals(listOf(firstMailId, page2DraftId), fixture.reads)
            }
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
                    queuedId to mailDraft("Queued draft").copy(status = Status.QUEUED),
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
            onIdle { fixture.replaceFirstDraft(mailDraft().copy(status = Status.QUEUED)) }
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
                            BatchResult(
                                firstMailId,
                                BatchOutcome.SENT,
                                mailDraft().copy(status = Status.SENT),
                            ),
                            BatchResult(secondMailId, BatchOutcome.QUEUED),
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

            awaitNode(hasText("1 sent · 1 queued")).assertIsDisplayed().assert(politeLiveRegion)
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
                assertAllTrue(secondMailId !in fixture.reads, thirdId !in fixture.reads)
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
            waitText("Couldn’t check whether Gmail review is required. Try again.")
            onIdle { assertTrue(fixture.batchSends.isEmpty()) }
            checkbox(firstMailId).assertIsOn()
            fixture.switchFailure = null
            panelText("Send 1").performClick()
            text("Send 1 email?").assertIsDisplayed()
            dialogAction("Send 1").performClick()
            waitText("1 sent")
            onIdle { assertEquals(listOf(listOf(firstMailId)), fixture.batchSends) }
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
            val diagnostic = "Pre-confirmation batch Discard should use the Error color"
            assertTrue(diagnostic, containsColor(footerPixels, colors.error))
            val reason =
                "Pre-confirmation batch Discard should not use the amber primary action color"
            assertFalse(reason, containsColor(footerPixels, okouColors(dark = false).primaryAction))
            footerDiscard.performClick()
            val confirmDiscard = dialogAction("Discard").assertIsDisplayed()
            val actual = containsColor(confirmDiscard.captureToImage().toPixelMap(), colors.error)
            assertTrue("Confirmation dialog Discard should render in Error color", actual)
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
                            BatchResult(
                                id,
                                BatchOutcome.SENT,
                                mailDraft().copy(status = Status.SENT),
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
            awaitNode(sendingFooterButton).assertIsNotEnabled().assertIsFocused()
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
                    val batchResult = BatchResult(firstMailId, BatchOutcome.FAILED)
                    MailDraftBatchSendResponse(
                        listOf(batchResult, BatchResult(secondMailId, BatchOutcome.RATE_LIMITED)),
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
            val message =
                "Expected footer action (${sendBounds.bottom}) within panel (${panelBounds.bottom})"
            assertTrue(message, sendBounds.bottom <= panelBounds.bottom)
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
            val expectedFontSize = okouTypography(GeistFontFamily).bodyLarge.fontSize
            assertEquals(expectedFontSize, titleLayouts.single().layoutInput.style.fontSize)
            val selectAllBounds = selectAll().getUnclippedBoundsInRoot()
            val rowCheckboxBounds = checkbox(firstMailId).getUnclippedBoundsInRoot()
            val rowCheckboxCenterX = (rowCheckboxBounds.left + rowCheckboxBounds.right) / 2f
            val selectAllCheckboxCenterX = selectAllBounds.left + 24.dp
            val message =
                "Expected select-all checkbox center ($selectAllCheckboxCenterX) to align " +
                    "with batch checkbox center ($rowCheckboxCenterX)"
            assertTrue(message, abs((selectAllCheckboxCenterX - rowCheckboxCenterX).value) <= 1f)
            val selectAllTitleBounds = titleNode.getUnclippedBoundsInRoot()
            val batchTitleBounds =
                compose
                    .onNode(inPanel and hasText("Release review"), useUnmergedTree = true)
                    .getUnclippedBoundsInRoot()
            val reason =
                "Expected select-all label (${selectAllTitleBounds.left}) to align " +
                    "with batch row title (${batchTitleBounds.left})"
            assertTrue(reason, abs((selectAllTitleBounds.left - batchTitleBounds.left).value) <= 1f)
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

    private fun withReviewedDraft(
        expectedChoice: String = "ALLOW_TOOL_ALWAYS",
        prompt: GmailSendResult.Approval = gmailPrompt(),
        block: (Fixture) -> Unit,
    ) =
        withBatch(
            draft = mailDraft().copy(gmailMessageId = "revision"),
            waitFor = hasText("Quarterly follow-up"),
            configure = { fixture ->
                fixture.reviewedGmail = true
                fixture.onReviewed = { _, _, answer ->
                    if (answer == null) prompt
                    else {
                        assertEquals(GmailAnswer("first", expectedChoice), answer)
                        GmailSendResult.Declined
                    }
                }
            },
        ) { fixture ->
            checkbox(firstMailId).performClick()
            panelText("Send 1").performClick()
            dialogAction("Send 1").performClick()
            block(fixture)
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
                if (isRgbClose(pixels[x, y], target, 0.05f)) return true
            }
        }
        return false
    }
}
