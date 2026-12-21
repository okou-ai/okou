//! Provider evidence shared by the three terminal model-result boundaries.

use guest_contracts::diagnostics::FailureReason;
use serde_json::Value;

use crate::failure_patterns;

pub(crate) const PI_GENERIC_STREAM_ERROR: &str = "Provider finish_reason: error";

pub(crate) fn http_failure_reason(status: u16) -> Option<FailureReason> {
    match status {
        429 => Some(FailureReason::ProviderRateLimited),
        529 => Some(FailureReason::ProviderOverloaded),
        500..=599 => Some(FailureReason::ProviderServerError),
        _ => None,
    }
}

/// Only use on a terminal model error, not stderr, tool output, or assistant text.
pub(crate) fn provider_failure_reason(message: &str) -> Option<FailureReason> {
    let message = message.trim();
    envelope_failure_reason(message)
        .or_else(|| text_failure_reason(message))
        .or_else(|| {
            let normalized = message.to_ascii_lowercase();
            let detail = normalized
                .strip_prefix("api error: ")
                .or_else(|| normalized.strip_prefix("unexpected status "))?;
            let status = detail.split_whitespace().next()?.parse::<u16>().ok()?;
            http_failure_reason(status)
        })
}

fn text_failure_reason(message: &str) -> Option<FailureReason> {
    let normalized = message.trim().to_ascii_lowercase();
    let normalized = normalized
        .strip_prefix("codex error: ")
        .unwrap_or(&normalized);
    let queue_message = normalized.strip_prefix("error code ").unwrap_or(normalized);
    let queue_message = [
        "unknown: ",
        "server_error: ",
        "internal_server_error: ",
        "overloaded_error: ",
        "server_overloaded: ",
        "timeout: ",
    ]
    .iter()
    .find_map(|prefix| queue_message.strip_prefix(prefix))
    .unwrap_or(queue_message);
    if queue_message
        == "we were unable to start processing your request within the 900-second timeout limit. please try again later."
    {
        return Some(FailureReason::ProviderQueueTimeout);
    }
    // Match the same exact phrases after generic Responses SDK request wrappers.
    let semantic_message = normalized.strip_prefix("error code ").unwrap_or(normalized);
    let semantic_message = semantic_message
        .strip_prefix("unknown: ")
        .or_else(|| semantic_message.strip_prefix("invalid_request_error: "))
        .unwrap_or(normalized);
    if semantic_message == "downloaded image content cannot exceed 30mb" {
        return Some(FailureReason::ProviderImageTooLarge);
    }
    // Verification is unavailable, not an entitlement denial. Require the full
    // provider retry instruction at this terminal failed-result boundary.
    if semantic_message == "unable to verify model access right now. please retry." {
        return Some(FailureReason::ProviderServerError);
    }
    if is_request_processing_failure(semantic_message) {
        return Some(FailureReason::ProviderServerError);
    }
    if semantic_message == "our servers are currently overloaded. please try again later."
        || semantic_message == "selected model is at capacity. please try a different model."
    {
        return Some(FailureReason::ProviderOverloaded);
    }
    if semantic_message == "provider finish_reason: content_filter" || semantic_message.starts_with(
        "invalid prompt: your prompt was flagged as potentially violating our usage policy. please try again with a different prompt: ",
    ) || semantic_message.starts_with(
        "this content was flagged for possible biological risk. if this seems wrong, try rephrasing your request. we are continuously refining our work in detecting biological risk, and you can read more about our approach in our blog post: ",
    ) || is_daybreak_cyber_safety_refusal(semantic_message) {
        return Some(FailureReason::SafetyPolicyRefusal);
    }
    if normalized
        .strip_prefix("you've hit your ")
        .or_else(|| normalized.strip_prefix("you have hit your "))
        .is_some_and(|detail| {
            [
                "usage limit",
                "chatgpt usage limit",
                "session limit",
                "weekly limit",
            ]
            .iter()
            .any(|prefix| {
                detail.strip_prefix(prefix).is_some_and(|suffix| {
                    suffix
                        .chars()
                        .next()
                        .is_none_or(|c| !c.is_ascii_alphanumeric() && c != '_')
                })
            })
        })
    {
        return Some(FailureReason::UsageLimit);
    }
    if normalized == "your authentication token has expired. please try refreshing it."
        || normalized == "provided authentication token is expired."
    {
        return Some(FailureReason::InvalidCredentials);
    }
    if normalized == "terminated" || is_undici_connection_termination(normalized) {
        return Some(FailureReason::ResponseConnectionLost);
    }
    if normalized
        .strip_prefix("codex sse response ")
        .and_then(|detail| {
            detail
                .strip_prefix("headers timed out after ")
                .or_else(|| detail.strip_prefix("body timed out after "))
        })
        .and_then(|duration| duration.strip_suffix("ms"))
        .is_some_and(|duration| {
            !duration.is_empty() && duration.bytes().all(|byte| byte.is_ascii_digit())
        })
    {
        return Some(FailureReason::ProviderStreamTimeout);
    }

    let key_detail = normalized
        .split_once(' ')
        .filter(|(status, _)| status.len() == 3 && status.bytes().all(|byte| byte.is_ascii_digit()))
        .map_or(normalized, |(_, detail)| detail);
    if key_detail
        .strip_prefix("invalid_api_key")
        .is_some_and(|suffix| {
            suffix
                .chars()
                .next()
                .is_none_or(|c| !c.is_ascii_alphanumeric() && c != '_')
        })
        || normalized.starts_with("incorrect api key provided")
    {
        return Some(FailureReason::InvalidApiKey);
    }
    if normalized.starts_with("codex ran out of room in the model's context window.")
        && failure_patterns::is_codex_context_window_exceeded_message(normalized)
    {
        return Some(FailureReason::ContextWindowExceeded);
    }
    None
}

