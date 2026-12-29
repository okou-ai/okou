package ai.okou.android.chat

import ai.okou.android.chat.MailDraftModel.BatchMemberReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchMemberReviewMapTest {
    @Test
    fun emptyAndSingleEntryBehaveAsStandardMap() {
        val empty = BatchMemberReviewMap.empty()
        assertTrue(empty.isEmpty())
        assertEquals(0, empty.size)
        assertNull(empty["missing"])
        assertFalse("missing" in empty)
        assertEquals(emptyMap<String, BatchMemberReview>(), empty)
        assertEquals(emptyMap<String, BatchMemberReview>().hashCode(), empty.hashCode())
        assertFalse(empty.entries.iterator().hasNext())

        val review = review("First")
        val single = empty.put("id-1", review)
        assertEquals(1, single.size)
        assertEquals(review, single["id-1"])
        assertTrue("id-1" in single)
        assertNull(single["id-2"])
        assertEquals(mapOf("id-1" to review), single)
        assertEquals(mapOf("id-1" to review).hashCode(), single.hashCode())
        assertTrue(empty.isEmpty())
    }

    private fun review(subject: String): BatchMemberReview =
        BatchMemberReview(summary = mailDraft(subject).toReviewDraft())
}
