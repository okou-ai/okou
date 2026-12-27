import {
  CONNECTOR_AUDIT_HISTORY_ACTIONS,
  REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS,
} from "@okouai/api-contracts/validators/audit-events";
import type {
  AuditAction,
  AuditEvent,
  AuditType,
} from "@okouai/api-contracts/contracts/audit-events";
import type { RemoteDirectoryDevice } from "@okouai/api-contracts/contracts/remote-devices";
import { computerUseHostKindSchema } from "@okouai/api-contracts/validators/computer-use";

export type AuditTypeFilter = "all" | AuditType;
export type AuditActionFilter = "all" | AuditAction;
export type AuditTimeRange = "any" | "24h" | "7d" | "30d";

interface DeviceOption {
  readonly kind: "remote_device";
  readonly key: string;
  readonly id: string;
  readonly currentName: string | null;
  readonly snapshot: {
    readonly name: string;
    readonly occurredAt: string;
  } | null;
}

export type AuditResourceOption =
  | DeviceOption
  | {
      readonly kind: "connector" | "custom_connector";
      readonly key: string;
      readonly id: string;
      readonly label: string;
      readonly deleted: boolean;
    };

export interface AuditFilters {
  readonly type: AuditTypeFilter;
  readonly action: AuditActionFilter;
  readonly timeRange: AuditTimeRange;
  readonly resource: AuditResourceOption | null;
  readonly choices: readonly AuditResourceOption[];
  readonly runId: string | null;
}

/** Rows fetched per request; "Load more" appends the next page. */
export const AUDIT_PAGE_LIMIT = 25;

export const AUDIT_TIME_RANGES: readonly AuditTimeRange[] = [
  "any",
  "24h",
  "7d",
  "30d",
];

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
    (value === "verification.checked" ||
      (CONNECTOR_AUDIT_HISTORY_ACTIONS as readonly string[]).includes(value) ||
      (REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS as readonly string[]).includes(
        value,
      ))
  ) {
    return value as AuditAction;
  }
  return "all";
}

export const DEFAULT_AUDIT_FILTERS: AuditFilters = Object.freeze({
  type: "all",
  action: "all",
  timeRange: "any",
  resource: null,
  choices: [],
  runId: null,
});

export function actionsForAuditType(
  type: AuditTypeFilter,
): readonly AuditAction[] {
  if (type === "connector") {
    return CONNECTOR_AUDIT_HISTORY_ACTIONS;
  }
  if (type === "remote_device") {
    return REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS;
  }
  if (type === "security") {
    return ["verification.checked"];
  }
  return [
    "verification.checked",
    ...CONNECTOR_AUDIT_HISTORY_ACTIONS,
    ...REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS,
  ];
}

export function isActionCompatibleWithType(
  action: AuditActionFilter,
  type: AuditTypeFilter,
): boolean {
  if (action === "all" || type === "all") {
    return true;
  }
  return actionsForAuditType(type).includes(action);
}

export function isResourceCompatibleWithType(
  resource: AuditResourceOption | null,
  type: AuditTypeFilter,
): boolean {
  if (!resource || type === "all") {
    return true;
  }
  return resource.kind === "remote_device"
    ? type === "remote_device"
    : type === "connector";
}

export function hasActiveAuditFilters(filters: AuditFilters): boolean {
  return (
    filters.type !== "all" ||
    filters.action !== "all" ||
    filters.timeRange !== "any" ||
    filters.resource !== null ||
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

export function formatShortId(id: string, head = 6): string {
  if (id.length <= head + 5) {
    return id;
  }
  return `${id.slice(0, head)}…${id.slice(-4)}`;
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

function nonEmptyTrimmed(value: string | null | undefined): string | null {
  return value?.trim() || null;
}

function formatFallbackResource(prefix: string, id: string | null): string {
  return id ? `${prefix} ${formatShortId(id, 4)}` : prefix;
}

export function auditConnectorName(
  event: AuditEvent,
  fallbackConnector: string,
): string {
  return (
    nonEmptyTrimmed(event.customConnectorName) ??
    (event.connectorSlug ? formatConnectorSlug(event.connectorSlug) : null) ??
    nonEmptyTrimmed(event.details.displayName) ??
    formatFallbackResource(fallbackConnector, event.customConnectorId)
  );
}

export function isDeletedCustomConnector(event: AuditEvent): boolean {
  return event.customConnectorId !== null && event.customConnectorName === null;
}

function observeDevice(
  event: AuditEvent,
  id: string,
  key: string,
  previous: AuditResourceOption | undefined,
): DeviceOption {
  const device = previous?.kind === "remote_device" ? previous : undefined;
  // Only host events look up a current name. Legacy events can still supply
  // a saved name, but cannot invalidate a name from that lookup.
  const lookedUp = computerUseHostKindSchema.options.some((kind) => {
    return kind === event.connectionKind;
  });
  const currentName = lookedUp
    ? nonEmptyTrimmed(event.deviceName)
    : (device?.currentName ?? null);
  let snapshot = device?.snapshot ?? null;
  const name = nonEmptyTrimmed(event.details.displayName);
  // Filters can return the same events in separate requests. The API sends
  // UTC ISO timestamps and lists the newest event first within each page.
  if (name && (!snapshot || event.occurredAt > snapshot.occurredAt)) {
    snapshot = { name, occurredAt: event.occurredAt };
  }
  if (
    device &&
    currentName === device.currentName &&
    snapshot === device.snapshot
  ) {
    return device;
  }
  return { kind: "remote_device", key, id, currentName, snapshot };
}

export function auditDeviceOption(device: RemoteDirectoryDevice): DeviceOption {
  return {
    kind: "remote_device",
    key: `remote_device:${device.id}`,
    id: device.id,
    currentName: device.displayName,
    snapshot: null,
  };
}

function resourceSortName(option: AuditResourceOption): string {
  return option.kind === "remote_device"
    ? (option.currentName ?? option.snapshot?.name ?? option.id)
    : option.label;
}

export function combineResourceOptions(
  events: readonly AuditEvent[],
  devices: readonly RemoteDirectoryDevice[],
  filters: AuditFilters,
  fallbackConnector: string,
): readonly AuditResourceOption[] {
  // A selected resource narrows the results, but the menu still offers its siblings.
  const options = new Map<string, AuditResourceOption>();
  for (const option of filters.choices) {
    options.set(option.key, option);
  }
  for (const event of events) {
    if (event.type === "remote_device" && event.deviceId) {
      const key = `remote_device:${event.deviceId}`;
      options.set(
        key,
        observeDevice(event, event.deviceId, key, options.get(key)),
      );
    }
    const id = event.customConnectorId ?? event.connectorSlug;
    if (id) {
      const kind = event.customConnectorId ? "custom_connector" : "connector";
      const key = `${kind}:${id}`;
      options.set(key, {
        key,
        kind,
        id,
        label: auditConnectorName(event, fallbackConnector),
        deleted: isDeletedCustomConnector(event),
      });
    }
  }
  for (const device of devices) {
    const option = auditDeviceOption(device);
    options.set(option.key, option);
  }
  return [...options.values()]
    .filter((option) => {
      return isResourceCompatibleWithType(option, filters.type);
    })
    .sort((left, right) => {
      return resourceSortName(left).localeCompare(resourceSortName(right));
    });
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
