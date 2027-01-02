package ai.okou.android.chat

import ai.okou.android.api.generated.KnownRunFailureReason
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

sealed interface AssistantFailure {
    val id: String

    data class Run(override val id: String, val reason: String?) : AssistantFailure

    data class Output(override val id: String, val error: String) : AssistantFailure
}

enum class FailureKind {
    Unknown,
    Subscription,
    Usage,
    Capacity,
    Unavailable,
    Retryable,
    Settings,
    NewChat,
    InputTooLarge,
    Terms,
    Billing,
    OutputLimit,
    Safety,
    Timeout,
    Autonomy,
}

enum class RecoveryFramework {
    Codex,
    Claude,
    Antigravity,
    Grok,
}

enum class RecoveryLimit {
    FiveHour,
    Weekly,
    Model,
    Unknown,
}

data class FailureClassification(
    val kind: FailureKind,
    val framework: RecoveryFramework? = null,
    val limit: RecoveryLimit? = null,
    val canChangeModel: Boolean =
        kind == FailureKind.Capacity ||
            kind == FailureKind.Unavailable ||
            kind == FailureKind.Usage,
    val limitModel: String? = null,
) {
    val canContinue
        get() =
            kind !in
                setOf(
                    FailureKind.Unknown,
                    FailureKind.Settings,
                    FailureKind.NewChat,
                    FailureKind.InputTooLarge,
                    FailureKind.Safety,
                    FailureKind.Terms,
                    FailureKind.Billing,
                )

    /** The run only ran out of time, budget or room, so it can go on from where it stopped. */
    val resumes
        get() =
            kind == FailureKind.Timeout ||
                kind == FailureKind.Autonomy ||
                kind == FailureKind.OutputLimit
}

internal fun HistoryEvent.isAssistantFailureBoundary(): Boolean =
    when (type) {
        "input.prompt",
        "input.automation",
        "input.rejected",
        "output.error",
        "run.failed",
        "run.cancelled",
        "control.interrupt" -> true
        "output.message",
        "run.completed" -> content?.isNotBlank() == true
        else -> false
    }

fun latestAssistantFailure(
    messages: List<HistoryMessage>,
    lastBoundaryIndex: Int,
    lastBoundaryRow: HistoryEvent?,
): AssistantFailure? {
    val row = lastBoundaryRow ?: return null
    val last = messages[lastBoundaryIndex]
    // A late compatibility error cannot take recovery actions away from its structured failure.
    if (last.status == "output.error" && last.runId != null) {
        for (index in lastBoundaryIndex - 1 downTo 0) {
            val candidate = messages[index]
            if (!candidate.continuesDisplayTurn(last.runId)) break
            if (candidate.status == "run.failed") {
                return AssistantFailure.Run(candidate.id, candidate.failureReason)
            }
        }
    }
    return when (row.type) {
        "run.failed" -> AssistantFailure.Run(row.id, row.failureReason)
        "output.error" ->
            row.outputError?.takeIf { it.isNotEmpty() }?.let { AssistantFailure.Output(row.id, it) }
        else -> null
    }
}

/** Use the existing canonical turn order, excluding automation that has not entered a turn. */
fun latestAssistantFailure(checkpoint: HistoryCheckpoint): AssistantFailure? =
    projectHistory(checkpoint).latestAssistantFailure

fun HistoryTranscript.hasNewerMessageAfterFailure(failureId: String): Boolean {
    if (messages.any { it.queued }) return true
    val failureIndex = messages.indexOfFirst { it.id == failureId }
    if (failureIndex < 0) return false
    for (index in failureIndex + 1..messages.lastIndex) {
        val message = messages[index]
        if (message.role == HistoryRole.User && !message.rejected) return true
    }
    return false
}

fun hasNewerMessageAfterFailure(
    checkpoint: HistoryCheckpoint,
    failureId: String,
): Boolean = projectHistory(checkpoint).hasNewerMessageAfterFailure(failureId)

fun classifyFailure(
    failure: AssistantFailure,
    personal: RecoveryFramework?,
): FailureClassification =
    when (failure) {
        is AssistantFailure.Run -> classifyRunFailure(failure.reason, personal)
        is AssistantFailure.Output -> classifyOutputFailure(failure.error, personal)
    }

