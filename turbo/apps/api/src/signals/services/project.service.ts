import { chatThreadMutation } from "@okouai/db/operations/chat-thread-mutation";
import { computerUseHosts } from "@okouai/db/runtime/computer-use-host";
import { sharedConnection } from "./remote-audience";
import { mayUseSharedHost$ } from "./remote-sharing";
import { db$, rawSqlReadDb$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { command, computed } from "ccstate";
import { and, asc, eq, gt, ne, sql, type SQL } from "drizzle-orm";
import { array, boolean, number, object, uuid } from "zod";
import { randomUUID } from "node:crypto";
import { chatThreads } from "@okouai/db/schema/chat-thread";
import { projects } from "@okouai/db/schema/project";
import { projectEvents } from "@okouai/db/schema/project-event";
import {
  projectSchema,
  type Project,
} from "@okouai/api-contracts/contracts/projects";
import {
  compareProjectSortOrder,
  lastProjectSortOrder,
  moveProjectSortOrder,
  projectSortOrder,
} from "@okouai/core/project-sort-order";
import {
  createProjectOperationId,
  isFreshProjectOperation,
} from "@okouai/core/project-operation-id";
import { now, timestampWithoutTimeZone } from "../../lib/time";
import { parseRawRows } from "../../lib/db-raw-rows";
import { safeSqlStateCode } from "../../lib/pg-errors";

export interface ProjectOwner {
  readonly userId: string;
  readonly orgId: string;
}
export function projectList(owner: ProjectOwner) {
  return computed(async (get): Promise<Project[]> => {
    const rows = await get(db$)
      .select()
      .from(projects)
      .where(
        and(eq(projects.userId, owner.userId), eq(projects.orgId, owner.orgId)),
      )
      .orderBy(asc(projects.createdAt), asc(projects.id));
    return rows
      .map((row) => {
        return {
          id: row.id,
          name: row.name,
          sortOrder: row.sortOrder,
          archived: row.archived,
          lastArchivedAt: row.lastArchivedAt?.toISOString() ?? null,
          connectionId: row.connectionId,
          path: row.path,
          createdAt: row.createdAt.toISOString(),
          updatedAt: row.updatedAt.toISOString(),
        };
      })
      .sort(compareProjectSortOrder);
  });
}
export function projectById(owner: ProjectOwner, id: string) {
  return computed(async (get) => {
    const [row] = await get(db$)
      .select()
      .from(projects)
      .where(
        and(
          eq(projects.id, id),
          eq(projects.userId, owner.userId),
          eq(projects.orgId, owner.orgId),
        ),
      );
    return row
      ? {
          id: row.id,
          name: row.name,
          sortOrder: row.sortOrder,
          archived: row.archived,
          lastArchivedAt: row.lastArchivedAt?.toISOString() ?? null,
          connectionId: row.connectionId,
          path: row.path,
          createdAt: row.createdAt.toISOString(),
          updatedAt: row.updatedAt.toISOString(),
        }
      : null;
  });
}
export function projectEventsAfter(owner: ProjectOwner, since: number) {
  return computed(async (get) => {
    const rows = await get(db$)
      .select()
      .from(projectEvents)
      .where(
        and(
          eq(projectEvents.userId, owner.userId),
          eq(projectEvents.orgId, owner.orgId),
          gt(projectEvents.seqId, since),
        ),
      )
      .orderBy(asc(projectEvents.seqId))
      .limit(1001);
    return {
      events: rows.slice(0, 1000).map((row) => {
        return {
          ...row,
          lastArchivedAt: row.lastArchivedAt?.toISOString() ?? null,
          createdAt: row.createdAt.toISOString(),
        };
      }),
      hasMore: rows.length > 1000,
    };
  });
}

const changedRow = object({ id: uuid() });
type ProjectMutation = {
  readonly kind: "created" | "renamed" | "deleted" | "sort_updated";
  readonly id: string;
  readonly eventId: string;
  readonly name?: string;
  readonly archived?: boolean;
  readonly fromThreadId?: string;
  readonly connectionId?: string;
  readonly browserSession?: boolean;
  readonly path?: string;
  readonly targetId?: string;
  readonly side?: "before" | "after";
};
const scopeSql = (owner: ProjectOwner) => {
  return sql`p.user_id = ${owner.userId} AND p.org_id = ${owner.orgId}`;
};

export function reserveProjectEventsSql(
  owner: ProjectOwner,
  observedSequence: number,
  count: number,
) {
  return sql`INSERT INTO project_event_sequences(user_id,org_id,last_seq_id)
    VALUES (${owner.userId},${owner.orgId},${count})
    ON CONFLICT(user_id,org_id) DO UPDATE
      SET last_seq_id=project_event_sequences.last_seq_id+EXCLUDED.last_seq_id
      WHERE project_event_sequences.last_seq_id=${observedSequence}
    RETURNING last_seq_id`;
}

export function captureProjectOrder(
  owner: ProjectOwner,
  threadGate: SQL = sql`true`,
  connectionGate: SQL = sql`true`,
) {
  return computed(async (get) => {
    const [captured] = parseRawRows(
      object({
        projects: array(projectSchema),
        seq: number(),
        validThread: boolean(),
        validConnection: boolean(),
      }),
      await get(rawSqlReadDb$).execute(sql`
        SELECT COALESCE((SELECT jsonb_agg(jsonb_build_object(
          'id',p.id,'name',p.name,'sortOrder',p.sort_order,
          'createdAt',to_char(p.created_at,'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"'),
          'updatedAt',to_char(p.updated_at,'YYYY-MM-DD"T"HH24:MI:SS.MS"Z"')))
          FROM projects p WHERE ${scopeSql(owner)}),'[]'::jsonb) AS projects,
        COALESCE((SELECT last_seq_id::float8 FROM project_event_sequences
          WHERE user_id=${owner.userId} AND org_id=${owner.orgId}),0) AS seq,
        ${threadGate} AS "validThread",
        ${connectionGate} AS "validConnection"`),
    );
    if (!captured) {
      throw new Error("Project ordering capture is missing");
    }
    return captured;
  });
}

function validProjectMutation(input: ProjectMutation) {
  return (
    isFreshProjectOperation(input.eventId, now()) &&
    (input.kind !== "created" ||
      (input.id === input.eventId &&
        (input.connectionId === undefined) === (input.path === undefined)))
  );
}

function receiptMatches(
  owner: ProjectOwner,
  input: ProjectMutation,
  receipt: typeof projectEvents.$inferSelect,
) {
  return (
    receipt.userId === owner.userId &&
    receipt.orgId === owner.orgId &&
    receipt.projectId === input.id &&
    receipt.kind === input.kind &&
    receipt.fromThreadId === (input.fromThreadId ?? null) &&
    receipt.reorderTargetId === (input.targetId ?? null) &&
    receipt.reorderSide === (input.side ?? null) &&
    (input.kind !== "created" ||
      (receipt.connectionId === (input.connectionId ?? null) &&
        receipt.path === (input.path ?? null))) &&
    (input.kind === "deleted" ||
      input.kind === "sort_updated" ||
      (input.archived === undefined
        ? receipt.archived === null && receipt.name === input.name
        : receipt.archived === input.archived))
  );
}

interface ProjectMutationGates {
  readonly threadGate: SQL;
  readonly connectionGate: SQL;
}

function projectChangeSql(
  owner: ProjectOwner,
  input: ProjectMutation,
  ranks: readonly { projectId: string; sortOrder: string }[],
  tail: string | null,
  gates: ProjectMutationGates,
) {
  return input.kind === "created"
    ? sql`INSERT INTO projects (id,user_id,org_id,name,sort_order,connection_id,path) SELECT ${input.id}::uuid,${owner.userId},${owner.orgId},${input.name},${tail},${input.connectionId ?? null}::uuid,${input.path ?? null}::text FROM reserved WHERE ${gates.threadGate} AND ${gates.connectionGate} AND (${input.fromThreadId ?? null}::uuid IS NULL OR EXISTS(SELECT 1 FROM detached)) RETURNING id,name,sort_order,last_archived_at,connection_id,path`
    : input.kind === "renamed"
      ? sql`UPDATE projects p SET name=COALESCE(${input.name ?? null},p.name),
          archived=COALESCE(${input.archived ?? null},p.archived),
          last_archived_at=CASE WHEN ${input.archived ?? null}::boolean IS TRUE THEN timezone('UTC',statement_timestamp()) ELSE p.last_archived_at END,
          updated_at=timezone('UTC',now())
        WHERE p.id=${input.id}::uuid AND ${scopeSql(owner)}
          AND EXISTS(SELECT 1 FROM reserved)
        RETURNING id,name,sort_order,last_archived_at,NULL::uuid AS connection_id,NULL::text AS path`
      : input.kind === "deleted"
        ? sql`DELETE FROM projects p WHERE p.id=${input.id}::uuid AND ${scopeSql(owner)} AND EXISTS(SELECT 1 FROM reserved) AND (SELECT count(*) FROM detached)>=0 RETURNING id,name,sort_order,last_archived_at,NULL::uuid AS connection_id,NULL::text AS path`
        : sql`UPDATE projects p SET sort_order=v.sort_order,updated_at=timezone('UTC',now()) FROM (VALUES ${sql.join(
            ranks.map((rank) => {
              return sql`(${rank.projectId}::uuid,${rank.sortOrder}::text)`;
            }),
            sql`,`,
          )}) AS v(id,sort_order) WHERE p.id=v.id AND ${scopeSql(owner)} AND EXISTS(SELECT 1 FROM reserved) RETURNING p.id,p.name,p.sort_order,p.last_archived_at,NULL::uuid AS connection_id,NULL::text AS path`;
}

function projectMutationStatement(
  owner: ProjectOwner,
  input: ProjectMutation,
  captured: { projects: Project[]; seq: number },
  gates: ProjectMutationGates,
) {
  const ranks =
    input.kind === "sort_updated" && input.targetId && input.side
      ? moveProjectSortOrder(
          captured.projects,
          input.id,
          input.targetId,
          input.side,
        )
      : [];
  // A move that is already satisfied still publishes its operation receipt.
  // This also lets optimistic clients settle the exact request event identity.
  if (input.kind === "sort_updated" && ranks.length === 0) {
    const moved = captured.projects.find((project) => {
      return project.id === input.id;
    });
    if (!moved) {
      throw new Error("Project move baseline is missing");
    }
    ranks.push({ projectId: moved.id, sortOrder: projectSortOrder(moved) });
  }
  const tail =
    input.kind === "created" ? lastProjectSortOrder(captured.projects) : null;
  const reservation = reserveProjectEventsSql(
    owner,
    captured.seq,
    Math.max(1, ranks.length),
  );
  const change = projectChangeSql(owner, input, ranks, tail, gates);
  const changesMembership =
    input.kind === "created" || input.kind === "deleted";
  const detach = chatThreadMutation({
    beforeEvents: changesMembership
      ? { name: "changed", statement: change }
      : undefined,
    kind: "update",
    name: "detached",
    set: {
      projectId: input.kind === "deleted" ? null : input.id,
      updatedAt: sql`timezone('UTC',now())`,
    },
    where: sql`${chatThreads.userId}=${owner.userId} AND ${chatThreads.orgId}=${owner.orgId}
      AND EXISTS(SELECT 1 FROM reserved) AND ${
        input.kind === "deleted"
          ? sql`${chatThreads.projectId}=${input.id}::uuid AND EXISTS(SELECT 1 FROM projects p WHERE p.id=${chatThreads.projectId} AND ${scopeSql(owner)})`
          : sql`${chatThreads.id}=${input.fromThreadId ?? null}::uuid AND ${gates.threadGate} AND ${gates.connectionGate}`
      }`,
    events: [
      {
        kind: "project_updated",
        eventId: input.kind === "created" ? input.eventId : undefined,
      },
    ],
  });
  const detachedCte = changesMembership
    ? detach.sql
    : sql`changed AS (${change}), ${detach.sql}`;
  return sql`WITH reserved AS (${reservation}), ${detachedCte},
      published AS (INSERT INTO project_events(id,user_id,org_id,seq_id,project_id,kind,name,sort_order,archived,last_archived_at,connection_id,path,from_thread_id,reorder_target_id,reorder_side)
        SELECT CASE WHEN c.id=${input.id}::uuid THEN ${input.eventId}::uuid ELSE gen_random_uuid() END,
          ${owner.userId},${owner.orgId},r.last_seq_id-${Math.max(1, ranks.length)}+row_number() OVER(ORDER BY (c.id<>${input.id}::uuid),c.id),
          c.id,${input.kind}::project_event_kind,c.name,c.sort_order,${input.archived ?? null}::boolean,c.last_archived_at,c.connection_id,c.path,${input.fromThreadId ?? null}::uuid,
          ${input.targetId ?? null}::uuid,${input.side ?? null}::text
        FROM changed c CROSS JOIN reserved r RETURNING project_id)
      SELECT EXISTS(SELECT 1 FROM published) AS written, EXISTS(SELECT 1 FROM reserved) AS reserved`;
}

/** Confirm shared membership, then recheck the host and grant in the publishing statement. */
export const projectConnectionGate$ = command(
  async (
    { get, set },
    owner: ProjectOwner,
    connectionId: string,
    browserSession: boolean,
    signal: AbortSignal,
  ) => {
    let shared = false;
    if (browserSession) {
      const [host] = await get(db$)
        .select({ id: computerUseHosts.id })
        .from(computerUseHosts)
        .where(
          and(eq(computerUseHosts.id, connectionId), sharedConnection(owner)),
        );
      signal.throwIfAborted();
      if (host) {
        if (!(await set(mayUseSharedHost$, owner, signal))) {
          return sql`false`;
        }
        shared = true;
      }
    }
    return sql`EXISTS (SELECT 1 FROM ${computerUseHosts}
      WHERE ${computerUseHosts.id}=${connectionId}::uuid
      AND ${computerUseHosts.orgId}=${owner.orgId}
      AND ${computerUseHosts.revokedAt} IS NULL
      AND ${ne(computerUseHosts.hostKind, "android")}
      AND ${shared ? sharedConnection(owner) : eq(computerUseHosts.userId, owner.userId)})`;
  },
);

function projectMutationAvailability(
  input: ProjectMutation,
  captured: {
    validThread: boolean;
    validConnection: boolean;
    projects: Project[];
  },
): "missing" | "conflict" | null {
  if (
    !captured.validThread ||
    !captured.validConnection ||
    (input.kind !== "created" &&
      !captured.projects.some((project) => {
        return project.id === input.id;
      })) ||
    (input.kind === "sort_updated" &&
      !captured.projects.some((project) => {
        return project.id === input.targetId;
      }))
  ) {
    return "missing";
  }
  return input.kind === "sort_updated" &&
    (input.targetId === input.id || !input.targetId || !input.side)
    ? "conflict"
    : null;
}

const resolvePostConflictOutcome$ = command(
  async (
    { get },
    owner: ProjectOwner,
    input: ProjectMutation,
    signal: AbortSignal,
  ): Promise<"written" | "conflict"> => {
    const [accepted] = await get(db$)
      .select()
      .from(projectEvents)
      .where(eq(projectEvents.id, input.eventId));
    signal.throwIfAborted();
    return accepted && receiptMatches(owner, input, accepted)
      ? "written"
      : "conflict";
  },
);

/** Receipt insertion has no conflict-ignore: a raced duplicate rolls back every CTE. */
export const mutateProject$ = command(
  async (
    { get, set },
    owner: ProjectOwner,
    input: ProjectMutation,
    signal: AbortSignal,
  ): Promise<"written" | "missing" | "conflict"> => {
    if (!validProjectMutation(input)) {
      return "conflict";
    }
    const existing = await get(db$)
      .select()
      .from(projectEvents)
      .where(eq(projectEvents.id, input.eventId));
    signal.throwIfAborted();
    const receipt = existing[0];
    if (receipt) {
      return receiptMatches(owner, input, receipt) ? "written" : "conflict";
    }
    const gates: ProjectMutationGates = {
      threadGate:
        input.fromThreadId === undefined
          ? sql`true`
          : sql`EXISTS (SELECT 1 FROM chat_threads t WHERE t.id=${input.fromThreadId}::uuid AND t.user_id=${owner.userId} AND t.org_id=${owner.orgId})`,
      connectionGate:
        input.kind === "created" && input.connectionId
          ? await set(
              projectConnectionGate$,
              owner,
              input.connectionId,
              input.browserSession === true,
              signal,
            )
          : sql`true`,
    };
    // Capture the ordering and its event fence together. The existing owner
    // sequence arbitrates publication; stale calculations never mutate rows.
    const captured = await get(
      captureProjectOrder(owner, gates.threadGate, gates.connectionGate),
    );
    signal.throwIfAborted();
    const unavailable = projectMutationAvailability(input, captured);
    if (unavailable) {
      return unavailable;
    }
    const outcome = await settle(
      (async () => {
        return parseRawRows(
          object({ written: boolean(), reserved: boolean() }),
          await set(writeDb$).execute(
            projectMutationStatement(owner, input, captured, gates),
          ),
        );
      })(),
      signal,
    );
    if (outcome.ok) {
      const result = outcome.value[0];
      if (result?.written) {
        return "written";
      }
      if (result?.reserved) {
        return "missing";
      }
      // Another identical request may have won the sequence CAS. Resolve its
      // receipt rather than rejecting a successfully committed duplicate.
    } else {
      const error = outcome.error;
      if (safeSqlStateCode(error) === "23503") {
        return input.kind === "deleted" ? "conflict" : "missing";
      }
      if (safeSqlStateCode(error) !== "23505") {
        throw error;
      }
    }
    return await set(resolvePostConflictOutcome$, owner, input, signal);
  },
);

export const recallProjectForUnread$ = command(
  async (
    { set },
    owner: ProjectOwner & {
      readonly threadId: string;
      readonly threadProjectId: string | null;
    },
    createdAt: Date,
    signal: AbortSignal,
  ) => {
    const replyAt = timestampWithoutTimeZone(createdAt);
    const archivedProject = sql`p.id = ${owner.threadProjectId}::uuid AND ${scopeSql(owner)}
      AND p.archived AND p.last_archived_at < ${replyAt}::timestamp`;
    // Recall has no ordering decision to invalidate. Reserve before updating,
    // like manual edits, and recheck the archive after any concurrent writer.
    await set(writeDb$).execute(sql`
      WITH reserved AS (
        INSERT INTO project_event_sequences (user_id, org_id, last_seq_id)
        SELECT p.user_id, p.org_id, 1
        FROM projects p JOIN chat_threads t ON t.project_id = p.id
          AND t.user_id = p.user_id AND t.org_id = p.org_id
        WHERE ${archivedProject} AND t.id = ${owner.threadId}::uuid
          AND NOT t.muted AND NOT t.hidden
          AND (t.last_read_at IS NULL OR t.last_read_at < ${replyAt}::timestamp)
        ON CONFLICT (user_id, org_id) DO UPDATE
          SET last_seq_id = project_event_sequences.last_seq_id + 1
        RETURNING last_seq_id
      ), changed AS (
        UPDATE projects p SET archived = false, updated_at = timezone('UTC', now())
        FROM reserved r WHERE ${archivedProject}
        RETURNING p.id, p.user_id, p.org_id, p.name, p.sort_order, p.last_archived_at, r.last_seq_id
      )
      INSERT INTO project_events (id, user_id, org_id, seq_id, project_id, kind,
        name, sort_order, archived, last_archived_at)
      SELECT ${createProjectOperationId(now(), randomUUID())}::uuid, user_id, org_id,
        last_seq_id, id, 'renamed', name, sort_order, false, last_archived_at
      FROM changed
    `);
    signal.throwIfAborted();
  },
);

const memberRow = object({ threadId: uuid(), projectId: uuid().nullable() });
export const setProjectMembership$ = command(
  async (
    { get, set },
    owner: ProjectOwner,
    input: {
      readonly threadId: string;
      readonly projectId: string | null;
      readonly eventId: string;
    },
    signal: AbortSignal,
  ): Promise<"written" | "missing" | "conflict"> => {
    if (!isFreshProjectOperation(input.eventId, now())) {
      return "conflict";
    }
    const read = get(rawSqlReadDb$);
    const accepted = await read.execute(
      sql`SELECT chat_thread_id AS "threadId",project_id AS "projectId" FROM chat_thread_events WHERE id=${input.eventId}::uuid AND user_id=${owner.userId} AND org_id=${owner.orgId} AND kind='project_updated'`,
    );
    signal.throwIfAborted();
    const receipt = parseRawRows(memberRow, accepted)[0];
    if (receipt) {
      return receipt.threadId === input.threadId &&
        receipt.projectId === input.projectId
        ? "written"
        : "conflict";
    }
    const mutation = chatThreadMutation({
      kind: "update",
      name: "changed",
      set: {
        projectId: input.projectId,
        updatedAt: sql`timezone('UTC',now())`,
      },
      where: sql`${chatThreads.id}=${input.threadId}::uuid AND ${chatThreads.userId}=${owner.userId} AND ${chatThreads.orgId}=${owner.orgId}
      AND (${input.projectId}::uuid IS NULL OR EXISTS(SELECT 1 FROM projects p WHERE p.id=${input.projectId}::uuid AND ${scopeSql(owner)}))`,
      events: [{ kind: "project_updated", eventId: input.eventId }],
    });
    const outcome = await settle(
      (async () => {
        return parseRawRows(
          changedRow,
          await set(writeDb$).execute(
            sql`WITH ${mutation.sql} SELECT chat_thread_id AS id FROM thread_published`,
          ),
        );
      })(),
      signal,
    );
    if (outcome.ok) {
      return outcome.value.length ? "written" : "missing";
    }
    const error = outcome.error;
    if (safeSqlStateCode(error) === "23503") {
      return "missing";
    }
    if (safeSqlStateCode(error) !== "23505") {
      throw error;
    }
    const [row] = parseRawRows(
      memberRow,
      await read.execute(
        sql`SELECT chat_thread_id AS "threadId",project_id AS "projectId" FROM chat_thread_events WHERE id=${input.eventId}::uuid AND user_id=${owner.userId} AND org_id=${owner.orgId} AND kind='project_updated'`,
      ),
    );
    return row &&
      row.threadId === input.threadId &&
      row.projectId === input.projectId
      ? "written"
      : "conflict";
  },
);
