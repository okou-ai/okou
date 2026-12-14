import { parseTrustedPlatformLink } from "./trusted-platform-url.ts";
import { command, computed } from "ccstate";
import { uuid } from "zod";

import { activeRoute$ } from "../active-route.ts";
import { hash$, searchParams$, updateSearchParams$ } from "../route.ts";
import { parseMailDraftUrl } from "./mail-draft.ts";
import type { MailDraftBatchDescriptor } from "./mail-draft-batch-url.ts";

export type ThreadMailDestination =
  | { readonly view: "list" }
  | { readonly view: "batch"; readonly batch: MailDraftBatchDescriptor }
  | {
      readonly view: "detail";
      readonly mailDraftId: string;
      readonly fromList?: true;
      readonly fromBatch?: MailDraftBatchDescriptor;
    };

/** The URL names a stored batch by ID; its members are read before it opens. */
type ThreadMailLocation = { readonly threadId: string } & (
  | { readonly view: "list" }
  | { readonly view: "batch"; readonly batchId: string }
  | {
      readonly view: "detail";
      readonly mailDraftId: string;
      readonly fromList?: true;
      readonly fromBatchId?: string;
    }
);

export const THREAD_MAIL_SEARCH_PARAMS = [
  "mailThread",
  "mailView",
  "mailId",
  "mailFrom",
  "mailFilter",
  "mailQuery",
  "mailBatch",
] as const;

export function withoutThreadMailParams(params: URLSearchParams) {
  const next = new URLSearchParams(params);
  for (const key of THREAD_MAIL_SEARCH_PARAMS) {
    next.delete(key);
  }
  return next;
}

/** A chat may already be anchored to a particular event; the hash keeps it. */
export function threadMailRoute(
  params: URLSearchParams,
  hash: string,
  threadId: string,
  destination: ThreadMailDestination,
) {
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
    next.set("mailBatch", batch.batchId);
    next.delete("mailFilter");
    next.delete("mailQuery");
  } else {
    next.delete("mailBatch");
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

function batchIdFromThreadMailParams(params: URLSearchParams): string | null {
  const values = params.getAll("mailBatch");
  const batchId = uuid().safeParse(values.length === 1 ? values[0] : undefined);
  return batchId.success ? batchId.data.toLowerCase() : null;
}

export const threadMailLocation$ = computed(
  (get): ThreadMailLocation | null => {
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
      const batchId = batchIdFromThreadMailParams(params);
      return batchId ? { threadId, view: "batch", batchId } : null;
    }
    if (params.get("mailView") !== "detail") {
      return null;
    }
    const link = parseTrustedPlatformLink(
      `/mail/drafts/${params.get("mailId") ?? ""}`,
    );
    const descriptor = link && parseMailDraftUrl(link);
    if (!descriptor) {
      return null;
    }
    if (params.get("mailFrom") === "batch") {
      // Membership is checked once the batch is read, not from the URL.
      const batchId = batchIdFromThreadMailParams(params);
      return batchId
        ? {
            threadId,
            view: "detail",
            mailDraftId: descriptor.mailDraftId,
            fromBatchId: batchId,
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
      get(hash$),
    );
  },
);
