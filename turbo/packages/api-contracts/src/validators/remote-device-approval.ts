import type {
  RemoteDeviceDirectoryItem,
  RemoteDeviceWireItem,
  RemoteServicePolicy,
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

export const computerServiceSchema = zEnum(["control", "network"]);
export type ComputerService = Infer<typeof computerServiceSchema>;

// The API still persists individual grants during the compatibility window.
export type ApprovalService = RemoteService | ComputerService;

export function remoteServiceGroup(service: ApprovalService) {
  return service === "forward" || service === "network" ? "forward" : "control";
}

export function currentServiceAction(
  policy: RemoteServicePolicy,
  time: number,
) {
  return policy.expiresAt && Date.parse(policy.expiresAt) <= time
    ? "ask"
    : policy.action;
}

// An existing subset is visible for revocation but cannot authorize the whole
// service. Keep denials distinct from requests that can be approved in chat.
export function computerServicePolicy(
  policies: readonly RemoteServicePolicy[],
  service: ComputerService,
  time: number,
) {
  const items = policies.filter((item) => {
    return remoteServiceGroup(item.service) === remoteServiceGroup(service);
  });
  if (!items.length) return undefined;
  const active = items.filter((item) => {
    return currentServiceAction(item, time) === "allow";
  });
  if (active.length !== items.length) {
    const denied = items.some((item) => {
      return currentServiceAction(item, time) === "deny";
    });
    return {
      service,
      action: denied ? "deny" : "ask",
      partial: active.length > 0,
      expiresAt: null,
    } as const;
  }
  const expiresAt = active.reduce<string | null>((earliest, item) => {
    return item.expiresAt &&
      (!earliest || Date.parse(item.expiresAt) < Date.parse(earliest))
      ? item.expiresAt
      : earliest;
  }, null);
  return { service, action: "allow", partial: false, expiresAt } as const;
}

// Service-less Mac links predate groups. Only the legacy API requires
// device-wide approval. Current Macs default to Control, excluding TCP.
export function remoteApprovalScope(
  device: Pick<
    RemoteDeviceDirectoryItem,
    "services" | "unifiedAccess" | "batchAccess"
  >,
  service: ApprovalService | undefined,
) {
  const { services, unifiedAccess, batchAccess } = device;
  if (!services?.length) return undefined;
  if (unifiedAccess) {
    return service ? undefined : ({ target: "mac", services } as const);
  }
  if (
    service
      ? service !== "control" &&
        service !== "network" &&
        !services.some((item) => {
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
  service: remoteServiceSchema.or(computerServiceSchema).optional(),
  actionId: uuid(),
  reason: string().trim().min(1).max(500),
});

// Older iOS readers ignore remoteService and submit a device-wide approval.
// A scoped request must never be recognized by that parser.
export const scopedApprovalKey = "remoteServiceApproval";
export const deviceApprovalKey = "remoteConnectionApproval";

export function parseApprovalParams(params: URLSearchParams) {
  const scoped = params.has(scopedApprovalKey);
  const key = scoped ? scopedApprovalKey : deviceApprovalKey;
  const service = params.get("remoteService") ?? undefined;
  if (
    (scoped && params.has(deviceApprovalKey)) ||
    params.getAll(key).length !== 1 ||
    params.getAll("remoteService").length > 1 ||
    (scoped
      ? !computerServiceSchema.safeParse(service).success
      : service !== undefined &&
        !remoteServiceSchema.safeParse(service).success)
  )
    return undefined;
  const parsed = remoteDeviceApprovalSchema.safeParse({
    deviceId: params.get(key)?.toLowerCase(),
    actionId: params.get("actionId")?.toLowerCase(),
    reason: params.get("reason"),
    service,
  });
  return parsed.data;
}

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
