import type {
  AuditAction,
  AuditActorType,
  AuditEvent,
  AuditOutcome,
} from "@okouai/api-contracts/contracts/audit-events";
import { computerAccessDurationSchema } from "@okouai/api-contracts/validators/computer-access";
import { computerDurationLabel } from "../computer-access-duration.ts";
import { i18n } from "../../i18n/index.ts";
import {
  auditConnectorName,
  formatShortId,
  type AuditResourceOption,
  type AuditTimeRange,
} from "../../signals/audit-page/audit-page-model.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";

// Keep every i18n.t selector static so i18next-cli extracts all keys.
function otherActionLabel(
  action: Exclude<
    AuditAction,
    | `device.${string}`
    | "operation.completed"
    | `session.${string}`
    | `credential.${string}`
  >,
): string {
  switch (action) {
    case "verification.checked": {
      return i18n.t(($) => {
        return $.auditHistory.actions.verificationChecked;
      });
    }
    case "request.completed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.requestCompleted;
      });
    }
    case "account.connected": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountConnected;
      });
    }
    case "account.reconnected": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountReconnected;
      });
    }
    case "account.credentials_refreshed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountCredentialsRefreshed;
      });
    }
    case "account.renamed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountRenamed;
      });
    }
    case "account.default_changed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountDefaultChanged;
      });
    }
    case "account.access_changed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountAccessChanged;
      });
    }
    case "account.selected": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountSelected;
      });
    }
    case "account.disconnected": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountDisconnected;
      });
    }
    case "account.reconnect_required": {
      return i18n.t(($) => {
        return $.auditHistory.actions.accountReconnectRequired;
      });
    }
    case "permission.changed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.permissionChanged;
      });
    }
    case "connector.created": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectorCreated;
      });
    }
    case "connector.updated": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectorUpdated;
      });
    }
    case "connector.deleted": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectorDeleted;
      });
    }
    default: {
      return connectionActionLabel(action);
    }
  }
}

function connectionActionLabel(
  action: Extract<AuditAction, `connection.${string}`>,
): string {
  switch (action) {
    case "connection.node_added": {
      return i18n.t(($) => {
        return $.auditHistory.actions.nodeAdded;
      });
    }
    case "connection.node_removed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.nodeRemoved;
      });
    }
    case "connection.node_shared": {
      return i18n.t(($) => {
        return $.auditHistory.actions.nodeShared;
      });
    }
    case "connection.created": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionCreated;
      });
    }
    case "connection.updated": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionUpdated;
      });
    }
    case "connection.deleted": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionDeleted;
      });
    }
    case "connection.moved": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionMoved;
      });
    }
    case "connection.host_key_reset": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionHostKeyReset;
      });
    }
    case "connection.accessed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionAccessed;
      });
    }
    case "connection.access_changed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.connectionAccessChanged;
      });
    }
  }
}

function auditActionFilterLabel(action: AuditAction): string {
  switch (action) {
    case "device.access_limit_changed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.computerLimitChanged;
      });
    }
    case "device.created": {
      return i18n.t(($) => {
        return $.auditHistory.actions.deviceCreated;
      });
    }
    case "device.renamed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.deviceRenamed;
      });
    }
    case "device.access_changed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.deviceAccessChanged;
      });
    }
    case "device.deleted": {
      return i18n.t(($) => {
        return $.auditHistory.actions.deviceDeleted;
      });
    }
    case "operation.completed": {
      return i18n.t(($) => {
        return $.auditHistory.actions.operationCompleted;
      });
    }
    case "session.started": {
      return i18n.t(($) => {
        return $.auditHistory.actions.sessionStarted;
      });
    }
    case "session.ended": {
      return i18n.t(($) => {
        return $.auditHistory.actions.sessionEnded;
      });
    }
    case "credential.created": {
      return i18n.t(($) => {
        return $.auditHistory.actions.credentialCreated;
      });
    }
    case "credential.updated": {
      return i18n.t(($) => {
        return $.auditHistory.actions.credentialUpdated;
      });
    }
    case "credential.deleted": {
      return i18n.t(($) => {
        return $.auditHistory.actions.credentialDeleted;
      });
    }
    default: {
      return otherActionLabel(action);
    }
  }
}

/**
 * History lists a permission or access change only when something was
 * allowed, so the event filter uses the same words as the rows it selects.
 */
