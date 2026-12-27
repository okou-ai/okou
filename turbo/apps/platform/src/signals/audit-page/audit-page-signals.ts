import { auditEventsContract } from "@okouai/api-contracts/client/audit-events";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { command, computed, state } from "ccstate";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import {
  reloadAuditPermissions$,
  setAuditPermissionQuery$,
} from "./audit-permissions.ts";
import {
  AUDIT_PAGE_LIMIT,
  computeSinceIso,
  DEFAULT_AUDIT_FILTERS,
  isActionCompatibleWithType,
  isResourceCompatibleWithType,
  type AuditFilters,
} from "./audit-page-model.ts";

export type AuditFilterChange = Partial<AuditFilters> | "permissions" | "clear";
const history$ = state<{
  session: string | null;
  filters: AuditFilters;
  page: AuditPageData | null;
} | null>(null);
const permissions$ = state(false);

const currentHistory$ = computed((get) => {
  const history = get(history$);
  return history?.session === get(authenticatedSessionKey$) ? history : null;
});

export const auditFilters$ = computed((get) => {
  return get(currentHistory$)?.filters ?? DEFAULT_AUDIT_FILTERS;
});
export const showAuditPermissions$ = computed((get) => {
  return get(permissions$);
});

// Every page of the same search uses the same time boundary.
const query$ = computed((get) => {
  const { type, action, timeRange, resource, runId } = get(auditFilters$);
  const since = computeSinceIso(timeRange, now());
  return {
    ...(type !== "all" && { type }),
    ...(action !== "all" && { action }),
    ...(resource?.kind === "connector" && { connectorSlug: resource.id }),
    ...(resource?.kind === "custom_connector" && {
      customConnectorId: resource.id,
    }),
    ...(resource?.kind === "remote_device" && { deviceId: resource.id }),
    ...(runId && { runId }),
    ...(since && { since }),
    limit: AUDIT_PAGE_LIMIT,
  };
});

export interface AuditPageData {
  readonly events: readonly AuditEvent[];
  readonly nextCursor: string | null;
}

export const auditLoadedPages$ = computed((get) => {
  return get(currentHistory$)?.page ?? null;
});

export const auditPage$ = computed(async (get): Promise<AuditPageData> => {
  const query = get(query$);
  const client = get(apiClient$)(auditEventsContract);
  const result = await accept(client.list({ query }), [200]);
  return result.body;
});

export const prepareAuditHistory$ = command(
  ({ get, set }, filters: Partial<AuditFilters>) => {
    set(permissions$, false);
    set(history$, {
      session: get(authenticatedSessionKey$),
      filters: { ...DEFAULT_AUDIT_FILTERS, ...filters },
      page: null,
    });
  },
);

export const refreshAuditHistory$ = command(({ get, set }) => {
  set(prepareAuditHistory$, get(auditFilters$));
});

export const changeAuditFilters$ = command(
  ({ get, set }, change: AuditFilterChange) => {
    if (change === "permissions") {
      set(permissions$, true);
      set(setAuditPermissionQuery$, "");
      set(reloadAuditPermissions$);
      return;
    }
    const current = get(auditFilters$);
    if (change !== "clear" && change.type === current.type) {
      set(permissions$, false);
      return;
    }
    const next =
      change === "clear" ? DEFAULT_AUDIT_FILTERS : { ...current, ...change };
    const resource = isResourceCompatibleWithType(next.resource, next.type)
      ? next.resource
      : null;
    set(prepareAuditHistory$, {
      ...next,
      action: isActionCompatibleWithType(next.action, next.type)
        ? next.action
        : "all",
      resource,
      choices: resource ? next.choices : [],
    });
  },
);

export const loadMoreAuditEvents$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const history = get(currentHistory$);
    if (!history) {
      return;
    }
    const page = history.page ?? (await get(auditPage$));
    if (!page.nextCursor || get(currentHistory$) !== history) {
      return;
    }
    const result = await accept(
      get(apiClient$)(auditEventsContract).list({
        query: { ...get(query$), before: page.nextCursor },
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    signal.throwIfAborted();
    if (get(currentHistory$) === history) {
      set(history$, {
        ...history,
        page: {
          events: [...page.events, ...result.body.events],
          nextCursor: result.body.nextCursor,
        },
      });
    }
  },
);
