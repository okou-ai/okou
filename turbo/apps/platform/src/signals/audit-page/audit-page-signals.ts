import { auditEventsContract } from "@okouai/api-contracts/client/audit-events";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { command, computed, state } from "ccstate";
import { animationFrame } from "signal-timers";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { pageSignal$ } from "../page-signal.ts";
import { replaceSearchParams$ } from "../route.ts";
import { onRef, resetSignal } from "../utils.ts";
import {
  buildAuditFilterSearchParams,
  computeSinceIso,
  DEFAULT_AUDIT_FILTERS,
  parseAuditFilterSearchParams,
  parseResourceKey,
  type AuditFilters,
  type AuditPageSize,
} from "./audit-page-model.ts";

export interface AuditPageData {
  readonly events: readonly AuditEvent[];
  readonly nextCursor: string | null;
  readonly pageIndex: number;
  readonly limit: AuditPageSize;
}

const internalFilters$ = state<AuditFilters>(DEFAULT_AUDIT_FILTERS);
const internalCursorStack$ = state<readonly string[]>([]);
const internalAnchorMs$ = state(0);
const internalSelectedEventId$ = state<string | null>(null);
const internalDetailTrigger$ = state<HTMLElement | null>(null);
const internalPageRequest$ = state<Promise<AuditPageData>>(
  Promise.resolve({
    events: [],
    nextCursor: null,
    pageIndex: 0,
    limit: DEFAULT_AUDIT_FILTERS.limit,
  }),
);

const resetFetchSignal$ = resetSignal();

export const auditFilters$ = computed((get) => {
  return get(internalFilters$);
});

export const auditSelectedEventId$ = computed((get) => {
  return get(internalSelectedEventId$);
});

export const auditPage$ = computed((get) => {
  return get(internalPageRequest$);
});

function buildListQuery(
  filters: AuditFilters,
  before: string | undefined,
  anchorMs: number,
) {
  const resource =
    filters.resourceKey === "all"
      ? null
      : parseResourceKey(filters.resourceKey);
  const since = computeSinceIso(filters.timeRange, anchorMs);
  return {
    ...(filters.type !== "all" ? { type: filters.type } : {}),
    ...(filters.action !== "all" ? { action: filters.action } : {}),
    ...(filters.outcome !== "all" ? { outcome: filters.outcome } : {}),
    ...(filters.actorType !== "all" ? { actorType: filters.actorType } : {}),
    ...(resource?.kind === "connector"
      ? { connectorSlug: resource.value }
      : {}),
    ...(resource?.kind === "custom_connector"
      ? { customConnectorId: resource.value }
      : {}),
    ...(resource?.kind === "remote_device" ? { deviceId: resource.value } : {}),
    ...(filters.threadId ? { threadId: filters.threadId } : {}),
    ...(filters.runId ? { runId: filters.runId } : {}),
    ...(since ? { since } : {}),
    ...(before ? { before } : {}),
    limit: filters.limit,
  };
}

const fetchAuditPage$ = command(
  ({ get, set }, parentSignal: AbortSignal): Promise<AuditPageData> => {
    const fetchSignal = set(resetFetchSignal$, parentSignal);
    const filters = get(internalFilters$);
    const cursorStack = get(internalCursorStack$);
    const before = cursorStack.at(-1);
    const pageIndex = cursorStack.length;
    const anchorMs = get(internalAnchorMs$) || now();
    const client = get(apiClient$)(auditEventsContract);

    const request = (async (): Promise<AuditPageData> => {
      const result = await accept(
        client.list({
          query: buildListQuery(filters, before, anchorMs),
          fetchOptions: { signal: fetchSignal },
        }),
        [200],
        fetchSignal,
      );
      fetchSignal.throwIfAborted();
      return {
        events: result.body.events,
        nextCursor: result.body.nextCursor,
        pageIndex,
        limit: filters.limit,
      };
    })();

    set(internalPageRequest$, request);
    return request;
  },
);

const applyFilters$ = command(
  ({ set }, next: AuditFilters, signal: AbortSignal, syncUrl = true) => {
    set(internalFilters$, next);
    set(internalCursorStack$, []);
    set(internalAnchorMs$, now());
    set(internalSelectedEventId$, null);
    set(internalDetailTrigger$, null);
    if (syncUrl) {
      set(replaceSearchParams$, buildAuditFilterSearchParams(next));
    }
    return set(fetchAuditPage$, signal);
  },
);

export const initializeAuditPageFromRoute$ = command(
  ({ set }, searchParams: URLSearchParams, signal: AbortSignal) => {
    const parsed = parseAuditFilterSearchParams(searchParams);
    return set(applyFilters$, parsed, signal, false);
  },
);

export const cancelAuditPageWork$ = command(({ set }) => {
  set(resetFetchSignal$);
  set(internalSelectedEventId$, null);
  set(internalDetailTrigger$, null);
});

export const setAuditPageSize$ = command(
  ({ get, set }, limit: AuditPageSize, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, limit }, signal);
  },
);

export const clearAllAuditFilters$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(
      applyFilters$,
      { ...DEFAULT_AUDIT_FILTERS, limit: current.limit },
      signal,
    );
  },
);

export const refreshAuditPage$ = command(({ set }, signal: AbortSignal) => {
  set(internalAnchorMs$, now());
  return set(fetchAuditPage$, signal);
});

export const goToNextAuditPage$ = command(
  ({ get, set }, nextCursor: string, signal: AbortSignal) => {
    set(internalCursorStack$, [...get(internalCursorStack$), nextCursor]);
    set(internalSelectedEventId$, null);
    set(internalDetailTrigger$, null);
    return set(fetchAuditPage$, signal);
  },
);

export const goToPreviousAuditPage$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const stack = get(internalCursorStack$);
    if (stack.length === 0) {
      return Promise.resolve(get(internalPageRequest$));
    }
    set(internalCursorStack$, stack.slice(0, -1));
    set(internalSelectedEventId$, null);
    set(internalDetailTrigger$, null);
    return set(fetchAuditPage$, signal);
  },
);

export const selectAuditEvent$ = command(
  ({ set }, eventId: string, trigger: HTMLElement) => {
    set(internalDetailTrigger$, trigger);
    set(internalSelectedEventId$, eventId);
  },
);

export const closeAuditEventDetail$ = command(({ get, set }) => {
  const trigger = get(internalDetailTrigger$);
  set(internalSelectedEventId$, null);
  set(internalDetailTrigger$, null);
  // On narrow screens the shell restores the list before returning focus.
  animationFrame(
    () => {
      if (get(internalSelectedEventId$) === null && trigger?.isConnected) {
        trigger.focus({ preventScroll: true });
      }
    },
    { signal: get(pageSignal$) },
  );
});

export const auditEventDetailRef$ = onRef(
  command(({ set }, element: HTMLElement, signal: AbortSignal) => {
    element.focus({ preventScroll: true });
    element.addEventListener(
      "keydown",
      (event) => {
        if (event.key === "Escape" && !event.defaultPrevented) {
          set(closeAuditEventDetail$);
        }
      },
      { signal },
    );
  }),
);
