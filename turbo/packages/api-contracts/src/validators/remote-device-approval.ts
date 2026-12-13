import { object, string, uuid, enum as zEnum, type infer as Infer } from "zod";

export const remoteServiceSchema = zEnum([
  "exec",
  "fs",
  "forward",
  "desktop",
  "resources",
]);
export type RemoteService = Infer<typeof remoteServiceSchema>;

export const remoteDeviceApprovalSchema = object({
  deviceId: uuid(),
  service: remoteServiceSchema.optional(),
  actionId: uuid(),
  reason: string().trim().min(1).max(500),
});
