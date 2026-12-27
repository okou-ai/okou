import {
  openAuditPermissions$,
  resetAuditPermissions$,
} from "./audit-permissions.ts";
import { auditEventsContract } from "@okouai/api-contracts/client/audit-events";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { command, computed, state } from "ccstate";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { resetSignal } from "../utils.ts";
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

// The filters outlive the section: the device menu sets them before Settings
// mounts it, and a remount reads the same ones.
const internalFilters$ = state<AuditFilters>(DEFAULT_AUDIT_FILTERS);
const internalShowPermissions$ = state(false);
export const showAuditPermissions$ = computed((get) => {
  return get(internalShowPermissions$);
});
const internalAnchorMs$ = state(0);
const internalObservedSession$ = state<string | null>(null);
const internalObservedResources$ = state<
  ReadonlyMap<string, AuditResourceOption>
>(new Map());
const internalLaterPages$ = state<AuditPageData | null>(null);
const revision$ = state(0);
const resetAuditPagination$ = resetSignal();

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

export const auditPage$ = computed(async (get): Promise<AuditPageData> => {
  get(revision$);
  get(authenticatedSessionKey$);
  const query = buildListQuery(
    get(internalFilters$),
    undefined,
    get(internalAnchorMs$),
  );
  const result = await accept(
    get(apiClient$)(auditEventsContract).list({ query }),
    [200],
  );
  return result.body;
});
export const auditAppendedPage$ = computed((get) => {
  return get(internalObservedSession$) === get(authenticatedSessionKey$)
    ? get(internalLaterPages$)
    : null;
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
    ...(filters.runId ? { runId: filters.runId } : {}),
    ...(since ? { since } : {}),
    ...(before ? { before } : {}),
    limit: AUDIT_PAGE_LIMIT,
  };
}

const rememberResources$ = command(({ get, set }, page: AuditPageData) => {
  const session = get(authenticatedSessionKey$);
  const current = get(auditObservedResources$);
  set(internalObservedSession$, session);
  set(
    internalObservedResources$,
    mergeObservedResources(
      current,
      page.events,
      i18n.t(($) => {
        return $.auditHistory.fallbacks.connector;
      }),
    ),
  );
});
const applyFilters$ = command(
  async ({ get, set }, next: AuditFilters, signal: AbortSignal) => {
    signal.throwIfAborted();
    set(resetAuditPagination$);
    set(internalLaterPages$, null);
    set(internalFilters$, next);
    set(internalAnchorMs$, now());
    set(revision$, (n) => {
      return n + 1;
    });
    const current = get(auditPage$);
    const page = await current;
    signal.throwIfAborted();
    if (get(auditPage$) === current) {
      set(rememberResources$, page);
    }
  },
);
export const closeAuditSection$ = command(({ set }) => {
  set(internalShowPermissions$, false);
  set(resetAuditPermissions$);
  set(resetAuditPagination$);
  set(internalLaterPages$, null);
});
export const enterAuditSection$ = command(
  ({ get, set }, signal: AbortSignal) => {
    return set(applyFilters$, get(internalFilters$), signal);
  },
);

export const prepareAuditHistory$ = command(
  ({ set }, filters: Partial<AuditFilters>) => {
    set(internalShowPermissions$, false);
    set(internalFilters$, { ...DEFAULT_AUDIT_FILTERS, ...filters });
  },
);

export const selectAuditTab$ = command(
  (
    { get, set },
    type: AuditTypeFilter | "permissions",
    signal: AbortSignal,
  ) => {
    set(internalShowPermissions$, type === "permissions");
    if (type === "permissions") {
      set(openAuditPermissions$, signal);
      return Promise.resolve();
    }
    set(resetAuditPermissions$);
    const current = get(internalFilters$);
    if (current.type === type) {
      return Promise.resolve();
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

export const clearAllAuditFilters$ = command(({ set }, signal: AbortSignal) => {
  return set(applyFilters$, DEFAULT_AUDIT_FILTERS, signal);
});

export const retryAuditPage$ = enterAuditSection$;
export const loadMoreAuditEvents$ = command(
  async ({ get, set }, signal: AbortSignal): Promise<void> => {
    const firstPage = get(auditPage$);
    const first = await firstPage;
    signal.throwIfAborted();
    if (get(auditPage$) !== firstPage) {
      return;
    }
    const loaded = get(auditAppendedPage$);
    const cursor = (loaded ?? first).nextCursor;
    if (cursor === null) {
      return;
    }
    const owner = set(resetAuditPagination$, signal);
    const result = await accept(
      get(apiClient$)(auditEventsContract).list({
        query: buildListQuery(
          get(internalFilters$),
          cursor,
          get(internalAnchorMs$),
        ),
        fetchOptions: { signal: owner },
      }),
      [200],
      owner,
    );
    signal.throwIfAborted();
    owner.throwIfAborted();
    if (get(auditPage$) !== firstPage) {
      return;
    }
    const page = result.body;
    set(rememberResources$, page);
    set(internalLaterPages$, {
      events: [...(loaded?.events ?? []), ...page.events],
      nextCursor: page.nextCursor,
    });
  },
);
