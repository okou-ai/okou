import { enum as zEnum, iso, number, strictObject, uuid } from "zod";

export const proxyExitRecordSchema = strictObject({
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
  instanceId: uuid(),
  closedAt: iso.datetime(),
});
