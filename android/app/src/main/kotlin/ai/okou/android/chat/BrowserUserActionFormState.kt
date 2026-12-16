package ai.okou.android.chat

import ai.okou.android.api.generated.BrowserUserActionApplyRequest
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItem as ApplyValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant1 as ScalarValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant2 as RangeValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant3 as ColorValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant4 as SelectValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant5 as CheckboxValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant6 as RadioValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant7 as FileValue
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant7FilesItem as FileMetadata
import ai.okou.android.api.generated.BrowserUserActionApplyRequestValuesItemVariant7Operation as FileOperation
import ai.okou.android.api.generated.BrowserUserActionResponse
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItem as Field
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemControlColorMode as ColorMode
import ai.okou.android.api.generated.BrowserUserActionResponseFieldsItemFieldKind as FieldKind
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.util.Locale

internal const val BrowserFileByteLimit = 10_485_760L
internal const val BrowserFileCountLimit = 3
internal const val BrowserInputLengthLimit = 4096

internal val Field.isRequired
    get() = required || control.siteRequired == true

internal val BrowserUserActionResponse.hasSensitiveFields
    get() = fields.any {
        it.fieldKind == FieldKind.PASSWORD || it.fieldKind == FieldKind.ONE_TIME_CODE
    }

internal data class PickedBrowserFile(
    val uri: String,
    val name: String,
    val type: String,
    val size: Long,
) {
    fun metadata() = FileMetadata(name, type, size)

    override fun toString() = "PickedBrowserFile"
}

internal sealed interface BrowserFieldEdit {
    data class Text(val value: String) : BrowserFieldEdit {
        override fun toString() = "Text"
    }

    data class Select(val indexes: Set<Long>) : BrowserFieldEdit

    data class Check(val checked: Boolean) : BrowserFieldEdit

    data class Radio(val index: Long) : BrowserFieldEdit

    data class File(
        val operation: FileOperation,
        val files: List<PickedBrowserFile> = emptyList(),
    ) : BrowserFieldEdit
}

/** The preflight and its edits are one volatile snapshot. */
internal data class BrowserInputForm(
    val action: BrowserUserActionResponse,
    val edits: Map<String, BrowserFieldEdit> = emptyMap(),
    val resetFields: Boolean = false,
) {
    fun reconcile(verified: BrowserUserActionResponse): BrowserInputForm {
        val older = action.fields.associateBy { it.key }
        val current = verified.fields.associateBy { it.key }
        val retained = edits.filterKeys { key ->
            val previous = older[key]
            val field = current[key]
            previous != null && field != null && field.sameControl(previous)
        }
        return BrowserInputForm(verified, retained, retained.size != edits.size)
    }

    fun submission(): BrowserFormSubmission {
        val values = mutableListOf<ApplyValue>()
        val invalid = mutableSetOf<String>()
        for (field in action.fields) {
            when (val result = field.submitted(edits[field.key])) {
                SubmissionValue.Invalid -> invalid += field.key
                SubmissionValue.Unchanged -> Unit
                is SubmissionValue.Send -> values += result.value
            }
        }
        return BrowserFormSubmission(BrowserUserActionApplyRequest(values), invalid)
    }

    fun withTextEdits(inputs: Map<String, BrowserTextEditor>): BrowserInputForm {
        val textEdits = currentTextEdits(inputs)
        return if (textEdits.isEmpty()) this else copy(edits = edits + textEdits)
    }

    fun currentTextEdits(
        inputs: Map<String, BrowserTextEditor>,
    ): Map<String, BrowserFieldEdit.Text> = buildMap {
        for ((key, editor) in inputs) {
            editor.currentEdit(edits[key])?.let { put(key, it) }
        }
    }

    fun buildTextEditors(): Map<String, BrowserTextEditor> =
        reconcileTextEditors(previous = null, previousInputs = emptyMap())

    fun reconcileTextEditors(
        previous: BrowserInputForm?,
        previousInputs: Map<String, BrowserTextEditor>,
    ): Map<String, BrowserTextEditor> {
        val older = previous?.action?.fields?.associateBy { it.key }.orEmpty()
        return action.fields
            .mapNotNull { field ->
                val default = field.defaultTextValue() ?: return@mapNotNull null
                val existing =
                    previousInputs[field.key]?.takeIf {
                        val oldField = older[field.key]
                        oldField != null && field.sameControl(oldField)
                    }
                field.key to
                    (existing
                        ?: BrowserTextEditor(
                            (edits[field.key] as? BrowserFieldEdit.Text)?.value ?: default,
                        ))
            }
            .toMap()
    }

    override fun toString() = "BrowserInputForm"
}

