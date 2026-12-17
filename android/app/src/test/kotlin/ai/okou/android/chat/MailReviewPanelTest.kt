package ai.okou.android.chat

import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.R
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItemReason as BounceReason
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.auth.WorkspaceFeatureSwitches
import ai.okou.android.connectors.ConnectorAuthorization
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.connectors.ConnectorResult
import ai.okou.android.resolvePalette
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ProvidedValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class MailReviewPanelTest : MailReviewPanelFixture() {

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun mailPlacementAndBatchNavigationShareReviewAndKeepInlineLinks() =
        withMailFixture(batchEnabled = true, keyboard = true) { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            waitText("Release campaign")
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(listOf(firstMailId), fixture.reads)
            }
            compose.onNodeWithText("Release campaign").performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").assertIsFocused()
            waitText("Quarterly follow-up")
            compose
                .onNode(batchRow and hasText("Email draft unavailable"))
                .assertIsDisplayed()
                .assert(!hasClickAction())
            compose.runOnIdle { assertEquals(listOf(firstMailId, secondMailId), fixture.reads) }
            compose.onNodeWithText("Quarterly follow-up").performClick()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Quarterly follow-up").assertIsDisplayed()
            compose.onNodeWithText("Quarterly follow-up").performClick()
            compose.onNodeWithContentDescription("Back").assertIsFocused().performKeyInput {
                pressKey(Key.Escape)
            }
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.onNode(mailCard and hasText("Release campaign")).assertIsFocused()
            compose.onNodeWithText("Read the inline draft here.").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w320dp-h460dp")
    fun batchBackRestoresKeyboardFocusAndScrollInAShortWindow() {
        val moreDrafts =
            (1..6).associate { index ->
                "00000000-0000-4000-8000-00000000000$index" to mailDraft("Additional email $index")
            }
        withMailFixture(batchEnabled = true, moreDrafts = moreDrafts, keyboard = true) {
            openBatch()
            val row = batchRow and hasText("Additional email 6")
            waitNode(row)
            val selected = compose.onNode(row)
            selected.performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(72.dp)
            selected.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val before = selected.getUnclippedBoundsInRoot().top
            selected.performKeyInput { pressKey(Key.Enter) }
            compose.onNodeWithText("Subject").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            selected.assertIsDisplayed().assertIsFocused()
            assertEquals(before, selected.getUnclippedBoundsInRoot().top)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h620dp")
    fun returningFromDraftRestoresBatchScrollAndFocusedRowAtBothMotionScales() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = compose.activity.contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val originalScale = Settings.Global.getString(resolver, setting)
        instrumentation.setInTouchMode(false)
        withMailFixture(
            batchEnabled = true,
            precedingUnavailable = List(16) { index -> "unavailable-$index" },
            mount = false,
            onFinally = {
                try {
                    Settings.Global.putString(resolver, setting, originalScale)
                } finally {
                    instrumentation.resetInTouchMode()
                }
            },
        ) { fixture ->
            Settings.Global.putFloat(resolver, setting, 1f)
            content(fixture)
            val batchCard = mailCard and hasText("Release campaign") and hasClickAction()
            waitNode(batchCard)
            compose.onNode(batchCard).performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            val draftRow = batchRow and hasText("Quarterly follow-up")
            waitNode(draftRow)
            val row = compose.onNode(draftRow)
            row.performScrollTo().assertIsDisplayed()
            row.performSemanticsAction(SemanticsActions.RequestFocus).assertIsFocused()
            val rowBounds = row.getUnclippedBoundsInRoot()
            val detail = compose.onNodeWithText("Review this email before sending.")
            val back = compose.onNodeWithContentDescription("Back")

            for (scale in listOf(1f, 0f)) {
                compose.runOnIdle { Settings.Global.putFloat(resolver, setting, scale) }
                compose.waitForIdle()
                compose.mainClock.autoAdvance = false
                try {
                    row.performClick()
                    compose.mainClock.advanceTimeBy(48)
                    row.assertDoesNotExist()
                    val enteringLeft = detail.getUnclippedBoundsInRoot().left
                    compose.mainClock.advanceTimeBy(300)
                    val settledLeft = detail.getUnclippedBoundsInRoot().left
                    if (scale == 0f) assertEquals(settledLeft, enteringLeft)
                    else assertTrue(enteringLeft > settledLeft)

                    back.performClick()
                    compose.mainClock.advanceTimeBy(48)
                    detail.assertDoesNotExist()
                    val popLeft = row.getUnclippedBoundsInRoot().left
                    if (scale == 0f) assertEquals(rowBounds.left, popLeft)
                    else assertTrue(popLeft < rowBounds.left)
                    compose.mainClock.advanceTimeBy(300)
                    row.assertIsDisplayed().assertIsFocused()
                    assertEquals(rowBounds, row.getUnclippedBoundsInRoot())
                } finally {
                    compose.mainClock.autoAdvance = true
                }
            }
        }
    }

    @Test
    fun unavailableStoredBatchKeepsItsMarkdownLink() =
        withMailFixture(
            batchEnabled = true,
            batchFailure = ApiFailure.Http(404, null, null, null),
        ) { fixture ->
            compose.waitUntil(10_000) { fixture.model.isBatchUnavailable(mailBatchId) }
            compose.onAllNodesWithTag("mail-review-card").assertCountEquals(1)
            compose.onNodeWithText("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(listOf(firstMailId), fixture.reads)
                fixture.showConversation = false
            }
            compose.waitUntilDoesNotExist(mailCard, 5_000)
            compose.runOnIdle { fixture.showConversation = true }
            waitText("Release campaign", 5_000)
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.runOnIdle { fixture.resync() }
            compose.runOnIdle { assertEquals(listOf(mailBatchId), fixture.batchReads) }
        }

    @Test
    fun disabledBatchStaysALinkAndDeleteRequiresConfirmation() =
        withMailFixture(batchEnabled = false) { fixture ->
            waitText("Release campaign")
            compose.onAllNodesWithTag("mail-review-card").assertCountEquals(1)
            compose.onNodeWithText("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Send").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithText("Delete").performClick()
            compose.onNodeWithText("Delete email draft?").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, fixture.deletes) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Delete").performClick()
            confirmDeleteDraft()
            compose.onNode(hasText("Deleted") and inPanel).assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, fixture.deletes) }
        }

    @Test
    fun initialReadFailureShowsOneMessageAndRecoversOnReopening() =
        withMailFixture(batchEnabled = false, readFailure = ApiFailure.IncompatibleResponse()) {
            fixture ->
            compose.onNodeWithTag("mail-review-card").performClick()
            val failure = hasText("Couldn’t load this draft.") and inPanel
            waitNode(failure)
            compose.onAllNodes(failure).assertCountEquals(1)
            assertTextNotShown("Check status", "Send")
            compose.onNodeWithContentDescription("Back").performClick()
            compose.runOnIdle { fixture.readFailure = null }
            compose.onNodeWithTag("mail-review-card").performClick()
            waitText("Review this email before sending.")
            compose.onNodeWithText("Send").assertIsDisplayed()
        }

    @Test
    fun openAttachmentPreviewReloadsAfterGmailReplacesTheMessage() {
        val original =
            mailDraft()
                .copy(
                    gmailMessageId = "original-message",
                    attachments = listOf(MailDraftAttachment("notes.txt", "text/plain", 13, "1")),
                )
        withMailFixture(
            batchEnabled = false,
            draft = original,
            configure = { it.partText = "Original note" },
        ) { fixture ->
            compose.onNodeWithTag("mail-review-card").performClick()
            compose
                .onNodeWithText("notes.txt")
                .performScrollTo()
                .assertIsDisplayed()
                .assertHeightIsAtLeast(72.dp)
                .assert(hasClickAction())
                .performClick()
            waitText("Original note")

            compose.runOnIdle {
                fixture.partText = "Replaced note"
                fixture.replaceFirstDraft(original.copy(gmailMessageId = "replacement-message"))
            }

            waitText("Replaced note")
            compose.onNodeWithText("Original note").assertDoesNotExist()
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun reconnectTargetsTheDraftAccountEvenWhenAnotherAccountIsDefault() {
        val defaultId = "10000000-0000-4000-8000-000000000014"
        withConnectorAuthorization(
            setup = { connectors ->
                connectors.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
                connectors.addAccount("gmail", defaultId, "Default mailbox")
                connectors.selectDefaultAccount(defaultId)
            },
        ) { _, authorization ->
            withMailFixture(
                batchEnabled = false,
                draft = reconnectDraft(),
                authorization = authorization,
            ) {
                compose.onNodeWithTag("mail-review-card").performClick()
                compose.onNodeWithText("Reconnect").performClick()
                val matched =
                    hasText("Draft mailbox") and hasAnyAncestor(hasTestTag("connector-sheet"))
                waitNode(matched)
                compose.onNode(matched).assertIsDisplayed()
                assertTextNotShown("Default mailbox", "Send")
            }
        }
    }

    @Test
    fun batchMemberTurningUnavailableKeepsLoadedSiblingWithoutRefetching() =
        withMailFixture(batchEnabled = true) { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            waitText("Release campaign")
            compose.onNodeWithText("Release campaign").performClick()
            waitText("Quarterly follow-up")
            compose.onNodeWithText("Quarterly follow-up").performClick()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(firstMailId, secondMailId), fixture.reads)
                fixture.makeFirstBatchMemberUnavailable()
            }
            compose.waitUntil(10_000) {
                fixture.model.batches.value[mailBatchId]?.batch?.drafts?.first()?.status == null
            }
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, fixture.reads.count { it == secondMailId }) }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun draftCardKeepsItsHeightAndLosesItsChevronAndActionWhenDeleted() {
        val draft = mailDraft().copy(to = emptyList(), detailAvailable = false)
        withMailFixture(batchEnabled = false, draft = draft) { fixture ->
            waitText("Draft")
            val card = compose.onNodeWithTag("mail-review-card")
            card.assertHeightIsEqualTo(60.dp).assertHasClickAction()
            val chevron =
                compose.onNodeWithTag("resource-card-trailing-icon", useUnmergedTree = true)
            chevron.assertWidthIsEqualTo(24.dp).assertHeightIsEqualTo(24.dp)
            val tint = resolvePalette(UserPreferencesColorTheme.DEFAULT, false).onSurfaceVariant
            assertTrue(
                "Mail chevron should render in OnSurfaceVariant",
                tint.toArgb() in chevron.captureToImage().toPixelMap().buffer,
            )

            compose.runOnIdle {
                fixture.replaceFirstDraft(draft.copy(status = MailDraftStatus.DELETED))
            }
            waitText("Deleted")
            card.assertHeightIsEqualTo(60.dp).assertHasNoClickAction().assert(isFocusable())
            chevron.assertDoesNotExist()
            compose.onNodeWithText("No recipients").assertDoesNotExist()
        }
    }

    @Test
    fun queuedDraftShowsItsStatusAcrossCardBatchAndDetailAndCanBeChecked() {
        val queued = mailDraft().copy(status = MailDraftStatus.QUEUED)
        withMailFixture(batchEnabled = true, draft = queued) { fixture ->
            val queuedCard = mailCard and hasText("Queued")
            waitNode(queuedCard)
            compose.onNode(queuedCard).assertIsDisplayed()
            openBatch()
            compose.onNode(batchRow and hasText("Queued")).assertIsDisplayed().performClick()
            compose.onNode(hasText("Queued") and inPanel).assertIsDisplayed()
            compose
                .onNodeWithText("Queued to send shortly. Status updates automatically once sent.")
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertTextNotShown("Send", "Delete")
            compose.runOnIdle { fixture.setFirstDraft(queued.copy(status = MailDraftStatus.SENT)) }
            compose.onNodeWithText("Check status").performClick()
            waitNode(hasText("Sent") and inPanel)
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNode(batchRow and hasText("Sent")).assertIsDisplayed()
            compose.onNode(mailCard and hasText("Sent")).assertIsDisplayed()
        }
    }

    @Test
    fun batchQueuedStatusLocksWritesWhileOlderDraftDetailsAreVisible() {
        val draft = mailDraft()
        val release = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = true,
            draft = draft,
            onFinally = { release.complete(Unit) },
        ) { fixture ->
            openBatch()
            compose.onNode(batchRow and hasText(draft.subject)).performClick()
            compose.onNodeWithText("Send").assertIsEnabled()
            compose.runOnIdle {
                fixture.firstDraftReadGate = release
                fixture.setFirstDraft(draft.copy(status = MailDraftStatus.QUEUED))
                fixture.invalidateFirstDraft()
            }
            waitNode(hasText("Queued") and inPanel)
            compose.onNodeWithText("Check status").assertIsDisplayed()
            assertTextNotShown("Send", "Delete")
            compose
                .onNodeWithText("Review this email before sending.")
                .performScrollTo()
                .assertIsDisplayed()
        }
    }

    @Test
    fun queuedDraftRequiringReconnectShowsReconnectInsteadOfQueuedDetail() =
        withConnectorAuthorization(
            setup = { it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox") },
        ) { _, authorization ->
            withMailFixture(
                batchEnabled = true,
                draft = reconnectDraft(status = MailDraftStatus.QUEUED, detailAvailable = false),
                authorization = authorization,
            ) {
                val reconnectCard = mailCard and hasText("Reconnect required")
                waitNode(reconnectCard)
                compose.onNode(reconnectCard).assertIsDisplayed()
                openBatch()
                compose
                    .onNode(batchRow and hasText("Reconnect required"))
                    .assertIsDisplayed()
                    .performClick()
                compose.onNode(hasText("Reconnect required") and inPanel).assertIsDisplayed()
                compose.onNodeWithText("Reconnect").assertIsDisplayed()
                compose.onNodeWithText("Check status").assertIsDisplayed()
                compose
                    .onNodeWithText("Draft details are unavailable.")
                    .performScrollTo()
                    .assertIsDisplayed()
                assertTextNotShown(
                    "Queued to send shortly. Status updates automatically once sent.",
                    "Send",
                    "Delete",
                )
            }
        }

    @Test
    fun staleReconnectDraftDoesNotOverrideQueuedBatchStatusWhileRefreshing() =
        withConnectorAuthorization(
            setup = { it.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox") },
        ) { _, authorization ->
            val release = CompletableDeferred<Unit>()
            withMailFixture(
                batchEnabled = true,
                draft = reconnectDraft(detailAvailable = false),
                authorization = authorization,
                onFinally = { release.complete(Unit) },
            ) { fixture ->
                openBatch()
                val row = batchRow and hasText("Reconnect required")
                waitNode(row)
                compose.onNode(row).performClick()
                compose.onNodeWithText("Reconnect").assertIsDisplayed()
                compose.runOnIdle {
                    fixture.firstDraftReadGate = release
                    fixture.setFirstDraft(mailDraft().copy(status = MailDraftStatus.QUEUED))
                    fixture.invalidateFirstDraft()
                }
                waitNode(hasText("Queued") and inPanel)
                compose
                    .onNodeWithText(
                        "Queued to send shortly. Status updates automatically once sent.",
                    )
                    .assertIsDisplayed()
                compose.onNodeWithText("Check status").assertIsDisplayed()
                assertTextNotShown("Reconnect", "Send")
                release.complete(Unit)
                waitText("Review this email before sending.")
                compose.onNode(hasText("Queued") and inPanel).assertIsDisplayed()
                compose.onNodeWithText("Send").assertDoesNotExist()
            }
        }

    @Test
    fun unconfirmedSendAnnouncesTheStatusThenShowsQueuedAndRestoresWritesAfterRevert() {
        val draft = mailDraft()
        withMailFixture(
            batchEnabled = false,
            draft = draft,
            sendFailure = ApiFailure.Http(502, null, null, null),
        ) { fixture ->
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Send").performClick()
            val message =
                "Couldn’t confirm whether this email was sent. Check status before taking further action."
            waitText(message)
            compose
                .onNodeWithText(message)
                .assertIsDisplayed()
                .assert(
                    SemanticsMatcher.expectValue(
                        SemanticsProperties.LiveRegion,
                        LiveRegionMode.Polite,
                    ),
                )
            assertTextNotShown("Send", "Delete")
            compose.runOnIdle { fixture.setFirstDraft(draft.copy(status = MailDraftStatus.QUEUED)) }
            compose.onNodeWithText("Check status").performClick()
            val queued = "Queued to send shortly. Status updates automatically once sent."
            waitText(queued)
            compose.onNodeWithText(queued).assertIsDisplayed()
            assertTextNotShown(message, "Send")

            compose.runOnIdle { fixture.replaceFirstDraft(draft) }
            compose.onNodeWithText("Send").assertIsEnabled()
            compose.onNodeWithText("Delete").assertIsEnabled()
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.runOnIdle { assertEquals(listOf(firstMailId), fixture.sends) }
        }
    }

    @Test
    fun sendingDraftOffersCheckStatusInReviewPanel() {
        val sending = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
        withMailFixture(
            batchEnabled = false,
            draft = sending.copy(status = MailDraftStatus.SENDING),
        ) { fixture ->
            waitText("Sending…")
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Check status").assertIsDisplayed()
            compose.runOnIdle { fixture.setFirstDraft(sending.copy(status = MailDraftStatus.SENT)) }
            compose.onNodeWithText("Check status").performClick()
            waitNode(hasText("Sent") and inPanel)
            compose.onNodeWithText("Sent email").assertIsDisplayed()
            compose.onNodeWithText("Check status").assertDoesNotExist()
        }
    }

    @Test
    fun checkStatusShowsDisabledCheckingLabelWhileInFlight() {
        val sending = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
        val release = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = false,
            draft = sending.copy(status = MailDraftStatus.SENDING),
            onFinally = { release.complete(Unit) },
        ) { fixture ->
            waitText("Sending…")
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Check status").assertIsEnabled()

            compose.runOnIdle {
                fixture.firstDraftReadGate = release
                fixture.setFirstDraft(sending.copy(status = MailDraftStatus.QUEUED))
            }
            compose.onNodeWithText("Check status").performClick()
            waitText("Checking…")
            compose.onNodeWithText("Checking…").assertIsDisplayed().assertIsNotEnabled()
            compose.onNodeWithText("Check status").assertDoesNotExist()

            release.complete(Unit)
            waitNode(hasText("Check status") and isEnabled())
            compose.onNodeWithText("Checking…").assertDoesNotExist()
        }
    }

    @Test
    fun parameterizedJsonAttachmentContentTypePreviewsTextAndCleansStaleTempFiles() {
        val mailDir = compose.activity.cacheDir.resolve("chat-attachments/mail").apply { mkdirs() }
        val orphaned = File(mailDir, "mail-orphaned.part").apply { writeText("stale") }
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment(
                                "payload.json",
                                "application/json; charset=utf-8",
                                12,
                                "1",
                            ),
                        ),
                )
        withMailFixture(
            batchEnabled = false,
            draft = draft,
            configure = { it.partText = """{"ok":true}""" },
        ) {
            compose.onNodeWithTag("mail-review-card").performClick()
            compose
                .onNodeWithText("payload.json")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            waitNode(hasTestTag("artifact_json_preview"))
            compose.onNodeWithText("\"ok\": true", substring = true).assertIsDisplayed()
            compose.onNodeWithTag("artifact_preview_title").assertIsDisplayed()
            compose.onNodeWithText("Open with").assertDoesNotExist()
            assertTrue(!orphaned.exists())
            compose
                .onNode(
                    hasContentDescription("Back") and
                        hasAnyAncestor(hasTestTag("artifact_image_toolbar")),
                )
                .performClick()
            compose.waitUntil(10_000) { mailDir.listFiles().orEmpty().isEmpty() }
        }
    }

    @Test
    fun attachmentPreviewStaysClosedAfterReconnectRestoresAccess() {
        val original =
            mailDraft()
                .copy(
                    attachments = listOf(MailDraftAttachment("notes.txt", "text/plain", 13, "1")),
                )
        withMailFixture(
            batchEnabled = false,
            draft = original,
            configure = { it.partText = "Attachment body" },
        ) { fixture ->
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("notes.txt").performScrollTo().assertIsDisplayed().performClick()
            waitText("Attachment body")

            compose.runOnIdle {
                fixture.replaceFirstDraft(
                    original.copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    ),
                )
            }
            waitText("Reconnect required")
            compose.onNodeWithText("Attachment body").assertDoesNotExist()

            compose.runOnIdle { fixture.replaceFirstDraft(original) }
            waitText("Review this email before sending.")
            compose.onNodeWithText("Attachment body").assertDoesNotExist()
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class MailReviewBehaviorTest : MailReviewPanelFixture() {
    @Test
    fun anUnavailableInlineBatchOnlyOpensReviewOnTheFirstTap() {
        val batchRead = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = true,
            batchFailure = ApiFailure.Http(404, null, null, null),
            inlineBatch = true,
            configure = { it.batchReadGate = batchRead },
            onFinally = { batchRead.complete(Unit) },
        ) { fixture ->
            val link = compose.onNodeWithText("Read the inline batch here.")
            compose.runOnIdle { assertEquals(0, fixture.switchReads) }
            link.performFirstLinkClick()
            compose.waitUntilExactlyOneExists(hasTestTag("mail-review-panel"), 10_000)
            compose.runOnIdle { batchRead.complete(Unit) }
            compose.waitUntil(10_000) { fixture.model.isBatchUnavailable(mailBatchId) }
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle { assertEquals(1, fixture.externalLinks.size) }

            link.performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(2, fixture.externalLinks.size)
                assertEquals(fixture.externalLinks.first(), fixture.externalLinks.last())
            }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun batchWaitsForSwitchAndMountedMailRefreshesAfterPauseWithoutStop() {
        val release = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = true,
            configure = {
                it.switchGate = release
                it.switchFailure = ApiFailure.IncompatibleResponse()
            },
            onFinally = { release.complete(Unit) },
        ) { fixture ->
            compose.waitUntilNodeCount(mailCard, 2, 10_000)
            compose.onNode(mailCard and !hasClickAction()).assertIsDisplayed()
            compose.runOnIdle {
                assertNull(fixture.model.switches.value.batchEnabled)
                assertTrue(fixture.batchReads.isEmpty())
                release.complete(Unit)
            }
            compose.waitUntil(10_000) { fixture.model.switches.value.failed }

            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.STARTED)
            compose.runOnUiThread { fixture.switchFailure = null }
            scenario.moveToState(Lifecycle.State.RESUMED)
            openBatch()
            compose.onNodeWithText("Quarterly follow-up").performClick()

            scenario.moveToState(Lifecycle.State.STARTED)
            compose.runOnUiThread {
                fixture.setSecondDraft(mailDraft("Refreshed subject").copy(body = "Refreshed body"))
                assertEquals(
                    "Review this email before sending.",
                    fixture.model.state.value[secondMailId]?.draft?.body,
                )
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitText("Refreshed body")
            compose.runOnIdle {
                assertEquals(3, fixture.switchReads)
                assertTrue(fixture.batchReads.size > 1)
            }
        }
    }

    @Test
    fun standaloneBatchRetriesAnUnknownCapabilityWhenTapped() =
        withMailFixture(
            batchEnabled = true,
            configure = { it.switchFailure = ApiFailure.IncompatibleResponse() },
        ) { fixture ->
            val failedCard = mailCard and hasText("Couldn’t load this mail batch.")
            compose.waitUntilExactlyOneExists(failedCard, 5_000)
            compose.runOnIdle {
                assertTrue(fixture.batchReads.isEmpty())
                fixture.switchFailure = null
            }
            compose.onNode(failedCard).assertHasClickAction().performClick()
            openBatch()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun mailReconnectKeepsItsReceiptAcrossStopAndReviewTeardown() =
        withConnectorAuthorization { connectors, authorization ->
            val repaired = mailDraft()
            val draft =
                repaired.copy(accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT)
            val holdAccountRead = CountDownLatch(1)
            withMailFixture(
                batchEnabled = false,
                draft = draft,
                authorization = authorization,
                mount = false,
            ) { fixture ->
                // Deliver navigation in the same turn as the verification result, ahead of its
                // owner.
                val navigation =
                    CoroutineScope(Dispatchers.Unconfined).launch {
                        authorization.uiState.first {
                            it.action?.result == ConnectorResult.Authorized
                        }
                        fixture.model.hideReconnect(firstMailId)
                    }
                try {
                    content(fixture)
                    compose.onNodeWithTag("mail-review-card").performClick()
                    compose.onNodeWithText("Reconnect").performClick()
                    compose.waitUntilExactlyOneExists(hasTestTag("connector-sheet"), 5_000)
                    compose.waitUntil(5_000) {
                        compose.runOnIdle { authorization.uiState.value.canChangeAccounts }
                    }
                    compose.runOnIdle {
                        authorization.startAuthorization(null, "oauth", emptyMap())
                    }
                    compose.waitUntil(5_000) {
                        compose.runOnIdle {
                            val action = authorization.uiState.value.action
                            action?.authorization is ConnectorAuthorization.Browser && !action.busy
                        }
                    }
                    compose.runOnIdle {
                        connectors.authorizeGmail()
                        connectors.accountsReplyGate = holdAccountRead
                        authorization.openBrowser { true }
                        authorization.checkAuthorization()
                    }
                    compose.waitUntil(5_000) {
                        compose.runOnIdle {
                            authorization.uiState.value.action?.reconciling == true
                        }
                    }

                    val scenario = compose.activityRule.scenario
                    scenario.moveToState(Lifecycle.State.CREATED)
                    // Drive the main looper directly while Compose has no resumed window.
                    val mainLooper = shadowOf(Looper.getMainLooper())
                    connectors.failAccountReads = true
                    holdAccountRead.countDown()
                    compose.waitUntil(5_000) {
                        mainLooper.idle()
                        authorization.uiState.value.action?.busy == false
                    }
                    connectors.failAccountReads = false
                    mainLooper.idleFor(3, TimeUnit.SECONDS)
                    val pending = checkNotNull(authorization.uiState.value.action)
                    assertTrue(pending.reconciling)
                    assertFalse(pending.busy)
                    scenario.onActivity { assertFalse(fixture.model.closeReconnect(firstMailId)) }

                    val finalRead = CountDownLatch(1)
                    connectors.accountsReplyGate = finalRead
                    try {
                        scenario.moveToState(Lifecycle.State.RESUMED)
                        val cancel =
                            hasText("Cancel") and hasAnyAncestor(hasTestTag("connector-sheet"))
                        compose.onNode(cancel).assertIsNotEnabled()
                        compose.runOnIdle {
                            fixture.setFirstDraft(repaired)
                            fixture.showReview = false
                        }
                        compose.waitUntilDoesNotExist(hasTestTag("connector-sheet"), 5_000)
                        assertEquals(false, fixture.model.reconnect.value?.presented)
                    } finally {
                        finalRead.countDown()
                    }
                    compose.waitUntil(5_000) {
                        compose.runOnIdle {
                            fixture.model.reconnect.value == null &&
                                fixture.model.state.value[firstMailId]?.draft == repaired
                        }
                    }
                    compose.runOnIdle { fixture.showReview = true }
                    waitNode(hasText("Send") and hasClickAction(), 5_000)
                    compose.onNodeWithTag("connector-sheet").assertDoesNotExist()
                } finally {
                    navigation.cancel()
                    holdAccountRead.countDown()
                }
            }
        }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun genericPngMailAttachmentOpensTheInlineImagePreview() {
        val draft =
            mailDraft()
                .copy(
                    attachments =
                        listOf(
                            MailDraftAttachment("Chart.PNG", "application/octet-stream", 16, "1"),
                        ),
                )
        withMailFixture(
            batchEnabled = false,
            draft = draft,
            configure = { it.partBytes = mailDiagramPng() },
        ) {
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Chart.PNG").performScrollTo().performClick()
            val image = hasContentDescription("Chart.PNG")
            compose.waitUntilExactlyOneExists(image, 5_000)
            compose.onNode(image).assertIsDisplayed()
            compose
                .onNodeWithContentDescription(
                    compose.activity.getString(R.string.artifact_image_actions),
                )
                .assertIsDisplayed()
            assertTextNotShown("Open", "Open with")
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun aLargeBatchReadsOnlyItsCurrentPage() {
        val additional =
            (1..24).associate { index ->
                "additional-$index" to mailDraft("Additional email $index")
            }
        withMailFixture(batchEnabled = true, moreDrafts = additional) { fixture ->
            openBatch()
            waitText("Additional email 18")
            compose.onNodeWithText("Page 1 of 2").assertIsDisplayed()
            compose.onNodeWithText("Additional email 19").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(
                    listOf(firstMailId, secondMailId) + additional.keys.take(18),
                    fixture.reads,
                )
            }
            compose.onNodeWithText("Next").performClick()
            waitText("Additional email 24")
            compose.onNodeWithText("Page 2 of 2").assertIsDisplayed()
            compose.onNodeWithText("Additional email 18").assertDoesNotExist()
            compose.runOnIdle { assertEquals(additional.keys.toList(), fixture.reads.drop(2)) }
        }
    }

    @Test
    fun unavailableSingleDraftCardHasNoActionAndCcBccDraftShowsBothRecipients() {
        val draft =
            mailDraft()
                .copy(
                    to = emptyList(),
                    cc = listOf("cc@example.com"),
                    bcc = listOf("bcc@example.com", "another@example.com"),
                )
        withMailFixture(batchEnabled = false, draft = draft) { fixture ->
            waitText("Cc cc@example.com · Bcc bcc@example.com +1")
            compose.onNodeWithTag("mail-review-card").assertHasClickAction()
            compose.runOnIdle { fixture.makeFirstBatchMemberUnavailable() }
            waitText("Email draft unavailable")
            compose.onNodeWithTag("mail-review-card").assertHasNoClickAction()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
        }
    }

    @Test
    fun sendAndDeleteShowTheirPendingLabelDuringPreflight() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.setInTouchMode(false)
        val sendRead = CompletableDeferred<Unit>()
        val deleteRead = CompletableDeferred<Unit>()
        try {
            withMailFixture(
                batchEnabled = false,
                sendFailure = ApiFailure.Http(400, null, null, null),
                mount = false,
                onFinally = {
                    sendRead.complete(Unit)
                    deleteRead.complete(Unit)
                },
            ) { fixture ->
                compose.activityRule.scenario.recreate()
                content(fixture)
                waitText("Release review")
                compose.onNodeWithTag("mail-review-card").performClick()
                compose.runOnIdle { fixture.firstDraftReadGate = sendRead }
                val sendButton = compose.onNode(hasText("Send") and inPanel and hasClickAction())
                sendButton.performSemanticsAction(SemanticsActions.RequestFocus) {
                    assertTrue(it())
                }
                sendButton.assertIsFocused().performClick()
                compose
                    .onNode(hasText("Sending…") and inPanel and !hasClickAction())
                    .assertIsDisplayed()
                compose
                    .onNode(hasText("Sending…") and inPanel and hasClickAction())
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
                    .assertIsFocused()
                compose.onNodeWithText("Delete").assertIsNotEnabled()
                sendRead.complete(Unit)
                waitText("Couldn’t complete the action. Check the draft and try again.")

                compose.runOnIdle { fixture.firstDraftReadGate = deleteRead }
                compose.onNodeWithText("Delete").performClick()
                confirmDeleteDraft()
                compose
                    .onNode(hasText("Deleting…") and inPanel and !hasClickAction())
                    .assertIsDisplayed()
                compose
                    .onNode(hasText("Deleting…") and inPanel and hasClickAction())
                    .assertIsDisplayed()
                    .assertIsNotEnabled()
                compose.onNodeWithText("Send").assertIsNotEnabled()
                deleteRead.complete(Unit)
                waitNode(hasText("Deleted") and inPanel)
            }
        } finally {
            instrumentation.resetInTouchMode()
        }
    }

    @Test
    fun nativeBodyStripsNonBodyMarkupAndKeepsFormattingAndAuthorizedCidParts() {
        val known = MailDraftImage("known", "part-1", "Inline diagram")
        val rendered =
            nativeMailBody(
                "Plain fallback",
                """
                <!DOCTYPE html><html><head><title>Hidden title</title>
                <style>p { color: red; }</style></head><body>
                <h2>Important</h2><style type="text/css">Hidden style</style>
                <script>Hidden script</script><template>Hidden template</template>
                <blockquote><p>Quoted line</p><ul><li>A bullet</li></ul></blockquote>
                <p><strong>Bold</strong> <a href="https://example.com/path?a=1&amp;b=2">Safe link</a>
                <a href="javascript:void(0)">Unsupported link</a>
                <a href="https://accounts.google.com@evil.example/">Credential link</a>
                <a href="https://:%70ass@evil.example/">Password-only link</a>
                <img src="cid:known"><img src="cid:unknown"><img src="https://example.com/pixel"></p>
                </body></html>
                """
                    .trimIndent(),
                listOf(known),
            )
        assertTrue(rendered.text.text.startsWith("Important"))
        assertFalse(rendered.text.text.contains("Hidden"))
        assertFalse(rendered.text.text.contains("color: red"))
        assertTrue(rendered.text.text.contains("│ Quoted line"))
        assertTrue(rendered.text.text.contains("• A bullet"))
        assertTrue(rendered.text.spanStyles.any { it.start == 0 && it.item.fontSize.value > 1f })
        val link = rendered.text.getLinkAnnotations(0, rendered.text.length).single()
        assertTrue(rendered.text.text.contains("Credential link"))
        assertTrue(rendered.text.text.contains("Password-only link"))
        assertEquals("Safe link", rendered.text.text.substring(link.start, link.end))
        assertEquals("https://example.com/path?a=1&b=2", (link.item as LinkAnnotation.Url).url)
        assertEquals(listOf(known), rendered.images.values.toList())

        val bodyWithoutVisibleContent =
            nativeMailBody(
                "Untrusted title from HTML conversion",
                "<title>Untrusted title from HTML conversion</title><body></body>",
                emptyList(),
            )
        assertTrue(bodyWithoutVisibleContent.text.text.isBlank())
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun inlineImageUsesItsAspectRatioReusesTheMessageAndReportsReplacementFailure() {
        val draft =
            mailDraft()
                .copy(
                    gmailMessageId = "original",
                    bodyHtml =
                        """<p>Diagram:</p><img src="cid:diagram"><img src="https://example.com/pixel">""",
                    inlineImages = listOf(MailDraftImage("diagram", "figure", "Mail diagram")),
                )
        val original = CompletableDeferred<ByteArray>()
        withMailFixture(
            batchEnabled = false,
            draft = draft,
            configure = { it.readPart = { original.await() } },
            onFinally = { original.complete(ByteArray(0)) },
        ) { fixture ->
            waitText("Release review")
            compose.onNodeWithTag("mail-review-card").performClick()
            waitNode(hasContentDescription("Loading image…"))
            compose.onNodeWithText("Loading image…").assertDoesNotExist()
            original.complete(mailDiagramPng())
            val image = compose.onNodeWithContentDescription("Mail diagram")
            waitNode(hasContentDescription("Mail diagram"))
            val bounds = image.getUnclippedBoundsInRoot()
            val width = (bounds.right - bounds.left).value
            val height = (bounds.bottom - bounds.top).value
            assertEquals(2f, width / height, 0.1f)
            compose.onNodeWithContentDescription("Back").performClick()

            compose.onNodeWithTag("mail-review-card").performClick()
            waitNode(hasContentDescription("Mail diagram"))
            image.assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf("figure"), fixture.partReads)
                fixture.readPart = { throw ApiFailure.Http(404, null, null, null) }
                fixture.replaceFirstDraft(draft.copy(gmailMessageId = "replacement"))
            }
            waitText("Image unavailable")
            compose.runOnIdle { assertEquals(listOf("figure", "figure"), fixture.partReads) }
        }
    }

    @Test
    fun providerHandoffUsesTheGmailAccountAndMessageOrTheOutlookWebLink() {
        val draft =
            mailDraft()
                .copy(
                    from = "sender+work@example.com",
                    gmailDraftId = "draft-id",
                    gmailMessageId = "message/id",
                    gmailThreadId = "thread/id",
                )
        val gmail = checkNotNull(draft.providerReviewUrl(MailDraftStatus.DRAFT))
        assertEquals("mail.google.com", gmail.host)
        assertEquals(draft.from, gmail.queryParameter("authuser"))
        assertEquals("drafts?compose=message%2Fid", gmail.encodedFragment)
        assertEquals(
            "all/thread%2Fid",
            draft.providerReviewUrl(MailDraftStatus.SENT)?.encodedFragment,
        )
        assertNull(draft.providerReviewUrl(MailDraftStatus.DELETED))

        val link = "https://outlook.office.com/mail/deeplink/read/2?itemId=message%2Fid"
        val outlook = mailDraft(provider = MailDraftProvider.OUTLOOK)
        assertEquals(
            link,
            outlook.copy(outlookWebLink = link).providerReviewUrl(MailDraftStatus.SENT).toString(),
        )
        assertNull(
            outlook.copy(outlookWebLink = "file:///mail").providerReviewUrl(MailDraftStatus.DRAFT),
        )
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class, qualifiers = "en-rUS-w412dp-h892dp")
class MailReviewBounceTest : MailReviewPanelFixture() {
    @Test
    fun returningToMailChecksBounceVisibilityAgainAfterCardsLeave() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
        val release = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = false,
            draft = sent,
            standalone = true,
            onFinally = { release.complete(Unit) },
        ) { fixture ->
            waitNode(mailCard and hasText("Bounced"), 5_000)
            val scenario = compose.activityRule.scenario
            scenario.moveToState(Lifecycle.State.STARTED)
            val beforeResume = compose.runOnUiThread {
                fixture.switchGate = release
                fixture.switchReads
            }
            scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNode(mailCard and hasText("Bounced")).assertIsDisplayed()
            compose.runOnIdle { assertTrue(fixture.switchReads > beforeResume) }

            compose.runOnIdle { fixture.showConversation = false }
            compose.onNode(mailCard).assertDoesNotExist()
            val beforeReturn = compose.runOnIdle {
                fixture.bounceEnabled = false
                fixture.showConversation = true
                fixture.switchReads
            }
            waitNode(mailCard and hasText(sent.subject), 5_000)
            compose.runOnIdle { assertTrue(fixture.switchReads > beforeReturn) }
            compose.onNode(mailCard and hasText("Bounced")).assertDoesNotExist()
            compose.onNode(mailCard and hasText("Sent")).performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            val reason = "recipient@example.com · Mailbox full"
            compose.onNodeWithText(reason).assertDoesNotExist()
            compose.runOnIdle { release.complete(Unit) }
            compose.onNodeWithText(sent.body).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(reason).assertDoesNotExist()
        }
    }

    @Test
    fun openingSentEmailRecoversFromFailedBounceSwitchReadOnMountedCard() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
        val release = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = false,
            draft = sent,
            standalone = true,
            configure = { it.switchFailure = ApiFailure.IncompatibleResponse() },
            onFinally = { release.complete(Unit) },
        ) { fixture ->
            compose.waitUntil(5_000) { fixture.model.switches.value.failed }
            compose.runOnIdle {
                fixture.switchFailure = null
                fixture.switchGate = release
            }
            compose.onNode(mailCard and hasText("Sent")).performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            val reason = "recipient@example.com · Mailbox full"
            compose.onNodeWithText(reason).assertDoesNotExist()
            compose.runOnIdle { release.complete(Unit) }
            waitText(reason, 5_000)
            compose.onNodeWithText(reason).performScrollTo().assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNode(mailCard and hasText("Bounced")).assertIsDisplayed()
        }
    }

    @Test
    fun mountedSentCardAndDetailShowBounceAndKeepGmailLink() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT, gmailThreadId = "review-thread")
        withMailFixture(batchEnabled = false, draft = sent, standalone = true) { fixture ->
            val card = mailCard and hasText(sent.subject)
            waitNode(card and hasText("Sent"))
            compose.onNode(card).performClick()
            compose.onNode(inPanel and hasText("Sent")).assertIsDisplayed()

            compose.runOnIdle {
                fixture.setFirstDraft(sent.copy(bounces = listOf(mailBounce)))
                fixture.invalidateFirstDraft()
            }
            waitNode(inPanel and hasText("Bounced"))
            compose
                .onNodeWithText("recipient@example.com · Mailbox full")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNode(inPanel and hasText("Sent")).assertDoesNotExist()
            val colors = resolvePalette(UserPreferencesColorTheme.DEFAULT, dark = false)
            compose
                .onNode(inPanel and hasText("Bounced"))
                .assertIsDisplayed()
                .assertTextColor(colors.error)
            compose.onNodeWithText("Open in Gmail").performScrollTo().assertIsDisplayed()
            assertTextNotShown("Send", "Delete")
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNode(card and hasText("Bounced")).assertIsDisplayed()
            compose.onNode(card and hasText("Sent")).assertDoesNotExist()
            compose
                .onNode(hasText("Bounced") and hasAnyAncestor(mailCard), useUnmergedTree = true)
                .assertTextColor(colors.error)
        }
    }

    @Test
    fun oneEmailBatchReplacesSentProgressWithBounce() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT)
        withMailFixture(batchEnabled = true, draft = sent, singleMemberBatch = true) { fixture ->
            val card = mailCard and hasText("Release campaign")
            waitNode(card and hasText("1 of 1 sent"))

            compose.runOnIdle {
                fixture.setFirstDraft(sent.copy(bounces = listOf(mailBounce)))
                fixture.invalidateFirstDraft()
            }
            waitNode(card and hasText("Bounced"))
            compose.onNode(card and hasText("1 email") and hasText("Bounced")).assertIsDisplayed()
            compose.onNode(card and hasText("1 of 1 sent")).assertDoesNotExist()
            openBatch()
            compose.onAllNodes(inPanel and hasText("Bounced")).assertCountEquals(1)
            compose.onNode(inPanel and hasText("1 of 1 sent")).assertDoesNotExist()
        }
    }

    @Test
    fun mixedBatchKeepsSentProgressAndShowsBounceBeforeDetailRefreshCompletes() {
        val sent =
            mailDraft(provider = MailDraftProvider.OUTLOOK)
                .copy(
                    status = MailDraftStatus.SENT,
                    cc = listOf("cc@example.com"),
                    bcc = listOf("bcc@example.com"),
                    outlookWebLink = "https://outlook.office.com/mail/deeplink/read/2",
                )
        val sibling = mailDraft("Quarterly follow-up").copy(status = MailDraftStatus.SENT)
        val queued = mailDraft("Reminder").copy(status = MailDraftStatus.QUEUED)
        val detailRefresh = CompletableDeferred<Unit>()
        withMailFixture(
            batchEnabled = true,
            draft = sent,
            moreDrafts = mapOf("aa9b63e4-1b2c-41c3-8b45-3fc523c23115" to queued),
            configure = { it.setSecondDraft(sibling) },
            onFinally = { detailRefresh.complete(Unit) },
        ) { fixture ->
            val card = mailCard and hasText("Release campaign")
            val first = batchRow and hasText(sent.subject)
            val second = batchRow and hasText(sibling.subject)
            waitNode(card and hasText("2 of 4 sent"))
            openBatch()
            waitNode(second and hasText("Sent"))
            compose.onNode(first and hasText("Sent")).assertIsDisplayed()

            compose.runOnIdle {
                fixture.firstDraftReadGate = detailRefresh
                fixture.setFirstDraft(
                    sent.copy(
                        bounces =
                            listOf(
                                mailBounce.copy(recipient = "cc@example.com"),
                                mailBounce.copy(
                                    recipient = "bcc@example.com",
                                    reason = BounceReason.DOMAIN_NOT_FOUND,
                                ),
                            ),
                    ),
                )
                fixture.invalidateFirstDraft()
            }
            waitNode(first and hasText("Bounced"))
            compose.onNode(inPanel and hasText("1 bounced")).assertIsDisplayed()
            compose.onNode(inPanel and hasText("1 queued")).assertIsDisplayed()
            compose.onNode(second and hasText("Sent")).assertIsDisplayed()
            compose.onNode(first and hasText("Bounced")).performClick()
            compose.onNode(inPanel and hasText("Bounced")).assertIsDisplayed()
            compose.onNodeWithText("Mailbox full", substring = true).assertDoesNotExist()
            detailRefresh.complete(Unit)
            waitText("cc@example.com · Mailbox full")
            compose
                .onNodeWithText("bcc@example.com · Domain not found")
                .performScrollTo()
                .assertIsDisplayed()
            compose.onNodeWithText("Open in Outlook").performScrollTo().assertIsDisplayed()
            assertTextNotShown("Send", "Delete")
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithContentDescription("Back").performClick()
            compose
                .onNode(
                    card and
                        hasText("2 of 4 sent") and
                        hasText("1 queued") and
                        hasText("1 bounced"),
                )
                .assertIsDisplayed()
        }
    }

    @Test
    fun longPartialListExpandsAndCollapsesWithoutClaimingAllRecipientsFailed() {
        val addresses =
            listOf("one@example.com", "two@example.com", "three@example.com", "four@example.com")
        val sent =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    cc = addresses,
                    bounces = addresses.map { mailBounce.copy(recipient = it) },
                )
        withMailFixture(batchEnabled = false, draft = sent, keyboard = true, dark = true) {
            waitNode(mailCard and hasText("Bounced"))
            compose.onNodeWithTag("mail-review-card").performClick()
            compose
                .onNodeWithText("two@example.com · Mailbox full")
                .performScrollTo()
                .assertIsDisplayed()
            val more = compose.onNodeWithText("2 more bounced addresses")
            more
                .performScrollTo()
                .assertHeightIsAtLeast(48.dp)
                .performSemanticsAction(SemanticsActions.RequestFocus)
            more.performKeyInput { pressKey(Key.Enter) }
            val last = compose.onNodeWithText("four@example.com · Mailbox full")
            last.performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Show less").performScrollTo().performClick()
            last.assertDoesNotExist()
        }
    }

    @Test
    fun allRecipientsRequiresCompleteHeadersAndOnlySharesAnIdenticalReason() {
        val addresses = listOf("a@example.com", "b@example.com", "c@example.com", "d@example.com")
        val failures = addresses.map { mailBounce.copy(recipient = it) }
        val missing =
            mailDraft()
                .copy(
                    status = MailDraftStatus.SENT,
                    detailAvailable = false,
                    to = emptyList(),
                    bounces = failures,
                )
        val sent =
            missing.copy(
                detailAvailable = true,
                to = listOf("A@example.com"),
                cc = addresses.subList(1, 3),
                bcc = addresses.takeLast(1),
            )
        withMailFixture(batchEnabled = false, draft = missing) { fixture ->
            waitNode(mailCard and hasText("Bounced"))
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("2 more bounced addresses").performScrollTo().assertIsDisplayed()
            compose
                .onNodeWithText("Email details are unavailable.")
                .performScrollTo()
                .assertIsDisplayed()
            compose.runOnIdle { fixture.replaceFirstDraft(sent) }
            waitText("All 4 recipients bounced · Mailbox full")
            compose.runOnIdle {
                fixture.replaceFirstDraft(
                    sent.copy(
                        bounces =
                            failures.dropLast(1) +
                                failures.last().copy(reason = BounceReason.ADDRESS_NOT_FOUND),
                    ),
                )
            }
            waitText("All 4 recipients bounced")
            compose.onNodeWithText("Show addresses").performScrollTo().performClick()
            compose
                .onNodeWithText("d@example.com · Address not found")
                .performScrollTo()
                .assertIsDisplayed()
        }
    }

    @Test
    fun disablingBounceDisplayHidesRecordedFailuresWithoutDisablingBatchReview() {
        val sent = mailDraft().copy(status = MailDraftStatus.SENT, bounces = listOf(mailBounce))
        withMailFixture(
            batchEnabled = true,
            draft = sent,
            configure = { it.setSecondDraft(sent.copy(subject = "Another")) },
        ) { fixture ->
            val batch = mailCard and hasText("Release campaign")
            waitNode(batch and hasText("2 bounced"))
            compose.runOnIdle {
                fixture.bounceEnabled = false
                fixture.resync()
            }
            waitNode(hasText(sent.subject) and hasText("Sent"))
            compose.onNode(batch and hasText("2 of 3 sent")).assertIsDisplayed()
            compose.onNodeWithText("2 bounced").assertDoesNotExist()
            openBatch()
            val first = batchRow and hasText(sent.subject)
            waitNode(first and hasText("Sent"))
            compose.onNode(first).performClick()
            compose.onNodeWithText(sent.body).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("Mailbox full", substring = true).assertDoesNotExist()
        }
    }
}