export function auditFilterActionLabel(action: AuditAction): string {
  switch (action) {
    case "permission.changed": {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.permissionGranted;
      });
    }
    case "account.access_changed": {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.accountAccessAllowed;
      });
    }
    case "device.access_changed": {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.deviceAccessApproved;
      });
    }
    case "connection.access_changed": {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.connectionAccessAllowed;
      });
    }
    default: {
      return auditActionFilterLabel(action);
    }
  }
}

export function auditDeviceFallback(
  id: string | null,
  savedName?: string,
): string {
  const label =
    savedName ??
    i18n.t(($) => {
      return $.auditHistory.fallbacks.remoteDevice;
    });
  // Keep the ID visible even when the name or translated label is truncated.
  return id ? `${formatShortId(id, 4)} · ${label}` : label;
}

export function auditEventResourceName(
  event: AuditEvent,
  catalogName: string | undefined,
): string {
  if (event.type === "security") {
    return verificationLabel(event.details.operation);
  }
  if (event.type === "remote_device") {
    return (
      event.details.displayName?.trim() ||
      event.deviceName?.trim() ||
      auditDeviceFallback(event.deviceId)
    );
  }
  if (!event.customConnectorId && catalogName) {
    return catalogName;
  }
  return auditConnectorName(
    event,
    i18n.t(($) => {
      return $.auditHistory.fallbacks.connector;
    }),
  );
}

export function auditFilterResourceLabel(option: AuditResourceOption): string {
  if (option.kind === "remote_device") {
    return (
      option.currentName ??
      auditDeviceFallback(option.id, option.snapshot?.name)
    );
  }
  if (!option.deleted) {
    return option.label;
  }
  return i18n.t(
    ($) => {
      return $.auditHistory.filters.deletedResourceOption;
    },
    { name: option.label },
  );
}

function verificationLabel(operation: string | undefined) {
  switch (operation) {
    case "accountAccess": {
      return i18n.t(($) => {
        return $.auditHistory.verification.accountAccess;
      });
    }
    case "bankingGrant": {
      return i18n.t(($) => {
        return $.auditHistory.verification.bankingGrant;
      });
    }
    case "cliApproval": {
      return i18n.t(($) => {
        return $.auditHistory.verification.cliApproval;
      });
    }
    case "computerAccessLimit": {
      return i18n.t(($) => {
        return $.settings.workspace.security.computerLimit;
      });
    }
    case "connectionApproval": {
      return i18n.t(($) => {
        return $.auditHistory.verification.connectionApproval;
      });
    }
    case "connectorAuthorization": {
      return i18n.t(($) => {
        return $.auditHistory.verification.connectorAuthorization;
      });
    }
    case "connectorPermissions": {
      return i18n.t(($) => {
        return $.auditHistory.verification.connectorPermissions;
      });
    }
    case "deviceAccess": {
      return i18n.t(($) => {
        return $.auditHistory.verification.deviceAccess;
      });
    }
    case "deviceSharing": {
      return i18n.t(($) => {
        return $.auditHistory.verification.deviceSharing;
      });
    }
    case "disableVerification": {
      return i18n.t(($) => {
        return $.auditHistory.verification.disableVerification;
      });
    }
    case "oauthConsent": {
      return i18n.t(($) => {
        return $.auditHistory.verification.oauthConsent;
      });
    }
    case "remoteDesktop": {
      return i18n.t(($) => {
        return $.auditHistory.verification.remoteDesktop;
      });
    }
    case "serviceAccess": {
      return i18n.t(($) => {
        return $.auditHistory.verification.serviceAccess;
      });
    }
    case "terminal": {
      return i18n.t(($) => {
        return $.auditHistory.verification.terminal;
      });
    }
    default: {
      return auditActionFilterLabel("verification.checked");
    }
  }
}

function verificationHeading(event: AuditEvent) {
  return event.outcome === "success"
    ? i18n.t(($) => {
        return $.auditHistory.eventTitles.verified;
      })
    : i18n.t(($) => {
        return $.auditHistory.eventTitles.verificationRequired;
      });
}

export function auditEventHeading(event: AuditEvent): string {
  if (event.action === "device.access_limit_changed") {
    const limit = computerAccessDurationSchema.parse(event.details.operation);
    return `${auditActionFilterLabel(event.action)} · ${computerDurationLabel(limit)}`;
  }
  if (event.action === "verification.checked") {
    return verificationHeading(event);
  }
  if (event.action === "connection.accessed") {
    if (event.details.operation === "terminal") {
      return i18n.t(($) => {
        return $.webTerminal.title;
      });
    }
    if (event.details.operation === "remote_desktop") {
      return i18n.t(($) => {
        return $.remoteDevices.serviceLabels.desktop;
      });
    }
  }
  if (event.action === "request.completed") {
    if (event.outcome === "denied") {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.requestBlocked;
      });
    }
    if (event.outcome === "failure") {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.requestFailed;
      });
    }
  }
  if (event.action === "operation.completed") {
    if (event.outcome === "denied") {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.operationBlocked;
      });
    }
    if (event.outcome === "failure") {
      return i18n.t(($) => {
        return $.auditHistory.eventTitles.operationFailed;
      });
    }
  }
  return accessChangeHeading(event);
}

