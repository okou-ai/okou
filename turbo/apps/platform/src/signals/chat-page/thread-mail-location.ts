import { command, computed } from "ccstate";
import {
  MAIL_DRAFT_BATCH_IDS_HASH,
  writeMailDraftBatchIds,
} from "@okouai/core/mail-draft-batch";

import { activeRoute$ } from "../active-route.ts";
import { hash$, searchParams$, updateSearchParams$ } from "../route.ts";
import { parseMailDraftUrl } from "./mail-draft.ts";
import {
  parseMailDraftBatchUrl,
  type MailDraftBatchDescriptor,
} from "./mail-draft-batch-url.ts";

export type ThreadMailDestination =
  | { readonly view: "list" }
  | { readonly view: "batch"; readonly batch: MailDraftBatchDescriptor }
  | {
      readonly view: "detail";
      readonly mailDraftId: string;
      readonly fromList?: true;
      readonly fromBatch?: MailDraftBatchDescriptor;
    };

export const THREAD_MAIL_SEARCH_PARAMS = [
  "mailThread",
  "mailView",
  "mailId",
  "mailFrom",
  "mailFilter",
  "mailQuery",
  "mailBatchIds",
  "mailBatchTitle",
] as const;

export function withoutThreadMailParams(params: URLSearchParams) {
  const next = new URLSearchParams(params);
  for (const key of THREAD_MAIL_SEARCH_PARAMS) {
    next.delete(key);
  }
  return next;
}

// A chat may already be anchored to a particular event when the panel opens.
export function threadMailAnchor(hash: string): string {
  const start = hash.indexOf(MAIL_DRAFT_BATCH_IDS_HASH);
  return start === -1 ? hash : hash.slice(0, start);
}

export function threadMailRoute(
  params: URLSearchParams,
  currentHash: string,
  threadId: string,
  destination: ThreadMailDestination,
) {
  let hash = threadMailAnchor(currentHash);
  const next =
    params.get("mailThread") === threadId
      ? new URLSearchParams(params)
      : withoutThreadMailParams(params);
  next.set("mailThread", threadId);
  next.set("mailView", destination.view);
  if (destination.view === "detail") {
    next.set("mailId", destination.mailDraftId);
  } else {
    next.delete("mailId");
  }
  const batch =
    destination.view === "batch"
      ? destination.batch
      : destination.view === "detail"
        ? destination.fromBatch
        : undefined;
  if (batch) {
    hash += writeMailDraftBatchIds(next, "mailBatchIds", batch.mailDraftIds);
    next.set("mailBatchTitle", batch.title);
    next.delete("mailFilter");
    next.delete("mailQuery");
  } else {
    next.delete("mailBatchIds");
    next.delete("mailBatchTitle");
  }
  if (destination.view === "detail" && destination.fromBatch) {
    next.set("mailFrom", "batch");
  } else if (destination.view === "detail" && destination.fromList) {
    next.set("mailFrom", "list");
  } else {
    next.delete("mailFrom");
  }
  return { params: next, hash };
}

function batchFromThreadMailParams(
  params: URLSearchParams,
  hash: string,
): MailDraftBatchDescriptor | null {
  const batchParams = new URLSearchParams();
  for (const value of params.getAll("mailBatchIds")) {
    batchParams.append("ids", value);
  }
  for (const value of params.getAll("mailBatchTitle")) {
    batchParams.append("title", value);
  }
  const membershipHash = hash.slice(threadMailAnchor(hash).length);
  return parseMailDraftBatchUrl(
    `/mail/drafts/batch?${batchParams.toString()}${membershipHash}`,
  );
}

export const threadMailLocation$ = computed(
  (get): (ThreadMailDestination & { readonly threadId: string }) | null => {
    if (get(activeRoute$) !== "chat") {
      return null;
    }
    const params = get(searchParams$);
    const threadId = params.get("mailThread");
    if (!threadId) {
      return null;
    }
    if (params.get("mailView") === "list") {
      return { threadId, view: "list" };
    }
    if (params.get("mailView") === "batch") {
      const batch = batchFromThreadMailParams(params, get(hash$));
      return batch ? { threadId, view: "batch", batch } : null;
    }
    if (params.get("mailView") !== "detail") {
      return null;
    }
    const descriptor = parseMailDraftUrl(
      `/mail/drafts/${params.get("mailId") ?? ""}`,
    );
    if (!descriptor) {
      return null;
    }
    if (params.get("mailFrom") === "batch") {
      const batch = batchFromThreadMailParams(params, get(hash$));
      return batch?.mailDraftIds.includes(descriptor.mailDraftId)
        ? {
            threadId,
            view: "detail",
            mailDraftId: descriptor.mailDraftId,
            fromBatch: batch,
          }
        : null;
    }
    return {
      threadId,
      view: "detail",
      mailDraftId: descriptor.mailDraftId,
      ...(params.get("mailFrom") === "list" ? { fromList: true } : {}),
    };
  },
);

export const closeThreadMailLocation$ = command(
  ({ get, set }, threadId?: string) => {
    const location = get(threadMailLocation$);
    if (!location || (threadId && location.threadId !== threadId)) {
      return;
    }
    set(
      updateSearchParams$,
      withoutThreadMailParams(get(searchParams$)),
      {},
      threadMailAnchor(get(hash$)),
    );
  },
);