/** Model-owned text input state so volatile edits survive recomposition and rotation. */
internal class BrowserTextEditor(initial: String) {
    val initialValue = initial
    val input = TextFieldState(initial)

    fun currentEdit(previous: BrowserFieldEdit?): BrowserFieldEdit.Text? {
        val value = input.text.toString()
        return if (value != initialValue || previous != null) BrowserFieldEdit.Text(value) else null
    }

    fun sync(value: String) {
        if (input.text.toString() != value) input.setTextAndPlaceCursorAtEnd(value)
    }

    fun clear() {
        input.clearText()
    }
}

private fun Field.defaultTextValue(): String? =
    when (fieldKind) {
        FieldKind.SELECT,
        FieldKind.RADIO,
        FieldKind.CHECKBOX,
        FieldKind.FILE -> null
        FieldKind.COLOR -> control.colorValue.orEmpty()
        FieldKind.RANGE -> control.rangeValue.orEmpty()
        else -> ""
    }

internal data class BrowserFormSubmission(
    val body: BrowserUserActionApplyRequest,
    val invalid: Set<String>,
) {
    override fun toString() = "BrowserFormSubmission"
}

internal val Field.selectedRadioIndex: Long
    get() = control.radioOptions.orEmpty().firstOrNull { it.selected }?.index ?: -1

private fun Field.sameControl(older: Field): Boolean {
    val before = older.control
    if (fieldKind != older.fieldKind || control.inputType != before.inputType) return false
    return when (fieldKind) {
        FieldKind.SELECT -> control.optionSetFingerprint == before.optionSetFingerprint
        FieldKind.RADIO ->
            control.radioGroupFingerprint == before.radioGroupFingerprint &&
                selectedRadioIndex == older.selectedRadioIndex
        FieldKind.CHECKBOX -> control.checked == before.checked
        FieldKind.FILE ->
            control.fileSetFingerprint == before.fileSetFingerprint &&
                control.multiple == before.multiple &&
                control.accept == before.accept
        FieldKind.RANGE ->
            control.rangeValue == before.rangeValue &&
                control.min == before.min &&
                control.max == before.max &&
                control.step == before.step
        FieldKind.COLOR ->
            control.colorMode == before.colorMode && control.colorValue == before.colorValue
        else -> true
    }
}

private sealed interface SubmissionValue {
    data object Invalid : SubmissionValue

    data object Unchanged : SubmissionValue

    class Send(val value: ApplyValue) : SubmissionValue
}

internal fun Field.isInvalidBrowserEdit(edit: BrowserFieldEdit?): Boolean =
    submitted(edit) == SubmissionValue.Invalid

private fun Field.submitted(edit: BrowserFieldEdit?): SubmissionValue =
    when (fieldKind) {
        FieldKind.RANGE -> rangeValue((edit as? BrowserFieldEdit.Text)?.value)
        FieldKind.COLOR -> colorValue((edit as? BrowserFieldEdit.Text)?.value)
        FieldKind.SELECT -> selectValue(edit as? BrowserFieldEdit.Select)
        FieldKind.CHECKBOX -> checkboxValue(edit as? BrowserFieldEdit.Check)
        FieldKind.RADIO -> radioValue(edit as? BrowserFieldEdit.Radio)
        FieldKind.FILE -> fileValue(edit as? BrowserFieldEdit.File)
        else -> scalarValue((edit as? BrowserFieldEdit.Text)?.value)
    }

private fun Field.scalarValue(value: String?): SubmissionValue {
    if (value.isNullOrEmpty()) {
        if (isRequired) return SubmissionValue.Invalid
        val canClear = fieldKind == FieldKind.NUMBER || fieldKind == FieldKind.DATE_TIME
        return if (value != null && canClear) SubmissionValue.Send(ScalarValue(key, ""))
        else SubmissionValue.Unchanged
    }
    val valid =
        value.length <= BrowserInputLengthLimit &&
            when (fieldKind) {
                FieldKind.NUMBER -> control.validBrowserNumber(value)
                FieldKind.DATE_TIME -> control.validBrowserDateTime(value)
                else -> control.validBrowserText(value)
            }
    if (!valid) return SubmissionValue.Invalid
    val wireValue =
        when (fieldKind) {
            FieldKind.DATE_TIME -> control.browserDateTimeWireValue(value)
            FieldKind.NUMBER ->
                when {
                    value.startsWith("-.") -> "-0${value.drop(1)}"
                    value.startsWith('.') -> "0$value"
                    else -> value
                }
            else -> value
        }
    if (wireValue.length > BrowserInputLengthLimit) return SubmissionValue.Invalid
    return SubmissionValue.Send(ScalarValue(key, wireValue))
}

