import type {
  AuditAction,
  AuditActorType,
  AuditEvent,
  AuditOutcome,
} from "@okouai/api-contracts/contracts/audit-events";
import { i18n } from "../../i18n/index.ts";
import type {
  AuditJourneyScopeKind,
  AuditTimeRange,
} from "../../signals/audit-page/audit-page-model.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";

// Keep every i18n.t selector static so i18next-cli extracts all keys.
function connectorActionLabel(
  action: Exclude<
    AuditAction,
    | `device.${string}`
    | `connection.${string}`
    | "operation.completed"
    | `session.${string}`
    | `credential.${string}`
  >,
): string {
  switch (action) {
    case "request.completed": {
      return i18n.t("auditHistory.actions.requestCompleted");
    }
    case "account.connected": {
      return i18n.t("auditHistory.actions.accountConnected");
    }
    case "account.reconnected": {
      return i18n.t("auditHistory.actions.accountReconnected");
    }
    case "account.credentials_refreshed": {
      return i18n.t("auditHistory.actions.accountCredentialsRefreshed");
    }
    case "account.renamed": {
      return i18n.t("auditHistory.actions.accountRenamed");
    }
    case "account.default_changed": {
      return i18n.t("auditHistory.actions.accountDefaultChanged");
    }
    case "account.access_changed": {
      return i18n.t("auditHistory.actions.accountAccessChanged");
    }
    case "account.selected": {
      return i18n.t("auditHistory.actions.accountSelected");
    }
    case "account.disconnected": {
      return i18n.t("auditHistory.actions.accountDisconnected");
    }
    case "account.reconnect_required": {
      return i18n.t("auditHistory.actions.accountReconnectRequired");
    }
    case "permission.changed": {
      return i18n.t("auditHistory.actions.permissionChanged");
    }
    case "connector.created": {
      return i18n.t("auditHistory.actions.connectorCreated");
    }
    case "connector.updated": {
      return i18n.t("auditHistory.actions.connectorUpdated");
    }
    case "connector.deleted": {
      return i18n.t("auditHistory.actions.connectorDeleted");
    }
  }
}

export function auditActionFilterLabel(action: AuditAction): string {
  switch (action) {
    case "device.created": {
      return i18n.t("auditHistory.actions.deviceCreated");
    }
    case "device.renamed": {
      return i18n.t("auditHistory.actions.deviceRenamed");
    }
    case "device.access_changed": {
      return i18n.t("auditHistory.actions.deviceAccessChanged");
    }
    case "device.deleted": {
      return i18n.t("auditHistory.actions.deviceDeleted");
    }
    case "connection.created": {
      return i18n.t("auditHistory.actions.connectionCreated");
    }
    case "connection.updated": {
      return i18n.t("auditHistory.actions.connectionUpdated");
    }
    case "connection.deleted": {
      return i18n.t("auditHistory.actions.connectionDeleted");
    }
    case "connection.moved": {
      return i18n.t("auditHistory.actions.connectionMoved");
    }
    case "connection.host_key_reset": {
      return i18n.t("auditHistory.actions.connectionHostKeyReset");
    }
    case "connection.accessed": {
      return i18n.t("auditHistory.actions.connectionAccessed");
    }
    case "connection.access_changed": {
      return i18n.t("auditHistory.actions.connectionAccessChanged");
    }
    case "operation.completed": {
      return i18n.t("auditHistory.actions.operationCompleted");
    }
    case "session.started": {
      return i18n.t("auditHistory.actions.sessionStarted");
    }
    case "session.ended": {
      return i18n.t("auditHistory.actions.sessionEnded");
    }
    case "credential.created": {
      return i18n.t("auditHistory.actions.credentialCreated");
    }
    case "credential.updated": {
      return i18n.t("auditHistory.actions.credentialUpdated");
    }
    case "credential.deleted": {
      return i18n.t("auditHistory.actions.credentialDeleted");
    }
    default: {
      return connectorActionLabel(action);
    }
  }
}

