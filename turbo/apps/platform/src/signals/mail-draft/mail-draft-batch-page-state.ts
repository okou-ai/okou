import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { parseMailDraftBatchRefParams } from "@okouai/core/mail-draft-batch";
import { command, computed, state } from "ccstate";

import {
  createMailDraftBatchCardSignalsRegistry,
  type MailDraftBatchSignals,
} from "../chat-page/mail-draft-batch.ts";
import { readMailDraftBatch$ } from "../chat-page/mail-draft-batch-ref.ts";
import { createMailDraftCardSignalsRegistry } from "../chat-page/mail-draft.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { hash$, searchParams$ } from "../route.ts";

const mailDraftBatchPagePreparation$ = computed((get) => {
  // The link names a stored batch; its members are read on navigation.
  const batchId = parseMailDraftBatchRefParams(get(searchParams$), get(hash$));
  if (batchId === null) {
    return null;
  }
  const drafts = createMailDraftCardSignalsRegistry(undefined);
  return {
    batchId,
    batches: createMailDraftBatchCardSignalsRegistry(undefined, drafts),
  };
});

const internalMailDraftBatchPageSignals$ = state<MailDraftBatchSignals | null>(
  null,
);

export const mailDraftBatchPageSignals$ = computed((get) => {
  return get(internalMailDraftBatchPageSignals$);
});

/** Navigation prepares one group and one shared per-draft registry, not writes. */
export const prepareMailDraftBatchPage$ = command(
  async (
    { get, set },
    signal: AbortSignal,
  ): Promise<MailDraftBatchSignals | null> => {
    set(internalMailDraftBatchPageSignals$, null);
    const preparation = get(mailDraftBatchPagePreparation$);
    if (!preparation) {
      return null;
    }
    const features = await get(featureSwitches$);
    signal.throwIfAborted();
    if (!features[FeatureSwitchKey.MailBatchSend]) {
      return null;
    }
    const descriptor = await set(
      readMailDraftBatch$,
      preparation.batchId,
      signal,
    );
    if (!descriptor) {
      return null;
    }
    const signals = set(preparation.batches.register$, descriptor);
    set(preparation.batches.subscribe$, signal);
    set(internalMailDraftBatchPageSignals$, signals);
    signal.addEventListener(
      "abort",
      () => {
        if (get(internalMailDraftBatchPageSignals$) === signals) {
          set(internalMailDraftBatchPageSignals$, null);
        }
      },
      { once: true },
    );
    return signals;
  },
);
