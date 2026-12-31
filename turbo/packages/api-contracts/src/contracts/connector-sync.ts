import {
  array,
  boolean,
  coerce,
  enum as zEnum,
  number,
  object,
  string,
  uuid,
  type infer as Infer,
} from "zod";
import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

// Only member-owned display data. Catalog policy and credential material
// have separate lifetimes and must never enter a checkpoint.
export const connectorDirectoryRowSchema = object({
  id: uuid(),
  connectorSlug: string(),
  displayName: string().nullable(),
  externalEmail: string().nullable(),
  externalUsername: string().nullable(),
  externalId: string().nullable(),
  authMethod: string(),
  isDefault: boolean(),
  chatAccessAllowed: boolean(),
  chatAccessExpiresAt: string().nullable(),
  needsReconnect: boolean(),
  reconnectReason: string().nullable(),
  createdAt: string(),
  updatedAt: string(),
}).strict();
export const permissionDirectoryRowSchema = object({
  id: uuid(),
  connectorSlug: string(),
  permission: string(),
  action: zEnum(["allow", "deny"]),
  expiresAt: string().nullable(),
}).strict();
const page = {
  throughSeq: number().int().nonnegative(),
  reset: boolean(),
  deletes: array(uuid()),
};
export const connectorSyncPageSchema = object({
  userId: string(),
  orgId: string(),
  accounts: object({ ...page, upserts: array(connectorDirectoryRowSchema) }),
  permissions: object({
    ...page,
    upserts: array(permissionDirectoryRowSchema),
  }),
});
export type ConnectorDirectoryRow = Infer<typeof connectorDirectoryRowSchema>;
export type PermissionDirectoryRow = Infer<typeof permissionDirectoryRowSchema>;
export type ConnectorSyncPage = Infer<typeof connectorSyncPageSchema>;
export const connectorSyncContract = initContract().router({
  read: {
    method: "GET",
    path: "/api/connector-sync",
    headers: authHeadersSchema,
    query: object({
      accountsSince: coerce.number().int().nonnegative().optional(),
      permissionsSince: coerce.number().int().nonnegative().optional(),
    }),
    responses: {
      200: connectorSyncPageSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
    },
    summary:
      "Sync the member's built-in accounts and explicit permissions with independent cursors",
  },
});
