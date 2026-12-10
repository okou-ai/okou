import type {
  AuditAction,
  AuditActorType,
  AuditEvent,
  AuditOutcome,
  AuditType,
} from "@okouai/api-contracts/contracts/audit-events";
import type { RemoteDeviceDirectoryItem } from "@okouai/api-contracts/contracts/remote-devices";
import { uuid } from "zod";

export type AuditTypeFilter = "all" | AuditType;
export type AuditActionFilter = "all" | AuditAction;
export type AuditOutcomeFilter = "all" | AuditOutcome;
export type AuditActorFilter = "all" | AuditActorType;
export type AuditTimeRange = "any" | "24h" | "7d" | "30d";
export type AuditPageSize = 25 | 50 | 100;

type AuditResourceKind = "connector" | "custom_connector" | "remote_device";

interface AuditResourceSelection {
  readonly kind: AuditResourceKind;
  readonly value: string;
}

export interface AuditResourceOption extends AuditResourceSelection {
  readonly key: string;
  readonly label: string;
  readonly deleted: boolean;
}

export interface AuditFilters {
  readonly type: AuditTypeFilter;
  readonly action: AuditActionFilter;
  readonly outcome: AuditOutcomeFilter;
  readonly actorType: AuditActorFilter;
  readonly timeRange: AuditTimeRange;
  readonly resourceKey: string;
  readonly q: string;
  readonly threadId: string | null;
  readonly runId: string | null;
  readonly limit: AuditPageSize;
}

const DEFAULT_AUDIT_PAGE_SIZE: AuditPageSize = 25;

export const AUDIT_PAGE_SIZES: readonly AuditPageSize[] = [25, 50, 100];

export const AUDIT_TIME_RANGES: readonly AuditTimeRange[] = [
  "any",
  "24h",
  "7d",
  "30d",
];

const CONNECTOR_AUDIT_ACTIONS: readonly AuditAction[] = Object.freeze([
  "request.completed",
  "account.connected",
  "account.reconnected",
  "account.credentials_refreshed",
  "account.renamed",
  "account.default_changed",
  "account.access_changed",
  "account.selected",
  "account.disconnected",
  "account.reconnect_required",
  "permission.changed",
  "connector.created",
  "connector.updated",
  "connector.deleted",
]);

const REMOTE_DEVICE_AUDIT_ACTIONS: readonly AuditAction[] = Object.freeze([
  "operation.completed",
  "session.started",
  "session.ended",
  "connection.accessed",
  "connection.access_changed",
  "connection.created",
  "connection.updated",
  "connection.deleted",
  "connection.moved",
  "connection.host_key_reset",
  "device.created",
  "device.renamed",
  "device.access_changed",
  "device.deleted",
  "credential.created",
  "credential.updated",
  "credential.deleted",
]);

const TIME_RANGE_MS: Record<
  Exclude<AuditTimeRange, "any">,
  number
> = Object.freeze({
  "24h": 24 * 60 * 60 * 1000,
  "7d": 7 * 24 * 60 * 60 * 1000,
  "30d": 30 * 24 * 60 * 60 * 1000,
});

export function parseAuditActionFilter(
  value: string | null,
): AuditActionFilter {
  if (
    value !== null &&
    ((CONNECTOR_AUDIT_ACTIONS as readonly string[]).includes(value) ||
      (REMOTE_DEVICE_AUDIT_ACTIONS as readonly string[]).includes(value))
  ) {
    return value as AuditAction;
  }
  return "all";
}

export function parseAuditOutcomeFilter(
  value: string | null,
): AuditOutcomeFilter {
  if (value === "success" || value === "failure" || value === "denied") {
    return value;
  }
  return "all";
}

export function parseAuditActorFilter(value: string | null): AuditActorFilter {
  if (value === "user" || value === "agent" || value === "system") {
    return value;
  }
  return "all";
}

function parseAuditTypeFilter(value: string | null): AuditTypeFilter {
  if (value === "connector" || value === "remote_device") {
    return value;
  }
  return "all";
}

