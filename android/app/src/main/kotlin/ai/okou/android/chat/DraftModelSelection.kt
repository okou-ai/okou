package ai.okou.android.chat

import ai.okou.android.api.generated.CanonicalOptional
import ai.okou.android.api.generated.CreateThreadRequest
import ai.okou.android.api.generated.CreateThreadRequestReasoningEffort
import ai.okou.android.api.generated.CreateThreadRequestServiceTier
import kotlinx.serialization.Serializable

/** A null selection inherits the server default. A selection with a null model pins Auto. */
@Serializable
data class DraftModelSelection(
    val model: String?,
    val efforts: Map<String, CreateThreadRequestReasoningEffort> = emptyMap(),
    val fast: Boolean = false,
)

internal data class ResolvedDraftModel(
    val model: String?,
    val reasoningEffort: CreateThreadRequestReasoningEffort? = null,
    val fast: Boolean = false,
)

internal fun interface DraftModelPolicy {
    fun resolve(selection: DraftModelSelection): ResolvedDraftModel
}

internal fun DraftModelSelection.resolve(policy: DraftModelPolicy? = null): ResolvedDraftModel =
    policy?.resolve(this)
        ?: ResolvedDraftModel(
            model = model,
            reasoningEffort = efforts[model],
            fast = model != null && fast,
        )

internal fun ResolvedDraftModel.applyTo(request: CreateThreadRequest): CreateThreadRequest =
    request.copy(
        model = CanonicalOptional.Present(model),
        serviceTier =
            CanonicalOptional.Present(
                CreateThreadRequestServiceTier.PRIORITY.takeIf { model != null && fast },
            ),
        reasoningEffort = reasoningEffort,
    )