abstract class MailReviewPanelFixture {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    protected val mailCard: SemanticsMatcher = hasTestTag("mail-review-card")
    protected val batchRow: SemanticsMatcher = hasTestTag("mail-review-batch-row")
    protected val inPanel: SemanticsMatcher = hasAnyAncestor(hasTestTag("mail-review-panel"))

    protected fun waitNode(matcher: SemanticsMatcher, timeoutMs: Long = 10_000) =
        compose.waitUntilAtLeastOneExists(matcher, timeoutMs)

    protected fun waitText(text: String, timeoutMs: Long = 10_000) =
        waitNode(hasText(text), timeoutMs)

    protected fun assertTextNotShown(vararg labels: String) {
        labels.forEach { compose.onNodeWithText(it).assertDoesNotExist() }
    }

    protected fun confirmDeleteDraft() {
        compose
            .onNode(
                hasText("Delete") and
                    hasClickAction() and
                    hasAnyAncestor(hasAnyDescendant(hasText("Delete email draft?"))),
            )
            .performClick()
    }

    protected fun reconnectDraft(
        status: MailDraftStatus = MailDraftStatus.DRAFT,
        detailAvailable: Boolean = true,
    ) =
        mailDraft()
            .copy(
                status = status,
                accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                reconnectConnectionId = CONNECTOR_GMAIL_ACCOUNT,
                detailAvailable = detailAvailable,
            )