export const DEFAULT_AUDIT_FILTERS: AuditFilters = Object.freeze({
  type: "all",
  action: "all",
  outcome: "all",
  actorType: "all",
  timeRange: "any",
  resourceKey: "all",
  q: "",
  threadId: null,
  runId: null,
  limit: DEFAULT_AUDIT_PAGE_SIZE,
});

export function isSplitLayoutType(type: AuditTypeFilter): type is AuditType {
  return type === "connector" || type === "remote_device";
}

export function actionsForAuditType(
  type: AuditTypeFilter,
): readonly AuditAction[] {
  if (type === "connector") {
    return CONNECTOR_AUDIT_ACTIONS;
  }
  if (type === "remote_device") {
    return REMOTE_DEVICE_AUDIT_ACTIONS;
  }
  return [...CONNECTOR_AUDIT_ACTIONS, ...REMOTE_DEVICE_AUDIT_ACTIONS];
}

export function isActionCompatibleWithType(
  action: AuditActionFilter,
  type: AuditTypeFilter,
): boolean {
  if (action === "all" || type === "all") {
    return true;
  }
  return type === "connector"
    ? CONNECTOR_AUDIT_ACTIONS.includes(action)
    : REMOTE_DEVICE_AUDIT_ACTIONS.includes(action);
}

function encodeResourceKey(kind: AuditResourceKind, value: string) {
  return `${kind}:${value}`;
}

export function parseResourceKey(key: string): AuditResourceSelection | null {
  if (key.startsWith("connector:")) {
    const value = key.slice("connector:".length);
    return value.length > 0 && value.length <= 64
      ? { kind: "connector", value }
      : null;
  }
  if (key.startsWith("custom_connector:")) {
    const value = key.slice("custom_connector:".length);
    return uuid().safeParse(value).success
      ? { kind: "custom_connector", value }
      : null;
  }
  if (key.startsWith("remote_device:")) {
    const value = key.slice("remote_device:".length);
    return uuid().safeParse(value).success
      ? { kind: "remote_device", value }
      : null;
  }
  return null;
}

export function isResourceCompatibleWithType(
  resourceKey: string,
  type: AuditTypeFilter,
): boolean {
  if (resourceKey === "all" || type === "all") {
    return true;
  }
  const parsed = parseResourceKey(resourceKey);
  if (!parsed) {
    return false;
  }
  return type === "remote_device"
    ? parsed.kind === "remote_device"
    : parsed.kind !== "remote_device";
}

function parseTimeRange(value: string | null): AuditTimeRange {
  if (value === "24h" || value === "7d" || value === "30d") {
    return value;
  }
  return "any";
}

function parsePageSize(value: string | null): AuditPageSize {
  if (value === "50") {
    return 50;
  }
  if (value === "100") {
    return 100;
  }
  return 25;
}

function parseOptionalUuid(value: string | null): string | null {
  if (!value) {
    return null;
  }
  return uuid().safeParse(value).success ? value : null;
}

export function parseAuditFilterSearchParams(
  params: URLSearchParams,
): AuditFilters {
  const type = parseAuditTypeFilter(params.get("type"));
  const rawAction = parseAuditActionFilter(params.get("action"));
  const action = isActionCompatibleWithType(rawAction, type)
    ? rawAction
    : "all";
  const outcome = parseAuditOutcomeFilter(params.get("outcome"));
  const actorType = parseAuditActorFilter(params.get("actor"));

  const rawResource = params.get("resource") ?? "all";
  const resourceKey =
    rawResource !== "all" &&
    parseResourceKey(rawResource) !== null &&
    isResourceCompatibleWithType(rawResource, type)
      ? rawResource
      : "all";

  return {
    type,
    action,
    outcome,
    actorType,
    timeRange: parseTimeRange(params.get("range")),
    resourceKey,
    q: (params.get("q") ?? "").slice(0, 200),
    threadId: parseOptionalUuid(params.get("threadId")),
    runId: parseOptionalUuid(params.get("runId")),
    limit: parsePageSize(params.get("limit")),
  };
}

