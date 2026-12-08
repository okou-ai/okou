import type {
  MailBatchSendResult,
  MailDraftStatus,
} from "@okouai/api-contracts/contracts/mail";
import { command } from "ccstate";

import { env } from "../../lib/env";
import { API_INVOCATION_MAX_DURATION_SECONDS } from "../../lib/invocation-budget";
import { logger } from "../../lib/log";
import { mapConcurrent } from "../../lib/map-concurrent";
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
    const deadline = AbortSignal.timeout(SEND_BATCH_ADMISSION_MS);
    const workSignal = AbortSignal.any([signal, deadline]);
    const thread = await set(loadOwnedMailThreadContext$, args);
    signal.throwIfAborted();
    if (!thread) {
      return null;
    }

    let rateLimited = false;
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
        if (workSignal.aborted) {
          return { mailDraftId, outcome: "skipped", reason: "deadline" };
        }
        if (rateLimited) {
          return { mailDraftId, outcome: "failed", reason: "rate_limited" };
        }
        const result = await settleIncludingAbort(
          set(sendMailDraft$, { ...args, mailDraftId }, workSignal),
        );
        if (!result.ok) {
          if (result.error instanceof GmailRateLimitError) {
            // Leave queued drafts available for a later explicit send.
            // Requests already in flight still get their own result.
            rateLimited = true;
            return { mailDraftId, outcome: "failed", reason: "rate_limited" };
          }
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
