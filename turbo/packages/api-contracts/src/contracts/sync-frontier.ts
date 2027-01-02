import {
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

const cursor = coerce.number().int().nonnegative().optional();
const position = number().int().nonnegative();

export const syncFrontierActionSchema = zEnum([
  "upToDate",
  "delta",
  "snapshot",
]);
export type SyncFrontierAction = Infer<typeof syncFrontierActionSchema>;

export const syncFrontierStreamSchema = object({
  action: syncFrontierActionSchema,
  headSeq: position,
  url: string().nullable().optional(),
  throughSeq: position.optional(),
  latestEventId: uuid().nullable().optional(),
  hasTail: boolean().optional(),
});
export type SyncFrontierStream = Infer<typeof syncFrontierStreamSchema>;

export const syncFrontierResponseSchema = object({
  userId: string(),
  orgId: string(),
  chatThreads: syncFrontierStreamSchema,
  projects: syncFrontierStreamSchema,
  artifacts: syncFrontierStreamSchema,
  artifactFavorites: syncFrontierStreamSchema,
  connectorAccounts: syncFrontierStreamSchema,
  connectorPermissions: syncFrontierStreamSchema,
  devices: syncFrontierStreamSchema,
});
export type SyncFrontierResponse = Infer<typeof syncFrontierResponseSchema>;

export const syncFrontierContract = initContract().router({
  read: {
    method: "GET",
    path: "/api/sync/frontier",
    headers: authHeadersSchema,
    query: object({
      chatThreads: cursor,
      projects: cursor,
      artifacts: cursor,
      artifactFavorites: cursor,
      connectorAccounts: cursor,
      connectorPermissions: cursor,
      devices: cursor,
    }),
    responses: {
      200: syncFrontierResponseSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
    },
    summary:
      "Check all global member event-sourcing cursors in one request and return direct R2 snapshot URLs when needed",
  },
});