export function buildAuditFilterSearchParams(
  filters: AuditFilters,
): URLSearchParams {
  const params = new URLSearchParams();
  if (filters.type !== "all") {
    params.set("type", filters.type);
  }
  if (filters.action !== "all") {
    params.set("action", filters.action);
  }
  if (filters.outcome !== "all") {
    params.set("outcome", filters.outcome);
  }
  if (filters.actorType !== "all") {
    params.set("actor", filters.actorType);
  }
  if (filters.timeRange !== "any") {
    params.set("range", filters.timeRange);
  }
  if (filters.resourceKey !== "all") {
    params.set("resource", filters.resourceKey);
  }
  const trimmedQuery = filters.q.trim();
  if (trimmedQuery.length > 0) {
    params.set("q", trimmedQuery);
  }
  if (filters.threadId) {
    params.set("threadId", filters.threadId);
  }
  if (filters.runId) {
    params.set("runId", filters.runId);
  }
  if (filters.limit !== DEFAULT_AUDIT_PAGE_SIZE) {
    params.set("limit", String(filters.limit));
  }
  return params;
}

export function hasActiveAuditFilters(filters: AuditFilters): boolean {
  return (
    filters.type !== "all" ||
    filters.action !== "all" ||
    filters.outcome !== "all" ||
    filters.actorType !== "all" ||
    filters.timeRange !== "any" ||
    filters.resourceKey !== "all" ||
    filters.q.trim().length > 0 ||
    filters.threadId !== null ||
    filters.runId !== null
  );
}

export function computeSinceIso(
  range: AuditTimeRange,
  anchorMs: number,
): string | undefined {
  if (range === "any") {
    return undefined;
  }
  return new Date(anchorMs - TIME_RANGE_MS[range]).toISOString();
}

export function formatShortId(id: string, head = 6, tail = 4): string {
  if (id.length <= head + tail + 1) {
    return id;
  }
  return `${id.slice(0, head)}…${id.slice(-tail)}`;
}

export function formatConnectorSlug(slug: string): string {
  return slug
    .split(/[-_]+/u)
    .filter(Boolean)
    .map((segment) => {
      return segment.charAt(0).toUpperCase() + segment.slice(1);
    })
    .join(" ");
}

interface ResolvedPrimaryResource {
  readonly name: string;
  readonly secondary: string | null;
  readonly deleted: boolean;
}

function nonEmptyTrimmed(value: string | null | undefined): string | null {
  const trimmed = value?.trim();
  return trimmed && trimmed.length > 0 ? trimmed : null;
}

function formatFallbackResource(prefix: string, id: string | null): string {
  return id ? `${prefix} ${formatShortId(id, 4, 4)}` : prefix;
}

function resolveRemoteDeviceResource(
  event: AuditEvent,
  snapshot: string | null,
  fallbackDevice: string,
): ResolvedPrimaryResource {
  const name =
    nonEmptyTrimmed(event.deviceName) ??
    snapshot ??
    formatFallbackResource(fallbackDevice, event.deviceId);
  return {
    name,
    secondary: snapshot && snapshot !== name ? snapshot : null,
    deleted: event.deviceId !== null && event.deviceName === null,
  };
}

function resolveConnectorResource(
  event: AuditEvent,
  snapshot: string | null,
  fallbackConnector: string,
): ResolvedPrimaryResource {
  const slugLabel = event.connectorSlug
    ? formatConnectorSlug(event.connectorSlug)
    : null;
  const name =
    nonEmptyTrimmed(event.customConnectorName) ??
    slugLabel ??
    snapshot ??
    formatFallbackResource(fallbackConnector, event.customConnectorId);
  return {
    name,
    secondary: snapshot && snapshot !== name ? snapshot : null,
    deleted:
      event.customConnectorId !== null && event.customConnectorName === null,
  };
}

export function resolveEventPrimaryResource(
  event: AuditEvent,
  fallbackConnector: string,
  fallbackDevice: string,
): ResolvedPrimaryResource {
  const snapshot = nonEmptyTrimmed(event.details.displayName);
  if (event.type === "remote_device") {
    return resolveRemoteDeviceResource(event, snapshot, fallbackDevice);
  }
  return resolveConnectorResource(event, snapshot, fallbackConnector);
}

