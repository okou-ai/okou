package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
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
import java.io.ByteArrayInputStream
import java.io.InterruptedIOException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class BrowserUserActionFormStateTest {
    private val fingerprint = "a".repeat(64)

    @Test
    fun scalarKindsShareTheWireShapeAndKeepExplicitOptionalClears() {
        val action =
            browserInputResponse(
                fields =
                    listOf(
                        browserInputField("text"),
                        browserInputField("name", FieldKind.USERNAME),
                        browserInputField("password", FieldKind.PASSWORD, InputType.PASSWORD),
                        browserInputField("code", FieldKind.ONE_TIME_CODE),
                        browserInputField(
                            "number",
                            FieldKind.NUMBER,
                            InputType.NUMBER,
                            required = false,
                        ),
                        browserInputField(
                            "date",
                            FieldKind.DATE_TIME,
                            InputType.DATE,
                            required = false,
                        ),
                        browserInputField("optional", required = false),
                    ),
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
        val action = browserInputResponse(fields = listOf(number))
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
        assertEquals(
            "09:03:04.5",
            constraints(InputType.TIME).browserDateTimeWireValue("09:03:04.500"),
        )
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
                .copy(
                    min = "-3.5",
                    max = "3.5",
                    step = "0.5",
                )
        assertTrue(number.validBrowserNumber("2e0"))
        assertTrue(number.copy(step = "ANY").validBrowserNumber("1.1"))
        assertFalse(number.validBrowserNumber("1.1"))
        assertFalse(number.validBrowserNumber("1e9999"))
    }

    @Test
    fun nativeChoicesUseEveryObservedValueAndResetDriftedEditors() {
        val fields =
            listOf(
                browserInputField("level", FieldKind.RANGE, InputType.RANGE) {
                    it.copy(rangeValue = "6", min = "0", max = "10", step = "2")
                },
                browserInputField("paint", FieldKind.COLOR, InputType.COLOR) {
                    it.copy(
                        colorValue = "#220000",
                        colorMode = ColorMode.OPAQUE_SRGB,
                    )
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
        assertEquals(
            setOf("level", "paint", "category", "confirm"),
            BrowserInputForm(action).submission().invalid,
        )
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
        assertEquals(
            "7.25",
            BrowserRange(fields[0].control.copy(step = "ANY")).canonical("7.250"),
        )
        val normalized =
            BrowserInputForm(
                    action,
                    edits +
                        ("level" to BrowserFieldEdit.Text("8.0")) +
                        ("paint" to BrowserFieldEdit.Text("#FFFFFF")),
                )
                .submission()
        assertTrue(normalized.invalid.isEmpty())
        assertEquals(
            ApplyValue.Range("level", "6", "0", "10", "2", "8"),
            normalized.body.values[0],
        )
        assertEquals(
            ApplyValue.Color("paint", "#220000", "#ffffff"),
            normalized.body.values[1],
        )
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
        val action = browserInputResponse(fields = listOf(field))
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
                    mapOf(
                        "file" to BrowserFieldEdit.File(FileOperation.REPLACE, files.toList()),
                    ),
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
            try {
                api.service.uploadFiles(browserInputRequest, "file", listOf(picked))
                fail("Expected IncompatibleResponse for non-HTTPS upload URL")
            } catch (_: ApiFailure.IncompatibleResponse) {}
            api.response =
                browserInputResponse(
                    fields = listOf(browserInputField("dup"), browserInputField("dup")),
                )
            try {
                api.service.read(browserInputRequest)
                fail("Expected IncompatibleResponse for duplicate field keys")
            } catch (_: ApiFailure.IncompatibleResponse) {}
        }
    }
}
