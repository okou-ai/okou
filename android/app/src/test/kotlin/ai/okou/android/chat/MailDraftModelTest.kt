package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.generated.MailDraftBatch
import ai.okou.android.api.generated.MailDraftBatchDraftsItem
import ai.okou.android.api.generated.MailDraftBatchDraftsItemProvider
import ai.okou.android.api.generated.MailDraftBatchDraftsItemStatus
import ai.okou.android.api.generated.MailDraftResponseMailDraftAccessStatus
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItem
import ai.okou.android.api.generated.MailDraftResponseMailDraftBouncesItemReason
import ai.okou.android.api.generated.SendMailDraftsResponse
import ai.okou.android.auth.WorkspaceFeatureSwitches
import androidx.lifecycle.ViewModelStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MailDraftModelTest {
    @Test
    fun storedBatchCardSharesOneSummaryWithoutReadingItsDrafts() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.activateBatch(mailBatchId)
            runCurrent()
            assertEquals(listOf(mailBatchId), fixture.batchReads)
            assertTrue(fixture.reads.isEmpty())
            assertEquals(
                fixture.drafts.keys.toList(),
                model.batches.value[mailBatchId]?.batch?.drafts?.map { it.mailDraftId },
            )

            fixture.drafts[secondMailId] =
                fixture.drafts
                    .getValue(secondMailId)
                    .copy(
                        status = MailDraftStatus.SENT,
                        bounces = listOf(mailBounce),
                    )
            fixture.changes.emit(checkNotNull(chatChanges("mailDraftChanged:$secondMailId")))
            advanceUntilIdle()

            assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReads)
            assertTrue(fixture.reads.isEmpty())
            val second = model.batches.value[mailBatchId]?.batch?.drafts?.get(1)
            assertEquals(MailDraftStatus.SENT, second?.draftStatus)
            assertEquals(true, second?.bounced)
        }
    }

    @Test
    fun queuedDraftRefreshesFromBatchOnReviewEntryAndOnRealtimeChange() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            val reviewed = fixture.drafts.getValue(firstMailId)
            fixture.drafts[firstMailId] = reviewed.copy(status = MailDraftStatus.QUEUED)

            model.activateBatch(mailBatchId)
            advanceUntilIdle()

            val queued = checkNotNull(model.state.value[firstMailId])
            assertEquals(MailDraftStatus.QUEUED, queued.draft?.status)
            assertFalse(queued.canSend)
            assertFalse(queued.canDelete)
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertEquals(listOf(mailBatchId), fixture.batchReads)

            fixture.drafts[firstMailId] = reviewed.copy(status = MailDraftStatus.SENDING)
            model.refreshOnReviewEntry(firstMailId)
            advanceUntilIdle()
            assertEquals(MailDraftStatus.SENDING, model.state.value[firstMailId]?.draft?.status)

            fixture.drafts[firstMailId] = reviewed.copy(status = MailDraftStatus.SENT)
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
            assertEquals(
                MailDraftStatus.SENT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )

            // A canonical QUEUED send response confirms queueing without leaving an unconfirmed
            // write error while still locking further writes.
            model.activate(listOf(secondMailId))
            runCurrent()
            val second = fixture.drafts.getValue(secondMailId)
            fixture.onSend = { it.copy(status = MailDraftStatus.QUEUED) }
            model.send(secondMailId, second)
            advanceUntilIdle()
            val queuedSend = checkNotNull(model.state.value[secondMailId])
            assertEquals(MailDraftStatus.QUEUED, queuedSend.draft?.status)
            assertEquals(null, queuedSend.error)
            assertFalse(queuedSend.canSend)
            assertFalse(queuedSend.canDelete)
            assertEquals(
                MailDraftStatus.QUEUED,
                model.batches.value[mailBatchId]?.batch?.drafts?.get(1)?.draftStatus,
            )
        }
    }

    @Test
    fun olderBatchReadCannotOverwriteAMemberSendConfirmedDuringTheRead() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.activate(listOf(firstMailId))
            runCurrent()
            val release = CompletableDeferred<Unit>()
            fixture.beforeBatch = { release.await() }
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            model.send(firstMailId, fixture.drafts.getValue(firstMailId))
            runCurrent()
            assertEquals(
                MailDraftStatus.SENT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )

            release.complete(Unit)
            advanceUntilIdle()

            assertEquals(
                MailDraftStatus.SENT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )
            assertEquals(listOf(mailBatchId, mailBatchId, mailBatchId), fixture.batchReads)
        }
    }

    @Test
    fun sameDraftAcrossSurfacesCannotSendAgainAfterAnUnconfirmedWrite() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            model.activate(listOf(firstMailId))
            runCurrent()
            assertEquals(1, fixture.reads.size)
            fixture.onSend = { throw ApiFailure.Network(IOException("Lost response")) }
            val reviewed = fixture.drafts.getValue(firstMailId)
            model.send(firstMailId, reviewed)
            model.send(firstMailId, reviewed)
            advanceUntilIdle()
            assertEquals(listOf(firstMailId), fixture.sends)
            assertEquals(
                MailDraftModel.Error.SendUnconfirmed,
                model.state.value[firstMailId]?.error,
            )
            assertFalse(checkNotNull(model.state.value[firstMailId]).canSend)
            model.deactivate(listOf(firstMailId))
            model.deactivate(listOf(firstMailId))
            assertTrue(model.state.value.isEmpty())
            model.activate(listOf(firstMailId))
            runCurrent()
            model.send(firstMailId, reviewed)
            runCurrent()
            assertEquals(listOf(firstMailId), fixture.sends)
            assertEquals(
                MailDraftModel.Error.SendUnconfirmed,
                model.state.value[firstMailId]?.error,
            )
            assertFalse(checkNotNull(model.state.value[firstMailId]).canDelete)
            fixture.drafts[firstMailId] = reviewed.copy(status = MailDraftStatus.SENT)
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
            assertNull(model.state.value[firstMailId]?.error)
        }
    }

    @Test
    fun aCancelledReadDoesNotBlockQueueReadbackAndReturningToDraftRestoresWrites() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            val reviewed = fixture.drafts.getValue(firstMailId)
            fixture.onSend = {
                fixture.drafts[firstMailId] = it.copy(status = MailDraftStatus.QUEUED)
                throw ApiFailure.Network(IOException("Lost response"))
            }

            model.refresh(firstMailId)
            model.send(firstMailId, reviewed)
            advanceUntilIdle()

            assertEquals(listOf(firstMailId), fixture.sends)
            assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
            val queued = model.state.value.getValue(firstMailId)
            assertEquals(MailDraftStatus.QUEUED, queued.draft?.status)
            assertNull(queued.error)
            assertFalse(queued.canSend)
            assertFalse(queued.canDelete)

            fixture.drafts[firstMailId] = reviewed
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()

            val editable = model.state.value.getValue(firstMailId)
            assertEquals(reviewed, editable.draft)
            assertNull(editable.error)
            assertTrue(editable.canSend)
            assertTrue(editable.canDelete)
            assertEquals(listOf(firstMailId), fixture.sends)
        }
    }

    @Test
    fun aCancelledInitialReadCanStartAgainOnReopen() = runTest {
        withFixture { fixture ->
            val ids = listOf(firstMailId)
            fixture.model.activate(ids)
            fixture.model.deactivate(ids)
            fixture.model.activate(ids)
            advanceUntilIdle()

            assertEquals(ids, fixture.reads)
            assertEquals(fixture.drafts[firstMailId], fixture.model.state.value[firstMailId]?.draft)
        }
    }

    @Test
    fun overlappingReviewEntriesShareOneRecoveryRead() = runTest {
        withFixture { fixture ->
            val ids = listOf(firstMailId)
            fixture.readFailure = ApiFailure.IncompatibleResponse()
            fixture.model.activate(ids)
            runCurrent()
            assertEquals(
                MailDraftModel.Error.ReadFailed,
                fixture.model.state.value[firstMailId]?.error,
            )

            fixture.readFailure = null
            fixture.model.activate(ids, reviewing = true)
            fixture.model.activate(ids, reviewing = true)
            advanceUntilIdle()

            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertEquals(fixture.drafts[firstMailId], fixture.model.state.value[firstMailId]?.draft)
        }
    }

    @Test
    fun confirmedTemporarySendFailuresLeaveTheDraftReadyWithoutFetchingItAgain() = runTest {
        val outcomes =
            listOf(
                "MAIL_RATE_LIMITED" to MailDraftModel.Error.RateLimited,
                "MAIL_SEND_TEMPORARILY_REJECTED" to MailDraftModel.Error.SendTemporarilyRejected,
            )
        for ((code, expectedError) in outcomes) {
            withFixture { fixture ->
                val model = fixture.model
                model.activate(listOf(firstMailId))
                runCurrent()
                val reviewed = fixture.drafts.getValue(firstMailId)
                fixture.onSend = { throw ApiFailure.Http(400, code, null, null) }

                model.send(firstMailId, reviewed)
                advanceUntilIdle()

                assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
                assertEquals(listOf(firstMailId), fixture.sends)
                val result = model.state.value.getValue(firstMailId)
                assertEquals(expectedError, result.error)
                assertEquals(reviewed, result.draft)
                assertTrue(result.canSend)
            }
        }
    }

    @Test
    fun aRateLimitedPreflightWaitsForFreshDemandWithoutSubmittingTheWrite() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            fixture.readFailure = ApiFailure.Http(409, "MAIL_RATE_LIMITED", null, 30)

            model.send(firstMailId, fixture.drafts.getValue(firstMailId))
            advanceUntilIdle()

            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertTrue(fixture.sends.isEmpty())
            assertEquals(MailDraftModel.Error.RateLimited, model.state.value[firstMailId]?.error)

            fixture.readFailure = null
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            advanceUntilIdle()
            assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)
            assertEquals(null, model.state.value[firstMailId]?.error)
        }
    }

    @Test
    fun aProviderEditBetweenReviewAndConfirmationRequiresAnotherExplicitSend() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            val reviewed = fixture.drafts.getValue(firstMailId)
            val changed = reviewed.copy(to = listOf("new@example.com"), body = "Changed body")
            fixture.drafts[firstMailId] = changed
            model.send(firstMailId, reviewed)
            advanceUntilIdle()
            assertTrue(fixture.sends.isEmpty())
            assertEquals(changed, model.state.value[firstMailId]?.draft)
            assertEquals(MailDraftModel.Error.ReviewChanged, model.state.value[firstMailId]?.error)
            model.send(firstMailId, changed)
            advanceUntilIdle()
            assertEquals(listOf(firstMailId), fixture.sends)
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
        }
    }

    @Test
    fun replacingAGmailMessageRequiresReviewWithTheSameAttachmentMetadata() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            val reviewed =
                mailDraft()
                    .copy(
                        gmailMessageId = "original-message",
                        attachments =
                            listOf(MailDraftAttachment("notes.txt", "text/plain", 16, "1")),
                    )
            fixture.drafts[firstMailId] = reviewed
            model.activate(listOf(firstMailId))
            runCurrent()
            val replacement = reviewed.copy(gmailMessageId = "replacement-message")
            fixture.drafts[firstMailId] = replacement

            model.send(firstMailId, reviewed)
            advanceUntilIdle()

            assertTrue(fixture.sends.isEmpty())
            assertEquals(replacement, model.state.value[firstMailId]?.draft)
            assertEquals(MailDraftModel.Error.ReviewChanged, model.state.value[firstMailId]?.error)

            model.send(firstMailId, replacement)
            advanceUntilIdle()
            assertEquals(listOf(firstMailId), fixture.sends)
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
        }
    }

    @Test
    fun realtimeDemandReceivedDuringDeleteRefreshesOnlyTheAffectedDraft() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()
            val release = CompletableDeferred<Unit>()
            fixture.beforeDelete = { release.await() }
            val reviewed = fixture.drafts.getValue(firstMailId)
            model.delete(firstMailId, reviewed)
            model.send(firstMailId, reviewed)
            runCurrent()
            assertTrue(fixture.sends.isEmpty())
            assertEquals(listOf(firstMailId), fixture.deletes)
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            release.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(firstMailId, secondMailId, firstMailId, firstMailId), fixture.reads)
            assertEquals(MailDraftStatus.DELETED, model.state.value[firstMailId]?.draft?.status)
        }
    }

    @Test
    fun outlookDeleteAcknowledgementCanRequireReconnectingTheDraftAccount() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            val reviewed = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            fixture.drafts[firstMailId] = reviewed
            model.activate(listOf(firstMailId))
            runCurrent()
            fixture.onDelete = {
                it.copy(
                    accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                    detailAvailable = false,
                )
            }

            model.delete(firstMailId, reviewed)
            advanceUntilIdle()

            val entry = checkNotNull(model.state.value[firstMailId])
            assertEquals(MailDraftStatus.DRAFT, entry.draft?.status)
            assertTrue(entry.draft?.needsReconnect == true)
            assertFalse(entry.canDelete)
            assertEquals(listOf(firstMailId), fixture.deletes)
        }
    }

    @Test
    fun outlookDeleteStaysUnconfirmedWhenItsReadbackFails() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            val reviewed = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            fixture.drafts[firstMailId] = reviewed
            model.activate(listOf(firstMailId))
            runCurrent()
            fixture.beforeDelete = { fixture.readFailure = ApiFailure.Http(403, null, null, null) }

            model.delete(firstMailId, reviewed)
            advanceUntilIdle()
            assertEquals(
                MailDraftModel.Error.DeleteUnconfirmed,
                model.state.value[firstMailId]?.error,
            )
            assertEquals(listOf(firstMailId, firstMailId, firstMailId), fixture.reads)

            fixture.readFailure = null
            model.refresh(firstMailId)
            advanceUntilIdle()
            assertEquals(MailDraftStatus.DELETED, model.state.value[firstMailId]?.draft?.status)
            assertNull(model.state.value[firstMailId]?.error)
            assertEquals(listOf(firstMailId), fixture.deletes)
        }
    }

    @Test
    fun anUnconfirmedDeleteBlocksWritesUntilItsStatusIsKnown() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            val reviewed = fixture.drafts.getValue(firstMailId)
            fixture.beforeDelete = {
                fixture.readFailure = ApiFailure.IncompatibleResponse()
                throw ApiFailure.Network(IOException("Lost response"))
            }

            model.delete(firstMailId, reviewed)
            advanceUntilIdle()
            assertEquals(
                MailDraftModel.Error.DeleteUnconfirmed,
                model.state.value[firstMailId]?.error,
            )

            fixture.readFailure = null
            model.refresh(firstMailId)
            advanceUntilIdle()
            val unresolved = checkNotNull(model.state.value[firstMailId])
            assertEquals(MailDraftStatus.DRAFT, unresolved.draft?.status)
            assertFalse(unresolved.canSend)
            assertFalse(unresolved.canDelete)
            model.send(firstMailId, reviewed)
            model.delete(firstMailId, reviewed)
            advanceUntilIdle()
            assertTrue(fixture.sends.isEmpty())
            assertEquals(listOf(firstMailId), fixture.deletes)

            model.deactivate(listOf(firstMailId))
            model.activate(listOf(firstMailId))
            advanceUntilIdle()
            val reopened = checkNotNull(model.state.value[firstMailId])
            assertEquals(MailDraftModel.Error.DeleteUnconfirmed, reopened.error)
            assertFalse(reopened.canSend)
            assertFalse(reopened.canDelete)

            fixture.drafts[firstMailId] =
                reviewed.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
            model.refresh(firstMailId)
            advanceUntilIdle()
            assertEquals(MailDraftStatus.DELETED, model.state.value[firstMailId]?.draft?.status)
            assertNull(model.state.value[firstMailId]?.error)
        }
    }

    @Test
    fun batchSendingMemberRestoresDraftStatusAndQueuesRefreshOverInFlightRead() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            val sendingDraft = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            fixture.drafts[firstMailId] = sendingDraft.copy(status = MailDraftStatus.SENDING)
            model.activateBatch(mailBatchId)
            runCurrent()
            assertEquals(
                MailDraftStatus.SENDING,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )

            // Outlook rolled back the failed send to draft; opening the draft reconciles the batch.
            fixture.drafts[firstMailId] = sendingDraft
            model.activate(listOf(firstMailId), reviewing = true)
            advanceUntilIdle()
            assertEquals(
                MailDraftStatus.DRAFT,
                model.batches.value[mailBatchId]?.batch?.drafts?.first()?.draftStatus,
            )

            // A newer terminal batch status arriving during an older in-flight read queues a retry.
            val staleRead = CompletableDeferred<Unit>()
            fixture.beforeRead = { if (fixture.reads.size == 2) staleRead.await() }
            model.refresh(firstMailId)
            runCurrent()
            fixture.drafts[firstMailId] = sendingDraft.copy(status = MailDraftStatus.SENT)
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(secondMailId)))
            runCurrent()
            staleRead.complete(Unit)
            advanceUntilIdle()

            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
            assertEquals(3, fixture.reads.count { it == firstMailId })
        }
    }

    @Test
    fun gmailConflictReconnectDoesNotLockOutSendAfterReconnecting() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            val reviewed = fixture.drafts.getValue(firstMailId)
            fixture.onSend = {
                fixture.drafts[firstMailId] =
                    it.copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    )
                throw ApiFailure.Http(409, null, "Reconnect Gmail before continuing", null)
            }

            model.send(firstMailId, reviewed)
            advanceUntilIdle()

            val reconnecting = checkNotNull(model.state.value[firstMailId])
            assertTrue(reconnecting.draft?.needsReconnect == true)
            assertEquals(null, reconnecting.error)

            fixture.drafts[firstMailId] = reviewed
            fixture.onSend = { it.copy(status = MailDraftStatus.SENT) }
            model.refresh(firstMailId)
            advanceUntilIdle()

            val restored = checkNotNull(model.state.value[firstMailId])
            assertEquals(null, restored.error)
            assertTrue(restored.canSend)
            assertTrue(restored.canDelete)

            model.send(firstMailId, reviewed)
            advanceUntilIdle()
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
            assertEquals(listOf(firstMailId, firstMailId), fixture.sends)
        }
    }

    @Test
    fun preflightReadFailureReportsUnavailableWithoutDuplicateRead() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            val reviewed = fixture.drafts.getValue(firstMailId)
            fixture.readFailure = ApiFailure.Http(404, null, null, null)

            model.send(firstMailId, reviewed)
            advanceUntilIdle()

            val entry = checkNotNull(model.state.value[firstMailId])
            assertTrue(entry.unavailable)
            assertEquals(null, entry.draft)
            assertEquals(MailDraftModel.Error.ReadFailed, entry.error)
            assertTrue(fixture.sends.isEmpty())
            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
        }
    }

    @Test
    fun sendingDraftRefreshesOnReviewEntryAndWriteErrorClearsWhenDraftChanges() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            val sending = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            fixture.drafts[firstMailId] = sending.copy(status = MailDraftStatus.SENDING)
            model.activate(listOf(firstMailId))
            runCurrent()
            fixture.drafts[firstMailId] = sending.copy(status = MailDraftStatus.SENT)

            model.activate(listOf(firstMailId), reviewing = true)
            advanceUntilIdle()
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)

            // A 400 rejection keeps its error while the draft is unchanged, then clears on edit.
            model.activate(listOf(secondMailId))
            runCurrent()
            val second = fixture.drafts.getValue(secondMailId)
            fixture.onSend = { throw ApiFailure.Http(400, null, "Invalid recipient", null) }
            model.send(secondMailId, second)
            advanceUntilIdle()
            assertEquals(
                MailDraftModel.Error.WriteRejected,
                model.state.value[secondMailId]?.error,
            )

            fixture.drafts[secondMailId] = second.copy(to = listOf("fixed@example.com"))
            model.refresh(secondMailId)
            advanceUntilIdle()
            assertEquals(null, model.state.value[secondMailId]?.error)
        }
    }

    @Test
    fun connectorSignalsRefreshOnlyVisibleDraftsFromTheMatchingProvider() = runTest {
        withFixture { fixture ->
            fixture.drafts[secondMailId] = mailDraft("Outlook", MailDraftProvider.OUTLOOK)
            fixture.model.activate(listOf(firstMailId, secondMailId))
            runCurrent()
            fixture.changes.emit(ChatChanges(mailConnectorSlugs = setOf("outlook-mail")))
            advanceUntilIdle()
            assertEquals(listOf(firstMailId, secondMailId, secondMailId), fixture.reads)
        }
    }

    internal class Fixture : MailDraftService, AutoCloseable {
        private val store = ViewModelStore()
        private var next = 0
        val changes = MutableSharedFlow<ChatChanges>()
        val drafts = mutableMapOf(firstMailId to mailDraft(), secondMailId to mailDraft("Second"))
        val reads = mutableListOf<String>()
        val batchReads = mutableListOf<String>()
        val sends = mutableListOf<String>()
        val batchSends = mutableListOf<List<String>>()
        val deletes = mutableListOf<String>()
        val sessionFailures = mutableListOf<ApiFailure>()
        var batchEnabled = true
        var switchFailure: ApiFailure? = null
        var onSessionFailure: (ApiFailure) -> Unit = { throw AssertionError(it) }
        var readFailure: ApiFailure? = null
        var beforeRead: suspend () -> Unit = {}
        var beforeBatch: suspend () -> Unit = {}
        var beforeSwitches: suspend () -> Unit = {}
        var onSend: suspend (MailDraft) -> MailDraft = { it.copy(status = MailDraftStatus.SENT) }
        var onSendBatch: suspend (List<String>) -> SendMailDraftsResponse = { ids ->
            SendMailDraftsResponse(
                ids.map { id ->
                    val updated = drafts.getValue(id).copy(status = MailDraftStatus.SENT)
                    drafts[id] = updated
                    MailDraftBatchSendResult(
                        mailDraftId = id,
                        outcome = MailDraftBatchSendOutcome.SENT,
                        mailDraft = updated,
                    )
                },
            )
        }
        var beforeDelete: suspend () -> Unit = {}
        var deleteFailure: (String) -> ApiFailure? = { null }
        var onDelete: (MailDraft) -> MailDraft = {
            it.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
        }
        private val cards =
            ConversationActionCards.forTesting(changes) { scope ->
                    ConversationActionCardStores(
                        mailDrafts =
                            MailDraftModel(
                                this,
                                WorkspaceFeatureSwitches({
                                        beforeSwitches()
                                        switchFailure?.let { throw it }
                                        if (batchEnabled) setOf("mailBatchSend") else emptySet()
                                    })
                                    .also { store.put("switches-$next", it) },
                                {
                                    sessionFailures += it
                                    onSessionFailure(it)
                                },
                                scope = scope,
                            ),
                    )
                }
                .also { store.put("mail-${next++}", it) }
        val model: MailDraftModel
            get() = checkNotNull(cards.mailDrafts)

        override suspend fun get(id: String): MailDraft {
            reads += id
            val snapshot = drafts.getValue(id)
            beforeRead()
            readFailure?.let { throw it }
            return snapshot
        }

        override suspend fun getBatch(id: String): MailDraftBatch {
            batchReads += id
            val snapshot = mailBatch(drafts)
            beforeBatch()
            return snapshot
        }

        override suspend fun send(id: String): MailDraft {
            sends += id
            return onSend(drafts.getValue(id)).also { drafts[id] = it }
        }

        override suspend fun sendBatch(ids: List<String>): SendMailDraftsResponse {
            batchSends += ids
            return onSendBatch(ids)
        }

        override suspend fun delete(id: String) {
            deletes += id
            beforeDelete()
            deleteFailure(id)?.let { throw it }
            drafts[id] = onDelete(drafts.getValue(id))
        }

        override suspend fun part(id: String, partId: String, maxBytes: Long) =
            error("Unexpected part read")

        override suspend fun downloadPart(id: String, partId: String, file: File, maxBytes: Long) =
            error("Unexpected part download")

        override fun close() = store.clear()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MailDraftBounceModelTest {
    @Test
    fun batchCardCatchesBounceNotifiedBeforeItsFirstSummaryArrives() = runTest {
        withFixture { fixture ->
            val sent = mailDraft().copy(status = MailDraftStatus.SENT)
            fixture.drafts[firstMailId] = sent
            val release = CompletableDeferred<Unit>()
            fixture.beforeBatch = { release.await() }
            val model = fixture.model
            model.activateBatch(mailBatchId)
            runCurrent()
            assertEquals(listOf(mailBatchId), fixture.batchReads)

            fixture.drafts[firstMailId] = sent.copy(bounces = listOf(mailBounce))
            val change = checkNotNull(chatChanges("mailDraftChanged:$firstMailId"))
            fixture.changes.emit(change)
            fixture.changes.emit(change)
            runCurrent()
            release.complete(Unit)
            advanceUntilIdle()

            val members = checkNotNull(model.batches.value[mailBatchId]?.batch?.drafts)
            assertEquals(listOf(true, null), members.map { it.bounced })
            assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReads)
            assertTrue(fixture.reads.isEmpty())
        }
    }

    @Test
    fun returningToBatchIgnoresRetiredAndUnrelatedChanges() = runTest {
        withFixture { fixture ->
            val sent = mailDraft().copy(status = MailDraftStatus.SENT)
            fixture.drafts[firstMailId] = sent
            val release = CompletableDeferred<Unit>()
            fixture.beforeBatch = { release.await() }
            val model = fixture.model
            model.activateBatch(mailBatchId)
            runCurrent()
            fixture.drafts[firstMailId] = sent.copy(bounces = listOf(mailBounce))
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
            runCurrent()
            model.deactivateBatch(mailBatchId)

            model.activateBatch(mailBatchId)
            runCurrent()
            fixture.changes.emit(ChatChanges(mailDraftIds = setOf(unavailableMailId)))
            runCurrent()
            release.complete(Unit)
            advanceUntilIdle()

            val members = checkNotNull(model.batches.value[mailBatchId]?.batch?.drafts)
            assertEquals(listOf(true, null), members.map { it.bounced })
            assertEquals(listOf(mailBatchId, mailBatchId), fixture.batchReads)
            assertTrue(fixture.reads.isEmpty())
        }
    }

    @Test
    fun batchBounceArrivingDuringFirstReadsRefreshesOnlyTheStaleDetail() = runTest {
        withFixture { fixture ->
            val sent = mailDraft().copy(status = MailDraftStatus.SENT)
            val bounced = sent.copy(bounces = listOf(mailBounce))
            val release = CompletableDeferred<Unit>()
            fixture.drafts[firstMailId] = sent
            fixture.drafts[secondMailId] = bounced
            fixture.beforeRead = { release.await() }
            val model = fixture.model
            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()
            assertEquals(listOf(firstMailId, secondMailId), fixture.reads)

            // Only the batch has seen the new failure. Both detail responses are still in flight.
            fixture.drafts[firstMailId] = bounced
            model.activateBatch(mailBatchId)
            runCurrent()
            val members = checkNotNull(model.batches.value[mailBatchId]?.batch?.drafts)
            assertEquals(listOf(true, true), members.map { it.bounced })

            release.complete(Unit)
            advanceUntilIdle()
            for (id in listOf(firstMailId, secondMailId)) {
                assertEquals(listOf(mailBounce), model.state.value[id]?.draft?.bounces)
            }
            assertEquals(listOf(firstMailId, secondMailId, firstMailId), fixture.reads)
        }
    }

    @Test
    fun summaryBounceRefreshesAnAlreadySentDraft() = runTest {
        withFixture { fixture ->
            val sent = mailDraft().copy(status = MailDraftStatus.SENT)
            fixture.drafts[firstMailId] = sent
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            assertNull(model.state.value[firstMailId]?.draft?.bounces)

            fixture.drafts[firstMailId] = sent.copy(bounces = listOf(mailBounce))
            model.activateBatch(mailBatchId)
            advanceUntilIdle()

            assertEquals(listOf(firstMailId, firstMailId), fixture.reads)
            assertEquals(listOf(mailBounce), model.state.value[firstMailId]?.draft?.bounces)
            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
        }
    }

    @Test
    fun draftBounceUpdatesMountedBatchBeforeItsReadCompletes() = runTest {
        withFixture { fixture ->
            val sent = mailDraft().copy(status = MailDraftStatus.SENT)
            fixture.drafts[firstMailId] = sent
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.activate(listOf(firstMailId))
            runCurrent()

            val stale = CompletableDeferred<Unit>()
            fixture.beforeBatch = { stale.await() }
            model.observeBatchResumed(mailBatchId, refresh = true)
            runCurrent()
            assertEquals(2, fixture.batchReads.size)
            fixture.drafts[firstMailId] = sent.copy(bounces = listOf(mailBounce))
            fixture.changes.emit(checkNotNull(chatChanges("mailDraftChanged:$firstMailId")))
            runCurrent()
            val member = model.batches.value[mailBatchId]?.batch?.drafts?.first()
            assertEquals(true, member?.bounced)
            assertEquals(MailDraftStatus.SENT, member?.draftStatus)

            stale.complete(Unit)
            advanceUntilIdle()
            assertEquals(true, model.batches.value[mailBatchId]?.batch?.drafts?.first()?.bounced)
        }
    }

    @Test
    fun firstBatchReadPreservesBounceAlreadyConfirmedByDraft() = runTest {
        withFixture { fixture ->
            val sent = mailDraft().copy(status = MailDraftStatus.SENT)
            fixture.drafts[firstMailId] = sent
            val model = fixture.model
            val stale = CompletableDeferred<Unit>()
            fixture.beforeBatch = { stale.await() }
            model.activateBatch(mailBatchId)
            runCurrent()
            assertEquals(listOf(mailBatchId), fixture.batchReads)

            fixture.drafts[firstMailId] = sent.copy(bounces = listOf(mailBounce))
            model.activate(listOf(firstMailId))
            runCurrent()
            assertEquals(listOf(mailBounce), model.state.value[firstMailId]?.draft?.bounces)
            stale.complete(Unit)
            advanceUntilIdle()

            val members = checkNotNull(model.batches.value[mailBatchId]?.batch?.drafts)
            assertEquals(listOf(true, null), members.map { it.bounced })
            assertEquals(listOf(firstMailId), fixture.reads)
        }
    }

    @Test
    fun checkStatusTracksActiveAndCoalescedReadsAndClearsOnFailureOrPause() = runTest {
        withFixture { fixture ->
            fixture.drafts[firstMailId] = mailDraft().copy(status = MailDraftStatus.QUEUED)
            val model = fixture.model
            model.activate(listOf(firstMailId))
            runCurrent()
            assertTrue(model.checking.value.isEmpty())

            // Passive background refresh does not mark the manual Check status button as checking.
            val backgroundGate = CompletableDeferred<Unit>()
            fixture.beforeRead = { backgroundGate.await() }
            model.refresh(firstMailId)
            runCurrent()
            assertTrue(model.checking.value.isEmpty())

            // Tapping Check status during a background read marks checking until the coalesced run
            // completes.
            val trailingGate = CompletableDeferred<Unit>()
            fixture.beforeRead = { trailingGate.await() }
            model.checkStatus(firstMailId)
            assertTrue(firstMailId in model.checking.value)
            model.checkStatus(firstMailId)
            backgroundGate.complete(Unit)
            runCurrent()
            assertTrue(firstMailId in model.checking.value)
            trailingGate.complete(Unit)
            advanceUntilIdle()
            assertFalse(firstMailId in model.checking.value)
            assertEquals(3, fixture.reads.size)

            // Failure clears checking cleanly.
            val failureGate = CompletableDeferred<Unit>()
            fixture.readFailure = ApiFailure.Http(500, null, null, null)
            fixture.beforeRead = { failureGate.await() }
            model.checkStatus(firstMailId)
            runCurrent()
            assertTrue(firstMailId in model.checking.value)
            failureGate.complete(Unit)
            advanceUntilIdle()
            assertFalse(firstMailId in model.checking.value)

            // Pausing clears checking immediately.
            val pauseGate = CompletableDeferred<Unit>()
            fixture.readFailure = null
            fixture.beforeRead = { pauseGate.await() }
            model.checkStatus(firstMailId)
            runCurrent()
            assertTrue(firstMailId in model.checking.value)
            model.pauseDrafts(listOf(firstMailId))
            assertFalse(firstMailId in model.checking.value)
            pauseGate.complete(Unit)
            advanceUntilIdle()
            assertTrue(model.checking.value.isEmpty())
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MailDraftBulkModelTest {
    @Test
    fun bulkSendHandlesSentQueuedSendingDeletedAndSkippedWithoutGetStorm() = runTest {
        withFixture { fixture ->
            val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
            val fourthId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23116"
            val fifthId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23117"
            val sentDraft = mailDraft("First")
            val queuedDraft = mailDraft("Second")
            val outlookDraft = mailDraft("Third", MailDraftProvider.OUTLOOK)
            val deletedDraft = mailDraft("Fourth")
            val skippedDraft = mailDraft("Fifth")
            fixture.drafts.clear()
            fixture.drafts[firstMailId] = sentDraft
            fixture.drafts[secondMailId] = queuedDraft
            fixture.drafts[thirdId] = outlookDraft
            fixture.drafts[fourthId] = deletedDraft
            fixture.drafts[fifthId] = skippedDraft

            val model = fixture.model
            val allIds = listOf(firstMailId, secondMailId, thirdId, fourthId, fifthId)
            model.activateBatch(mailBatchId)
            model.activate(allIds)
            runCurrent()
            val readsBefore = fixture.reads.size
            val batchReadsBefore = fixture.batchReads.size

            val sentResult = sentDraft.copy(status = MailDraftStatus.SENT)
            val sendingResult = outlookDraft.copy(status = MailDraftStatus.SENDING)
            val deletedResult =
                deletedDraft.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
            fixture.onSendBatch = {
                SendMailDraftsResponse(
                    listOf(
                        MailDraftBatchSendResult(
                            firstMailId.uppercase(),
                            MailDraftBatchSendOutcome.SENT,
                            sentResult,
                        ),
                        MailDraftBatchSendResult(secondMailId, MailDraftBatchSendOutcome.QUEUED),
                        MailDraftBatchSendResult(
                            thirdId,
                            MailDraftBatchSendOutcome.SENDING,
                            sendingResult,
                        ),
                        MailDraftBatchSendResult(
                            fourthId,
                            MailDraftBatchSendOutcome.DELETED,
                            deletedResult,
                        ),
                        MailDraftBatchSendResult(fifthId, MailDraftBatchSendOutcome.SKIPPED),
                    ),
                )
            }

            model.sendBatch(mailBatchId, allIds)
            advanceUntilIdle()

            val result = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(1, result.sent)
            assertEquals(1, result.queued)
            assertEquals(1, result.awaitingConfirmation)
            assertEquals(1, result.deleted)
            assertEquals(1, result.skipped)
            assertEquals(0, result.failed)
            assertEquals(allIds.toSet(), result.clearedIds)

            assertEquals(MailDraftStatus.SENT, model.state.value[firstMailId]?.draft?.status)
            assertEquals(MailDraftStatus.QUEUED, model.state.value[secondMailId]?.draft?.status)
            assertNull(model.state.value[secondMailId]?.error)
            assertEquals(MailDraftStatus.SENDING, model.state.value[thirdId]?.draft?.status)
            assertEquals(MailDraftModel.Error.SendUnconfirmed, model.state.value[thirdId]?.error)
            assertFalse(checkNotNull(model.state.value[thirdId]).canSend)
            assertEquals(MailDraftStatus.DELETED, model.state.value[fourthId]?.draft?.status)

            val batchStatuses =
                model.batches.value[mailBatchId]?.batch?.drafts?.associate {
                    it.mailDraftId to it.draftStatus
                }
            assertEquals(MailDraftStatus.SENT, batchStatuses?.get(firstMailId))
            assertEquals(MailDraftStatus.QUEUED, batchStatuses?.get(secondMailId))
            assertEquals(MailDraftStatus.SENDING, batchStatuses?.get(thirdId))
            assertEquals(MailDraftStatus.DELETED, batchStatuses?.get(fourthId))

            // Only the SKIPPED draft refreshes; QUEUED, SENDING, SENT, DELETED and batch do not
            // trigger GET storms.
            assertEquals(listOf(fifthId), fixture.reads.drop(readsBefore))
            assertEquals(batchReadsBefore, fixture.batchReads.size)
        }
    }

    @Test
    fun bulkSendRefreshesFailedDraftForReconnectAndSkipsReloadsWhenRateLimited() = runTest {
        withFixture { fixture ->
            val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
            fixture.drafts[thirdId] = mailDraft("Third")
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.activate(listOf(firstMailId, secondMailId, thirdId))
            runCurrent()

            // First: FAILED without rate limit refreshes detail to reveal reconnect requirement.
            fixture.drafts[firstMailId] =
                fixture.drafts
                    .getValue(firstMailId)
                    .copy(accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT)
            fixture.onSendBatch = {
                SendMailDraftsResponse(
                    listOf(
                        MailDraftBatchSendResult(firstMailId, MailDraftBatchSendOutcome.FAILED),
                    ),
                )
            }
            model.sendBatch(mailBatchId, listOf(firstMailId))
            advanceUntilIdle()
            val failedResult = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(1, failedResult.failed)
            assertTrue(failedResult.clearedIds.isEmpty())
            assertTrue(model.state.value[firstMailId]?.draft?.needsReconnect == true)

            // Second: RATE_LIMITED + NOT_STARTED keep items selected and trigger zero reloads.
            val readsBefore = fixture.reads.size
            val batchReadsBefore = fixture.batchReads.size
            fixture.onSendBatch = {
                SendMailDraftsResponse(
                    listOf(
                        MailDraftBatchSendResult(
                            secondMailId,
                            MailDraftBatchSendOutcome.RATE_LIMITED,
                        ),
                        MailDraftBatchSendResult(thirdId, MailDraftBatchSendOutcome.NOT_STARTED),
                    ),
                )
            }
            model.sendBatch(mailBatchId, listOf(secondMailId, thirdId))
            advanceUntilIdle()
            val rateLimitedResult = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(2, rateLimitedResult.notStarted)
            assertTrue(rateLimitedResult.rateLimited)
            assertTrue(rateLimitedResult.clearedIds.isEmpty())
            assertEquals(MailDraftModel.Error.RateLimited, model.state.value[secondMailId]?.error)
            assertNull(model.state.value[thirdId]?.error)
            assertEquals(readsBefore, fixture.reads.size)
            assertEquals(batchReadsBefore, fixture.batchReads.size)
        }
    }

    @Test
    fun bulkSendHandlesRejectedRateLimitedAndAmbiguousHttpFailures() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()

            // HTTP 429 MAIL_RATE_LIMITED keeps draft selected with no reload storm.
            val readsBefore429 = fixture.reads.size
            val batchReadsBefore429 = fixture.batchReads.size
            fixture.onSendBatch = {
                throw ApiFailure.Http(429, "MAIL_RATE_LIMITED", null, 30)
            }
            model.sendBatch(mailBatchId, listOf(firstMailId))
            advanceUntilIdle()
            val r429 = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(1, r429.notStarted)
            assertTrue(r429.rateLimited)
            assertTrue(r429.clearedIds.isEmpty())
            assertEquals(readsBefore429, fixture.reads.size)
            assertEquals(batchReadsBefore429, fixture.batchReads.size)

            // HTTP 400 definitively rejected clears unconfirmed write and reports failed.
            fixture.onSendBatch = { throw ApiFailure.Http(400, null, null, null) }
            model.sendBatch(mailBatchId, listOf(firstMailId))
            advanceUntilIdle()
            val r400 = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(1, r400.failed)
            assertEquals(MailDraftModel.Error.WriteRejected, model.state.value[firstMailId]?.error)
            assertTrue(checkNotNull(model.state.value[firstMailId]).canSend)

            // HTTP 502 ambiguous leaves PendingWrite.Send + SendUnconfirmed and clears selection.
            fixture.onSendBatch = { throw ApiFailure.Http(502, null, null, null) }
            model.sendBatch(mailBatchId, listOf(secondMailId))
            advanceUntilIdle()
            val r502 = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(1, r502.awaitingConfirmation)
            assertEquals(setOf(secondMailId), r502.clearedIds)
            assertEquals(
                MailDraftModel.Error.SendUnconfirmed,
                model.state.value[secondMailId]?.error,
            )
            assertFalse(checkNotNull(model.state.value[secondMailId]).canSend)
        }
    }

    @Test
    fun confirmBatchSendEnabledChecksLiveSwitchAndReportsSessionFailures() = runTest {
        withFixture { fixture ->
            fixture.onSessionFailure = {}
            val model = fixture.model

            assertEquals(
                MailDraftModel.BatchSendSwitchCheck.Enabled,
                model.confirmBatchSendEnabled(),
            )
            assertEquals(true, model.switches.value.batchEnabled)

            fixture.batchEnabled = false
            assertEquals(
                MailDraftModel.BatchSendSwitchCheck.Disabled,
                model.confirmBatchSendEnabled(),
            )
            assertEquals(false, model.switches.value.batchEnabled)

            fixture.switchFailure = ApiFailure.Network(IOException("offline"))
            assertEquals(
                MailDraftModel.BatchSendSwitchCheck.Failed,
                model.confirmBatchSendEnabled(),
            )
            assertTrue(fixture.sessionFailures.isEmpty())

            fixture.switchFailure = ApiFailure.Unauthenticated()
            assertEquals(
                MailDraftModel.BatchSendSwitchCheck.Failed,
                model.confirmBatchSendEnabled(),
            )
            assertEquals(1, fixture.sessionFailures.size)
            assertTrue(model.switches.value.failed)
        }
    }

    @Test
    fun bulkDiscardPreservesOutlookReadbackAndStopsEarlyOnRateLimitOrAuthFailure() = runTest {
        withFixture { fixture ->
            val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
            val fourthId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23116"
            val outlookDeleted = mailDraft("Outlook ok", MailDraftProvider.OUTLOOK)
            val outlookReconnect = mailDraft("Outlook reconnect", MailDraftProvider.OUTLOOK)
            val outlookReadbackFail = mailDraft("Outlook ambiguous", MailDraftProvider.OUTLOOK)
            fixture.drafts.clear()
            fixture.drafts[firstMailId] = mailDraft("Gmail")
            fixture.drafts[secondMailId] = outlookDeleted
            fixture.drafts[thirdId] = outlookReconnect
            fixture.drafts[fourthId] = outlookReadbackFail
            val model = fixture.model
            val allIds = listOf(firstMailId, secondMailId, thirdId, fourthId)
            model.activateBatch(mailBatchId)
            model.activate(allIds)
            runCurrent()

            fixture.onDelete = { draft ->
                when (draft.subject) {
                    "Outlook reconnect" ->
                        draft.copy(accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT)
                    "Outlook ambiguous" -> draft
                    else -> draft.copy(status = MailDraftStatus.DELETED, detailAvailable = false)
                }
            }
            var failFourthReadback = false
            fixture.beforeRead = {
                if (failFourthReadback) {
                    failFourthReadback = false
                    throw ApiFailure.Http(502, null, null, null)
                }
            }
            fixture.beforeDelete = {
                if (fixture.deletes.lastOrNull() == fourthId) failFourthReadback = true
            }

            model.discardBatch(mailBatchId, allIds)
            advanceUntilIdle()

            val result = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(2, result.discarded)
            assertEquals(1, result.failed)
            assertEquals(1, result.awaitingConfirmation)
            assertEquals(setOf(firstMailId, secondMailId, thirdId, fourthId), result.clearedIds)
            assertEquals(MailDraftStatus.DELETED, model.state.value[firstMailId]?.draft?.status)
            assertEquals(MailDraftStatus.DELETED, model.state.value[secondMailId]?.draft?.status)
            assertTrue(model.state.value[thirdId]?.draft?.needsReconnect == true)
            assertEquals(
                MailDraftModel.Error.DeleteUnconfirmed,
                model.state.value[fourthId]?.error,
            )
            assertFalse(checkNotNull(model.state.value[fourthId]).canDelete)
        }
    }

    @Test
    fun bulkDiscardStopsOnRateLimitAndAuthFailureLeavingRemainingNotStarted() = runTest {
        withFixture { fixture ->
            fixture.onSessionFailure = {}
            val model = fixture.model
            model.activateBatch(mailBatchId)
            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()

            // Rate limit on draft 1 stops before draft 2 without GET/batch reload storm.
            val readsBefore = fixture.reads.size
            val batchReadsBefore = fixture.batchReads.size
            fixture.deleteFailure = {
                ApiFailure.Http(409, "MAIL_RATE_LIMITED", null, 30)
            }
            model.discardBatch(mailBatchId, listOf(firstMailId, secondMailId))
            advanceUntilIdle()
            val rateLimited = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(listOf(firstMailId), fixture.deletes)
            assertEquals(2, rateLimited.notStarted)
            assertTrue(rateLimited.rateLimited)
            assertTrue(rateLimited.clearedIds.isEmpty())
            assertEquals(MailDraftModel.Error.RateLimited, model.state.value[firstMailId]?.error)
            assertNull(model.state.value[secondMailId]?.error)
            assertEquals(readsBefore, fixture.reads.size)
            assertEquals(batchReadsBefore, fixture.batchReads.size)

            // 403 on draft 1 stops before draft 2 without marking draft 2 unconfirmed or
            // triggering a doomed batch reload.
            fixture.deletes.clear()
            val batchReadsBefore403 = fixture.batchReads.size
            fixture.deleteFailure = { ApiFailure.Http(403, null, null, null) }
            model.discardBatch(mailBatchId, listOf(firstMailId, secondMailId))
            advanceUntilIdle()
            val forbidden = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(listOf(firstMailId), fixture.deletes)
            assertEquals(1, forbidden.failed)
            assertEquals(1, forbidden.notStarted)
            assertEquals(MailDraftModel.Error.WriteRejected, model.state.value[firstMailId]?.error)
            assertNull(model.state.value[secondMailId]?.error)
            assertEquals(batchReadsBefore403, fixture.batchReads.size)
        }
    }

    @Test
    fun bulkSendLocksMissingResponseItemsSuppressesEnqueueGetStormsAndGuardsReviewedDrafts() =
        runTest {
            withFixture { fixture ->
                fixture.onSessionFailure = {}
                val original = mailDraft("Original")
                fixture.drafts[firstMailId] = original
                fixture.drafts[secondMailId] = mailDraft("Queued")
                val model = fixture.model
                model.activateBatch(mailBatchId)
                model.activate(listOf(firstMailId, secondMailId))
                runCurrent()

                // 1. Missing item in 200 response stays PendingWrite.Send / SendUnconfirmed, while
                // in-flight enqueue mailDraftChanged for QUEUED does not trigger per-draft GETs.
                val readsBefore = fixture.reads.size
                val release = CompletableDeferred<Unit>()
                fixture.onSendBatch = {
                    release.await()
                    SendMailDraftsResponse(
                        listOf(
                            MailDraftBatchSendResult(
                                secondMailId,
                                MailDraftBatchSendOutcome.QUEUED,
                            ),
                        ),
                    )
                }
                model.sendBatch(mailBatchId, listOf(firstMailId, secondMailId))
                runCurrent()
                fixture.changes.emit(checkNotNull(chatChanges("mailDraftChanged:$secondMailId")))
                runCurrent()
                release.complete(Unit)
                advanceUntilIdle()

                val missingResult = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(1, missingResult.awaitingConfirmation)
                assertEquals(1, missingResult.queued)
                assertEquals(setOf(firstMailId, secondMailId), missingResult.clearedIds)
                assertEquals(
                    MailDraftModel.Error.SendUnconfirmed,
                    model.state.value[firstMailId]?.error,
                )
                assertFalse(checkNotNull(model.state.value[firstMailId]).canSend)
                assertEquals(readsBefore, fixture.reads.size)

                // 2. Reviewed snapshot mismatch skips sending and marks Error.ReviewChanged.
                val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
                val reviewedThird = mailDraft("Before edit")
                val editedThird = reviewedThird.copy(subject = "Edited remotely")
                fixture.drafts[thirdId] = editedThird
                model.activate(listOf(thirdId))
                runCurrent()
                fixture.batchSends.clear()
                model.sendBatch(mailBatchId, listOf(thirdId), mapOf(thirdId to reviewedThird))
                advanceUntilIdle()
                assertTrue(fixture.batchSends.isEmpty())
                val changedResult = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(1, changedResult.skipped)
                assertEquals(setOf(thirdId), changedResult.clearedIds)
                assertEquals(
                    MailDraftModel.Error.ReviewChanged,
                    model.state.value[thirdId]?.error,
                )

                // 3. Workspace session failure (401) does not trigger doomed batch/draft reloads.
                val readsBefore401 = fixture.reads.size
                val batchReadsBefore401 = fixture.batchReads.size
                fixture.onSendBatch = { throw ApiFailure.Unauthenticated() }
                model.sendBatch(mailBatchId, listOf(thirdId))
                advanceUntilIdle()
                assertEquals(1, fixture.sessionFailures.size)
                assertEquals(readsBefore401, fixture.reads.size)
                assertEquals(batchReadsBefore401, fixture.batchReads.size)
            }
        }

    @Test
    fun bulkDiscardOutlookReadbackSkipsSentAndStopsEarlyOnRateLimitOrSessionFailure() = runTest {
        withFixture { fixture ->
            fixture.onSessionFailure = {}
            val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
            fixture.drafts.clear()
            fixture.drafts[firstMailId] = mailDraft("Already sent", MailDraftProvider.OUTLOOK)
            fixture.drafts[secondMailId] = mailDraft("Rate limited", MailDraftProvider.OUTLOOK)
            fixture.drafts[thirdId] = mailDraft("Remaining", MailDraftProvider.OUTLOOK)
            val model = fixture.model
            val allIds = listOf(firstMailId, secondMailId, thirdId)
            model.activateBatch(mailBatchId)
            model.activate(allIds)
            runCurrent()

            fixture.onDelete = { draft ->
                if (draft.subject == "Already sent") draft.copy(status = MailDraftStatus.SENT)
                else draft
            }
            var failSecondReadback = false
            fixture.beforeDelete = {
                if (fixture.deletes.lastOrNull() == secondMailId) failSecondReadback = true
            }
            fixture.beforeRead = {
                if (failSecondReadback) {
                    failSecondReadback = false
                    throw ApiFailure.Http(429, "MAIL_RATE_LIMITED", null, 30)
                }
            }
            val batchReadsBefore = fixture.batchReads.size

            model.discardBatch(mailBatchId, allIds)
            advanceUntilIdle()

            val result = checkNotNull(model.batchActions.value[mailBatchId]?.result)
            assertEquals(listOf(firstMailId, secondMailId), fixture.deletes)
            assertEquals(1, result.skipped)
            assertEquals(1, result.awaitingConfirmation)
            assertEquals(1, result.notStarted)
            assertTrue(result.rateLimited)
            assertEquals(setOf(firstMailId, secondMailId), result.clearedIds)
            assertEquals(batchReadsBefore, fixture.batchReads.size)
        }
    }

    @Test
    fun bulkSendHandlesOutlookReconnectDraftPreservesNotStartedInvalidationsAndSkips403Reloads() =
        runTest {
            withFixture { fixture ->
                fixture.onSessionFailure = {}
                val outlookDraft = mailDraft("Outlook draft", MailDraftProvider.OUTLOOK)
                val gmailFirst = mailDraft("Gmail first")
                val gmailSecond = mailDraft("Gmail second")
                val thirdId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23115"
                fixture.drafts.clear()
                fixture.drafts[firstMailId] = outlookDraft
                fixture.drafts[secondMailId] = gmailFirst
                fixture.drafts[thirdId] = gmailSecond
                val model = fixture.model
                model.activateBatch(mailBatchId)
                model.activate(listOf(firstMailId, secondMailId, thirdId))
                runCurrent()

                // 1. Server returns SENDING with status=DRAFT + accessStatus=RECONNECT for an
                // Outlook draft whose send rolled back on auth failure: must clear PendingWrite,
                // report failed (not unconfirmed), and allow sending again after reconnect.
                val reconnectOutlook =
                    outlookDraft.copy(
                        accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                        detailAvailable = false,
                    )
                fixture.onSendBatch = {
                    SendMailDraftsResponse(
                        listOf(
                            MailDraftBatchSendResult(
                                firstMailId,
                                MailDraftBatchSendOutcome.SENDING,
                                reconnectOutlook,
                            ),
                        ),
                    )
                }
                model.sendBatch(mailBatchId, listOf(firstMailId))
                advanceUntilIdle()
                val outlookResult = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(1, outlookResult.failed)
                assertEquals(0, outlookResult.awaitingConfirmation)
                assertEquals(setOf(firstMailId), outlookResult.clearedIds)
                assertTrue(model.state.value[firstMailId]?.draft?.needsReconnect == true)
                assertNull(model.state.value[firstMailId]?.error)

                // After Outlook reconnects, refreshing restores write actions cleanly.
                fixture.drafts[firstMailId] = outlookDraft
                model.refresh(firstMailId)
                advanceUntilIdle()
                assertTrue(model.state.value[firstMailId]?.canSend == true)
                assertNull(model.state.value[firstMailId]?.error)

                // 2. Non-rate-limited FAILED + NOT_STARTED refreshes sibling drafts to Reconnect
                // required even when the server emits no connector:changed event.
                fixture.onSendBatch = {
                    fixture.drafts[secondMailId] =
                        gmailFirst.copy(
                            accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                            detailAvailable = false,
                        )
                    fixture.drafts[thirdId] =
                        gmailSecond.copy(
                            accessStatus = MailDraftResponseMailDraftAccessStatus.RECONNECT,
                            detailAvailable = false,
                        )
                    SendMailDraftsResponse(
                        listOf(
                            MailDraftBatchSendResult(
                                secondMailId,
                                MailDraftBatchSendOutcome.FAILED,
                            ),
                            MailDraftBatchSendResult(
                                thirdId,
                                MailDraftBatchSendOutcome.NOT_STARTED,
                            ),
                        ),
                    )
                }
                val readsBeforeBlocked = fixture.reads.size
                model.sendBatch(mailBatchId, listOf(secondMailId, thirdId))
                advanceUntilIdle()
                assertTrue(model.state.value[secondMailId]?.draft?.needsReconnect == true)
                assertTrue(model.state.value[thirdId]?.draft?.needsReconnect == true)
                assertEquals(
                    listOf(secondMailId, thirdId),
                    fixture.reads.drop(readsBeforeBlocked),
                )

                // 3. HTTP 403 on bulk send avoids per-draft and batch 403 reload storms without
                // reporting a workspace session sign-out.
                val readsBefore403 = fixture.reads.size
                val batchReadsBefore403 = fixture.batchReads.size
                fixture.onSendBatch = { throw ApiFailure.Http(403, null, null, null) }
                model.sendBatch(mailBatchId, listOf(firstMailId))
                advanceUntilIdle()
                val forbidden = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(1, forbidden.failed)
                assertEquals(
                    MailDraftModel.Error.WriteRejected,
                    model.state.value[firstMailId]?.error,
                )
                assertTrue(fixture.sessionFailures.isEmpty())
                assertEquals(readsBefore403, fixture.reads.size)
                assertEquals(batchReadsBefore403, fixture.batchReads.size)

                // 4. Generic HTTP 429 (without MAIL_RATE_LIMITED code) avoids reload storms on
                // bulk send and stops sequential bulk discard early without reloads.
                fixture.drafts[secondMailId] = gmailFirst
                fixture.drafts[thirdId] = gmailSecond
                model.refresh(secondMailId)
                model.refresh(thirdId)
                advanceUntilIdle()

                val readsBefore429Send = fixture.reads.size
                val batchReadsBefore429Send = fixture.batchReads.size
                fixture.onSendBatch = { throw ApiFailure.Http(429, null, null, 15) }
                model.sendBatch(mailBatchId, listOf(secondMailId, thirdId))
                advanceUntilIdle()
                val genericSend429 = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(2, genericSend429.notStarted)
                assertTrue(genericSend429.rateLimited)
                assertTrue(genericSend429.clearedIds.isEmpty())
                assertEquals(
                    MailDraftModel.Error.RateLimited,
                    model.state.value[secondMailId]?.error,
                )
                assertEquals(readsBefore429Send, fixture.reads.size)
                assertEquals(batchReadsBefore429Send, fixture.batchReads.size)

                val readsBefore429Discard = fixture.reads.size
                val batchReadsBefore429Discard = fixture.batchReads.size
                fixture.onDelete = { throw ApiFailure.Http(429, null, null, 15) }
                model.discardBatch(mailBatchId, listOf(secondMailId, thirdId))
                advanceUntilIdle()
                val genericDiscard429 = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(2, genericDiscard429.notStarted)
                assertTrue(genericDiscard429.rateLimited)
                assertEquals(listOf(secondMailId), fixture.deletes)
                assertEquals(readsBefore429Discard, fixture.reads.size)
                assertEquals(batchReadsBefore429Discard, fixture.batchReads.size)

                // 5. Outlook unconfirmed SENDING with returned mailDraft suppresses redundant
                // readback from the server's own in-flight mailDraftChanged event.
                val releaseSending = CompletableDeferred<Unit>()
                val readsBeforeSending = fixture.reads.size
                fixture.onSendBatch = {
                    releaseSending.await()
                    SendMailDraftsResponse(
                        listOf(
                            MailDraftBatchSendResult(
                                firstMailId,
                                MailDraftBatchSendOutcome.SENDING,
                                outlookDraft.copy(status = MailDraftStatus.SENDING),
                            ),
                        ),
                    )
                }
                model.sendBatch(mailBatchId, listOf(firstMailId))
                runCurrent()
                fixture.changes.emit(ChatChanges(mailDraftIds = setOf(firstMailId)))
                runCurrent()
                releaseSending.complete(Unit)
                advanceUntilIdle()
                val sendingResult = checkNotNull(model.batchActions.value[mailBatchId]?.result)
                assertEquals(1, sendingResult.awaitingConfirmation)
                assertEquals(
                    MailDraftModel.Error.SendUnconfirmed,
                    model.state.value[firstMailId]?.error,
                )
                assertFalse(checkNotNull(model.state.value[firstMailId]).canSend)
                assertEquals(readsBeforeSending, fixture.reads.size)
            }
        }

    @Test
    fun batchReviewStatePersistsAcrossDeactivateAndPrunesSelectionsSynchronously() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()

            model.setBatchFilter(mailBatchId, MailBatchFilter.Drafts)
            model.setBatchPage(mailBatchId, 1)
            model.toggleBatchSelection(mailBatchId, firstMailId, checked = true)
            model.toggleBatchSelection(mailBatchId, secondMailId, checked = true)

            // Deactivating the batch (e.g. rotation / pause) keeps model-owned review state.
            model.deactivateBatch(mailBatchId)
            val retained = checkNotNull(model.batchReviews.value[mailBatchId])
            assertEquals(MailBatchFilter.Drafts, retained.filter)
            assertEquals(1, retained.requestedPage)
            assertEquals(setOf(firstMailId, secondMailId), retained.selectedIds)

            // Sending firstMailId synchronously prunes it from selectedIds while retaining second.
            model.activateBatch(mailBatchId, reviewing = true)
            runCurrent()
            model.send(firstMailId, fixture.drafts.getValue(firstMailId))
            advanceUntilIdle()
            assertEquals(
                setOf(secondMailId),
                model.batchReviews.value[mailBatchId]?.selectedIds,
            )

            model.closeBatchReview(mailBatchId)
            assertNull(model.batchReviews.value[mailBatchId])
        }
    }

    @Test
    fun confirmAndSendBatchSurvivesDeactivationDuringSwitchCheck() = runTest {
        withFixture { fixture ->
            val model = fixture.model
            model.activateBatch(mailBatchId, reviewing = true)
            model.activate(listOf(firstMailId, secondMailId))
            runCurrent()

            val firstDraft = fixture.drafts.getValue(firstMailId)
            model.openBatchConfirmation(
                mailBatchId,
                MailDraftModel.Write.Send,
                listOf(firstMailId to firstDraft),
            )
            val switchStarted = CompletableDeferred<Unit>()
            val releaseSwitch = CompletableDeferred<Unit>()
            fixture.beforeSwitches = {
                switchStarted.complete(Unit)
                releaseSwitch.await()
            }

            model.confirmAndSendBatch(mailBatchId)
            runCurrent()
            switchStarted.await()
            assertTrue(model.batchReviews.value[mailBatchId]?.checkingBatchSwitch == true)

            // Simulate configuration change / unmount while switch check is in flight.
            model.deactivateBatch(mailBatchId)
            model.deactivate(listOf(firstMailId, secondMailId))
            runCurrent()
            assertTrue(mailBatchId in model.batches.value)
            assertTrue(firstMailId in model.state.value)

            releaseSwitch.complete(Unit)
            advanceUntilIdle()
            assertEquals(listOf(listOf(firstMailId)), fixture.batchSends)
            assertEquals(1, model.batchActions.value[mailBatchId]?.result?.sent)
            assertEquals(false, model.batchReviews.value[mailBatchId]?.checkingBatchSwitch)
            assertNull(model.batchReviews.value[mailBatchId]?.confirmation)
        }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun TestScope.withFixture(block: suspend (MailDraftModelTest.Fixture) -> Unit) {
    Dispatchers.setMain(StandardTestDispatcher(testScheduler))
    try {
        MailDraftModelTest.Fixture().use { block(it) }
    } finally {
        Dispatchers.resetMain()
    }
}

internal const val firstMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23111"
internal const val secondMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23112"
internal const val mailBatchId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23113"
internal const val unavailableMailId = "aa9b63e4-1b2c-41c3-8b45-3fc523c23114"

internal val mailBounce =
    MailDraftResponseMailDraftBouncesItem(
        recipient = "recipient@example.com",
        reason = MailDraftResponseMailDraftBouncesItemReason.MAILBOX_FULL,
        bouncedAt = "2026-12-10T12:00:00.000Z",
    )

internal fun mailBatch(drafts: Map<String, MailDraft?>) =
    MailDraftBatch(
        "Release campaign",
        drafts.map { (id, draft) ->
            MailDraftBatchDraftsItem(
                id,
                draft?.provider?.let { MailDraftBatchDraftsItemProvider.valueOf(it.name) },
                draft?.status?.let { MailDraftBatchDraftsItemStatus.valueOf(it.name) },
                bounced = true.takeIf { !draft?.bounces.isNullOrEmpty() },
            )
        },
    )

internal fun mailDraft(
    subject: String = "Release review",
    provider: MailDraftProvider = MailDraftProvider.GMAIL,
) =
    MailDraft(
        from = "sender@example.com",
        to = listOf("recipient@example.com"),
        cc = emptyList(),
        bcc = emptyList(),
        subject = subject,
        body = "Review this email before sending.",
        status = MailDraftStatus.DRAFT,
        detailAvailable = true,
        attachments = emptyList(),
        provider = provider,
    )
