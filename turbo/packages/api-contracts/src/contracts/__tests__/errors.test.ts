import { describe, expect, it } from "vitest";

import {
  CLAUDE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE,
  CHAT_RUN_CODEX_ACCESS_PROGRAM_UNAVAILABLE_MESSAGE,
  CHAT_RUN_CONTENT_POLICY_REJECTED_MESSAGE,
  CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE,
  CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE,
  CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
  CHAT_RUN_USAGE_LIMIT_MESSAGE,
  CHAT_RUN_UNSUPPORTED_MODEL_MESSAGE,
  GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE,
  formatReplacementSubscriptionRequiredMessage,
  formatRunErrorForExternalSurface,
  formatRunFailureForExternalSurface,
  formatChatRunFailure,
  formatPersonalSubscriptionUsageLimitForExternalSurface,
  getCodexChatGptAccountUnsupportedModel,
  INSUFFICIENT_CREDITS_ASK_ADMIN_MESSAGE,
  isActionableRunError,
  isAgentExecutionTimeoutRunError,
  isCodexChatGptAccountUnsupportedModelRunError,
  isGenericRunErrorForDisplay,
} from "../errors";

const SHORT_CLAUDE_OAUTH_REVOCATION =
  "Failed to authenticate: OAuth token revoked. Please log in again or contact your administrator.";
const CLAUDE_OAUTH_REVOCATION_WITH_SETUP =
  "Failed to authenticate: OAuth token revoked. Set CLAUDE_CODE_OAUTH_TOKEN to a new token from `claude setup-token`, or unset it and run `claude auth login`.";

describe("structured client failure copy", () => {
  it.each([
    [undefined, CHAT_RUN_TRANSIENT_ERROR_MESSAGE],
    ["future_reason", CHAT_RUN_TRANSIENT_ERROR_MESSAGE],
    ["usage_limit", CHAT_RUN_USAGE_LIMIT_MESSAGE],
    ["unsupported_model", CHAT_RUN_UNSUPPORTED_MODEL_MESSAGE],
    ["execution_timeout", CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE],
  ] as const)(
    "presents %s without accepting diagnostic text",
    (failureReason, expected) => {
      expect(formatRunFailureForExternalSurface({ failureReason })).toBe(
        expected,
      );
    },
  );

  it("guides Google verification using only the historical failure reason", () => {
    const message = formatChatRunFailure(
      "google_account_verification_required",
    );
    expect(message).toBe(
      "Open Antigravity with the same Google account to verify it, then try again.",
    );
    expect(isGenericRunErrorForDisplay(message)).toBe(false);
  });

  it("preserves the existing API formatter's actionable usage-limit text", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "Cannot continue session with this provider",
        failureReason: "usage_limit",
      }),
    ).toBe("Cannot continue session with this provider");
  });

  it("uses public chat balance causes while masking platform-owned balance details", () => {
    expect(formatChatRunFailure("provider_insufficient_credits")).toBe(
      "Your connected subscription account has insufficient balance.",
    );
    expect(
      formatRunFailureForExternalSurface({
        failureReason: "provider_insufficient_credits",
        modelProviderType: "built-in",
      }),
    ).toBe("The current model is unavailable.");
  });
});

