package ai.okou.android.api

import ai.okou.android.updates.compareAndroidVersions
import ai.okou.android.updates.isAndroidVersion
import java.net.ConnectException
import java.net.SocketTimeoutException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedWriteTest {
    @Test
    fun definitivelyRejectedWriteMatchesClientAndAuthFailuresOnly() {
        assertTrue(ApiFailure.Unauthenticated().definitivelyRejectedWrite())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).definitivelyRejectedWrite())
        assertTrue(ApiFailure.Http(400, null, null, null).definitivelyRejectedWrite())
        assertTrue(ApiFailure.Http(403, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(408, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(409, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(429, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Http(503, null, null, null).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Network(ConnectException()).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).definitivelyRejectedWrite())
    }

    @Test
    fun writeDidNotExecuteIncludesDefinitiveRejectionsAndRetryableUnexecutedFailures() {
        assertTrue(ApiFailure.Unauthenticated().writeDidNotExecute())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).writeDidNotExecute())
        assertTrue(ApiFailure.Http(400, null, null, null).writeDidNotExecute())
        assertTrue(ApiFailure.Http(403, null, null, null).writeDidNotExecute())
        assertTrue(ApiFailure.Http(429, null, null, null).writeDidNotExecute())
        assertTrue(ApiFailure.Network(ConnectException()).writeDidNotExecute())
        assertFalse(ApiFailure.Http(408, null, null, null).writeDidNotExecute())
        assertFalse(ApiFailure.Http(409, null, null, null).writeDidNotExecute())
        assertFalse(ApiFailure.Http(503, null, null, null).writeDidNotExecute())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).writeDidNotExecute())
    }

    @Test
    fun attemptCoalescedWriteRetriesUnexecutedFailuresAndHonorsRetryAfter() = runTest {
        val times = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val result =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                times += testScheduler.currentTime - started
                when (times.size) {
                    1 -> throw ApiFailure.Http(429, null, null, 2L)
                    2 -> throw ApiFailure.Network(ConnectException("Offline"))
                    else -> "saved"
                }
            }
        assertEquals(CoalescedWriteAttempt.Confirmed("saved"), result)
        assertEquals(listOf(0L, 2_000L, 5_000L), times)
    }

    @Test
    fun attemptCoalescedWritePreemptsRetryBackoffWhenSuperseded() = runTest {
        val target = MutableStateFlow("first")
        var attempts = 0
        val errors = mutableListOf<Exception>()
        val deferred = async {
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { target.value != "first" },
                awaitSuperseded = { target.first { it != "first" } },
                onError = { errors += it },
            ) {
                attempts++
                throw ApiFailure.Http(429, null, null, 10L)
            }
        }
        runCurrent()
        assertEquals(1, attempts)
        assertEquals(1, errors.size)

        advanceTimeBy(250L)
        target.value = "second"
        runCurrent()

        assertEquals(CoalescedWriteAttempt.Superseded, deferred.await())
        assertEquals(1, attempts)
        advanceTimeBy(10_000L)
        runCurrent()
        assertEquals(1, attempts)
    }

    @Test
    fun attemptCoalescedWriteClassifiesRejectedUnresolvedCustomRejectionAndRetirement() = runTest {
        var exhaustedAttempts = 0
        val exhausted =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                exhaustedAttempts++
                throw ApiFailure.Network(ConnectException("Offline"))
            }
        assertTrue(exhausted is CoalescedWriteAttempt.Rejected)
        assertEquals(3, exhaustedAttempts)

        var rateLimitedAttempts = 0
        val rateLimited =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                rateLimitedAttempts++
                throw ApiFailure.Http(429, null, null, null)
            }
        assertTrue(rateLimited is CoalescedWriteAttempt.Rejected)
        assertEquals(3, rateLimitedAttempts)

        var unresolvedAttempts = 0
        val unresolved =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                unresolvedAttempts++
                throw ApiFailure.Network(SocketTimeoutException("Lost"))
            }
        assertTrue(unresolved is CoalescedWriteAttempt.Unresolved)
        assertEquals(1, unresolvedAttempts)

        val customRejected =
            attemptCoalescedWrite(
                canWrite = { true },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
                isDefinitivelyRejected = {
                    it.definitivelyRejectedWrite() ||
                        it is ApiFailure.Http && it.status == 409 && it.code == "CONFLICT"
                },
            ) {
                throw ApiFailure.Http(409, "CONFLICT", null, null)
            }
        assertTrue(customRejected is CoalescedWriteAttempt.Rejected)

        var active = true
        val retiring = async {
            attemptCoalescedWrite(
                canWrite = { active },
                isSuperseded = { false },
                awaitSuperseded = { MutableStateFlow(false).first { it } },
            ) {
                throw ApiFailure.Http(429, null, null, 4L)
            }
        }
        runCurrent()
        active = false
        advanceTimeBy(4_000L)
        runCurrent()
        assertNull(retiring.await())
    }

    @Test
    fun matchesCanonicalPolicyAndPublisherOrdering() {
        val text =
            checkNotNull(javaClass.getResourceAsStream("/android-versions.json"))
                .bufferedReader()
                .use { it.readText() }
        val vectors = Json.parseToJsonElement(text).jsonObject
        for (vector in vectors.getValue("comparisons").jsonArray) {
            val item = vector.jsonObject
            val left = item.getValue("left").jsonPrimitive.content
            val right = item.getValue("right").jsonPrimitive.content
            val order = item.getValue("order").jsonPrimitive.int
            assertEquals("$left / $right", order, compareAndroidVersions(left, right))
            assertEquals("$right / $left", -order, compareAndroidVersions(right, left))
        }
        for (vector in vectors.getValue("invalid").jsonArray) {
            val version = vector.jsonPrimitive.content
            assertFalse(version, isAndroidVersion(version))
            assertNull(compareAndroidVersions(version, "1.2.3"))
            assertNull(compareAndroidVersions("1.2.3", version))
        }
    }

    @Test
    fun parsesUtcIsoAndSqlTimestampsWithOptionalFractionalSeconds() {
        val epochSeconds = 1_775_044_800_000L // 2026-04-01T12:00:00Z
        assertEquals(epochSeconds, parseApiTimestampMillis("2026-04-01T12:00:00Z"))
        assertEquals(epochSeconds, parseApiTimestampMillis("2026-04-01 12:00:00"))
        assertEquals(epochSeconds + 500L, parseApiTimestampMillis("2026-04-01T12:00:00.5Z"))
        assertEquals(epochSeconds + 120L, parseApiTimestampMillis("2026-04-01T12:00:00.12Z"))
        assertEquals(epochSeconds + 123L, parseApiTimestampMillis("2026-04-01T12:00:00.123999Z"))
    }

    @Test
    fun parsesPositiveAndNegativeNumericTimezoneOffsets() {
        val expected = parseApiTimestampMillis("2026-04-01T12:00:00Z")
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T20:00:00+08:00"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T20:00:00+0800"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T07:30:00-04:30"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T07:30:00-0430"))
    }

    @Test
    fun handlesLeapYearsAndRejectsInvalidCalendarOrMalformedValues() {
        val leapDay = parseApiTimestampMillis("2024-02-29T00:00:00Z")
        val nextDay = parseApiTimestampMillis("2024-03-01T00:00:00Z")
        assertEquals(86_400_000L, nextDay - leapDay)

        val invalid =
            listOf(
                "",
                "2026-04-01",
                "2025-02-29T00:00:00Z",
                "2026-04-01X12:00:00Z",
                "2026-04-01T24:00:00Z",
                "2026-04-01T12:00:00.Z",
                "2026-04-01T12:00:00Z+01:00",
                "2026-04-01T12:00:00+25:00",
                "2026-04-01T12:00:00+08",
                "2026-04-01T12:00:00+08-00",
            )
        invalid.forEach { raw ->
            assertThrows(ApiFailure.IncompatibleResponse::class.java) {
                parseApiTimestampMillis(raw)
            }
        }
    }

    @Test
    fun scopeHashDistinguishesPartBoundaries() {
        assertEquals(64, scopeHash(listOf("a", "bc")).length)
        assertNotEquals(scopeHash(listOf("a", "bc")), scopeHash(listOf("ab", "c")))
    }

    @Test
    fun imageVersionIgnoresAwsSignatureQueryParams() {
        val base = "https://cdn.example.test/icons/calendar.svg?v=2".toHttpUrl()
        val first =
            base
                .newBuilder()
                .addQueryParameter("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
                .addQueryParameter("X-Amz-Credential", "cred-1")
                .addQueryParameter("X-Amz-Date", "20261216T000000Z")
                .addQueryParameter("X-Amz-Expires", "300")
                .addQueryParameter("X-Amz-Security-Token", "token-1")
                .addQueryParameter("X-Amz-Signature", "sig-1")
                .addQueryParameter("X-Amz-SignedHeaders", "host")
                .build()
        val renewed =
            base
                .newBuilder()
                .addQueryParameter("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
                .addQueryParameter("X-Amz-Credential", "cred-2")
                .addQueryParameter("X-Amz-Date", "20261216T010000Z")
                .addQueryParameter("X-Amz-Expires", "600")
                .addQueryParameter("X-Amz-Security-Token", "token-2")
                .addQueryParameter("X-Amz-Signature", "sig-2")
                .addQueryParameter("X-Amz-SignedHeaders", "host")
                .build()

        assertEquals(base, first.withoutImageSignature())
        assertEquals(imageVersion("connector", first), imageVersion("connector", renewed))
        assertNotEquals(
            imageVersion("connector", first),
            imageVersion("connector", base.newBuilder().setQueryParameter("v", "3").build()),
        )
        assertNotEquals(imageVersion("connector", first), imageVersion("other", first))
    }

    @Test
    fun withoutImageSignatureLeavesUnsignedUrlsUntouched() {
        val unsigned = "https://cdn.example.test/icons/calendar.svg?X-Amz-Expires=300".toHttpUrl()
        assertEquals(unsigned, unsigned.withoutImageSignature())
    }
}
