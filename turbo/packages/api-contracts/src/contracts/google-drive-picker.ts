import { strictObject, string, type infer as zInfer } from "zod";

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
});

export type GoogleDrivePickerContract = typeof googleDrivePickerContract;
