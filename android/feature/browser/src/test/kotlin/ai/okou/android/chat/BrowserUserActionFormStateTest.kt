package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.expectFailure
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequest
import ai.okou.android.api.generated.browser.BrowserUserActionResponse
import ai.okou.android.chat.BrowserUserActionColorMode as ColorMode
import ai.okou.android.chat.BrowserUserActionFieldKind as FieldKind
import ai.okou.android.chat.BrowserUserActionFieldValue as ApplyValue
import ai.okou.android.chat.BrowserUserActionFileInfo as FileInfo
import ai.okou.android.chat.BrowserUserActionFileOperation as FileOperation
import ai.okou.android.chat.BrowserUserActionInputType as InputType
import ai.okou.android.chat.BrowserUserActionOption as SelectOption
import ai.okou.android.chat.BrowserUserActionRadioOption as RadioOption
import java.io.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class BrowserUserActionFormStateTest {
    private val fingerprint = "a".repeat(64)

    @Test
    fun scalarKindsShareTheWireShapeAndKeepExplicitOptionalClears() {
        val action =
            browserInputResponse(
                browserInputField("text"),
                browserInputField("name", FieldKind.USERNAME),
                browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD),
                browserInputField("code", FieldKind.ONE_TIME_CODE),
                browserInputField("number", FieldKind.NUMBER, InputType.NUMBER, required = false),
                browserInputField("date", FieldKind.DATE_TIME, InputType.DATE, required = false),
                browserInputField("optional", required = false),
            )
        val edits =
            mapOf(
                    "text" to "note",
                    "name" to "user",
                    "password" to "fixture password",
                    "code" to "1A2",
                    "number" to "",
                    "date" to "",
                    "optional" to "",
                )
                .mapValues { BrowserFieldEdit.Text(it.value) }
        val form = BrowserInputForm(action, edits)
        val result = form.submission()
        assertTrue(action.hasSensitiveFields)
        assertTrue(result.invalid.isEmpty())
        assertEquals(
            edits.filterKeys { it != "optional" }.map { ApplyValue.Scalar(it.key, it.value.value) },
            result.body.values,
        )
        assertFalse(form.toString().contains("fixture password"))
        assertFalse(result.toString().contains("fixture password"))
        assertEquals(
            action,
            Json.decodeFromString<BrowserUserActionResponse>(action.toWireJson()).toDomain(),
        )
        val wireBody = result.body.toWire()
        assertEquals(
            wireBody,
            Json.decodeFromString<BrowserUserActionApplyRequest>(Json.encodeToString(wireBody)),
        )
    }

    @Test
    fun numberSubmissionAddsALeadingZeroWithoutChangingTheEditOrItsConstraints() {
        val number =
            browserInputField("number", FieldKind.NUMBER, InputType.NUMBER) {
                it.copy(min = "-10", max = "10", step = "0.5")
            }
        val action = browserInputResponse(number)
        for ((edit, wire) in
            mapOf(".5" to "0.5", "-.5" to "-0.5", ".5e1" to "0.5e1", "2e0" to "2e0")) {
            val form = BrowserInputForm(action, mapOf("number" to BrowserFieldEdit.Text(edit)))
            val result = form.submission()
            assertTrue(result.invalid.isEmpty())
            assertEquals(listOf(ApplyValue.Scalar("number", wire)), result.body.values)
        }
        for (edit in listOf(".25", ".5e2", "." + "0".repeat(BrowserInputLengthLimit - 1))) {
            val form = BrowserInputForm(action, mapOf("number" to BrowserFieldEdit.Text(edit)))
            assertEquals(setOf("number"), form.submission().invalid)
            assertTrue(form.submission().body.values.isEmpty())
        }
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
        assertEquals(
            "2028-02-29T09:03",
            constraints(InputType.DATETIME_LOCAL)
                .browserDateTimeWireValue("2028-02-29T09:03:00.000"),
        )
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
    fun browserTemporalSubmissionMatchesChromiumUpperBoundsForCandidatesAndBounds() {
        fun submit(
            type: InputType,
            value: String,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ): BrowserFormSubmission {
            val field =
                browserInputField("when", FieldKind.DATE_TIME, type) {
                    it.copy(min = min, max = max, step = step)
                }
            val action = browserInputResponse(field)
            val form = BrowserInputForm(action, mapOf("when" to BrowserFieldEdit.Text(value)))
            return form.submission()
        }

        fun assertAccepted(
            type: InputType,
            value: String,
            wire: String = value,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ) {
            val result = submit(type, value, min = min, max = max, step = step)
            assertTrue(result.invalid.isEmpty())
            assertEquals(listOf(ApplyValue.Scalar("when", wire)), result.body.values)
        }

        fun assertRejected(
            type: InputType,
            value: String,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ) {
            val result = submit(type, value, min = min, max = max, step = step)
            assertEquals(setOf("when"), result.invalid)
            assertTrue(result.body.values.isEmpty())
        }

        assertAccepted(InputType.DATE, "275760-09-13")
        assertAccepted(InputType.DATETIME_LOCAL, "275760-09-13T00:00")
        assertAccepted(
            InputType.DATETIME_LOCAL,
            "275760-09-13T00:00:00.000",
            wire = "275760-09-13T00:00",
        )
        assertAccepted(InputType.MONTH, "275760-09")
        assertAccepted(InputType.WEEK, "275760-W37")

        val rejectedCandidates =
            listOf(
                InputType.DATE to "275760-09-14",
                InputType.DATE to "275761-01-01",
                InputType.DATETIME_LOCAL to "275760-09-13T00:00:00.001",
                InputType.DATETIME_LOCAL to "275760-09-13T00:01",
                InputType.DATETIME_LOCAL to "275761-01-01T00:00",
                InputType.MONTH to "275760-10",
                InputType.MONTH to "275761-01",
                InputType.WEEK to "275760-W38",
                InputType.WEEK to "275761-W01",
            )
        for ((type, value) in rejectedCandidates) {
            assertRejected(type, value)
        }

        fun checkCeilingBounds(
            type: InputType,
            ordinary: String,
            belowCeiling: String,
            atCeiling: String,
            aboveCeiling: String,
            nextYear: String,
        ) {
            assertRejected(type, ordinary, min = atCeiling, step = "any")
            assertAccepted(type, ordinary, min = aboveCeiling, step = "any")
            assertAccepted(type, ordinary, min = nextYear, step = "any")
            assertRejected(type, atCeiling, max = belowCeiling, step = "any")
            assertAccepted(type, atCeiling, max = atCeiling, step = "any")
            assertAccepted(type, atCeiling, max = aboveCeiling, step = "any")
        }

        checkCeilingBounds(
            type = InputType.DATE,
            ordinary = "2026-01-01",
            belowCeiling = "275760-09-12",
            atCeiling = "275760-09-13",
            aboveCeiling = "275760-09-14",
            nextYear = "275761-01-01",
        )
        checkCeilingBounds(
            type = InputType.DATETIME_LOCAL,
            ordinary = "2026-01-01T00:00",
            belowCeiling = "275760-09-12T23:59:59.999",
            atCeiling = "275760-09-13T00:00",
            aboveCeiling = "275760-09-13T00:01",
            nextYear = "275761-01-01T00:00",
        )
        assertRejected(
            InputType.DATETIME_LOCAL,
            "2026-01-01T00:00",
            min = "275760-09-13T00:00:00.000",
            step = "any",
        )
        assertAccepted(
            InputType.DATETIME_LOCAL,
            "2026-01-01T00:00",
            min = "275760-09-13T00:00:00.001",
            step = "any",
        )
        checkCeilingBounds(
            type = InputType.MONTH,
            ordinary = "2026-01",
            belowCeiling = "275760-08",
            atCeiling = "275760-09",
            aboveCeiling = "275760-10",
            nextYear = "275761-01",
        )
        checkCeilingBounds(
            type = InputType.WEEK,
            ordinary = "2026-W01",
            belowCeiling = "275760-W36",
            atCeiling = "275760-W37",
            aboveCeiling = "275760-W38",
            nextYear = "275761-W01",
        )
        assertAccepted(
            InputType.DATE,
            "2026-01-01",
            min = "275760-09-14",
            max = "2026-12-31",
            step = "any",
        )
        assertRejected(
            InputType.DATE,
            "2027-01-01",
            min = "275760-09-14",
            max = "2026-12-31",
            step = "any",
        )
    }

    @Test
    fun temporalFormSubmissionAlignsFractionalStepsWithChromium() {
        fun submit(
            type: InputType,
            candidate: String,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ): BrowserFormSubmission {
            val field =
                browserInputField("when", FieldKind.DATE_TIME, type) {
                    it.copy(min = min, max = max, step = step)
                }
            return BrowserInputForm(
                    browserInputResponse(field),
                    mapOf("when" to BrowserFieldEdit.Text(candidate)),
                )
                .submission()
        }

        fun assertValid(
            type: InputType,
            candidate: String,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ) {
            val result = submit(type, candidate, min, max, step)
            val label = "$type min=$min max=$max step=$step val=$candidate"
            assertTrue(label, result.invalid.isEmpty())
            val expected = listOf(ApplyValue.Scalar("when", candidate))
            assertEquals(label, expected, result.body.values)
        }

        fun assertInvalid(
            type: InputType,
            candidate: String,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ) {
            val result = submit(type, candidate, min, max, step)
            val label = "$type min=$min max=$max step=$step val=$candidate"
            assertEquals(label, setOf("when"), result.invalid)
            assertTrue(label, result.body.values.isEmpty())
        }

        // Issue #59598 reproduction cases: false rejections and false acceptances.
        assertValid(InputType.DATE, "2026-01-03", min = "2026-01-01", step = "1.5")
        assertInvalid(InputType.DATE, "2026-01-02", min = "2026-01-01", step = "1.5")
        assertInvalid(InputType.DATE, "2026-01-04", min = "2026-01-01", step = "1.5")

        assertValid(InputType.MONTH, "2026-03", min = "2026-01", step = "1.5")
        assertInvalid(InputType.MONTH, "2026-02", min = "2026-01", step = "1.5")
        assertInvalid(InputType.MONTH, "2026-04", min = "2026-01", step = "1.5")

        assertValid(InputType.WEEK, "2026-W03", min = "2026-W01", step = "1.5")
        assertInvalid(InputType.WEEK, "2026-W02", min = "2026-W01", step = "1.5")
        assertInvalid(InputType.WEEK, "2026-W04", min = "2026-W01", step = "1.5")

        assertValid(InputType.TIME, "09:00:01", min = "09:00", step = "1.0001")
        assertInvalid(InputType.TIME, "09:00:01.001", min = "09:00", step = "1.0001")

        assertValid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:01",
            min = "2026-03-01T10:00",
            step = "1.0001",
        )
        assertInvalid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:01.001",
            min = "2026-03-01T10:00",
            step = "1.0001",
        )

        // HALF_UP rounding ties and decimal precision.
        assertValid(InputType.DATE, "2026-01-04", min = "2026-01-01", step = "2.5")
        assertInvalid(InputType.DATE, "2026-01-03", min = "2026-01-01", step = "2.5")
        assertValid(InputType.DATE, "2026-01-03", min = "2026-01-01", step = "2.4999999999999999")
        assertInvalid(InputType.DATE, "2026-01-04", min = "2026-01-01", step = "2.4999999999999999")
        assertValid(InputType.TIME, "09:00:01.001", min = "09:00", step = "1.0005")
        assertInvalid(InputType.TIME, "09:00:01", min = "09:00", step = "1.0005")
        assertValid(InputType.TIME, "09:00:00.123", min = "09:00", step = "0.1225")
        assertInvalid(InputType.TIME, "09:00:00.122", min = "09:00", step = "0.1225")
        assertValid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:01.001",
            min = "2026-03-01T10:00",
            step = "1.0005",
        )
        assertInvalid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:01",
            min = "2026-03-01T10:00",
            step = "1.0005",
        )

        // Sub-unit positive steps clamp to 1 unit (not default step); weeks round in whole weeks.
        assertValid(InputType.DATE, "2026-01-02", min = "2026-01-01", step = "0.4")
        assertValid(InputType.MONTH, "2026-02", min = "2026-01", step = "0.4")
        assertValid(InputType.WEEK, "2026-W02", min = "2026-W01", step = "0.4")
        assertValid(InputType.WEEK, "2026-W02", min = "2026-W01", step = "1.1428571428571428")
        assertValid(InputType.TIME, "09:00:00.001", min = "09:00", step = "0.0004")
        assertValid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:00.001",
            min = "2026-03-01T10:00",
            step = "0.0004",
        )

        // Preserved integer steps, millisecond fractions, any, overnight ranges, and unknown base.
        assertValid(InputType.DATE, "2026-01-03", min = "2026-01-01", step = "2")
        assertInvalid(InputType.DATE, "2026-01-04", min = "2026-01-01", step = "2")
        assertValid(InputType.TIME, "09:00:00.25", min = "09:00", step = "0.25")
        assertInvalid(InputType.TIME, "09:00:00.1", min = "09:00", step = "0.25")
        assertValid(InputType.TIME, "09:00:00.001", min = "09:00", step = "0.001")
        assertValid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:01.5",
            min = "2026-03-01T10:00",
            step = "1.5",
        )
        assertInvalid(
            InputType.DATETIME_LOCAL,
            "2026-03-01T10:00:01",
            min = "2026-03-01T10:00",
            step = "1.5",
        )
        assertValid(InputType.DATE, "2026-01-04", min = "2026-01-01", step = "any")
        assertValid(InputType.TIME, "01:15", min = "22:00", max = "02:00", step = "900.0004")
        assertInvalid(InputType.TIME, "01:01", min = "22:00", max = "02:00", step = "900.0004")
        assertValid(InputType.TIME, "22:15:00.001", min = "22:00", max = "02:00", step = "900.0005")
        assertInvalid(InputType.TIME, "01:15", min = "22:00", max = "02:00", step = "900.0005")
        assertValid(InputType.DATE, "2026-01-04", step = "1.5")
        assertValid(InputType.TIME, "09:00:01.001", step = "1.0001")
        assertValid(InputType.TIME, "09:00:00.001", min = "09:00", step = "1e-400")
        assertValid(InputType.DATE, "2026-01-01", min = "2026-01-01", step = "1e308")
        assertInvalid(InputType.DATE, "2026-01-02", min = "2026-01-01", step = "1e308")
        assertValid(InputType.TIME, "09:00", min = "09:00", step = "1e308")
        assertInvalid(InputType.TIME, "09:00:01", min = "09:00", step = "1e308")
    }

    @Test
    fun datetimeLocalSubmissionEnforcesTAndSpaceBoundsAndNormalizesWireValues() {
        fun submit(
            value: String,
            min: String? = null,
            max: String? = null,
            step: String? = null,
        ): BrowserFormSubmission {
            val field =
                browserInputField("when", FieldKind.DATE_TIME, InputType.DATETIME_LOCAL) {
                    it.copy(min = min, max = max, step = step)
                }
            val edit = BrowserFieldEdit.Text(value)
            val form = BrowserInputForm(browserInputResponse(field), mapOf("when" to edit))
            val result = form.submission()
            assertEquals(edit, form.edits["when"])
            return result
        }

        for (separator in listOf("T", " ")) {
            val min = "2026-03-01${separator}10:00"
            val max = "2026-03-01${separator}18:00"
            val rejected =
                listOf(
                    "2026-03-01T09:30",
                    "2026-03-01 09:30",
                    "2026-03-01T10:07",
                    "2026-03-01 10:07",
                )
            for (candidate in rejected) {
                val result = submit(value = candidate, min = min, step = "900")
                assertEquals(candidate, setOf("when"), result.invalid)
                assertTrue(candidate, result.body.values.isEmpty())
            }

            val accepted =
                mapOf(
                    "2026-03-01T10:00" to "2026-03-01T10:00",
                    "2026-03-01T10:15" to "2026-03-01T10:15",
                    "2026-03-01T10:15:00.000" to "2026-03-01T10:15",
                    "2026-03-01 10:15" to "2026-03-01T10:15",
                    "2026-03-01 10:15:00.000" to "2026-03-01T10:15",
                )
            for ((candidate, wire) in accepted) {
                val result = submit(value = candidate, min = min, step = "900")
                assertTrue(candidate, result.invalid.isEmpty())
                assertEquals(listOf(ApplyValue.Scalar("when", wire)), result.body.values)
            }

            val aboveMax = submit(value = "2026-03-01T18:01", max = max, step = "any")
            assertEquals(setOf("when"), aboveMax.invalid)
            assertTrue(aboveMax.body.values.isEmpty())

            for (candidate in listOf("2026-03-01T18:00", "2026-03-01 18:00")) {
                val atMax = submit(value = candidate, max = max, step = "any")
                assertTrue(candidate, atMax.invalid.isEmpty())
                assertEquals(
                    listOf(ApplyValue.Scalar("when", "2026-03-01T18:00")),
                    atMax.body.values,
                )
            }

            val withSubSeconds =
                submit(value = "2026-03-01 10:15:04.500", min = min, max = max, step = "any")
            assertTrue(withSubSeconds.invalid.isEmpty())
            assertEquals(
                listOf(ApplyValue.Scalar("when", "2026-03-01T10:15:04.5")),
                withSubSeconds.body.values,
            )

            val aboveCombinedMax =
                submit(value = "2026-03-01T18:15", min = min, max = max, step = "900")
            assertEquals(setOf("when"), aboveCombinedMax.invalid)
            assertTrue(aboveCombinedMax.body.values.isEmpty())
        }

        val malformed =
            listOf(
                "2026-03-01  10:00",
                "2026-03-01t10:00",
                "2026-03-01\t10:00",
                "2026-03-01T 10:00",
                "2026-03-01 T10:00",
                " 2026-03-01 10:00",
                "2026-03-01 10:00 ",
                "2026-02-30 10:00",
                "2026-03-01 25:00",
            )
        for (bad in malformed) {
            val ignoredMin = submit(value = "2026-03-01T09:07", min = bad, step = "900")
            assertTrue(bad, ignoredMin.invalid.isEmpty())
            assertEquals(
                listOf(ApplyValue.Scalar("when", "2026-03-01T09:07")),
                ignoredMin.body.values,
            )

            val ignoredMax = submit(value = "2026-03-01T18:01", max = bad, step = "any")
            assertTrue(bad, ignoredMax.invalid.isEmpty())
            assertEquals(
                listOf(ApplyValue.Scalar("when", "2026-03-01T18:01")),
                ignoredMax.body.values,
            )

            val rejectedCandidate = submit(value = bad)
            assertEquals(bad, setOf("when"), rejectedCandidate.invalid)
            assertTrue(bad, rejectedCandidate.body.values.isEmpty())
        }
    }

    @Test
    fun nativeChoicesUseEveryObservedValueAndResetDriftedEditors() {
        val fields =
            arrayOf(
                browserInputField("level", FieldKind.RANGE, InputType.RANGE) {
                    it.copy(rangeValue = "6", min = "0", max = "10", step = "2")
                },
                browserInputField("paint", FieldKind.COLOR, InputType.COLOR) {
                    it.copy(colorValue = "#220000", colorMode = ColorMode.OPAQUE_SRGB)
                },
                browserInputField("category", FieldKind.SELECT, InputType.SELECT_ONE) {
                    it.copy(
                        optionSetFingerprint = fingerprint,
                        multiple = false,
                        options =
                            listOf(
                                SelectOption(0L, "Pick one", false, true, true),
                                SelectOption(1L, "First", false, false, false),
                                SelectOption(2L, "Blocked", true, false, false),
                            ),
                    )
                },
                browserInputField("confirm", FieldKind.CHECKBOX, InputType.CHECKBOX) {
                    it.copy(checked = false)
                },
                browserInputField("destination", FieldKind.RADIO, InputType.RADIO) {
                    it.copy(
                        radioGroupFingerprint = fingerprint,
                        radioOptions =
                            listOf(
                                RadioOption(0L, "North", false, true),
                                RadioOption(1L, "South", false, false),
                            ),
                    )
                },
            )
        val action = browserInputResponse(fields = fields)
        val edits =
            mapOf(
                "level" to BrowserFieldEdit.Text("8"),
                "paint" to BrowserFieldEdit.Text("#ffffff"),
                "category" to BrowserFieldEdit.Select(setOf(1L)),
                "confirm" to BrowserFieldEdit.Check(true),
                "destination" to BrowserFieldEdit.Radio(1L),
            )
        val expected = setOf("level", "paint", "category", "confirm")
        assertEquals(expected, BrowserInputForm(action).submission().invalid)
        val form = BrowserInputForm(action, edits)
        val result = form.submission()
        assertTrue(result.invalid.isEmpty())
        assertEquals(
            listOf(
                ApplyValue.Range("level", "6", "0", "10", "2", "8"),
                ApplyValue.Color("paint", "#220000", "#ffffff"),
                ApplyValue.Select("category", listOf(1L), fingerprint),
                ApplyValue.Checkbox("confirm", true, false),
                ApplyValue.Radio("destination", 1L, 0L, fingerprint),
            ),
            result.body.values,
        )
        val wireBody = result.body.toWire()
        assertEquals(
            wireBody,
            Json.decodeFromString<BrowserUserActionApplyRequest>(Json.encodeToString(wireBody)),
        )
        val changed = fields.map { field ->
            when (field.key) {
                "level" -> field.copy(control = field.control.copy(rangeValue = "4"))
                "category" ->
                    field.copy(control = field.control.copy(optionSetFingerprint = "b".repeat(64)))
                "confirm" -> field.copy(control = field.control.copy(checked = true))
                "destination" ->
                    field.copy(
                        control =
                            field.control.copy(
                                radioOptions =
                                    field.control.radioOptions!!.map {
                                        it.copy(selected = it.index == 1L)
                                    },
                            ),
                    )
                else -> field
            }
        }
        val refreshed = form.reconcile(action.copy(fields = changed))
        assertTrue(refreshed.resetFields)
        assertEquals(setOf("paint"), refreshed.edits.keys)
        assertEquals(
            setOf("category"),
            form
                .copy(edits = edits + ("category" to BrowserFieldEdit.Select(setOf(2L))))
                .submission()
                .invalid,
        )
        assertEquals("8", BrowserRange(fields[0].control).at(0.73f))
        assertEquals("8", BrowserRange(fields[0].control).canonical("08.0"))
        assertEquals("0", BrowserRange(fields[0].control).canonical("-0.0"))
        assertEquals("7.25", BrowserRange(fields[0].control.copy(step = "ANY")).canonical("7.250"))
        val normalized =
            BrowserInputForm(
                    action,
                    edits +
                        ("level" to BrowserFieldEdit.Text("8.0")) +
                        ("paint" to BrowserFieldEdit.Text("#FFFFFF")),
                )
                .submission()
        assertTrue(normalized.invalid.isEmpty())
        assertEquals(ApplyValue.Range("level", "6", "0", "10", "2", "8"), normalized.body.values[0])
        assertEquals(ApplyValue.Color("paint", "#220000", "#ffffff"), normalized.body.values[1])
    }

    @Test
    fun filesOnlySendMetadataAndEnforceKeepClearCountAndSize() {
        val field =
            browserInputField("file", FieldKind.FILE, InputType.FILE) {
                it.copy(
                    fileSetFingerprint = fingerprint,
                    accept = "",
                    multiple = true,
                    files = listOf(FileInfo("old.txt", "text/plain", 9L)),
                )
            }
        val action = browserInputResponse(field)
        val keep = BrowserInputForm(action).submission().body.values.single() as ApplyValue.File
        assertEquals(FileOperation.KEEP, keep.operation)
        assertTrue(keep.files.isEmpty())
        val clear = mapOf("file" to BrowserFieldEdit.File(FileOperation.CLEAR))
        assertEquals(setOf("file"), BrowserInputForm(action, clear).submission().invalid)
        assertTrue(
            BrowserInputForm(action.copy(fields = listOf(field.copy(required = false))), clear)
                .submission()
                .invalid
                .isEmpty(),
        )
        val picked =
            PickedBrowserFile(
                "content://fixture/one",
                "picked.txt",
                "text/plain",
                BrowserFileByteLimit,
            )
        fun replace(vararg files: PickedBrowserFile) =
            BrowserInputForm(
                    action,
                    mapOf("file" to BrowserFieldEdit.File(FileOperation.REPLACE, files.toList())),
                )
                .submission()
        val replacement = replace(picked)
        assertTrue(replacement.invalid.isEmpty())
        val wireBody = replacement.body.toWire()
        val encoded = Json.encodeToString(wireBody)
        assertFalse(encoded.contains(picked.uri))
        assertEquals(wireBody, Json.decodeFromString<BrowserUserActionApplyRequest>(encoded))
        assertEquals(setOf("file"), replace(picked, picked.copy(name = "two", size = 1L)).invalid)
        assertEquals(setOf("file"), replace(picked.copy(name = "bad/name")).invalid)
        assertEquals(setOf("file"), replace(picked.copy(type = "TEXT/PLAIN")).invalid)
        assertEquals(setOf("file"), replace(*Array(4) { picked.copy(size = 0L) }).invalid)
        assertEquals(setOf("values"), Json.parseToJsonElement(encoded).jsonObject.keys)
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
        BrowserUserActionTestFixture(resolver = { error("unused") }).use { api ->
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
