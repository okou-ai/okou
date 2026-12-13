import type {
  RemoteDeviceDirectoryItem,
  RemoteDeviceWireItem,
} from "../contracts/remote-devices";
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

export function readDirectoryItem({
  resourcePolicy,
  ...device
}: RemoteDeviceWireItem): RemoteDeviceDirectoryItem {
  if (!resourcePolicy || !device.services) {
    return device;
  }
  return {
    ...device,
    services: [...device.services, { service: "resources", ...resourcePolicy }],
  };
}
