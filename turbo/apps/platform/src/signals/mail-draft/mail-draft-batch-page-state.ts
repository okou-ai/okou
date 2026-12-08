import { mailContract } from "@okouai/api-contracts/client/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { parseMailDraftBatchRefParams } from "@okouai/core/mail-draft-batch";
import { command, computed, state } from "ccstate";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import {
  createMailDraftBatchCardSignalsRegistry,
  type MailDraftBatchSignals,
} from "../chat-page/mail-draft-batch.ts";
import {
  parseMailDraftBatchUrl,
  type MailDraftBatchDescriptor,
} from "../chat-page/mail-draft-batch-url.ts";
import { createMailDraftCardSignalsRegistry } from "../chat-page/mail-draft.ts";
import { featureSwitches$ } from "../external/feature-switch.ts";
import { hash$, pathname$, searchParams$ } from "../route.ts";

const mailDraftBatchPagePreparation$ = computed((get) => {
  const searchParams = get(searchParams$);
  const hash = get(hash$);
  const location = `${get(pathname$)}?${searchParams.toString()}${hash}`;
  const descriptor = parseMailDraftBatchUrl(location);
  // A short link names a stored batch; its members are read on navigation.
  const batchId = parseMailDraftBatchRefParams(searchParams, hash);
  if (!descriptor && batchId === null) {
    return null;
  }
  const drafts = createMailDraftCardSignalsRegistry(undefined);
  return {
    location,
    descriptor,
    batchId,
    batches: createMailDraftBatchCardSignalsRegistry(undefined, drafts),
  };
});

const readMailDraftBatchRef$ = command(
  async (
    { get },
    location: string,
    batchId: string,
    signal: AbortSignal,
  ): Promise<MailDraftBatchDescriptor | null> => {
    const response = await accept(
      get(apiClient$)(mailContract).getBatch({
        params: { batchId },
        fetchOptions: { signal },
      }),
      [200, 404],
      signal,
    );
    signal.throwIfAborted();
    return response.status === 200
      ? parseMailDraftBatchUrl(location, new Map([[batchId, response.body]]))
      : null;
  },
);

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
    const descriptor =
      preparation.batchId === null
        ? preparation.descriptor
        : await set(
            readMailDraftBatchRef$,
            preparation.location,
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
