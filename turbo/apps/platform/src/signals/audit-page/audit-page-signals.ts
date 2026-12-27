import { auditEventsContract } from "@okouai/api-contracts/client/audit-events";
import { connectorSlugSchema } from "@okouai/api-contracts/contracts/connector-identity";
import { command, computed, state } from "ccstate";
import { iso, uuid } from "zod";
import { accept } from "../../lib/accept.ts";
import { now } from "../../lib/time.ts";
import { apiClient$ } from "../api-client.ts";
import { authenticatedSessionKey$ } from "../auth.ts";
import { searchParams$, updateSearchParams$ } from "../route.ts";
import {
  reloadAuditPermissions$,
  setAuditPermissionQuery$,
} from "./audit-permissions.ts";
import {
  AUDIT_PAGE_LIMIT,
  AUDIT_TIME_RANGES,
  computeSinceIso,
  hasActiveAuditFilters,
  isActionCompatibleWithType,
  isResourceCompatibleWithType,
  parseAuditActionFilter,
  type AuditFilters,
} from "./audit-page-model.ts";

export type AuditFilterChange = Partial<AuditFilters> | "permissions" | "clear";

export function clearAuditParams(params: URLSearchParams) {
  for (const key of [
    "auditType",
    "auditAction",
    "auditRange",
    "auditResource",
    "auditRun",
    "auditPermissions",
    "auditPage",
    "auditUntil",
  ]) {
    params.delete(key);
  }
}

function readResource(key: string | null): AuditFilters["resource"] {
  if (!key) {
    return null;
  }
  const [kind, id, extra] = key.split(":");
  if (!id || extra !== undefined) {
    return null;
  }
  if (
    (kind === "connector" && connectorSlugSchema.safeParse(id).success) ||
    ((kind === "remote_device" || kind === "custom_connector") &&
      uuid().safeParse(id).success)
  ) {
    return { key, kind, id };
  }
  return null;
}

export const auditFilters$ = computed((get): AuditFilters => {
  const params = get(searchParams$);
  const tab = params.get("auditType");
  const type = tab === "connector" || tab === "remote_device" ? tab : "all";
  const action = parseAuditActionFilter(params.get("auditAction"));
  const resource = readResource(params.get("auditResource"));
  return {
    type,
    action: isActionCompatibleWithType(action, type) ? action : "all",
    resource: isResourceCompatibleWithType(resource, type) ? resource : null,
    timeRange:
      AUDIT_TIME_RANGES.find((range) => {
        return range === params.get("auditRange");
      }) ?? "any",
    runId: uuid().safeParse(params.get("auditRun")).data ?? null,
  };
});

export const showAuditPermissions$ = computed((get) => {
  return get(searchParams$).has("auditPermissions");
});
export const auditPageNumber$ = computed((get) => {
  const page = Number(get(searchParams$).get("auditPage"));
  return Number.isSafeInteger(page) && page > 0 ? page : 1;
});

const reload$ = state(0);
export const refreshAuditHistory$ = command(({ get, set }) => {
  set(reload$, (value) => {
    return value + 1;
  });
  if (get(showAuditPermissions$)) {
    set(setAuditPermissionQuery$, "");
    set(reloadAuditPermissions$);
  }
});

// Keep one time window across numbered pages, even when newer events arrive.
const auditWindow$ = computed((get) => {
  get(authenticatedSessionKey$);
  get(reload$);
  return { limit: AUDIT_PAGE_LIMIT, until: new Date(now()).toISOString() };
});

const auditUntil$ = computed((get) => {
  const until = get(searchParams$).get("auditUntil");
  return iso.datetime().safeParse(until).data ?? get(auditWindow$).until;
});

// Share the initial query with the resource menu when filtering narrows the page.
const recentActivity$ = computed(async (get) => {
  const client = get(apiClient$)(auditEventsContract);
  const result = await accept(client.list({ query: get(auditWindow$) }), [200]);
  return result.body;
});

export const auditPage$ = computed(async (get) => {
  const filters = get(auditFilters$);
  const page = get(auditPageNumber$);
  if (page === 1 && !hasActiveAuditFilters(filters)) {
    return get(recentActivity$);
  }
  const { limit } = get(auditWindow$);
  const { type, action, timeRange, resource, runId } = filters;
  const until = get(auditUntil$);
  const query = {
    page,
    limit,
    type: type === "all" ? undefined : type,
    action: action === "all" ? undefined : action,
    connectorSlug: resource?.kind === "connector" ? resource.id : undefined,
    customConnectorId:
      resource?.kind === "custom_connector" ? resource.id : undefined,
    deviceId: resource?.kind === "remote_device" ? resource.id : undefined,
    runId: runId ?? undefined,
    since: computeSinceIso(timeRange, Date.parse(until)),
    until,
  };
  const client = get(apiClient$)(auditEventsContract);
  const result = await accept(client.list({ query }), [200]);
  return result.body;
});

export const auditResourceEvents$ = computed(async (get) => {
  const page = get(auditPage$);
  if (!get(auditFilters$).resource) {
    return (await page).events;
  }
  const [recent, current] = await Promise.all([get(recentActivity$), page]);
  return [...recent.events, ...current.events];
});

export type AuditPageData = Awaited<ReturnType<typeof auditPage$.read>>;

export const changeAuditPage$ = command(({ get, set }, page: number) => {
  const params = new URLSearchParams(get(searchParams$));
  if (page > 1) {
    params.set("auditPage", String(page));
    params.set("auditUntil", get(auditUntil$));
  } else {
    params.delete("auditPage");
    params.delete("auditUntil");
  }
  set(updateSearchParams$, params);
});

export const changeAuditFilters$ = command(
  ({ get, set }, change: AuditFilterChange) => {
    const params = new URLSearchParams(get(searchParams$));
    if (change === "permissions") {
      params.set("auditPermissions", "1");
      set(setAuditPermissionQuery$, "");
      set(reloadAuditPermissions$);
      set(updateSearchParams$, params);
      return;
    }
    clearAuditParams(params);
    if (change !== "clear") {
      const { type, action, resource, timeRange, runId } = {
        ...get(auditFilters$),
        ...change,
      };
      if (type !== "all") {
        params.set("auditType", type);
      }
      if (action !== "all" && isActionCompatibleWithType(action, type)) {
        params.set("auditAction", action);
      }
      if (resource && isResourceCompatibleWithType(resource, type)) {
        params.set("auditResource", resource.key);
      }
      if (timeRange !== "any") {
        params.set("auditRange", timeRange);
      }
      if (runId) {
        params.set("auditRun", runId);
      }
    }
    set(updateSearchParams$, params);
  },
);
