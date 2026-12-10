import {
  auditEventSql,
  auditDetailsSql,
  threadRemoteAccessAuditSql,
} from "./audit-event-sql";
import type {
  RemoteAccessProtocol,
  RemoteHostDefault,
  ThreadRemoteHostAccess,
  InitialRemoteAccessOverride,
} from "@okouai/api-contracts/contracts/chat-remote-access";
import { chatThreadSshAccessOverrides } from "@okouai/db/schema/chat-thread-ssh-access-override";
import { chatThreadVncAccessOverrides } from "@okouai/db/schema/chat-thread-vnc-access-override";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { and, asc, count, eq, inArray, ne, sql } from "drizzle-orm";

import { QueryBuilder } from "drizzle-orm/pg-core";
import { logger } from "../../lib/log";
import { isForeignKeyViolation } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { command } from "ccstate";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { publishSshClientInvalidation } from "./ssh-client-invalidation.service";
import { publishRemoteRunnerInvalidation$ } from "./remote-runtime-wakeup.service";
import { commitThreadSshOverride$ } from "./chat-ssh-override.service";
import { remoteDeviceMode } from "./remote-device-access";

const L = logger("ChatRemoteAccess");

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}

interface ThreadOwner extends Owner {
  readonly chatThreadId: string;
}

interface HostOwner extends Owner {
  readonly connectionId: string;
}

interface ThreadHostOwner extends ThreadOwner {
  readonly connectionId: string;
}

/** Pure ownership predicate, evaluated by the creation owner's SELECT. */
export function initialRemoteAccessOwnershipPredicate(
  owner: Owner,
  overrides: readonly InitialRemoteAccessOverride[],
) {
  const sshIds = overrides
    .filter((item) => {
      return item.protocol === "ssh";
    })
    .map((item) => {
      return item.connectionId;
    });
  const vncIds = overrides
    .filter((item) => {
      return item.protocol === "vnc";
    })
    .map((item) => {
      return item.connectionId;
    });
  const builder = new QueryBuilder();
  const ssh = builder
    .select({ count: count() })
    .from(sshConnections)
    .where(
      and(
        inArray(sshConnections.id, sshIds),
        eq(sshConnections.orgId, owner.orgId),
        eq(sshConnections.userId, owner.userId),
      ),
    );
  const vnc = builder
    .select({ count: count() })
    .from(vncConnections)
    .where(
      and(
        inArray(vncConnections.id, vncIds),
        eq(vncConnections.orgId, owner.orgId),
        eq(vncConnections.userId, owner.userId),
      ),
    );
  return sql`(${ssh}) = ${sshIds.length} AND (${vnc}) = ${vncIds.length}
    ${overrides.length === 0 ? sql.empty() : sql`AND NOT ${remoteDeviceMode(owner)}`}`;
}

/** Plain INSERT values; no handles, execution or escaping closures. */
export function initialRemoteAccessValues(
  chatThreadId: string,
  overrides: readonly InitialRemoteAccessOverride[],
) {
  const values = (protocol: RemoteAccessProtocol) => {
    return overrides
      .filter((item) => {
        return item.protocol === protocol;
      })
      .map((item) => {
        return {
          chatThreadId,
          connectionId: item.connectionId,
          enabled: item.enabled,
        };
      });
  };
  return { ssh: values("ssh"), vnc: values("vnc") };
}

export const notifyRemoteAccessChange$ = command(
  async (
    { set },
    owner: HostOwner,
    protocol: RemoteAccessProtocol,
    chatThreadId?: string,
  ): Promise<void> => {
    const [client, runner] = await Promise.all([
      settle(publishSshClientInvalidation(owner)),
      settle(
        set(
          publishRemoteRunnerInvalidation$,
          {
            orgId: owner.orgId,
            userId: owner.userId,
            ...(chatThreadId === undefined ? {} : { chatThreadId }),
            connectionId: owner.connectionId,
          },
          protocol,
        ),
      ),
    ]);
    if (!client.ok || !runner.ok) {
      L.warn("Failed to invalidate remote access clients", {
        protocol,
        connectionId: owner.connectionId,
        chatThreadId,
        clientError: client.ok ? undefined : client.error,
        runnerError: runner.ok ? undefined : runner.error,
      });
    }
  },
);