export function mergeObservedResources(
  existing: ReadonlyMap<string, AuditResourceOption>,
  events: readonly AuditEvent[],
  fallbackConnector: string,
  fallbackDevice: string,
): ReadonlyMap<string, AuditResourceOption> {
  let next: Map<string, AuditResourceOption> | null = null;
  const upsert = (option: AuditResourceOption) => {
    const prev = (next ?? existing).get(option.key);
    if (
      prev &&
      prev.label === option.label &&
      prev.deleted === option.deleted
    ) {
      return;
    }
    next ??= new Map(existing);
    next.set(option.key, option);
  };

  for (const event of events) {
    const resolved = resolveEventPrimaryResource(
      event,
      fallbackConnector,
      fallbackDevice,
    );
    if (event.type === "remote_device" && event.deviceId) {
      upsert({
        key: encodeResourceKey("remote_device", event.deviceId),
        kind: "remote_device",
        value: event.deviceId,
        label: resolved.name,
        deleted: resolved.deleted,
      });
    } else if (event.customConnectorId) {
      upsert({
        key: encodeResourceKey("custom_connector", event.customConnectorId),
        kind: "custom_connector",
        value: event.customConnectorId,
        label: resolved.name,
        deleted: resolved.deleted,
      });
    } else if (event.connectorSlug) {
      upsert({
        key: encodeResourceKey("connector", event.connectorSlug),
        kind: "connector",
        value: event.connectorSlug,
        label: resolved.name,
        deleted: false,
      });
    }
  }
  return next ?? existing;
}

export function combineResourceOptions(
  observed: ReadonlyMap<string, AuditResourceOption>,
  devices: readonly RemoteDeviceDirectoryItem[],
  type: AuditTypeFilter,
): readonly AuditResourceOption[] {
  const merged = new Map(observed);
  for (const device of devices) {
    const key = encodeResourceKey("remote_device", device.id);
    merged.set(key, {
      key,
      kind: "remote_device",
      value: device.id,
      label: device.displayName,
      deleted: false,
    });
  }
  return [...merged.values()]
    .filter((option) => {
      return isResourceCompatibleWithType(option.key, type);
    })
    .sort((left, right) => {
      return left.label.localeCompare(right.label);
    });
}

export type AuditJourneyScopeKind = "connector" | "remote_device" | "mixed";

interface AuditJourneyGroupBase {
  readonly key: string;
  readonly scopeKind: AuditJourneyScopeKind;
  readonly latestOccurredAt: string;
  readonly earliestOccurredAt: string;
  /** Steps in reverse chronological order, matching the audit list. */
  readonly steps: readonly AuditEvent[];
}

export type AuditJourneyGroup =
  | (AuditJourneyGroupBase & {
      readonly kind: "thread";
      readonly threadId: string;
      readonly threadTitle: string | null;
      readonly runIds: readonly string[];
    })
  | (AuditJourneyGroupBase & {
      readonly kind: "run";
      readonly runId: string;
    })
  | (AuditJourneyGroupBase & {
      readonly kind: "user_changes" | "system_activity";
    });

type MutableJourneyGroup =
  | {
      readonly key: string;
      readonly kind: "thread";
      readonly threadId: string;
      threadTitle: string | null;
      readonly newestFirst: [AuditEvent, ...AuditEvent[]];
    }
  | {
      readonly key: string;
      readonly kind: "run";
      readonly runId: string;
      readonly newestFirst: [AuditEvent, ...AuditEvent[]];
    }
  | {
      readonly key: string;
      readonly kind: "user_changes" | "system_activity";
      readonly newestFirst: [AuditEvent, ...AuditEvent[]];
    };

function resolveScopeKind(steps: readonly AuditEvent[]): AuditJourneyScopeKind {
  let hasConnector = false;
  let hasRemote = false;
  for (const step of steps) {
    if (step.type === "connector") {
      hasConnector = true;
    } else {
      hasRemote = true;
    }
  }
  if (hasConnector && hasRemote) {
    return "mixed";
  }
  return hasRemote ? "remote_device" : "connector";
}