/// undici rejects a response body its connection cut off as `terminated`, and
/// Pi's public adapters append the deepest cause and code, e.g.
/// `terminated: other side closed (UND_ERR_SOCKET)`. Match only that complete
/// rendering of a connection cause, never prose that starts with "terminated".
fn is_undici_connection_termination(message: &str) -> bool {
    message.strip_prefix("terminated: ").is_some_and(|detail| {
        ["und_err_socket", "und_err_res_content_length_mismatch"]
            .iter()
            .any(|code| {
                detail
                    .strip_suffix(')')
                    .and_then(|detail| detail.strip_suffix(code))
                    .and_then(|detail| detail.strip_suffix(" ("))
                    .is_some_and(|cause| !cause.is_empty())
            })
    })
}

fn is_request_processing_failure(message: &str) -> bool {
    // Require the provider's complete retry/support instruction, not generic error prose.
    const PREFIX: &str = concat!(
        "an error occurred while processing your request. ",
        "you can retry your request, or contact us through our help center at help.openai.com if the error persists.",
    );
    let Some(suffix) = message.strip_prefix(PREFIX) else {
        return false;
    };
    suffix.is_empty()
        || suffix
            .strip_prefix(" please include the request id ")
            .and_then(|detail| detail.strip_suffix(" in your message."))
            .is_some_and(|request_id| {
                !request_id.is_empty() && !request_id.chars().any(char::is_whitespace)
            })
}

fn is_daybreak_cyber_safety_refusal(message: &str) -> bool {
    // The link is incidental; require the full provider prose on both sides.
    message
        .strip_prefix(concat!(
            "this content was flagged for possible cybersecurity risk. ",
            "if this seems wrong, try rephrasing your request. ",
            "if you’re doing authorized security work that requires more cyber permissive safeguards, apply for daybreak access via ",
        ))
        .and_then(|detail| detail.strip_suffix(" before retrying."))
        .is_some_and(|link| !link.is_empty() && !link.chars().any(char::is_whitespace))
}

