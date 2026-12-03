import { command } from "ccstate";

import { env } from "../../lib/env";
import { logger } from "../../lib/log";
import { nowDate } from "../../lib/time";
import {
  settleIncludingAbort,
  startUntrackedBestEffortCleanup,
} from "../utils";

const L = logger("chat-response-feedback-telemetry");

interface ResponseDownvote {
  readonly userId: string;
  readonly orgId: string;
  readonly threadId: string;
  readonly runId: string;
  readonly comment: string;
}

/** Capture a saved downvote. The database holds the current feedback state. */
export const captureChatResponseDownvote$ = command(
  async (
    _context,
    downvote: ResponseDownvote,
    signal: AbortSignal,
  ): Promise<void> => {
    const key = env("POSTHOG_KEY");
    const host = env("POSTHOG_HOST");
    if (env("ENV") !== "production" || !key) {
      return;
    }
    const result = await settleIncludingAbort(() => {
      return fetch(new URL("/capture/", host), {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          api_key: key,
          event: "chat_response_feedback_changed",
          distinct_id: downvote.userId,
          timestamp: nowDate().toISOString(),
          properties: {
            org_id: downvote.orgId,
            thread_id: downvote.threadId,
            run_id: downvote.runId,
            rating: "down",
            comment: downvote.comment,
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
        runId: downvote.runId,
        ...(result.ok ? { status: result.value.status } : {}),
      });
    }
  },
);
