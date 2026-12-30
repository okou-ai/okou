package ai.okou.android.chat

import ai.okou.android.api.ApiFailure
import ai.okou.android.api.ApiTransport
import ai.okou.android.api.SignedTransferClient
import ai.okou.android.api.generated.browser.ApplyBrowserAuthorizationRequest
import ai.okou.android.api.generated.browser.BrowserApi
import ai.okou.android.api.generated.browser.BrowserAuthorizationRequest
import ai.okou.android.api.generated.browser.BrowserSessionQuery
import ai.okou.android.api.generated.browser.BrowserSessionResponseBrowserVariant1
import ai.okou.android.api.generated.browser.BrowserSessionResponseBrowserVariant2
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequest
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItem
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant1
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant2
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant3
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant4
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant5
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant6
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant7
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant7FilesItem
import ai.okou.android.api.generated.browser.BrowserUserActionApplyRequestValuesItemVariant7Operation
import ai.okou.android.api.generated.browser.BrowserUserActionResponse
import ai.okou.android.api.generated.browser.BrowserUserActionResponseCallbackIds
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItem
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControl
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControlColorMode
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControlFilesItem
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControlInputType
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControlOptionsItem
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControlRadioOptionsItem
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemControlTagName
import ai.okou.android.api.generated.browser.BrowserUserActionResponseFieldsItemFieldKind
import ai.okou.android.api.generated.browser.BrowserUserActionResponseKind
import ai.okou.android.api.generated.browser.BrowserUserActionResponseState
import ai.okou.android.api.generated.browser.browserSession

data class BrowserAuthorizationTarget(
    val token: String,
    val threadId: String,
    val prompt: String?,
) : BrowserAuthorizationLink {
    override fun toString() = "BrowserAuthorizationTarget"
}

data class BrowserAuthorizationSnapshot(
    val id: String,
    val chatThreadId: String,
    val expiresAt: String,
    val completedAt: String?,
    val cloudBrowserEnabled: Boolean,
)

interface BrowserAuthorizationService {
    suspend fun browserRequest(token: String): BrowserAuthorizationSnapshot

    suspend fun allowBrowser(token: String)
}

enum class BrowserSessionStatus {
    Live,
    Stopped,
    AuthorizationRequired,
}

data class BrowserSessionSummary(
    val status: BrowserSessionStatus,
    val name: String? = null,
    val screenshotUrl: String? = null,
)

interface BrowserSessionService {
    suspend fun read(threadId: String): BrowserSessionSummary
}

enum class BrowserUserActionState {
    PENDING,
    APPLYING,
    SUCCEEDED,
    CANCELLED,
    STALE,
    UNCERTAIN,
}

enum class BrowserUserActionKind {
    INPUT,
}

data class BrowserUserActionCallbackId(
    val clientEventId: String,
    val chatThreadSortEventId: String,
)

data class BrowserUserActionCallbackIds(
    val success: BrowserUserActionCallbackId,
    val cancellation: BrowserUserActionCallbackId,
)

enum class BrowserUserActionFieldKind {
    TEXT,
    USERNAME,
    PASSWORD,
    ONE_TIME_CODE,
    NUMBER,
    RANGE,
    COLOR,
    DATE_TIME,
    SELECT,
    CHECKBOX,
    RADIO,
    FILE,
}

enum class BrowserUserActionTagName {
    INPUT,
    TEXTAREA,
    SELECT,
}

enum class BrowserUserActionInputType {
    TEXTAREA,
    TEXT,
    SEARCH,
    EMAIL,
    TEL,
    URL,
    PASSWORD,
    NUMBER,
    RANGE,
    COLOR,
    DATE,
    TIME,
    DATETIME_LOCAL,
    MONTH,
    WEEK,
    SELECT_ONE,
    SELECT_MULTIPLE,
    CHECKBOX,
    RADIO,
    FILE,
}

enum class BrowserUserActionColorMode {
    OPAQUE_SRGB,
}

data class BrowserUserActionFileInfo(
    val name: String,
    val type: String,
    val size: Long,
)

data class BrowserUserActionRadioOption(
    val index: Long,
    val label: String,
    val disabled: Boolean,
    val selected: Boolean,
)

data class BrowserUserActionOption(
    val index: Long,
    val label: String,
    val disabled: Boolean,
    val selected: Boolean,
    val empty: Boolean,
)