    protected fun withConnectorAuthorization(
        setup: (ConnectorApiFixture) -> Unit = {},
        block: (ConnectorApiFixture, ConnectorModel) -> Unit,
    ) {
        ConnectorApiFixture().use { connectors ->
            setup(connectors)
            block(
                connectors,
                ConnectorModel(
                    connectors.service,
                    authorized = { true },
                    sessionFailure = { throw it },
                ),
            )
        }
    }

    protected fun withMailFixture(
        batchEnabled: Boolean,
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        readFailure: ApiFailure? = null,
        batchFailure: ApiFailure? = null,
        sendFailure: ApiFailure? = null,
        precedingUnavailable: List<String> = emptyList(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        singleMemberBatch: Boolean = false,
        bounceEnabled: Boolean = true,
        keyboard: Boolean = false,
        inlineBatch: Boolean = false,
        dark: Boolean = false,
        standalone: Boolean = false,
        mount: Boolean = true,
        configure: (Fixture) -> Unit = {},
        onFinally: () -> Unit = {},
        block: (Fixture) -> Unit,
    ) {
        val fixture =
            Fixture(
                batchEnabled = batchEnabled,
                draft = draft,
                authorization = authorization,
                readFailure = readFailure,
                batchFailure = batchFailure,
                sendFailure = sendFailure,
                precedingUnavailable = precedingUnavailable,
                moreDrafts = moreDrafts,
                singleMemberBatch = singleMemberBatch,
                bounceEnabled = bounceEnabled,
            )
        configure(fixture)
        try {
            if (mount) {
                content(
                    fixture,
                    keyboard = keyboard,
                    inlineBatch = inlineBatch,
                    dark = dark,
                    standalone = standalone,
                )
            }
            block(fixture)
        } finally {
            try {
                onFinally()
            } finally {
                compose.runOnIdle { fixture.close() }
            }
        }
    }

    protected fun openBatch() {
        val card = mailCard and hasText("Release campaign")
        waitNode(card)
        compose.onNode(card).performClick()
    }

    protected fun content(
        fixture: Fixture,
        keyboard: Boolean = false,
        inlineBatch: Boolean = false,
        dark: Boolean = false,
        standalone: Boolean = false,
        extraProviders: List<ProvidedValue<*>> = emptyList(),
    ) {
        compose.setContent {
            OkouTheme(dark = dark) {
                var open by remember { mutableStateOf<TestMailVisit?>(null) }
                var restoreKey by remember { mutableStateOf<String?>(null) }
                val providers = buildList {
                    add(LocalConversationActionCards provides fixture.cards)
                    if (keyboard) add(LocalInputModeManager provides KeyboardInput)
                    addAll(extraProviders)
                }
                CompositionLocalProvider(*providers.toTypedArray()) {
                    Column {
                        if (fixture.showConversation)
                            HistoryMarkdown(
                                source =
                                    if (standalone) "/mail/drafts/$firstMailId"
                                    else
                                        """
                                /mail/drafts/$firstMailId

                                Read the [inline draft](/mail/drafts/$firstMailId) here.

                                - [In a list](/mail/drafts/$firstMailId)

                                ${if (inlineBatch) "Read the [inline batch](/mail/drafts/batch?batch=$mailBatchId) here." else "[Release campaign](/mail/drafts/batch?batch=$mailBatchId)"}
                            """
                                            .trimIndent(),
                                style = MaterialTheme.typography.bodyLarge,
                                artifacts = null,
                                messageId = "reply-1",
                                artifactTurnKey = "reply-1",
                                links =
                                    ConversationLinkActions(
                                        open = { link, focusKey ->
                                            val url = (link as ConversationLink.Web).url.toString()
                                            val review = fixture.model.reviewLink(url)
                                            if (review != null) {
                                                open =
                                                    TestMailVisit(
                                                        review,
                                                        focusKey,
                                                        url,
                                                        awaitBatchSwitch =
                                                            review is MailReviewLink.Batch &&
                                                                fixture.model.switches.value
                                                                    .batchEnabled == null,
                                                    )
                                            } else fixture.externalLinks += url
                                        },
                                        restoreKey = restoreKey,
                                        restored = { restoreKey = null },
                                    ),
                                actionContext = ConversationActionContext("thread"),
                            )
                        open?.let { visit ->
                            if (fixture.showReview) {
                                val dismiss = {
                                    open = null
                                    restoreKey = visit.focusKey
                                }
                                val switches by fixture.model.switches.collectAsStateWithLifecycle()
                                val enabled = switches.batchEnabled
                                if (visit.review is MailReviewLink.Batch && enabled == false) {
                                    LaunchedEffect(visit) {
                                        dismiss()
                                        if (visit.awaitBatchSwitch) {
                                            fixture.externalLinks += visit.url
                                        }
                                    }
                                } else if (
                                    visit.review is MailReviewLink.Batch && enabled == null
                                ) {
                                    MailBatchCapabilityPanel(
                                        fixture.model,
                                        visit.review.id,
                                        dismiss,
                                    )
                                } else {
                                    if (visit.awaitBatchSwitch) {
                                        LaunchedEffect(visit) {
                                            open = visit.copy(awaitBatchSwitch = false)
                                        }
                                    }
                                    MailReviewPanel(
                                        fixture.model,
                                        visit.review,
                                        onUnavailable = {
                                            fixture.externalLinks += visit.url
                                            open = null
                                        },
                                        dismiss = dismiss,
                                    )
                                }
                            }
                        }
                    }
                    MailReconnectAuthorizationHost(fixture.model)
                }
            }
        }
    }

    private data class TestMailVisit(
        val review: MailReviewLink,
        val focusKey: String,
        val url: String,
        val awaitBatchSwitch: Boolean,
    )

    private object KeyboardInput : InputModeManager {
        override val inputMode = InputMode.Keyboard

        override fun requestInputMode(inputMode: InputMode) = inputMode == this.inputMode
    }

    protected class Fixture(
        var batchEnabled: Boolean,
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        var readFailure: ApiFailure? = null,
        private val batchFailure: ApiFailure? = null,
        var sendFailure: ApiFailure? = null,
        private val precedingUnavailable: List<String> = emptyList(),
        moreDrafts: Map<String, MailDraft> = emptyMap(),
        private val singleMemberBatch: Boolean = false,
        var bounceEnabled: Boolean = true,
    ) : MailDraftService, AutoCloseable {
        private val owners = ViewModelStore()
        private val changes =
            kotlinx.coroutines.flow.MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        private val drafts =
            mutableMapOf<String, MailDraft?>(
                    firstMailId to draft,
                    secondMailId to mailDraft("Quarterly follow-up"),
                )
                .apply { putAll(moreDrafts) }
        var deletes = 0
        val deletedIds = mutableListOf<String>()
        val sends = mutableListOf<String>()
        val batchSends = mutableListOf<List<String>>()
        var deleteFailure: (String) -> ApiFailure? = { null }
        var deleteGate: CompletableDeferred<Unit>? = null
        var onSendBatch: suspend (List<String>) -> SendMailDraftsResponse = { ids ->
            SendMailDraftsResponse(
                ids.map { id ->
                    val updated = checkNotNull(drafts[id]).copy(status = MailDraftStatus.SENT)
                    drafts[id] = updated
                    MailDraftBatchSendResult(
                        mailDraftId = id,
                        outcome = MailDraftBatchSendOutcome.SENT,
                        mailDraft = updated,
                    )
                },
            )
        }
        var partText: String? = null
        var firstDraftReadGate: CompletableDeferred<Unit>? = null
        var batchReadGate: CompletableDeferred<Unit>? = null
        var switchGate: CompletableDeferred<Unit>? = null
        var switchFailure: ApiFailure? = null
        var switchReads = 0
        var showConversation by mutableStateOf(true)
        var showReview by mutableStateOf(true)
        var partBytes: ByteArray? = null
        val reads = mutableListOf<String>()
        val batchReads = mutableListOf<String>()
        val externalLinks = mutableListOf<String>()
        val partReads = mutableListOf<String>()
        var readPart: suspend () -> ByteArray = { error("Unexpected part") }
        var downloadPartHandler: (suspend (String, String, File, Long) -> Unit)? = null
        private val featureSwitches =
            WorkspaceFeatureSwitches({
                    switchReads++
                    switchGate?.await()
                    switchFailure?.let { throw it }
                    buildSet {
                        if (batchEnabled) add("mailBatchSend")
                        if (bounceEnabled) add("mailBounceStatus")
                    }
                })
                .also { owners.put("switches", it) }
        private val overlays = ConversationCardOverlaySlot()
        private val overlayAuthorization = authorization?.let {
            ConversationConnectorAuthorization(it, overlays)
        }
        val cards =
            ConversationActionCards.forTesting(changes, overlays) { scope ->
                    ConversationActionCardStores(
                        mailDrafts =
                            MailDraftModel(
                                this,
                                featureSwitches,
                                { throw AssertionError(it) },
                                scope,
                                overlayAuthorization,
                            ),
                    )
                }
                .also { owners.put("cards", it) }
        val model = checkNotNull(cards.mailDrafts)

        init {
            authorization?.let { owners.put("authorization", it) }
        }

        fun setFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
        }

        fun setSecondDraft(draft: MailDraft) {
            drafts[secondMailId] = draft
        }

        fun replaceFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
            model.refresh(firstMailId)
        }

