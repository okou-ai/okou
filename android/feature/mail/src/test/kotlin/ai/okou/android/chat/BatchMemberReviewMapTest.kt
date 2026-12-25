package ai.okou.android.chat

import ai.okou.android.chat.MailDraftModel.BatchMemberReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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

    @Test
    fun putsPreservePriorSnapshotsAndSkipAllocatingIdenticalUpdates() {
        var map = BatchMemberReviewMap.empty()
        val firstReview = review("Subject 0")
        map = map.put("draft-0", firstReview)
        val snapshotAfterFirst = map

        assertSame(snapshotAfterFirst, snapshotAfterFirst.put("draft-0", firstReview))

        for (i in 1 until 128) {
            map = map.put("draft-$i", review("Subject $i"))
        }
        assertEquals(1, snapshotAfterFirst.size)
        assertEquals(firstReview, snapshotAfterFirst["draft-0"])
        assertNull(snapshotAfterFirst["draft-1"])

        val updated = map.put("draft-0", review("Updated subject"))
        assertNotSame(map, updated)
        assertEquals(128, updated.size)
        assertEquals("Subject 0", map["draft-0"]?.summary?.subject)
        assertEquals("Updated subject", updated["draft-0"]?.summary?.subject)
        assertNotEquals(map, updated)
        assertSame(updated, updated.put("draft-0", review("Updated subject")))
    }

    @Test
    fun outOfOrderInsertionMatchesReferenceMapAndStructuralEquality() {
        val ids = (0 until 500).map { i -> "00000000-0000-4000-8000-%012d".format(i) }
        val expected = LinkedHashMap<String, BatchMemberReview>(ids.size)
        var forward = BatchMemberReviewMap.empty()
        for ((index, id) in ids.withIndex()) {
            val item = review("Draft $index")
            expected[id] = item
            forward = forward.put(id, item)
        }

        var reversed = BatchMemberReviewMap.empty()
        for (index in ids.indices.reversed()) {
            val id = ids[index]
            reversed = reversed.put(id, expected.getValue(id))
        }

        val strideOrder = ids.indices.sortedBy { (it * 37) % ids.size }
        var shuffled = BatchMemberReviewMap.empty()
        for (index in strideOrder) {
            val id = ids[index]
            shuffled = shuffled.put(id, expected.getValue(id))
        }

        assertEquals(500, forward.size)
        assertEquals(expected, forward)
        assertEquals(expected.hashCode(), forward.hashCode())
        assertEquals(forward, reversed)
        assertEquals(forward, shuffled)
        assertEquals(reversed, shuffled)

        val iterated = LinkedHashMap<String, BatchMemberReview>(forward.size)
        for ((k, v) in forward) {
            iterated[k] = v
            assertTrue(k in forward)
            assertEquals(v, forward[k])
        }
        assertEquals(expected, iterated)

        val mutated = forward.put(ids[250], review("Changed 250"))
        assertNotEquals(forward, mutated)
        assertNotEquals(mutated, reversed)
        assertEquals("Draft 250", forward[ids[250]]?.summary?.subject)
        assertEquals("Changed 250", mutated[ids[250]]?.summary?.subject)
    }

    @Test
    fun hashCollisionsStoreUpdateAndCompareOrderIndependently() {
        // All four keys share the exact same 32-bit String.hashCode() (2031744).
        val colliding = listOf("AaAa", "AaBB", "BBAa", "BBBB")
        assertEquals(1, colliding.map(String::hashCode).distinct().size)

        var forward = BatchMemberReviewMap.empty()
        for (key in colliding) {
            forward = forward.put(key, review("Value $key"))
        }
        var reversed = BatchMemberReviewMap.empty()
        for (key in colliding.reversed()) {
            reversed = reversed.put(key, review("Value $key"))
        }

        assertEquals(colliding.size, forward.size)
        assertEquals(forward, reversed)
        assertEquals(forward.hashCode(), reversed.hashCode())
        for (key in colliding) {
            assertEquals("Value $key", forward[key]?.summary?.subject)
            assertTrue(key in forward)
        }
        assertNull(forward["AaAaAa"])

        // No-op update to a colliding key returns the exact same map instance.
        assertSame(forward, forward.put("BBAa", review("Value BBAa")))

        // Updating one colliding key leaves siblings untouched and breaks equality.
        val updated = forward.put("AaBB", review("Updated AaBB"))
        assertNotEquals(forward, updated)
        assertEquals("Updated AaBB", updated["AaBB"]?.summary?.subject)
        assertEquals("Value AaAa", updated["AaAa"]?.summary?.subject)
        assertEquals(
            mapOf(
                "AaAa" to review("Value AaAa"),
                "AaBB" to review("Updated AaBB"),
                "BBAa" to review("Value BBAa"),
                "BBBB" to review("Value BBBB"),
            ),
            updated.entries.associate { it.key to it.value },
        )
    }

    @Test
    fun deepSharedPrefixHashesSplitCleanlyAcrossLevels() {
        // Construct keys whose hashes agree on all lower 28 bits (7 trie levels) and differ only
        // in the top nibble (including a negative signed hashCode exercising unsigned `ushr`),
        // alongside a full 32-bit colliding pair at maximum depth.
        val lowZeroA = "AaAa"
        val lowZeroB = "AaBB"
        val sameLow28Positive = "22f70bda"
        val sameLow28Negative = "37f05f89"
        val low28Mask = 0x0FFFFFFF
        assertEquals(lowZeroA.hashCode(), lowZeroB.hashCode())
        assertEquals(lowZeroA.hashCode() and low28Mask, sameLow28Positive.hashCode() and low28Mask)
        assertEquals(lowZeroA.hashCode() and low28Mask, sameLow28Negative.hashCode() and low28Mask)
        assertNotEquals(lowZeroA.hashCode(), sameLow28Positive.hashCode())
        assertTrue(sameLow28Negative.hashCode() < 0)

        val keys =
            listOf(
                lowZeroA,
                lowZeroB,
                sameLow28Positive,
                sameLow28Negative,
                "k-0",
                "k-1",
                "k-2",
                "k-3",
                "k-4",
                "k-5",
            )
        var map = BatchMemberReviewMap.empty()
        val expected = LinkedHashMap<String, BatchMemberReview>()
        for (key in keys) {
            val item = review("Sub $key")
            map = map.put(key, item)
            expected[key] = item
        }
        var reversed = BatchMemberReviewMap.empty()
        for (key in keys.reversed()) {
            reversed = reversed.put(key, expected.getValue(key))
        }
        assertEquals(expected, map)
        assertEquals(map, reversed)
        assertEquals(expected.entries.size, map.entries.size)
        assertEquals(expected, map.entries.associate { it.key to it.value })
        for ((k, v) in expected) {
            assertEquals(v, map[k])
            assertTrue(map.entries.contains(java.util.AbstractMap.SimpleImmutableEntry(k, v)))
        }
        assertFalse(
            map.entries.contains(
                java.util.AbstractMap.SimpleImmutableEntry(lowZeroA, review("Different")),
            ),
        )
    }

    private fun review(subject: String): BatchMemberReview =
        BatchMemberReview(summary = mailDraft(subject).toReviewDraft())
}