data class BrowserUserActionControl(
    val tagName: BrowserUserActionTagName,
    val inputType: BrowserUserActionInputType,
    val siteRequired: Boolean? = null,
    val accept: String? = null,
    val fileSetFingerprint: String? = null,
    val files: List<BrowserUserActionFileInfo>? = null,
    val checked: Boolean? = null,
    val radioGroupFingerprint: String? = null,
    val radioOptions: List<BrowserUserActionRadioOption>? = null,
    val multiple: Boolean? = null,
    val optionSetFingerprint: String? = null,
    val options: List<BrowserUserActionOption>? = null,
    val minLength: Long? = null,
    val maxLength: Long? = null,
    val pattern: String? = null,
    val rangeValue: String? = null,
    val rangeStepBase: String? = null,
    val colorValue: String? = null,
    val colorMode: BrowserUserActionColorMode? = null,
    val min: String? = null,
    val max: String? = null,
    val step: String? = null,
)

data class BrowserUserActionField(
    val key: String,
    val label: String,
    val description: String? = null,
    val fieldKind: BrowserUserActionFieldKind,
    val required: Boolean,
    val control: BrowserUserActionControl,
)

data class BrowserUserAction(
    val requestToken: String,
    val state: BrowserUserActionState,
    val completedAt: String?,
    val threadId: String,
    val callbackIds: BrowserUserActionCallbackIds,
    val callbackDelivered: Boolean? = null,
    val kind: BrowserUserActionKind,
    val title: String? = null,
    val reason: String? = null,
    val siteOrigin: String,
    val fields: List<BrowserUserActionField>,
)

enum class BrowserUserActionFileOperation {
    KEEP,
    REPLACE,
    CLEAR,
}

data class BrowserUserActionFileMetadata(
    val name: String,
    val type: String,
    val size: Long,
)

sealed interface BrowserUserActionFieldValue {
    val key: String

    data class Scalar(override val key: String, val value: String) : BrowserUserActionFieldValue {
        override fun toString() = "Scalar"
    }

    data class Range(
        override val key: String,
        val observedValue: String,
        val observedMin: String? = null,
        val observedMax: String? = null,
        val observedStep: String? = null,
        val value: String,
    ) : BrowserUserActionFieldValue

    data class Color(
        override val key: String,
        val observedColor: String,
        val value: String,
    ) : BrowserUserActionFieldValue

    data class Select(
        override val key: String,
        val optionIndexes: List<Long>,
        val optionSetFingerprint: String,
    ) : BrowserUserActionFieldValue

    data class Checkbox(
        override val key: String,
        val checked: Boolean,
        val observedChecked: Boolean,
    ) : BrowserUserActionFieldValue

    data class Radio(
        override val key: String,
        val memberIndex: Long,
        val observedSelectedIndex: Long,
        val groupFingerprint: String,
    ) : BrowserUserActionFieldValue

    data class File(
        override val key: String,
        val observedFingerprint: String,
        val operation: BrowserUserActionFileOperation,
        val files: List<BrowserUserActionFileMetadata>,
    ) : BrowserUserActionFieldValue
}

data class BrowserUserActionApplyPayload(val values: List<BrowserUserActionFieldValue>) {
    override fun toString() = "BrowserUserActionApplyPayload"
}

/**
 * Canonical browser services sharing one [BrowserApi] Retrofit pair over the session's
 * [ApiTransport] so generated browser wire DTOs stay private to `:feature:browser`.
 */
class CanonicalBrowserServices(
    transport: ApiTransport,
    transfers: SignedTransferClient,
    files: BrowserInputFileSource,
    allowLoopbackCleartext: Boolean = false,
) {
    private val service = transport.createService<BrowserApi>()
    val authorizations: BrowserAuthorizationService =
        CanonicalBrowserAuthorizationService(transport, service)
    val sessions: BrowserSessionService = CanonicalBrowserSessionService(transport, service)
    val userActions: BrowserUserActionService =
        CanonicalBrowserUserActionService(
            transport,
            service,
            transfers,
            files,
            allowLoopbackCleartext,
        )
}

class CanonicalBrowserAuthorizationService
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<BrowserApi>,
) : BrowserAuthorizationService {
    constructor(transport: ApiTransport) : this(transport, transport.createService<BrowserApi>())

    override suspend fun browserRequest(token: String): BrowserAuthorizationSnapshot =
        transport.read(service) { browserAuthorizationRequest(it, token) }.toDomain()

    override suspend fun allowBrowser(token: String) {
        transport.write(service) {
            applyBrowserAuthorizationRequest(it, token, ApplyBrowserAuthorizationRequest)
        }
    }
}