function toHostDefault(row: {
  id: string;
  displayName: string;
  defaultEnabledForChats: boolean;
}): RemoteHostDefault {
  return {
    connectionId: row.id,
    displayName: row.displayName,
    defaultEnabled: row.defaultEnabledForChats,
  };
}

function toThreadAccess(
  row: {
    id: string;
    displayName: string;
    defaultEnabledForChats: boolean;
  },
  overrideEnabled: boolean | null,
): ThreadRemoteHostAccess {
  return {
    ...toHostDefault(row),
    overrideEnabled,
    enabled: overrideEnabled ?? row.defaultEnabledForChats,
    source: overrideEnabled === null ? "default" : "override",
  };
}

const ownedThreadExists$ = command(
  async ({ get }, owner: ThreadOwner): Promise<boolean> => {
    const db = get(db$);
    const [thread] = await db
      .select({ id: chatThreads.id })
      .from(chatThreads)

      .where(
        and(
          eq(chatThreads.id, owner.chatThreadId),
          eq(chatThreads.userId, owner.userId),
          eq(chatThreads.orgId, owner.orgId),
        ),
      )
      .limit(1);
    return thread !== undefined;
  },
);

export const listRemoteHostDefaults$ = command(
  async (
    { get },
    owner: Owner,
    includeVnc: boolean,
  ): Promise<{ ssh: RemoteHostDefault[]; vnc: RemoteHostDefault[] }> => {
    const db = get(db$);
    const [ssh, vnc] = await Promise.all([
      db
        .select({
          id: sshConnections.id,
          displayName: sshConnections.displayName,
          defaultEnabledForChats: sshConnections.defaultEnabledForChats,
        })
        .from(sshConnections)
        .where(
          and(
            eq(sshConnections.orgId, owner.orgId),
            eq(sshConnections.userId, owner.userId),
          ),
        )
        .orderBy(asc(sshConnections.createdAt), asc(sshConnections.id)),
      includeVnc
        ? db
            .select({
              id: vncConnections.id,
              displayName: vncConnections.displayName,
              defaultEnabledForChats: vncConnections.defaultEnabledForChats,
            })
            .from(vncConnections)
            .where(
              and(
                eq(vncConnections.orgId, owner.orgId),
                eq(vncConnections.userId, owner.userId),
              ),
            )
            .orderBy(asc(vncConnections.createdAt), asc(vncConnections.id))
        : Promise.resolve([]),
    ]);
    return { ssh: ssh.map(toHostDefault), vnc: vnc.map(toHostDefault) };
  },
);