function finalizeJourneyGroup(group: MutableJourneyGroup): AuditJourneyGroup {
  const newest = group.newestFirst[0];
  const steps = [...group.newestFirst];
  const base: AuditJourneyGroupBase = {
    key: group.key,
    scopeKind: resolveScopeKind(steps),
    latestOccurredAt: newest.occurredAt,
    earliestOccurredAt:
      group.newestFirst[group.newestFirst.length - 1].occurredAt,
    steps,
  };
  if (group.kind === "thread") {
    const runIdSet = new Set<string>();
    for (const step of steps) {
      if (step.runId) {
        runIdSet.add(step.runId);
      }
    }
    return {
      ...base,
      kind: "thread",
      threadId: group.threadId,
      threadTitle: group.threadTitle,
      runIds: [...runIdSet],
    };
  }
  if (group.kind === "run") {
    return {
      ...base,
      kind: "run",
      runId: group.runId,
    };
  }
  return {
    ...base,
    kind: group.kind,
  };
}

/**
 * Group newest-first audit events into conversation/run task journeys.
 * Events without a thread or run collapse only when adjacent under the same
 * actor family so manual configuration edits preserve chronological position.
 */
export function buildAuditJourneyGroups(
  events: readonly AuditEvent[],
): readonly AuditJourneyGroup[] {
  const ordered: MutableJourneyGroup[] = [];
  const threads = new Map<
    string,
    Extract<MutableJourneyGroup, { readonly kind: "thread" }>
  >();
  const runs = new Map<
    string,
    Extract<MutableJourneyGroup, { readonly kind: "run" }>
  >();
  let standaloneIndex = 0;

  for (const event of events) {
    if (event.threadId) {
      const existing = threads.get(event.threadId);
      if (existing) {
        const title = nonEmptyTrimmed(event.threadTitle);
        if (!existing.threadTitle && title) {
          existing.threadTitle = title;
        }
        existing.newestFirst.push(event);
      } else {
        const group: Extract<MutableJourneyGroup, { readonly kind: "thread" }> =
          {
            key: `thread:${event.threadId}`,
            kind: "thread",
            threadId: event.threadId,
            threadTitle: nonEmptyTrimmed(event.threadTitle),
            newestFirst: [event],
          };
        threads.set(event.threadId, group);
        ordered.push(group);
      }
      continue;
    }

    if (event.runId) {
      const existing = runs.get(event.runId);
      if (existing) {
        existing.newestFirst.push(event);
      } else {
        const group: Extract<MutableJourneyGroup, { readonly kind: "run" }> = {
          key: `run:${event.runId}`,
          kind: "run",
          runId: event.runId,
          newestFirst: [event],
        };
        runs.set(event.runId, group);
        ordered.push(group);
      }
      continue;
    }

    const kind =
      event.actorType === "user" ? "user_changes" : "system_activity";
    const previous = ordered.at(-1);
    if (previous?.kind === kind) {
      previous.newestFirst.push(event);
    } else {
      standaloneIndex += 1;
      ordered.push({
        key: `${kind}:${String(standaloneIndex)}`,
        kind,
        newestFirst: [event],
      });
    }
  }

  return ordered.map(finalizeJourneyGroup);
}

interface AuditDaySection {
  readonly dayKey: string;
  readonly sampleDate: Date;
  readonly events: readonly AuditEvent[];
}

export function groupEventsByDay(
  events: readonly AuditEvent[],
  dayKeyOf: (date: Date) => string,
): readonly AuditDaySection[] {
  const sections: {
    readonly dayKey: string;
    readonly sampleDate: Date;
    readonly events: AuditEvent[];
  }[] = [];
  for (const event of events) {
    const sampleDate = new Date(event.occurredAt);
    const dayKey = dayKeyOf(sampleDate);
    const previous = sections.at(-1);
    if (previous?.dayKey === dayKey) {
      previous.events.push(event);
    } else {
      sections.push({ dayKey, sampleDate, events: [event] });
    }
  }
  return sections;
}
