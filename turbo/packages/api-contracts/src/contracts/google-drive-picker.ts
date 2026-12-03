import {
  discriminatedUnion,
  iso,
  literal,
  strictObject,
  string,
  uuid,
  type infer as zInfer,
} from "zod";

import { authHeadersSchema, initContract } from "./base";
import { apiErrorSchema } from "./errors";

export const googleDrivePickerConfigSchema = strictObject({
  clientId: string().min(1),
  appId: string().min(1),
  developerKey: string().min(1),
});

export type GoogleDrivePickerConfig = zInfer<
  typeof googleDrivePickerConfigSchema
>;

export const googleDrivePickerSessionSchema = discriminatedUnion("kind", [
  strictObject({
    kind: literal("ready"),
    connectionId: uuid(),
    accessToken: string().min(1),
    expiresAt: iso.datetime(),
  }),
  strictObject({
    kind: literal("authorize"),
    connectionId: uuid(),
    authMethod: string().min(1),
  }),
  strictObject({ kind: literal("connect") }),
  strictObject({ kind: literal("account-required") }),
]);

export type GoogleDrivePickerSession = zInfer<
  typeof googleDrivePickerSessionSchema
>;

const c = initContract();

export const googleDrivePickerContract = c.router({
  getConfig: {
    method: "GET",
    path: "/api/google-drive-picker/config",
    headers: authHeadersSchema,
    responses: {
      200: googleDrivePickerConfigSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Get public Google Drive Picker browser configuration",
  },
  getSession: {
    method: "POST",
    path: "/api/google-drive-picker/session",
    headers: authHeadersSchema,
    body: strictObject({
      chatThreadId: uuid().optional(),
      connectionId: uuid().optional(),
    }),
    responses: {
      200: googleDrivePickerSessionSchema,
      400: apiErrorSchema,
      401: apiErrorSchema,
      403: apiErrorSchema,
      404: apiErrorSchema,
      503: apiErrorSchema,
    },
    summary: "Prepare the current member's Google Drive Picker session",
  },
});

export type GoogleDrivePickerContract = typeof googleDrivePickerContract;
