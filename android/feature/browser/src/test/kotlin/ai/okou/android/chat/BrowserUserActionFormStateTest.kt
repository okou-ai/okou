package ai.okou.android.chat

import ai.okou.android.api.*
import ai.okou.android.api.generated.browser.*
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import java.io.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BrowserUserActionFormStateTest {
    @Test
    fun sliderSubmitsChromiumValuesForAllFourStopsWithoutChangingObservedConstraints() {
        val step = "0.3333333333333333"
        val field = rangeField(step)
        val range = BrowserRange(field.control)
        val stops =
            listOf(0f to "0", 0.3f to "0.333333333333333", 0.67f to "0.666666666666667", 1f to "1")
        for ((fraction, expected) in stops) {
            val edit = range.at(fraction)
            assertEquals(expected, edit)
            assertEquals(
                BrowserUserActionFieldValue.Range("level", "0", "0", "1", step, expected),
                field.submitRange(edit).body.values.single(),
            )
        }
    }

    @Test
    fun typedRangeAcceptsExactAndSerializedStopsButRejectsNearbyValues() {
        val step = "0.3333333333333333"
        val field = rangeField(step)
        val firstStop = "0.333333333333333"
        for (edit in listOf(step, firstStop)) {
            assertEquals(
                BrowserUserActionFieldValue.Range("level", "0", "0", "1", step, firstStop),
                field.submitRange(edit).body.values.single(),
            )
        }
        assertEquals(setOf("level"), field.submitRange("0.3333333333333334").invalid)
    }

    @Test
    fun ordinaryRangeSnapsDragsButRejectsInvalidText() {
        val tenths = rangeField("0.1")
        val drag = BrowserRange(tenths.control).at(0.67f)
        assertEquals(
            BrowserUserActionFieldValue.Range("level", "0", "0", "1", "0.1", "0.7"),
            tenths.submitRange(drag).body.values.single(),
        )
        for (edit in listOf("0.31", "-0.1", "1.1", "bad")) {
            assertEquals(edit, setOf("level"), tenths.submitRange(edit).invalid)
        }
    }

    @Test
    fun unrestrictedRangeRoundsToSignificantDigitsAndPreservesExplicitConfirmation() {
        val field = rangeField("any", observed = "0.25")
        for ((edit, expected) in
            listOf(
                "0.1234567890123456" to "0.123456789012346",
                "0.1234567890123445" to "0.123456789012345",
                "0.0000001234567890123456" to "1.23456789012346e-7",
                "0.25" to "0.25",
            )) {
            assertEquals(
                BrowserUserActionFieldValue.Range("level", "0.25", "0", "1", "any", expected),
                field.submitRange(edit).body.values.single(),
            )
        }
    }

    @Test
    fun rejectsAnEditThatWouldRoundAboveTheMaximum() {
        val maximum = "0.6666666666666666"
        val field = rangeField("any", max = maximum)
        assertEquals(setOf("level"), field.submitRange(maximum).invalid)
    }

    private fun rangeField(step: String, observed: String = "0", max: String = "1") =
        browserInputField("level", FieldKind.RANGE, InputType.RANGE) {
            it.copy(rangeValue = observed, min = "0", max = max, step = step)
        }

    private fun BrowserUserActionField.submitRange(value: String) =
        BrowserInputForm(browserInputResponse(this), mapOf(key to BrowserFieldEdit.Text(value)))
            .submission()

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
        val number =
            browserInputField("number", FieldKind.NUMBER, InputType.NUMBER)
                .control
                .copy(min = "-3.5", max = "3.5", step = "0.5")
        assertTrue(number.validBrowserNumber("2e0"))
        assertTrue(number.copy(step = "ANY").validBrowserNumber("1.1"))
        assertFalse(number.validBrowserNumber("1.1"))
        assertFalse(number.validBrowserNumber("1e9999"))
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
