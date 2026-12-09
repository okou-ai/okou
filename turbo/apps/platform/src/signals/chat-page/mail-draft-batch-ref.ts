import { mailContract } from "@okouai/api-contracts/client/mail";
import type { StoredMailDraftBatch } from "@okouai/api-contracts/contracts/mail";
import { mailDraftBatchRefUrl } from "@okouai/core/mail-draft-batch";
import { command, computed, type Command, type Computed } from "ccstate";

import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import {
  mailDraftBatchDescriptor,
  type MailDraftBatchDescriptor,
  type MailDraftBatchRefs,
} from "./mail-draft-batch-url.ts";

// Candidates only: the body parser still decides which occurrences are links.
const MAIL_DRAFT_BATCH_REF_PATTERN =
  /\/mail\/drafts\/batch\?batch=([\da-f]{8}-[\da-f]{4}-[\da-f]{4}-[\da-f]{4}-[\da-f]{12})/giu;

export interface MailDraftBatchRefReader {
  /**
   * Reads the stored batches that short review links in these bodies may name.
   * Each batch is read once per thread; an unavailable one is left out, so its
   * link stays ordinary text.
   */
  readonly read$: Command<
    Promise<MailDraftBatchRefs>,
    [readonly string[], AbortSignal]
  >;
}

export function createMailDraftBatchRefReader(): MailDraftBatchRefReader {
  const batches = createCardSignalsRegistry(
    (batchId: string) => {
      return batchId;
    },
    (batchId: string): Computed<Promise<StoredMailDraftBatch | null>> => {
      return computed(async (get) => {
        const response = await accept(
          get(apiClient$)(mailContract).getBatch({ params: { batchId } }),
          [200, 404],
        );
        return response.status === 200 ? response.body : null;
      });
    },
  );
  const read$ = command(
    async (
      { get, set },
      contents: readonly string[],
      signal: AbortSignal,
    ): Promise<MailDraftBatchRefs> => {
      const batchIds = new Set(
        contents.flatMap((content) => {
          return [...content.matchAll(MAIL_DRAFT_BATCH_REF_PATTERN)].map(
            ([, batchId = ""]) => {
              return batchId.toLowerCase();
            },
          );
        }),
      );
      const reads = [...batchIds].map(async (batchId) => {
        const batch = await get(set(batches.register$, batchId));
        return batch ? [[batchId, batch] as const] : [];
      });
      const refs = new Map((await Promise.all(reads)).flat());
      signal.throwIfAborted();
      return refs;
    },
  );
  return { read$ };
}

/** Reads one stored batch as a review; null when this user cannot use it. */
export const readMailDraftBatch$ = command(
  async (
    { get },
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
    if (response.status !== 200) {
      return null;
    }
    const url = mailDraftBatchRefUrl(window.location.origin, batchId);
    return mailDraftBatchDescriptor(
      batchId,
      response.body,
      url.href,
      `${url.pathname}${url.search}`,
    );
  },
);
