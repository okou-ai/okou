package ai.okou.android.api.generated.mail

import ai.okou.android.api.generated.CanonicalTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MailApiModelsTest {
    private val json = Json {
        ignoreUnknownKeys = true
        explicitNulls = true
        encodeDefaults = false
    }

    @Test
    fun mailReviewItemDecodesSharedCanonicalTrueFailureMarkerAndReviewDraft() {
        val failedPayload = """{"mailDraftId":"draft-1","draft":null,"failed":true}"""
        val failed = json.decodeFromString<MailReviewItem>(failedPayload)
        assertEquals("draft-1", failed.mailDraftId)
        assertNull(failed.draft)
        assertEquals(CanonicalTrue, failed.failed)

        val draftPayload =
            """
            {
              "mailDraftId": "draft-2",
              "draft": {
                "provider": "outlook",
                "to": ["alice@example.com"],
                "cc": [],
                "bcc": [],
                "subject": "Quarterly update",
                "accessStatus": "reconnect",
                "status": "sent",
                "detailAvailable": true,
                "bounces": [
                  {
                    "recipient": "alice@example.com",
                    "reason": "address_not_found",
                    "bouncedAt": "2026-12-19T07:00:00Z"
                  }
                ]
              }
            }
            """
                .trimIndent()
        val review = json.decodeFromString<MailReviewItem>(draftPayload)
        assertEquals("draft-2", review.mailDraftId)
        assertNull(review.failed)
        assertEquals(MailReviewDraftProvider.OUTLOOK, review.draft?.provider)
        assertEquals(MailReviewDraftAccessStatus.RECONNECT, review.draft?.accessStatus)
        assertEquals(MailReviewDraftStatus.SENT, review.draft?.status)
        assertEquals(
            MailReviewDraftBouncesItemReason.ADDRESS_NOT_FOUND,
            review.draft?.bounces?.single()?.reason,
        )
    }

    @Test
    fun mailDraftBatchAndSendDraftsRoundTripWireModels() {
        val batch =
            json.decodeFromString<MailDraftBatch>(
                """
                {
                  "title": "Outreach",
                  "drafts": [
                    {"mailDraftId": "draft-1", "provider": "gmail", "status": "queued", "bounced": false}
                  ]
                }
                """
                    .trimIndent(),
            )
        assertEquals("Outreach", batch.title)
        assertEquals(MailDraftBatchDraftsItemProvider.GMAIL, batch.drafts.single().provider)
        assertEquals(MailDraftBatchDraftsItemStatus.QUEUED, batch.drafts.single().status)

        val requestJson = json.encodeToString(SendMailDraftsRequest(listOf("draft-1", "draft-2")))
        assertEquals("""{"mailDraftIds":["draft-1","draft-2"]}""", requestJson)

        val response =
            json.decodeFromString<SendMailDraftsResponse>(
                """
                {
                  "results": [
                    {"mailDraftId": "draft-1", "outcome": "rate_limited", "mailDraft": null}
                  ]
                }
                """
                    .trimIndent(),
            )
        assertEquals(
            SendMailDraftsResponseResultsItemOutcome.RATE_LIMITED,
            response.results.single().outcome,
        )
    }
}
