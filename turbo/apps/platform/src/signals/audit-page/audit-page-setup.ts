import { command } from "ccstate";
import { createElement } from "react";
import { i18n } from "../../i18n/index.ts";
import { AuditHistoryPage } from "../../views/audit-page/audit-history-page.tsx";
import { NotFoundPage } from "../../views/not-found-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { searchParams$ } from "../route.ts";
import { detach, Reason } from "../utils.ts";
import { auditEventsEnabled$ } from "./audit-enabled.ts";
import {
  cancelAuditPageWork$,
  initializeAuditPageFromRoute$,
} from "./audit-page-signals.ts";

export const setupAuditPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(cancelAuditPageWork$);
      },
      { once: true },
    );
    const enabled = await get(auditEventsEnabled$);
    signal.throwIfAborted();
    if (!enabled) {
      set(updatePage$, createElement(NotFoundPage), "sidebar");
      await set(hideAppSkeleton$, signal);
      return;
    }
    const routeSearchParams = new URLSearchParams(get(searchParams$));
    const initialLoad = async (): Promise<void> => {
      await set(initializeAuditPageFromRoute$, routeSearchParams, signal);
    };
    detach(initialLoad(), Reason.Entrance, "load audit history");
    set(updatePage$, createElement(AuditHistoryPage), "sidebar");
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.auditHistory.title;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
