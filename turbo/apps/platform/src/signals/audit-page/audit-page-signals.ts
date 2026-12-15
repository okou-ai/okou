import { auditEventsContract } from "@okouai/api-contracts/client/audit-events";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { openSettingsDialogAt$ } from "../okou-page/settings/settings-dialog.ts";
import { onRef, resetSignal } from "../utils.ts";
import {
  AUDIT_PAGE_LIMIT,
  computeSinceIso,
  DEFAULT_AUDIT_FILTERS,
  isActionCompatibleWithType,
  isResourceCompatibleWithType,
  mergeObservedResources,
  parseResourceKey,
  type AuditActionFilter,
  type AuditFilters,
  type AuditResourceOption,
  type AuditTimeRange,
  type AuditTypeFilter,
} from "./audit-page-model.ts";

export interface AuditPageData {
  readonly events: readonly AuditEvent[];
  readonly nextCursor: string | null;
}

type AuditLoadMoreState = "idle" | "loading" | "error";

// Later pages belong to the first page they extend; a new first page (another
// filter, a retry) leaves them behind without resetting anything.
interface AuditLaterPages {
  readonly firstPage: Promise<AuditPageData>;
  readonly loaded: AuditPageData | null;
  readonly status: AuditLoadMoreState;
}

// The filters outlive the section: a deep link (an old /audit URL, a device
// menu) sets them before Settings mounts it, and a remount reads the same ones.
const internalFilters$ = state<AuditFilters>(DEFAULT_AUDIT_FILTERS);
const internalAnchorMs$ = state(0);
const internalObservedSession$ = state<string | null>(null);
const internalObservedResources$ = state<
  ReadonlyMap<string, AuditResourceOption>
>(new Map());
const internalPageRequest$ = state<Promise<AuditPageData>>(
  Promise.resolve({ events: [], nextCursor: null }),
);
// Later pages append below the first one, so the rows already read stay put.
const internalLaterPages$ = state<AuditLaterPages | null>(null);

const resetFetchSignal$ = resetSignal();

export const auditFilters$ = computed((get) => {
  return get(internalFilters$);
});

export const auditObservedResources$ = computed((get) => {
  const session = get(authenticatedSessionKey$);
  if (session !== get(internalObservedSession$)) {
    return new Map<string, AuditResourceOption>();
  }
  return get(internalObservedResources$);
});

export const auditPage$ = computed((get) => {
  return get(internalPageRequest$);
});

const currentLaterPages$ = computed((get) => {
  const later = get(internalLaterPages$);
  return later?.firstPage === get(internalPageRequest$) ? later : null;
});

export const auditAppendedPage$ = computed((get) => {
  return get(currentLaterPages$)?.loaded ?? null;
});

export const auditLoadMoreState$ = computed((get): AuditLoadMoreState => {
  return get(currentLaterPages$)?.status ?? "idle";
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
    limit: AUDIT_PAGE_LIMIT,
  };
}

