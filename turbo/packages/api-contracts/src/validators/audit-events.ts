import type { AuditAction } from "../contracts/audit-events";

// Response schemas retain historical actions; the member history only offers
// account additions/deletions and explicit allow changes.
export const CONNECTOR_AUDIT_HISTORY_ACTIONS: readonly AuditAction[] =
  Object.freeze([
    "account.connected",
    "account.disconnected",
    "account.access_changed",
    "permission.changed",
  ]);

export const REMOTE_DEVICE_AUDIT_HISTORY_ACTIONS: readonly AuditAction[] =
  Object.freeze(["device.access_changed", "connection.access_changed"]);
