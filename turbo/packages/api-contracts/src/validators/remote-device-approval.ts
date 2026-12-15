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

// Keep the originating service in links so older clients can still read them.
export function remoteServiceGroup(service: RemoteService) {
  return service === "forward" ? "forward" : "control";
}

// Service-less Mac links predate groups. Only the legacy API requires
// device-wide approval. Current Macs default to Control, excluding TCP.
export function remoteApprovalScope(
  device: Pick<
    RemoteDeviceDirectoryItem,
    "services" | "unifiedAccess" | "batchAccess"
  >,
  service: RemoteService | undefined,
) {
  const { services, unifiedAccess, batchAccess } = device;
  if (!services?.length) return undefined;
  if (unifiedAccess) {
    return service ? undefined : ({ target: "mac", services } as const);
  }
  if (
    service
      ? !services.some((item) => {
          return item.service === service;
        })
      : !batchAccess
  )
    return undefined;
  const target = remoteServiceGroup(service ?? "exec");
  const requested = services.filter((item) => {
    return remoteServiceGroup(item.service) === target;
  });
  return requested.length
    ? ({ target, services: requested } as const)
    : undefined;
}

export const remoteDeviceApprovalSchema = object({
  deviceId: uuid(),
  service: remoteServiceSchema.optional(),
  actionId: uuid(),
  reason: string().trim().min(1).max(500),
});

export function readDirectoryItem({
  resourcePolicy,
  unifiedAccess,
  ...item
}: RemoteDeviceWireItem): RemoteDeviceDirectoryItem {
  // Only a pre-batch API requires the legacy Mac target. Remove that branch
  // once no such API serves traffic or remains a rollback target.
  const device =
    unifiedAccess && !item.batchAccess ? { ...item, unifiedAccess } : item;
  if (!resourcePolicy || !device.services) {
    return device;
  }
  return {
    ...device,
    services: [...device.services, { service: "resources", ...resourcePolicy }],
  };
}
