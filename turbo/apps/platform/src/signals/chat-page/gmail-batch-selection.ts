import type { StoredMailDraftBatch } from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { command, computed, state } from "ccstate";
import { object, number, string, array } from "zod";
import { now } from "../../lib/time.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { sessionStorageSignals } from "../external/session-storage.ts";
import { jsonParseOr, throwIfAbort } from "../utils.ts";
import type { MailSelectionChange } from "./thread-mail.ts";

// This tab remembers a selection, never an authorization. Every restored row
// must still be ready in the freshly fetched batch and be confirmed again.
const storage = sessionStorageSignals("gmail_batch_selection");
const selection = object({
  owner: string(),
  batchId: string(),
  ids: array(string()),
  expiresAt: number(),
});

type CheckpointChange =
  | { readonly type: "open"; readonly batch: StoredMailDraftBatch }
  | MailSelectionChange
  | { readonly type: "complete" };

const readSelection$ = command(({ set }, owner: string, batchId: string) => {
  const raw = set(storage.readFresh$);
  if (!raw) {
    return null;
  }
  const saved = selection.safeParse(jsonParseOr(raw, null));
  if (
    !saved.success ||
    saved.data.owner !== owner ||
    saved.data.expiresAt <= now()
  ) {
    set(storage.clear$);
    return null;
  }
  return saved.data.batchId === batchId ? saved.data.ids : null;
});

export function gmailBatchSelection(batchId: string) {
  const reviewOwner$ = state<string | null>(null);
  const initial$ = state<ReadonlySet<string> | null>(null);

  const apply$ = command(
    async (
      { get, set },
      owner: string,
      change: CheckpointChange,
      signal: AbortSignal,
    ) => {
      const features = await get(featureSwitches$);
      signal.throwIfAborted();
      if (
        !features[FeatureSwitchKey.GoogleOAuthRemediation] ||
        owner !== get(authenticatedSessionKey$)
      ) {
        return;
      }
      if (change.type === "open") {
        // Snapshot once. A write by another batch must not reset a live panel.
        set(reviewOwner$, owner);
        const saved = set(readSelection$, owner, batchId);
        set(initial$, saved && new Set(saved));
        return;
      }

      let ids: string[];
      if (change.type === "select") {
        ids = change.mails.map((row) => {
          return row.mailDraftId;
        });
      } else {
        // A queue can outlive its panel. Only edit its own checkpoint.
        const saved = set(readSelection$, owner, batchId);
        if (!saved) {
          return;
        }
        if (change.type === "complete") {
          set(storage.clear$);
          return;
        }
        if (!saved.includes(change.mailDraftId)) {
          return;
        }
        ids = saved.filter((id) => {
          return id !== change.mailDraftId;
        });
      }

      // [] is an explicit choice while there are still drafts in the batch.
      set(
        storage.set$,
        JSON.stringify({ owner, batchId, ids, expiresAt: now() + 600_000 }),
      );
    },
  );

  const update$ = command(
    async ({ get, set }, change: CheckpointChange, signal: AbortSignal) => {
      const owner = get(authenticatedSessionKey$);
      if (!owner) {
        return;
      }
      if (change.type === "open") {
        if (
          !change.batch.drafts.some((row) => {
            return row.provider === "gmail";
          })
        ) {
          return;
        }
      } else if (owner !== get(reviewOwner$)) {
        return;
      }
      // Browsers may deny tab storage or exhaust its quota. This checkpoint
      // restores a selection only. It cannot gate a live approval or denial.
      const checkpoint = (
        await Promise.allSettled([set(apply$, owner, change, signal)])
      )[0];
      signal.throwIfAborted();
      if (checkpoint.status === "rejected") {
        const error: unknown = checkpoint.reason;
        throwIfAbort(error);
        if (
          !(error instanceof DOMException) ||
          (error.name !== "SecurityError" &&
            error.name !== "QuotaExceededError")
        ) {
          throw error;
        }
      }
    },
  );

  const restored$ = computed((get) => {
    return get(reviewOwner$) === get(authenticatedSessionKey$)
      ? get(initial$)
      : null;
  });
  return { update$, restored$ };
}