export const updateRemoteHostDefault$ = command(
  async (
    { set },
    owner: HostOwner,
    protocol: RemoteAccessProtocol,
    enabled: boolean,
  ): Promise<RemoteHostDefault | null> => {
    const db = set(writeDb$);
    let result: RemoteHostDefault | null;
    if (protocol === "ssh") {
      const [row] = await db
        .update(sshConnections)
        .set({ defaultEnabledForChats: enabled, updatedAt: nowDate() })
        .where(
          and(
            eq(sshConnections.id, owner.connectionId),
            eq(sshConnections.orgId, owner.orgId),
            eq(sshConnections.userId, owner.userId),
            ne(sshConnections.defaultEnabledForChats, enabled),
          ),
        )
        .returning({
          auditEventId: auditEventSql({
            ...owner,
            type: "remote_device",
            action: "connection.access_changed",
            deviceId: sshConnections.remoteDeviceId,
            connectionId: sshConnections.id,
            connectionKind: "ssh",
            details: auditDetailsSql({ allowed: enabled }),
          }).as("audit_event_id"),
          id: sshConnections.id,
          displayName: sshConnections.displayName,
          defaultEnabledForChats: sshConnections.defaultEnabledForChats,
        });
      const current =
        row ??
        (
          await db
            .select({
              id: sshConnections.id,
              displayName: sshConnections.displayName,
              defaultEnabledForChats: sshConnections.defaultEnabledForChats,
            })
            .from(sshConnections)
            .where(
              and(
                eq(sshConnections.id, owner.connectionId),
                eq(sshConnections.orgId, owner.orgId),
                eq(sshConnections.userId, owner.userId),
              ),
            )
            .limit(1)
        )[0];
      result = current ? toHostDefault(current) : null;
    } else {
      const [row] = await db
        .update(vncConnections)
        .set({ defaultEnabledForChats: enabled, updatedAt: nowDate() })
        .where(
          and(
            eq(vncConnections.id, owner.connectionId),
            eq(vncConnections.orgId, owner.orgId),
            eq(vncConnections.userId, owner.userId),
            ne(vncConnections.defaultEnabledForChats, enabled),
          ),
        )
        .returning({
          auditEventId: auditEventSql({
            ...owner,
            type: "remote_device",
            action: "connection.access_changed",
            deviceId: vncConnections.remoteDeviceId,
            connectionId: vncConnections.id,
            connectionKind: "vnc",
            details: auditDetailsSql({ allowed: enabled }),
          }).as("audit_event_id"),
          id: vncConnections.id,
          displayName: vncConnections.displayName,
          defaultEnabledForChats: vncConnections.defaultEnabledForChats,
        });
      const current =
        row ??
        (
          await db
            .select({
              id: vncConnections.id,
              displayName: vncConnections.displayName,
              defaultEnabledForChats: vncConnections.defaultEnabledForChats,
            })
            .from(vncConnections)
            .where(
              and(
                eq(vncConnections.id, owner.connectionId),
                eq(vncConnections.orgId, owner.orgId),
                eq(vncConnections.userId, owner.userId),
              ),
            )
            .limit(1)
        )[0];
      result = current ? toHostDefault(current) : null;
    }
    if (result) {
      await set(notifyRemoteAccessChange$, owner, protocol);
    }
    return result;
  },
);

export const listThreadRemoteAccess$ = command(
  async (
    { get, set },
    owner: ThreadOwner,
    includeVnc: boolean,
  ): Promise<{
    ssh: ThreadRemoteHostAccess[];
    vnc: ThreadRemoteHostAccess[];
  } | null> => {
    const db = get(db$);
    if (!(await set(ownedThreadExists$, owner))) {
      return null;
    }
    const [ssh, vnc] = await Promise.all([
      db
        .select({
          id: sshConnections.id,
          displayName: sshConnections.displayName,
          defaultEnabledForChats: sshConnections.defaultEnabledForChats,
          overrideEnabled: chatThreadSshAccessOverrides.enabled,
        })
        .from(sshConnections)
        .leftJoin(
          chatThreadSshAccessOverrides,
          and(
            eq(chatThreadSshAccessOverrides.connectionId, sshConnections.id),
            eq(chatThreadSshAccessOverrides.chatThreadId, owner.chatThreadId),
          ),
        )
        .where(
          and(
            eq(sshConnections.orgId, owner.orgId),
            eq(sshConnections.userId, owner.userId),
          ),
        )
        .orderBy(asc(sshConnections.createdAt), asc(sshConnections.id)),
      includeVnc
        ? db
            .select({
              id: vncConnections.id,
              displayName: vncConnections.displayName,
              defaultEnabledForChats: vncConnections.defaultEnabledForChats,
              overrideEnabled: chatThreadVncAccessOverrides.enabled,
            })
            .from(vncConnections)
            .leftJoin(
              chatThreadVncAccessOverrides,
              and(
                eq(
                  chatThreadVncAccessOverrides.connectionId,
                  vncConnections.id,
                ),
                eq(
                  chatThreadVncAccessOverrides.chatThreadId,
                  owner.chatThreadId,
                ),
              ),
            )
            .where(
              and(
                eq(vncConnections.orgId, owner.orgId),
                eq(vncConnections.userId, owner.userId),
              ),
            )
            .orderBy(asc(vncConnections.createdAt), asc(vncConnections.id))
        : Promise.resolve([]),
    ]);
    return {
      ssh: ssh.map((row) => {
        return toThreadAccess(row, row.overrideEnabled);
      }),
      vnc: vnc.map((row) => {
        return toThreadAccess(row, row.overrideEnabled);
      }),
    };
  },
);

