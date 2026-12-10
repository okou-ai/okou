import {
  enum as zEnum,
  iso,
  number,
  strictObject,
  uuid,
  type infer as zInfer,
} from "zod";

const proxyExitSchema = strictObject({
  reason: zEnum([
    "owner-cancelled",
    "upstream-socket-closed",
    "upstream-socket-error",
    "control-transport-retired",
    "native-client-aborted",
    "window-removed",
    "window-refresh-failed",
    "window-cleanup-failed",
    "last-client-disconnected",
    "unclaimed-listener-timeout",
    "startup-failed",
    "closed",
  ]),
  closeCode: number().int().min(1000).max(4999).optional(),
});

export const proxyExitRecordSchema = proxyExitSchema.extend({
  instanceId: uuid(),
  closedAt: iso.datetime(),
});

export type ProxyExit = zInfer<typeof proxyExitSchema>;
export type TimedProxyExit = ProxyExit & { readonly closedAt: string };
