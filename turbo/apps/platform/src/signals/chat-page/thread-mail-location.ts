import { panelParams } from "./panel-location.ts";
import {
  panelSearchParams$,
  updateSearchParams$,
  withoutPanel,
  searchParams$,
} from "../route.ts";
import { restoreNarrowPanelScroll$ } from "./chat-layout.ts";
import { pageSignal$ } from "../page-signal.ts";
import { detach, Reason } from "../utils.ts";
import { parseTrustedPlatformLink } from "./trusted-platform-url.ts";
import { command, computed } from "ccstate";
import { uuid } from "zod";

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

export function threadMailParams(
  params: URLSearchParams,
  threadId: string,
  destination: ThreadMailDestination,
) {
  const detail = destination.view === "detail" ? destination : undefined;
  const batchId =
    destination.view === "batch" ? destination.batchId : detail?.fromBatchId;
  const keepFilters = !batchId && params.get("pnl_threadId") === threadId;
  return panelParams(params, {
    type:
      destination.view === "list" ? "mails" : detail ? "mail" : "mail-batch",
    threadId: threadId || undefined,
    mailId: detail?.mailDraftId,
    batchId,
    mailFrom: detail?.fromBatchId
      ? "batch"
      : detail?.fromList
        ? "list"
        : undefined,
    mailFilter: keepFilters
      ? (params.get("pnl_mailFilter") ?? undefined)
      : undefined,
    mailQuery: keepFilters
      ? (params.get("pnl_mailQuery") ?? undefined)
      : undefined,
  });
}

function batchIdFromThreadMailParams(params: URLSearchParams): string | null {
  const values = params.getAll("pnl_batchId");
  const batchId = uuid().safeParse(values.length === 1 ? values[0] : undefined);
  return batchId.success ? batchId.data.toLowerCase() : null;
}

export const threadMailLocation$ = computed(
  (get): ThreadMailLocation | null => {
    const params = get(panelSearchParams$);
    const panel = params.get("pnl_type");
    const threadId = params.get("pnl_threadId") ?? "";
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
      `/mail/drafts/${params.get("pnl_mailId") ?? ""}`,
    );
    const descriptor = link && parseMailDraftUrl(link);
    if (!descriptor) {
      return null;
    }
    if (params.get("pnl_mailFrom") === "batch") {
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
      ...(threadId && params.get("pnl_mailFrom") === "list"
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
    set(updateSearchParams$, withoutPanel(get(searchParams$)));
    detach(
      set(restoreNarrowPanelScroll$, get(pageSignal$)),
      Reason.DomCallback,
    );
    document
      .getElementById(`mail-trigger-${location.threadId}`)
      ?.focus({ preventScroll: true });
  },
);
