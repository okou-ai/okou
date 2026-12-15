import { command } from "ccstate";
import { createElement } from "react";
import { NotFoundPage } from "../../views/not-found-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updatePage$ } from "../react-router.ts";
import { detachedNavigateTo$, searchParams$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { auditEventsEnabled$ } from "./audit-enabled.ts";
import { parseAuditFilterSearchParams } from "./audit-page-model.ts";
import { queueAuditHistoryFilters$ } from "./audit-page-signals.ts";

/**
 * Access history lives in Settings. An old /audit link opens Settings there
 * and keeps the filters it named.
 */
export const setupAuditPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const enabled = await get(auditEventsEnabled$);
    signal.throwIfAborted();
    if (!enabled) {
      set(updatePage$, createElement(NotFoundPage), "sidebar");
      await set(hideAppSkeleton$, signal);
      return;
    }
    set(
      queueAuditHistoryFilters$,
      parseAuditFilterSearchParams(new URLSearchParams(get(searchParams$))),
    );
    set(detachedNavigateTo$, ROUTES.home, {
      searchParams: new URLSearchParams({ settings: "access-history" }),
      replace: true,
    });
  },
);
