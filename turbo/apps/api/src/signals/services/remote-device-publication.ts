import { auditEventSql, auditDetailsSql } from "./audit-event-sql";
import { remoteDevices } from "@okouai/db/schema/remote-device";
import { sql, type SQLWrapper, type Subquery } from "drizzle-orm";
import type { Db } from "../external/db";

type WrittenConnection = Subquery & {
  readonly remoteDeviceId: SQLWrapper;
  readonly orgId: SQLWrapper;
  readonly userId: SQLWrapper;
};

/** Publish only the device selected by the connection write in the same statement. */
export function publishRemoteConnectionDevice(
  db: Db,
  connection: WrittenConnection,
  displayName: string,
  candidateId?: string,
) {
  const deviceName = displayName.trim() || "Unnamed device";
  return db.$with("published_remote_connection_device", {}).as(sql`
    INSERT INTO ${remoteDevices} (id, org_id, user_id, display_name)
    SELECT ${connection.remoteDeviceId}, ${connection.orgId}, ${connection.userId}, ${deviceName}
    FROM ${connection}
    ${candidateId === undefined ? sql.empty() : sql`WHERE ${connection.remoteDeviceId} = ${candidateId}::uuid`}
    RETURNING ${auditEventSql({
      orgId: remoteDevices.orgId,
      userId: remoteDevices.userId,
      type: "remote_device",
      action: "device.created",
      deviceId: remoteDevices.id,
      details: auditDetailsSql({ displayName: remoteDevices.displayName }),
    })} AS audit_event_id
  `);
}