export function auditEventHeading(event: AuditEvent): string {
  if (event.action === "request.completed") {
    if (event.outcome === "denied") {
      return i18n.t("auditHistory.eventTitles.requestBlocked");
    }
    if (event.outcome === "failure") {
      return i18n.t("auditHistory.eventTitles.requestFailed");
    }
  }
  if (event.action === "operation.completed") {
    if (event.outcome === "denied") {
      return i18n.t("auditHistory.eventTitles.operationBlocked");
    }
    if (event.outcome === "failure") {
      return i18n.t("auditHistory.eventTitles.operationFailed");
    }
  }
  if (
    event.action === "device.access_changed" &&
    typeof event.details.allowed === "boolean"
  ) {
    return event.details.allowed
      ? i18n.t("auditHistory.eventTitles.deviceAccessApproved")
      : i18n.t("auditHistory.eventTitles.deviceAccessRevoked");
  }
  if (
    event.action === "account.access_changed" &&
    typeof event.details.allowed === "boolean"
  ) {
    return event.details.allowed
      ? i18n.t("auditHistory.eventTitles.accountAccessAllowed")
      : i18n.t("auditHistory.eventTitles.accountAccessRevoked");
  }
  if (
    event.action === "connection.access_changed" &&
    typeof event.details.allowed === "boolean"
  ) {
    return event.details.allowed
      ? i18n.t("auditHistory.eventTitles.connectionAccessAllowed")
      : i18n.t("auditHistory.eventTitles.connectionAccessRevoked");
  }
  return auditActionFilterLabel(event.action);
}

export function auditOutcomeText(outcome: AuditOutcome): string {
  switch (outcome) {
    case "success": {
      return i18n.t("auditHistory.outcomes.success");
    }
    case "denied": {
      return i18n.t("auditHistory.outcomes.denied");
    }
    case "failure": {
      return i18n.t("auditHistory.outcomes.failure");
    }
  }
}

export function auditActorText(
  actorType: AuditActorType,
  assistantName: string,
): string {
  switch (actorType) {
    case "user": {
      return i18n.t("auditHistory.actors.user");
    }
    case "agent": {
      return assistantName;
    }
    case "system": {
      return i18n.t("auditHistory.actors.system");
    }
  }
}

export function auditTimeRangeText(range: AuditTimeRange): string {
  switch (range) {
    case "any": {
      return i18n.t("auditHistory.timeRanges.any");
    }
    case "24h": {
      return i18n.t("auditHistory.timeRanges.last24Hours");
    }
    case "7d": {
      return i18n.t("auditHistory.timeRanges.last7Days");
    }
    case "30d": {
      return i18n.t("auditHistory.timeRanges.last30Days");
    }
  }
}

export function auditConnectionKindText(
  kind: NonNullable<AuditEvent["connectionKind"]>,
): string {
  switch (kind) {
    case "ssh": {
      return i18n.t("auditHistory.connectionKinds.ssh");
    }
    case "vnc": {
      return i18n.t("auditHistory.connectionKinds.vnc");
    }
    case "desktop": {
      return i18n.t("auditHistory.connectionKinds.desktop");
    }
    case "ios": {
      return i18n.t("auditHistory.connectionKinds.ios");
    }
  }
}

export function auditJourneyScopeText(scope: AuditJourneyScopeKind): string {
  switch (scope) {
    case "mixed": {
      return i18n.t("auditHistory.scopeBadges.mixed");
    }
    case "connector": {
      return i18n.t("auditHistory.scopeBadges.connector");
    }
    case "remote_device": {
      return i18n.t("auditHistory.scopeBadges.remoteDevice");
    }
  }
}

export function auditPermissionActionText(
  action: "allow" | "deny" | "default",
): string {
  switch (action) {
    case "allow": {
      return i18n.t("auditHistory.permissionActions.allow");
    }
    case "deny": {
      return i18n.t("auditHistory.permissionActions.deny");
    }
    case "default": {
      return i18n.t("auditHistory.permissionActions.default");
    }
  }
}

export function formatAuditDayHeading(
  date: Date,
  currentDate: Date,
  formatters: AuditFormatters,
): string {
  const key = formatters.dayKey.format(date);
  const todayKey = formatters.dayKey.format(currentDate);
  const yesterdayKey = formatters.dayKey.format(
    new Date(currentDate.getTime() - 24 * 60 * 60 * 1000),
  );
  if (key === todayKey) {
    return i18n.t(
      ($) => {
        return $.auditHistory.dates.today;
      },
      { date: formatters.dayHeading.format(date) },
    );
  }
  if (key === yesterdayKey) {
    return i18n.t(
      ($) => {
        return $.auditHistory.dates.yesterday;
      },
      { date: formatters.dayHeading.format(date) },
    );
  }
  if (key.slice(0, 4) === todayKey.slice(0, 4)) {
    return formatters.dayHeading.format(date);
  }
  return formatters.dayHeadingWithYear.format(date);
}
