package ai.okou.android.chat

import ai.okou.android.CONNECTOR_GMAIL_ACCOUNT
import ai.okou.android.ConnectorApiFixture
import ai.okou.android.OkouTheme
import ai.okou.android.TestOkouApplication
import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.UserPreferencesColorTheme
import ai.okou.android.connectors.ConnectorModel
import ai.okou.android.resolvePalette
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestOkouApplication::class)
class MailReviewPanelTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun mailPlacementAndBatchNavigationShareReviewAndKeepInlineLinks() {
        val fixture = Fixture(batchEnabled = true)
        try {
            content(fixture)
            compose.waitUntilNodeCount(hasTestTag("mail-review-card"), 2, 10_000)
            compose.waitUntilAtLeastOneExists(hasText("Release campaign"), 10_000)
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(listOf(firstMailId), fixture.reads)
            }
            compose.onNodeWithText("Release campaign").performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)
            compose.onNodeWithText("Email draft unavailable").assertIsDisplayed()
            compose.runOnIdle {
                assertEquals(listOf(firstMailId, secondMailId), fixture.reads)
            }
            compose.onNodeWithText("Quarterly follow-up").performClick()
            compose.onNodeWithText("Review this email before sending.").assertIsDisplayed()
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("Quarterly follow-up").assertIsDisplayed()
            compose.onNodeWithText("Quarterly follow-up").performClick()
            compose.onNodeWithText("Dismiss").performClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.onNodeWithText("Read the inline draft here.").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    @Config(qualifiers = "en-rUS-w1180dp-h620dp")
    fun returningFromDraftRestoresBatchScrollAndFocusedRowAtBothMotionScales() {
        val fixture =
            Fixture(
                batchEnabled = true,
                precedingUnavailable = List(16) { index -> "unavailable-$index" },
            )
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = compose.activity.contentResolver
        val setting = Settings.Global.ANIMATOR_DURATION_SCALE
        val originalScale = Settings.Global.getString(resolver, setting)
        instrumentation.setInTouchMode(false)
        try {
            Settings.Global.putFloat(resolver, setting, 1f)
            content(fixture)
            val batchCard =
                hasTestTag("mail-review-card") and hasText("Release campaign") and hasClickAction()
            compose.waitUntilAtLeastOneExists(batchCard, 10_000)
            compose.onNode(batchCard).performClick()
            compose.onNodeWithTag("mail-review-panel").assertIsDisplayed()
            val draftRow = hasTestTag("mail-review-batch-row") and hasText("Quarterly follow-up")
            compose.waitUntilAtLeastOneExists(draftRow, 10_000)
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
        } finally {
            try {
                Settings.Global.putString(resolver, setting, originalScale)
            } finally {
                try {
                    instrumentation.resetInTouchMode()
                } finally {
                    compose.runOnIdle { fixture.close() }
                }
            }
        }
    }

    @Test
    fun unavailableStoredBatchKeepsItsMarkdownLink() {
        val fixture =
            Fixture(
                batchEnabled = true,
                batchFailure = ApiFailure.Http(404, null, null, null),
            )
        try {
            content(fixture)
            compose.waitUntil(10_000) {
                fixture.model.batches.value[mailBatchId]?.unavailable == true
            }
            compose.onAllNodesWithTag("mail-review-card").assertCountEquals(1)
            compose.onNodeWithText("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.runOnIdle {
                assertEquals(listOf(mailBatchId), fixture.batchReads)
                assertEquals(listOf(firstMailId), fixture.reads)
            }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun disabledBatchStaysALinkAndDeleteRequiresConfirmation() {
        val fixture = Fixture(batchEnabled = false)
        try {
            content(fixture)
            compose.onAllNodesWithTag("mail-review-card").assertCountEquals(1)
            compose.onNodeWithText("Release campaign").performFirstLinkClick()
            compose.onNodeWithTag("mail-review-panel").assertDoesNotExist()
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Delete").performClick()
            compose.onNodeWithText("Delete email draft?").assertIsDisplayed()
            compose.runOnIdle { assertEquals(0, fixture.deletes) }
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithText("Delete").performClick()
            compose
                .onNode(
                    hasText("Delete") and
                        hasClickAction() and
                        hasAnyAncestor(hasAnyDescendant(hasText("Delete email draft?"))),
                )
                .performClick()
            compose
                .onNode(
                    hasText("Deleted") and hasAnyAncestor(hasTestTag("mail-review-panel")),
                )
                .assertIsDisplayed()
            compose.runOnIdle { assertEquals(1, fixture.deletes) }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun initialReadFailureShowsOneMessageAndRecoversOnReopening() {
        val fixture = Fixture(batchEnabled = false, readFailure = ApiFailure.IncompatibleResponse())
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            val failure =
                hasText("Couldn’t load this draft.") and
                    hasAnyAncestor(hasTestTag("mail-review-panel"))
            compose.waitUntilAtLeastOneExists(failure, 10_000)
            compose.onAllNodes(failure).assertCountEquals(1)
            compose.onNodeWithText("Check status").assertDoesNotExist()
            compose.onNodeWithText("Send").assertDoesNotExist()
            compose.onNodeWithText("Dismiss").performClick()
            compose.runOnIdle { fixture.readFailure = null }
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Review this email before sending."), 10_000)
            compose.onNodeWithText("Send").assertIsDisplayed()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun openAttachmentPreviewReloadsAfterGmailReplacesTheMessage() {
        val original =
            mailDraft()
                .copy(
                    gmailMessageId = "original-message",
                    attachments = listOf(MailDraftAttachment("notes.txt", "text/plain", 13, "1")),
                )
        val fixture = Fixture(batchEnabled = false, draft = original)
        fixture.partText = "Original note"
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("notes.txt").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Original note"), 10_000)

            compose.runOnIdle {
                fixture.partText = "Replaced note"
                fixture.replaceFirstDraft(original.copy(gmailMessageId = "replacement-message"))
            }

            compose.waitUntilAtLeastOneExists(hasText("Replaced note"), 10_000)
            compose.onNodeWithText("Original note").assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun nativeBodyFormatsTextAndRecognizesOnlyAuthorizedCidParts() {
        val known = MailDraftImage("known", "part-1", "Inline diagram")
        val rendered =
            nativeMailBody(
                "Plain fallback",
                """<p><strong>Important</strong> <img src="cid:known"><img src="cid:unknown"><img src="https://example.com/pixel"></p>""",
                listOf(known),
            )
        assertTrue(rendered.text.text.startsWith("Important"))
        assertTrue(rendered.text.spanStyles.isNotEmpty())
        assertEquals(listOf(known), rendered.images.values.toList())
    }

    @Test
    @Config(qualifiers = "en-rUS-w412dp-h892dp")
    fun reconnectTargetsTheDraftAccountEvenWhenAnotherAccountIsDefault() {
        ConnectorApiFixture().use { connectors ->
            val defaultId = "10000000-0000-4000-8000-000000000014"
            connectors.addAccount("gmail", CONNECTOR_GMAIL_ACCOUNT, "Draft mailbox")
            connectors.addAccount("gmail", defaultId, "Default mailbox")
            connectors.selectDefaultAccount(defaultId)
            val draft =
                mailDraft()
                    .copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        reconnectConnectionId = CONNECTOR_GMAIL_ACCOUNT,
                    )
            val authorization =
                ConnectorModel(
                    connectors.service,
                    authorized = { true },
                    sessionFailure = { throw it },
                )
            val fixture =
                Fixture(batchEnabled = false, draft = draft, authorization = authorization)
            try {
                content(fixture)
                compose.onNodeWithTag("mail-review-card").performClick()
                compose.onNodeWithText("Reconnect").performClick()
                val matched =
                    hasText("Draft mailbox") and hasAnyAncestor(hasTestTag("connector-sheet"))
                compose.waitUntilAtLeastOneExists(matched, 10_000)
                compose.onNode(matched).assertIsDisplayed()
                compose.onNodeWithText("Default mailbox").assertDoesNotExist()
                compose.onNodeWithText("Send").assertDoesNotExist()
            } finally {
                compose.runOnIdle { fixture.close() }
            }
        }
    }

    @Test
    fun batchMemberTurningUnavailableKeepsLoadedSiblingWithoutRefetching() {
        val fixture = Fixture(batchEnabled = true)
        try {
            content(fixture)
            compose.waitUntilNodeCount(hasTestTag("mail-review-card"), 2, 10_000)
            compose.waitUntilAtLeastOneExists(hasText("Release campaign"), 10_000)
            compose.onNodeWithText("Release campaign").performClick()
            compose.waitUntilAtLeastOneExists(hasText("Quarterly follow-up"), 10_000)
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
            compose.runOnIdle {
                assertEquals(1, fixture.reads.count { it == secondMailId })
            }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun draftCardKeepsItsHeightAndLosesItsChevronAndActionWhenDeleted() {
        val draft = mailDraft().copy(to = emptyList(), detailAvailable = false)
        val fixture = Fixture(batchEnabled = false, draft = draft)
        try {
            content(fixture)
            compose.waitUntilAtLeastOneExists(hasText("Draft"), 10_000)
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
            compose.waitUntilAtLeastOneExists(hasText("Deleted"), 10_000)
            card.assertHeightIsEqualTo(60.dp).assertHasNoClickAction().assert(isFocusable())
            chevron.assertDoesNotExist()
            compose.onNodeWithText("No recipients").assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun sendingDraftOffersCheckStatusInReviewPanel() {
        val sending = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
        val sendingFixture =
            Fixture(
                batchEnabled = false,
                draft = sending.copy(status = MailDraftStatus.SENDING),
            )
        try {
            content(sendingFixture)
            compose.waitUntilAtLeastOneExists(hasText("Sending…"), 10_000)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("Check status").assertIsDisplayed()
            compose.runOnIdle {
                sendingFixture.setFirstDraft(sending.copy(status = MailDraftStatus.SENT))
            }
            compose.onNodeWithText("Check status").performClick()
            compose.waitUntilAtLeastOneExists(
                hasText("Sent") and hasAnyAncestor(hasTestTag("mail-review-panel")),
                10_000,
            )
            compose.onNodeWithText("Check status").assertDoesNotExist()
        } finally {
            compose.runOnIdle { sendingFixture.close() }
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
        val fixture = Fixture(batchEnabled = false, draft = draft)
        fixture.partText = """{"ok":true}"""
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose
                .onNodeWithText("payload.json")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            compose.waitUntilAtLeastOneExists(hasText("""{"ok":true}"""), 10_000)
            assertTrue(!orphaned.exists())
            compose.onNodeWithText("Close").performClick()
            compose.waitUntil(10_000) { mailDir.listFiles().orEmpty().isEmpty() }
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    @Test
    fun attachmentPreviewStaysClosedAfterReconnectRestoresAccess() {
        val original =
            mailDraft()
                .copy(
                    attachments = listOf(MailDraftAttachment("notes.txt", "text/plain", 13, "1")),
                )
        val fixture = Fixture(batchEnabled = false, draft = original)
        fixture.partText = "Attachment body"
        try {
            content(fixture)
            compose.onNodeWithTag("mail-review-card").performClick()
            compose.onNodeWithText("notes.txt").performScrollTo().assertIsDisplayed().performClick()
            compose.waitUntilAtLeastOneExists(hasText("Attachment body"), 10_000)

            compose.runOnIdle {
                fixture.replaceFirstDraft(
                    original.copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    ),
                )
            }
            compose.waitUntilAtLeastOneExists(hasText("Reconnect required"), 10_000)
            compose.onNodeWithText("Attachment body").assertDoesNotExist()

            compose.runOnIdle { fixture.replaceFirstDraft(original) }
            compose.waitUntilAtLeastOneExists(hasText("Review this email before sending."), 10_000)
            compose.onNodeWithText("Attachment body").assertDoesNotExist()
        } finally {
            compose.runOnIdle { fixture.close() }
        }
    }

    private fun content(fixture: Fixture) {
        compose.setContent {
            OkouTheme(dark = false) {
                val enabled by fixture.model.batchEnabled.collectAsStateWithLifecycle()
                var open by remember { mutableStateOf<MailReviewLink?>(null) }
                CompositionLocalProvider(LocalMailDrafts provides fixture.model) {
                    Column {
                        HistoryMarkdown(
                            source =
                                """
                                /mail/drafts/$firstMailId

                                Read the [inline draft](/mail/drafts/$firstMailId) here.

                                - [In a list](/mail/drafts/$firstMailId)

                                [Release campaign](/mail/drafts/batch?batch=$mailBatchId)
                            """
                                    .trimIndent(),
                            style = MaterialTheme.typography.bodyLarge,
                            artifacts = null,
                            messageId = "reply-1",
                            artifactTurnKey = "reply-1",
                            links =
                                ConversationLinkActions(
                                    open = { link, _ ->
                                        val url = (link as ConversationLink.Web).url.toString()
                                        open =
                                            mailReviewLink(url, enabled)?.takeUnless {
                                                it is MailReviewLink.Batch &&
                                                    fixture.model.batches.value[it.id]
                                                        ?.unavailable == true
                                            }
                                    },
                                    restoreKey = null,
                                    restored = {},
                                ),
                            actionContext =
                                ConversationActionContext("thread", mailBatchEnabled = enabled),
                        )
                        open?.let { MailReviewPanel(fixture.model, it) { open = null } }
                    }
                }
            }
        }
    }

    private class Fixture(
        batchEnabled: Boolean,
        draft: MailDraft = mailDraft(),
        authorization: ConnectorModel? = null,
        var readFailure: ApiFailure? = null,
        private val batchFailure: ApiFailure? = null,
        private val precedingUnavailable: List<String> = emptyList(),
    ) : MailDraftService, AutoCloseable {
        private val owners = ViewModelStore()
        private val changes =
            kotlinx.coroutines.flow.MutableSharedFlow<ChatChanges>(extraBufferCapacity = 1)
        private val drafts =
            mutableMapOf<String, MailDraft?>(
                firstMailId to draft,
                secondMailId to mailDraft("Quarterly follow-up"),
            )
        var deletes = 0
        var partText: String? = null
        val reads = mutableListOf<String>()
        val batchReads = mutableListOf<String>()
        val model =
            MailDraftModel(
                    this,
                    { batchEnabled },
                    { throw AssertionError(it) },
                    authorization,
                    changes = changes,
                )
                .also { owners.put("mail", it) }

        init {
            authorization?.let { owners.put("authorization", it) }
        }

        fun setFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
        }

        fun replaceFirstDraft(draft: MailDraft) {
            drafts[firstMailId] = draft
            model.refresh(firstMailId)
        }

        fun makeFirstBatchMemberUnavailable() {
            drafts[firstMailId] = null
            changes.tryEmit(ChatChanges(mailDraftIds = setOf(firstMailId)))
        }

        override suspend fun get(id: String): MailDraft {
            reads += id
            readFailure?.let { throw it }
            return drafts[id] ?: throw ApiFailure.Http(404, null, null, null)
        }

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchReads += id
            batchFailure?.let { throw it }
            return mailBatch(
                precedingUnavailable.associateWith { null } + drafts + (unavailableMailId to null),
            )
        }

        override suspend fun send(id: String): MailDraft = error("Unexpected send")

        override suspend fun delete(id: String) {
            deletes++
            val current = checkNotNull(drafts[id])
            drafts[id] = current.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
        }

        override suspend fun part(id: String, partId: String, maxBytes: Long) =
            error("Unexpected part")

        override suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) {
            file.writeText(checkNotNull(partText) { "Unexpected part download" })
        }

        override fun close() = owners.clear()
    }
}