fun classifyRunFailure(
    reason: String?,
    personal: RecoveryFramework? = null,
): FailureClassification =
    when (KnownRunFailureReason.fromWireValue(reason) ?: KnownRunFailureReason.UNKNOWN) {
        KnownRunFailureReason.SESSION_HISTORY_LIMIT,
        KnownRunFailureReason.CONTEXT_WINDOW_EXCEEDED -> FailureClassification(FailureKind.NewChat)
        KnownRunFailureReason.GUEST_ROOT_FILESYSTEM_FULL,
        KnownRunFailureReason.GUEST_HOME_FILESYSTEM_FULL,
        KnownRunFailureReason.GUEST_MEMORY_OOM_KILLED,
        KnownRunFailureReason.SANDBOX_DNS_READINESS_FAILED,
        KnownRunFailureReason.CODEX_ACCESS_PROGRAM_UNAVAILABLE ->
            FailureClassification(FailureKind.Retryable)
        KnownRunFailureReason.PROVIDER_RATE_LIMITED,
        KnownRunFailureReason.PROVIDER_STREAM_TIMEOUT,
        KnownRunFailureReason.PROVIDER_REQUEST_TIMEOUT,
        KnownRunFailureReason.PROVIDER_QUEUE_TIMEOUT,
        KnownRunFailureReason.PROVIDER_SERVER_ERROR,
        KnownRunFailureReason.RESPONSE_CONNECTION_LOST,
        KnownRunFailureReason.PROVIDER_BAD_REQUEST ->
            FailureClassification(FailureKind.Retryable, canChangeModel = true)
        KnownRunFailureReason.EXECUTION_TIMEOUT -> FailureClassification(FailureKind.Timeout)
        KnownRunFailureReason.INSUFFICIENT_CREDITS -> FailureClassification(FailureKind.Billing)
        KnownRunFailureReason.PROVIDER_INSUFFICIENT_CREDITS,
        KnownRunFailureReason.INVALID_API_KEY,
        KnownRunFailureReason.INVALID_CREDENTIALS,
        KnownRunFailureReason.RECONNECT_REQUIRED -> FailureClassification(FailureKind.Settings)
        KnownRunFailureReason.TERMS_ACCEPTANCE_REQUIRED -> FailureClassification(FailureKind.Terms)
        KnownRunFailureReason.INPUT_TOO_LARGE,
        KnownRunFailureReason.PROVIDER_IMAGE_TOO_LARGE ->
            FailureClassification(FailureKind.InputTooLarge)
        KnownRunFailureReason.OUTPUT_TOKEN_LIMIT -> FailureClassification(FailureKind.OutputLimit)
        KnownRunFailureReason.PROVIDER_OVERLOADED -> FailureClassification(FailureKind.Capacity)
        KnownRunFailureReason.SAFETY_POLICY_REFUSAL -> FailureClassification(FailureKind.Safety)
        KnownRunFailureReason.UNSUPPORTED_MODEL,
        KnownRunFailureReason.PROVIDER_MODEL_RESTRICTED ->
            FailureClassification(FailureKind.Unavailable)
        KnownRunFailureReason.USAGE_LIMIT ->
            FailureClassification(FailureKind.Usage, personal, RecoveryLimit.Unknown)
        KnownRunFailureReason.UNKNOWN,
        KnownRunFailureReason.FINALIZATION_FAILED,
        KnownRunFailureReason.HEARTBEAT_FAILED,
        KnownRunFailureReason.TOOL_TIMEOUT,
        KnownRunFailureReason.PROVIDER_STREAM_ERROR,
        KnownRunFailureReason.ACCOUNT_VERIFICATION_REQUIRED,
        KnownRunFailureReason.GOOGLE_ACCOUNT_VERIFICATION_REQUIRED,
        KnownRunFailureReason.FIREWALL_AUTH_FAILED -> FailureClassification(FailureKind.Unknown)
    }

