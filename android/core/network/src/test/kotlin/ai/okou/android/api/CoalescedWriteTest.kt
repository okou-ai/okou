package ai.okou.android.api

import ai.okou.android.chat.*
import ai.okou.android.updates.*
import java.net.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoalescedWriteTest {
    @Test
    fun definitivelyRejectedWriteMatchesClientAndAuthFailuresOnly() {
        assertTrue(ApiFailure.Unauthenticated().definitivelyRejectedWrite())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).definitivelyRejectedWrite())
        assertTrue(httpError(400).definitivelyRejectedWrite())
        assertTrue(httpError(403).definitivelyRejectedWrite())
        assertFalse(httpError(408).definitivelyRejectedWrite())
        assertFalse(httpError(409).definitivelyRejectedWrite())
        assertFalse(httpError(429).definitivelyRejectedWrite())
        assertFalse(httpError(503).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Network(ConnectException()).definitivelyRejectedWrite())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).definitivelyRejectedWrite())
    }

    @Test
    fun writeDidNotExecuteIncludesDefinitiveRejectionsAndRetryableUnexecutedFailures() {
        assertTrue(ApiFailure.Unauthenticated().writeDidNotExecute())
        assertTrue(ApiFailure.UpdateRequired(RequiredUpdate("0.3.0")).writeDidNotExecute())
        assertTrue(httpError(400).writeDidNotExecute())
        assertTrue(httpError(403).writeDidNotExecute())
        assertTrue(httpError(429).writeDidNotExecute())
        assertTrue(ApiFailure.Network(ConnectException()).writeDidNotExecute())
        assertFalse(httpError(408).writeDidNotExecute())
        assertFalse(httpError(409).writeDidNotExecute())
        assertFalse(httpError(503).writeDidNotExecute())
        assertFalse(ApiFailure.Network(SocketTimeoutException()).writeDidNotExecute())
    }

    @Test
    fun attemptCoalescedWriteRetriesUnexecutedFailuresAndHonorsRetryAfter() = runTest {
        val times = mutableListOf<Long>()
        val started = testScheduler.currentTime
        val result = attemptOnce {
            times += testScheduler.currentTime - started
            when (times.size) {
                1 -> throw httpError(429, retryAfter = 2L)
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
                throw httpError(429, retryAfter = 10L)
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
        val exhausted = attemptOnce {
            exhaustedAttempts++
            throw ApiFailure.Network(ConnectException("Offline"))
        }
        assertTrue(exhausted is CoalescedWriteAttempt.Rejected)
        assertEquals(3, exhaustedAttempts)

        var rateLimitedAttempts = 0
        val rateLimited = attemptOnce {
            rateLimitedAttempts++
            throw httpError(429)
        }
        assertTrue(rateLimited is CoalescedWriteAttempt.Rejected)
        assertEquals(3, rateLimitedAttempts)

        var unresolvedAttempts = 0
        val unresolved = attemptOnce {
            unresolvedAttempts++
            throw ApiFailure.Network(SocketTimeoutException("Lost"))
        }
        assertTrue(unresolved is CoalescedWriteAttempt.Unresolved)
        assertEquals(1, unresolvedAttempts)

        val customRejected =
            attemptOnce(
                isDefinitivelyRejected = {
                    it.definitivelyRejectedWrite() ||
                        it is ApiFailure.Http && it.status == 409 && it.code == "CONFLICT"
                },
            ) {
                throw httpError(409, "CONFLICT")
            }
        assertTrue(customRejected is CoalescedWriteAttempt.Rejected)

        var active = true
        val retiring = async {
            attemptOnce(canWrite = { active }) { throw httpError(429, retryAfter = 4L) }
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
        val midnight = 1_794_528_000_000L // 2026-11-13 UTC
        assertEquals(midnight, parseApiTimestampMillis("2026-11-13T00:00:00-00:00"))
        assertEquals(midnight, parseApiTimestampMillis("2026-11-13T00:00:00+0000"))
        assertEquals(
            midnight + 35_999_999,
            parseApiTimestampMillis("2026-11-13T23:59:59.999+14:00"),
        )
        assertEquals(
            midnight + 43_200_001,
            parseApiTimestampMillis("2026-11-13T00:00:00.001-12:00"),
        )
        assertEquals(midnight + 59_999, parseApiTimestampMillis("2026-11-13T23:59:59.999+23:59"))
        assertEquals(
            midnight + 86_340_001,
            parseApiTimestampMillis("2026-11-13T00:00:00.001-23:59"),
        )
        val expected = parseApiTimestampMillis("2026-04-01T12:00:00Z")
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T20:00:00+08:00"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T20:00:00+0800"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T07:30:00-04:30"))
        assertEquals(expected, parseApiTimestampMillis("2026-04-01T07:30:00-0430"))
    }

    @Test
    fun handlesLeapYearsAndRejectsInvalidCalendarOrMalformedValues() {
        assertEquals(-62_135_596_800_000L, parseApiTimestampMillis("0001-01-01T00:00:00Z"))
        assertEquals(-2_203_891_200_000L, parseApiTimestampMillis("1900-03-01T00:00:00Z"))
        assertEquals(-1_000L, parseApiTimestampMillis("1969-12-31T23:59:59.000Z"))
        assertEquals(-999L, parseApiTimestampMillis("1969-12-31T23:59:59.001Z"))
        assertEquals(-1L, parseApiTimestampMillis("1969-12-31T23:59:59.999Z"))
        assertEquals(0L, parseApiTimestampMillis("1970-01-01T00:00:00Z"))
        assertEquals(951_827_696_789L, parseApiTimestampMillis("2000-02-29T12:34:56.789Z"))
        assertEquals(253_402_300_799_999L, parseApiTimestampMillis("9999-12-31T23:59:59.999Z"))
        val leapDay = parseApiTimestampMillis("2024-02-29T00:00:00Z")
        assertEquals(86_400_000L, parseApiTimestampMillis("2024-03-01T00:00:00Z") - leapDay)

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
                "2026-11-13T00:00:0",
                "0000-01-01T00:00:00Z",
                "2026-00-13T00:00:00Z",
                "2026-13-13T00:00:00Z",
                "2026-11-00T00:00:00Z",
                "2026-04-31T00:00:00Z",
                "1900-02-29T00:00:00Z",
                "2026-11-13t00:00:00Z",
                "2026-11-13T23:60:00Z",
                "2026-11-13T23:59:60Z",
                "2026-11-13T00:00:00.",
                "2026-11-13T00:00:00z",
                "2026-11-13T00:00:00+08:00:00",
                "2026-11-13T00:00:00+24:00",
                "2026-11-13T00:00:00-24:00",
                "2026-11-13T00:00:00+01:60",
                "2026-11-13T00:00:00+08:00Z",
                "2026-11-13T00:00:00.000Z extra",
                "2026-11-13T00:00:00.12aZ",
                "\u0662\u0660\u0662\u0666-11-13T00:00:00Z",
            )
        invalid.forEach { raw ->
            assertThrows(raw, ApiFailure.IncompatibleResponse::class.java) {
                parseApiTimestampMillis(raw)
            }
        }
    }

    @Test
    fun scopeHashPreservesPersistedKeysAndPartBoundaries() {
        assertEquals(
            "04ba152c8f97c7d1ee80f9a6716519940da83306d127deec63743c8299ed875e",
            scopeHash(listOf("café", "", "📁")),
        )
        assertNotEquals(scopeHash(listOf("a", "bc")), scopeHash(listOf("ab", "c")))
    }

    @Test
    fun imageVersionIgnoresAwsSignatureQueryParamsAndLeavesUnsignedUrlsUntouched() {
        val base = "https://cdn.example.test/icons/calendar.svg?v=2".toHttpUrl()
        val first = base.signedUrl("cred-1", "20261216T000000Z", "300", "token-1", "sig-1")
        val renewed = base.signedUrl("cred-2", "20261216T010000Z", "600", "token-2", "sig-2")

        assertEquals(base, first.withoutImageSignature())
        assertEquals(
            "7f8c65928b54463c71f1aa3ccb6064c7cd8a9b417830eeff9cf3b6476bea591c",
            imageVersion("connector", first),
        )
        assertEquals(imageVersion("connector", first), imageVersion("connector", renewed))
        assertNotEquals(
            imageVersion("connector", first),
            imageVersion("connector", base.newBuilder().setQueryParameter("v", "3").build()),
        )
        assertNotEquals(
            imageVersion("connector", first),
            imageVersion("connector", base.newBuilder().encodedPath("/icons/other.svg").build()),
        )
        assertNotEquals(imageVersion("connector", first), imageVersion("other", first))

        val unsigned = "https://cdn.example.test/icons/calendar.svg?X-Amz-Expires=300".toHttpUrl()
        assertEquals(unsigned, unsigned.withoutImageSignature())
    }

    @Test
    fun validatesStrictRfc9562NilAndLowercaseMaxUuids() {
        val valid =
            listOf(
                "11111111-1111-1111-8111-111111111111",
                "11111111-1111-4111-9111-111111111111",
                "ABCDEF01-2345-7789-AbCd-ef0123456789",
                "11111111-1111-8111-b111-111111111111",
                "00000000-0000-0000-0000-000000000000",
                "ffffffff-ffff-ffff-ffff-ffffffffffff",
            )
        for (id in valid) assertTrue(id, isStrictUuid(id))

        val invalid =
            listOf(
                null,
                "",
                "11111111-1111-0111-8111-111111111111",
                "11111111-1111-9111-8111-111111111111",
                "11111111-1111-4111-7111-111111111111",
                "11111111-1111-4111-c111-111111111111",
                "FFFFFFFF-FFFF-FFFF-FFFF-FFFFFFFFFFFF",
                "11111111-1111-4111-8111-11111111111",
                "11111111-1111-4111-8111-1111111111110",
                "11111111-1111-4111-8111-111111111111\n",
                "111111111-111-4111-8111-111111111111",
                "11111111-1111-4111-8111-11111111111g",
            )
        for (id in invalid) assertFalse(id.toString(), isStrictUuid(id))
    }

    private suspend fun <T> attemptOnce(
        canWrite: () -> Boolean = { true },
        isDefinitivelyRejected: (Exception) -> Boolean = Exception::definitivelyRejectedWrite,
        send: suspend () -> T,
    ): CoalescedWriteAttempt<T>? =
        attemptCoalescedWrite(
            canWrite = canWrite,
            isSuperseded = { false },
            awaitSuperseded = { MutableStateFlow(false).first { it } },
            isDefinitivelyRejected = isDefinitivelyRejected,
            send = send,
        )

    private fun HttpUrl.signedUrl(
        cred: String,
        date: String,
        expires: String,
        token: String,
        sig: String,
    ): HttpUrl =
        newBuilder()
            .addQueryParameter("X-Amz-Algorithm", "AWS4-HMAC-SHA256")
            .addQueryParameter("X-Amz-Credential", cred)
            .addQueryParameter("X-Amz-Date", date)
            .addQueryParameter("X-Amz-Expires", expires)
            .addQueryParameter("X-Amz-Security-Token", token)
            .addQueryParameter("X-Amz-Signature", sig)
            .addQueryParameter("X-Amz-SignedHeaders", "host")
            .build()
}
