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
  type AuditFilters,
  type AuditResourceOption,
} from "./audit-page-model.ts";

type ObservedResources = ReadonlyMap<string, AuditResourceOption>;
export type AuditFilterChange = Partial<AuditFilters> | "permissions" | "clear";
export interface AuditPageData {
  readonly observed: ObservedResources;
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
const internalObservedResources$ = state<ObservedResources>(new Map());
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
  const observed = get(auditObservedResources$);
  const query = buildListQuery(
    get(internalFilters$),
    undefined,
    get(internalAnchorMs$),
  );
  const result = await accept(
    get(apiClient$)(auditEventsContract).list({ query }),
    [200],
  );
  return {
    ...result.body,
    observed: observePage(observed, result.body.events),
  };
});

function observePage(
  previous: ObservedResources,
  events: readonly AuditEvent[],
) {
  return mergeObservedResources(
    previous,
    events,
    i18n.t(($) => {
      return $.auditHistory.fallbacks.connector;
    }),
  );
}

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

// Opening or retrying only changes the query inputs. A failed or superseded
// read has no effects on Settings or on the next list of resource options.
export const refreshAuditHistory$ = command(({ get, set }) => {
  const session = get(authenticatedSessionKey$);
  if (session !== get(internalObservedSession$)) {
    set(internalObservedResources$, new Map());
    set(internalObservedSession$, session);
  }
  set(resetAuditPagination$);
  set(internalLaterPages$, null);
  set(internalAnchorMs$, now());
  set(revision$, (n) => {
    return n + 1;
  });
});

export const closeAuditSection$ = command(({ set }) => {
  set(internalShowPermissions$, false);
  set(resetAuditPermissions$);
  set(resetAuditPagination$);
  set(internalLaterPages$, null);
});
export const prepareAuditHistory$ = command(
  ({ set }, filters: Partial<AuditFilters>) => {
    set(internalShowPermissions$, false);
    set(internalFilters$, { ...DEFAULT_AUDIT_FILTERS, ...filters });
  },
);

export const changeAuditFilters$ = command(
  (
    { get, set },
    change: AuditFilterChange,
    observed: ObservedResources,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    set(internalShowPermissions$, change === "permissions");
    if (change === "permissions") {
      set(openAuditPermissions$, signal);
      return;
    }
    set(resetAuditPermissions$);
    const current = get(internalFilters$);
    const next =
      change === "clear" ? DEFAULT_AUDIT_FILTERS : { ...current, ...change };
    // Returning from Permissions to the same tab retains its loaded pages.
    if (change !== "clear" && change.type === current.type) {
      return;
    }
    // Carry forward names from the visible results, including historical
    // devices that are missing from the current directory.
    set(internalObservedResources$, observed);
    set(internalFilters$, {
      ...next,
      action: isActionCompatibleWithType(next.action, next.type)
        ? next.action
        : "all",
      resourceKey: isResourceCompatibleWithType(next.resourceKey, next.type)
        ? next.resourceKey
        : "all",
    });
    set(refreshAuditHistory$);
  },
);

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
    set(internalLaterPages$, {
      observed: observePage((loaded ?? first).observed, page.events),
      events: [...(loaded?.events ?? []), ...page.events],
      nextCursor: page.nextCursor,
    });
  },
);
