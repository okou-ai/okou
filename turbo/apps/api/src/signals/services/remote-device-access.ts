import { command } from "ccstate";
import {
  getStaffOrgRolloutDigests,
  isFeatureEnabled,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { remoteDevices } from "@okouai/db/schema/remote-device";
import { userFeatureSwitches } from "@okouai/db/schema/user-feature-switches";
import {
  and,
  eq,
  exists,
  gt,
  inArray,
  isNull,
  or,
  sql,
  type SQLWrapper,
} from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { nowDateSql } from "../../lib/time";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";

export interface RemoteDeviceOwner {
  readonly orgId: string;
  readonly userId: string;
}

interface SqlOwner {
  readonly orgId: string | SQLWrapper;
  readonly userId: string | SQLWrapper;
}

const key = FeatureSwitchKey.RemoteDevices;
const staffOrgRolloutDigests = getStaffOrgRolloutDigests(key);

export function remoteDeviceMode(owner: SqlOwner) {
  const registryEnabled = isFeatureEnabled(key, {
    orgId: typeof owner.orgId === "string" ? owner.orgId : undefined,
    userId: typeof owner.userId === "string" ? owner.userId : undefined,
  });
  const rolloutEnabled =
    typeof owner.orgId !== "string" &&
    !registryEnabled &&
    staffOrgRolloutDigests.length > 0
      ? inArray(
          sql`encode(sha256(convert_to(${owner.orgId}, 'UTF8')), 'hex')`,
          staffOrgRolloutDigests,
        )
      : registryEnabled;
  return sql`COALESCE((
    SELECT (${userFeatureSwitches.switches} ->> ${key})::boolean
    FROM ${userFeatureSwitches}
    WHERE ${userFeatureSwitches.orgId} = ${owner.orgId}
      AND ${userFeatureSwitches.userId} = ${owner.userId}
  ), ${rolloutEnabled})`.mapWith(pgBooleanDecoder);
}

export const remoteDeviceMode$ = command(
  async ({ set }, owner: RemoteDeviceOwner, signal: AbortSignal) => {
    return isFeatureEnabled(
      key,
      await set(
        loadUserFeatureSwitchContext$,
        owner.orgId,
        owner.userId,
        signal,
      ),
    );
  },
);

export function remoteDeviceStatementTime() {
  return nowDateSql(sql`(statement_timestamp() AT TIME ZONE 'UTC')`);
}

export function ownedRemoteDevice(owner: RemoteDeviceOwner, deviceId: string) {
  return and(
    eq(remoteDevices.id, deviceId),
    eq(remoteDevices.orgId, owner.orgId),
    eq(remoteDevices.userId, owner.userId),
    remoteDeviceMode(owner),
  );
}

export function remoteDeviceDestination(
  owner: RemoteDeviceOwner,
  deviceId: string,
) {
  return exists(
    new QueryBuilder()
      .select({ id: remoteDevices.id })
      .from(remoteDevices)
      .where(ownedRemoteDevice(owner, deviceId)),
  );
}

export function remoteDeviceAllowed(
  connection: SqlOwner & { readonly remoteDeviceId: SQLWrapper },
) {
  return exists(
    new QueryBuilder()
      .select({ id: remoteDevices.id })
      .from(remoteDevices)
      .where(
        and(
          eq(remoteDevices.id, connection.remoteDeviceId),
          eq(remoteDevices.orgId, connection.orgId),
          eq(remoteDevices.userId, connection.userId),
          eq(remoteDevices.accessAllowed, true),
          or(
            isNull(remoteDevices.accessExpiresAt),
            gt(remoteDevices.accessExpiresAt, remoteDeviceStatementTime()),
          ),
        ),
      ),
  );
}

export function remoteDeviceRunActive(
  owner: SqlOwner,
  runId: string | SQLWrapper,
  threadId?: string,
) {
  return exists(
    new QueryBuilder()
      .select({ id: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, activeAgentRuns.chatThreadId),
          eq(chatThreads.orgId, activeAgentRuns.orgId),
          eq(chatThreads.userId, activeAgentRuns.userId),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, runId),
          eq(activeAgentRuns.orgId, owner.orgId),
          eq(activeAgentRuns.userId, owner.userId),
          eq(activeAgentRuns.status, "running"),
          threadId ? eq(chatThreads.id, threadId) : undefined,
        ),
      ),
  );
}
