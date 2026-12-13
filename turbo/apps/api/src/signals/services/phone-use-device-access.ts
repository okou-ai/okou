import { phoneUseDevices as devices } from "@okouai/db/runtime/phone-use";
import { phoneUseOperations as operations } from "@okouai/db/schema/phone-use";
import { and, eq, exists, isNotNull, sql } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import {
  remoteDeviceAllowed,
  remoteDeviceRunActive,
} from "./remote-device-access";

type Device = typeof devices.$inferSelect;

export function phoneOperationDeviceAuthority(
  device: Device,
  requireAccess: boolean,
  threadId?: string,
) {
  const deviceRun = sql`(${eq(operations.grantId, device.id)} AND ${isNotNull(operations.deviceGeneration)} AND ${eq(operations.deviceGeneration, device.generation)} AND ${eq(operations.orgId, device.orgId)} AND ${eq(operations.userId, device.userId)} AND ${remoteDeviceRunActive(device, operations.runId, threadId)})`;
  if (!requireAccess) {
    return deviceRun;
  }
  return sql`(${deviceRun} AND ${phoneDeviceAvailable(device, true)})`;
}

export function phoneDeviceAvailable(device: Device, requireAccess: boolean) {
  return exists(
    new QueryBuilder()
      .select({ id: devices.id })
      .from(devices)
      .where(
        and(
          eq(devices.id, device.id),
          eq(devices.orgId, device.orgId),
          eq(devices.userId, device.userId),
          eq(devices.generation, device.generation),
          requireAccess
            ? and(eq(devices.ready, true), remoteDeviceAllowed(devices))
            : undefined,
        ),
      ),
  );
}