class CanonicalBrowserSessionService
internal constructor(
    private val transport: ApiTransport,
    private val service: ApiTransport.Service<BrowserApi>,
) : BrowserSessionService {
    constructor(transport: ApiTransport) : this(transport, transport.createService<BrowserApi>())

    override suspend fun read(threadId: String): BrowserSessionSummary =
        try {
            when (
                val browser =
                    transport
                        .read(service) { browserSession(it, threadId, BrowserSessionQuery()) }
                        .browser
            ) {
                is BrowserSessionResponseBrowserVariant1 ->
                    BrowserSessionSummary(
                        BrowserSessionStatus.Live,
                        browser.name,
                        browser.screenshotUrl,
                    )
                is BrowserSessionResponseBrowserVariant2 ->
                    BrowserSessionSummary(
                        BrowserSessionStatus.Stopped,
                        browser.name,
                        browser.screenshotUrl,
                    )
            }
        } catch (error: ApiFailure.Http) {
            when {
                error.status == 404 -> BrowserSessionSummary(BrowserSessionStatus.Stopped)
                error.status == 403 && error.code == "BROWSER_AUTHORIZATION_REQUIRED" ->
                    BrowserSessionSummary(BrowserSessionStatus.AuthorizationRequired)
                else -> throw error
            }
        }
}

private fun BrowserAuthorizationRequest.toDomain(): BrowserAuthorizationSnapshot =
    BrowserAuthorizationSnapshot(
        id = id,
        chatThreadId = chatThreadId,
        expiresAt = expiresAt,
        completedAt = completedAt,
        cloudBrowserEnabled = cloudBrowserEnabled,
    )

internal fun BrowserUserActionResponse.toDomain(): BrowserUserAction =
    BrowserUserAction(
        requestToken = requestToken,
        state = state.toDomain(),
        completedAt = completedAt,
        threadId = threadId,
        callbackIds = callbackIds.toDomain(),
        callbackDelivered = callbackDelivered,
        kind = kind.toDomain(),
        title = title,
        reason = reason,
        siteOrigin = siteOrigin,
        fields = fields.map(BrowserUserActionResponseFieldsItem::toDomain),
    )

private fun BrowserUserActionResponseState.toDomain(): BrowserUserActionState =
    when (this) {
        BrowserUserActionResponseState.PENDING -> BrowserUserActionState.PENDING
        BrowserUserActionResponseState.APPLYING -> BrowserUserActionState.APPLYING
        BrowserUserActionResponseState.SUCCEEDED -> BrowserUserActionState.SUCCEEDED
        BrowserUserActionResponseState.CANCELLED -> BrowserUserActionState.CANCELLED
        BrowserUserActionResponseState.STALE -> BrowserUserActionState.STALE
        BrowserUserActionResponseState.UNCERTAIN -> BrowserUserActionState.UNCERTAIN
    }

private fun BrowserUserActionResponseKind.toDomain(): BrowserUserActionKind =
    when (this) {
        BrowserUserActionResponseKind.INPUT -> BrowserUserActionKind.INPUT
    }

private fun BrowserUserActionResponseCallbackIds.toDomain(): BrowserUserActionCallbackIds =
    BrowserUserActionCallbackIds(
        success =
            BrowserUserActionCallbackId(
                clientEventId = success.clientEventId,
                chatThreadSortEventId = success.chatThreadSortEventId,
            ),
        cancellation =
            BrowserUserActionCallbackId(
                clientEventId = cancellation.clientEventId,
                chatThreadSortEventId = cancellation.chatThreadSortEventId,
            ),
    )

private fun BrowserUserActionResponseFieldsItem.toDomain(): BrowserUserActionField =
    BrowserUserActionField(
        key = key,
        label = label,
        description = description,
        fieldKind = fieldKind.toDomain(),
        required = required,
        control = control.toDomain(),
    )