const findOwnedRemoteHost$ = command(
  async ({ get }, owner: HostOwner, protocol: RemoteAccessProtocol) => {
    const db = get(db$);
    const table = protocol === "ssh" ? sshConnections : vncConnections;
    const [host] = await db
      .select({
        id: table.id,
        displayName: table.displayName,
        defaultEnabledForChats: table.defaultEnabledForChats,
      })
      .from(table)
      .where(
        and(
          eq(table.id, owner.connectionId),
          eq(table.orgId, owner.orgId),
          eq(table.userId, owner.userId),
        ),
      )
      .limit(1);
    return host;
  },
);

/** Explicit choices are retained even when they equal today's host default. */
export const setThreadRemoteAccessOverride$ = command(
  async (
    { set },
    owner: ThreadHostOwner,
    protocol: RemoteAccessProtocol,
    enabled: boolean,
    signal: AbortSignal,
  ): Promise<ThreadRemoteHostAccess | null> => {
    const db = set(writeDb$);
    const threadExists = await set(ownedThreadExists$, owner);
    signal.throwIfAborted();
    if (!threadExists) {
      return null;
    }
    const host = await set(findOwnedRemoteHost$, owner, protocol);
    signal.throwIfAborted();
    if (!host) {
      return null;
    }
    const values = {
      chatThreadId: owner.chatThreadId,
      connectionId: owner.connectionId,
      enabled,
    };
    // The thread and host foreign keys reject an override whose parent was
    // deleted after the reads above; that lost race is the same "not found".
    const written = await settle<unknown>(
      protocol === "ssh"
        ? set(commitThreadSshOverride$, owner, enabled, signal)
        : db
            .insert(chatThreadVncAccessOverrides)
            .values(values)
            .onConflictDoUpdate({
              target: [
                chatThreadVncAccessOverrides.chatThreadId,
                chatThreadVncAccessOverrides.connectionId,
              ],
              set: { enabled },
              setWhere: ne(chatThreadVncAccessOverrides.enabled, enabled),
            })
            .returning({
              auditEventId: threadRemoteAccessAuditSql(
                owner,
                "vnc",
                enabled,
              ).as("audit_event_id"),
            }),
      signal,
    );
    if (!written.ok) {
      if (isForeignKeyViolation(written.error)) {
        return null;
      }
      throw written.error;
    }
    if (protocol === "ssh" && written.value === null) {
      return null;
    }
    const result = toThreadAccess(host, enabled);
    await set(notifyRemoteAccessChange$, owner, protocol, owner.chatThreadId);
    signal.throwIfAborted();
    return result;
  },
);

export const clearThreadRemoteAccessOverride$ = command(
  async (
    { set },
    owner: ThreadHostOwner,
    protocol: RemoteAccessProtocol,
    signal: AbortSignal,
  ): Promise<ThreadRemoteHostAccess | null> => {
    const db = set(writeDb$);
    const threadExists = await set(ownedThreadExists$, owner);
    signal.throwIfAborted();
    if (!threadExists) {
      return null;
    }
    const host = await set(findOwnedRemoteHost$, owner, protocol);
    signal.throwIfAborted();
    if (!host) {
      return null;
    }
    if (protocol === "ssh") {
      if (!(await set(commitThreadSshOverride$, owner, null, signal))) {
        return null;
      }
    } else {
      await db
        .delete(chatThreadVncAccessOverrides)
        .where(
          and(
            eq(chatThreadVncAccessOverrides.chatThreadId, owner.chatThreadId),
            eq(chatThreadVncAccessOverrides.connectionId, owner.connectionId),
          ),
        )
        .returning({
          auditEventId: threadRemoteAccessAuditSql(owner, "vnc", null).as(
            "audit_event_id",
          ),
        });
    }
    signal.throwIfAborted();
    await set(notifyRemoteAccessChange$, owner, protocol, owner.chatThreadId);
    signal.throwIfAborted();
    return toThreadAccess(host, null);
  },
);
