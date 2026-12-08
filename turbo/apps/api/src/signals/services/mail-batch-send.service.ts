import { setTimeout as delay } from "node:timers/promises";
import type {
  MailBatchSendResult,
  MailDraftStatus,
} from "@okouai/api-contracts/contracts/mail";
import { command } from "ccstate";

import { env } from "../../lib/env";
import { API_INVOCATION_MAX_DURATION_SECONDS } from "../../lib/invocation-budget";
import { logger } from "../../lib/log";
import { mapConcurrent } from "../../lib/map-concurrent";
import { parseRetryAfterDeadline } from "../../lib/retry-after";
import { monotonicNow, now } from "../../lib/time";
import { settleIncludingAbort } from "../utils";
import { GmailRateLimitError, GmailSendRejectedError } from "./gmail-error";
import {
  loadOwnedMailThreadContext$,
  sendMailDraft$,
} from "./mail-draft.service";

const L = logger("api:mail-batch-send");
const STORED_STATUS_RESULTS = {
  sent: { outcome: "sent" },
  sending: { outcome: "unknown", reason: "unconfirmed" },
  deleted: { outcome: "skipped", reason: "not_available" },
  draft: { outcome: "failed", reason: "rejected" },
} as const satisfies Record<
  MailDraftStatus,
  Omit<MailBatchSendResult, "mailDraftId">
>;
// Leave room to record a provider write already in flight and return receipts.
const SEND_BATCH_ADMISSION_MS =
  (API_INVOCATION_MAX_DURATION_SECONDS - 45) * 1000;

const MAX_GMAIL_BATCH_RETRIES = 3;

function createBatchDispatch(signal: AbortSignal, admissionEndsAt: number) {
  let resumeAt = 0;
  let rateLimitExhausted = false;

  return async function dispatch<T>(send: () => Promise<T>) {
    for (let retry = 0; ; retry += 1) {
      // Each worker checks the shared cooldown before it starts more work.
      while (
        !rateLimitExhausted &&
        !signal.aborted &&
        resumeAt > monotonicNow()
      ) {
        await settleIncludingAbort(
          delay(Math.ceil(resumeAt - monotonicNow()), undefined, { signal }),
        );
      }
      if (rateLimitExhausted) {
        return { kind: "rate_limited" as const };
      }
      if (signal.aborted || monotonicNow() >= admissionEndsAt) {
        return { kind: "deadline" as const };
      }

      const result = await settleIncludingAbort(send);
      if (result.ok || !(result.error instanceof GmailRateLimitError)) {
        return { kind: "completed" as const, result };
      }

      const wallTime = now();
      const providerDeadline = parseRetryAfterDeadline(
        result.error.retryAfter,
        wallTime,
      );
      const providerWaitMs = (providerDeadline ?? wallTime) - wallTime;
      const backoffMs = 1000 * 2 ** retry + Math.floor(Math.random() * 250);
      resumeAt = Math.max(
        resumeAt,
        monotonicNow() + Math.max(backoffMs, providerWaitMs),
      );
      rateLimitExhausted =
        rateLimitExhausted ||
        retry >= MAX_GMAIL_BATCH_RETRIES ||
        resumeAt >= admissionEndsAt;
    }
  };
}

export const sendThreadMailDrafts$ = command(
  async (
    { set },
    args: {
      readonly orgId: string;
      readonly userId: string;
      readonly threadId: string;
      readonly draftIds: readonly string[];
    },
    signal: AbortSignal,
  ): Promise<MailBatchSendResult[] | null> => {
    const admissionEndsAt = monotonicNow() + SEND_BATCH_ADMISSION_MS;
    const deadline = AbortSignal.timeout(SEND_BATCH_ADMISSION_MS);
    const workSignal = AbortSignal.any([signal, deadline]);
    const thread = await set(loadOwnedMailThreadContext$, args);
    signal.throwIfAborted();
    if (!thread) {
      return null;
    }

    const dispatch = createBatchDispatch(workSignal, admissionEndsAt);
    const draftIds = [
      ...new Set(
        args.draftIds.map((id) => {
          return id.toLowerCase();
        }),
      ),
    ];
    return await mapConcurrent(
      draftIds,
      env("MAIL_BATCH_SEND_CONCURRENCY"),
      async (mailDraftId): Promise<MailBatchSendResult> => {
        const attempt = await dispatch(() => {
          return set(sendMailDraft$, { ...args, mailDraftId }, workSignal);
        });
        if (attempt.kind === "deadline") {
          return { mailDraftId, outcome: "skipped", reason: "deadline" };
        }
        if (attempt.kind === "rate_limited") {
          return { mailDraftId, outcome: "failed", reason: "rate_limited" };
        }
        const { result } = attempt;
        if (!result.ok) {
          if (result.error instanceof GmailSendRejectedError) {
            return { mailDraftId, outcome: "failed", reason: "rejected" };
          }
          L.warn("Mail batch item could not be confirmed", {
            mailDraftId,
            error: result.error,
          });
          return { mailDraftId, outcome: "unknown", reason: "unconfirmed" };
        }
        switch (result.value.kind) {
          case "conflict":
          case "not_found": {
            return { mailDraftId, outcome: "skipped", reason: "not_available" };
          }
          case "rejected": {
            return { mailDraftId, outcome: "failed", reason: "rejected" };
          }
          case "ok": {
            return {
              mailDraftId,
              ...STORED_STATUS_RESULTS[result.value.mailDraft.status],
            };
          }
        }
      },
    );
  },
);