private fun BrowserUserActionResponseFieldsItemFieldKind.toDomain(): BrowserUserActionFieldKind =
    when (this) {
        BrowserUserActionResponseFieldsItemFieldKind.TEXT -> BrowserUserActionFieldKind.TEXT
        BrowserUserActionResponseFieldsItemFieldKind.USERNAME -> BrowserUserActionFieldKind.USERNAME
        BrowserUserActionResponseFieldsItemFieldKind.PASSWORD -> BrowserUserActionFieldKind.PASSWORD
        BrowserUserActionResponseFieldsItemFieldKind.ONE_TIME_CODE ->
            BrowserUserActionFieldKind.ONE_TIME_CODE
        BrowserUserActionResponseFieldsItemFieldKind.NUMBER -> BrowserUserActionFieldKind.NUMBER
        BrowserUserActionResponseFieldsItemFieldKind.RANGE -> BrowserUserActionFieldKind.RANGE
        BrowserUserActionResponseFieldsItemFieldKind.COLOR -> BrowserUserActionFieldKind.COLOR
        BrowserUserActionResponseFieldsItemFieldKind.DATE_TIME ->
            BrowserUserActionFieldKind.DATE_TIME
        BrowserUserActionResponseFieldsItemFieldKind.SELECT -> BrowserUserActionFieldKind.SELECT
        BrowserUserActionResponseFieldsItemFieldKind.CHECKBOX -> BrowserUserActionFieldKind.CHECKBOX
        BrowserUserActionResponseFieldsItemFieldKind.RADIO -> BrowserUserActionFieldKind.RADIO
        BrowserUserActionResponseFieldsItemFieldKind.FILE -> BrowserUserActionFieldKind.FILE
    }

private fun BrowserUserActionResponseFieldsItemControl.toDomain(): BrowserUserActionControl =
    BrowserUserActionControl(
        tagName = tagName.toDomain(),
        inputType = inputType.toDomain(),
        siteRequired = siteRequired,
        accept = accept,
        fileSetFingerprint = fileSetFingerprint,
        files = files?.map(BrowserUserActionResponseFieldsItemControlFilesItem::toDomain),
        checked = checked,
        radioGroupFingerprint = radioGroupFingerprint,
        radioOptions =
            radioOptions?.map(BrowserUserActionResponseFieldsItemControlRadioOptionsItem::toDomain),
        multiple = multiple,
        optionSetFingerprint = optionSetFingerprint,
        options = options?.map(BrowserUserActionResponseFieldsItemControlOptionsItem::toDomain),
        minLength = minLength,
        maxLength = maxLength,
        pattern = pattern,
        rangeValue = rangeValue,
        rangeStepBase = rangeStepBase,
        colorValue = colorValue,
        colorMode = colorMode?.toDomain(),
        min = min,
        max = max,
        step = step,
    )

private fun BrowserUserActionResponseFieldsItemControlTagName.toDomain(): BrowserUserActionTagName =
    when (this) {
        BrowserUserActionResponseFieldsItemControlTagName.INPUT -> BrowserUserActionTagName.INPUT
        BrowserUserActionResponseFieldsItemControlTagName.TEXTAREA ->
            BrowserUserActionTagName.TEXTAREA
        BrowserUserActionResponseFieldsItemControlTagName.SELECT -> BrowserUserActionTagName.SELECT
    }

private fun BrowserUserActionResponseFieldsItemControlInputType.toDomain():
    BrowserUserActionInputType =
    when (this) {
        BrowserUserActionResponseFieldsItemControlInputType.TEXTAREA ->
            BrowserUserActionInputType.TEXTAREA
        BrowserUserActionResponseFieldsItemControlInputType.TEXT -> BrowserUserActionInputType.TEXT
        BrowserUserActionResponseFieldsItemControlInputType.SEARCH ->
            BrowserUserActionInputType.SEARCH
        BrowserUserActionResponseFieldsItemControlInputType.EMAIL ->
            BrowserUserActionInputType.EMAIL
        BrowserUserActionResponseFieldsItemControlInputType.TEL -> BrowserUserActionInputType.TEL
        BrowserUserActionResponseFieldsItemControlInputType.URL -> BrowserUserActionInputType.URL
        BrowserUserActionResponseFieldsItemControlInputType.PASSWORD ->
            BrowserUserActionInputType.PASSWORD
        BrowserUserActionResponseFieldsItemControlInputType.NUMBER ->
            BrowserUserActionInputType.NUMBER
        BrowserUserActionResponseFieldsItemControlInputType.RANGE ->
            BrowserUserActionInputType.RANGE
        BrowserUserActionResponseFieldsItemControlInputType.COLOR ->
            BrowserUserActionInputType.COLOR
        BrowserUserActionResponseFieldsItemControlInputType.DATE -> BrowserUserActionInputType.DATE
        BrowserUserActionResponseFieldsItemControlInputType.TIME -> BrowserUserActionInputType.TIME
        BrowserUserActionResponseFieldsItemControlInputType.DATETIME_LOCAL ->
            BrowserUserActionInputType.DATETIME_LOCAL
        BrowserUserActionResponseFieldsItemControlInputType.MONTH ->
            BrowserUserActionInputType.MONTH
        BrowserUserActionResponseFieldsItemControlInputType.WEEK -> BrowserUserActionInputType.WEEK
        BrowserUserActionResponseFieldsItemControlInputType.SELECT_ONE ->
            BrowserUserActionInputType.SELECT_ONE
        BrowserUserActionResponseFieldsItemControlInputType.SELECT_MULTIPLE ->
            BrowserUserActionInputType.SELECT_MULTIPLE
        BrowserUserActionResponseFieldsItemControlInputType.CHECKBOX ->
            BrowserUserActionInputType.CHECKBOX
        BrowserUserActionResponseFieldsItemControlInputType.RADIO ->
            BrowserUserActionInputType.RADIO
        BrowserUserActionResponseFieldsItemControlInputType.FILE -> BrowserUserActionInputType.FILE
    }