private fun Field.rangeValue(value: String?): SubmissionValue {
    val observed = control.rangeValue ?: return SubmissionValue.Invalid
    if (value == null) return if (isRequired) SubmissionValue.Invalid else SubmissionValue.Unchanged
    val wireValue =
        if (value == observed) observed
        else BrowserRange(control).canonical(value) ?: return SubmissionValue.Invalid
    return SubmissionValue.Send(
        RangeValue(key, observed, control.min, control.max, control.step, wireValue),
    )
}

private fun Field.colorValue(value: String?): SubmissionValue {
    val observed = control.colorValue ?: return SubmissionValue.Invalid
    if (control.colorMode != ColorMode.OPAQUE_SRGB) return SubmissionValue.Invalid
    if (value == null) return if (isRequired) SubmissionValue.Invalid else SubmissionValue.Unchanged
    val normalized = value.lowercase(Locale.ROOT)
    if (!browserColor.matches(normalized)) return SubmissionValue.Invalid
    return SubmissionValue.Send(ColorValue(key, observed, normalized))
}

private fun Field.selectValue(edit: BrowserFieldEdit.Select?): SubmissionValue {
    val options = control.options ?: return SubmissionValue.Invalid
    val fingerprint = control.optionSetFingerprint ?: return SubmissionValue.Invalid
    val chosen = edit?.indexes ?: options.filter { it.selected }.map { it.index }
    val selected = options.filter { it.index in chosen }
    if (isRequired && selected.none { !it.empty && !it.disabled }) return SubmissionValue.Invalid
    if (!required && edit == null) return SubmissionValue.Unchanged
    if (
        selected.size != chosen.size ||
            selected.any { it.disabled } ||
            control.multiple != true && selected.size > 1
    )
        return SubmissionValue.Invalid
    return SubmissionValue.Send(SelectValue(key, selected.map { it.index }, fingerprint))
}

private fun Field.checkboxValue(edit: BrowserFieldEdit.Check?): SubmissionValue {
    val observed = control.checked ?: return SubmissionValue.Invalid
    val checked = edit?.checked ?: observed
    if (isRequired && !checked) return SubmissionValue.Invalid
    if (edit == null && !required) return SubmissionValue.Unchanged
    return SubmissionValue.Send(CheckboxValue(key, checked, observed))
}

private fun Field.radioValue(edit: BrowserFieldEdit.Radio?): SubmissionValue {
    val fingerprint = control.radioGroupFingerprint ?: return SubmissionValue.Invalid
    val options = control.radioOptions ?: return SubmissionValue.Invalid
    val observed = selectedRadioIndex
    val index = edit?.index ?: observed
    if (isRequired && index < 0) return SubmissionValue.Invalid
    if (!required && edit == null) return SubmissionValue.Unchanged
    val available =
        if (index == -1L) options.none { it.selected && it.disabled }
        else options.any { it.index == index && !it.disabled }
    if (!available) return SubmissionValue.Invalid
    return SubmissionValue.Send(RadioValue(key, index, observed, fingerprint))
}

private fun Field.fileValue(edit: BrowserFieldEdit.File?): SubmissionValue {
    val fingerprint = control.fileSetFingerprint ?: return SubmissionValue.Invalid
    val observed = control.files ?: return SubmissionValue.Invalid
    if (edit == null && !required) {
        return if (isRequired && observed.isEmpty()) SubmissionValue.Invalid
        else SubmissionValue.Unchanged
    }
    val operation = edit?.operation ?: FileOperation.KEEP
    val files = edit?.files.orEmpty()
    val valid =
        when (operation) {
            FileOperation.KEEP -> observed.isNotEmpty() && files.isEmpty()
            FileOperation.CLEAR -> !isRequired && files.isEmpty()
            FileOperation.REPLACE -> validPickedBrowserFiles(files, control.multiple == true)
        }
    if (!valid) return SubmissionValue.Invalid
    return SubmissionValue.Send(FileValue(key, fingerprint, operation, files.map { it.metadata() }))
}

internal fun validBrowserFileName(name: String): Boolean =
    name.length in 1..128 &&
        name.none { it <= '\u001f' || it == '\u007f' || it == '/' || it == '\\' }

internal fun validPickedBrowserFiles(files: List<PickedBrowserFile>, multiple: Boolean): Boolean =
    files.size in 1..(if (multiple) BrowserFileCountLimit else 1) &&
        files.all { file ->
            validBrowserFileName(file.name) &&
                file.type.length <= 128 &&
                file.type.all { it in ' '..'~' && it !in 'A'..'Z' } &&
                file.size in 0..BrowserFileByteLimit
        } &&
        files.sumOf { it.size } <= BrowserFileByteLimit
