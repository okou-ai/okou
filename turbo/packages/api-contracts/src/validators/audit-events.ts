import type { AuditAction } from "../contracts/audit-events";

// Response schemas retain historical actions; the member history only offers
// account and Node lifecycle events and explicit allow changes.
export const NODE_AUDIT_ACTIONS = [
  "connection.node_added",
  "connection.node_removed",
  "connection.node_shared",
] as const satisfies readonly AuditAction[];

export const CONNECTOR_AUDIT_HISTORY_ACTIONS: readonly AuditAction[] =
  Object.freeze([
    "account.connected",
    "account.disconnected",
    "account.default_changed",
    "account.access_changed",
    "permission.changed",
  ]);

export const REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS: readonly AuditAction[] =
  Object.freeze([
    ...NODE_AUDIT_ACTIONS,
    "connection.accessed",
    "device.access_changed",
    "device.access_limit_changed",
    "connection.access_changed",
  ]);
