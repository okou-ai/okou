import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { command } from "ccstate";
import { object, number, string, array } from "zod";
import { now } from "../../lib/time.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { sessionStorageSignals } from "../external/session-storage.ts";
import { jsonParseOr } from "../utils.ts";

// This tab remembers a selection, never an authorization. Every restored row
// must still be ready in the freshly fetched batch and be confirmed again.
const storage = sessionStorageSignals("gmail_batch_selection");
const selection = object({
  owner: string(),
  batchId: string(),
  ids: array(string()),
  expiresAt: number(),
});

export function gmailBatchSelection(batchId: string) {
  const remember$ = command(
    async (
      { get, set },
      remaining: readonly { readonly mailDraftId: string }[],
      signal: AbortSignal,
    ) => {
      const owner = get(authenticatedSessionKey$);
      if (!owner) {
        return;
      }
      const ids = remaining.map((row) => {
        return row.mailDraftId;
      });
      // Storage can be disabled or full. A failed checkpoint cannot change
      // the disposition of a provider write or interrupt a live review.
      await Promise.allSettled([
        (async () => {
          const enabled = (await get(featureSwitches$))[
            FeatureSwitchKey.GoogleOAuthRemediation
          ];
          signal.throwIfAborted();
          if (!enabled || owner !== get(authenticatedSessionKey$)) {
            return;
          }
          set(
            storage.set$,
            JSON.stringify({ owner, batchId, ids, expiresAt: now() + 600_000 }),
          );
        })(),
      ]);
      signal.throwIfAborted();
    },
  );
  const restore$ = command(async ({ get, set }, signal: AbortSignal) => {
    const [raw] = await Promise.allSettled([
      (async () => {
        const enabled = (await get(featureSwitches$))[
          FeatureSwitchKey.GoogleOAuthRemediation
        ];
        signal.throwIfAborted();
        return enabled ? set(storage.readFresh$) : null;
      })(),
    ]);
    signal.throwIfAborted();
    if (raw.status !== "fulfilled") {
      return null;
    }
    const saved = selection.safeParse(jsonParseOr(raw.value ?? "null", null));
    if (
      saved.success &&
      saved.data.owner === get(authenticatedSessionKey$) &&
      saved.data.batchId === batchId &&
      saved.data.expiresAt > now()
    ) {
      return new Set(saved.data.ids);
    }
    return null;
  });
  return { remember$, restore$ };
}
