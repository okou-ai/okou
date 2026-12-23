import { restoreNarrowPanelScroll$ } from "./chat-layout.ts";
import { pageSignal$ } from "../page-signal.ts";
import { detach, Reason } from "../utils.ts";
import { withoutPanel, changePanel$ } from "./panel-location.ts";
import { parseTrustedPlatformLink } from "./trusted-platform-url.ts";
import { command, computed } from "ccstate";
import { uuid } from "zod";

import { searchParams$ } from "../route.ts";
import { parseMailDraftUrl } from "./mail-draft-url.ts";

export type ThreadMailDestination =
  | { readonly view: "list" }
  | { readonly view: "batch"; readonly batchId: string }
  | {
      readonly view: "detail";
      readonly mailDraftId: string;
      readonly fromList?: true;
      readonly fromBatchId?: string;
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

/** A chat may already be anchored to a particular event; the hash keeps it. */
export function threadMailRoute(
  params: URLSearchParams,
  hash: string,
  threadId: string,
  destination: ThreadMailDestination,
) {
  const next = withoutPanel(params);
  if (params.get("threadId") === threadId) {
    for (const key of ["mailFilter", "mailQuery"]) {
      const value = params.get(key);
      if (value !== null) {
        next.set(key, value);
      }
    }
  }
  next.set(
    "panel",
    destination.view === "list"
      ? "mails"
      : destination.view === "batch"
        ? "mail-batch"
        : "mail",
  );
  if (threadId) {
    next.set("threadId", threadId);
  }
  if (destination.view === "detail") {
    next.set("mailId", destination.mailDraftId);
  } else {
    next.delete("mailId");
  }
  const batchId =
    destination.view === "batch"
      ? destination.batchId
      : destination.view === "detail"
        ? destination.fromBatchId
        : undefined;
  if (batchId) {
    next.set("batchId", batchId);
    next.delete("mailFilter");
    next.delete("mailQuery");
  } else {
    next.delete("batchId");
  }
  if (destination.view === "detail" && destination.fromBatchId) {
    next.set("mailFrom", "batch");
  } else if (destination.view === "detail" && destination.fromList) {
    next.set("mailFrom", "list");
  } else {
    next.delete("mailFrom");
  }
  return { params: next, hash };
}

function batchIdFromThreadMailParams(params: URLSearchParams): string | null {
  const values = params.getAll("batchId");
  const batchId = uuid().safeParse(values.length === 1 ? values[0] : undefined);
  return batchId.success ? batchId.data.toLowerCase() : null;
}

export const threadMailLocation$ = computed(
  (get): ThreadMailLocation | null => {
    const params = get(searchParams$);
    const panel = params.get("panel");
    const threadId = params.get("threadId") ?? "";
    if (panel === "mails" && threadId) {
      return { threadId, view: "list" };
    }
    if (panel === "mail-batch") {
      const batchId = batchIdFromThreadMailParams(params);
      return batchId ? { threadId, view: "batch", batchId } : null;
    }
    if (panel !== "mail") {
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
      ...(threadId && params.get("mailFrom") === "list"
        ? { fromList: true }
        : {}),
    };
  },
);

export const closeThreadMailLocation$ = command(
  ({ get, set }, threadId?: string) => {
    const location = get(threadMailLocation$);
    if (!location || (threadId && location.threadId !== threadId)) {
      return;
    }
    set(changePanel$, null);
    detach(
      set(restoreNarrowPanelScroll$, get(pageSignal$)),
      Reason.DomCallback,
    );
    document
      .getElementById(`mail-trigger-${location.threadId}`)
      ?.focus({ preventScroll: true });
  },
);
