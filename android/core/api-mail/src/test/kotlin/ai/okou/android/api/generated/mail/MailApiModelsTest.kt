package ai.okou.android.api.generated.mail

import ai.okou.android.api.generated.CanonicalTrue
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
        val failed =
            json.decodeFromString<MailReviewItem>(
                """{"mailDraftId":"draft-1","draft":null,"failed":true}""",
            )
        assertEquals("draft-1", failed.mailDraftId)
        assertNull(failed.draft)
        assertEquals(CanonicalTrue, failed.failed)

        val review =
            json.decodeFromString<MailReviewItem>(
                """{"mailDraftId":"draft-2","draft":{"provider":"outlook","to":["alice@example.com"],"cc":[],"bcc":[],"subject":"Quarterly update","status":"sent","detailAvailable":true}}""",
            )
        assertEquals("draft-2", review.mailDraftId)
        assertNull(review.failed)
        assertEquals(MailReviewDraftProvider.OUTLOOK, review.draft?.provider)
        assertEquals(MailReviewDraftStatus.SENT, review.draft?.status)
    }
}
