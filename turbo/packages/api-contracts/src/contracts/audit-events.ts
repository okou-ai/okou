import {
  array,
  boolean,
  coerce,
  enum as zenum,
  iso,
  number,
  object,
  string,
  uuid,
  type infer as zInfer,
} from "zod";
import { computerUseHostKindSchema } from "../validators/computer-use";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

export const auditTypeSchema = zenum([
  "connector",
  "remote_device",
  "security",
]);
export const auditActionSchema = zenum([
  "verification.checked",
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
  "request.completed",
  "device.created",
  "device.renamed",
  "device.access_changed",
  "device.access_limit_changed",
  "device.deleted",
  "connection.node_added",
  "connection.node_removed",
  "connection.node_shared",
  "connection.created",
  "connection.updated",
  "connection.deleted",
  "connection.moved",
  "connection.host_key_reset",
  "connection.accessed",
  "connection.access_changed",
  "operation.completed",
  "session.started",
  "session.ended",
  "credential.created",
  "credential.updated",
  "credential.deleted",
]);
export const auditOutcomeSchema = zenum(["success", "failure", "denied"]);
export const auditActorTypeSchema = zenum(["user", "agent", "system"]);

// Deliberately contains no credentials, command arguments, response bodies or raw URLs.
export const auditDetailsSchema = object({
  exitCode: number().int().nonnegative().optional(),
  credentialId: uuid().optional(),
  configurationCreatedAt: string().optional(),
  displayName: string().nullable().optional(),
  authMethod: string().optional(),
  isDefault: boolean().optional(),
  allowed: boolean().optional(),
  expiresAt: string().nullable().optional(),
  previousConnectionId: uuid().nullable().optional(),
  changedFields: array(string()).optional(),
  permissions: array(
    object({
      permission: string(),
      action: zenum(["allow", "deny", "default"]),
      expiresAt: string().nullable().default(null),
    }).strict(),
  ).optional(),
  host: string().optional(),
  method: string().optional(),
  permission: string().optional(),
  status: number().int().optional(),
  operation: string().optional(),
  reason: string().optional(),
}).strict();

export type AuditDetails = zInfer<typeof auditDetailsSchema>;
export type AuditAction = zInfer<typeof auditActionSchema>;
export type AuditType = zInfer<typeof auditTypeSchema>;
export type AuditOutcome = zInfer<typeof auditOutcomeSchema>;
export type AuditActorType = zInfer<typeof auditActorTypeSchema>;

export const auditEventSchema = object({
  id: uuid(),
  type: auditTypeSchema,
  action: auditActionSchema,
  outcome: auditOutcomeSchema,
  actorType: auditActorTypeSchema,
  actorUserId: string().nullable(),
  connectorSlug: string().nullable(),
  customConnectorId: uuid().nullable(),
  customConnectorName: string().nullable(),
  accountId: uuid().nullable(),
  deviceId: uuid().nullable(),
  deviceName: string().nullable(),
  connectionId: uuid().nullable(),
  connectionKind: zenum([
    ...computerUseHostKindSchema.options,
    "ssh",
    "vnc",
    "ios",
  ]).nullable(),
  threadId: uuid().nullable(),
  threadTitle: string().nullable(),
  runId: uuid().nullable(),
  sessionId: string().nullable(),
  requestId: uuid().nullable(),
  relatedEventIds: array(uuid()).optional(),
  source: string(),
  details: auditDetailsSchema,
  occurredAt: string(),
});

export type AuditEvent = zInfer<typeof auditEventSchema>;

const c = initContract();
export const auditEventsContract = c.router({
  list: {
    method: "GET",
    path: "/api/audit-events",
    headers: authHeadersSchema,
    query: object({
      type: auditTypeSchema.optional(),
      action: auditActionSchema.optional(),
      outcome: auditOutcomeSchema.optional(),
      actorType: auditActorTypeSchema.optional(),
      accountId: uuid().optional(),
      deviceId: uuid().optional(),
      connectionId: uuid().optional(),
      connectorSlug: string().min(1).max(64).optional(),
      customConnectorId: uuid().optional(),
      threadId: uuid().optional(),
      runId: uuid().optional(),
      since: iso.datetime().optional(),
      until: iso.datetime().optional(),
      before: uuid().optional(),
      page: coerce.number().int().positive().optional(),
      limit: coerce.number().int().min(1).max(100).default(50),
    }),
    responses: {
      200: object({
        events: array(auditEventSchema),
        nextCursor: uuid().nullable(),
      }),
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Read the current member's connector and remote-device audit history",
  },
});