fun classifyOutputFailure(
    error: String,
    personal: RecoveryFramework?,
): FailureClassification {
    // Match ECMAScript whitespace used by Web, including Unicode separators and BOM.
    val text = error.replace(Regex("[\\s\\p{Z}\\uFEFF]+"), " ").trim(' ')
    val normalized = text.lowercase()
    val providerReason = legacyProviderFailureReason(error)
    fun matches(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE).containsMatchIn(text)
    return when {
        normalized == "insufficient_credits" || normalized == "pro_required" ->
            FailureClassification(FailureKind.Billing)
        text == "This run reached its execution time limit." ||
            Regex("^Agent execution timed out after [1-9]\\d* seconds$").matches(text) ->
            FailureClassification(FailureKind.Timeout)
        text.uppercase() == "AUTONOMY_BUDGET_EXHAUSTED" ->
            FailureClassification(FailureKind.Autonomy)
        providerReason == KnownRunFailureReason.UNSUPPORTED_MODEL ->
            FailureClassification(FailureKind.Unavailable, RecoveryFramework.Codex)
        providerReason == KnownRunFailureReason.SAFETY_POLICY_REFUSAL ||
            normalized == "safety_policy_refusal" ||
            normalized == "content_policy_violation" ||
            normalized == "provider finish_reason: content_filter" ->
            FailureClassification(FailureKind.Safety)
        normalized == "downloaded image content cannot exceed 30mb" ->
            FailureClassification(FailureKind.InputTooLarge)
        matches("selected model is at capacity\\.? please try a different model") ->
            FailureClassification(FailureKind.Capacity, RecoveryFramework.Codex)
        matches(
            "\\bclaude\\b.*\\b(?:is overloaded|overloaded|at capacity)\\b|\\b529\\b.*\\boverload|\\boverloaded_error\\b",
        ) -> FailureClassification(FailureKind.Capacity, RecoveryFramework.Claude)
        matches("you(?:'|’)ve hit your usage limit\\b") ->
            FailureClassification(
                FailureKind.Usage,
                RecoveryFramework.Codex,
                if (matches("\\busage limit for\\b")) RecoveryLimit.Model
                else RecoveryLimit.Unknown,
            )
        claudeUsageRegex.containsMatchIn(text) -> classifyClaudeUsageLimit(text)
        personal != null -> FailureClassification(FailureKind.Subscription, personal)
        text.contains("No model provider is available for this run", true) ->
            FailureClassification(FailureKind.Settings)
        text.contains("Provider not compatible", true) ||
            text.contains("Cannot continue session") ||
            text.contains("Invalid signature in thinking block") ->
            FailureClassification(FailureKind.NewChat)
        else -> FailureClassification(FailureKind.Unknown)
    }
}

private val claudeUsageRegex =
    Regex(
        "you(?:'|’)ve hit your (?:session|weekly|5[- ]hour|(?:opus|sonnet|haiku)(?:\\s+[\\w.-]+)?(?:\\s+weekly)?) limit\\b|\\bclaude(?: code)? (?:rate|usage) limit reached\\b",
        RegexOption.IGNORE_CASE,
    )

private val claudeHitModelLimitRegex =
    Regex(
        "you(?:'|’)ve hit your (?:opus|sonnet|haiku)(?:\\s+[\\w.-]+)?(?:\\s+weekly)? limit\\b",
        RegexOption.IGNORE_CASE,
    )

private val claudeModelWeeklyPhraseRegex =
    Regex(
        "\\b(?:opus|sonnet|haiku)(?:\\s+[\\w.-]+)?\\s+weekly\\s+limit\\b",
        RegexOption.IGNORE_CASE,
    )

private val claudeHitWeeklyLimitRegex =
    Regex("you(?:'|’)ve hit your weekly limit\\b", RegexOption.IGNORE_CASE)

private val claudeHitFiveHourLimitRegex =
    Regex("you(?:'|’)ve hit your (?:session|5[- ]hour) limit\\b", RegexOption.IGNORE_CASE)

private val claudeWeeklyWordRegex = Regex("\\bweekly\\b", RegexOption.IGNORE_CASE)

private val claudeFiveHourWordRegex = Regex("\\b(?:session|5[- ]hour)\\b", RegexOption.IGNORE_CASE)

private val claudeModelFamilyRegex = Regex("\\b(opus|sonnet|haiku)\\b", RegexOption.IGNORE_CASE)

