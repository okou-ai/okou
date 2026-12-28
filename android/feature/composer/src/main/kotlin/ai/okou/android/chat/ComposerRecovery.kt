package ai.okou.android.chat

import ai.okou.android.api.generated.CanonicalInteger1
import ai.okou.android.api.generated.SendRequestVariant1
import ai.okou.android.api.generated.SendRequestVariant1RunOptions
import ai.okou.android.api.generated.SendRequestVariant1RunOptionsCodexServiceTier
import ai.okou.android.api.generated.SendRequestVariant1UserMessage
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItem
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant12
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant12ServiceTier
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant12Type
import ai.okou.android.api.generated.SendRequestVariant1UserMessagePartsItemVariant1Type
import java.util.UUID
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
data class RecoverySelection(
    val threadId: String,
    val failureId: String,
    val model: String?,
    val priority: Boolean,
)

class RecoveryUnavailable : Exception("The original recovery context is no longer eligible")

class RecoverySupersededByNewerMessage :
    Exception("A newer message already supersedes recovery continuation")

@Serializable
enum class RecoveryResetOutcome {
    @SerialName("reset") RESET,
    @SerialName("nothingToReset") NOTHINGTORESET,
    @SerialName("noCredit") NOCREDIT,
    @SerialName("alreadyRedeemed") ALREADYREDEEMED,
}

/** Reviewed account identity for a new recovery reset confirmation; never persisted. */
data class ReviewedRecoveryAccount(
    val accountId: String,
    val visibleName: String? = null,
)

data class DisplayedRecoveryAccount(
    val accountId: String?,
    val resetAccount: ReviewedRecoveryAccount?,
)

data class ComposerRecoveryContext(
    val selection: RecoverySelection,
    val generation: Long,
    val displayed: DisplayedRecoveryAccount?,
)

data class ComposerRecoverySnapshot(
    val selection: RecoverySelection,
    val canSend: Boolean,
    val accountId: String?,
    val resetAccount: ReviewedRecoveryAccount?,
    val resetTimes: List<String> = emptyList(),
    val canResetAccount: Boolean = false,
    val supportsPriorityTier: Boolean = false,
    val hasQueuedMessage: Boolean = false,
)

interface ComposerRecoveryAccess {
    fun current(threadId: String, failureId: String): ComposerRecoveryContext?

    suspend fun validate(selection: RecoverySelection, generation: Long): ComposerRecoverySnapshot

    suspend fun requireWritable(selection: RecoverySelection, generation: Long)

    suspend fun resetAccount(accountId: String, idempotencyKey: String): RecoveryResetOutcome

    suspend fun hasNewerMessage(selection: RecoverySelection): Boolean
}

@Serializable
data class RecoveryReset(
    val accountId: String,
    val idempotencyKey: String,
    val windows: List<String>,
)

/** The reset intent can outlive the process-owned continuation. */
@Serializable
data class ComposerRecovery(
    val selection: RecoverySelection,
    val send: SendRequestVariant1? = null,
    val reset: RecoveryReset? = null,
    val outcome: RecoveryResetOutcome? = null,
    val submitted: Boolean = false,
)

internal fun ComposerRecovery.forJournal(): ComposerRecovery? =
    when {
        submitted -> this
        reset == null -> null
        send == null -> this
        else -> copy(send = null)
    }

internal fun newRecoveryReset(data: ComposerRecoverySnapshot) =
    RecoveryReset(
        checkNotNull(data.resetAccount).accountId,
        UUID.randomUUID().toString(),
        data.resetTimes,
    )

internal fun newContinuation(data: ComposerRecoverySnapshot): SendRequestVariant1 {
    val selected = data.selection
    val fast = data.supportsPriorityTier
    val parts =
        buildList<SendRequestVariant1UserMessagePartsItem> {
            add(
                SendRequestVariant1UserMessagePartsItemVariant1(
                    SendRequestVariant1UserMessagePartsItemVariant1Type.TEXT,
                    "continue",
                ),
            )
            selected.model?.let {
                add(
                    SendRequestVariant1UserMessagePartsItemVariant12(
                        SendRequestVariant1UserMessagePartsItemVariant12Type.MODEL,
                        it,
                        if (fast)
                            SendRequestVariant1UserMessagePartsItemVariant12ServiceTier.PRIORITY
                        else null,
                    ),
                )
            }
        }
    return SendRequestVariant1(
        threadId = selected.threadId,
        prompt = "continue",
        clientEventId = UUID.randomUUID().toString(),
        chatThreadSortEventId = UUID.randomUUID().toString(),
        hasTextContent = true,
        userMessage = SendRequestVariant1UserMessage(CanonicalInteger1, parts),
        runOptions =
            if (fast)
                SendRequestVariant1RunOptions(
                    codexServiceTier = SendRequestVariant1RunOptionsCodexServiceTier.FAST,
                )
            else null,
    )
}