private fun BrowserUserActionResponseFieldsItemControlColorMode.toDomain():
    BrowserUserActionColorMode =
    when (this) {
        BrowserUserActionResponseFieldsItemControlColorMode.OPAQUE_SRGB ->
            BrowserUserActionColorMode.OPAQUE_SRGB
    }

private fun BrowserUserActionResponseFieldsItemControlFilesItem.toDomain():
    BrowserUserActionFileInfo = BrowserUserActionFileInfo(name = name, type = type, size = size)

private fun BrowserUserActionResponseFieldsItemControlRadioOptionsItem.toDomain():
    BrowserUserActionRadioOption =
    BrowserUserActionRadioOption(
        index = index,
        label = label,
        disabled = disabled,
        selected = selected,
    )

private fun BrowserUserActionResponseFieldsItemControlOptionsItem.toDomain():
    BrowserUserActionOption =
    BrowserUserActionOption(
        index = index,
        label = label,
        disabled = disabled,
        selected = selected,
        empty = empty,
    )

internal fun BrowserUserActionApplyPayload.toWire(): BrowserUserActionApplyRequest =
    BrowserUserActionApplyRequest(values = values.map(BrowserUserActionFieldValue::toWire))

private fun BrowserUserActionFieldValue.toWire(): BrowserUserActionApplyRequestValuesItem =
    when (this) {
        is BrowserUserActionFieldValue.Scalar ->
            BrowserUserActionApplyRequestValuesItemVariant1(key = key, value = value)
        is BrowserUserActionFieldValue.Range ->
            BrowserUserActionApplyRequestValuesItemVariant2(
                key = key,
                observedValue = observedValue,
                observedMin = observedMin,
                observedMax = observedMax,
                observedStep = observedStep,
                value = value,
            )
        is BrowserUserActionFieldValue.Color ->
            BrowserUserActionApplyRequestValuesItemVariant3(
                key = key,
                observedColor = observedColor,
                value = value,
            )
        is BrowserUserActionFieldValue.Select ->
            BrowserUserActionApplyRequestValuesItemVariant4(
                key = key,
                optionIndexes = optionIndexes,
                optionSetFingerprint = optionSetFingerprint,
            )
        is BrowserUserActionFieldValue.Checkbox ->
            BrowserUserActionApplyRequestValuesItemVariant5(
                key = key,
                checked = checked,
                observedChecked = observedChecked,
            )
        is BrowserUserActionFieldValue.Radio ->
            BrowserUserActionApplyRequestValuesItemVariant6(
                key = key,
                memberIndex = memberIndex,
                observedSelectedIndex = observedSelectedIndex,
                groupFingerprint = groupFingerprint,
            )
        is BrowserUserActionFieldValue.File ->
            BrowserUserActionApplyRequestValuesItemVariant7(
                key = key,
                observedFingerprint = observedFingerprint,
                operation = operation.toWire(),
                files =
                    files.map {
                        BrowserUserActionApplyRequestValuesItemVariant7FilesItem(
                            name = it.name,
                            type = it.type,
                            size = it.size,
                        )
                    },
            )
    }

private fun BrowserUserActionFileOperation.toWire():
    BrowserUserActionApplyRequestValuesItemVariant7Operation =
    when (this) {
        BrowserUserActionFileOperation.KEEP ->
            BrowserUserActionApplyRequestValuesItemVariant7Operation.KEEP
        BrowserUserActionFileOperation.REPLACE ->
            BrowserUserActionApplyRequestValuesItemVariant7Operation.REPLACE
        BrowserUserActionFileOperation.CLEAR ->
            BrowserUserActionApplyRequestValuesItemVariant7Operation.CLEAR
    }
