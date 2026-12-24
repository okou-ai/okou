import { logger } from "../../lib/log";
import { now } from "../../lib/time";
import {
  isAgentPhoneApiError,
  sendAgentPhoneTypingIndicator,
} from "../external/agentphone-client";
import { recordSandboxOperation } from "../external/sandbox-op-log";
import { onRejection } from "../utils";

const L = logger("AgentPhoneRunTyping");

const AGENTPHONE_TYPING_REQUEST_TIMEOUT_MS = 3000;

interface TypingContext {
  readonly conversationId: string;
  readonly phase: "admission" | "refresh";
  readonly messageId?: string;
  readonly apiStartTime?: number;
  readonly runId?: string;
}

function recordTypingOutcome(
  context: TypingContext,
  outcome: "sent" | "failed",
  fields: {
    readonly durationMs?: number;
    readonly reason?: string;
    readonly status?: number;
  },
): void {
  recordSandboxOperation({
    sandboxType: "chat",
    actionType: "agentphone_typing",
    runId: context.runId,
    durationMs: fields.durationMs ?? 0,
    success: outcome !== "failed",
    dimensions: {
      phase: context.phase,
      outcome,
      conversation_id: context.conversationId,
      message_id: context.messageId,
      webhook_age_ms:
        context.apiStartTime === undefined
          ? undefined
          : now() - context.apiStartTime,
      reason: fields.reason,
      status: fields.status,
    },
  });
}

/** Cosmetic progress must not block admission or suppress recovery on failure. */
export async function sendAgentPhoneRunTyping(
  context: TypingContext,
  signal?: AbortSignal,
): Promise<void> {
  signal?.throwIfAborted();
  const startedAt = now();
  const deadline = AbortSignal.timeout(AGENTPHONE_TYPING_REQUEST_TIMEOUT_MS);
  const typingSignal = signal ? AbortSignal.any([signal, deadline]) : deadline;
  await onRejection(
    sendAgentPhoneTypingIndicator(
      { conversationId: context.conversationId },
      typingSignal,
    ),
    (error) => {
      const status = isAgentPhoneApiError(error) ? error.status : undefined;
      const timedOut =
        typingSignal.aborted &&
        typingSignal.reason === error &&
        error instanceof Error &&
        error.name === "TimeoutError";
      recordTypingOutcome(context, "failed", {
        durationMs: now() - startedAt,
        status,
        reason: timedOut ? "timeout" : "provider_failed",
      });
      const log = timedOut ? L.debug : L.warn;
      log("AgentPhone typing indicator was not sent", {
        conversationId: context.conversationId,
        phase: context.phase,
        runId: context.runId,
        status,
        error_name: error instanceof Error ? error.name : undefined,
        duration_ms: now() - startedAt,
      });
    },
  );
  recordTypingOutcome(context, "sent", { durationMs: now() - startedAt });
}