describe("formatRunErrorForExternalSurface", () => {
  it("shows account-verification guidance without leaking the personal portal link", () => {
    const message = formatRunErrorForExternalSurface({
      code: "UNKNOWN",
      message:
        "API Error: Your account can't receive replies from Claude right now. You can find the next step in the Anthropic Verification Portal: https://example.invalid/verification?token=private-verification-token",
      failureReason: "account_verification_required",
      framework: "claude-code",
      modelProviderType: "claude-code-oauth-token",
      claudeCodeCredentialRecovery: {
        modelProviderType: "claude-code-oauth-token",
        modelProvidersUrl: "https://example.invalid/?settings=model",
      },
    });

    expect(message).toBe(CLAUDE_ACCOUNT_VERIFICATION_REQUIRED_MESSAGE);
    expect(message).not.toContain("https://");
    expect(isGenericRunErrorForDisplay(message)).toBe(false);
  });
  it.each(["built-in", "openrouter-codex"] as const)(
    "presents model restrictions as unavailable for %s without exposing provider configuration",
    (modelProviderType) => {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message:
            "private provider diagnostic https://example.invalid/settings",
          failureReason: "provider_model_restricted",
          modelProviderType,
        }),
      ).toBe("The current model is unavailable.");
    },
  );
  it.each([
    ["usage_limit", CHAT_RUN_USAGE_LIMIT_MESSAGE],
    ["unsupported_model", CHAT_RUN_UNSUPPORTED_MODEL_MESSAGE],
    ["provider_bad_request", CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE],
  ] as const)(
    "renders actionable %s copy without exposing provider diagnostics",
    (failureReason, expected) => {
      for (const message of ["private upstream diagnostic"]) {
        expect(
          formatRunErrorForExternalSurface({
            code: "UNKNOWN",
            message,
            failureReason,
          }),
        ).toBe(expected);
      }
    },
  );
  it.each(["claude-code-oauth-token", "built-in"] as const)(
    "keeps platform credit rejection actionable when the run uses %s",
    (modelProviderType) => {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: "Insufficient vm0 credits",
          failureReason: "insufficient_credits",
          modelProviderType,
        }),
      ).toBe("insufficient_credits");
    },
  );

  it.each([
    [
      "claude-code-oauth-token",
      "Your connected subscription account has insufficient balance.",
    ],
    ["built-in", "The current model is unavailable."],
    [null, "The current model is unavailable."],
  ] as const)(
    "presents upstream balance according to persisted provider %s",
    (modelProviderType, expected) => {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: "Credit balance is too low",
          failureReason: "provider_insufficient_credits",
          modelProviderType,
          framework: "claude-code",
        }),
      ).toBe(expected);
    },
  );

  it("presents built-in balance as unavailable while retaining the provider failure reason", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "private platform billing detail",
        failureReason: "provider_insufficient_credits",
        modelProviderType: "built-in",
      }),
    ).toBe("The current model is unavailable.");
  });

  it.each([
    "The tool said Credit balance is too low",
    "Credit balance is too low for this example",
    "API Error: 402 Payment required",
  ])("does not turn ambiguous text into a balance decision: %s", (message) => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message,
        modelProviderType: "claude-code-oauth-token",
        framework: "claude-code",
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
  });

  it("preserves unknown reason precedence over untrusted balance words", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "Credit balance is too low",
        failureReason: "future_reason",
        framework: "claude-code",
        modelProviderType: "claude-code-oauth-token",
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
  });
  it("preserves allowlisted run errors like Web chat", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "NO_MODEL_PROVIDER",
        message: "No model provider is available for this run",
      }),
    ).toBe("No model provider is available for this run");
  });

  it("preserves non-guidance allowlisted run errors", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "Cannot continue session with this provider",
      }),
    ).toBe("Cannot continue session with this provider");
  });

  it.each([
    "Agent execution timed out after 7200 seconds",
    "Agent execution timed out after 1 seconds",
  ])("shows controlled execution timeout errors safely: %s", (error) => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: error,
      }),
    ).toBe(CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE);
    expect(isAgentExecutionTimeoutRunError(error)).toBe(true);
    expect(isActionableRunError(error)).toBe(true);
    expect(isGenericRunErrorForDisplay(error)).toBe(false);
  });

  it.each(["Codex", "Claude", "Google AI"] as const)(
    "keeps the %s replacement subscription message actionable",
    (subscriptionLabel) => {
      const message = formatReplacementSubscriptionRequiredMessage({
        replacedModelLabel: "GPT 5.6 Terra",
        successorLabel: "GPT 6 Luna",
        subscriptionLabel,
      });
      expect(message).toBe(
        `GPT 5.6 Terra was replaced by GPT 6 Luna, which requires a ${subscriptionLabel} subscription. Select Okou or connect your ${subscriptionLabel} subscription.`,
      );
      expect(isActionableRunError(message)).toBe(true);
    },
  );

  it("uses the structured timeout reason instead of untrusted error text", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "Contradictory runner failure",
        failureReason: "execution_timeout",
      }),
    ).toBe(CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE);
  });

  it.each(["claude-code", "codex", null, undefined] as const)(
    "offers manual continuation for the structured output limit with framework %s",
    (framework) => {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: "private upstream diagnostic",
          failureReason: "output_token_limit",
          framework,
        }),
      ).toBe(
        "The model reached its output limit before finishing. Ask it to continue from where it stopped.",
      );
    },
  );

  it.each([
    undefined,
    "response_connection_lost",
    "context_window_exceeded",
    "future_reason",
  ] as const)(
    "does not infer continuation guidance from output-limit text with reason %s",
    (failureReason) => {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message:
            "stream disconnected before completion: Incomplete response returned, reason: max_output_tokens",
          failureReason,
          framework: "codex",
        }),
      ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    },
  );

  it("replaces a content-policy refusal with non-retry guidance", () => {
    const formatted = formatRunErrorForExternalSurface({
      code: "UNKNOWN",
      message:
        '{"error":{"message":"Content Exists Risk","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}',
      failureReason: "safety_policy_refusal",
      framework: "codex",
    });

    expect(formatted).toBe(CHAT_RUN_CONTENT_POLICY_REJECTED_MESSAGE);
    // The rejection is deterministic, so the copy must not invite a retry and
    // must not echo the raw provider envelope back to the user.
    expect(formatted).not.toContain("try again later");
    expect(formatted).not.toContain("Content Exists Risk");
  });

  it("explains a Codex access-program mismatch without exposing or mislabeling it", () => {
    const rawError = JSON.stringify({
      type: "invalid_request_error",
      code: "unsupported_parameter",
      message:
        "The access_programs parameter is not enabled for this organization.",
      param: "access_programs.cyber",
    });
    const formatted = formatRunErrorForExternalSurface({
      code: "UNKNOWN",
      message: rawError,
      failureReason: "codex_access_program_unavailable",
      framework: "codex",
    });

    expect(formatted).toBe(CHAT_RUN_CODEX_ACCESS_PROGRAM_UNAVAILABLE_MESSAGE);
    expect(formatted).not.toContain(rawError);
    expect(formatted).not.toContain("unsupported model");
    expect(formatted).not.toContain("content safety");
    expect(formatted).not.toContain("obtain");
  });

  it("keeps an unclassified provider envelope on the generic message", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message:
          '{"error":{"message":"Invalid Format","type":"invalid_request_error","param":null,"code":"invalid_request_error"}}',
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
  });

  it("preserves controlled provider-error guidance on text-only surfaces", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE,
      }),
    ).toBe(CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE);
    expect(
      isGenericRunErrorForDisplay(CHAT_RUN_PROVIDER_BAD_REQUEST_MESSAGE),
    ).toBe(false);
  });

  it("does not infer provider-error guidance from an unclassified opaque400", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: '{"detail":"Bad Request"}',
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
  });

  it("keeps the canonical execution timeout message stable", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE,
      }),
    ).toBe(CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE);
    expect(
      isAgentExecutionTimeoutRunError(CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE),
    ).toBe(true);
  });

  it.each([
    "Agent execution timed out",
    "Agent execution timed out after 0 seconds",
    "Agent execution timed out after 7200 milliseconds",
    "Agent execution timed out after 7200 seconds while finalizing",
    "Sandbox execution timed out after 7200 seconds",
    "Execution: Agent execution timed out after 7200 seconds",
    "execution:  Agent execution timed out after 7200 seconds",
  ])("keeps unrelated execution timeout text generic: %s", (error) => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: error,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isAgentExecutionTimeoutRunError(error)).toBe(false);
    expect(isActionableRunError(error)).toBe(false);
    expect(isGenericRunErrorForDisplay(error)).toBe(true);
  });

  it("appends Add credits link for admins on insufficient credits", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "INSUFFICIENT_CREDITS",
        message: "Insufficient credits. Please add credits to continue.",
        insufficientCredits: {
          canManageBilling: true,
          addCreditsUrl:
            "https://app.example.test/?settings=billing&billingView=credits",
        },
      }),
    ).toBe(
      "Insufficient credits. Please add credits to continue.\n\nAdd credits: https://app.example.test/?settings=billing&billingView=credits",
    );
  });

  it("asks non-admins to contact an admin on insufficient credits", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "INSUFFICIENT_CREDITS",
        message: "Insufficient credits. Please add credits to continue.",
        insufficientCredits: {
          canManageBilling: false,
          addCreditsUrl:
            "https://app.example.test/?settings=billing&billingView=credits",
        },
      }),
    ).toBe(INSUFFICIENT_CREDITS_ASK_ADMIN_MESSAGE);
  });

  it("appends Compare plans link when the plan cannot buy credits", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "INSUFFICIENT_CREDITS",
        message: "Insufficient credits. Please add credits to continue.",
        insufficientCredits: {
          canManageBilling: true,
          comparePlansUrl:
            "https://app.example.test/?settings=billing&billingView=plans",
        },
      }),
    ).toBe(
      "Insufficient credits. Please add credits to continue.\n\nCompare plans: https://app.example.test/?settings=billing&billingView=plans",
    );
  });

  it.each([undefined, "usage_limit"] as const)(
    "shows Codex usage limit errors verbatim with reason %s",
    (failureReason) => {
      const codexUsageLimit =
        "You've hit your usage limit. Visit https://chatgpt.com/codex/settings/usage to purchase more credits or try again at 6:17 AM.";
      const formatted = formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: codexUsageLimit,
        failureReason,
      });
      expect(formatted).toBe(codexUsageLimit);
      expect(formatted).not.toContain("switch to another model");
    },
  );

  it.each([undefined, "usage_limit"] as const)(
    "shows Claude session limit errors verbatim with reason %s",
    (failureReason) => {
      const sessionLimit =
        "You've hit your session limit · resets 12:50pm (Asia/Shanghai)";
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: sessionLimit,
          failureReason,
        }),
      ).toBe(sessionLimit);
    },
  );

  it.each([undefined, "usage_limit"] as const)(
    "shows Claude weekly limit errors verbatim with reason %s",
    (failureReason) => {
      const weeklyLimit =
        "You've hit your weekly limit · resets 10am (Asia/Shanghai)";
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: weeklyLimit,
          failureReason,
        }),
      ).toBe(weeklyLimit);
    },
  );

  it.each([undefined, "usage_limit"] as const)(
    "shows raw Claude five-hour limit reset messages verbatim with reason %s",
    (failureReason) => {
      for (const message of [
        "You've hit your 5-hour limit · resets 1:50am (Asia/Shanghai)",
        "You've hit your five-hour limit · resets 1:50am (Asia/Shanghai)",
      ]) {
        expect(
          formatRunErrorForExternalSurface({
            code: "UNKNOWN",
            message,
            failureReason,
          }),
        ).toBe(message);
        expect(isActionableRunError(message)).toBe(true);
        expect(isGenericRunErrorForDisplay(message)).toBe(false);
      }
    },
  );

  it.each([
    "Tool output: You've hit your 5-hour limit · resets 1:50am (Asia/Shanghai)",
    "You've hit your 5-hour limit while loading a local file.",
  ])("keeps unrelated five-hour limit text generic: %s", (message) => {
    expect(formatRunErrorForExternalSurface({ code: "UNKNOWN", message })).toBe(
      CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
    );
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message,
        failureReason: "usage_limit",
      }),
    ).toBe(CHAT_RUN_USAGE_LIMIT_MESSAGE);
  });

  it("shows Claude Code five-hour rate limit errors verbatim", () => {
    const rateLimit =
      "Claude Code rate limit reached. Your 5-hour limit has been reached; resets 12:50pm (Asia/Shanghai).";
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rateLimit,
      }),
    ).toBe(rateLimit);
    expect(isActionableRunError(rateLimit)).toBe(true);
    expect(isGenericRunErrorForDisplay(rateLimit)).toBe(false);
  });

  it("keeps unrelated rate limit errors generic", () => {
    const unrelatedRateLimit =
      "GitHub API rate limit exceeded while fetching repository context.";
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: unrelatedRateLimit,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(unrelatedRateLimit)).toBe(false);
    expect(isGenericRunErrorForDisplay(unrelatedRateLimit)).toBe(true);
  });

  it("shows Codex model capacity errors verbatim", () => {
    const modelCapacity =
      "Selected model is at capacity. Please try a different model.";
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: modelCapacity,
      }),
    ).toBe(modelCapacity);
    expect(isActionableRunError(modelCapacity)).toBe(true);
    expect(isGenericRunErrorForDisplay(modelCapacity)).toBe(false);
  });

  it("shows friendly Claude overload guidance with the provided model label", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message:
          "API Error: 529 Overloaded. This is a server-side issue, usually temporary - try again in a moment. If it persists, check https://status.claude.com.",
        selectedModelLabel: "Claude Sonnet 5.5",
      }),
    ).toBe(
      "Claude Sonnet 5.5 is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
  });

  it("shows the provided model label for structured Claude overload failures", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "private upstream diagnostic",
        failureReason: "provider_overloaded",
        framework: "claude-code",
        selectedModelLabel: "Claude Fable 5.1",
      }),
    ).toBe(
      "Claude Fable 5.1 is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
  });

  it("shows fallback Claude overload guidance when no selected model is available", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message:
          'API Error: 529 {"type":"error","error":{"type":"overloaded_error","message":"The service is overloaded"}}',
      }),
    ).toBe(
      "Claude Model is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
  });

  it("shows friendly Claude overload guidance for repeated 529 errors", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message:
          "API Error: Repeated 529 Overloaded errors. The API is at capacity - this is usually temporary.",
        selectedModelLabel: "Claude Opus 5.5",
      }),
    ).toBe(
      "Claude Opus 5.5 is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
  });

  it("keeps unrelated Claude 529 text generic", () => {
    for (const rawRunError of [
      "API Error: 529 upstream failed",
      "API Error: 529 not overloaded",
      "API Error: 529 overloadedness check failed",
      'API Error: 529 {"type":"error","error":{"type":"not_overloaded_error"}}',
      "API Error: 503 Overloaded",
    ]) {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: rawRunError,
          selectedModelLabel: "Claude Sonnet 5.5",
        }),
      ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    }
  });

  it.each([undefined, "unsupported_model"] as const)(
    "shows Codex ChatGPT account model support errors verbatim with reason %s",
    (failureReason) => {
      const unsupportedModel =
        '{"type":"error","status":400,"error":{"type":"invalid_request_error","message":"The \'gpt-5.6-sol\' model is not supported when using Codex with a ChatGPT account."}}';
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: unsupportedModel,
          failureReason,
        }),
      ).toBe(unsupportedModel);
      expect(isActionableRunError(unsupportedModel)).toBe(true);
      expect(
        isCodexChatGptAccountUnsupportedModelRunError(unsupportedModel),
      ).toBe(true);
      expect(getCodexChatGptAccountUnsupportedModel(unsupportedModel)).toBe(
        "gpt-5.6-sol",
      );
      expect(isGenericRunErrorForDisplay(unsupportedModel)).toBe(false);
    },
  );

  it("keeps near-miss unsupported-model errors generic", () => {
    const message =
      "The 'gpt-5.6-sol' model is not supported when using Codex with a ChatGPT account.";
    const nearMisses = [
      message,
      JSON.stringify({
        type: "error",
        status: 401,
        error: { type: "invalid_request_error", message },
      }),
      JSON.stringify({
        type: "error",
        status: 400,
        error: { type: "authentication_error", message },
      }),
      JSON.stringify({
        type: "error",
        status: 400,
        error: {
          type: "invalid_request_error",
          message: "The 'gpt-5.6-sol' model is not supported by this API key.",
        },
      }),
    ];

    for (const nearMiss of nearMisses) {
      expect(isCodexChatGptAccountUnsupportedModelRunError(nearMiss)).toBe(
        false,
      );
      expect(getCodexChatGptAccountUnsupportedModel(nearMiss)).toBeUndefined();
      expect(isActionableRunError(nearMiss)).toBe(false);
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: nearMiss,
        }),
      ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    }
  });

  it.each([
    "Failed to authenticate. API Error: 401 Invalid authentication credentials",
    "Failed to authenticate. API Error: 401 OAuth access token is invalid.",
    "Failed to authenticate. API Error: 401 OAuth access token has been revoked.",
    SHORT_CLAUDE_OAUTH_REVOCATION,
    CLAUDE_OAUTH_REVOCATION_WITH_SETUP,
  ])("shows Claude Code subscription reconnect guidance for %s", (message) => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message,
        claudeCodeCredentialRecovery: {
          modelProviderType: "claude-code-oauth-token",
          modelProvidersUrl: "https://app.example.test/?settings=model",
        },
      }),
    ).toBe(
      "Claude Code subscription authentication failed. Reconnect Claude Code in Settings > Models, then retry.\n\nReconnect Claude Code: https://app.example.test/?settings=model",
    );
  });

  it.each([undefined, "codex-oauth-token", "built-in"] as const)(
    "keeps Claude OAuth revocation generic for provider %s",
    (modelProviderType) => {
      for (const message of [
        SHORT_CLAUDE_OAUTH_REVOCATION,
        CLAUDE_OAUTH_REVOCATION_WITH_SETUP,
      ]) {
        expect(
          formatRunErrorForExternalSurface({
            code: "UNKNOWN",
            message,
            claudeCodeCredentialRecovery:
              modelProviderType === undefined
                ? undefined
                : { modelProviderType, modelProvidersUrl: undefined },
          }),
        ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
      }
    },
  );

  it.each([
    [
      "reconnect_required",
      "Claude Code subscription authentication failed. Reconnect Claude Code in Settings > Models, then retry.",
    ],
    ["future_reason", CHAT_RUN_TRANSIENT_ERROR_MESSAGE],
  ] as const)(
    "preserves structured %s precedence over short OAuth revocation text",
    (failureReason, expected) => {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: SHORT_CLAUDE_OAUTH_REVOCATION,
          failureReason,
          claudeCodeCredentialRecovery: {
            modelProviderType: "claude-code-oauth-token",
            modelProvidersUrl: undefined,
          },
        }),
      ).toBe(expected);
    },
  );

  it.each([
    `The tool printed: ${SHORT_CLAUDE_OAUTH_REVOCATION}`,
    `${SHORT_CLAUDE_OAUTH_REVOCATION} This is quoted tool output.`,
    `The tool printed: ${CLAUDE_OAUTH_REVOCATION_WITH_SETUP}`,
    `${CLAUDE_OAUTH_REVOCATION_WITH_SETUP} This is quoted tool output.`,
    "Failed to authenticate: OAuth token revoked.",
  ])("keeps unverified OAuth revocation text generic: %s", (message) => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message,
        claudeCodeCredentialRecovery: {
          modelProviderType: "claude-code-oauth-token",
          modelProvidersUrl: undefined,
        },
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
  });

  it("keeps upstream 401s generic without Claude Code provider context", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message:
          "Failed to authenticate. API Error: 401 Invalid authentication credentials",
        claudeCodeCredentialRecovery: {
          modelProviderType: "codex-oauth-token",
          modelProvidersUrl: "https://app.example.test/?settings=model",
        },
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
  });

  it("shows Claude Consumer Terms guidance without provider context", () => {
    const rawRunError =
      "API Error: 400 We've updated our Consumer Terms and Privacy Policy. You'll need to accept them in claude.ai with the email in /status to continue.";
    const expectedMessage =
      "Claude Code requires acceptance of updated Consumer Terms and Privacy Policy. Sign in to https://claude.ai with the Claude account connected in Settings > Models, accept the updated terms and policy, then retry.";

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(expectedMessage);
    expect(isActionableRunError(rawRunError)).toBe(true);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(false);
    expect(isActionableRunError(expectedMessage)).toBe(true);
    expect(isGenericRunErrorForDisplay(expectedMessage)).toBe(false);
  });

  it("appends the model settings link to Claude Consumer Terms guidance", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message:
          "api error: 400 PLEASE ACCEPT the updated PRIVACY POLICY and CONSUMER TERMS at CLAUDE.AI before continuing.",
        claudeCodeCredentialRecovery: {
          modelProviderType: "claude-code-oauth-token",
          modelProvidersUrl: "https://app.example.test/?settings=model",
        },
      }),
    ).toBe(
      "Claude Code requires acceptance of updated Consumer Terms and Privacy Policy. Sign in to https://claude.ai with the Claude account connected in Settings > Models, accept the updated terms and policy, then retry.\n\nOpen model settings: https://app.example.test/?settings=model",
    );
  });

  it("keeps incomplete Claude Consumer Terms messages generic", () => {
    for (const rawRunError of [
      "We've updated our Consumer Terms and Privacy Policy. Accept them in claude.ai.",
      "API Error: 400 We've updated our Service Terms and Privacy Policy. Accept them in claude.ai.",
      "API Error: 400 We've updated our Consumer Terms. Accept them in claude.ai.",
      "API Error: 400 We've updated our Consumer Terms and Privacy Policy. Review them in claude.ai.",
      "API Error: 400 We've updated our Consumer Terms and Privacy Policy. Accept them to continue.",
      "API Error: 400 request rejected by the provider",
      "API Error: 400-error Consumer Terms and Privacy Policy must be accepted at claude.ai.",
      "API Error: 4000 Consumer Terms and Privacy Policy must be accepted at claude.ai.",
      "Failed to authenticate. API Error: 401 Invalid authentication credentials",
      "API Error: 529 upstream failed",
    ]) {
      expect(
        formatRunErrorForExternalSurface({
          code: "UNKNOWN",
          message: rawRunError,
        }),
      ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
      expect(isActionableRunError(rawRunError)).toBe(false);
      expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
    }
  });

  it("keeps unrelated Claude limit errors generic", () => {
    const unrelatedClaudeLimit =
      "Claude process memory limit reached while preparing the sandbox.";
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: unrelatedClaudeLimit,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(unrelatedClaudeLimit)).toBe(false);
    expect(isGenericRunErrorForDisplay(unrelatedClaudeLimit)).toBe(true);
  });

  it("falls back to the Web generic message for unallowlisted errors", () => {
    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: "Something failed",
      }),
    ).toBe("Oops, something went wrong. Please try again later.");
  });

  it("shows reconnect guidance for Codex OAuth reconnect-required refresh failures", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: codex-oauth-token. The connector may need to be reconnected.","permission":"model-provider:codex-oauth-token","base":"https://chatgpt.com/backend-api/codex","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses';
    const expectedMessage =
      "ChatGPT session needs reconnection. Reconnect ChatGPT (Codex) in Settings > Models, then retry.";

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(expectedMessage);
    expect(isActionableRunError(rawRunError)).toBe(true);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(false);
    expect(isActionableRunError(expectedMessage)).toBe(true);
    expect(isGenericRunErrorForDisplay(expectedMessage)).toBe(false);
  });

  it("ignores braces after the embedded reconnect-required error body", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Refresh failed for {codex} token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/{response_id}';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(
      "ChatGPT session needs reconnection. Reconnect ChatGPT (Codex) in Settings > Models, then retry.",
    );
    expect(isActionableRunError(rawRunError)).toBe(true);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(false);
  });

  it("skips unrelated objects before the reconnect-required error body", () => {
    const rawRunError =
      'request metadata {"traceId":"abc","status":502}: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: codex-oauth-token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(
      "ChatGPT session needs reconnection. Reconnect ChatGPT (Codex) in Settings > Models, then retry.",
    );
    expect(isActionableRunError(rawRunError)).toBe(true);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(false);
  });

  it("skips non-JSON brace templates before the reconnect-required error body", () => {
    const rawRunError =
      'request template {response_id: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: codex-oauth-token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(
      "ChatGPT session needs reconnection. Reconnect ChatGPT (Codex) in Settings > Models, then retry.",
    );
    expect(isActionableRunError(rawRunError)).toBe(true);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(false);
  });

  it("shows reconnect guidance for firewall auth API error envelopes", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":{"message":"Access token expired and refresh failed for: codex-oauth-token.","code":"TOKEN_REFRESH_FAILED","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}}';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(
      "ChatGPT session needs reconnection. Reconnect ChatGPT (Codex) in Settings > Models, then retry.",
    );
    expect(isActionableRunError(rawRunError)).toBe(true);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(false);
  });

  it("does not match nested debug objects inside unrelated error bodies", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"SOMETHING_ELSE","debug":{"error":"TOKEN_REFRESH_FAILED","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}}';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("does not match nested debug objects inside unrelated metadata bodies", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"traceId":"abc","debug":{"error":"TOKEN_REFRESH_FAILED","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}}';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("does not match nested debug objects inside incomplete JSON-looking bodies", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"traceId":"abc","debug":{"error":"TOKEN_REFRESH_FAILED","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("keeps upstream Codex token refresh failures generic", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token refresh failed for: codex-oauth-token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"upstream_provider"}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("does not show reconnect guidance when upstream provider marker is present", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token refresh failed for: codex-oauth-token after reconnect_required state.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"upstream_provider"}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("requires reconnect-required to be the failure reason field", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token refresh failed for: codex-oauth-token after reconnect_required state.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"]}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("requires token refresh failed to be the error code field", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"SOMETHING_ELSE","message":"TOKEN_REFRESH_FAILED for codex-oauth-token.","permission":"model-provider:codex-oauth-token","connectors":["codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("keeps non-Codex token refresh failures generic", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: test-subdomain.","permission":"connector:test-subdomain","connectors":["test-subdomain"],"failureReason":"reconnect_required"}, url: https://example.example.com/api/v2/tickets';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });

  it("keeps mixed connector token refresh failures generic", () => {
    const rawRunError =
      'unexpected status 502 Bad Gateway: {"error":"TOKEN_REFRESH_FAILED","message":"Access token expired and refresh failed for: notion, codex-oauth-token. The connector may need to be reconnected.","connectors":["notion","codex-oauth-token"],"failureReason":"reconnect_required"}, url: https://chatgpt.com/backend-api/codex/responses';

    expect(
      formatRunErrorForExternalSurface({
        code: "UNKNOWN",
        message: rawRunError,
      }),
    ).toBe(CHAT_RUN_TRANSIENT_ERROR_MESSAGE);
    expect(isActionableRunError(rawRunError)).toBe(false);
    expect(isGenericRunErrorForDisplay(rawRunError)).toBe(true);
  });
});