const requestAuditPage$ = command(
  async (
    { get, set },
    filters: AuditFilters,
    before: string | undefined,
    anchorMs: number,
    signal: AbortSignal,
  ): Promise<AuditPageData> => {
    const session = get(authenticatedSessionKey$);
    const client = get(apiClient$)(auditEventsContract);
    const result = await accept(
      client.list({
        query: buildListQuery(filters, before, anchorMs),
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    if (get(internalObservedSession$) === session) {
      set(
        internalObservedResources$,
        mergeObservedResources(
          get(internalObservedResources$),
          result.body.events,
          i18n.t(($) => {
            return $.auditHistory.fallbacks.connector;
          }),
          i18n.t(($) => {
            return $.auditHistory.fallbacks.remoteDevice;
          }),
        ),
      );
    }
    return { events: result.body.events, nextCursor: result.body.nextCursor };
  },
);

const fetchAuditPage$ = command(
  ({ get, set }, parentSignal: AbortSignal): Promise<AuditPageData> => {
    const fetchSignal = set(resetFetchSignal$, parentSignal);
    const session = get(authenticatedSessionKey$);
    if (session !== get(internalObservedSession$)) {
      set(internalObservedSession$, session);
      set(internalObservedResources$, new Map());
    }
    const anchorMs = get(internalAnchorMs$) || now();
    const request = set(
      requestAuditPage$,
      get(internalFilters$),
      undefined,
      anchorMs,
      fetchSignal,
    );
    set(internalPageRequest$, request);
    return request;
  },
);

const applyFilters$ = command(
  ({ set }, next: AuditFilters, signal: AbortSignal) => {
    set(internalFilters$, next);
    set(internalAnchorMs$, now());
    return set(fetchAuditPage$, signal);
  },
);

const cancelAuditPageWork$ = command(({ set }) => {
  set(resetFetchSignal$);
});

/**
 * The section loads the current filters and stops its requests when Settings
 * leaves it.
 */
export const mountAuditHistory$ = onRef(
  command(async ({ get, set }, _element: HTMLElement, signal: AbortSignal) => {
    signal.addEventListener(
      "abort",
      () => {
        set(cancelAuditPageWork$);
      },
      { once: true },
    );
    // The list renders a failed read from the same request.
    await set(applyFilters$, get(internalFilters$), signal);
  }),
);

/** Filters the section loads the next time Settings mounts it. */
export const queueAuditHistoryFilters$ = command(
  ({ set }, filters: AuditFilters) => {
    set(internalFilters$, filters);
  },
);

/** Open Settings on the history, filtered to what the caller points at. */
export const openAuditHistory$ = command(
  async (
    { set },
    filters: Partial<AuditFilters>,
    signal: AbortSignal,
  ): Promise<void> => {
    set(queueAuditHistoryFilters$, { ...DEFAULT_AUDIT_FILTERS, ...filters });
    await set(openSettingsDialogAt$, "access-history", signal);
  },
);

export const setAuditTypeFilter$ = command(
  ({ get, set }, type: AuditTypeFilter, signal: AbortSignal) => {
    const current = get(internalFilters$);
    if (current.type === type) {
      return Promise.resolve(get(internalPageRequest$));
    }
    return set(
      applyFilters$,
      {
        ...current,
        type,
        action: isActionCompatibleWithType(current.action, type)
          ? current.action
          : "all",
        resourceKey: isResourceCompatibleWithType(current.resourceKey, type)
          ? current.resourceKey
          : "all",
      },
      signal,
    );
  },
);

export const setAuditActionFilter$ = command(
  ({ get, set }, action: AuditActionFilter, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, action }, signal);
  },
);

export const setAuditTimeRange$ = command(
  ({ get, set }, timeRange: AuditTimeRange, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, timeRange }, signal);
  },
);

export const setAuditResourceFilter$ = command(
  ({ get, set }, resourceKey: string, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, resourceKey }, signal);
  },
);

export const setAuditRunFilter$ = command(
  ({ get, set }, runId: string | null, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, runId }, signal);
  },
);

export const clearAuditThreadFilter$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, threadId: null }, signal);
  },
);

export const clearAllAuditFilters$ = command(({ set }, signal: AbortSignal) => {
  return set(applyFilters$, DEFAULT_AUDIT_FILTERS, signal);
});

export const retryAuditPage$ = command(({ set }, signal: AbortSignal) => {
  set(internalAnchorMs$, now());
  return set(fetchAuditPage$, signal);
});

export const loadMoreAuditEvents$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const firstPage = get(internalPageRequest$);
    const later = get(currentLaterPages$);
    if (later?.status === "loading") {
      return;
    }
    const first = await firstPage;
    signal.throwIfAborted();
    const loaded = later?.loaded ?? null;
    const cursor = (loaded ?? first).nextCursor;
    if (cursor === null || get(internalPageRequest$) !== firstPage) {
      return;
    }
    set(internalLaterPages$, { firstPage, loaded, status: "loading" });
    const [result] = await Promise.allSettled([
      set(
        requestAuditPage$,
        get(internalFilters$),
        cursor,
        get(internalAnchorMs$) || now(),
        signal,
      ),
    ]);
    if (signal.aborted) {
      if (get(currentLaterPages$)?.firstPage === firstPage) {
        set(internalLaterPages$, { firstPage, loaded, status: "idle" });
      }
      signal.throwIfAborted();
    }
    // A new first page replaced this one while the request ran.
    if (get(internalPageRequest$) !== firstPage) {
      return;
    }
    // The button below the list turns into a retry, as a failed first page
    // shows its own; the rows already loaded stay.
    if (result.status === "rejected") {
      set(internalLaterPages$, { firstPage, loaded, status: "error" });
      return;
    }
    set(internalLaterPages$, {
      firstPage,
      loaded: {
        events: [...(loaded?.events ?? []), ...result.value.events],
        nextCursor: result.value.nextCursor,
      },
      status: "idle",
    });
  },
);
