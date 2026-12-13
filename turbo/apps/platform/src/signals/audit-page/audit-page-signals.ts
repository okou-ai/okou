import { auditEventsContract } from "@okouai/api-contracts/client/audit-events";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { command, computed, state } from "ccstate";
import { animationFrame } from "signal-timers";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { pageSignal$ } from "../page-signal.ts";
import { replaceSearchParams$ } from "../route.ts";
import { debounceCommand, onRef, resetSignal } from "../utils.ts";
import {
  buildAuditFilterSearchParams,
  computeSinceIso,
  DEFAULT_AUDIT_FILTERS,
  isActionCompatibleWithType,
  isResourceCompatibleWithType,
  mergeObservedResources,
  parseAuditFilterSearchParams,
  parseResourceKey,
  type AuditActionFilter,
  type AuditActorFilter,
  type AuditFilters,
  type AuditOutcomeFilter,
  type AuditPageSize,
  type AuditResourceOption,
  type AuditTimeRange,
  type AuditTypeFilter,
} from "./audit-page-model.ts";

export interface AuditPageData {
  readonly events: readonly AuditEvent[];
  readonly nextCursor: string | null;
  readonly pageIndex: number;
  readonly limit: AuditPageSize;
}

const SEARCH_DEBOUNCE_MS = 250;

const internalFilters$ = state<AuditFilters>(DEFAULT_AUDIT_FILTERS);
const internalSearchInput$ = state("");
const internalCursorStack$ = state<readonly string[]>([]);
const internalAnchorMs$ = state(0);
const internalSelectedEventId$ = state<string | null>(null);
const internalDetailTrigger$ = state<HTMLElement | null>(null);
const internalObservedSession$ = state<string | null>(null);
const internalObservedResources$ = state<
  ReadonlyMap<string, AuditResourceOption>
>(new Map());
const internalPageRequest$ = state<Promise<AuditPageData>>(
  Promise.resolve({
    events: [],
    nextCursor: null,
    pageIndex: 0,
    limit: DEFAULT_AUDIT_FILTERS.limit,
  }),
);

const resetFetchSignal$ = resetSignal();
const resetSearchDebounce$ = resetSignal();

export const auditFilters$ = computed((get) => {
  return get(internalFilters$);
});

export const auditSearchInput$ = computed((get) => {
  return get(internalSearchInput$);
});

export const auditSelectedEventId$ = computed((get) => {
  return get(internalSelectedEventId$);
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

function buildListQuery(
  filters: AuditFilters,
  before: string | undefined,
  anchorMs: number,
) {
  const resource =
    filters.resourceKey === "all"
      ? null
      : parseResourceKey(filters.resourceKey);
  const trimmed = filters.q.trim();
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
    ...(trimmed.length > 0 ? { q: trimmed } : {}),
    ...(before ? { before } : {}),
    limit: filters.limit,
  };
}

const fetchAuditPage$ = command(
  ({ get, set }, parentSignal: AbortSignal): Promise<AuditPageData> => {
    const fetchSignal = set(resetFetchSignal$, parentSignal);
    const session = get(authenticatedSessionKey$);
    if (session !== get(internalObservedSession$)) {
      set(internalObservedSession$, session);
      set(internalObservedResources$, new Map());
    }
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
      const fallbackConnector = i18n.t(($) => {
        return $.auditHistory.fallbacks.connector;
      });
      const fallbackDevice = i18n.t(($) => {
        return $.auditHistory.fallbacks.remoteDevice;
      });
      if (get(internalObservedSession$) === session) {
        set(
          internalObservedResources$,
          mergeObservedResources(
            get(internalObservedResources$),
            result.body.events,
            fallbackConnector,
            fallbackDevice,
          ),
        );
      }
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

const commitDebouncedSearch$ = debounceCommand(
  command(({ get, set }, raw: string, debounceSignal: AbortSignal) => {
    debounceSignal.throwIfAborted();
    const current = get(internalFilters$);
    const clipped = raw.slice(0, 200);
    if (current.q.trim() === clipped.trim()) {
      return Promise.resolve(get(internalPageRequest$));
    }
    return set(applyFilters$, { ...current, q: clipped }, get(pageSignal$));
  }),
  SEARCH_DEBOUNCE_MS,
);

export const initializeAuditPageFromRoute$ = command(
  ({ set }, searchParams: URLSearchParams, signal: AbortSignal) => {
    set(resetSearchDebounce$);
    const parsed = parseAuditFilterSearchParams(searchParams);
    set(internalSearchInput$, parsed.q);
    return set(applyFilters$, parsed, signal, false);
  },
);

export const cancelAuditPageWork$ = command(({ set }) => {
  set(resetSearchDebounce$);
  set(resetFetchSignal$);
  set(internalSelectedEventId$, null);
  set(internalDetailTrigger$, null);
});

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

export const setAuditOutcomeFilter$ = command(
  ({ get, set }, outcome: AuditOutcomeFilter, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, outcome }, signal);
  },
);

export const setAuditActorFilter$ = command(
  ({ get, set }, actorType: AuditActorFilter, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, actorType }, signal);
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

export const setAuditPageSize$ = command(
  ({ get, set }, limit: AuditPageSize, signal: AbortSignal) => {
    const current = get(internalFilters$);
    return set(applyFilters$, { ...current, limit }, signal);
  },
);

export const updateAuditSearchInput$ = command(
  ({ set }, raw: string, signal: AbortSignal) => {
    const clipped = raw.slice(0, 200);
    set(internalSearchInput$, clipped);
    const debounceSignal = set(resetSearchDebounce$, signal);
    return set(commitDebouncedSearch$, clipped, debounceSignal);
  },
);

export const clearAuditSearch$ = command(
  ({ get, set }, signal: AbortSignal) => {
    set(resetSearchDebounce$);
    set(internalSearchInput$, "");
    const current = get(internalFilters$);
    if (current.q.length === 0) {
      return Promise.resolve(get(internalPageRequest$));
    }
    return set(applyFilters$, { ...current, q: "" }, signal);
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

export const clearAllAuditFilters$ = command(
  ({ get, set }, signal: AbortSignal) => {
    set(resetSearchDebounce$);
    set(internalSearchInput$, "");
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