describe("structured Run failure presentation", () => {
  it.each([undefined, null, "unknown", "future_reason"])(
    "generates safe presentation for an unavailable cause %s",
    (failureReason) => {
      expect(formatRunFailureForExternalSurface({ failureReason })).toBe(
        CHAT_RUN_TRANSIENT_ERROR_MESSAGE,
      );
    },
  );

  it("preserves structured timeout, quota and model recovery guidance", () => {
    expect(
      formatRunFailureForExternalSurface({
        failureReason: "execution_timeout",
      }),
    ).toBe(CHAT_RUN_EXECUTION_TIMEOUT_MESSAGE);
    expect(
      formatRunFailureForExternalSurface({ failureReason: "usage_limit" }),
    ).toBe(CHAT_RUN_USAGE_LIMIT_MESSAGE);
    expect(
      formatRunFailureForExternalSurface({
        failureReason: "unsupported_model",
      }),
    ).toBe(CHAT_RUN_UNSUPPORTED_MODEL_MESSAGE);
  });

  it.each(["reconnect_required", "invalid_credentials"] as const)(
    "formats actionable Google AI guidance for structured %s",
    (failureReason) => {
      const withUrl = formatRunFailureForExternalSurface({
        failureReason,
        modelProviderType: "antigravity",
        claudeCodeCredentialRecovery: {
          modelProviderType: "antigravity",
          modelProvidersUrl: "https://app.example.test/?settings=model",
        },
      });
      expect(withUrl).toBe(
        `${GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE}\n\nReconnect Google AI: https://app.example.test/?settings=model`,
      );
      expect(isActionableRunError(GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE)).toBe(
        true,
      );
      expect(
        isGenericRunErrorForDisplay(GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE),
      ).toBe(false);

      expect(
        formatRunFailureForExternalSurface({
          failureReason,
          modelProviderType: "antigravity",
        }),
      ).toBe(GOOGLE_AI_RECONNECT_REQUIRED_MESSAGE);
    },
  );

  it("formats actionable Google AI guidance for provider_overloaded", () => {
    expect(
      formatRunFailureForExternalSurface({
        failureReason: "provider_overloaded",
        framework: "antigravity",
        modelProviderType: "antigravity",
        selectedModelLabel: "Gemini 4 Neon",
      }),
    ).toBe(
      "Gemini 4 Neon is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
    expect(
      formatRunFailureForExternalSurface({
        failureReason: "provider_overloaded",
        framework: "claude-code",
        modelProviderType: "antigravity",
      }),
    ).toBe(
      "Google AI is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
    expect(
      formatRunFailureForExternalSurface({
        failureReason: "provider_overloaded",
        modelProviderType: "antigravity",
      }),
    ).toBe(
      "Google AI is overloaded. Please wait a few minutes and try again, or switch to another model.",
    );
  });
});

describe("personal subscription usage guidance for integrations", () => {
  it.each([
    {
      modelProviderType: "codex-oauth-token",
      label: "ChatGPT (Codex)",
    },
    {
      modelProviderType: "claude-code-oauth-token",
      label: "Claude",
    },
    {
      modelProviderType: "antigravity",
      label: "Google AI",
    },
  ] as const)(
    "generates structured subscription recovery for $label",
    ({ modelProviderType, label }) => {
      const result = formatPersonalSubscriptionUsageLimitForExternalSurface({
        failureReason: "usage_limit",
        modelProviderType,
        modelProvidersUrl: "https://app.example.test/?settings=model",
      });
      expect(result).toContain(
        `Your ${label} subscription has reached its usage limit`,
      );
      expect(result).toContain("Wait for your subscription allowance to reset");
      expect(result).toContain("switch to an available subscription account");
      expect(result).toContain("https://app.example.test/?settings=model");
      expect(result).toContain('reply "continue"');
    },
  );

  it("asks the member to continue after switching subscription accounts", () => {
    const result = formatPersonalSubscriptionUsageLimitForExternalSurface({
      failureReason: "usage_limit",
      modelProviderType: "codex-oauth-token",
      modelProvidersUrl: "https://app.example.test/?settings=model",
    });
    expect(result).toContain("Wait for your subscription allowance to reset");
    expect(result).toContain("switch to an available subscription account");
    expect(result).toContain(
      'After switching accounts or once the allowance resets, reply "continue" here.',
    );
    expect(result).not.toContain("choose a different model");
  });

  it("leaves a platform usage limit with its existing recovery surface", () => {
    expect(
      formatPersonalSubscriptionUsageLimitForExternalSurface({
        failureReason: "usage_limit",
        modelProviderType: "built-in",
        modelProvidersUrl: "https://app.example.test/?settings=model",
      }),
    ).toBeUndefined();
  });

  it("limits subscription guidance to the structured usage reason", () => {
    expect(
      formatPersonalSubscriptionUsageLimitForExternalSurface({
        failureReason: "provider_server_error",
        modelProviderType: "codex-oauth-token",
        modelProvidersUrl: "https://app.example.test/?settings=model",
      }),
    ).toBeUndefined();
  });
});
