package ai.okou.android.chat

import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionFieldValue.Range
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import org.junit.Assert.assertEquals
import org.junit.Test

class BrowserRangeSubmissionTest {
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
                Range("level", "0", "0", "1", step, expected),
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
                Range("level", "0", "0", "1", step, firstStop),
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
            Range("level", "0", "0", "1", "0.1", "0.7"),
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
                Range("level", "0.25", "0", "1", "any", expected),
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

    @Test
    fun rejectsStopsThatRoundTooFarFromTheStepEvenWhenTheTextRoundTrips() {
        val step = "3.333333333333333e-8"
        val field = rangeField(step, min = "1", max = "1.0000001")
        val range = BrowserRange(field.control)
        for (edit in listOf(range.at(0.3f), range.at(0.67f), "1.00000003333333333333333")) {
            assertEquals(edit, setOf("level"), field.submitRange(edit).invalid)
        }
        assertEquals(
            Range("level", "1", "1", "1.0000001", step, "1.0000001"),
            field.submitRange(range.at(1f)).body.values.single(),
        )
    }

    @Test
    fun fineStepsCheckTheSerializedValueWithinChromiumsStepCountLimit() {
        val field = rangeField("3e-17")
        assertEquals(setOf("level"), field.submitRange("0.17").invalid)
        assertEquals(
            Range("level", "0", "0", "1", "3e-17", "0.5"),
            field.submitRange("0.5").body.values.single(),
        )
        assertEquals(
            Range("level", "0", "0", "1", "1e-16", "0.123456789012346"),
            rangeField("1e-16").submitRange("0.1234567890123456").body.values.single(),
        )
    }

    private fun rangeField(
        step: String,
        min: String = "0",
        max: String = "1",
        observed: String = min,
    ) =
        browserInputField("level", FieldKind.RANGE, InputType.RANGE) {
            it.copy(rangeValue = observed, min = min, max = max, step = step)
        }

    private fun BrowserUserActionField.submitRange(value: String) =
        BrowserInputForm(browserInputResponse(this), mapOf(key to BrowserFieldEdit.Text(value)))
            .submission()
}
