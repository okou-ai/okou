import { logger } from "../../lib/log";
import { OpenRouterTextError } from "../external/openrouter-text";
import { onRejection, settle } from "../utils";

type AuxiliaryFeature =
  | "workflow_recap"
  | "chat_title"
  | "chat_pdf_filename"
  | "shared_thread_title"
  | "chat_activity_summary"
  | "chat_initial_thinking"
  | "recommended_followups"
  | "notification_summary"
  | "run_estimate"
  | "inner_voice_connectors";
type Reason = OpenRouterTextError["reason"] | "unknown" | "unusable_output";

function isDegradedReason(reason: Reason): boolean {
  return (
    reason === "output_truncated" ||
    reason === "unexpected_tool_calls" ||
    reason === "rate_limited" ||
    reason === "upstream_timeout" ||
    reason === "network" ||
    reason === "provider_unavailable"
  );
}

const log = logger("api:auxiliary-generation");

/**
 * The finite reason and error kind carry the whole signal. This deliberately
 * reports no source locations: production runs a bundle whose frames are
 * `file:///var/task/index.js:...`, so a first-party stack filter matched
 * nothing there while remaining a standing risk of admitting a provider
 * message or a file path into the diagnostic.
 */
function diagnose(
  feature: AuxiliaryFeature,
  reason: Reason,
  error: unknown,
  context: Readonly<{ runId?: string; threadId?: string }> | undefined,
): void {
  const fields = {
    feature,
    reason,
    ...context,
    errorKind:
      error instanceof OpenRouterTextError
        ? "openrouter_request"
        : error instanceof TypeError
          ? "type_error"
          : error instanceof SyntaxError
            ? "syntax_error"
            : "unknown",
    ...(error instanceof OpenRouterTextError ? { status: error.status } : {}),
  };
  log.warn("Auxiliary generation failed", fields);
}

/** Only generation and feature output interpretation belong inside this boundary. */
export async function generateAuxiliary<T>(
  key: string | undefined,
  args: {
    readonly feature: AuxiliaryFeature;
    readonly generate: (key: string) => Promise<T>;
    readonly usable: (value: T) => boolean;
    /** An expected omission needs no warning. Provider errors are handled separately. */
    readonly unusableOutput?: "expected";
    readonly diagnosticContext?: Readonly<{
      runId?: string;
      threadId?: string;
    }>;
  },
  signal?: AbortSignal,
): Promise<T | undefined> {
  const result = await settle(
    onRejection(
      (async () => {
        signal?.throwIfAborted();
        if (!key) {
          return undefined;
        }
        const value = await args.generate(key);
        signal?.throwIfAborted();
        if (!args.usable(value) && args.unusableOutput !== "expected") {
          diagnose(
            args.feature,
            "unusable_output",
            undefined,
            args.diagnosticContext,
          );
        }
        return value;
      })(),
      (error) => {
        // A late, unrelated rejection must not be reclassified just because the
        // caller has since aborted. Preserve the exact cancellation reason.
        if (signal?.aborted && error === signal.reason) {
          return;
        }
        const reason =
          error instanceof OpenRouterTextError ? error.reason : "unknown";
        if (!isDegradedReason(reason)) {
          diagnose(args.feature, reason, error, args.diagnosticContext);
        }
      },
    ),
  );
  if (!result.ok) {
    if (signal?.aborted && result.error === signal.reason) {
      throw result.error;
    }
    return undefined;
  }
  return result.value;
}