function accessChangeHeading(event: AuditEvent): string {
  if (
    event.action === "device.access_changed" &&
    typeof event.details.allowed === "boolean"
  ) {
    return event.details.allowed
      ? i18n.t(($) => {
          return $.auditHistory.eventTitles.deviceAccessApproved;
        })
      : i18n.t(($) => {
          return $.auditHistory.eventTitles.deviceAccessRevoked;
        });
  }
  if (
    event.action === "account.access_changed" &&
    typeof event.details.allowed === "boolean"
  ) {
    return event.details.allowed
      ? i18n.t(($) => {
          return $.auditHistory.eventTitles.accountAccessAllowed;
        })
      : i18n.t(($) => {
          return $.auditHistory.eventTitles.accountAccessRevoked;
        });
  }
  if (
    event.action === "connection.access_changed" &&
    typeof event.details.allowed === "boolean"
  ) {
    return event.details.allowed
      ? i18n.t(($) => {
          return $.auditHistory.eventTitles.connectionAccessAllowed;
        })
      : i18n.t(($) => {
          return $.auditHistory.eventTitles.connectionAccessRevoked;
        });
  }
  return auditActionFilterLabel(event.action);
}

export function auditOutcomeText(outcome: AuditOutcome): string {
  switch (outcome) {
    case "success": {
      return i18n.t(($) => {
        return $.auditHistory.outcomes.success;
      });
    }
    case "denied": {
      return i18n.t(($) => {
        return $.auditHistory.outcomes.denied;
      });
    }
    case "failure": {
      return i18n.t(($) => {
        return $.auditHistory.outcomes.failure;
      });
    }
  }
}

export function auditActorText(
  actorType: AuditActorType,
  assistantName: string,
): string {
  switch (actorType) {
    case "user": {
      return i18n.t(($) => {
        return $.auditHistory.actors.user;
      });
    }
    case "agent": {
      return assistantName;
    }
    case "system": {
      return i18n.t(($) => {
        return $.auditHistory.actors.system;
      });
    }
  }
}

export function auditTimeRangeText(range: AuditTimeRange): string {
  switch (range) {
    case "any": {
      return i18n.t(($) => {
        return $.auditHistory.timeRanges.any;
      });
    }
    case "24h": {
      return i18n.t(($) => {
        return $.auditHistory.timeRanges.last24Hours;
      });
    }
    case "7d": {
      return i18n.t(($) => {
        return $.auditHistory.timeRanges.last7Days;
      });
    }
    case "30d": {
      return i18n.t(($) => {
        return $.auditHistory.timeRanges.last30Days;
      });
    }
  }
}

export function auditConnectionKindText(
  kind: NonNullable<AuditEvent["connectionKind"]>,
): string {
  switch (kind) {
    case "ssh": {
      return i18n.t(($) => {
        return $.auditHistory.connectionKinds.ssh;
      });
    }
    case "vnc": {
      return i18n.t(($) => {
        return $.auditHistory.connectionKinds.vnc;
      });
    }
    case "desktop": {
      return i18n.t(($) => {
        return $.auditHistory.connectionKinds.desktop;
      });
    }
    case "standalone": {
      return i18n.t(($) => {
        return $.auditHistory.connectionKinds.standalone;
      });
    }
    case "android": {
      return i18n.t(($) => {
        return $.remoteDevices.androidPhone;
      });
    }
    case "ios": {
      return i18n.t(($) => {
        return $.auditHistory.connectionKinds.ios;
      });
    }
  }
}

export function auditPermissionActionText(
  action: "allow" | "deny" | "default",
): string {
  switch (action) {
    case "allow": {
      return i18n.t(($) => {
        return $.auditHistory.permissionActions.allow;
      });
    }
    case "deny": {
      return i18n.t(($) => {
        return $.auditHistory.permissionActions.deny;
      });
    }
    case "default": {
      return i18n.t(($) => {
        return $.auditHistory.permissionActions.default;
      });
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