private fun classifyClaudeUsageLimit(text: String): FailureClassification {
    val families = claudeModelFamilyRegex.findAll(text).map { it.value.lowercase() }.toSet()
    val hitModel = claudeHitModelLimitRegex.containsMatchIn(text)
    val hitWeekly = claudeHitWeeklyLimitRegex.containsMatchIn(text)
    val hitFiveHour = claudeHitFiveHourLimitRegex.containsMatchIn(text)
    val hitGeneral = hitWeekly || hitFiveHour
    if (hitModel || hitGeneral) {
        val limit =
            when {
                hitModel -> RecoveryLimit.Model
                hitWeekly -> RecoveryLimit.Weekly
                else -> RecoveryLimit.FiveHour
            }
        val limitModel = if (hitModel && !hitGeneral) families.singleOrNull() else null
        return FailureClassification(
            FailureKind.Usage,
            RecoveryFramework.Claude,
            limit,
            limitModel = limitModel,
        )
    }
    val hasGeneralWeekly =
        claudeWeeklyWordRegex.containsMatchIn(text.replace(claudeModelWeeklyPhraseRegex, " "))
    val hasFiveHour = claudeFiveHourWordRegex.containsMatchIn(text)
    val hasGeneralWord = hasGeneralWeekly || hasFiveHour
    val limit =
        when {
            families.isNotEmpty() -> RecoveryLimit.Model
            hasGeneralWeekly -> RecoveryLimit.Weekly
            hasFiveHour -> RecoveryLimit.FiveHour
            else -> RecoveryLimit.Unknown
        }
    val limitModel =
        if (limit == RecoveryLimit.Model && !hasGeneralWord) families.singleOrNull() else null
    return FailureClassification(
        FailureKind.Usage,
        RecoveryFramework.Claude,
        limit,
        limitModel = limitModel,
    )
}

internal fun legacyFailureReason(error: String): KnownRunFailureReason? =
    when (classifyOutputFailure(error, null).kind) {
        FailureKind.Timeout -> KnownRunFailureReason.EXECUTION_TIMEOUT
        FailureKind.Usage -> KnownRunFailureReason.USAGE_LIMIT
        FailureKind.Capacity -> KnownRunFailureReason.PROVIDER_OVERLOADED
        FailureKind.Unavailable -> KnownRunFailureReason.UNSUPPORTED_MODEL
        FailureKind.InputTooLarge -> KnownRunFailureReason.PROVIDER_IMAGE_TOO_LARGE
        FailureKind.Safety -> KnownRunFailureReason.SAFETY_POLICY_REFUSAL
        FailureKind.Billing ->
            KnownRunFailureReason.INSUFFICIENT_CREDITS.takeIf {
                error.trim().equals("insufficient_credits", ignoreCase = true)
            }
        else -> null
    }

private fun legacyProviderFailureReason(text: String): KnownRunFailureReason? {
    var start = -1
    var depth = 0
    var quoted = false
    var escaped = false
    for ((index, char) in text.withIndex()) {
        if (depth == 0) {
            if (char == '{') {
                start = index
                depth = 1
            }
            continue
        }
        if (quoted) {
            if (escaped) escaped = false
            else if (char == '\\') escaped = true else if (char == '"') quoted = false
        } else
            when (char) {
                '"' -> quoted = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        val objectValue =
                            try {
                                Json.parseToJsonElement(text.substring(start, index + 1))
                                    as? JsonObject
                            } catch (_: kotlinx.serialization.SerializationException) {
                                null
                            }
                        val error = objectValue?.get("error") as? JsonObject
                        if (
                            (error?.text("code") ?: error?.text("type")) ==
                                "content_policy_violation"
                        )
                            return KnownRunFailureReason.SAFETY_POLICY_REFUSAL
                        if (
                            error?.text("type") == "invalid_request_error" &&
                                Regex(
                                        "^The '[^']+' model is not supported when using Codex with a ChatGPT account\\.$",
                                    )
                                    .matches(error.text("message").orEmpty())
                        )
                            return KnownRunFailureReason.UNSUPPORTED_MODEL
                    }
                }
            }
    }
    return null
}