fn envelope_failure_reason(message: &str) -> Option<FailureReason> {
    // The CLIs render upstream envelopes with a fixed error/status prefix.
    // Reject JSON quoted in unrelated prose and nested debug payloads.
    let start = message.find('{')?;
    let prefix = message[..start].trim().to_ascii_lowercase();
    if !(prefix.is_empty()
        || prefix == "codex error:"
        || prefix.strip_suffix(':').is_some_and(|status| {
            status.len() == 3 && status.bytes().all(|byte| byte.is_ascii_digit())
        })
        || is_sdk_error_prefix(&prefix)
        || prefix.starts_with("api error: ")
        || prefix.starts_with("unexpected status ")
        || prefix.split_whitespace().next().is_some_and(|status| {
            status.len() == 3 && status.bytes().all(|byte| byte.is_ascii_digit())
        }))
    {
        return None;
    }
    let (Some(value), _) = failure_patterns::parse_next_json_object(message, start)? else {
        return None;
    };
    let reason = provider_error_reason(&value)?;
    if reason == FailureReason::ProviderInsufficientCredits
        && !prefix.starts_with("api error: ")
        && !prefix.starts_with("unexpected status ")
    {
        return None;
    }
    Some(reason)
}

fn is_sdk_error_prefix(prefix: &str) -> bool {
    prefix
        .strip_prefix("openai api error (")
        .and_then(|status| status.strip_suffix("):"))
        .is_some_and(|status| status.len() == 3 && status.bytes().all(|byte| byte.is_ascii_digit()))
}

/// An upstream error object, distinct from the platform's string error envelope.
pub(crate) fn is_provider_balance_error(error: &Value) -> bool {
    const BILLING_CODES: &[&str] = &[
        "billing",
        "billing_error",
        "insufficient_quota",
        "payment_required",
        "billing_hard_limit_reached",
        "insufficient_credits",
    ];
    let code = error.get("code");
    let error_type = error.get("type").and_then(Value::as_str);
    [code.and_then(Value::as_str), error_type]
        .into_iter()
        .flatten()
        .any(|token| BILLING_CODES.contains(&token.to_ascii_lowercase().as_str()))
        || code.and_then(Value::as_u64) == Some(402)
        || (error_type == Some("invalid_request_error")
            && error
                .get("message")
                .and_then(Value::as_str)
                .is_some_and(|message| {
                    message
                        .to_ascii_lowercase()
                        .starts_with("your credit balance is too low to access the anthropic api.")
                }))
}

/// Classify a provider's error object before a CLI projection drops its code.
pub(crate) fn provider_error_reason(value: &Value) -> Option<FailureReason> {
    let error = value
        .get("error")
        .filter(|error| error.is_object())
        .unwrap_or(value);
    // Pi synthesizes only this message when a failed choice has no error detail.
    if value.get("native_finish_reason").and_then(Value::as_str) == Some("SAFETY")
        && error.get("message").and_then(Value::as_str) == Some(PI_GENERIC_STREAM_ERROR)
        && error.as_object().is_some_and(|fields| fields.len() == 1)
    {
        return Some(FailureReason::SafetyPolicyRefusal);
    }
    if error.get("error").and_then(Value::as_str) == Some("insufficient_credits") {
        return Some(FailureReason::InsufficientCredits);
    }
    if is_provider_balance_error(error) {
        return Some(FailureReason::ProviderInsufficientCredits);
    }
    if (error.get("error").and_then(Value::as_str) == Some("TOKEN_REFRESH_FAILED")
        || error.get("code").and_then(Value::as_str) == Some("TOKEN_REFRESH_FAILED"))
        && error.get("failureReason").and_then(Value::as_str) == Some("reconnect_required")
        && failure_patterns::has_exact_codex_oauth_connector(error)
    {
        return Some(FailureReason::ReconnectRequired);
    }
    let code = error
        .get("code")
        .and_then(Value::as_str)
        .or_else(|| error.get("type").and_then(Value::as_str));
    if matches!(
        code,
        None | Some(
            "overloaded_error" | "server_overloaded" | "server_error" | "internal_server_error"
        )
    ) && !(code.is_none() && is_provider_content_policy_refusal(error))
        && error
            .get("message")
            .and_then(Value::as_str)
            .and_then(text_failure_reason)
            == Some(FailureReason::ProviderQueueTimeout)
    {
        return Some(FailureReason::ProviderQueueTimeout);
    }
    match code {
        Some("invalid_api_key") => Some(FailureReason::InvalidApiKey),
        Some("authentication_error") => Some(FailureReason::InvalidCredentials),
        Some("context_length_exceeded" | "context_window_exceeded" | "prompt_too_long") => {
            Some(FailureReason::ContextWindowExceeded)
        }
        Some("rate_limit_exceeded" | "rate_limit_error") => {
            Some(FailureReason::ProviderRateLimited)
        }
        Some("overloaded_error" | "server_overloaded") => Some(FailureReason::ProviderOverloaded),
        Some("server_error" | "internal_server_error") => Some(FailureReason::ProviderServerError),
        Some("usage_limit_reached" | "usage_not_included") => Some(FailureReason::UsageLimit),
        Some("content_policy_violation") => Some(FailureReason::SafetyPolicyRefusal),
        Some("model_not_found" | "unsupported_model") => Some(FailureReason::UnsupportedModel),
        _ if is_provider_model_restriction(error) => Some(FailureReason::ProviderModelRestricted),
        Some("invalid_request_error")
            if error
                .get("message")
                .and_then(Value::as_str)
                .is_some_and(is_prompt_too_long) =>
        {
            Some(FailureReason::ContextWindowExceeded)
        }
        Some("invalid_request_error")
            if failure_patterns::is_content_policy_rejection_error(error) =>
        {
            Some(FailureReason::SafetyPolicyRefusal)
        }
        _ if is_provider_content_policy_refusal(error) => Some(FailureReason::SafetyPolicyRefusal),
        _ => error
            .get("message")
            .and_then(Value::as_str)
            .and_then(text_failure_reason)
            .or_else(|| {
                error
                    .get("code")
                    .and_then(Value::as_u64)
                    .and_then(|code| u16::try_from(code).ok())
                    .and_then(http_failure_reason)
            }),
    }
}

