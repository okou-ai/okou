package ai.okou.android.chat

import ai.okou.android.api.*
import ai.okou.android.api.generated.browser.*
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionFieldValue as ApplyValue
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import java.io.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BrowserUserActionFormStateTest {
    @Test
    fun paddedStepAppliesToSliderAndManualEditsAndPreservesRangeConstraints() {
        val step = "1e-00001"
        val number =
            browserInputField("number", FieldKind.NUMBER, InputType.NUMBER) {
                it.copy(min = "0", max = "1", step = step)
            }
        val range =
            browserInputField("range", FieldKind.RANGE, InputType.RANGE) {
                it.copy(min = "0", max = "1", step = step, rangeValue = "0")
            }
        val edit = BrowserFieldEdit.Text("0.3")
        val form =
            BrowserInputForm(
                browserInputResponse(number, range),
                mapOf("number" to edit, "range" to edit),
            )

        assertEquals(
            listOf(
                ApplyValue.Scalar("number", "0.3"),
                ApplyValue.Range("range", "0", "0", "1", step, "0.3"),
            ),
            form.submission().body.values,
        )
        assertEquals("0.3", BrowserRange(range.control).at(0.3f))
    }

    @Test
    fun numberEditsAllowExponentPaddingButRejectExcessiveMagnitudeAndOverflow() {
        val number =
            browserInputField("number", FieldKind.NUMBER, InputType.NUMBER) {
                it.copy(step = "any")
            }
        fun submit(value: String) =
            BrowserInputForm(
                    browserInputResponse(number),
                    mapOf("number" to BrowserFieldEdit.Text(value)),
                )
                .submission()

        for (value in listOf("3e-00001", "3E+00000")) {
            assertEquals(listOf(ApplyValue.Scalar("number", value)), submit(value).body.values)
        }
        assertEquals(setOf("number"), submit("1e-10000").invalid)
        assertEquals(setOf("number"), submit("1e+00309").invalid)
    }

    @Test
    fun browserTemporalFormatsBoundsAndStepsHandleGregorianAndIsoWeekDates() {
        fun constraints(type: InputType) =
            browserInputField("when", FieldKind.DATE_TIME, type).control
        val cases =
            listOf(
                Triple(InputType.DATE, "2028-02-29", "2027-02-29"),
                Triple(InputType.TIME, "23:59:59.125", "24:00"),
                Triple(InputType.DATETIME_LOCAL, "2028-02-29T09:03:04.5", "2028-02-29"),
                Triple(InputType.MONTH, "2028-12", "2028-13"),
                Triple(InputType.WEEK, "2020-W53", "2021-W53"),
            )
        for ((type, valid, invalid) in cases) {
            assertTrue(valid, constraints(type).validBrowserDateTime(valid))
            assertFalse(invalid, constraints(type).validBrowserDateTime(invalid))
        }
        val time = constraints(InputType.TIME).copy(min = "22:00", max = "02:00", step = "900")
        assertTrue(time.validBrowserDateTime("01:15"))
        assertFalse(time.validBrowserDateTime("01:01"))
        assertFalse(time.validBrowserDateTime("15:00"))
        val actualValue =
            constraints(InputType.DATETIME_LOCAL)
                .browserDateTimeWireValue("2028-02-29T09:03:00.000")
        assertEquals("2028-02-29T09:03", actualValue)
        assertEquals("09:03", constraints(InputType.TIME).browserDateTimeWireValue("09:03:00.000"))
        val actual = constraints(InputType.TIME).browserDateTimeWireValue("09:03:04.500")
        assertEquals("09:03:04.5", actual)
        assertTrue(
            constraints(InputType.TIME)
                .copy(min = "09:00", step = "ANY")
                .validBrowserDateTime("09:01:02.5"),
        )
        assertFalse(constraints(InputType.DATE).validBrowserDateTime("999999999-01-01"))
        assertFalse(constraints(InputType.DATE).validBrowserDateTime("275761-01-01"))
        assertFalse(constraints(InputType.WEEK).validBrowserDateTime("999999999-W01"))
    }

    @Test
    fun numberStepsRespectTheMinimumAndAllowUnknownBases() {
        assertNumberEdits(
            min = "-3.5",
            max = "3.5",
            step = "0.5",
            accepted = listOf("2e0"),
            rejected = listOf("1.1", "1e9999"),
        )
        assertNumberEdits(
            min = "-3.5",
            step = "2",
            accepted = listOf("0.5"),
            rejected = listOf("0"),
        )
        assertNumberEdits(min = null, step = "0.1", accepted = listOf("0.31"))
        assertNumberEdits(step = "ANY", accepted = listOf("0.31"))
    }

    @Test
    fun numberSubmissionPreservesValuesWithinChromiumsStepTolerance() {
        assertNumberEdits(
            step = "0.1",
            accepted =
                listOf("0.3", "0.30000000000000004", "0.299999999", "0.300000001", "0.3000000059"),
            rejected = listOf("0.31", "0.300000006", "0.299999994", "-0.000000001", "1.000000001"),
        )
        assertNumberEdits(
            step = "0.001",
            accepted = listOf("0.30000000001"),
            rejected = listOf("0.300000001"),
        )
        // This step gives an exact tolerance of 0.00000001 in Chromium.
        assertNumberEdits(step = "0.16777216", accepted = listOf("0.16777215", "0.16777217"))
    }

    private fun assertNumberEdits(
        step: String,
        min: String? = "0",
        max: String = "1",
        accepted: List<String>,
        rejected: List<String> = emptyList(),
    ) {
        val field =
            browserInputField("amount", FieldKind.NUMBER, InputType.NUMBER) {
                it.copy(min = min, max = max, step = step)
            }
        fun submit(value: String): BrowserFormSubmission {
            val edits = mapOf(field.key to BrowserFieldEdit.Text(value))
            return BrowserInputForm(browserInputResponse(field), edits).submission()
        }

        for (value in accepted) {
            val submission = submit(value)
            assertTrue(value, submission.invalid.isEmpty())
            val expected = ApplyValue.Scalar(field.key, value)
            assertEquals(expected, submission.body.values.single())
        }
        for (value in rejected) {
            assertEquals(value, setOf(field.key), submit(value).invalid)
        }
    }

    @Test
    fun exactByteCopyRejectsBothTruncatedAndExpandedFiles() {
        assertEquals(0L, countBrowserBytes(ByteArrayInputStream(byteArrayOf()), 0))
        assertThrows(BrowserFileRejected::class.java) {
            countBrowserBytes(ByteArrayInputStream(ByteArray(3)), 2)
        }
        assertThrows(BrowserFileRejected::class.java) {
            copyExactBrowserBytes(ByteArrayInputStream(ByteArray(2)), 3) { _, _ -> }
        }
        assertThrows(BrowserFileRejected::class.java) {
            copyExactBrowserBytes(ByteArrayInputStream(ByteArray(3)), 2) { _, _ -> }
        }
        assertThrows(InterruptedIOException::class.java) {
            copyExactBrowserBytes(ByteArrayInputStream(ByteArray(2)), 2, isActive = { false }) {
                _,
                _ ->
            }
        }
    }

    @Test
    fun rejectsDisallowedUploadUrlsAndDuplicateResponseKeys() = runTest {
        BrowserUserActionTestFixture(contextProvider = { error("unused") }).use { api ->
            api.prepareUrl = "http://storage.example.test/upload"
            val picked = PickedBrowserFile("content://browser-fixture/doc", "doc.txt", "", 1L)
            val message = "Expected IncompatibleResponse for non-HTTPS upload URL"
            expectFailure<ApiFailure.IncompatibleResponse>(message) {
                api.service.uploadFiles(browserInputRequest, "file", listOf(picked))
            }
            api.response = browserInputResponse(browserInputField("dup"), browserInputField("dup"))
            expectFailure<ApiFailure.IncompatibleResponse>(
                "Expected IncompatibleResponse for duplicate field keys",
            ) {
                api.service.read(browserInputRequest)
            }
        }
    }
}