        fun makeFirstBatchMemberUnavailable() {
            drafts[firstMailId] = null
            invalidateFirstDraft()
        }

        fun invalidateFirstDraft() {
            changes.tryEmit(checkNotNull(chatChanges("mailDraftChanged:$firstMailId")))
        }

        fun resync() {
            changes.tryEmit(ChatChanges(resync = true))
        }

        override suspend fun get(id: String): MailDraft {
            reads += id
            if (id == firstMailId) firstDraftReadGate?.await()
            readFailure?.let { throw it }
            return drafts[id] ?: throw ApiFailure.Http(404, null, null, null)
        }

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchReads += id
            batchReadGate?.await()
            batchFailure?.let { throw it }
            if (singleMemberBatch) return mailBatch(mapOf(firstMailId to drafts[firstMailId]))
            return mailBatch(
                precedingUnavailable.associateWith { null } + drafts + (unavailableMailId to null),
            )
        }

        override suspend fun send(id: String): MailDraft {
            sends += id
            throw checkNotNull(sendFailure) { "Unexpected send" }
        }

        override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse {
            batchSends += ids
            return onSendBatch(ids)
        }

        override suspend fun delete(id: String) {
            deletes++
            deletedIds += id
            deleteGate?.await()
            deleteFailure(id)?.let { throw it }
            val current = checkNotNull(drafts[id])
            drafts[id] = current.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
        }

        override suspend fun part(id: String, partId: String, maxBytes: Long): ByteArray {
            partReads += partId
            return readPart()
        }

        override suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) {
            val handler = downloadPartHandler
            if (handler != null) {
                handler(id, partId, file, maxBytes)
                return
            }
            val bytes = partBytes
            if (bytes != null) file.writeBytes(bytes)
            else file.writeText(checkNotNull(partText) { "Unexpected part download" })
        }

        override fun close() = owners.clear()
    }
}

internal fun mailDiagramPng(): ByteArray =
    Base64.getDecoder()
        .decode(
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAABACAAAAAD3vSCjAAAAOUlEQVR4nO3OIQEAAAACIP972hkWWEB6FgEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAYF3YIvEYQCZrA6yAAAAAElFTkSuQmCC",
        )