fn is_provider_content_policy_refusal(error: &Value) -> bool {
    if let Some(error_type) = error
        .get("metadata")
        .and_then(Value::as_object)
        .and_then(|metadata| metadata.get("error_type"))
        .and_then(Value::as_str)
    {
        return matches!(error_type, "content_policy_violation" | "refusal");
    }
    // OpenRouter types `error.metadata` as optional, and pre-rollout Pi runtimes
    // stripped metadata before projecting stream errors. Keep the exact observed
    // numeric-403 refusal messages only when `metadata.error_type` is absent;
    // remove once production confirms `metadata.error_type` coverage and older
    // Pi runtimes have drained.
    error.get("code").and_then(Value::as_f64) == Some(403.0)
        && matches!(
            error.get("message").and_then(Value::as_str),
            Some(
                "Output data may contain inappropriate content."
                    | "SAFETY"
                    | "Gemini blocked the request: SAFETY. The prompt is blocked due to safety"
            )
        )
}

fn is_provider_model_restriction(error: &Value) -> bool {
    if error.get("code").and_then(Value::as_f64) != Some(404.0) {
        return false;
    }
    let Some(metadata) = error.get("metadata") else {
        return false;
    };
    let Some(input_count) = metadata
        .get("input_endpoint_count")
        .and_then(Value::as_f64)
        .filter(|count| *count > 0.0 && count.fract() == 0.0)
    else {
        return false;
    };
    metadata
        .get("ineligibility_reasons")
        .and_then(Value::as_array)
        .is_some_and(|reasons| {
            reasons.iter().any(|reason| {
                reason.get("reason").and_then(Value::as_str) == Some("model-ignored-by-guardrail")
                    && reason.get("endpoint_count").and_then(Value::as_f64) == Some(input_count)
            })
        })
}

fn is_prompt_too_long(message: &str) -> bool {
    let message = message.to_ascii_lowercase();
    let Some(counts) = message
        .strip_prefix("prompt is too long: ")
        .and_then(|s| s.strip_suffix(" maximum"))
    else {
        return false;
    };
    counts
        .split_once(" tokens > ")
        .or_else(|| counts.split_once(" token > "))
        .is_some_and(|(actual, maximum)| {
            !actual.is_empty()
                && !maximum.is_empty()
                && actual
                    .bytes()
                    .chain(maximum.bytes())
                    .all(|byte| byte.is_ascii_digit())
        })
}
