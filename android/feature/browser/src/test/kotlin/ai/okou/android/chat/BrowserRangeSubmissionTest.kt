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

    @Test
    fun matchesBlink18DigitParsingForPlainConstraintsAndStepUnderflow() {
        val step = "0.0000003333333333333333"
        val field = rangeField(step, min = "0", max = "0.000001")
        val range = BrowserRange(field.control)
        for ((fraction, expected) in
            listOf(
                0.3f to "3.33333333333e-7",
                0.67f to "6.66666666666e-7",
                1f to "9.99999999999e-7",
            )) {
            val edit = range.at(fraction)
            assertEquals(expected, edit)
            assertEquals(
                Range("level", "0", "0", "0.000001", step, expected),
                field.submitRange(edit).body.values.single(),
            )
        }
        assertEquals(setOf("level"), field.submitRange("3.33333333333333e-7").invalid)

        val underflowStep = "0.0000000000000000001"
        val fallbackField = rangeField(underflowStep, min = "0", max = "10")
        assertEquals("3", BrowserRange(fallbackField.control).at(0.25f))
        assertEquals(setOf("level"), fallbackField.submitRange("2.5").invalid)
        assertEquals(
            Range("level", "0", "0", "10", underflowStep, "3"),
            fallbackField.submitRange("3").body.values.single(),
        )

        val truncatedMin =
            rangeField("0.5", min = "1.0000000000000000001", max = "2", observed = "2")
        assertEquals(
            Range("level", "2", "1.0000000000000000001", "2", "0.5", "1"),
            truncatedMin
                .submitRange(BrowserRange(truncatedMin.control).at(0f))
                .body
                .values
                .single(),
        )
    }

    @Test
    fun enforcesBlinkReParseForLongPlainFractionsAndTinyExponents() {
        val anySmall = rangeField("any", min = "0.000001234567", max = "0.000002")
        val drag = BrowserRange(anySmall.control).at(0.33333334f)
        assertEquals("0.000001489711338436", drag)
        assertEquals(
            Range("level", "0.000001234567", "0.000001234567", "0.000002", "any", drag),
            anySmall.submitRange(drag).body.values.single(),
        )
        assertEquals(
            Range("level", "0.5", "0", "1", "any", "0"),
            rangeField("any", observed = "0.5").submitRange("1e-1024").body.values.single(),
        )

        val tinyStepped = rangeField("3.333333333333333e-14", min = "0.000001", max = "0.000002")
        assertEquals(setOf("level"), tinyStepped.submitRange("0.00000100000003333333").invalid)
        assertEquals(
            Range(
                "level",
                "0.000001",
                "0.000001",
                "0.000002",
                "3.333333333333333e-14",
                "0.0000010000001",
            ),
            tinyStepped.submitRange("0.0000010000001").body.values.single(),
        )
    }

    @Test
    fun preservesPositiveExponentNotationForScientificRangeBoundsAndSteps() {
        val stepped = rangeField("1e3", min = "1e3", max = "1e4", observed = "1e+3")
        val range = BrowserRange(stepped.control)
        for ((fraction, expected) in listOf(0f to "1e+3", 0.5f to "6e+3", 1f to "1e+4")) {
            val edit = range.at(fraction)
            assertEquals(expected, edit)
            assertEquals(
                Range("level", "1e+3", "1e3", "1e4", "1e3", expected),
                stepped.submitRange(edit).body.values.single(),
            )
        }
        assertEquals(
            Range("level", "1e+3", "1e3", "1e4", "1e3", "2e+3"),
            stepped.submitRange("2000").body.values.single(),
        )

        val anySci = rangeField("any", min = "1e3", max = "1e4", observed = "5000")
        for ((edit, expected) in
            listOf("1000" to "1e+3", "1000.0000000000001" to "1e+3", "6000" to "6000")) {
            assertEquals(
                Range("level", "5000", "1e3", "1e4", "any", expected),
                anySci.submitRange(edit).body.values.single(),
            )
        }
    }

    @Test
    fun absentMinDistinguishesStepBasesAndPreservesExplicitConfirmation() {
        val step = "0.3333333333333333"
        val observed = "0.333333333333333"
        val controlA = rangeField(step, min = null, observed = observed, stepBase = "0")
        val controlB = rangeField(step, min = null, observed = observed, stepBase = observed)

        val rangeA = BrowserRange(controlA.control)
        val stopsA = listOf(0f to "0", 0.3f to observed, 0.67f to "0.666666666666667", 1f to "1")
        for ((fraction, expected) in stopsA) {
            val edit = rangeA.at(fraction)
            assertEquals(expected, edit)
            assertEquals(
                Range("level", observed, null, "1", step, expected),
                controlA.submitRange(edit).body.values.single(),
            )
        }
        assertEquals(setOf("level"), controlA.submitRange("0.666666666666666").invalid)

        val rangeB = BrowserRange(controlB.control)
        val stopsB = listOf(0f to observed, 0.67f to "0.666666666666666", 1f to "1")
        for ((fraction, expected) in stopsB) {
            val edit = rangeB.at(fraction)
            assertEquals(expected, edit)
            assertEquals(
                Range("level", observed, null, "1", step, expected),
                controlB.submitRange(edit).body.values.single(),
            )
        }
        for (rejected in listOf("0", "0.666666666666667")) {
            assertEquals(rejected, setOf("level"), controlB.submitRange(rejected).invalid)
        }
    }

    @Test
    fun absentMinUsesZeroWhenStepBaseMissingAndRespectsOutOfBoundsBases() {
        val step = "0.3333333333333333"
        val noAttr = rangeField(step, min = null, observed = "0.666666666666667")
        val range = BrowserRange(noAttr.control)
        for ((fraction, expected) in
            listOf(
                0f to "0",
                0.3f to "0.333333333333333",
                0.67f to "0.666666666666667",
                1f to "1",
            )) {
            val edit = range.at(fraction)
            assertEquals(expected, edit)
            assertEquals(
                Range("level", "0.666666666666667", null, "1", step, expected),
                noAttr.submitRange(edit).body.values.single(),
            )
        }
        assertEquals(setOf("level"), noAttr.submitRange("0.666666666666666").invalid)

        for (stepBase in listOf("-2", "100")) {
            val shifted =
                rangeField("3", min = null, max = "10", observed = "4", stepBase = stepBase)
            val shiftedRange = BrowserRange(shifted.control)
            assertEquals("1", shiftedRange.at(0f))
            assertEquals("10", shiftedRange.at(1f))
            assertEquals(
                Range("level", "4", null, "10", "3", "7"),
                shifted.submitRange("7").body.values.single(),
            )
            assertEquals(setOf("level"), shifted.submitRange("0").invalid)
            assertEquals(setOf("level"), shifted.submitRange("3").invalid)
        }
    }

    @Test
    fun explicitMinOverridesStepBaseAndReconcileResetsEditsOnStepBaseChange() {
        val step = "0.3333333333333333"
        val observed = "0.333333333333333"
        val explicitMin = rangeField(step, min = "0", observed = observed, stepBase = observed)
        val range = BrowserRange(explicitMin.control)
        assertEquals("0", range.at(0f))
        assertEquals("0.666666666666667", range.at(0.67f))
        assertEquals(
            Range("level", observed, "0", "1", step, "0"),
            explicitMin.submitRange("0").body.values.single(),
        )
        assertEquals(setOf("level"), explicitMin.submitRange("0.666666666666666").invalid)

        val controlA = rangeField(step, min = null, observed = observed, stepBase = "0")
        val controlB = rangeField(step, min = null, observed = observed, stepBase = observed)
        val edited =
            BrowserInputForm(
                browserInputResponse(controlA),
                mapOf("level" to BrowserFieldEdit.Text("0")),
            )
        val unchanged = edited.reconcile(browserInputResponse(controlA))
        assertEquals(edited.edits, unchanged.edits)
        assertEquals(false, unchanged.resetFields)

        val mutated = edited.reconcile(browserInputResponse(controlB))
        assertEquals(emptyMap<String, BrowserFieldEdit>(), mutated.edits)
        assertEquals(true, mutated.resetFields)
    }

    private fun rangeField(
        step: String,
        min: String? = "0",
        max: String = "1",
        observed: String = min ?: "0",
        stepBase: String? = null,
    ) =
        browserInputField("level", FieldKind.RANGE, InputType.RANGE) {
            it.copy(
                rangeValue = observed,
                rangeStepBase = stepBase,
                min = min,
                max = max,
                step = step,
            )
        }

    private fun BrowserUserActionField.submitRange(value: String) =
        BrowserInputForm(browserInputResponse(this), mapOf(key to BrowserFieldEdit.Text(value)))
            .submission()
}
