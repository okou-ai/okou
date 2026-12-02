import type { ChatResponseFeedbackRequest } from "@okouai/api-contracts/contracts/chat-response-feedback";
import { command } from "ccstate";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import {
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";

const L = logger("chat-response-feedback-telemetry");

interface FeedbackChange {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly runId: string;
  readonly feedback: ChatResponseFeedbackRequest | null;
}

/** Mirror confirmed state only; the database remains authoritative. */
export const captureChatResponseFeedback$ = command(
  async (
    _context,
    change: FeedbackChange,
    signal: AbortSignal,
  ): Promise<void> => {
    const key = env("POSTHOG_KEY");
    const host = env("POSTHOG_HOST");
    if (env("ENV") !== "production" || !key) {
      return;
    }
    const operation = change.feedback ? "set" : "remove";
    const result = await settleIncludingAbort(() => {
      return fetch(new URL("/capture/", host), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          api_key: key,
          event: "chat_response_feedback_changed",
          distinct_id: change.userId,
          timestamp: nowDate().toISOString(),
          properties: {
            org_id: change.orgId,
            thread_id: change.threadId,
            run_id: change.runId,
            operation,
            rating: change.feedback?.rating ?? null,
            reasons: change.feedback?.reasons ?? [],
            comment: change.feedback?.comment ?? "",
            source: "api",
            surface: "chat_thread",
            environment: env("ENV"),
            $geoip_disable: true,
          },
        }),
        signal: AbortSignal.any([signal, AbortSignal.timeout(5000)]),
      });
    });
    signal.throwIfAborted();
    if (result.ok && result.value.body) {
      startUntrackedBestEffortCleanup(result.value.body.cancel());
    }
    if (!result.ok || !result.value.ok) {
      // Never log the payload, provider body, or error: feedback may be private.
      L.warn("PostHog feedback capture failed", {
        runId: change.runId,
        operation,
        ...(result.ok ? { status: result.value.status } : {}),
      });
    }
  },
);
